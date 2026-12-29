package org.micromanager.qpi;

import java.util.Objects;
import org.jtransforms.fft.FloatFFT_2D;

/**
 * 2D quantitative phase from a brightfield defocus stack.
 *
 * <p>Java port of the "isotropic thin 3D" model of waveorder
 * (https://github.com/mehta-lab/waveorder, waveorder/models/isotropic_thin_3d.py):
 * a weak object transfer function is computed for each defocus plane, and
 * inverted jointly for absorption and phase with Tikhonov regularization.
 * Only the phase part of the inverse is kept.</p>
 *
 * <p>All complex arrays are interleaved (re, im) float arrays in row-major
 * (y, x) order with the zero frequency at index 0, i.e. the layout used by
 * JTransforms.  This class has no Micro-Manager dependencies.</p>
 *
 * <p>Reference for the method: M. H. Jenkins and T. K. Gaylord, Appl. Opt. 54,
 * 8566 (2015).</p>
 */
public final class PhaseTransferFunction2D {

   private PhaseTransferFunction2D() {
   }

   /**
    * Everything that determines the transfer function. Lengths in micrometers.
    */
   public static final class Parameters {
      public final int height;
      public final int width;
      public final int nSlices;
      public final double pixelSizeUm;
      public final double zStepUm;
      public final double wavelengthUm;
      public final double refractiveIndex;
      public final double naDetection;
      public final double naIllumination;
      /** Position of the in-focus slice relative to the middle slice, in slices. */
      public final double zFocusOffset;
      public final boolean invertPhaseContrast;
      public final double tiltZenithRad;
      public final double tiltAzimuthRad;

      /**
       * Creates the parameter set.
       *
       * @param height image height in pixels
       * @param width image width in pixels
       * @param nSlices number of slices in the defocus stack
       * @param pixelSizeUm pixel size at the sample
       * @param zStepUm distance between slices
       * @param wavelengthUm illumination wavelength (in vacuum)
       * @param refractiveIndex refractive index of the immersion medium
       * @param naDetection objective numerical aperture
       * @param naIllumination condenser numerical aperture
       * @param zFocusOffset in-focus slice relative to the middle slice, in slices
       * @param invertPhaseContrast flips the sign of the defocus axis
       * @param tiltZenithRad illumination tilt, angle with the optical axis
       * @param tiltAzimuthRad illumination tilt, direction in the xy plane
       */
      public Parameters(int height, int width, int nSlices, double pixelSizeUm,
                        double zStepUm, double wavelengthUm, double refractiveIndex,
                        double naDetection, double naIllumination, double zFocusOffset,
                        boolean invertPhaseContrast, double tiltZenithRad,
                        double tiltAzimuthRad) {
         if (height < 1 || width < 1 || nSlices < 1) {
            throw new IllegalArgumentException("Image dimensions must be positive");
         }
         if (!(pixelSizeUm > 0) || !(zStepUm > 0) || !(wavelengthUm > 0)) {
            throw new IllegalArgumentException(
                  "Pixel size, z step and wavelength must be positive");
         }
         if (!(naDetection > 0) || naDetection > refractiveIndex) {
            throw new IllegalArgumentException(
                  "Objective NA must be positive and no larger than the refractive index");
         }
         if (naIllumination < 0 || naIllumination > refractiveIndex) {
            throw new IllegalArgumentException(
                  "Condenser NA must be between 0 and the refractive index");
         }
         this.height = height;
         this.width = width;
         this.nSlices = nSlices;
         this.pixelSizeUm = pixelSizeUm;
         this.zStepUm = zStepUm;
         this.wavelengthUm = wavelengthUm;
         this.refractiveIndex = refractiveIndex;
         this.naDetection = naDetection;
         this.naIllumination = naIllumination;
         this.zFocusOffset = zFocusOffset;
         this.invertPhaseContrast = invertPhaseContrast;
         this.tiltZenithRad = tiltZenithRad;
         this.tiltAzimuthRad = tiltAzimuthRad;
      }

      @Override
      public boolean equals(Object o) {
         if (!(o instanceof Parameters)) {
            return false;
         }
         Parameters p = (Parameters) o;
         return height == p.height && width == p.width && nSlices == p.nSlices
               && pixelSizeUm == p.pixelSizeUm && zStepUm == p.zStepUm
               && wavelengthUm == p.wavelengthUm
               && refractiveIndex == p.refractiveIndex
               && naDetection == p.naDetection && naIllumination == p.naIllumination
               && zFocusOffset == p.zFocusOffset
               && invertPhaseContrast == p.invertPhaseContrast
               && tiltZenithRad == p.tiltZenithRad && tiltAzimuthRad == p.tiltAzimuthRad;
      }

      @Override
      public int hashCode() {
         return Objects.hash(height, width, nSlices, pixelSizeUm, zStepUm, wavelengthUm,
               refractiveIndex, naDetection, naIllumination, zFocusOffset,
               invertPhaseContrast, tiltZenithRad, tiltAzimuthRad);
      }
   }

   /**
    * Absorption and phase transfer functions, one complex (height x width)
    * array per slice.
    */
   public static final class TransferFunction {
      public final int height;
      public final int width;
      public final float[][] absorption;
      public final float[][] phase;

      TransferFunction(int height, int width, float[][] absorption, float[][] phase) {
         this.height = height;
         this.width = width;
         this.absorption = absorption;
         this.phase = phase;
      }
   }

   /**
    * Transverse Nyquist sample spacing for transmitted light imaging.
    *
    * @return lambda / (2 (NA_illumination + NA_detection))
    */
   public static double transverseNyquist(double wavelengthUm, double naIllumination,
                                          double naDetection) {
      return wavelengthUm / (2.0 * (naDetection + naIllumination));
   }

   /**
    * Axial Nyquist sample spacing, the recommended z step.
    *
    * @return lambda / (2 (n - sqrt(n^2 - NA^2)))
    */
   public static double axialNyquist(double wavelengthUm, double naDetection,
                                     double refractiveIndex) {
      double nOnLambda = refractiveIndex / wavelengthUm;
      double naOnLambda = naDetection / wavelengthUm;
      double cutoff = nOnLambda
            - Math.sqrt(Math.max(0.0, nOnLambda * nOnLambda - naOnLambda * naOnLambda));
      return 1.0 / (2.0 * cutoff);
   }

   /**
    * Illumination NA that is actually used: an NA at or above the detection NA
    * is replaced by 0.9 times the detection NA to avoid singularities.
    */
   public static double effectiveIlluminationNa(double naIllumination, double naDetection) {
      return naIllumination >= naDetection ? 0.9 * naDetection : naIllumination;
   }

   /**
    * Defocus of each slice in micrometers.
    */
   static double[] zPositions(Parameters p) {
      double[] z = new double[p.nSlices];
      for (int k = 0; k < p.nSlices; k++) {
         z[k] = (-k + (p.nSlices / 2) + p.zFocusOffset) * p.zStepUm;
         if (p.invertPhaseContrast) {
            z[k] = -z[k];
         }
      }
      return z;
   }

   /** Frequency of sample k of an n-point FFT with sample spacing d. */
   private static double fftFreq(int k, int n, double d) {
      return (k <= (n - 1) / 2 ? k : k - n) / (n * d);
   }

   private static double sigmoid(double x) {
      return 1.0 / (1.0 + Math.exp(-x));
   }

   /**
    * For each index of an n-point unshifted spectrum, the index in an
    * s-point unshifted spectrum (s &gt;= n) that holds the same frequency
    * when the central n samples are kept.
    */
   private static int[] centralCropMap(int s, int n) {
      int[] map = new int[n];
      int start = (s - n) / 2;
      for (int m = 0; m < n; m++) {
         int j = (m + n / 2) % n;
         map[m] = Math.floorMod(start + j - s / 2, s);
      }
      return map;
   }

   /**
    * Computes the absorption and phase transfer function for each slice.
    *
    * @param p optical and sampling parameters
    * @return transfer functions with the shape of the image
    */
   public static TransferFunction computeTransferFunction(Parameters p) {
      final double naIll = effectiveIlluminationNa(p.naIllumination, p.naDetection);

      // Compute on a grid fine enough to hold the full optical band, then keep
      // the part of the spectrum that the camera samples.
      final double nyquist = transverseNyquist(p.wavelengthUm, p.naIllumination,
            p.naDetection);
      final int factor = Math.max(1, (int) Math.ceil(p.pixelSizeUm / nyquist));
      final int ny = p.height * factor;
      final int nx = p.width * factor;
      final double ps = p.pixelSizeUm / factor;
      final int n = ny * nx;

      final double lambdaMedium = p.wavelengthUm / p.refractiveIndex;
      final double detCutoff = p.naDetection / p.wavelengthUm;
      final double ewaldRadius = p.refractiveIndex / p.wavelengthUm;
      final double cosAlphaMax = Math.sqrt(Math.max(0.0,
            1.0 - (naIll / p.refractiveIndex) * (naIll / p.refractiveIndex)));
      final double illThreshold = ewaldRadius * cosAlphaMax;
      final double df = Math.min(1.0 / (nx * ps), 1.0 / (ny * ps));
      final double pixelSlope = 4.0 / df;
      final double sx = Math.sin(p.tiltZenithRad) * Math.cos(p.tiltAzimuthRad);
      final double sy = Math.sin(p.tiltZenithRad) * Math.sin(p.tiltAzimuthRad);
      final double sz = Math.cos(p.tiltZenithRad);

      // detPupilSq: detection pupil times the pupil support of the propagation
      // kernel.  oblique: axial frequency of a plane wave in the medium.
      final float[] detPupilSq = new float[n];
      final float[] illPupil = new float[n];
      final double[] oblique = new double[n];
      double norm = 0.0;
      for (int y = 0; y < ny; y++) {
         final double fy = fftFreq(y, ny, ps);
         for (int x = 0; x < nx; x++) {
            final double fx = fftFreq(x, nx, ps);
            final int i = y * nx + x;
            final double frSq = fx * fx + fy * fy;
            final double det = sigmoid(1.0e4 * (detCutoff - Math.sqrt(frSq)));
            detPupilSq[i] = (float) (det * det);
            oblique[i] = Math.sqrt(Math.max(0.0, 1.0 - lambdaMedium * lambdaMedium * frSq))
                  / lambdaMedium;
            final double fzSq = ewaldRadius * ewaldRadius - frSq;
            if (fzSq >= 0.0) {
               final double dot = fx * sx + fy * sy + Math.sqrt(fzSq) * sz;
               illPupil[i] = (float) sigmoid(pixelSlope * (dot - illThreshold));
            }
            norm += (double) illPupil[i] * detPupilSq[i] * detPupilSq[i];
         }
      }
      if (!(norm > 0.0)) {
         throw new IllegalArgumentException(
               "No light is transmitted with these numerical apertures and tilt");
      }
      final double invNorm = 1.0 / norm;

      final int[] yMap = centralCropMap(ny, p.height);
      final int[] xMap = centralCropMap(nx, p.width);
      final double[] zPos = zPositions(p);
      final FloatFFT_2D fft = new FloatFFT_2D(ny, nx);
      final float[] sp = new float[2 * n];
      final float[] pp = new float[2 * n];
      final int outSize = 2 * p.height * p.width;
      final float[][] absorption = new float[p.nSlices][outSize];
      final float[][] phase = new float[p.nSlices][outSize];

      for (int z = 0; z < p.nSlices; z++) {
         for (int i = 0; i < n; i++) {
            final double arg = 2.0 * Math.PI * zPos[z] * oblique[i];
            final float re = (float) (detPupilSq[i] * Math.cos(arg));
            final float im = (float) (detPupilSq[i] * Math.sin(arg));
            pp[2 * i] = re;
            pp[2 * i + 1] = im;
            sp[2 * i] = illPupil[i] * re;
            sp[2 * i + 1] = illPupil[i] * im;
         }
         fft.complexForward(sp);
         fft.complexForward(pp);
         // sp <- conj(SP) * P
         for (int i = 0; i < n; i++) {
            final float ar = sp[2 * i];
            final float ai = sp[2 * i + 1];
            final float br = pp[2 * i];
            final float bi = pp[2 * i + 1];
            sp[2 * i] = ar * br + ai * bi;
            sp[2 * i + 1] = ar * bi - ai * br;
         }
         // H1 = ifft2(conj(SP) P).  H2 = ifft2(SP conj(P)) is the conjugate of
         // H1 mirrored through the origin, so it needs no transform of its own.
         fft.complexInverse(sp, true);
         final float[] absZ = absorption[z];
         final float[] phaseZ = phase[z];
         for (int y = 0; y < p.height; y++) {
            final int ys = yMap[y];
            final int ysMirror = (ny - ys) % ny;
            for (int x = 0; x < p.width; x++) {
               final int xs = xMap[x];
               final int xsMirror = (nx - xs) % nx;
               final int i1 = 2 * (ys * nx + xs);
               final int i2 = 2 * (ysMirror * nx + xsMirror);
               final double h1r = sp[i1];
               final double h1i = sp[i1 + 1];
               final double h2r = sp[i2];
               final double h2i = -sp[i2 + 1];
               final int o = 2 * (y * p.width + x);
               absZ[o] = (float) ((h1r + h2r) * invNorm);
               absZ[o + 1] = (float) ((h1i + h2i) * invNorm);
               // i * (H1 - H2)
               phaseZ[o] = (float) (-(h1i - h2i) * invNorm);
               phaseZ[o + 1] = (float) ((h1r - h2r) * invNorm);
            }
         }
      }
      return new TransferFunction(p.height, p.width, absorption, phase);
   }

   /**
    * Raised-cosine window in unshifted frequency order: 1 over the inner
    * (1 - rolloff) fraction of the band, falling to 0 at Nyquist.
    */
   static double[] raisedCosineWindow(int size, double rolloff) {
      double[] w = new double[size];
      double start = 1.0 - rolloff;
      for (int k = 0; k < size; k++) {
         double f = Math.abs(fftFreq(k, size, 1.0)) * 2.0;
         w[k] = (rolloff > 0.0 && f > start)
               ? 0.5 * (1.0 + Math.cos(Math.PI * (f - start) / rolloff)) : 1.0;
      }
      return w;
   }

   /**
    * Turns the transfer function into the filter that recovers phase from the
    * spectra of the normalized slices.
    *
    * <p>With H the 2 x Z matrix (absorption row, phase row) at one spatial
    * frequency, the Tikhonov regularized inverse is
    * H^H (H H^H + r I)^-1, which is what waveorder obtains from a singular
    * value decomposition.  H H^H is 2 x 2, so it is inverted in closed form.
    * The phase column of the result is returned.</p>
    *
    * <p>To save memory the result is written into, and returned as, the
    * {@code phase} arrays of the transfer function; the transfer function
    * must not be used afterwards.</p>
    *
    * @param tf transfer function; its phase arrays are overwritten
    * @param regularizationStrength Tikhonov parameter, e.g. 1e-3
    * @param apodizationRolloff raised-cosine roll-off fraction at the
    *        transverse Nyquist edge, between 0 (off) and 1
    * @return one complex (height x width) filter per slice
    */
   public static float[][] phaseInverseFilterInPlace(TransferFunction tf,
                                                     double regularizationStrength,
                                                     double apodizationRolloff) {
      if (regularizationStrength < 0.0) {
         throw new IllegalArgumentException("Regularization strength can not be negative");
      }
      if (apodizationRolloff < 0.0 || apodizationRolloff > 1.0) {
         throw new IllegalArgumentException("Apodization roll-off must be between 0 and 1");
      }
      final int nz = tf.phase.length;
      final double[] wy = raisedCosineWindow(tf.height, apodizationRolloff);
      final double[] wx = raisedCosineWindow(tf.width, apodizationRolloff);
      final double r = regularizationStrength;
      for (int y = 0; y < tf.height; y++) {
         for (int x = 0; x < tf.width; x++) {
            final int i = 2 * (y * tf.width + x);
            double a = 0.0;
            double c = 0.0;
            double bRe = 0.0;
            double bIm = 0.0;
            for (int z = 0; z < nz; z++) {
               final double ar = tf.absorption[z][i];
               final double ai = tf.absorption[z][i + 1];
               final double pr = tf.phase[z][i];
               final double pi = tf.phase[z][i + 1];
               a += ar * ar + ai * ai;
               c += pr * pr + pi * pi;
               // b = sum Ha * conj(Hp)
               bRe += ar * pr + ai * pi;
               bIm += ai * pr - ar * pi;
            }
            final double det = (a + r) * (c + r) - (bRe * bRe + bIm * bIm);
            final double scale = det > 0.0 ? wy[y] * wx[x] / det : 0.0;
            for (int z = 0; z < nz; z++) {
               final double ar = tf.absorption[z][i];
               final double ai = tf.absorption[z][i + 1];
               final double pr = tf.phase[z][i];
               final double pi = tf.phase[z][i + 1];
               // -b * conj(Ha) + (a + r) * conj(Hp)
               final double fr = -(bRe * ar + bIm * ai) + (a + r) * pr;
               final double fi = -(bIm * ar - bRe * ai) - (a + r) * pi;
               tf.phase[z][i] = (float) (fr * scale);
               tf.phase[z][i + 1] = (float) (fi * scale);
            }
         }
      }
      return tf.phase;
   }

   /**
    * Builds one phase image from the slices of one defocus stack, which may
    * be added in any order.  Each slice is transformed and folded into a
    * single spectrum as it arrives, so the stack itself is never stored.
    * Not thread safe.
    */
   public static final class Accumulator {
      private final int height;
      private final int width;
      private final float[][] filter;
      private final FloatFFT_2D fft;
      private final float[] sum;
      private final float[] work;
      private final boolean[] seen;
      private int nSeen = 0;

      /**
       * Creates an accumulator for one stack.
       *
       * @param filter result of {@link #phaseInverseFilterInPlace}; shared, not modified
       * @param height image height
       * @param width image width
       * @param fft transform for (height, width); may be shared between
       *        accumulators that are used from the same thread
       */
      public Accumulator(float[][] filter, int height, int width, FloatFFT_2D fft) {
         this.filter = filter;
         this.height = height;
         this.width = width;
         this.fft = fft;
         sum = new float[2 * height * width];
         work = new float[2 * height * width];
         seen = new boolean[filter.length];
      }

      /**
       * Adds one slice.
       *
       * @param z slice index
       * @param pixels intensities, height x width, row-major
       */
      public void addSlice(int z, float[] pixels) {
         final int n = height * width;
         if (pixels.length != n) {
            throw new IllegalArgumentException("Unexpected image size");
         }
         if (z < 0 || z >= filter.length) {
            throw new IllegalArgumentException("Slice index out of range: " + z);
         }
         if (seen[z]) {
            throw new IllegalStateException("Slice " + z + " was already added");
         }
         double mean = 0.0;
         for (int i = 0; i < n; i++) {
            mean += pixels[i];
         }
         mean = Math.max(mean / n, 1e-12);
         final float invMean = (float) (1.0 / mean);
         for (int i = 0; i < n; i++) {
            work[2 * i] = pixels[i] * invMean - 1.0f;
            work[2 * i + 1] = 0.0f;
         }
         fft.complexForward(work);
         final float[] f = filter[z];
         for (int i = 0; i < 2 * n; i += 2) {
            final float fr = f[i];
            final float fi = f[i + 1];
            final float dr = work[i];
            final float di = work[i + 1];
            sum[i] += fr * dr - fi * di;
            sum[i + 1] += fr * di + fi * dr;
         }
         seen[z] = true;
         nSeen++;
      }

      public boolean isComplete() {
         return nSeen == filter.length;
      }

      /**
       * Returns the phase image, nominally in radians.  Call once, after all
       * slices were added.
       */
      public float[] finish() {
         if (!isComplete()) {
            throw new IllegalStateException("Not all slices were added");
         }
         fft.complexInverse(sum, true);
         final int n = height * width;
         final float[] result = new float[n];
         for (int i = 0; i < n; i++) {
            result[i] = sum[2 * i];
         }
         return result;
      }
   }

   /**
    * Convenience method: reconstructs phase from a complete stack.
    *
    * @param stack slices, each height x width in row-major order
    * @param p parameters; nSlices must equal the number of slices
    * @param regularizationStrength Tikhonov parameter
    * @param apodizationRolloff roll-off fraction, 0 for none
    * @return phase image, height x width
    */
   public static float[] reconstruct(float[][] stack, Parameters p,
                                     double regularizationStrength,
                                     double apodizationRolloff) {
      if (stack.length != p.nSlices) {
         throw new IllegalArgumentException("Number of slices does not match parameters");
      }
      float[][] filter = phaseInverseFilterInPlace(computeTransferFunction(p),
            regularizationStrength, apodizationRolloff);
      Accumulator acc = new Accumulator(filter, p.height, p.width,
            new FloatFFT_2D(p.height, p.width));
      for (int z = 0; z < stack.length; z++) {
         acc.addSlice(z, stack[z]);
      }
      return acc.finish();
   }
}
