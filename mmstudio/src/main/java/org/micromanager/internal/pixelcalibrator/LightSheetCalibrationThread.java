///////////////////////////////////////////////////////////////////////////////
//PROJECT:       Micro-Manager
//SUBSYSTEM:     mmstudio
//-----------------------------------------------------------------------------
//
// AUTHOR:       Nico Stuurman, 2026
//
// COPYRIGHT:    Regents of the University of California, 2026
//
// LICENSE:      This file is distributed under the BSD license.
//               License text is included with the source distribution.
//
//               This file is distributed in the hope that it will be useful,
//               but WITHOUT ANY WARRANTY; without even the implied warranty
//               of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
//
//               IN NO EVENT SHALL THE COPYRIGHT OWNER OR
//               CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT,
//               INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES.

package org.micromanager.internal.pixelcalibrator;

import ij.process.ImageProcessor;
import java.awt.geom.AffineTransform;
import java.awt.geom.Point2D;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.micromanager.Studio;
import org.micromanager.internal.utils.AffineUtils;
import org.micromanager.internal.utils.MathFunctions;
import org.micromanager.internal.utils.ReportingUtils;

/**
 * Automated pixel calibration for (single objective) light sheet microscopes
 * that image a sheet tilted with respect to the XY stage plane.
 *
 * <p>One camera axis (the one whose dx/dz or dy/dz is zero) lies in the plane of the
 * XY stage.  That axis is calibrated by moving the XY stage along it, which yields
 * the pixel size and the rotation between camera and stage.</p>
 *
 * <p>Moving the XY stage along the other (tilted) axis, or moving the Z stage alone,
 * moves the sample out of the light sheet.  Therefore, the tilted axis is measured
 * with combined XY and Z stage moves: the XY stage is moved in doubling steps along
 * the tilted axis, and at each step the Z position is searched for which the image
 * best matches the reference image (i.e. the object is back in the sheet).  This
 * yields the ratio of Z to XY movement within the sheet (the tangent of the angle
 * between sheet and stage), the pixel size along the tilted axis (from the distance
 * travelled within the sheet), and the direction of the tilted axis in the image.
 * The search starts from the dx/dz or dy/dz ratio in the pixel size settings.</p>
 */
public class LightSheetCalibrationThread extends AutomaticCalibrationThread {
   // Maximum deviation from perpendicular (degrees) accepted for the tilted axis
   private static final double MAX_ANGLE_DEVIATION_DEG = 20.0;
   // Relative difference that triggers a warning
   private static final double WARNING_THRESHOLD = 0.1;
   private static final double MAX_Z_TRAVEL_UM = 200.0;
   // Expected image shift (pixels) of the first combined step
   private static final double FIRST_SHIFT_PX = 12.0;
   private static final int MAX_COMBINED_STEPS = 8;
   // Final fits use Z-searched steps at least 1/FIT_STEP_RANGE of the largest step
   // (with doubling steps, that is the largest 3 steps)
   private static final double FIT_STEP_RANGE = 4.0;
   // Z search parameters
   private static final double MIN_Z_WINDOW_UM = 2.0;
   private static final double MIN_Z_STEP_UM = 0.25;
   private static final int COARSE_HALF_POINTS = 4;
   private static final int FINE_HALF_POINTS = 3;
   private static final int MAX_WINDOW_EXTENSIONS = 4;
   // Minimum correlation coefficient for a step to be accepted
   private static final double MIN_CORRELATION = 0.5;

   private final String zDrive_;
   private final boolean inPlaneIsX_;
   private final double ratio_;   // non-zero dx/dz or dy/dz
   private final int handednessHint_;  // sign of determinant of previous affine, or 0
   private Double z0_;

   private static class ZSample {
      final double z;
      final Point2D.Double d;
      final double r;

      ZSample(double z, Point2D.Double d, double r) {
         this.z = z;
         this.d = d;
         this.r = r;
      }
   }

   /**
    * Constructor.
    *
    * @param app Studio instance
    * @param dialog Calling dialog
    * @param zDrive Name of the Z stage perpendicular to the XY stage
    * @param dxdz dx/dz of the current pixel size configuration
    * @param dydz dy/dz of the current pixel size configuration
    * @param handednessHint Sign of the determinant of the currently known affine
    *                       transform (or 0 when unknown).  Used when the direction of
    *                       the tilted axis can not be determined.
    */
   LightSheetCalibrationThread(Studio app, PixelCalibratorDialog dialog, String zDrive,
                               double dxdz, double dydz, int handednessHint) {
      super(app, dialog);
      zDrive_ = zDrive;
      inPlaneIsX_ = dxdz == 0.0;
      ratio_ = inPlaneIsX_ ? dydz : dxdz;
      handednessHint_ = handednessHint;
   }

   @Override
   protected void cleanup() {
      super.cleanup();
      try {
         if (z0_ != null) {
            core_.setPosition(zDrive_, z0_);
         }
         if (xy0_ != null) {
            core_.setXYPosition(xy0_.x, xy0_.y);
         }
      } catch (Exception ex) {
         ReportingUtils.logError(ex, "Failed to return stages to start position");
      }
   }

   private double zLimit() {
      return Math.min(dialog_.safeTravelRadius() / 10.0, MAX_Z_TRAVEL_UM);
   }

   /**
    * Moves XY and Z stage, snaps an image, finds the reference image in it, and
    * determines how well it matches.
    *
    * @return The sample, or null when the position is outside the safety limits.
    */
   private ZSample sampleAt(double xs, double ys, double z, Point2D.Double dPred)
         throws InterruptedException, CalibrationFailedException {
      if (Thread.interrupted()) {
         throw new InterruptedException();
      }
      if (Math.abs(z - z0_) > zLimit()
            || xy0_.distance(xs, ys) > dialog_.safeTravelRadius() / 2.0) {
         return null;
      }
      ImageProcessor snap;
      try {
         core_.setXYPosition(xs, ys);
         core_.setPosition(zDrive_, z);
         core_.waitForDevice(core_.getXYStageDevice());
         core_.waitForDevice(zDrive_);
         core_.sleep(100);
         snap = snapAndDisplay();
      } catch (Exception ex) {
         ReportingUtils.logError(ex);
         throw new CalibrationFailedException(ex.getMessage());
      }
      // Do not display cross-correlations (even in debug mode): there are far too many
      Point2D.Double d = measureDisplacement(snap, new Point2D.Double(dPred.x, dPred.y),
            false);
      double r = correlationAt(snap, d);
      core_.logMessage("Light sheet calibration: XY " + xs + ", " + ys + ", Z " + z
            + ": d = " + d + ", r = " + r, true);
      return new ZSample(z, d, r);
   }

   private static ZSample best(List<ZSample> samples) {
      ZSample best = null;
      for (ZSample s : samples) {
         if (s != null && (best == null || s.r > best.r)) {
            best = s;
         }
      }
      return best;
   }

   /**
    * At a given XY position, finds the Z position where the image best matches
    * the reference image.  Does a coarse search around the predicted Z (extending
    * the search window when the best match is at its edge), followed by a fine search
    * and parabolic interpolation of the correlation coefficient.
    */
   private ZSample findBestZ(double xs, double ys, double zPred, double window,
                             Point2D.Double dPred)
         throws InterruptedException, CalibrationFailedException {
      final double coarse = Math.max(MIN_Z_STEP_UM, window / COARSE_HALF_POINTS);
      List<ZSample> samples = new ArrayList<>();
      int lo = -COARSE_HALF_POINTS;
      int hi = COARSE_HALF_POINTS;
      for (int j = lo; j <= hi; j++) {
         samples.add(sampleAt(xs, ys, zPred + j * coarse, dPred));
      }
      ZSample best = best(samples);
      if (best == null) {
         return null;
      }
      // extend the window when the best match is at its edge
      for (int ext = 0; ext < MAX_WINDOW_EXTENSIONS; ext++) {
         int bestIndex = (int) Math.round((best.z - zPred) / coarse);
         if (bestIndex == lo) {
            for (int j = lo - 1; j >= lo - COARSE_HALF_POINTS; j--) {
               samples.add(sampleAt(xs, ys, zPred + j * coarse, dPred));
            }
            lo -= COARSE_HALF_POINTS;
         } else if (bestIndex == hi) {
            for (int j = hi + 1; j <= hi + COARSE_HALF_POINTS; j++) {
               samples.add(sampleAt(xs, ys, zPred + j * coarse, dPred));
            }
            hi += COARSE_HALF_POINTS;
         } else {
            break;
         }
         best = best(samples);
      }

      // fine search around the best coarse position
      final double fine = coarse / (FINE_HALF_POINTS + 1);
      final ZSample[] fineSamples = new ZSample[2 * FINE_HALF_POINTS + 1];
      for (int j = -FINE_HALF_POINTS; j <= FINE_HALF_POINTS; j++) {
         fineSamples[j + FINE_HALF_POINTS] = j == 0 ? best
               : sampleAt(xs, ys, best.z + j * fine, dPred);
      }
      int maxIndex = FINE_HALF_POINTS;
      for (int i = 0; i < fineSamples.length; i++) {
         if (fineSamples[i] != null && fineSamples[i].r > fineSamples[maxIndex].r) {
            maxIndex = i;
         }
      }
      ZSample fineBest = fineSamples[maxIndex];
      if (maxIndex > 0 && maxIndex < fineSamples.length - 1
            && fineSamples[maxIndex - 1] != null && fineSamples[maxIndex + 1] != null) {
         final double rm = fineSamples[maxIndex - 1].r;
         final double r0 = fineBest.r;
         final double rp = fineSamples[maxIndex + 1].r;
         final double denominator = rm - 2.0 * r0 + rp;
         if (denominator < 0.0) {
            final double offset = 0.5 * (rm - rp) / denominator * fine;
            if (Math.abs(offset) > fine / 10.0) {
               ZSample interpolated = sampleAt(xs, ys, fineBest.z + offset, dPred);
               if (interpolated != null && interpolated.r >= fineBest.r) {
                  fineBest = interpolated;
               }
            }
         }
      }
      return fineBest;
   }

   /**
    * Least squares fit (through the origin) of the Z offset versus the XY offset.
    * Only uses Z-searched steps whose XY offset is at least minStep.
    */
   private double fitRatio(List<Double> stepsXY, List<ZSample> samples,
                           List<Boolean> searched, double minStep) {
      double sxz = 0.0;
      double sxx = 0.0;
      for (int j = 0; j < stepsXY.size(); j++) {
         if (searched.get(j) && stepsXY.get(j) >= minStep) {
            sxz += stepsXY.get(j) * (samples.get(j).z - z0_);
            sxx += stepsXY.get(j) * stepsXY.get(j);
         }
      }
      return sxx > 0.0 ? sxz / sxx : ratio_;
   }

   /**
    * Moves the object to (about) 80% towards each of the four image corners using
    * combined XY and Z moves, finds the Z position where it is in focus, and fits an
    * affine transform (pixel -> XY stage motion) to the result.  Results are only
    * added to the report.
    *
    * @param saved        Affine transform that will be returned by the calibration
    * @param a            XY stage displacement (um) per pixel along u
    * @param u            Unit vector (camera) of the in-plane axis
    * @param v            Unit vector (camera) of the tilted axis
    * @param eOther       Unit vector (stage) of the tilted stage axis
    * @param stagePerPixel Measured XY stage displacement along eOther per pixel along v
    * @param k            Measured ratio of Z to XY displacement within the sheet
    * @param report       Report to append results to
    */
   private void measureCorners(AffineTransform saved, Point2D.Double a, Point2D.Double u,
                               Point2D.Double v, Point2D.Double eOther, double stagePerPixel,
                               double k, StringBuilder report)
         throws InterruptedException, CalibrationFailedException {
      final String um = "\u00B5m";
      final double fx = 0.8 * (w - sideSmall) / 2.0;
      final double fy = 0.8 * (h - sideSmall) / 2.0;
      final double[][] corners = {{fx, -fy}, {-fx, -fy}, {-fx, fy}, {fx, fy}};
      final Map<Point2D.Double, Point2D.Double> pointPairs = new HashMap<>();
      pointPairs.put(new Point2D.Double(0.0, 0.0), new Point2D.Double(x, y));
      report.append(String.format("Corner test (object moved to 80%% of the way to each "
            + "image corner):\n"));
      report.append(String.format("   target (pixels)    found (pixels)    Z (%s)   "
            + "Z - predicted (%s)   correlation   XY error of saved affine (%s)\n",
            um, um, um));
      for (double[] corner : corners) {
         // measureDisplacement reports the reference image at (center - d)
         final Point2D.Double dTarget = new Point2D.Double(-corner[0], -corner[1]);
         final double alongU = dot(dTarget, u);
         final double alongV = dot(dTarget, v);
         final double sx = a.x * alongU + eOther.x * stagePerPixel * alongV;
         final double sy = a.y * alongU + eOther.y * stagePerPixel * alongV;
         final double tilted = sx * eOther.x + sy * eOther.y;
         final double zPred = z0_ + k * tilted;
         final double window = Math.max(MIN_Z_WINDOW_UM, 0.15 * Math.abs(k * tilted));
         final ZSample s = findBestZ(x + sx, y + sy, zPred, window, dTarget);
         incrementProgress();
         if (s == null || s.r < MIN_CORRELATION) {
            report.append(String.format("   (%6.0f, %6.0f)   %s\n", corner[0], corner[1],
                  s == null ? "skipped: stage safety limit"
                        : String.format("skipped: poor image match (correlation %.2f)", s.r)));
            continue;
         }
         pointPairs.put(s.d, new Point2D.Double(x + sx, y + sy));
         final Point2D.Double predicted = (Point2D.Double) saved.transform(s.d, null);
         final double xyError = predicted.distance(sx, sy);
         report.append(String.format("   (%6.0f, %6.0f)   (%6.1f, %6.1f)   %8.2f   %8.2f   "
                     + "%6.3f   %8.2f\n", corner[0], corner[1], -s.d.x, -s.d.y,
               s.z - z0_, s.z - zPred, s.r, xyError));
      }
      if (pointPairs.size() < 4) {
         report.append("Too few corners measured to fit an affine transform.\n");
         return;
      }
      AffineTransform fit = MathFunctions.generateAffineTransformFromPointPairs(pointPairs);
      double[] m = new double[6];
      fit.getMatrix(m);
      fit = new AffineTransform(m[0], m[1], m[2], m[3], 0.0, 0.0);
      final double[] fitM = AffineUtils.affineToMeasurements(fit);
      final double[] savedM = AffineUtils.affineToMeasurements(saved);
      report.append(String.format("Corner fit (XY stage motion per pixel, not saved): "
                  + "XScale=%.4f YScale=%.4f Rotation=%.2f deg Shear=%.4f\n",
            fitM[0], fitM[1], fitM[2], fitM[3]));
      report.append(String.format("Saved affine:                                      "
                  + "XScale=%.4f YScale=%.4f Rotation=%.2f deg Shear=%.4f\n",
            savedM[0], savedM[1], savedM[2], savedM[3]));
      final double cosAngle = Math.cos(Math.atan(Math.abs(k)));
      final double tiltedScaleRatio = inPlaneIsX_
            ? Math.abs(fitM[1] / fitM[0]) : Math.abs(fitM[0] / fitM[1]);
      report.append(String.format("Corner fit tilted/in-plane scale ratio: %.4f "
            + "(cos of measured sheet angle: %.4f).\n", tiltedScaleRatio, cosAngle));
   }

   private boolean predictedOutOfView(Point2D.Double d) {
      return (2.0 * d.x + sideSmall / 2.0) >= w / 2.0
            || (2.0 * d.y + sideSmall / 2.0) >= h / 2.0
            || (2.0 * d.x - sideSmall / 2.0) < -(w / 2.0)
            || (2.0 * d.y - sideSmall / 2.0) < -(h / 2.0);
   }

   private static double dot(Point2D.Double a, Point2D.Double b) {
      return a.x * b.x + a.y * b.y;
   }

   private static double norm(Point2D.Double a) {
      return Math.sqrt(dot(a, a));
   }

   @Override
   protected AffineTransform runCalibration(boolean simulation)
         throws InterruptedException, CalibrationFailedException {
      if (simulation) {
         throw new CalibrationFailedException(
               "Simulation is not supported for light sheet calibration");
      }
      try {
         xy0_ = core_.getXYStagePosition();
         z0_ = core_.getPosition(zDrive_);
      } catch (Exception e) {
         throw new CalibrationFailedException(e.getMessage());
      }
      index_ = 0;
      StringBuilder report = new StringBuilder();
      final String um = "\u00B5m";
      final String inPlaneStage = inPlaneIsX_ ? "X" : "Y";
      final String tiltedStage = inPlaneIsX_ ? "Y" : "X";
      final String tiltedAxis = inPlaneIsX_ ? "y" : "x";

      setupReference(false);

      // 1. In-plane axis: regular doubling search along one stage axis
      PointPair pp = runSearch(inPlaneIsX_ ? 0.1 : 0.0, inPlaneIsX_ ? 0.0 : 0.1, false);
      final Point2D.Double dIn = pp.getFirst();
      final Point2D.Double sIn = new Point2D.Double(pp.getSecond().x - x, pp.getSecond().y - y);
      final double dInNorm = norm(dIn);
      if (dInNorm < 1.0 || norm(sIn) == 0.0) {
         throw new CalibrationFailedException("No image displacement detected when moving the "
               + inPlaneStage + " stage.");
      }
      // u: unit vector (camera) of the in-plane axis; a: stage um per pixel along u
      final Point2D.Double u = new Point2D.Double(dIn.x / dInNorm, dIn.y / dInNorm);
      final Point2D.Double a = new Point2D.Double(sIn.x / dInNorm, sIn.y / dInNorm);
      final double pixelSize = norm(a);
      // v: unit vector (camera) perpendicular to u
      final Point2D.Double v = new Point2D.Double(-u.y, u.x);
      // unit vector (stage) of the tilted stage axis
      final Point2D.Double eOther = inPlaneIsX_
            ? new Point2D.Double(0.0, 1.0) : new Point2D.Double(1.0, 0.0);
      report.append(String.format("Pixel size from %s stage moves: %.4f %s/pixel\n",
            inPlaneStage, pixelSize, um));
      boolean cameraAxisMatches = inPlaneIsX_
            ? Math.abs(u.x) >= Math.abs(u.y) : Math.abs(u.y) >= Math.abs(u.x);
      if (!cameraAxisMatches) {
         report.append(String.format("WARNING: %s stage moves shift the image mostly along "
                     + "the camera %s axis, whereas d%s/dz is 0.\n",
               inPlaneStage, tiltedAxis, inPlaneIsX_ ? "x" : "y"));
      }
      setProgress(10);

      // 2. Tilted axis: combined XY and Z moves that keep the sample in the sheet
      try {
         core_.setXYPosition(x, y);
         core_.waitForDevice(core_.getXYStageDevice());
      } catch (Exception ex) {
         throw new CalibrationFailedException(ex.getMessage());
      }
      recutReference();
      final List<Double> stepsXY = new ArrayList<>();
      final List<ZSample> stepSamples = new ArrayList<>();
      // false for tracking-only steps (no Z search, not used in the fits)
      final List<Boolean> stepSearched = new ArrayList<>();
      double k = ratio_;   // current estimate of dZ / d(XY) within the sheet
      boolean kMeasured = false;
      double dxy = FIRST_SHIFT_PX * pixelSize;
      Point2D.Double dPrev = new Point2D.Double(0.0, 0.0);
      String stopReason = null;
      for (int i = 0; i < MAX_COMBINED_STEPS; i++) {
         if (i > 0 && predictedOutOfView(dPrev)) {
            break;
         }
         if (Math.abs(k * dxy) > zLimit()) {
            stopReason = String.format("Z safety limit (%.1f %s) reached", zLimit(), um);
            break;
         }
         final Point2D.Double dPred = new Point2D.Double(2.0 * dPrev.x, 2.0 * dPrev.y);
         final double window = Math.max(MIN_Z_WINDOW_UM,
               (kMeasured ? 0.15 : 0.5) * Math.abs(k * dxy));
         final double xs = x + eOther.x * dxy;
         final double ys = y + eOther.y * dxy;
         // As long as the expected Z offset is within the sheet thickness (Z resolution),
         // a Z search can not give useful information.  Only track the image.
         final boolean search = kMeasured || Math.abs(k * dxy) >= MIN_Z_WINDOW_UM;
         ZSample s = search ? findBestZ(xs, ys, z0_ + k * dxy, window, dPred)
               : sampleAt(xs, ys, z0_ + k * dxy, dPred);
         incrementProgress();
         if (s == null) {
            stopReason = "stage safety limit reached";
            break;
         }
         if (s.r < MIN_CORRELATION) {
            stopReason = String.format("poor image match (correlation %.2f) at %s = %.1f %s",
                  s.r, tiltedStage, dxy, um);
            break;
         }
         stepsXY.add(dxy);
         stepSamples.add(s);
         stepSearched.add(search);
         if (search && Math.abs(s.z - z0_) > MIN_Z_WINDOW_UM) {
            kMeasured = true;
         }
         if (kMeasured) {
            // running estimate used to predict the next step
            k = fitRatio(stepsXY, stepSamples, stepSearched, 0.0);
         }
         dPrev = s.d;
         dxy *= 2.0;
      }
      setProgress(20);

      int sign = 0;
      // measured XY stage displacement (um, along eOther) per pixel along v; null if unknown
      Double tiltedStagePerPixel = null;
      if (stepSamples.isEmpty()) {
         report.append(String.format("WARNING: combined %s/Z search failed (%s).\n",
               tiltedStage, stopReason == null ? "no usable steps" : stopReason));
      } else {
         report.append(String.format("Combined %s/Z moves (start ratio %.4f from "
               + "d%s/dz):\n", tiltedStage, ratio_, tiltedAxis));
         // Z resolution is much worse than XY resolution: only use the largest Z-searched
         // steps (within a factor FIT_STEP_RANGE of the largest) for the final results.
         double maxSearched = 0.0;
         for (int j = 0; j < stepsXY.size(); j++) {
            if (stepSearched.get(j)) {
               maxSearched = Math.max(maxSearched, stepsXY.get(j));
            }
         }
         final double minFitStep = maxSearched / FIT_STEP_RANGE;
         if (kMeasured) {
            k = fitRatio(stepsXY, stepSamples, stepSearched, minFitStep);
         }
         report.append(String.format("   %s (%s)   Z (%s)   shift (pixels)   correlation   "
               + "use\n", tiltedStage, um, um));
         double sumLL = 0.0;
         double sumLD = 0.0;
         double sumXV = 0.0;
         double sumVV = 0.0;
         for (int j = 0; j < stepSamples.size(); j++) {
            final ZSample s = stepSamples.get(j);
            final double dz = s.z - z0_;
            final boolean used = stepSearched.get(j) && stepsXY.get(j) >= minFitStep;
            if (used) {
               final double lengthInSheet =
                     Math.sqrt(stepsXY.get(j) * stepsXY.get(j) + dz * dz);
               sumLL += lengthInSheet * lengthInSheet;
               sumLD += lengthInSheet * norm(s.d);
               sumXV += stepsXY.get(j) * dot(s.d, v);
               sumVV += dot(s.d, v) * dot(s.d, v);
            }
            report.append(String.format("   %8.2f   %8.2f   %8.1f   %6.3f   %s\n",
                  stepsXY.get(j), dz, norm(s.d), s.r,
                  used ? "fit" : (stepSearched.get(j) ? "-" : "track")));
         }
         if (stopReason != null) {
            report.append("Search stopped early: ").append(stopReason).append(".\n");
         }
         if (sumVV > 0.0 && kMeasured) {
            tiltedStagePerPixel = sumXV / sumVV;
         }
         final ZSample last = stepSamples.get(stepSamples.size() - 1);
         if (!kMeasured) {
            report.append(String.format("WARNING: Z offsets stayed below %.1f %s; the Z/%s "
                  + "ratio could not be measured.\n", MIN_Z_WINDOW_UM, um, tiltedStage));
         } else {
            final double angle = Math.toDegrees(Math.atan(Math.abs(k)));
            report.append(String.format("Measured dZ/d%s within the sheet: %.4f (angle between "
                        + "sheet and stage plane: %.1f deg).\n",
                  tiltedStage, k, angle));
            report.append(String.format("Current d%s/dz setting: %.4f (atan: %.1f deg); "
                        + "difference in magnitude %.1f%%.\n", tiltedAxis, ratio_,
                  Math.toDegrees(Math.atan(Math.abs(ratio_))),
                  (Math.abs(k) / Math.abs(ratio_) - 1.0) * 100.0));
            if (Math.abs(Math.abs(k) / Math.abs(ratio_) - 1.0) > WARNING_THRESHOLD) {
               report.append(String.format("NOTE: measured ratio differs by more than "
                     + "%.0f%% from d%s/dz.  The measured value (in Z stage travel) depends on "
                     + "the refractive index\n   mismatch between mounting and immersion "
                     + "medium, so a difference is expected when the sample medium differs\n"
                     + "   from the one used to determine d%s/dz.\n",
                     WARNING_THRESHOLD * 100.0, tiltedAxis, tiltedAxis));
            }
            if (Math.signum(k) != Math.signum(ratio_)) {
               report.append(String.format("NOTE: sign of the measured ratio differs from "
                     + "d%s/dz.\n", tiltedAxis));
            }
         }
         if (sumLD > 0.0) {
            final double tiltedPixelSize = sumLL / sumLD;
            final double diff = tiltedPixelSize / pixelSize - 1.0;
            report.append(String.format("Pixel size along tilted axis (within the sheet): "
                        + "%.4f %s/pixel (%.1f%% difference from %s axis).\n",
                  tiltedPixelSize, um, diff * 100.0, inPlaneStage));
            if (Math.abs(diff) > WARNING_THRESHOLD) {
               report.append(String.format("WARNING: pixel sizes differ by more than %.0f%%.\n",
                     WARNING_THRESHOLD * 100.0));
            }
         }
         // direction of the tilted axis in the image
         final double lastNorm = norm(last.d);
         final double maxCos = Math.sin(Math.toRadians(MAX_ANGLE_DEVIATION_DEG));
         if (lastNorm > 2.0 && Math.abs(dot(last.d, u)) / lastNorm < maxCos) {
            sign = (int) Math.signum(dot(last.d, v));
         } else {
            report.append(String.format("WARNING: image shift (%.1f, %.1f pixels) of combined "
                  + "moves is not perpendicular to the in-plane axis.\n", last.d.x, last.d.y));
         }
      }
      if (sign == 0) {
         // determine sign from previous affine transform if possible, otherwise non-mirrored
         int wantedDet = handednessHint_ != 0 ? handednessHint_ : 1;
         double detPlus = a.x * (pixelSize * eOther.y) - a.y * (pixelSize * eOther.x);
         sign = Math.signum(detPlus) == wantedDet ? 1 : -1;
         report.append(String.format("WARNING: direction of tilted axis could not be "
               + "determined; assumed %s.\n",
               handednessHint_ != 0 ? "same handedness as previous calibration"
                     : "a non-mirrored image"));
      }

      // 3. Build affine transform (pixel -> stage), isotropic pixel size
      final Point2D.Double b = new Point2D.Double(sign * pixelSize * eOther.x,
            sign * pixelSize * eOther.y);
      // A = a u^T + b v^T
      final double m00 = a.x * u.x + b.x * v.x;
      final double m01 = a.x * u.y + b.x * v.y;
      final double m10 = a.y * u.x + b.y * v.x;
      final double m11 = a.y * u.y + b.y * v.y;
      final AffineTransform result = new AffineTransform(m00, m10, m01, m11, 0.0, 0.0);
      ReportingUtils.logMessage("Light sheet calibration affine: " + result);

      // 4. Report only: place the object near the image corners with combined moves
      if (tiltedStagePerPixel != null) {
         measureCorners(result, a, u, v, eOther, tiltedStagePerPixel, k, report);
      }
      report_ = report.toString();

      // 5. Return to start
      try {
         core_.setPosition(zDrive_, z0_);
         core_.setXYPosition(xy0_.x, xy0_.y);
         core_.waitForDevice(zDrive_);
         core_.waitForDevice(core_.getXYStageDevice());
         studio_.live().snap(true);
      } catch (Exception e) {
         throw new CalibrationFailedException(e.getMessage());
      }
      overlay_.setVisible(false);
      if (liveWin_ != null) {
         liveWin_.setCustomTitle("Preview");
         liveWin_.removeOverlay(overlay_);
      }
      return result;
   }
}
