/*
 * Intelligent Acquisition Frame.
 *
 * Nico Stuurman, copyright UCSF, 2012, 2015
 *
 * LICENSE:      This file is distributed under the BSD license.
 * License text is included with the source distribution.
 *
 * This file is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty
 * of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 *
 * IN NO EVENT SHALL THE COPYRIGHT OWNER OR
 * CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT,
 * INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES.
 */

package org.micromanager.intelligentacquisition;

import ij.IJ;
import ij.ImagePlus;
import ij.WindowManager;
import ij.measure.ResultsTable;
import ij.text.TextPanel;
import ij.text.TextWindow;
import java.awt.Frame;
import java.awt.Toolkit;
import java.awt.event.KeyListener;
import java.awt.event.MouseListener;
import java.awt.geom.AffineTransform;
import java.awt.geom.Point2D;
import java.io.File;
import java.io.IOException;
import java.text.ParseException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JTextField;
import mmcorej.CMMCore;
import net.miginfocom.swing.MigLayout;
import org.micromanager.ApplicationUiScale;
import org.micromanager.Studio;
import org.micromanager.data.Coords;
import org.micromanager.data.Datastore;
import org.micromanager.display.DataViewer;
import org.micromanager.internal.utils.FileDialogs;
import org.micromanager.internal.utils.FileDialogs.FileType;
import org.micromanager.internal.utils.NumberUtils;

/**
 * @author nico
 */
public class IntelligentAcquisitionFrame extends JFrame {
   private final Studio gui_;
   private final ApplicationUiScale ui_;
   private final CMMCore core_;

   private final Class cl_ = IntelligentAcquisitionFrame.class;

   private int frameXPos_ = 100;
   private int frameYPos_ = 100;

   private static final String FRAMEXPOS = "FRAMEXPOS";
   private static final String FRAMEYPOS = "FRAMEYPOS";
   private static final String ACQFILENAMEA = "ACQFILENAMEA";
   private static final String ACQFILENAMEB = "ACQFILENAMEB";
   private static final String SCRIPTFILENAME = "SCRIPTFILENAME";
   private static final String ROIWIDTHX = "ROIWDITHX";
   private static final String ROIWIDTHY = "ROIWIDTHY";
   private static final String EXPFIELDSX = "EXPFIELDSX";
   private static final String EXPFIELDSY = "EXPFIELDSY";

   private final String[] acqSuffixes = {"txt"};
   private final String[] scriptSuffixes = {"bsh", "txt", "ijm"};

   private String acqFileNameA_ = "";
   private String acqFileNameB_ = "";
   private String scriptFileName_ = "";

   private int explorationX_ = 5;
   private int explorationY_ = 5;
   private long roiWidthX_ = 256;
   private long roiWidthY_ = 256;

   private double pixelWidthMicron_ = 0.1;

   private String xyStage_ = "";

   private final AtomicBoolean stop_;


   /**
    * Constructor.
    *
    * @param gui - Reference to MM script interface
    */
   public IntelligentAcquisitionFrame(Studio gui) {
      java.net.URL iconUrl = getClass().getResource("/org/micromanager/icons/microscope.gif");
      if (iconUrl != null) {
         setIconImage(Toolkit.getDefaultToolkit().getImage(iconUrl));
      }
      gui_ = gui;
      ui_ = gui_.app().uiScale();
      core_ = gui_.getCMMCore();

      // Read values from PREFS
      frameXPos_ = gui_.profile().getSettings(cl_).getInteger(
            FRAMEXPOS, frameXPos_);
      frameYPos_ = gui_.profile().getSettings(cl_).getInteger(
            FRAMEYPOS, frameYPos_);
      acqFileNameA_ = gui_.profile().getSettings(cl_).getString(
            ACQFILENAMEA, acqFileNameA_);
      acqFileNameB_ = gui_.profile().getSettings(cl_).getString(
            ACQFILENAMEB, acqFileNameB_);
      scriptFileName_ = gui_.profile().getSettings(cl_).getString(
            SCRIPTFILENAME, scriptFileName_);
      explorationX_ = gui_.profile().getSettings(cl_).getInteger(
            EXPFIELDSX, explorationX_);
      explorationY_ = gui_.profile().getSettings(cl_).getInteger(
            EXPFIELDSY, explorationY_);
      roiWidthX_ = gui_.profile().getSettings(cl_).getLong(
            ROIWIDTHX, roiWidthX_);
      roiWidthY_ = gui_.profile().getSettings(cl_).getLong(
            ROIWIDTHY, roiWidthY_);

      initComponents();

      super.setLocation(frameXPos_, frameYPos_);
      acqTextField1_.setText(acqFileNameA_);
      acqTextField2_.setText(acqFileNameB_);
      scriptTextField_.setText(scriptFileName_);
      expAreaFieldX_.setText(NumberUtils.intToDisplayString(explorationX_));
      expAreaFieldY_.setText(NumberUtils.intToDisplayString(explorationY_));
      roiFieldX_.setText(NumberUtils.longToDisplayString(roiWidthX_));
      roiFieldY_.setText(NumberUtils.longToDisplayString(roiWidthY_));

      stop_ = new AtomicBoolean();

   }

   /**
    * This method is called from within the constructor to
    * initialize the form.
    */
   //@SuppressWarnings("unchecked")
   private void initComponents() {

      jLabel1 = new JLabel();
      goButton_ = new JButton();
      acqTextField1_ = new JTextField();
      jLabel2 = new JLabel();
      jLabel3 = new JLabel();
      acqTextField2_ = new JTextField();
      acqSettingsButton1_ = new JButton();
      acqSettingsButton2_ = new JButton();
      jLabel4 = new JLabel();
      scriptTextField_ = new JTextField();
      scriptButton_ = new JButton();
      jLabel5 = new JLabel();
      jLabel6 = new JLabel();
      jLabel7 = new JLabel();
      roiFieldY_ = new JTextField();
      roiFieldX_ = new JTextField();
      helpButton_ = new JButton();
      fullROIButton_ = new JButton();
      halfROIButton_ = new JButton();
      jLabel8 = new JLabel();
      jLabel9 = new JLabel();
      expAreaFieldY_ = new JTextField();
      expAreaFieldX_ = new JTextField();
      jLabel10 = new JLabel();
      stopButton_ = new JButton();
      testButton_ = new JButton();

      setTitle("Intelligent Acquisition");
      setLocationByPlatform(true);
      setResizable(false);
      addWindowListener(new java.awt.event.WindowAdapter() {
         public void windowClosing(java.awt.event.WindowEvent evt) {
            onWindowClosing(evt);
         }

         public void windowClosed(java.awt.event.WindowEvent evt) {
            formWindowClosed(evt);
         }
      });

      jLabel1.setText("Acquisition Settings");

      goButton_.setText("Go!");
      goButton_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            goButtonActionPerformed(evt);
         }
      });

      acqTextField1_.setFont(ui_.font(0, 10));

      jLabel2.setFont(ui_.font(0, 10));
      jLabel2.setText("Exploration");

      jLabel3.setFont(ui_.font(0, 10));
      jLabel3.setText("Imaging");

      acqTextField2_.setFont(ui_.font(0, 10));

      acqSettingsButton1_.setText("...");
      acqSettingsButton1_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            acqsettingsbutton1Actionperformed(evt);
         }
      });

      acqSettingsButton2_.setText("...");
      acqSettingsButton2_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            acqsettingsbutton2Actionperformed(evt);
         }
      });

      jLabel4.setText("Analysis Macro");

      scriptTextField_.setFont(ui_.font(0, 10));

      scriptButton_.setText("...");
      scriptButton_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            scriptbuttonActionperformed(evt);
         }
      });

      jLabel5.setText("Imaging ROI (pixels)");

      jLabel6.setFont(ui_.font(0, 10));
      jLabel6.setText("X");

      jLabel7.setFont(ui_.font(0, 10));
      jLabel7.setText("Y");

      roiFieldY_.setFont(ui_.font(0, 10));
      roiFieldY_.setText("512");
      roiFieldY_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            roifieldyActionperformed(evt);
         }
      });

      roiFieldX_.setFont(ui_.font(0, 10));
      roiFieldX_.setText("512");
      roiFieldX_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            roifieldxActionperformed(evt);
         }
      });

      helpButton_.setText("Help");
      helpButton_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            helpButtonActionPerformed(evt);
         }
      });

      fullROIButton_.setFont(ui_.font(0, 10));
      fullROIButton_.setText("Full");
      fullROIButton_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            fullroibuttonActionperformed(evt);
         }
      });

      halfROIButton_.setFont(ui_.font(0, 10));
      halfROIButton_.setText("Half");
      halfROIButton_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            halfroibuttonActionperformed(evt);
         }
      });

      jLabel8.setFont(ui_.font(0, 10));
      jLabel8.setText("X");

      jLabel9.setFont(ui_.font(0, 10));
      jLabel9.setText("Y");

      expAreaFieldY_.setFont(ui_.font(0, 10));
      expAreaFieldY_.setText("512");
      expAreaFieldY_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            expareafieldyActionperformed(evt);
         }
      });

      expAreaFieldX_.setFont(ui_.font(0, 10));
      expAreaFieldX_.setText("512");
      expAreaFieldX_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            expareafieldxActionperformed(evt);
         }
      });

      jLabel10.setText("Exploration Area (fields)");

      stopButton_.setText("Stop");
      stopButton_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            stopButtonActionPerformed(evt);
         }
      });

      testButton_.setText("Test");
      testButton_.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            testButtonActionPerformed(evt);
         }
      });

      final java.awt.Container cp = getContentPane();
      cp.setLayout(new MigLayout("insets 9 12 12 12", "[][][]"));
      cp.add(jLabel1, "span 3, wrap");
      cp.add(jLabel2);
      cp.add(acqTextField1_, "w 223!");
      cp.add(acqSettingsButton1_, "w 45!, wrap");
      cp.add(jLabel3);
      cp.add(acqTextField2_, "w 223!");
      cp.add(acqSettingsButton2_, "w 45!, wrap 18");
      cp.add(jLabel4, "span 3, wrap");
      cp.add(scriptTextField_, "skip 1, w 223!");
      cp.add(scriptButton_, "w 45!, wrap 18");
      cp.add(jLabel10, "span 3, wrap");
      cp.add(jLabel8, "span 3, split 4, gapleft 40");
      cp.add(expAreaFieldX_, "w 45!, gapright 18");
      cp.add(jLabel9);
      cp.add(expAreaFieldY_, "w 46!, wrap 18");
      cp.add(jLabel5, "span 3, wrap");
      cp.add(jLabel6, "span 3, split 6, gapleft 40");
      cp.add(roiFieldX_, "w 45!, gapright 18");
      cp.add(jLabel7);
      cp.add(roiFieldY_, "w 46!");
      cp.add(fullROIButton_, "h 29!");
      cp.add(halfROIButton_, "h 29!, wrap 10");
      cp.add(helpButton_, "span 3, split 4, gapleft 28");
      cp.add(testButton_);
      cp.add(stopButton_, "gapleft push");
      cp.add(goButton_, "gapleft unrel");

      pack();
   }


   /**
    * When window closes, take the opportunity to save settings to Preferences.
    *
    * @param evt Event signalling the Window is closing
    */
   private void onWindowClosing(java.awt.event.WindowEvent evt) {
      gui_.profile().getSettings(cl_).putInteger(
            FRAMEXPOS, (int) getLocation().getX());
      gui_.profile().getSettings(cl_).putInteger(
            FRAMEYPOS, (int) getLocation().getY());
      try {
         gui_.profile().getSettings(cl_).putInteger(EXPFIELDSX,
               NumberUtils.displayStringToInt(expAreaFieldX_.getText()));
      } catch (ParseException ex) {
         gui_.logs().logError(ex);
      }
      try {
         gui_.profile().getSettings(cl_).putInteger(EXPFIELDSY,
               NumberUtils.displayStringToInt(expAreaFieldY_.getText()));
      } catch (ParseException ex) {
         gui_.logs().logError(ex);
      }
      gui_.profile().getSettings(cl_).putString(
            SCRIPTFILENAME, scriptTextField_.getText());
      gui_.profile().getSettings(cl_).putString(
            ACQFILENAMEA, acqTextField1_.getText());
      gui_.profile().getSettings(cl_).putString(
            ACQFILENAMEB, acqTextField2_.getText());
   }

   public void closeWindow() {
      onWindowClosing(null);
   }

   private void acqsettingsbutton1Actionperformed(
         java.awt.event.ActionEvent evt) {
      File f = FileDialogs.openFile(this, "Exploration acquisition settings",
            new FileType("MMAcq", "Micro-Manager acquisition settings",
                  acqFileNameA_, true, acqSuffixes));
      if (f != null) {
         acqFileNameA_ = f.getAbsolutePath();
         acqTextField1_.setText(acqFileNameA_);
      }

      gui_.profile().getSettings(cl_).putString(ACQFILENAMEA, acqFileNameA_);
   }

   private void acqsettingsbutton2Actionperformed(
         java.awt.event.ActionEvent evt) {
      File f = FileDialogs.openFile(this, "Imaging acquisition settings",
            new FileType("MMAcq", "Micro-Manager acquisition settings",
                  acqFileNameB_, true, acqSuffixes));
      if (f != null) {
         acqFileNameB_ = f.getAbsolutePath();
         acqTextField2_.setText(acqFileNameB_);
      }

      gui_.profile().getSettings(cl_).putString(ACQFILENAMEB, acqFileNameB_);
   }

   private void scriptbuttonActionperformed(
         java.awt.event.ActionEvent evt) {
      File f = FileDialogs.openFile(this, "Analysis script",
            new FileType("Script", "Image analysis script (ImageJ macro or "
                  + "Beanshell script",
                  scriptFileName_, true, scriptSuffixes));
      if (f != null) {
         scriptFileName_ = f.getAbsolutePath();
         scriptTextField_.setText(scriptFileName_);
      }

      gui_.profile().getSettings(cl_).putString(SCRIPTFILENAME, scriptFileName_);
   }

   private void roifieldxActionperformed(
         java.awt.event.ActionEvent evt) {
      try {
         roiWidthX_ = NumberUtils.displayStringToLong(roiFieldX_.getText());
      } catch (ParseException ex) {
         gui_.logs().logError(ex);
      }
      gui_.profile().getSettings(cl_).putLong(ROIWIDTHX, roiWidthX_);

   }

   private void roifieldyActionperformed(
         java.awt.event.ActionEvent evt) {
      try {
         roiWidthY_ = NumberUtils.displayStringToLong(roiFieldY_.getText());
      } catch (ParseException ex) {
         gui_.logs().logError(ex);
      }
      gui_.profile().getSettings(cl_).putLong(ROIWIDTHY, roiWidthY_);
   }

   private void expareafieldyActionperformed(
         java.awt.event.ActionEvent evt) {
      try {
         explorationY_ = NumberUtils.displayStringToInt(expAreaFieldY_.getText());
         gui_.profile().getSettings(cl_).putInteger(EXPFIELDSY, explorationY_);
      } catch (ParseException ex) {
         gui_.logs().logError(ex);
      }
   }

   private void expareafieldxActionperformed(
         java.awt.event.ActionEvent evt) {
      try {
         explorationX_ = NumberUtils.displayStringToInt(expAreaFieldX_.getText());
         gui_.profile().getSettings(cl_).putInteger(EXPFIELDSX, explorationX_);
      } catch (ParseException ex) {
         gui_.logs().logError(ex);
      }
   }

   private void fullroibuttonActionperformed(
         java.awt.event.ActionEvent evt) {
      roiWidthX_ = core_.getImageWidth();
      roiWidthY_ = core_.getImageHeight();
      updateROI();
   }

   private void halfroibuttonActionperformed(
         java.awt.event.ActionEvent evt) {
      roiWidthX_ = core_.getImageWidth() / 2;
      roiWidthY_ = core_.getImageHeight() / 2;
      updateROI();
   }


   private class RunAcq implements Runnable {
      public RunAcq() {
      }

      @Override
      public void run() {
         try {
            gui_.acquisitions().runAcquisition();
         } catch (IllegalThreadStateException ex) {
            gui_.logs().showError(ex, "Error during acquisition");
         }
      }
   }


   /**
    * Runs the actual intelligent acquisition.
    *
    * @param evt Event with Button action.
    */
   private void goButtonActionPerformed(
         java.awt.event.ActionEvent evt) {

      // we need to run this code on a seperate thread to keep the EDT 
      // responsive and to make the acquisition succeed
      Thread executeGo = new Thread() {

         @Override
         public void run() {

            stop_.set(false);

            // Get a number of useful settings from the core
            pixelWidthMicron_ = core_.getPixelSizeUm();
            double imageWidthMicronX = pixelWidthMicron_ * core_.getImageWidth();
            double imageWidthMicronY = pixelWidthMicron_ * core_.getImageHeight();

            long imageIndex = 0;

            xyStage_ = core_.getXYStageDevice();

            // read settings needed to relate stage movement to camera movement


            AffineTransform af = null;
            try {
               af = gui_.compat().getCameraTransform(
                     core_.getCurrentPixelSizeConfig());
            } catch (Exception ex) {
               gui_.logs().logError(ex, "Error getting pixel size config");
            }
            if (af == null) {
               gui_.logs()
                     .logError("No pixel calibration data found, please run the Pixel Calibrator");
               return;
            }

            // Preload acqFileNameB_ to make sure that it works
            try {
               acqFileNameB_ = acqTextField2_.getText();
               gui_.acquisitions().loadAcquisition(acqFileNameB_);
            } catch (IOException ex) {
               gui_.logs().showError("Unable to load Imaging Acquisition Settings. "
                     + "Please select a valid file and try again");
               return;
            }

            // load the exploration acq settings, give a second chance if it does not work
            try {
               acqFileNameA_ = acqTextField1_.getText();
               gui_.acquisitions().loadAcquisition(acqFileNameA_);
            } catch (IOException ex) {
               try {
                  acqsettingsbutton1Actionperformed(null);
                  gui_.acquisitions().loadAcquisition(acqFileNameA_);
               } catch (IOException ex1) {
                  gui_.logs().showError(ex1, "Failed to load exploration acquisition settings");
                  return;
               }
            }

            try {
               explorationX_ = NumberUtils.displayStringToInt(expAreaFieldX_.getText());
            } catch (ParseException ex) {
               gui_.logs().showError("Failed to parse Number of fields in X");
            }

            try {
               explorationY_ = NumberUtils.displayStringToInt(expAreaFieldY_.getText());
            } catch (ParseException ex) {
               gui_.logs().showError("Failed to parse Number of fields in Y");
            }

            while (!stop_.get()) {
               // run exploration acquisition
               Datastore store;
               try {
                  store = gui_.acquisitions().runAcquisition();
               } catch (IllegalThreadStateException e) {
                  gui_.logs().showError(e, "Exploration acquisition failed");
                  break;
               }

               try {
                  // get x and y coordinates, not sure why
                  double xPos = core_.getXPosition(xyStage_);
                  double yPos = core_.getYPosition(xyStage_);

               } catch (Exception ex) {
                  gui_.logs().showError(ex, "Failed to read XY stage position");
               }

               scriptFileName_ = scriptTextField_.getText();
               ij.IJ.runMacroFile(scriptFileName_);

               ResultsTable res = ij.measure.ResultsTable.getResultsTable();
               if (res.getCounter() > 0) {
                  try {
                     // X and Y coordinates of object found in microns
                     double xPos = res.getValue("X", 0);
                     double yPos = res.getValue("Y", 0);

                     // TODO: testing!!!
                     Point2D newStagePos =
                           af.inverseTransform(new Point2D.Double(xPos, yPos), null);
                     core_.setRelativeXYPosition(xyStage_, newStagePos.getX(),
                           newStagePos.getY());
                     core_.setROI((int) (core_.getImageWidth() / 2 - roiWidthX_ / 2),
                           (int) (core_.getImageHeight() / 2 - roiWidthY_ / 2),
                           (int) roiWidthX_, (int) roiWidthY_);

                     gui_.logs().showMessage(
                           "Imaging interesting cell at position: "
                                 + xPos + ", " + yPos);

                     gui_.acquisitions().loadAcquisition(acqFileNameB_);
                     Datastore tmpStore = gui_.acquisitions().runAcquisition();
                     gui_.displays().closeDisplaysFor(tmpStore);
                     core_.setRelativeXYPosition(xyStage_, -xPos * pixelWidthMicron_,
                           -yPos * pixelWidthMicron_);
                     core_.clearROI();
                     // org.micromanager.internal.utils.JavaUtils.sleep(200);
                  } catch (Exception ex) {
                     gui_.logs().showError(ex, "Imaging acquisition failed...");
                  }
               }
               gui_.displays().closeDisplaysFor(store);

               imageIndex++;
               int xDirection = 1;

               if (((imageIndex % explorationX_) % 2) == 1) {
                  xDirection = -1;
               }

               try {
                  if ((imageIndex % explorationX_) == 0) {
                     core_.setRelativeXYPosition(xyStage_, 0, imageWidthMicronY);
                  } else {
                     core_.setRelativeXYPosition(xyStage_, xDirection * imageWidthMicronX, 0);
                  }
               } catch (Exception ex) {
                  gui_.logs().showError(ex, "Problem moving XY Stage");
                  // what to do now???
               }

               if (imageIndex >= (explorationX_ * explorationY_)) {
                  stop_.set(true);
               }
            }
         }

      };

      executeGo.start();

   }

   private void stopButtonActionPerformed(
         java.awt.event.ActionEvent evt) {
      stop_.set(true);
      // try to stop ongoing acquisitions here
      gui_.acquisitions().haltAcquisition();
   }

   private void formWindowClosed(java.awt.event.WindowEvent evt) {
      gui_.profile().getSettings(cl_).putInteger(FRAMEXPOS, (int) getLocation().getX());
      gui_.profile().getSettings(cl_).putInteger(FRAMEYPOS, (int) getLocation().getY());
      gui_.profile().getSettings(cl_).putInteger(EXPFIELDSX, explorationX_);
      gui_.profile().getSettings(cl_).putInteger(EXPFIELDSY, explorationY_);
   }


   // TODO: this code needs testing and debugging!!!!
   private void testButtonActionPerformed(
         java.awt.event.ActionEvent evt) {
      Thread executeTest = new Thread() {

         @Override
         public void run() {

            stop_.set(false);
            // take the active ImageJ image
            ImagePlus siPlus;
            try {
               siPlus = IJ.getImage();
            } catch (Exception ex) {
               return;
            }
            // TODO: the below code was broken by the MM2.0 refactor.
            DataViewer dw = gui_.displays().getActiveDataViewer();

            ResultsTable outTable = new ResultsTable();
            String outTableName = Terms.RESULTTABLENAME;

            if (siPlus != null && dw == null) {
               // run the script on the current window
               ij.IJ.runMacroFile(scriptFileName_);
               // results should be in results window
            } else {
               int nrPositions = dw.getDataProvider().getNextIndex(Coords.STAGE_POSITION);

               for (int p = 1; p <= nrPositions && !stop_.get(); p++) {
                  try {
                     Coords c = dw.getDataProvider().getAnyImage().getCoords();
                     dw.setDisplayPosition(c.copyBuilder().stagePosition(p).build());

                     ij.IJ.runMacroFile(scriptFileName_);
                     ResultsTable res = ij.measure.ResultsTable.getResultsTable();
                     // get results out, stick them in new window that has listeners
                     // coupling to image window
                     if (res.getCounter() > 0) {
                        String[] headings = res.getHeadings();
                        for (int i = 0; i < res.getCounter(); i++) {
                           outTable.incrementCounter();
                           outTable.addValue(Terms.POSITION, p);
                           for (String header : headings) {
                              outTable.addValue(header, res.getValue(header, i));
                           }
                        }
                     }
                     outTable.show(outTableName);
                  } catch (IOException ex) {
                     Logger.getLogger(IntelligentAcquisitionFrame.class.getName())
                           .log(Level.SEVERE, null, ex);
                  }
               }
            }

            // add listeners to our ResultsTable that let user click on row and go
            // to cell that was found
            TextPanel tp;
            TextWindow win;
            Frame frame = WindowManager.getFrame(outTableName);
            if (frame != null && frame instanceof TextWindow && siPlus != null) {
               win = (TextWindow) frame;
               tp = win.getTextPanel();

               // TODO: the following does not work, there is some voodoo going on here
               for (MouseListener ms : tp.getMouseListeners()) {
                  tp.removeMouseListener(ms);
               }
               for (KeyListener ks : tp.getKeyListeners()) {
                  tp.removeKeyListener(ks);
               }

               ResultsListener myk = new ResultsListener(siPlus, outTable, win);
               tp.addKeyListener(myk);
               tp.addMouseListener(myk);
               frame.toFront();
            }

         }
      };
      executeTest.start();

   }

   class Helper extends Thread {
      Helper() {
         super("Helper");
      }

      @Override
      public void run() {
         try {
            ij.plugin.BrowserLauncher.openURL(
                  "http://micro-manager.org/wiki/Intelligent_Acquisition");
         } catch (IOException e1) {
            gui_.logs().showError(e1);
         }
      }

   }


   private void helpButtonActionPerformed(
         java.awt.event.ActionEvent evt) {
      Helper h = new Helper();
      h.start();
   }


   private void updateROI() {
      roiFieldX_.setText(NumberUtils.longToDisplayString(roiWidthX_));
      roiFieldY_.setText(NumberUtils.longToDisplayString(roiWidthY_));
      gui_.profile().getSettings(cl_).putLong(ROIWIDTHX, roiWidthX_);
      gui_.profile().getSettings(cl_).putLong(ROIWIDTHY, roiWidthY_);
   }

   private JButton acqSettingsButton1_;
   private JButton acqSettingsButton2_;
   private JTextField acqTextField1_;
   private JTextField acqTextField2_;
   private JTextField expAreaFieldX_;
   private JTextField expAreaFieldY_;
   private JButton fullROIButton_;
   private JButton goButton_;
   private JButton halfROIButton_;
   private JButton helpButton_;
   private JLabel jLabel1;
   private JLabel jLabel10;
   private JLabel jLabel2;
   private JLabel jLabel3;
   private JLabel jLabel4;
   private JLabel jLabel5;
   private JLabel jLabel6;
   private JLabel jLabel7;
   private JLabel jLabel8;
   private JLabel jLabel9;
   private JTextField roiFieldX_;
   private JTextField roiFieldY_;
   private JButton scriptButton_;
   private JTextField scriptTextField_;
   private JButton stopButton_;
   private JButton testButton_;
}
