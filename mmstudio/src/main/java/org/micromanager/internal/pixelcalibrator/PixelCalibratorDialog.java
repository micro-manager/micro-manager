///////////////////////////////////////////////////////////////////////////////
//PROJECT:       Micro-Manager
//SUBSYSTEM:     mmstudio
//-----------------------------------------------------------------------------
//
// AUTHOR:       Arthur Edelstein, 2010
//               Nico Stuurman, 2018
//
// COPYRIGHT:    Regents of the University of California, 2010-2018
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

import com.google.common.eventbus.Subscribe;
import java.awt.Toolkit;
import java.awt.geom.AffineTransform;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import mmcorej.DeviceType;
import mmcorej.StrVector;
import net.miginfocom.swing.MigLayout;
import org.micromanager.Studio;
import org.micromanager.events.ShutdownCommencingEvent;
import org.micromanager.internal.dialogs.PixelSizeProvider;
import org.micromanager.internal.utils.AffineUtils;
import org.micromanager.internal.utils.GUIUtils;
import org.micromanager.internal.utils.ReportingUtils;
import org.micromanager.internal.utils.WindowPositioning;

/**
 * Displays the Pixel Calibrator Dialog.
 *
 * @author Arthur Edelstein, Nico Stuurman
 */
public class PixelCalibratorDialog extends JFrame {

   private static final long serialVersionUID = 8504268289532100411L;

   private static final String METHOD_AUTO = "Automatic";
   private static final String METHOD_MANUAL_SIMPLE = "Manual-Simple";
   private static final String METHOD_MANUAL_PRECISE = "Manual-Precise";
   private static final String METHOD_AUTO_LIGHTSHEET = "Automated-LightSheet";
   private static final String Z_DRIVE_KEY = "lightSheetZDrive";

   private final Studio studio_;
   private final PixelSizeProvider pixelSizeProvider_;
   private CalibrationThread calibrationThread_;

   private JProgressBar calibrationProgressBar_;
   private JComboBox<String> safeTravelRadiusComboBox_;
   private JComboBox<String> methodComboBox_;
   private JComboBox<String> zDriveComboBox_;
   private JButton startButton_;
   private JButton stopButton_;
   private JCheckBox debug_;

   /**
    * The  PixelCalibratorDialog executes an automated calibration of
    * pixel size and the relation between stage movement and camera resulting
    * in an affine transform.  Data are returned to the PixelSizeProvider
    *
    * @param studio - Current studio instance
    * @param psp    - PixelSizeProvider that is requesting our services
    */
   @SuppressWarnings("LeakingThisInConstructor")
   public PixelCalibratorDialog(Studio studio, PixelSizeProvider psp) {
      studio_ = studio;
      pixelSizeProvider_ = psp;
      initComponents();
      super.setIconImage(Toolkit.getDefaultToolkit().getImage(
            getClass().getResource("/org/micromanager/icons/microscope.gif")));
      super.setLocation(200, 200);
      WindowPositioning.setUpLocationMemory(this, this.getClass(), null);
      super.setVisible(true);

      studio_.events().registerForEvents(this);
   }

   private void initComponents() {
      final JLabel explanationLabel_ = new JLabel();
      calibrationProgressBar_ = new JProgressBar();
      startButton_ = new JButton();
      stopButton_ = new JButton();
      safeTravelRadiusComboBox_ = new JComboBox<>();
      methodComboBox_ = new JComboBox<>();

      setDefaultCloseOperation(javax.swing.WindowConstants.DISPOSE_ON_CLOSE);
      setTitle("Pixel Calibrator");
      setResizable(false);
      addWindowListener(new java.awt.event.WindowAdapter() {
         @Override
         public void windowClosing(java.awt.event.WindowEvent evt) {
            stopCalibration();
            setVisible(false);
            dispose();
         }
      });

      explanationLabel_.setText("<html>This plugin measures the size "
            + "of the current camera's pixels at the sample plane.<br><br>"
            + "To calibrate:<br><ol><li>Make sure you are using a correctly "
            + "calibrated motorized xy stage.</li><li>Choose a nonperiodic "
            + "specimen (e.g., a cell) and adjust <br>your illumination and focus "
            + "until you obtain crisp, high-contrast images. "
            + "<li>Press Start (below).</li></ol></html>");

      final JLabel methodLabel = new JLabel("Select method:");
      methodComboBox_.setModel(new DefaultComboBoxModel<>(
            new String[] {METHOD_AUTO, METHOD_MANUAL_SIMPLE, METHOD_AUTO_LIGHTSHEET}));
      final String mKey = "methodComboxSelection";
      final Class<?> ourClass = this.getClass();
      methodComboBox_.setSelectedItem(studio_.profile().getSettings(ourClass)
            .getString(mKey, METHOD_MANUAL_SIMPLE));

      // Z drive (perpendicular to the XY stage) used by the light sheet method
      final JLabel zDriveLabel = new JLabel("Z drive (light sheet):");
      zDriveComboBox_ = new JComboBox<>();
      try {
         StrVector stages = studio_.core().getLoadedDevicesOfType(DeviceType.StageDevice);
         for (String stage : stages) {
            zDriveComboBox_.addItem(stage);
         }
      } catch (Exception ex) {
         ReportingUtils.logError(ex);
      }
      String zDrive = studio_.profile().getSettings(ourClass).getString(Z_DRIVE_KEY,
            studio_.core().getFocusDevice());
      if (zDrive != null && !zDrive.isEmpty()) {
         zDriveComboBox_.setSelectedItem(zDrive);
      }
      zDriveComboBox_.addActionListener(e -> {
         if (zDriveComboBox_.getSelectedItem() != null) {
            studio_.profile().getSettings(ourClass).putString(Z_DRIVE_KEY,
                  (String) zDriveComboBox_.getSelectedItem());
         }
      });
      zDriveComboBox_.setEnabled(isLightSheetMethod());

      methodComboBox_.addActionListener(e -> {
         studio_.profile().getSettings(ourClass).putString(mKey,
               (String) methodComboBox_.getSelectedItem());
         zDriveComboBox_.setEnabled(isLightSheetMethod());
      });

      final JLabel safeTravelLabel = new JLabel("Safe travel radius, um:");
      safeTravelRadiusComboBox_.setModel(new DefaultComboBoxModel<>(
            new String[] {"1000", "10000", "100000"}));

      calibrationProgressBar_.setForeground(new java.awt.Color(255, 0, 51));

      startButton_.setText("Start");
      startButton_.addActionListener(evt -> startCalibration());

      stopButton_.setText("Stop");
      stopButton_.setEnabled(false);
      stopButton_.addActionListener(evt -> stopCalibration());

      debug_ = new JCheckBox("debug");
      debug_.setSelected(false);

      getContentPane().setLayout(new MigLayout());
      super.add(explanationLabel_, "span 2, wrap");
      super.add(methodLabel);
      super.add(methodComboBox_, "wrap");
      super.add(zDriveLabel);
      super.add(zDriveComboBox_, "wrap");
      super.add(safeTravelLabel);
      super.add(safeTravelRadiusComboBox_);
      super.add(debug_, "wrap");
      super.add(startButton_, "split 2");
      super.add(stopButton_);
      super.add(calibrationProgressBar_, "wrap");

      super.pack();

   }


   /**
    * Updates the GUI based on current progress.
    *
    * @param running  Whether or not the calibration is still running.
    * @param progress Progress.
    */
   public void updateStatus(final boolean running, final double progress) {
      GUIUtils.invokeLater(() -> {
         if (!running) {
            startButton_.setEnabled(true);
            stopButton_.setEnabled(false);
            calibrationProgressBar_.setEnabled(false);
            safeTravelRadiusComboBox_.setEnabled(true);
            methodComboBox_.setEnabled(true);
            zDriveComboBox_.setEnabled(isLightSheetMethod());
         } else {
            toFront();
            startButton_.setEnabled(false);
            stopButton_.setEnabled(true);
            calibrationProgressBar_.setEnabled(true);
            safeTravelRadiusComboBox_.setEnabled(false);
            methodComboBox_.setEnabled(false);
            zDriveComboBox_.setEnabled(false);
         }
         calibrationProgressBar_.setValue((int) (progress * 100));
      });

   }


   @Override
   public void dispose() {
      stopCalibration();
      if (studio_ != null) {
         studio_.events().unregisterForEvents(this);
      }
      super.dispose();
   }

   /**
    * Signals that application shutdown is starting.
    *
    * @param event indicating that shutdown is happening
    */
   @Subscribe
   public void onShutdownCommencing(ShutdownCommencingEvent event) {
      if (!event.isCanceled()) {
         dispose();
      }
   }


   private boolean isLightSheetMethod() {
      return METHOD_AUTO_LIGHTSHEET.equals(methodComboBox_.getSelectedItem());
   }

   private void startCalibration() {
      calibrationThread_ = null;
      if (METHOD_AUTO.equals(methodComboBox_.getSelectedItem())) {
         calibrationThread_ = new AutomaticCalibrationThread(studio_, this);
      } else if (isLightSheetMethod()) {
         calibrationThread_ = createLightSheetThread();
         if (calibrationThread_ == null) {
            return;
         }
      } else if (METHOD_MANUAL_SIMPLE.equals(methodComboBox_.getSelectedItem())) {
         calibrationThread_ = new ManualSimpleCalibrationThread(studio_, this);
      } else if (METHOD_MANUAL_PRECISE.equals(methodComboBox_.getSelectedItem())) {
         calibrationThread_ = new ManualPreciseCalibrationThread(studio_, this);
      }
      if (calibrationThread_ != null && !calibrationThread_.isAlive()) {
         calibrationThread_.start();
      }
      updateStatus(true, 0);

   }


   private CalibrationThread createLightSheetThread() {
      final String zDrive = (String) zDriveComboBox_.getSelectedItem();
      if (zDrive == null || zDrive.isEmpty()) {
         ReportingUtils.showMessage("Please select the Z drive that moves perpendicular "
               + "to the XY stage.", this);
         return null;
      }
      final Double dxdz = pixelSizeProvider_ != null ? pixelSizeProvider_.getdxdz() : null;
      final Double dydz = pixelSizeProvider_ != null ? pixelSizeProvider_.getdydz() : null;
      if (dxdz == null || dydz == null) {
         ReportingUtils.showMessage("Could not read dx/dz and dy/dz from the pixel size "
               + "settings.", this);
         return null;
      }
      if ((dxdz == 0.0) == (dydz == 0.0)) {
         ReportingUtils.showMessage("Automated-LightSheet calibration requires exactly one of "
               + "dx/dz and dy/dz\n(Light Sheet Settings in the pixel size editor) to be "
               + "non-zero.\nCurrent values: dx/dz = " + dxdz + ", dy/dz = " + dydz, this);
         return null;
      }
      int handednessHint = 0;
      if (pixelSizeProvider_ != null) {
         AffineTransform previous = pixelSizeProvider_.getAffineTransform();
         if (previous != null) {
            handednessHint = (int) Math.signum(previous.getDeterminant());
         }
      }
      return new LightSheetCalibrationThread(studio_, this, zDrive, dxdz, dydz,
            handednessHint);
   }

   private void stopCalibration() {
      if (calibrationThread_ != null && calibrationThread_.isAlive()) {
         synchronized (CalibrationThread.class) {
            CalibrationThread.class.notify();
         }
         calibrationThread_.interrupt();
         try {
            calibrationThread_.join();
         } catch (InterruptedException ex) {
            ReportingUtils.logError(ex);
         }
      }
      updateStatus(false, 0);
   }

   private void promptToSaveResult() {
      AffineTransform result = calibrationThread_.getResult();
      if (result == null) {
         showFailureMessage();
         return;
      }

      // Set translation part zero.
      double[] m = new double[6];
      result.getMatrix(m);
      // See source of AffineTransform.java.  TranslateX has index 4, TranslateY has index 5
      m[4] = 0;
      m[5] = 0;
      result = new AffineTransform(m);

      double pixelSize = AffineUtils.deducePixelSize(result);
      double[] measurements = AffineUtils.affineToMeasurements(result);
      final String report = calibrationThread_.getReport();
      // xScale, yScale, rotationDeg, shear
      final String affineText = String.format("Affine transform parameters: XScale=%.4f "
                  + "YScale=%.4f Rotation (degrees)=%.2f Shear=%.4f\n",
            measurements[0], measurements[1], measurements[2], measurements[3]);
      final String message = (report != null ? report + "\n" : "")
            + affineText
            + "<html>If this is a correct result, Xscale and YScale should have absolute "
            + "value of roughly the number of &#956;m/pixel,</html>\n"
            + "rotation should give the angle between the coordinate system of the camera "
            + "and the stage, and the shear\nvalue shoud be very small.\n\n"
            + "<html>The Pixel Calibrator plugin measured a pixel size of "
            + pixelSize + " &#956;m.<br>"
            + "Do you wish to copy these to your pixel calibration settings?</html>";
      final String reportText = buildReportText(report, affineText, pixelSize, result);

      final String yes = "Yes";
      final String no = "No";
      final String save = "Save Report...";
      final Object[] options = {yes, no, save};
      int response;
      do {
         response = JOptionPane.showOptionDialog(this, message, "Calibration succeeded!",
               JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE, null,
               options, yes);
         if (response == 2) {
            saveReport(reportText);
         }
      } while (response == 2);

      if (response == 0) {
         if (pixelSizeProvider_ != null) {
            pixelSizeProvider_.setPixelSize(pixelSize);
            pixelSizeProvider_.setAffineTransform(result);
         }
      }
      dispose();
   }

   private String buildReportText(String report, String affineText, double pixelSize,
                                  AffineTransform result) {
      StringBuilder sb = new StringBuilder();
      sb.append("Micro-Manager Pixel Calibrator report\n");
      sb.append("Date: ").append(LocalDateTime.now().format(
            DateTimeFormatter.ISO_LOCAL_DATE_TIME)).append("\n");
      sb.append("Method: ").append(methodComboBox_.getSelectedItem()).append("\n");
      if (isLightSheetMethod()) {
         sb.append("Z drive: ").append(zDriveComboBox_.getSelectedItem()).append("\n");
      }
      try {
         sb.append("Pixel size configuration: ")
               .append(studio_.core().getCurrentPixelSizeConfig()).append("\n");
         sb.append("Camera: ").append(studio_.core().getCameraDevice()).append("\n");
         sb.append("XY stage: ").append(studio_.core().getXYStageDevice()).append("\n");
      } catch (Exception ex) {
         ReportingUtils.logError(ex);
      }
      sb.append("\n");
      if (report != null) {
         sb.append(report).append("\n");
      }
      sb.append(affineText);
      double[] m = new double[6];
      result.getMatrix(m);
      sb.append(String.format("Affine transform (pixel -> stage um): m00=%.6f m01=%.6f "
            + "m10=%.6f m11=%.6f\n", m[0], m[2], m[1], m[3]));
      sb.append("Pixel size (um): ").append(pixelSize).append("\n");
      return sb.toString().replace("\u00B5m", "um");
   }

   private void saveReport(String reportText) {
      final String dirKey = "reportDirectory";
      final Class<?> ourClass = this.getClass();
      JFileChooser chooser = new JFileChooser(studio_.profile().getSettings(ourClass)
            .getString(dirKey, System.getProperty("user.home")));
      chooser.setDialogTitle("Save calibration report");
      chooser.setSelectedFile(new File("PixelCalibration_" + LocalDateTime.now().format(
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".txt"));
      if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) {
         return;
      }
      File file = chooser.getSelectedFile();
      if (!file.getName().contains(".")) {
         file = new File(file.getParentFile(), file.getName() + ".txt");
      }
      if (file.exists() && JOptionPane.showConfirmDialog(this,
            file.getName() + " exists. Overwrite?", "Save calibration report",
            JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
         return;
      }
      try {
         Files.write(file.toPath(),
               reportText.replace("\n", System.lineSeparator())
                     .getBytes(StandardCharsets.UTF_8));
         if (file.getParent() != null) {
            studio_.profile().getSettings(ourClass).putString(dirKey, file.getParent());
         }
      } catch (IOException ex) {
         ReportingUtils.showError(ex, "Failed to save calibration report", this);
      }
   }

   private void showFailureMessage() {
      ReportingUtils.showMessage("Calibration failed. Please improve the contrast by "
            + "adjusting the\n"
            + "sample, focus and illumination. Also make sure the specimen is\n"
            + "securely immobilized on the stage. When you are ready, press\n"
            + "Start to try again.");
   }


   // The following functions are used by the spawned threads to communicate
   // back to this dialog


   public Double getCalibratedPixelSize() {
      return pixelSizeProvider_.getPixelSize();
   }

   public void calibrationDone() {
      updateStatus(false, 1.);
      promptToSaveResult();
   }

   /**
    * Called when calibration failed.
    *
    * @param canceled true when the user cancelled calibration.
    */
   public void calibrationFailed(boolean canceled) {
      this.updateStatus(false, 0.);
      if (!canceled) {
         showFailureMessage();
      }
   }

   public double safeTravelRadius() {
      return Double.parseDouble(
            safeTravelRadiusComboBox_.getSelectedItem().toString());
   }

   public boolean debugMode() {
      return debug_.isSelected();
   }

   /**
    * Updates the GUI with current status of the calibration.
    */
   public void update() {
      calibrationThread_.getProgress();
      final double progress = calibrationThread_.getProgress() / 24.;
      SwingUtilities.invokeLater(() -> updateStatus(calibrationThread_.isAlive(), progress));

   }


}