///////////////////////////////////////////////////////////////////////////////
//PROJECT:       Micro-Manager
//SUBSYSTEM:     mmstudio
//-----------------------------------------------------------------------------

//AUTHOR:       Nico Stuurman, nico@cmp.ucsf.edu, January 10, 2008
//              Code added by nstuurman@altoslabs.com, 2022

//COPYRIGHT:    University of California, San Francisco, 2008 - 2014
//              Altoslabs, 2022

//LICENSE:      This file is distributed under the BSD license.
//License text is included with the source distribution.

//This file is distributed in the hope that it will be useful,
//but WITHOUT ANY WARRANTY; without even the implied warranty
//of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.

//IN NO EVENT SHALL THE COPYRIGHT OWNER OR
//CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT,
//INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES.

package org.micromanager.internal.positionlist;

import com.google.common.eventbus.Subscribe;
import java.awt.Font;
import java.awt.Toolkit;
import java.text.ParseException;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JRadioButton;
import javax.swing.JTextField;
import mmcorej.CMMCore;
import mmcorej.StrVector;
import net.miginfocom.swing.MigLayout;
import org.micromanager.MultiStagePosition;
import org.micromanager.PositionList;
import org.micromanager.StagePosition;
import org.micromanager.Studio;
import org.micromanager.events.PixelSizeChangedEvent;
import org.micromanager.events.ShutdownCommencingEvent;
import org.micromanager.internal.positionlist.utils.TileCreator;
import org.micromanager.internal.positionlist.utils.TileGrid;
import org.micromanager.internal.positionlist.utils.ZGenerator;
import org.micromanager.internal.utils.NumberUtils;
import org.micromanager.internal.utils.ReportingUtils;
import org.micromanager.internal.utils.UiScale;
import org.micromanager.internal.utils.WindowPositioning;
import org.micromanager.propertymap.MutablePropertyMapView;

/**
 * Makes the Dialog that creates Position Lists with Grids or lines.
 */
public final class TileCreatorDlg extends JDialog {
   private static final long serialVersionUID = 1L;
   private final CMMCore core_;
   private final Studio studio_;
   private final TileCreator tileCreator_;
   private final MultiStagePosition[] endPosition_;
   private final boolean[] endPositionSet_;
   private final PositionListDlg positionListDlg_;
   private final JTextField overlapField_;
   private TileCreator.OverlapUnitEnum overlapUnit_ = TileCreator.OverlapUnitEnum.UM;
   private int centeredFrames_ = 0;
   private final JTextField pixelSizeField_;
   private final JLabel labelLeft_ = new JLabel();
   private final JLabel labelTop_ = new JLabel();
   private final JLabel labelRight_ = new JLabel();
   private final JLabel labelBottom_ = new JLabel();
   private final JLabel labelWidth_ = new JLabel();
   private final JLabel labelWidthUmPx_ = new JLabel();
   private final JButton refineZButton_ = new JButton();
   private static int numericPrefix_ = 0;

   private static final String OVERLAP_PREF = "overlap";
   private static final String OVERLAP_UNIT_PREF = "overlap_unit";
   private static final String PREFIX_PREF = "prefix";
   private static final String GRID_SELECTED = "grid_selected";

   /**
    * Create the dialog.
    *
    * @param core            - Micro-Manager Core object
    * @param studio          - the Micro-Manager UI
    * @param positionListDlg - The position list dialog
    */
   public TileCreatorDlg(final CMMCore core, final Studio studio,
                         final PositionListDlg positionListDlg) {
      super();
      super.setResizable(false);
      super.setName("tileDialog");
      super.getContentPane().setLayout(new MigLayout("insets 5 4 8 4, gap 0",
            "[112!, center][112!, center][112!, center]"));

      core_ = core;
      studio_ = studio;
      tileCreator_ = new TileCreator(core_, this.getRootPane());
      positionListDlg_ = positionListDlg;
      positionListDlg_.activateAxisTable(false);
      endPosition_ = new MultiStagePosition[4];
      endPositionSet_ = new boolean[4];

      final MutablePropertyMapView settings = studio.profile().getSettings(
            TileCreatorDlg.class);

      super.setTitle("Tile Creator");
      final Font plainFont10 = UiScale.font(Font.PLAIN, 10);
      final Font plainFont8 = UiScale.font(Font.PLAIN, 8);

      super.setIconImage(Toolkit.getDefaultToolkit().getImage(
            getClass().getResource("/org/micromanager/icons/microscope.gif")));
      super.setLocation(300, 300);
      WindowPositioning.setUpLocationMemory(this, this.getClass(), null);

      final JButton goToLeftButton = new JButton();
      goToLeftButton.setFont(plainFont10);
      goToLeftButton.setText("Go To");
      super.getContentPane().add(goToLeftButton, "cell 0 4, w 93!, h 23!");
      goToLeftButton.addActionListener(arg0 -> {
         if (endPositionSet_[3]) {
            goToPosition(endPosition_[3]);
         }
      });

      labelLeft_.setFont(plainFont10);
      labelLeft_.setHorizontalAlignment(JLabel.CENTER);
      labelLeft_.setText("");
      super.getContentPane().add(labelLeft_, "cell 0 5, w 112!, h 14!");

      final JButton setLeftButton = new JButton();
      setLeftButton.setFont(plainFont10);
      setLeftButton.addActionListener(arg0 -> labelLeft_.setText(thisPosition(markPosition(3))));
      setLeftButton.setText("Set");
      super.getContentPane().add(setLeftButton, "cell 0 3, w 93!, h 23!");

      labelTop_.setFont(plainFont8);
      labelTop_.setHorizontalAlignment(JLabel.CENTER);
      labelTop_.setText("");
      super.getContentPane().add(labelTop_, "cell 1 2, w 112!, h 14!");

      final JButton goToTopButton = new JButton();
      goToTopButton.setFont(plainFont10);
      goToTopButton.setText("Go To");
      super.getContentPane().add(goToTopButton, "cell 1 1, w 93!, h 23!");
      goToTopButton.addActionListener(arg0 -> {
         if (endPositionSet_[0]) {
            goToPosition(endPosition_[0]);
         }
      });

      final JButton setTopButton = new JButton();
      setTopButton.addActionListener(arg0 -> labelTop_.setText(thisPosition(markPosition(0))));
      setTopButton.setFont(plainFont10);
      setTopButton.setText("Set");
      super.getContentPane().add(setTopButton, "cell 1 0, w 93!, h 23!");

      labelRight_.setFont(plainFont8);
      labelRight_.setHorizontalAlignment(JLabel.CENTER);
      labelRight_.setText("");
      super.getContentPane().add(labelRight_, "cell 2 5, w 112!, h 14!");

      final JButton setRightButton = new JButton();
      setRightButton.addActionListener(arg0 -> labelRight_.setText(thisPosition(markPosition(1))));
      setRightButton.setFont(plainFont10);
      setRightButton.setText("Set");
      super.getContentPane().add(setRightButton, "cell 2 3, w 93!, h 23!");

      labelBottom_.setFont(plainFont8);
      labelBottom_.setHorizontalAlignment(JLabel.CENTER);
      labelBottom_.setText("");
      super.getContentPane().add(labelBottom_, "cell 1 8, w 112!, h 14!");

      final JButton setBottomButton = new JButton();
      setBottomButton.addActionListener(
            arg0 -> labelBottom_.setText(thisPosition(markPosition(2))));
      setBottomButton.setFont(plainFont10);
      setBottomButton.setText("Set");
      super.getContentPane().add(setBottomButton, "cell 1 6, w 93!, h 23!");

      final JButton goToRightButton = new JButton();
      goToRightButton.setFont(plainFont10);
      goToRightButton.setText("Go To");
      super.getContentPane().add(goToRightButton, "cell 2 4, w 93!, h 23!");
      goToRightButton.addActionListener(arg0 -> {
         if (endPositionSet_[1]) {
            goToPosition(endPosition_[1]);
         }
      });

      final JButton goToBottomButton = new JButton();
      goToBottomButton.setFont(plainFont10);
      goToBottomButton.setText("Go To");
      super.getContentPane().add(goToBottomButton, "cell 1 7, w 93!, h 23!");
      goToBottomButton.addActionListener(arg0 -> {
         if (endPositionSet_[2]) {
            goToPosition(endPosition_[2]);
         }
      });

      final JButton gridCenteredHereButton = new JButton();
      gridCenteredHereButton.setFont(plainFont10);
      gridCenteredHereButton.setText("Center Here");
      gridCenteredHereButton.addActionListener(arg0 -> {
         try {
            centerGridHere();
         } catch (TileCreatorException tex) {
            // zero pixel size exception. User was already told
         }
      });
      super.getContentPane().add(gridCenteredHereButton, "cell 1 3, w 93!, h 23!");

      final JButton centeredPlusButton = new JButton();
      centeredPlusButton.setFont(plainFont10);
      centeredPlusButton.setText("+");
      centeredPlusButton.addActionListener(arg0 -> {
         ++centeredFrames_;
         labelWidth_.setText(String.format("%dx%d", centeredFrames_, centeredFrames_));
         updateCenteredSizeLabel();

      });

      labelWidth_.setFont(plainFont8);
      labelWidth_.setHorizontalAlignment(JLabel.CENTER);
      labelWidth_.setText("");

      final JButton centeredMinusButton = new JButton();
      centeredMinusButton.setFont(plainFont10);
      centeredMinusButton.setText("-");
      centeredMinusButton.addActionListener(arg0 -> {
         --centeredFrames_;
         if (centeredFrames_ < 1) {
            centeredFrames_ = 1;
         }
         labelWidth_.setText(String.format("%dx%d", centeredFrames_, centeredFrames_));
         updateCenteredSizeLabel();
      });
      // Added in left-to-right order: minus, count, plus.
      super.getContentPane().add(centeredMinusButton, "cell 1 4, aligny top, w 36!, h 19!");
      super.getContentPane().add(labelWidth_,
            "cell 1 4, aligny top, gapleft 0, gapright 0, w 21!, h 19!");
      super.getContentPane().add(centeredPlusButton, "cell 1 4, aligny top, w 36!, h 19!");

      labelWidthUmPx_.setFont(plainFont8);
      labelWidthUmPx_.setHorizontalAlignment(JLabel.CENTER);
      labelWidthUmPx_.setText("");
      super.getContentPane().add(labelWidthUmPx_, "cell 1 5, aligny top, w 93!, h 14!");


      // "Refine Z" opens the mesh-leveling overview.  Only meaningful for grids,
      // so it is disabled in Line mode along with the other grid-only controls.
      // It is also disabled until at least two corners have been set (see
      // updateRefineZEnabled()).
      refineZButton_.setFont(plainFont10);
      refineZButton_.setText("Refine Z...");
      refineZButton_.setEnabled(false);
      refineZButton_.addActionListener(arg0 -> openRefineZ());
      super.getContentPane().add(refineZButton_,
            "cell 0 10 3 1, alignx left, gapleft 10, gaptop 8, w 140!, h 23!");

      final JComponent[] lineDisableComponents = {
            goToBottomButton, goToTopButton, labelTop_,
            setBottomButton, setTopButton, labelBottom_};

      final JRadioButton gridButton = new JRadioButton("Grid");
      gridButton.setFont(plainFont10);
      gridButton.addActionListener(e -> {
         for (JComponent component : lineDisableComponents) {
            component.setEnabled(true);
         }
         settings.putBoolean(GRID_SELECTED, true);
         updateRefineZEnabled();
      });
      gridButton.setSelected(settings.getBoolean(GRID_SELECTED, true));
      super.getContentPane().add(gridButton, "cell 0 6, alignx left, gapleft 10");

      final JRadioButton lineButton = new JRadioButton("Line");
      lineButton.setFont(plainFont10);
      lineButton.addActionListener(e -> {
         for (JComponent component : lineDisableComponents) {
            component.setEnabled(false);
         }
         settings.putBoolean(GRID_SELECTED, false);
         updateRefineZEnabled();
      });
      lineButton.setSelected(!settings.getBoolean(GRID_SELECTED, false));
      super.getContentPane().add(lineButton, "cell 0 7, alignx left, gapleft 10");

      if (lineButton.isSelected()) {
         for (JComponent component : lineDisableComponents) {
            component.setEnabled(false);
         }
      }

      ButtonGroup buttonGroup = new ButtonGroup();
      buttonGroup.add(gridButton);
      buttonGroup.add(lineButton);

      final JLabel overlapLabel = new JLabel();
      overlapLabel.setFont(plainFont10);
      overlapLabel.setText("Overlap");
      super.getContentPane().add(overlapLabel, "cell 0 9 3 1, alignx left, gaptop 2");

      overlapField_ = new JTextField();
      overlapField_.setFont(plainFont10);
      overlapField_.setText(settings.getString(OVERLAP_PREF, "0"));
      overlapField_.addActionListener(arg0 -> {
         settings.putString(OVERLAP_PREF, overlapField_.getText());
         updateCenteredSizeLabel();
      });
      super.getContentPane().add(overlapField_, "cell 0 9, w 40!");

      String[] unitStrings = {"um", "px", "%"};
      JComboBox<String> overlapUnitsCombo = new JComboBox<>(unitStrings);
      overlapUnitsCombo.setSelectedItem(settings.getString(OVERLAP_UNIT_PREF, unitStrings[0]));
      overlapUnit_ = TileCreator.OverlapUnitEnum.values()[overlapUnitsCombo.getSelectedIndex()];
      overlapUnitsCombo.addActionListener(arg0 -> {
         @SuppressWarnings("unchecked")
         JComboBox<String> cb = (JComboBox<String>) arg0.getSource();
         overlapUnit_ = TileCreator.OverlapUnitEnum.values()[cb.getSelectedIndex()];
         settings.putString(OVERLAP_UNIT_PREF, unitStrings[cb.getSelectedIndex()]);
         updateCenteredSizeLabel();
      });
      super.getContentPane().add(overlapUnitsCombo, "cell 0 9, wmin 40");

      final JLabel pixelSizeLabel = new JLabel();
      pixelSizeLabel.setFont(plainFont10);
      pixelSizeLabel.setText("Pixel Size [um]");
      super.getContentPane().add(pixelSizeLabel, "cell 0 9, gapleft 6");

      pixelSizeField_ = new JTextField();
      pixelSizeField_.setFont(plainFont10);
      pixelSizeField_.setText(NumberUtils.doubleToDisplayString(core_.getPixelSizeUm()));
      pixelSizeField_.addActionListener(arg0 -> updateCenteredSizeLabel());
      super.getContentPane().add(pixelSizeField_, "cell 0 9, w 35!");

      final JLabel prefixLabel = new JLabel();
      prefixLabel.setFont(plainFont10);
      prefixLabel.setText("Prefix");
      super.getContentPane().add(prefixLabel, "cell 0 9, gapleft 6");

      JTextField prefixField = new JTextField();
      prefixField.setFont(plainFont10);
      prefixField.setText(settings.getString(PREFIX_PREF, "Pos"));
      super.getContentPane().add(prefixField, "cell 0 9, w 40!");

      final JButton okButton = new JButton();
      okButton.setFont(plainFont10);
      okButton.setText("OK");
      okButton.addActionListener(arg0 -> {
         settings.putString(OVERLAP_PREF, overlapField_.getText());
         settings.putString(PREFIX_PREF, prefixField.getText());
         addToPositionList();
      });
      super.getContentPane().add(okButton, "cell 0 11, gaptop 7, w 93!, h 23!");

      final JButton cancelButton = new JButton();
      cancelButton.setFont(plainFont10);
      cancelButton.addActionListener(arg0 -> dispose());
      cancelButton.setText("Cancel");
      super.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
      super.getContentPane().add(cancelButton, "cell 1 11, gaptop 7, w 93!, h 23!");

      final JButton resetButton = new JButton();
      resetButton.setFont(plainFont10);
      resetButton.addActionListener(arg0 -> reset());
      resetButton.setText("Reset");
      super.getContentPane().add(resetButton, "cell 2 11, gaptop 7, w 93!, h 23!");
      super.pack();

      studio.events().registerForEvents(this);
   }

   @Override
   public void dispose() {
      studio_.profile().getSettings(TileCreatorDlg.class).putString(
            OVERLAP_PREF, overlapField_.getText());
      positionListDlg_.activateAxisTable(true);
      super.dispose();
   }

   /**
    * Handles event that signals that Micro-Manager is shutting down.
    *
    * @param se the event.
    */
   @Subscribe
   public void shuttingDown(ShutdownCommencingEvent se) {
      if (se.isCanceled()) {
         return;
      }

      studio_.profile().getSettings(TileCreatorDlg.class).putString(
            OVERLAP_PREF, overlapField_.getText());
      dispose();
   }

   /**
    * Store current xyPosition.
    * Only store positions of drives selected in PositionList
    */
   private MultiStagePosition markPosition(int location) {
      MultiStagePosition msp = new MultiStagePosition();

      try {
         // read 1-axis stages
         final StrVector zStages = positionListDlg_.get1DAxes();
         if (zStages.size() > 0) {
            msp.setDefaultZStage(zStages.get(0));
            for (int i = 0; i < zStages.size(); i++) {
               StagePosition sp = StagePosition.create1D(
                     zStages.get(i), core_.getPosition(zStages.get(i)));
               msp.add(sp);
            }
         }

         // and 2 axis default stage
         final String xyStage = positionListDlg_.get2DAxis();
         if (xyStage != null) {
            msp.setDefaultXYStage(xyStage);
            StagePosition sp = StagePosition.create2D(
                  xyStage, core_.getXPosition(xyStage), core_.getYPosition(xyStage));
            msp.add(sp);
         }
      } catch (Exception e) {
         ReportingUtils.showError(e, this);
      }

      endPosition_[location] = msp;
      endPositionSet_[location] = true;
      updateRefineZEnabled();

      return msp;

   }

   /**
    * Enables the Refine Z button only when in Grid mode and at least two
    * corners have been set (the minimum the TileCreator needs).
    */
   private void updateRefineZEnabled() {
      final MutablePropertyMapView settings = studio_.profile().getSettings(
            TileCreatorDlg.class);
      boolean gridMode = settings.getBoolean(GRID_SELECTED, true);
      int cornersSet = 0;
      for (boolean set : endPositionSet_) {
         if (set) {
            cornersSet++;
         }
      }
      refineZButton_.setEnabled(gridMode && cornersSet >= 2);
   }

   /**
    * Update display of the current xy position.
    */
   private String thisPosition(MultiStagePosition msp) {
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < msp.size(); i++) {
         StagePosition sp = msp.get(i);
         sb.append(sp.getVerbose()).append("\n");
      }

      return sb.toString();
   }

   /**
    * Updates the labelWidthUmPx_ field when the number of frames in
    * a centered grid is changed.
    */

   private void updateCenteredSizeLabel() {
      try {
         double[] centeredSize = getCenteredSize();
         if (centeredSize[0] == 0.0) {
            labelWidthUmPx_.setText("");
         } else {
            labelWidthUmPx_.setText((int) centeredSize[0] + "x" + (int) centeredSize[1] + "um");
         }
      } catch (TileCreatorException tex) {
         // most likely zero pixel size no need to update
      }
   }

   /**
    * Compute the um size of an nxn grid.
    */

   private double[] getCenteredSize() throws TileCreatorException {
      double pixelSizeUm = getPixelSizeUm();
      double imageSizeXUm = tileCreator_.getImageSize(pixelSizeUm)[0];
      double imageSizeYUm = tileCreator_.getImageSize(pixelSizeUm)[1];

      double overlap = getOverlap();
      double tileSizeXUm = tileCreator_.getTileSize(overlap, overlapUnit_, pixelSizeUm)[0];
      double tileSizeYUm = tileCreator_.getTileSize(overlap, overlapUnit_, pixelSizeUm)[1];

      double overlapXUm = imageSizeXUm - tileSizeXUm;
      double overlapYUm = imageSizeYUm - tileSizeYUm;

      double totalXUm = tileSizeXUm * centeredFrames_ + overlapXUm;
      double totalYUm = tileSizeYUm * centeredFrames_ + overlapYUm;

      return new double[] {totalXUm, totalYUm};
   }

   /**
    * Updates all four positions to create a grid that is centered at the
    * current location and has a total diameter with the specified number
    * of frames.
    */
   private void centerGridHere() throws TileCreatorException {
      double pixelSizeUm = getPixelSizeUm();
      double imageSizeXUm = tileCreator_.getImageSize(pixelSizeUm)[0];
      double imageSizeYUm = tileCreator_.getImageSize(pixelSizeUm)[1];

      double[] centeredSize = getCenteredSize();
      if (centeredSize[0] == 0.0) {
         return;
      }

      double offsetXUm = centeredSize[0] / 2.0 - imageSizeXUm / 2.0 - 1;
      double offsetYUm = centeredSize[1] / 2.0 - imageSizeYUm / 2.0 - 1;

      for (int location = 0; location < 4; ++location) {
         // get the current position
         MultiStagePosition msp = new MultiStagePosition();
         StringBuilder sb = new StringBuilder();

         // read 1-axis stages
         try {
            final StrVector zStages = positionListDlg_.get1DAxes();
            if (zStages.size() > 0) {
               msp.setDefaultZStage(zStages.get(0));
               for (int i = 0; i < zStages.size(); i++) {
                  StagePosition sp = StagePosition.create1D(
                        zStages.get(i), core_.getPosition(zStages.get(i)));
                  msp.add(sp);
                  sb.append(sp.getVerbose()).append("\n");
               }
            }

            // read 2-axis stages
            final String xyStage = positionListDlg_.get2DAxis();
            if (xyStage != null) {
               msp.setDefaultXYStage(xyStage);
               StagePosition sp = StagePosition.create2D(
                     xyStage, core_.getXPosition(xyStage), core_.getYPosition(xyStage));

               switch (location) {
                  case 0: // top
                     sp.set2DPosition(xyStage,
                           core_.getXPosition(xyStage),
                           core_.getYPosition(xyStage) + offsetYUm);
                     break;
                  case 1: // right
                     sp.set2DPosition(xyStage,
                           core_.getXPosition(xyStage) + offsetXUm,
                           core_.getYPosition(xyStage));
                     break;
                  case 2: // bottom
                     sp.set2DPosition(xyStage,
                           core_.getXPosition(xyStage),
                           core_.getYPosition(xyStage) - offsetYUm);
                     break;
                  case 3: // left
                     sp.set2DPosition(xyStage,
                           core_.getXPosition(xyStage) - offsetXUm,
                           core_.getYPosition(xyStage));
                     break;
                  default:
                     throw new IllegalStateException("Unexpected value: " + location);
               }
               msp.add(sp);
               sb.append(sp.getVerbose()).append("\n");
            }
         } catch (Exception e) {
            ReportingUtils.showError(e, this);
         }

         endPosition_[location] = msp;
         endPositionSet_[location] = true;

         switch (location) {
            case 0: // top
               labelTop_.setText(sb.toString());
               break;
            case 1: // right
               labelRight_.setText(sb.toString());
               break;
            case 2: // bottom
               labelBottom_.setText(sb.toString());
               break;
            case 3: // left
               labelLeft_.setText(sb.toString());
               break;
            default:
               throw new IllegalStateException("Unexpected value: " + location);
         }
      }
      updateRefineZEnabled();
   }

   private double getPixelSizeUm() throws TileCreatorDlg.TileCreatorException {
      // check if we are calibrated, TODO: allow input of image size
      double pixSizeUm = 0.0;
      try {
         pixSizeUm = NumberUtils.displayStringToDouble(pixelSizeField_.getText());
      } catch (ParseException e) {
         ReportingUtils.logError(e);
      }
      if (pixSizeUm <= 0.0) {
         JOptionPane.showMessageDialog(this,
               "Pixel Size should be a value > 0 (usually 0.1 -1 um).  "
                     + "It should be experimentally determined. ");
         throw new TileCreatorDlg.TileCreatorException("Zero pixel size");
      }

      return pixSizeUm;
   }

   private double getOverlap() {
      try {
         return NumberUtils.displayStringToDouble(overlapField_.getText());
      } catch (ParseException e) {
         ReportingUtils.logError(e, "Number Parse error in Tile Creator Dialog");
         return 0;
      }
   }

   /**
    * Create the tile list based on user input, pixelsize, and imagesize.
    */
   private void addToPositionList() {
      // Sanity check: don't create any positions if there is no XY stage to
      // use.
      String xyStage = positionListDlg_.get2DAxis();
      if (xyStage == null) {
         return;
      }
      numericPrefix_ += 1;
      double overlap = getOverlap();
      double pixelSizeUm;
      try {
         pixelSizeUm = getPixelSizeUm();
      } catch (TileCreatorDlg.TileCreatorException ex) {
         ReportingUtils.showError(ex, this);
         return;
      }
      final MutablePropertyMapView settings = studio_.profile().getSettings(TileCreatorDlg.class);
      StrVector zStages = positionListDlg_.get1DAxes();
      PositionList posList;
      final PositionList endPoints = new PositionList();
      String prefix = settings.getString(PREFIX_PREF, "Pos");
      if (settings.getBoolean(GRID_SELECTED, true)) {
         for (MultiStagePosition multiStagePosition : endPosition_) {
            // We don't want to send null positions to the tile creator.
            if (multiStagePosition != null) {
               endPoints.addPosition(multiStagePosition);
            }
         }
         posList = tileCreator_.createTiles(overlap, overlapUnit_,
               endPoints.getPositions(), pixelSizeUm, prefix + "-" + numericPrefix_,
               xyStage, zStages, ZGenerator.Type.SHEPINTERPOLATE);
      } else {
         if (endPosition_[1] == null || endPosition_[3] == null) {
            studio_.logs().showError("Please set the left and right positions", this);
            return;
         }
         endPoints.addPosition(endPosition_[3]); // left
         endPoints.addPosition(endPosition_[1]); // right
         posList = tileCreator_.createLine(overlap, overlapUnit_,
               endPoints.getPositions(), pixelSizeUm, prefix + "-" + numericPrefix_,
               xyStage, zStages, ZGenerator.Type.SHEPINTERPOLATE);
      }
      // Add to position list
      // Increment prefix for these positions
      if (posList != null) {
         MultiStagePosition[] msps = posList.getPositions();
         for (MultiStagePosition msp : msps) {
            positionListDlg_.addPosition(msp, msp.getLabel());
         }
         positionListDlg_.activateAxisTable(true);
         dispose();
      }
   }

   /**
    * Claims the next numeric prefix suffix (used to disambiguate repeated
    * generations).  Called by {@link RefineZDlg} when it actually generates a
    * position list, so opening Refine Z without applying does not consume a
    * number.
    *
    * @return the next numeric prefix value
    */
   int nextNumericPrefix() {
      numericPrefix_ += 1;
      return numericPrefix_;
   }

   /**
    * Opens the Refine Z (mesh leveling) window for the current grid.  Gathers
    * the same context as {@link #addToPositionList} (XY stage, overlap, pixel
    * size, checked Z stages, corner positions) and the precomputed grid
    * geometry, then hands them to a {@link RefineZDlg}.
    */
   private void openRefineZ() {
      String xyStage = positionListDlg_.get2DAxis();
      if (xyStage == null) {
         return;
      }
      final double overlap = getOverlap();
      double pixelSizeUm;
      try {
         pixelSizeUm = getPixelSizeUm();
      } catch (TileCreatorDlg.TileCreatorException ex) {
         ReportingUtils.showError(ex, this);
         return;
      }
      final StrVector zStages = positionListDlg_.get1DAxes();
      final PositionList endPoints = new PositionList();
      for (MultiStagePosition multiStagePosition : endPosition_) {
         if (multiStagePosition != null) {
            endPoints.addPosition(multiStagePosition);
         }
      }
      if (endPoints.getNumberOfPositions() < 2) {
         ReportingUtils.showError("Set at least two corners first", this);
         return;
      }

      TileGrid grid = tileCreator_.computeGrid(overlap, overlapUnit_,
            endPoints.getPositions(), pixelSizeUm, xyStage);
      if (grid == null) {
         return;
      }

      // Pass the unnumbered prefix; RefineZDlg claims a number via
      // nextNumericPrefix() only when it actually generates positions, so
      // opening and cancelling Refine Z does not consume a label number.
      final MutablePropertyMapView settings = studio_.profile().getSettings(
            TileCreatorDlg.class);
      String prefixBase = settings.getString(PREFIX_PREF, "Pos");

      RefineZDlg dlg = new RefineZDlg(core_, studio_, positionListDlg_, this, tileCreator_,
            grid, overlap, overlapUnit_, pixelSizeUm, xyStage, zStages,
            endPoints.getPositions(), prefixBase);
      dlg.setVisible(true);
   }

   /**
    * Delete all positions from the dialog and update labels. Re-read pixel
    * calibration - when available - from the core
    */
   private void reset() {
      for (int i = 0; i < 4; i++) {
         endPositionSet_[i] = false;
      }
      labelTop_.setText("");
      labelRight_.setText("");
      labelBottom_.setText("");
      labelLeft_.setText("");
      labelWidth_.setText("");
      labelWidthUmPx_.setText("");

      double pxsz = core_.getPixelSizeUm();
      pixelSizeField_.setText(NumberUtils.doubleToDisplayString(pxsz));
      centeredFrames_ = 0;
      updateRefineZEnabled();
   }

   /**
    * Move stage to position.
    */
   private void goToPosition(MultiStagePosition position) {
      try {
         MultiStagePosition.goToPosition(position, core_);
      } catch (Exception e) {
         ReportingUtils.logError(e);
      }
   }

   /**
    * Handles the event signalling that the pixel size changed.
    *
    * @param event the event.
    */
   @Subscribe
   public void onPixelSizeChanged(PixelSizeChangedEvent event) {
      pixelSizeField_.setText(NumberUtils.doubleToDisplayString(
            event.getNewPixelSizeUm()));
      updateCenteredSizeLabel();
   }

   private class TileCreatorException extends Exception {

      private static final long serialVersionUID = -84723856111238971L;
      private Throwable cause;
      private static final String MSG_PREFIX = "MMScript error: ";

      public TileCreatorException(String message) {
         super(MSG_PREFIX + message);
      }

      public TileCreatorException(Throwable t) {
         super(MSG_PREFIX + t.getMessage());
         this.cause = t;
      }

      @Override
      public Throwable getCause() {
         return this.cause;
      }
   }
}
