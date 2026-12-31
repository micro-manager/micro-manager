package org.micromanager.qpi;

import java.io.IOException;
import java.util.Arrays;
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
 * the kernels of this plugin (see qpi_kernels.cu): a mixed radix transform in the shared
 * memory of the GPU for lengths that are products of small primes (which covers the usual
 * image sizes), and Bluestein's algorithm for other lengths.  These are a few times
 * slower than cuFFT.
 *
 * <p>Not thread safe: use one instance from one thread at a time.
 */
final class CudaFft implements AutoCloseable {
   /** Names of the kernels of this class in qpi_kernels.ptx. */
   static final String[] FUNCTION_NAMES = {
      "fft_lines", "fft_lines_outer", "fft_lines_bluestein", "fft_bit_reverse", "fft_stage",
      "bluestein_in", "bluestein_multiply", "bluestein_out"};

   /** Longest line that fft_lines can transform; QPI_FFT_CAPACITY in qpi_kernels.cu. */
   static final int FFT_CAPACITY = 6144;
   /** Largest prime factor that fft_lines handles; QPI_FFT_MAX_RADIX in qpi_kernels.cu. */
   static final int FFT_MAX_RADIX = 23;
   private static final int LINES_BLOCK = 512;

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
   private final Map<Integer, LinesPlan> linesPlans_ = new HashMap<>();
   private final Map<Integer, Long> twiddles_ = new HashMap<>();
   private long scratch_ = 0;
   private long scratchBytes_ = 0;
   // Second array for lines longer than FFT_CAPACITY.
   private long second_ = 0;
   private long secondBytes_ = 0;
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

   /** Tables of fft_lines on the GPU for one length, see {@link #linesPlan}. */
   private static final class LinesPlan {
      long perm;
      long roots;
      long radices;
      int nRadices;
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
      for (LinesPlan plan : linesPlans_.values()) {
         context_.free(plan.perm);
         context_.free(plan.roots);
         context_.free(plan.radices);
      }
      linesPlans_.clear();
      for (long twiddle : twiddles_.values()) {
         context_.free(twiddle);
      }
      twiddles_.clear();
      context_.free(scratch_);
      scratch_ = 0;
      scratchBytes_ = 0;
      context_.free(second_);
      second_ = 0;
      secondBytes_ = 0;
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
      if (radices(n) != null || split(n) != null) {
         transformLines(data, count_, stride, n, forward);
      } else if (convolutionLength(n) <= FFT_CAPACITY) {
         final Tables tables = tables(n, forward);
         final LinesPlan plan = plan(tables.m);
         final long lines = count_ / n;
         final int linesPerBlock = (int) Math.min(lines, FFT_CAPACITY / tables.m);
         context_.launch("fft_lines_bluestein",
                  new int[] {blocks(lines, linesPerBlock), 1, 1},
                  new int[] {LINES_BLOCK, 1, 1}, data, lines, stride, n, tables.m,
                  linesPerBlock, plan.perm, plan.roots, plan.radices, plan.nRadices,
                  tables.chirp, tables.kernel);
      } else {
         bluestein(data, stride, n, forward);
      }
   }

   /**
    * Transform along an axis of which the length n has only small prime factors, or is a
    * power of two.
    *
    * @param count  number of elements of the array
    * @param stride distance in elements between neighbors along the axis
    */
   private void transformLines(long data, long count, long stride, int n, boolean forward)
            throws IOException {
      final float conj = forward ? 1.0f : -1.0f;
      if (radices(n) != null) {
         launchLines(data, data, count, stride, n, conj);
         return;
      }
      final int[] split = split(n);
      if (split == null) {
         if ((n & (n - 1)) != 0) {
            throw new IllegalArgumentException("Length " + n + " needs Bluestein's algorithm");
         }
         radix2(data, count, stride, n, forward ? -1 : 1);
         return;
      }
      if (secondBytes_ < 8L * count) {
         context_.free(second_);
         second_ = 0;
         secondBytes_ = 0;
         try {
            second_ = context_.alloc(8L * count);
            secondBytes_ = 8L * count;
         } catch (IOException e) {
            if ((n & (n - 1)) != 0) {
               throw e;
            }
            // not enough memory: the slow transform in place
            radix2(data, count, stride, n, forward ? -1 : 1);
            return;
         }
      }
      final int n1 = split[0];
      final int n2 = split[1];
      Long twiddle = twiddles_.get(n);
      if (twiddle == null) {
         twiddle = context_.alloc(8L * n);
         twiddles_.put(n, twiddle);
         context_.upload(twiddle, 0, roots(n));
      }
      launchLines(data, second_, count, stride * n1, n2, conj);
      final LinesPlan plan = plan(n1);
      final long lines = count / n1;
      final int linesPerBlock = (int) Math.min(lines, FFT_CAPACITY / n1);
      context_.launch("fft_lines_outer", new int[] {blocks(lines, linesPerBlock), 1, 1},
               new int[] {LINES_BLOCK, 1, 1}, second_, data, lines, stride, n1, n2,
               linesPerBlock, plan.perm, plan.roots, plan.radices, plan.nRadices,
               (long) twiddle, conj);
   }

   private void launchLines(long source, long destination, long count, long stride, int n,
                            float conj) throws IOException {
      final LinesPlan plan = plan(n);
      final long lines = count / n;
      final int linesPerBlock = (int) Math.min(lines, FFT_CAPACITY / n);
      context_.launch("fft_lines", new int[] {blocks(lines, linesPerBlock), 1, 1},
               new int[] {LINES_BLOCK, 1, 1}, source, destination, lines, stride, n,
               linesPerBlock, plan.perm, plan.roots, plan.radices, plan.nRadices, conj);
   }

   private static int blocks(long lines, int linesPerBlock) throws IOException {
      final long blocks = (lines + linesPerBlock - 1) / linesPerBlock;
      if (blocks > Integer.MAX_VALUE) {
         throw new IOException("Array too large for CUDA");
      }
      return (int) blocks;
   }

   private LinesPlan plan(int n) throws IOException {
      LinesPlan plan = linesPlans_.get(n);
      if (plan == null) {
         final int[] radices = radices(n);
         final float[][] values = linesPlan(n, radices);
         plan = new LinesPlan();
         linesPlans_.put(n, plan);
         plan.nRadices = radices.length;
         plan.perm = context_.alloc(4L * values[0].length);
         context_.upload(plan.perm, 0, values[0]);
         plan.roots = context_.alloc(4L * values[1].length);
         context_.upload(plan.roots, 0, values[1]);
         plan.radices = context_.alloc(4L * values[2].length);
         context_.upload(plan.radices, 0, values[2]);
      }
      return plan;
   }

   /**
    * How to transform lines that are too long for fft_lines in two steps.
    *
    * @return {n1, n2} with n = n1 * n2 and both suited for fft_lines; null when n is not
    *         longer than {@link #FFT_CAPACITY} or can not be split that way
    */
   static int[] split(int n) {
      if (n <= FFT_CAPACITY) {
         return null;
      }
      int rest = n;
      for (int p = 2; p <= FFT_MAX_RADIX; p++) {
         while (rest % p == 0) {
            rest /= p;
         }
      }
      if (rest != 1) {
         return null;
      }
      // similar lengths make both steps access memory in long runs
      for (int n2 = (int) Math.sqrt(n); n2 >= 2; n2--) {
         if (n % n2 == 0) {
            return n / n2 <= FFT_CAPACITY ? new int[] {n / n2, n2} : null;
         }
      }
      return null;
   }

   /**
    * The radices of the stages of fft_lines for a line of length n, in the order in which
    * the stages are carried out.  For a power of two the order is symmetric, which makes
    * the reordering of {@link #linesPlan} its own inverse (fft_lines_bluestein needs that).
    *
    * @return null when fft_lines can not transform lines of this length
    */
   static int[] radices(int n) {
      if (n < 2 || n > FFT_CAPACITY) {
         return null;
      }
      final int[] result = new int[32];
      int count = 0;
      int rest = n;
      if ((n & (n - 1)) == 0) {
         final int log2n = Integer.numberOfTrailingZeros(n);
         // 4 ... 4, then nothing, 2 or 2 2 2, then as many times 4 again
         final int fours = log2n % 2 == 0 ? log2n / 4 : (log2n - 1) / 4;
         final int twos = log2n - 4 * fours;
         Arrays.fill(result, 0, fours, 4);
         if (twos == 2) {
            result[fours] = 4;
            count = fours + 1;
         } else {
            Arrays.fill(result, fours, fours + twos, 2);
            count = fours + twos;
         }
         Arrays.fill(result, count, count + fours, 4);
         return Arrays.copyOf(result, count + fours);
      }
      while (rest % 4 == 0) {
         result[count++] = 4;
         rest /= 4;
      }
      for (int p = 2; p <= FFT_MAX_RADIX; p++) {
         while (rest % p == 0) {
            result[count++] = p;
            rest /= p;
         }
      }
      return rest == 1 ? Arrays.copyOf(result, count) : null;
   }

   /**
    * The tables of fft_lines, which is a decimation in time transform: the stage with
    * radix p combines the transforms of the p sequences x[pj + r] (r = 0 ... p - 1).  The
    * input therefore has to be reordered first, such that every stage finds the
    * transforms it combines next to each other.
    *
    * @param radices result of {@link #radices(int)}
    * @return {position of every input element after reordering (n values),
    *         exp(-2 pi i t / n) for t = 0 ... n - 1 (n complex values), the radices}
    */
   static float[][] linesPlan(int n, int[] radices) {
      final float[] perm = new float[n];
      for (int j = 0; j < n; j++) {
         int position = 0;
         int size = n;
         int rest = j;
         for (int s = radices.length - 1; s >= 0; s--) {
            size /= radices[s];
            position += (rest % radices[s]) * size;
            rest /= radices[s];
         }
         perm[j] = position;
      }
      final float[] radicesAsFloat = new float[radices.length];
      for (int s = 0; s < radices.length; s++) {
         radicesAsFloat[s] = radices[s];
      }
      return new float[][] {perm, roots(n), radicesAsFloat};
   }

   /**
    * The complex values exp(-2 pi i t / n) for t = 0 ... n - 1.
    */
   static float[] roots(int n) {
      final float[] roots = new float[2 * n];
      for (int t = 0; t < n; t++) {
         final double angle = -2.0 * Math.PI * t / n;
         roots[2 * t] = (float) Math.cos(angle);
         roots[2 * t + 1] = (float) Math.sin(angle);
      }
      return roots;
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
    * Transform along an axis of any length n, as a convolution of length m.  The lines
    * along the axis are handled in groups, to limit the size of the array for the
    * convolution, which is m / n (2 to 4) times larger than its input.
    */
   private void bluestein(long data, long stride, int n, boolean forward)
            throws IOException {
      final Tables tables = tables(n, forward);
      final int m = tables.m;
      final long lines = count_ / n;
      final long bytesPerLine = 8L * m;
      long budget = Math.max(scratchBytes_,
               Math.min(MAX_SCRATCH_BYTES,
                        context_.freeMemory() / (m > FFT_CAPACITY ? 4 : 2)));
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
         transformLines(scratch_, scratchCount, c, m, true);
         launch(context_, "bluestein_multiply", scratchCount,
                  scratch_, scratchCount, c, tables.kernel);
         transformLines(scratch_, scratchCount, c, m, false);
         launch(context_, "bluestein_out", c * n,
                  data, scratch_, c * n, stride, n, line0, c, tables.chirp, 1.0f / m);
      }
   }

   private Tables tables(int n, boolean forward) throws IOException {
      final int key = forward ? n : -n;
      Tables tables = tables_.get(key);
      if (tables == null) {
         final int m = bluesteinLength(n);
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
    * Length of the convolution that is used for a transform of length n: the power of two
    * of {@link #convolutionLength} when fft_lines_bluestein or nothing else can transform
    * it, otherwise the shortest length that fft_lines can transform.
    */
   static int bluesteinLength(int n) {
      final int powerOfTwo = convolutionLength(n);
      if (powerOfTwo > FFT_CAPACITY) {
         for (int m = 2 * n - 1; m <= FFT_CAPACITY; m++) {
            if (radices(m) != null) {
               return m;
            }
         }
      }
      return powerOfTwo;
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
