package org.micromanager.qpi;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import org.jtransforms.fft.DoubleFFT_1D;
import org.micromanager.cuda.CudaContext;
import org.micromanager.cuda.CudaFftLibrary;

/**
 * In-place Fourier transform of a complex 2D or 3D array on the GPU.  The array holds
 * pairs of floats (real, imaginary), with x running fastest, then y, then z.  As with
 * JTransforms without scaling, the transforms are not normalized.
 *
 * <p>NVIDIA's cuFFT library is used on computers that have it (it comes with the CUDA
 * toolkit, not with the display driver).  Otherwise the transform is carried out with
 * the kernels of this plugin (see qpi_kernels.cu): radix-2 for lengths that are a power
 * of two, Bluestein's algorithm for all other lengths.  These are slower than cuFFT, in
 * particular for lengths that are not a power of two.
 *
 * <p>Not thread safe: use one instance from one thread at a time.
 */
final class CudaFft implements AutoCloseable {
   /** Names of the kernels of this class in qpi_kernels.ptx. */
   static final String[] FUNCTION_NAMES = {
      "fft_bit_reverse", "fft_stage", "bluestein_in", "bluestein_multiply", "bluestein_out"};

   private static final int BLOCK = 256;
   private static final long MAX_SCRATCH_BYTES = 1L << 30;

   private final CudaContext context_;
   private final int depth_;
   private final int height_;
   private final int width_;
   private final long count_;
   private boolean hasPlan_ = false;
   private int plan_;
   private String method_;
   // Bluestein: tables per length and direction, and the array for the convolution.
   private final Map<Integer, Tables> tables_ = new HashMap<>();
   private long scratch_ = 0;
   private long scratchBytes_ = 0;
   /** For tests: limits the number of lines Bluestein handles at a time; 0 for no limit. */
   long maxLinesForTest_ = 0;

   /** Chirp and transformed convolution kernel on the GPU, see {@link #bluesteinTables}. */
   private static final class Tables {
      final int m;
      long chirp;
      long kernel;

      Tables(int m) {
         this.m = m;
      }
   }

   /**
    * Prepares transforms of arrays of the given size.
    *
    * @param context    context in which the kernels of {@link #FUNCTION_NAMES} were loaded
    * @param depth      number of planes, 1 for a 2D transform
    * @param height     number of rows
    * @param width      number of columns
    * @param allowCufft false to use the kernels of this plugin even when cuFFT is present
    */
   CudaFft(CudaContext context, int depth, int height, int width, boolean allowCufft) {
      if (depth < 1 || height < 1 || width < 1) {
         throw new IllegalArgumentException("Sizes must be positive");
      }
      context_ = context;
      depth_ = depth;
      height_ = height;
      width_ = width;
      count_ = (long) depth * height * width;
      method_ = "built-in FFT";
      if (!allowCufft) {
         return;
      }
      if (!CudaFftLibrary.isAvailable()) {
         method_ += " (" + CudaFftLibrary.unavailableReason() + ")";
         return;
      }
      try {
         plan_ = context_.createFftPlan(depth, height, width);
         hasPlan_ = true;
         method_ = "cuFFT (" + CudaFftLibrary.libraryName() + ")";
      } catch (IOException e) {
         method_ += " (" + e.getMessage() + ")";
      }
   }

   /**
    * How the transforms are carried out, for the log: "cuFFT (...)" or "built-in FFT (...)",
    * the latter with the reason why cuFFT is not used.
    */
   String method() {
      return method_;
   }

   boolean usesCufft() {
      return hasPlan_;
   }

   /**
    * Transforms an array in place.
    *
    * @param data    device pointer to the array
    * @param forward true for the forward transform (negative exponent), false for the
    *                inverse (positive exponent, not divided by the number of elements)
    */
   void transform(long data, boolean forward) throws IOException {
      if (hasPlan_) {
         context_.executeFft(plan_, data, forward);
         return;
      }
      transformAxis(data, 1, width_, forward);
      transformAxis(data, width_, height_, forward);
      transformAxis(data, (long) width_ * height_, depth_, forward);
   }

   /**
    * Releases the GPU memory held by this instance.
    */
   @Override
   public void close() {
      if (hasPlan_) {
         context_.destroyFftPlan(plan_);
         hasPlan_ = false;
      }
      for (Tables tables : tables_.values()) {
         context_.free(tables.chirp);
         context_.free(tables.kernel);
      }
      tables_.clear();
      context_.free(scratch_);
      scratch_ = 0;
      scratchBytes_ = 0;
   }

   /**
    * Starts a kernel with one thread per element and waits for it to finish.
    *
    * @param context context in which the kernel was loaded
    * @param name    name of the kernel
    * @param count   number of elements
    * @param args    kernel arguments; Long (device pointer or 64-bit integer), Integer,
    *                or Float
    */
   static void launch(CudaContext context, String name, long count, Object... args)
            throws IOException {
      final long blocks = Math.max(1L, (count + BLOCK - 1) / BLOCK);
      if (blocks > Integer.MAX_VALUE) {
         throw new IOException("Array too large for CUDA");
      }
      context.launch(name, new int[] {(int) blocks, 1, 1}, new int[] {BLOCK, 1, 1}, args);
   }

   private void transformAxis(long data, long stride, int n, boolean forward)
            throws IOException {
      if (n == 1) {
         return;
      }
      if ((n & (n - 1)) == 0) {
         radix2(data, count_, stride, n, forward ? -1 : 1);
      } else {
         bluestein(data, stride, n, forward);
      }
   }

   /**
    * Transform along an axis of which the length n is a power of two.
    *
    * @param count  number of elements of the array
    * @param stride distance in elements between neighbors along the axis
    * @param sign   sign of the exponent: -1 forward, +1 inverse
    */
   private void radix2(long data, long count, long stride, int n, int sign)
            throws IOException {
      final int log2n = Integer.numberOfTrailingZeros(n);
      launch(context_, "fft_bit_reverse", count, data, count, stride, n, log2n);
      for (int half = 1; half < n; half *= 2) {
         launch(context_, "fft_stage", count, data, count, stride, n, half, sign);
      }
   }

   /**
    * Transform along an axis of any length n, as a convolution of length m (a power of
    * two).  The lines along the axis are handled in groups, to limit the size of the
    * array for the convolution, which is m / n (2 to 4) times larger than its input.
    */
   private void bluestein(long data, long stride, int n, boolean forward)
            throws IOException {
      final Tables tables = tables(n, forward);
      final int m = tables.m;
      final long lines = count_ / n;
      final long bytesPerLine = 8L * m;
      long budget = Math.max(scratchBytes_,
               Math.min(MAX_SCRATCH_BYTES, context_.freeMemory() / 2));
      long chunk = Math.max(1L, Math.min(lines, budget / bytesPerLine));
      if (maxLinesForTest_ > 0) {
         chunk = Math.min(chunk, maxLinesForTest_);
      }
      if (scratchBytes_ < chunk * bytesPerLine) {
         context_.free(scratch_);
         scratch_ = 0;
         scratchBytes_ = 0;
         scratch_ = context_.alloc(chunk * bytesPerLine);
         scratchBytes_ = chunk * bytesPerLine;
      }
      for (long line0 = 0; line0 < lines; line0 += chunk) {
         final long c = Math.min(chunk, lines - line0);
         final long scratchCount = c * m;
         launch(context_, "bluestein_in", scratchCount,
                  data, scratch_, scratchCount, stride, n, line0, c, tables.chirp);
         radix2(scratch_, scratchCount, c, m, -1);
         launch(context_, "bluestein_multiply", scratchCount,
                  scratch_, scratchCount, c, tables.kernel);
         radix2(scratch_, scratchCount, c, m, 1);
         launch(context_, "bluestein_out", c * n,
                  data, scratch_, c * n, stride, n, line0, c, tables.chirp, 1.0f / m);
      }
   }

   private Tables tables(int n, boolean forward) throws IOException {
      final int key = forward ? n : -n;
      Tables tables = tables_.get(key);
      if (tables == null) {
         final int m = convolutionLength(n);
         final float[][] values = bluesteinTables(n, m, forward);
         tables = new Tables(m);
         tables_.put(key, tables);
         tables.chirp = context_.alloc(8L * n);
         context_.upload(tables.chirp, 0, values[0]);
         tables.kernel = context_.alloc(8L * m);
         context_.upload(tables.kernel, 0, values[1]);
      }
      return tables;
   }

   /**
    * Length of the convolution for a transform of length n: the smallest power of two
    * that is at least 2n - 1.
    */
   static int convolutionLength(int n) {
      if (n > (1 << 29)) {
         throw new IllegalArgumentException("Axis too long");
      }
      int m = 1;
      while (m < 2 * n - 1) {
         m *= 2;
      }
      return m;
   }

   /**
    * The two tables of Bluestein's algorithm.  With s = -1 for the forward transform and
    * +1 for the inverse, jk = (j^2 + k^2 - (k - j)^2) / 2 turns the transform
    * X[k] = sum_j x[j] exp(s 2 pi i jk / n) into
    * X[k] = w[k] sum_j (x[j] w[j]) conj(w[k - j]), with the chirp w[j] = exp(s pi i j^2 / n):
    * a convolution, which is computed with transforms of length m.
    *
    * @return {chirp w (n complex values), transform of length m of conj(w), with conj(w)
    *         wrapped around for negative indices (m complex values)}
    */
   static float[][] bluesteinTables(int n, int m, boolean forward) {
      final double sign = forward ? -1.0 : 1.0;
      final float[] chirp = new float[2 * n];
      final double[] kernel = new double[2 * m];
      for (int j = 0; j < n; j++) {
         // j^2 modulo 2n, which leaves the chirp unchanged, keeps the angle small
         final long j2 = ((long) j * j) % (2L * n);
         final double angle = sign * Math.PI * j2 / n;
         final double re = Math.cos(angle);
         final double im = Math.sin(angle);
         chirp[2 * j] = (float) re;
         chirp[2 * j + 1] = (float) im;
         kernel[2 * j] = re;
         kernel[2 * j + 1] = -im;
         if (j > 0) {
            kernel[2 * (m - j)] = re;
            kernel[2 * (m - j) + 1] = -im;
         }
      }
      new DoubleFFT_1D(m).complexForward(kernel);
      final float[] kernelAsFloat = new float[2 * m];
      for (int i = 0; i < kernelAsFloat.length; i++) {
         kernelAsFloat[i] = (float) kernel[i];
      }
      return new float[][] {chirp, kernelAsFloat};
   }
}
