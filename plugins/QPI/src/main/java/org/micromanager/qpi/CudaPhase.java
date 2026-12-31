package org.micromanager.qpi;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.micromanager.cuda.CudaContext;
import org.micromanager.cuda.CudaDriver;
import org.micromanager.cuda.CudaException;

/**
 * Phase reconstruction on an NVIDIA GPU, using the CUDA driver API through the classes in
 * org.micromanager.cuda (the mechanism of the Deskew plugin).  Carries out the same
 * computation as {@link PhaseTransferFunction2D.Accumulator} (2D) and
 * {@link PhaseTransferFunction3D#applyInverse} (3D); the inverse filter and the transfer
 * function themselves are computed on the CPU, once.
 *
 * <p>Use {@link #isAvailable()} before anything else: it is false (and never throws) on
 * machines without an NVIDIA driver, without a CUDA capable device, or when the
 * precompiled kernels are not part of the build.
 *
 * <p>An instance owns a CUDA context and the GPU memory for stacks of one size.  It can
 * be used from any thread, one call at a time.
 */
final class CudaPhase implements AutoCloseable {
   private static final String PTX_RESOURCE = "/org/micromanager/qpi/qpi_kernels.ptx";
   private static final String[] FUNCTION_NAMES = {
      "qpi_load", "qpi_fill", "qpi_multiply", "qpi_multiply_add", "qpi_real"};

   // Set when the driver does not accept our kernels, see openContext().
   private static String kernelsUnusableReason_ = null;

   private final CudaContext context_;
   private final CudaFft fft_;
   private final boolean threeD_;
   private final int height_;
   private final int width_;
   private final int n_;
   /** Slices of a stack. */
   private final int nSlices_;
   /** Planes of the filter: the slices in 2D, slices plus padding in 3D. */
   private final int nPlanes_;
   private final int zPadding_;
   // device memory
   private long filter_ = 0;
   private long data_ = 0;
   private long sum_ = 0;
   private long image_ = 0;

   // ------------------------------------------------------------------------------------
   // Static part: detection of CUDA
   // ------------------------------------------------------------------------------------

   /**
    * Whether phase can be reconstructed with CUDA on this computer.  Never throws.
    */
   static synchronized boolean isAvailable() {
      try {
         return CudaDriver.isAvailable() && kernelsPresent() && kernelsUnusableReason_ == null;
      } catch (LinkageError e) {
         return false;
      }
   }

   /**
    * Human readable explanation why CUDA can not be used, empty String when it can.
    */
   static synchronized String unavailableReason() {
      try {
         if (!CudaDriver.isAvailable()) {
            return CudaDriver.unavailableReason();
         }
      } catch (LinkageError e) {
         // the CUDA library of Micro-Manager (Cuda.jar) or JNA is missing
         return "CUDA not usable: " + e;
      }
      if (!kernelsPresent()) {
         return "CUDA GPU found, but the CUDA kernels of the QPI plugin "
                  + "(qpi_kernels.ptx) are not included in this build";
      }
      return kernelsUnusableReason_ == null ? "" : kernelsUnusableReason_;
   }

   /**
    * Names of the CUDA devices, prefixed with their index (for instance "0: NVIDIA RTX A4000").
    * Empty when CUDA is unavailable.
    */
   static synchronized List<String> deviceNames() {
      try {
         if (kernelsPresent()) {
            return CudaDriver.deviceNames();
         }
      } catch (LinkageError e) {
         // see unavailableReason()
      }
      return Collections.emptyList();
   }

   /**
    * Translates a name as returned by {@link #deviceNames()} into a device index.
    *
    * @param name device name, may be null
    * @return index of the device, 0 (the first device) if the name is not known
    */
   static int deviceIndex(String name) {
      return Math.max(deviceNames().indexOf(name), 0);
   }

   private static boolean kernelsPresent() {
      return CudaPhase.class.getResource(PTX_RESOURCE) != null;
   }

   private static synchronized void markKernelsUnusable(String reason) {
      kernelsUnusableReason_ = reason;
   }

   /**
    * Creates a CUDA context on the given device and loads the kernels of this plugin.
    *
    * @param deviceIndex index of the CUDA device, see {@link #deviceIndex(String)}
    * @return the context, to be closed by the caller
    * @throws IOException when CUDA is not available, or the context or kernels can not
    *                     be created
    */
   static CudaContext openContext(int deviceIndex) throws IOException {
      if (!isAvailable()) {
         throw new IOException(unavailableReason());
      }
      final CudaContext context = new CudaContext(deviceIndex);
      boolean success = false;
      try {
         final List<String> names = new ArrayList<>(Arrays.asList(FUNCTION_NAMES));
         names.addAll(Arrays.asList(CudaFft.FUNCTION_NAMES));
         context.loadModule(CudaDriver.readKernels(CudaPhase.class, PTX_RESOURCE),
                  names.toArray(new String[0]));
         success = true;
         return context;
      } catch (CudaException e) {
         final int code = e.code();
         if (!e.getMessage().contains("cuModuleLoadData")) {
            throw e;
         }
         final String message = "The CUDA kernels of the QPI plugin can not be loaded on "
                  + context.deviceName() + " (" + CudaDriver.errorName(code)
                  + ").  The NVIDIA driver may be too old for these kernels.";
         if (code == 200 || code == 218 || code == 222) {
            // The driver does not accept our kernels.  That will not change, so do
            // no longer offer CUDA (isAvailable() returns false from now on).
            markKernelsUnusable(message);
         }
         throw new CudaException(message, code);
      } finally {
         if (!success) {
            context.close();
         }
      }
   }

   // ------------------------------------------------------------------------------------
   // Instance
   // ------------------------------------------------------------------------------------

   /**
    * Prepares 2D reconstructions: one phase image per stack.
    *
    * @param deviceIndex index of the CUDA device, see {@link #deviceIndex(String)}
    * @param filter      result of {@link PhaseTransferFunction2D#phaseInverseFilterInPlace},
    *                    one plane of height x width complex values per slice
    * @param allowCufft  false to use the FFT kernels of this plugin even when cuFFT is
    *                    present
    * @throws IOException when CUDA is not available or does not have enough memory
    */
   static CudaPhase forPhase2D(int deviceIndex, float[][] filter, int height, int width,
                               boolean allowCufft) throws IOException {
      final CudaPhase result = new CudaPhase(deviceIndex, false, filter.length,
               filter.length, 0, height, width, allowCufft);
      boolean success = false;
      try {
         for (int z = 0; z < filter.length; z++) {
            if (filter[z].length != 2 * result.n_) {
               throw new IllegalArgumentException("Filter does not match the image size");
            }
            result.context_.upload(result.filter_, 8L * result.n_ * z, filter[z]);
         }
         success = true;
         return result;
      } finally {
         if (!success) {
            result.close();
         }
      }
   }

   /**
    * Prepares 3D reconstructions: a phase volume per stack.
    *
    * @param deviceIndex            index of the CUDA device, see {@link #deviceIndex(String)}
    * @param transferFunction       result of
    *                               {@link PhaseTransferFunction3D#computeTransferFunction}
    * @param zPadding               slices to pad at both ends of the stack
    * @param regularizationStrength Tikhonov parameter
    * @param apodizationRolloff     roll-off fraction, 0 for none
    * @param allowCufft             false to use the FFT kernels of this plugin even when
    *                               cuFFT is present
    * @throws IOException when CUDA is not available or does not have enough memory
    */
   static CudaPhase forPhase3D(int deviceIndex, float[][] transferFunction, int height,
                               int width, int zPadding, double regularizationStrength,
                               double apodizationRolloff, boolean allowCufft)
            throws IOException {
      final int nPlanes = transferFunction.length;
      if (zPadding < 0 || nPlanes - 2 * zPadding < 1) {
         throw new IllegalArgumentException("Transfer function does not match the padding");
      }
      final CudaPhase result = new CudaPhase(deviceIndex, true, nPlanes - 2 * zPadding,
               nPlanes, zPadding, height, width, allowCufft);
      boolean success = false;
      try {
         final double[] wy = PhaseTransferFunction2D.raisedCosineWindow(height,
                  apodizationRolloff);
         final double[] wx = PhaseTransferFunction2D.raisedCosineWindow(width,
                  apodizationRolloff);
         final float[] plane = new float[2 * result.n_];
         for (int z = 0; z < nPlanes; z++) {
            if (transferFunction[z].length != 2 * result.n_) {
               throw new IllegalArgumentException(
                        "Transfer function does not match the image size");
            }
            inverseFilterPlane(transferFunction[z], height, width, wy, wx,
                     regularizationStrength, plane);
            result.context_.upload(result.filter_, 8L * result.n_ * z, plane);
         }
         success = true;
         return result;
      } finally {
         if (!success) {
            result.close();
         }
      }
   }

   /**
    * One plane of the 3D inverse filter, conj(H) / (|H|^2 + r), times the apodization
    * window; the factor that {@link PhaseTransferFunction3D#applyInverse} applies.
    */
   static void inverseFilterPlane(float[] transferFunction, int height, int width,
                                  double[] wy, double[] wx, double regularizationStrength,
                                  float[] result) {
      for (int y = 0; y < height; y++) {
         for (int x = 0; x < width; x++) {
            final int i = 2 * (y * width + x);
            final double hr = transferFunction[i];
            final double hi = transferFunction[i + 1];
            final double s = wy[y] * wx[x] / (hr * hr + hi * hi + regularizationStrength);
            result[i] = (float) (hr * s);
            result[i + 1] = (float) (-hi * s);
         }
      }
   }

   private CudaPhase(int deviceIndex, boolean threeD, int nSlices, int nPlanes, int zPadding,
                     int height, int width, boolean allowCufft) throws IOException {
      if ((long) height * width > Integer.MAX_VALUE / 2) {
         throw new IllegalArgumentException("Image too large");
      }
      threeD_ = threeD;
      nSlices_ = nSlices;
      nPlanes_ = nPlanes;
      zPadding_ = zPadding;
      height_ = height;
      width_ = width;
      n_ = height * width;
      context_ = openContext(deviceIndex);
      CudaFft fft = null;
      boolean success = false;
      try {
         // cuFFT advises to create the plan before allocating memory
         fft = new CudaFft(context_, threeD ? nPlanes : 1, height, width, allowCufft);
         filter_ = context_.alloc(8L * n_ * nPlanes);
         // 2D: the transform of one slice; 3D: the padded stack
         data_ = context_.alloc(8L * n_ * (threeD ? nPlanes : 1));
         if (!threeD) {
            sum_ = context_.alloc(8L * n_);
         }
         image_ = context_.alloc(4L * n_);
         success = true;
      } finally {
         if (!success) {
            // closing the context releases everything that was allocated in it
            context_.close();
         }
      }
      fft_ = fft;
   }

   /**
    * Name of the GPU and how Fourier transforms are carried out, for the log.
    */
   String description() {
      return context_.deviceName() + ", " + fft_.method();
   }

   /** For tests. */
   CudaFft fft() {
      return fft_;
   }

   /**
    * Reconstructs one phase image from a defocus stack; the GPU version of
    * {@link PhaseTransferFunction2D.Accumulator}.
    *
    * @param slices slices of the stack, each height x width in row-major order
    * @return phase image, nominally in radians
    */
   synchronized float[] reconstruct2D(float[][] slices) throws IOException {
      if (threeD_) {
         throw new IllegalStateException("Prepared for 3D");
      }
      checkStack(slices);
      launch("qpi_fill", n_, sum_, (long) n_, 0.0f);
      for (int z = 0; z < nSlices_; z++) {
         final float invMean = (float) (1.0 / Math.max(sum(slices[z]) / n_, 1e-12));
         context_.upload(image_, 0, slices[z]);
         launch("qpi_load", n_, data_, image_, (long) n_, invMean, -1.0f);
         fft_.transform(data_, true);
         launch("qpi_multiply_add", n_, sum_, data_, filter_ + 8L * n_ * z, (long) n_);
      }
      fft_.transform(sum_, false);
      launch("qpi_real", n_, image_, sum_, (long) n_, (float) (1.0 / n_));
      final float[] result = new float[n_];
      context_.download(image_, 0, result);
      return result;
   }

   /**
    * Reconstructs a phase volume from a defocus stack; the GPU version of
    * {@link PhaseTransferFunction3D#applyInverse}.
    *
    * @param slices slices of the stack, each height x width in row-major order
    * @return phase in cycles per voxel, same shape as the stack
    */
   synchronized float[][] reconstruct3D(float[][] slices) throws IOException {
      if (!threeD_) {
         throw new IllegalStateException("Prepared for 2D");
      }
      checkStack(slices);
      // Pad along z with mirrored slices (zeros when the padding exceeds the
      // stack), then normalize by the mean of the padded stack.
      final int[] source = new int[nPlanes_];
      Arrays.fill(source, -1);
      for (int z = 0; z < nSlices_; z++) {
         source[zPadding_ + z] = z;
      }
      if (zPadding_ > 0 && zPadding_ < nSlices_) {
         for (int i = 0; i < zPadding_; i++) {
            source[i] = zPadding_ - 1 - i;
            source[zPadding_ + nSlices_ + i] = nSlices_ - 1 - i;
         }
      }
      final double[] sliceSums = new double[nSlices_];
      for (int z = 0; z < nSlices_; z++) {
         sliceSums[z] = sum(slices[z]);
      }
      double mean = 0.0;
      for (int plane = 0; plane < nPlanes_; plane++) {
         if (source[plane] >= 0) {
            mean += sliceSums[source[plane]];
         }
      }
      mean = Math.max(mean / ((double) nPlanes_ * n_), 1e-12);
      final float invMean = (float) (1.0 / mean);

      // Each slice is sent to the GPU once, also when it is used for several planes.
      for (int z = 0; z < nSlices_; z++) {
         context_.upload(image_, 0, slices[z]);
         for (int plane = 0; plane < nPlanes_; plane++) {
            if (source[plane] == z) {
               launch("qpi_load", n_, data_ + 8L * n_ * plane, image_, (long) n_, invMean,
                        -1.0f);
            }
         }
      }
      for (int plane = 0; plane < nPlanes_; plane++) {
         if (source[plane] < 0) {
            launch("qpi_fill", n_, data_ + 8L * n_ * plane, (long) n_, -1.0f);
         }
      }
      final long count = (long) n_ * nPlanes_;
      fft_.transform(data_, true);
      launch("qpi_multiply", count, data_, filter_, count);
      fft_.transform(data_, false);
      final float scale = (float) (1.0 / count);
      final float[][] result = new float[nSlices_][n_];
      for (int z = 0; z < nSlices_; z++) {
         launch("qpi_real", n_, image_, data_ + 8L * n_ * (z + zPadding_), (long) n_, scale);
         context_.download(image_, 0, result[z]);
      }
      return result;
   }

   /**
    * Destroys the CUDA context, which releases all GPU memory of this instance.
    */
   @Override
   public synchronized void close() {
      if (fft_ != null) {
         fft_.close();
      }
      context_.close();
   }

   private void checkStack(float[][] slices) {
      if (slices.length != nSlices_) {
         throw new IllegalArgumentException("Unexpected number of slices");
      }
      for (float[] slice : slices) {
         if (slice == null || slice.length != n_) {
            throw new IllegalArgumentException("Unexpected image size");
         }
      }
   }

   private static double sum(float[] pixels) {
      double sum = 0.0;
      for (float v : pixels) {
         sum += v;
      }
      return sum;
   }

   private void launch(String name, long count, Object... args) throws IOException {
      CudaFft.launch(context_, name, count, args);
   }
}
