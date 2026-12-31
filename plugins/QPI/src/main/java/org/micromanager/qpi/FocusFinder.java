package org.micromanager.qpi;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import org.jtransforms.fft.FloatFFT_2D;

/**
 * Finds the in-focus slice of a brightfield defocus stack.
 *
 * <p>Java port of waveorder's {@code z_focus_offset: auto}
 * (waveorder/api/phase.py, resolve_z_focus_offset): 3D phase is reconstructed
 * on a few crops that contain structure, each slice of each reconstruction is
 * scored by its power at intermediate spatial frequencies, and the median of
 * the sharpest slices is taken as the focus.  Using several spread-out crops
 * keeps a bright piece of debris in another focal plane from deciding the
 * outcome.</p>
 *
 * <p>This class has no Micro-Manager dependencies.</p>
 */
public final class FocusFinder {
   /** Side of the square crops, in pixels. */
   public static final int CROP_SIZE = 512;

   private FocusFinder() {
   }

   /**
    * Outcome of a focus search.
    */
   public static final class Result {
      /** In-focus slice relative to the middle slice (index nSlices / 2). */
      public final int zFocusOffset;
      /** In-focus slice index, counting from 0. */
      public final int focusSlice;
      /** Sharpest slice found in each crop. */
      public final int[] focusSlicePerCrop;

      Result(int zFocusOffset, int focusSlice, int[] focusSlicePerCrop) {
         this.zFocusOffset = zFocusOffset;
         this.focusSlice = focusSlice;
         this.focusSlicePerCrop = focusSlicePerCrop;
      }
   }

   /**
    * Locates the square crop with the largest intensity variance inside a
    * region of the stack, on a half-overlapping grid of candidates.
    *
    * @return {y0, x0, size} in coordinates of the full image
    */
   static int[] selectCrop(float[][] stack, int width, int yLo, int yHi, int xLo, int xHi,
                           int cropSize) {
      final int regionH = yHi - yLo;
      final int regionW = xHi - xLo;
      final int size = Math.min(cropSize, Math.min(regionH, regionW));
      if (size >= regionH && size >= regionW) {
         return new int[] {yLo, xLo, size};
      }
      // Integral images of the sum and the sum of squares over all slices.
      final double[][] sums = new double[regionH + 1][regionW + 1];
      final double[][] squares = new double[regionH + 1][regionW + 1];
      for (int y = 0; y < regionH; y++) {
         double rowSum = 0.0;
         double rowSquares = 0.0;
         for (int x = 0; x < regionW; x++) {
            final int i = (yLo + y) * width + xLo + x;
            for (float[] slice : stack) {
               final double v = slice[i];
               rowSum += v;
               rowSquares += v * v;
            }
            sums[y + 1][x + 1] = sums[y][x + 1] + rowSum;
            squares[y + 1][x + 1] = squares[y][x + 1] + rowSquares;
         }
      }
      final int step = Math.max(size / 2, 1);
      final int[] yStarts = starts(regionH, size, step);
      final int[] xStarts = starts(regionW, size, step);
      final double count = (double) stack.length * size * size;
      double best = Double.NEGATIVE_INFINITY;
      int bestY = 0;
      int bestX = 0;
      for (int y0 : yStarts) {
         for (int x0 : xStarts) {
            final double mean = windowTotal(sums, y0, x0, size) / count;
            final double variance = windowTotal(squares, y0, x0, size) / count - mean * mean;
            if (variance > best) {
               best = variance;
               bestY = y0;
               bestX = x0;
            }
         }
      }
      return new int[] {yLo + bestY, xLo + bestX, size};
   }

   private static int[] starts(int extent, int size, int step) {
      final TreeSet<Integer> set = new TreeSet<>();
      final int last = extent - size;
      for (int s = 0; s <= last; s += step) {
         set.add(s);
      }
      set.add(last);
      final int[] result = new int[set.size()];
      int i = 0;
      for (int s : set) {
         result[i++] = s;
      }
      return result;
   }

   private static double windowTotal(double[][] integral, int y0, int x0, int size) {
      return integral[y0 + size][x0 + size] - integral[y0][x0 + size]
            - integral[y0 + size][x0] + integral[y0][x0];
   }

   /**
    * Crops used for scoring: the most structured crop of each image quadrant
    * and of the central region, without duplicates.
    *
    * @return list of {y0, x0, size}
    */
   static List<int[]> selectScoringCrops(float[][] stack, int height, int width) {
      final int[][] regions = {
         {0, height / 2, 0, width / 2},
         {0, height / 2, width / 2, width},
         {height / 2, height, 0, width / 2},
         {height / 2, height, width / 2, width},
         {height / 4, height / 4 + height / 2, width / 4, width / 4 + width / 2},
      };
      final List<int[]> crops = new ArrayList<>();
      for (int[] r : regions) {
         if (r[1] - r[0] < 1 || r[3] - r[2] < 1) {
            continue;
         }
         final int[] crop = selectCrop(stack, width, r[0], r[1], r[2], r[3], CROP_SIZE);
         boolean duplicate = false;
         for (int[] c : crops) {
            duplicate = duplicate || Arrays.equals(c, crop);
         }
         if (!duplicate) {
            crops.add(crop);
         }
      }
      return crops;
   }

   /**
    * Sum of the spectral amplitude of an image between 1/8 and 1/4 of the
    * detection cutoff frequency.  High for sharp, structured images.
    */
   static double midbandPower(float[] image, int height, int width, FloatFFT_2D fft,
                              double naDetection, double wavelengthUm,
                              double pixelSizeUm) {
      final float[] work = new float[2 * height * width];
      for (int i = 0; i < height * width; i++) {
         work[2 * i] = image[i];
      }
      fft.complexForward(work);
      final double cutoff = 2.0 * naDetection / wavelengthUm;
      final double lo = 0.125 * cutoff;
      final double hi = 0.25 * cutoff;
      double sum = 0.0;
      for (int y = 0; y < height; y++) {
         final double fy = PhaseTransferFunction2D.fftFreq(y, height, pixelSizeUm);
         for (int x = 0; x < width; x++) {
            final double fx = PhaseTransferFunction2D.fftFreq(x, width, pixelSizeUm);
            final double fr = Math.sqrt(fx * fx + fy * fy);
            if (fr > lo && fr < hi) {
               final int i = 2 * (y * width + x);
               sum += Math.hypot(work[i], work[i + 1]);
            }
         }
      }
      return sum;
   }

   /**
    * Finds the in-focus slice.
    *
    * @param stack slices, each p.height x p.width in row-major order
    * @param p parameters of the stack; zFocusOffset is not used
    * @param regularizationStrength Tikhonov parameter of the reconstruction
    * @param apodizationRolloff roll-off fraction of the reconstruction
    * @return the focus position
    */
   public static Result findFocus(float[][] stack, PhaseTransferFunction2D.Parameters p,
                                  double regularizationStrength,
                                  double apodizationRolloff) {
      final int nz = stack.length;
      if (nz != p.nSlices) {
         throw new IllegalArgumentException("Number of slices does not match parameters");
      }
      if (nz == 1) {
         return new Result(0, 0, new int[0]);
      }
      // Enough z padding to keep wrap-around from biasing the per-slice score.
      final int zPadding = nz / 2;
      final List<int[]> crops = selectScoringCrops(stack, p.height, p.width);
      final int[] focusSlices = new int[crops.size()];
      float[][] transferFunction = null;
      int tfSize = -1;
      FloatFFT_2D fft = null;
      for (int c = 0; c < crops.size(); c++) {
         final int y0 = crops.get(c)[0];
         final int x0 = crops.get(c)[1];
         final int size = crops.get(c)[2];
         if (size != tfSize) {
            transferFunction = PhaseTransferFunction3D.computeTransferFunction(
                  new PhaseTransferFunction2D.Parameters(size, size, nz, p.pixelSizeUm,
                        p.zStepUm, p.wavelengthUm, p.refractiveIndex, p.naDetection,
                        p.naIllumination, 0.0, p.invertPhaseContrast, p.tiltZenithRad,
                        p.tiltAzimuthRad), zPadding);
            fft = new FloatFFT_2D(size, size);
            tfSize = size;
         }
         final float[][] crop = new float[nz][size * size];
         for (int z = 0; z < nz; z++) {
            for (int y = 0; y < size; y++) {
               System.arraycopy(stack[z], (y0 + y) * p.width + x0, crop[z], y * size, size);
            }
         }
         final float[][] phase = PhaseTransferFunction3D.applyInverse(crop, transferFunction,
               size, size, zPadding, regularizationStrength, apodizationRolloff);
         double best = Double.NEGATIVE_INFINITY;
         for (int z = 0; z < nz; z++) {
            final double power = midbandPower(phase[z], size, size, fft, p.naDetection,
                  p.wavelengthUm, p.pixelSizeUm);
            if (power > best) {
               best = power;
               focusSlices[c] = z;
            }
         }
      }
      // Median; for an even number of crops the mean of the middle two,
      // rounded towards zero.
      final int[] sorted = focusSlices.clone();
      Arrays.sort(sorted);
      final int m = sorted.length;
      final int focus = m % 2 == 1 ? sorted[m / 2] : (sorted[m / 2 - 1] + sorted[m / 2]) / 2;
      return new Result(focus - nz / 2, focus, focusSlices);
   }
}
