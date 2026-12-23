package org.micromanager.internal.pixelcalibrator;

import java.awt.geom.AffineTransform;

/**
 * Helper thread for pixel size calibration.
 *
 * @author nico
 */
public class CalibrationThread extends Thread {

   protected int progress_;
   protected AffineTransform result_ = null;

   synchronized int getProgress() {
      return progress_;
   }

   protected String report_ = null;

   AffineTransform getResult() {
      return result_;
   }

   /**
    * Additional, human-readable information about the calibration
    * (for instance, results of verification steps).
    *
    * @return report text or null when there is nothing to report.
    */
   String getReport() {
      return report_;
   }

}
