package org.micromanager.qpi;

import org.jtransforms.fft.FloatFFT_1D;
import org.jtransforms.fft.FloatFFT_2D;
import org.jtransforms.fft.FloatFFT_3D;

/**
 * 3D phase from a brightfield defocus stack.
 *
 * <p>Java port of the "phase thick 3D" model of waveorder
 * (waveorder/models/phase_thick_3d.py): a 3D weak object transfer function
 * (first Born approximation) inverted with Tikhonov regularization.  The
 * result has one slice per input slice, in cycles per voxel.</p>
 *
 * <p>The whole (padded) stack is transformed at once, so memory use is about
 * 8 bytes per voxel for the data plus the same for the transfer function.
 * This class has no Micro-Manager dependencies.</p>
 *
 * <p>Reference for the method: J. M. Soto, J. A. Rodrigo, and T. Alieva,
 * Opt. Express 25, 15699 (2017).</p>
 */
public final class PhaseTransferFunction3D {

   private PhaseTransferFunction3D() {
   }

   /**
    * Rough peak memory needed to compute the transfer function and to
    * reconstruct one stack with it.
    *
    * @param p parameters of the stack
    * @param zPadding slices added to both ends of the stack
    * @return number of bytes
    * @throws IllegalArgumentException when the padded stack is too large to
    *         be transformed at all
    */
   public static long estimateMemoryBytes(PhaseTransferFunction2D.Parameters p,
                                          int zPadding) {
      final long n = (long) p.height * p.width;
      final long yxFactor = Math.max(1, (int) Math.ceil(p.pixelSizeUm
            / PhaseTransferFunction2D.transverseNyquist(p.wavelengthUm, p.naIllumination,
                  p.naDetection)));
      final long zFactor = Math.max(1, (int) Math.ceil(p.zStepUm
            / PhaseTransferFunction2D.axialNyquist(p.wavelengthUm, p.naDetection,
                  p.refractiveIndex)));
      final long nzFine = p.nSlices * zFactor + 2L * zPadding;
      final long nzOut = p.nSlices + 2L * zPadding;
      if (2L * nzOut * n > Integer.MAX_VALUE - 8) {
         throw new IllegalArgumentException("The z-stack is too large for a 3D"
               + " reconstruction: at most " + (Integer.MAX_VALUE - 8) / (2L * n)
               + " slices (including padding) at this image size.");
      }
      final long nFine = n * yxFactor * yxFactor;
      // Transfer function: fine z planes, the result, and the 2D work arrays.
      final long forTransferFunction = 8L * n * (nzFine + nzOut) + 36L * nFine;
      // Reconstruction: transfer function, complex data, input and output stacks.
      final long forReconstruction = 16L * n * nzOut + 8L * n * p.nSlices;
      return Math.max(forTransferFunction, forReconstruction);
   }

   /**
    * Computes the transfer function of the real part of the scattering
    * potential (the phase).
    *
    * @param p optical and sampling parameters; zFocusOffset is not used
    * @param zPadding slices added to both ends of the stack before inversion
    * @return complex transfer function, one (height x width) array for each
    *         of the (nSlices + 2 * zPadding) axial frequencies, zero frequency
    *         first in all three dimensions
    */
   public static float[][] computeTransferFunction(PhaseTransferFunction2D.Parameters p,
                                                   int zPadding) {
      if (zPadding < 0) {
         throw new IllegalArgumentException("z padding can not be negative");
      }
      // Compute on a grid fine enough to hold the full optical band, then keep
      // the part of the spectrum that the data samples.
      final double nyquist = PhaseTransferFunction2D.transverseNyquist(p.wavelengthUm,
            p.naIllumination, p.naDetection);
      final int yxFactor = Math.max(1, (int) Math.ceil(p.pixelSizeUm / nyquist));
      final int zFactor = Math.max(1, (int) Math.ceil(p.zStepUm
            / PhaseTransferFunction2D.axialNyquist(p.wavelengthUm, p.naDetection,
                  p.refractiveIndex)));
      final int ny = p.height * yxFactor;
      final int nx = p.width * yxFactor;
      final int n = ny * nx;
      final double ps = p.pixelSizeUm / yxFactor;
      final double dz = p.zStepUm / zFactor;
      final int nzFine = p.nSlices * zFactor + 2 * zPadding;
      final int nzOut = p.nSlices + 2 * zPadding;

      final double lambdaMedium = p.wavelengthUm / p.refractiveIndex;
      final double detCutoff = p.naDetection / p.wavelengthUm;
      final double ewaldRadius = p.refractiveIndex / p.wavelengthUm;
      final double sinAlpha = p.naIllumination / p.refractiveIndex;
      final double illThreshold = ewaldRadius
            * Math.sqrt(Math.max(0.0, 1.0 - sinAlpha * sinAlpha));
      final double pixelSlope = 4.0 / Math.min(1.0 / (nx * ps), 1.0 / (ny * ps));
      final double sx = Math.sin(p.tiltZenithRad) * Math.cos(p.tiltAzimuthRad);
      final double sy = Math.sin(p.tiltZenithRad) * Math.sin(p.tiltAzimuthRad);
      final double sz = Math.cos(p.tiltZenithRad);

      final float[] detPupilSq = new float[n];
      final float[] illPupil = new float[n];
      final double[] oblique = new double[n];
      final float[] greensScale = new float[n]; // pupil^2 / (4 pi denominator)
      double directIntensity = 0.0;
      for (int y = 0; y < ny; y++) {
         final double fy = PhaseTransferFunction2D.fftFreq(y, ny, ps);
         for (int x = 0; x < nx; x++) {
            final double fx = PhaseTransferFunction2D.fftFreq(x, nx, ps);
            final int i = y * nx + x;
            final double frSq = fx * fx + fy * fy;
            final double det = PhaseTransferFunction2D.sigmoid(
                  1.0e4 * (detCutoff - Math.sqrt(frSq)));
            detPupilSq[i] = (float) (det * det);
            oblique[i] = Math.sqrt(Math.max(0.0, 1.0 - lambdaMedium * lambdaMedium * frSq))
                  / lambdaMedium;
            greensScale[i] = (float) (det * det
                  / (4.0 * Math.PI * (oblique[i] + (1.0 - det) + 1e-15)));
            final double fzSq = ewaldRadius * ewaldRadius - frSq;
            if (fzSq >= 0.0) {
               final double dot = fx * sx + fy * sy + Math.sqrt(fzSq) * sz;
               illPupil[i] = (float) PhaseTransferFunction2D.sigmoid(
                     pixelSlope * (dot - illThreshold));
            }
            directIntensity += (double) illPupil[i] * detPupilSq[i];
         }
      }
      if (!(directIntensity > 0.0)) {
         throw new IllegalArgumentException(
               "No light is transmitted with these numerical apertures and tilt");
      }

      final int[] yMap = PhaseTransferFunction2D.centralCropMap(ny, p.height);
      final int[] xMap = PhaseTransferFunction2D.centralCropMap(nx, p.width);
      final int nOut = p.height * p.width;
      final FloatFFT_2D fft2 = new FloatFFT_2D(ny, nx);
      final float[] sp = new float[2 * n];
      final float[] pg = new float[2 * n];
      // (H1 + H2) for each fine z plane, already cropped to the camera band.
      final float[][] planes = new float[nzFine][2 * nOut];

      for (int z = 0; z < nzFine; z++) {
         // Axial positions in wrapped order (0, dz, ..., -dz), reversed to invert.
         final int zIndex = p.invertPhaseContrast ? nzFine - 1 - z : z;
         final double zPos = (((zIndex + nzFine / 2) % nzFine) - nzFine / 2) * dz;
         // Hann window over the axial extent, in the same wrapped order.
         final int w = (z + nzFine / 2) % nzFine;
         final double window = nzFine > 1
               ? 0.5 * (1.0 - Math.cos(2.0 * Math.PI * w / (nzFine - 1))) : 1.0;
         for (int i = 0; i < n; i++) {
            final double arg = 2.0 * Math.PI * zPos * oblique[i];
            final double cos = Math.cos(arg);
            final double sin = Math.sin(arg);
            // Source times pupil times propagation kernel.
            final float s = illPupil[i] * detPupilSq[i];
            sp[2 * i] = (float) (s * cos);
            sp[2 * i + 1] = (float) (s * sin);
            // Pupil times Green's function: -i exp(i arg) = sin - i cos.
            pg[2 * i] = (float) (greensScale[i] * sin);
            pg[2 * i + 1] = (float) (-greensScale[i] * cos);
         }
         fft2.complexForward(sp);
         fft2.complexForward(pg);
         for (int i = 0; i < n; i++) {
            final float ar = sp[2 * i];
            final float ai = sp[2 * i + 1];
            final float br = pg[2 * i];
            final float bi = pg[2 * i + 1];
            sp[2 * i] = ar * br + ai * bi;
            sp[2 * i + 1] = ar * bi - ai * br;
         }
         // H1 = ifft2(conj(SP) PG); H2 = ifft2(SP conj(PG)) is its conjugate
         // mirrored through the origin.
         fft2.complexInverse(sp, true);
         final float[] plane = planes[z];
         for (int y = 0; y < p.height; y++) {
            final int ys = yMap[y];
            final int ysMirror = (ny - ys) % ny;
            for (int x = 0; x < p.width; x++) {
               final int xs = xMap[x];
               final int xsMirror = (nx - xs) % nx;
               final int i1 = 2 * (ys * nx + xs);
               final int i2 = 2 * (ysMirror * nx + xsMirror);
               final int o = 2 * (y * p.width + x);
               plane[o] = (float) ((sp[i1] + sp[i2]) * window);
               plane[o + 1] = (float) ((sp[i1 + 1] - sp[i2 + 1]) * window);
            }
         }
      }

      // Transform along z and keep the central axial frequencies.
      final int[] zMap = PhaseTransferFunction2D.centralCropMap(nzFine, nzOut);
      final float scale = (float) (dz / directIntensity);
      final FloatFFT_1D fft1 = new FloatFFT_1D(nzFine);
      final float[] column = new float[2 * nzFine];
      final float[][] result = new float[nzOut][2 * nOut];
      for (int i = 0; i < 2 * nOut; i += 2) {
         for (int z = 0; z < nzFine; z++) {
            column[2 * z] = planes[z][i];
            column[2 * z + 1] = planes[z][i + 1];
         }
         fft1.complexForward(column);
         for (int z = 0; z < nzOut; z++) {
            result[z][i] = column[2 * zMap[z]] * scale;
            result[z][i + 1] = column[2 * zMap[z] + 1] * scale;
         }
      }
      return result;
   }

   /**
    * Reconstructs 3D phase from a stack with a given transfer function.
    *
    * @param stack slices, each height x width in row-major order
    * @param transferFunction result of {@link #computeTransferFunction} for
    *        this stack size and padding; not modified
    * @param height image height
    * @param width image width
    * @param zPadding the padding the transfer function was computed with
    * @param regularizationStrength Tikhonov parameter
    * @param apodizationRolloff raised-cosine roll-off fraction at the
    *        transverse Nyquist edge, 0 for none
    * @return phase in cycles per voxel, same shape as the stack
    */
   public static float[][] applyInverse(float[][] stack, float[][] transferFunction,
                                        int height, int width, int zPadding,
                                        double regularizationStrength,
                                        double apodizationRolloff) {
      final int nz = stack.length;
      final int nzPadded = nz + 2 * zPadding;
      final int n = height * width;
      if (transferFunction.length != nzPadded) {
         throw new IllegalArgumentException("Transfer function does not match the stack");
      }
      // Pad along z with mirrored slices (zeros when the padding exceeds the
      // stack), then normalize by the mean of the padded stack.
      final float[][] padded = new float[nzPadded][];
      for (int z = 0; z < nz; z++) {
         padded[zPadding + z] = stack[z];
      }
      if (zPadding > 0 && zPadding < nz) {
         for (int i = 0; i < zPadding; i++) {
            padded[i] = stack[zPadding - 1 - i];
            padded[zPadding + nz + i] = stack[nz - 1 - i];
         }
      }
      double mean = 0.0;
      for (float[] slice : padded) {
         if (slice != null) {
            if (slice.length != n) {
               throw new IllegalArgumentException("Unexpected image size");
            }
            double sliceSum = 0.0;
            for (float v : slice) {
               sliceSum += v;
            }
            mean += sliceSum;
         }
      }
      mean = Math.max(mean / ((double) nzPadded * n), 1e-12);
      final float invMean = (float) (1.0 / mean);
      final float[] data = new float[2 * nzPadded * n];
      for (int z = 0; z < nzPadded; z++) {
         final int base = 2 * z * n;
         final float[] slice = padded[z];
         for (int i = 0; i < n; i++) {
            data[base + 2 * i] = (slice == null ? 0.0f : slice[i] * invMean) - 1.0f;
         }
      }

      final FloatFFT_3D fft = new FloatFFT_3D(nzPadded, height, width);
      fft.complexForward(data);
      final double[] wy = PhaseTransferFunction2D.raisedCosineWindow(height,
            apodizationRolloff);
      final double[] wx = PhaseTransferFunction2D.raisedCosineWindow(width,
            apodizationRolloff);
      for (int z = 0; z < nzPadded; z++) {
         final float[] tf = transferFunction[z];
         final int base = 2 * z * n;
         for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
               final int i = 2 * (y * width + x);
               final double hr = tf[i];
               final double hi = tf[i + 1];
               // conj(H) / (|H|^2 + r)
               final double s = wy[y] * wx[x] / (hr * hr + hi * hi + regularizationStrength);
               final double fr = hr * s;
               final double fi = -hi * s;
               final double dr = data[base + i];
               final double di = data[base + i + 1];
               data[base + i] = (float) (fr * dr - fi * di);
               data[base + i + 1] = (float) (fr * di + fi * dr);
            }
         }
      }
      fft.complexInverse(data, true);

      final float[][] result = new float[nz][n];
      for (int z = 0; z < nz; z++) {
         final int base = 2 * (z + zPadding) * n;
         for (int i = 0; i < n; i++) {
            result[z][i] = data[base + 2 * i];
         }
      }
      return result;
   }

   /**
    * Convenience method: reconstructs 3D phase from a stack.
    *
    * @param stack slices, each height x width in row-major order
    * @param p parameters; nSlices must equal the number of slices
    * @param zPadding slices to pad at both ends of the stack
    * @param regularizationStrength Tikhonov parameter
    * @param apodizationRolloff roll-off fraction, 0 for none
    * @return phase in cycles per voxel, same shape as the stack
    */
   public static float[][] reconstruct(float[][] stack,
                                       PhaseTransferFunction2D.Parameters p, int zPadding,
                                       double regularizationStrength,
                                       double apodizationRolloff) {
      if (stack.length != p.nSlices) {
         throw new IllegalArgumentException("Number of slices does not match parameters");
      }
      return applyInverse(stack, computeTransferFunction(p, zPadding), p.height, p.width,
            zPadding, regularizationStrength, apodizationRolloff);
   }
}
