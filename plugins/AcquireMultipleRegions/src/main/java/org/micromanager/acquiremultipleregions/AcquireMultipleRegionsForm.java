

package org.micromanager.acquiremultipleregions;

import java.awt.Font;
import java.awt.event.ActionEvent;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.AbstractListModel;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JTable;
import javax.swing.table.AbstractTableModel;
import mmcorej.DeviceType;
import mmcorej.StrVector;
import net.miginfocom.swing.MigLayout;
import org.micromanager.ApplicationUiScale;
import org.micromanager.MultiStagePosition;
import org.micromanager.PositionList;
import org.micromanager.StagePosition;
import org.micromanager.Studio;
import org.micromanager.acquisition.SequenceSettings;
import org.micromanager.data.Datastore;
import org.micromanager.internal.positionlist.utils.TileCreator;
import org.micromanager.internal.positionlist.utils.ZGenerator;
import org.micromanager.internal.utils.FileDialogs;
import org.micromanager.internal.utils.ReportingUtils;

/**
 * @author kthorn
 */
public class AcquireMultipleRegionsForm extends javax.swing.JFrame {
   private final Studio gui_;
   private final ApplicationUiScale ui_;
   private final mmcorej.CMMCore mmc_;
   private final TileCreator tileCreator_;
   private final RegionListModel rlm_;
   private Region currentRegion_;
   private static final String MSG_PREFIX = "AcquireMultipleRegions: ";
   private final JTable axisTable_;
   private final AxisTableModel axisModel_;
   private final AxisList axisList_;
   public int userParameter1;

   /**
    * Creates new form AcquireMultipleRegionsForm
    *
    * @param gui
    */
   public AcquireMultipleRegionsForm(Studio gui) {
      rlm_ = new RegionListModel();
      gui_ = gui;
      ui_ = gui_.app().uiScale();
      mmc_ = gui_.core();
      tileCreator_ = new TileCreator(mmc_, this.getRootPane());
      initComponents();
      super.setIconImage(java.awt.Toolkit.getDefaultToolkit().getImage(
            getClass().getResource("/org/micromanager/icons/microscope.gif")));
      currentRegion_ =
            new Region(new PositionList(), directoryText.getText(), filenameText.getText());

      //From PositionListDlg
      axisTable_ = new JTable();
      axisTable_.setFont(ui_.font(Font.PLAIN, 10));
      ui_.fitRowHeight(axisTable_);
      axisList_ = new AxisList();
      axisModel_ = new AxisTableModel();
      axisTable_.setModel(axisModel_);
      axisPane.setViewportView(axisTable_);

      //populate zDropdown
      zTypeDropdown.setModel(new DefaultComboBoxModel<ZGenerator.Type>(ZGenerator.Type.values()));

      userParameter1 = 1;
   }

   //From PositionListDlg
   private class AxisData {
      private boolean use_;
      private final String axisName_;

      public AxisData(boolean use, String axisName) {
         use_ = use;
         axisName_ = axisName;
      }

      public boolean getUse() {
         return use_;
      }

      public String getAxisName() {
         return axisName_;
      }

      public void setUse(boolean use) {
         use_ = use;
      }
   }

   //From PositionListDlg
   public class AxisList {
      private ArrayList<AxisData> axisList_;

      public AxisList() {
         this.axisList_ = new ArrayList<AxisData>();
         // Initialize the axisList.
         try {
            // add 1D stages
            StrVector stages = mmc_.getLoadedDevicesOfType(DeviceType.StageDevice);
            for (int i = 0; i < stages.size(); i++) {
               axisList_.add(new AxisData(true, stages.get(i)));
            }
         } catch (Exception e) {
            handleError(e);
         }
      }

      private AxisData get(int i) {
         if (i >= 0 && i < axisList_.size()) {
            return axisList_.get(i);
         }
         return null;
      }

      private int getNumberOfPositions() {
         return axisList_.size();
      }

      public boolean use(String axisName) {
         for (int i = 0; i < axisList_.size(); i++) {
            if (axisName.equals(get(i).getAxisName())) {
               return get(i).getUse();
            }
         }
         // not in the list??  It might be time to refresh the list.  
         return true;
      }
   }

   //From PositionListDlg
   private class AxisTableModel extends AbstractTableModel {
      private boolean isEditable_ = true;
      public final String[] columnNames_ = new String[] {
            "Use",
            "Axis"
      };

      @Override
      public int getRowCount() {
         return axisList_.getNumberOfPositions();
      }

      @Override
      public int getColumnCount() {
         return columnNames_.length;
      }

      @Override
      public String getColumnName(int columnIndex) {
         return columnNames_[columnIndex];
      }

      @Override
      public Object getValueAt(int rowIndex, int columnIndex) {
         AxisData aD = axisList_.get(rowIndex);
         if (aD != null) {
            if (columnIndex == 0) {
               return aD.getUse();
            } else if (columnIndex == 1) {
               return aD.getAxisName();
            }
         }
         return null;
      }

      @Override
      public Class<?> getColumnClass(int c) {
         return getValueAt(0, c).getClass();
      }

      public void setEditable(boolean state) {
         isEditable_ = state;
         if (state) {
            for (int i = 0; i < getRowCount(); i++) {

            }
         }
      }

      @Override
      public boolean isCellEditable(int rowIndex, int columnIndex) {
         if (columnIndex == 0) {
            return isEditable_;
         }
         return false;
      }

      @Override
      public void setValueAt(Object value, int rowIndex, int columnIndex) {
         if (columnIndex == 0) {
            axisList_.get(rowIndex).setUse((Boolean) value);
            // prefs_.putBoolean(axisList_.get(rowIndex).getAxisName(), (Boolean) value);
         }
         fireTableCellUpdated(rowIndex, columnIndex);
      }
   }

   private class RegionListModel extends AbstractListModel<String> {
      public RegionList regions_;

      private RegionListModel() {
         this.regions_ = new RegionList();
      }

      @Override
      public int getSize() {
         return regions_.getNumberOfRegions();
      }

      @Override
      public String getElementAt(int index) {
         Region r = regions_.getRegion(index);
         return r.name();
      }

      public void addRegion(Region r) {
         regions_.addRegion(r);
         fireIntervalAdded(this, regions_.getNumberOfRegions(), regions_.getNumberOfRegions());
      }

      public void deleteRegion(int index) {
         regions_.removeRegion(index);
         fireIntervalRemoved(this, index, index);
      }

      public Region getRegion(int index) {
         Region r = regions_.getRegion(index);
         return r;
      }

      public void clearRegions() {
         this.regions_ = new RegionList();
         fireIntervalAdded(this, 0, 0);
      }

      public void saveRegions(Path path) {
         this.regions_.saveRegions(path);
      }

      public void loadRegions(File f, File newDir) {
         clearRegions();
         int regionsLoaded = regions_.loadRegions(f, newDir);
         fireIntervalAdded(this, 0, regionsLoaded - 1);
      }
   }

   class AcqThread extends Thread {
      @Override
      public void run() {
         for (int i = 0; i < rlm_.getSize(); i++) {
            Region currRegion = rlm_.getRegion(i);
            ZGenerator.Type zGenType = (ZGenerator.Type) zTypeDropdown.getSelectedItem();
            String xyStage = mmc_.getXYStageDevice();
            StrVector zStages = new StrVector();
            for (int axNum = 0; axNum < axisList_.getNumberOfPositions(); axNum++) {
               AxisData ad = axisList_.get(axNum);
               if (ad.getUse()) {
                  zStages.add(ad.getAxisName());
               }
            }
            try {
               statusText.setText("Acquiring region " + String.valueOf(i));
               //turn on position list, turn off time lapse
               SequenceSettings.Builder currSettingsB =
                     gui_.acquisitions().getAcquisitionSettings().copyBuilder();
               currSettingsB.usePositionList(true);
               currSettingsB.numFrames(1);
               gui_.acquisitions().setAcquisitionSettings(currSettingsB.build());
               // TODO: ensure saving chooses the correct format. This logic
               // became lost in the MM2.0 refactoring.
               // gui_.compat().setImageSavingFormat(org.micromanager.acquisition.internal
               // .TaggedImageStorageMultipageTiff.class);
               // update positionlist with grid
               // gui_.positions().setPositionList(currRegion.tileGrid(getXFieldSize(),
               // getYFieldSize(), axisList_, zGenType_));

               double overlap = Double.parseDouble(overlapText.getText());
               double pixelSizeUm = mmc_.getPixelSizeUm();
               if (pixelSizeUm == 0.0) {
                  gui_.logs().showError("Pixel Size is 0. Must set pixel size.");
                  statusText.setText("Pixel Size is 0. Must set pixel size.");
                  return;
               }
               gui_.positions().setPositionList(
                     tileCreator_.createTiles(
                           overlap,
                           TileCreator.OverlapUnitEnum.PERCENT,
                           currRegion.positions.getPositions(),
                           pixelSizeUm,
                           "1",
                           xyStage,
                           zStages,
                           zGenType
                     )
               );

               gui_.app().refreshGUI();
               Datastore store =
                     gui_.acquisitions().runAcquisition(currRegion.filename, currRegion.directory);
               store.freeze();
               gui_.displays().closeDisplaysFor(store);
               store.close();
               gui_.positions().getPositionList()
                     .save(Paths.get(store.getSavePath()).resolve("AMRposlist.pos").toFile());
            } catch (Exception ex) {
               handleError(ex);
            }
         }
         statusText.setText("Acquisition finished");
      }
   }


   /*
     Convenience function for logging errors.
     */
   private void handleError(Exception e) {
      ReportingUtils.showError(e);
   }

   /*
     Convenience function for logging messages with prefix indicating message
     is from AcquireMultipleRegions.
     */
   private void logMessage(String message) {
      ReportingUtils.logMessage(MSG_PREFIX + message);
   }

   private Region makeUniqueRegionName(Region r) {
      //update region filename and directory so its name is unique in regions_
      String filenameprefix;
      int trailingnumber;
      //regular expression for finding trailing _number
      Pattern trailingdigit = Pattern.compile("(.+_)(\\d+)");

      while (!rlm_.regions_.isFileNameUnique(r.directory, r.filename)) {
         //append _1 to filename if it doesn't end with _number
         //otherwise increment trailing number until it is unique
         Matcher matcher = trailingdigit.matcher(r.filename);
         if (matcher.matches()) {
            //update trailing number
            filenameprefix = matcher.group(1);
            trailingnumber = Integer.parseInt(matcher.group(2));
            r.filename = filenameprefix.concat(String.valueOf(trailingnumber + 1));
         } else {
            //append trailing digit
            r.filename = r.filename.concat("_1");
         }
      }
      return r;
   }

   private double getXFieldSize() {
      double fieldOverlap = Double.parseDouble(overlapText.getText()) / 100;
      double xFieldSize = mmc_.getPixelSizeUm() * mmc_.getImageWidth() * (1 - fieldOverlap);
      return xFieldSize;
   }

   private double getYFieldSize() {
      double fieldOverlap = Double.parseDouble(overlapText.getText()) / 100;
      double yFieldSize = mmc_.getPixelSizeUm() * mmc_.getImageHeight() * (1 - fieldOverlap);
      return yFieldSize;
   }

   /**
    * This method is called from within the constructor to initialize the form.
    */
   @SuppressWarnings("unchecked")
   private void initComponents() {

      zAxisButtonGroup = new javax.swing.ButtonGroup();
      jTabbedPane2 = new javax.swing.JTabbedPane();
      mainPanel = new javax.swing.JPanel();
      directoryText = new javax.swing.JTextField();
      jLabel4 = new javax.swing.JLabel();
      directoryButton = new javax.swing.JButton();
      jLabel1 = new javax.swing.JLabel();
      jScrollPane1 = new javax.swing.JScrollPane();
      acquireList = new javax.swing.JList<String>();
      jLabel2 = new javax.swing.JLabel();
      filenameText = new javax.swing.JTextField();
      addPointToRegion = new javax.swing.JButton();
      regionText = new javax.swing.JLabel();
      addPositionList = new javax.swing.JButton();
      deleteRegion = new javax.swing.JButton();
      deleteAllButton = new javax.swing.JButton();
      startAcquisition = new javax.swing.JButton();
      jPanel1 = new javax.swing.JPanel();
      jLabel3 = new javax.swing.JLabel();
      gotoTop = new javax.swing.JButton();
      gotoCenter = new javax.swing.JButton();
      gotoBottom = new javax.swing.JButton();
      gotoRight = new javax.swing.JButton();
      gotoLeft = new javax.swing.JButton();
      statusText = new javax.swing.JLabel();
      configPanel = new javax.swing.JPanel();
      overlapText = new javax.swing.JTextField();
      jLabel5 = new javax.swing.JLabel();
      axisPane = new javax.swing.JScrollPane();
      jLabel6 = new javax.swing.JLabel();
      mjLabel7 = new javax.swing.JLabel();
      zTypeDropdown = new javax.swing.JComboBox<ZGenerator.Type>();
      loadRegionsButton = new javax.swing.JButton();

      setDefaultCloseOperation(javax.swing.WindowConstants.DISPOSE_ON_CLOSE);

      directoryText.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            directoryTextActionPerformed(evt);
         }
      });

      jLabel4.setText("Directory:");
      jLabel4.setFocusable(false);

      directoryButton.setText("...");
      directoryButton.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            directoryButtonActionPerformed(evt);
         }
      });

      jLabel1.setText("Regions to Acquire");
      jLabel1.setFocusable(false);

      acquireList.setModel(rlm_);
      acquireList.setSelectionMode(javax.swing.ListSelectionModel.SINGLE_SELECTION);
      jScrollPane1.setViewportView(acquireList);

      jLabel2.setText("Filename:");
      jLabel2.setFocusable(false);

      addPointToRegion.setText("Add Point to Current Region");
      addPointToRegion.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            addPointToRegionActionPerformed(evt);
         }
      });

      regionText.setText("Current Region: 0 images");

      addPositionList.setText("Save Region for Acquisition");
      addPositionList.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            addPositionListActionPerformed(evt);
         }
      });

      deleteRegion.setText("Delete Selected Region");
      deleteRegion.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            deleteRegionActionPerformed(evt);
         }
      });

      deleteAllButton.setText("Clear Regions");
      deleteAllButton.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            deleteAllButtonActionPerformed(evt);
         }
      });

      startAcquisition.setText("Acquire All Regions");
      startAcquisition.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            startAcquisitionActionPerformed(evt);
         }
      });

      jPanel1.setBorder(javax.swing.BorderFactory.createLineBorder(new java.awt.Color(0, 0, 0)));

      jLabel3.setText("Go To Selected Region");

      gotoTop.setText("Top");
      gotoTop.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            gotoTopActionPerformed(evt);
         }
      });

      gotoCenter.setText("Center");
      gotoCenter.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            gotoCenterActionPerformed(evt);
         }
      });

      gotoBottom.setText("Bottom");
      gotoBottom.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            gotoBottomActionPerformed(evt);
         }
      });

      gotoRight.setText("Right");
      gotoRight.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            gotoRightActionPerformed(evt);
         }
      });

      gotoLeft.setText("Left");
      gotoLeft.setToolTipText("");
      gotoLeft.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            gotoLeftActionPerformed(evt);
         }
      });

      jPanel1.setLayout(new MigLayout("insets 4, gap 3"));
      jPanel1.add(jLabel3, "cell 0 0 3 1, alignx center");
      jPanel1.add(gotoTop, "cell 1 1, sg nav");
      jPanel1.add(gotoLeft, "cell 0 2, sg nav");
      jPanel1.add(gotoCenter, "cell 1 2, sg nav");
      jPanel1.add(gotoRight, "cell 2 2, sg nav");
      jPanel1.add(gotoBottom, "cell 1 3, sg nav");

      statusText.setText("Waiting for user to enter regions...");

      mainPanel.setLayout(new MigLayout("insets 10, fill", "[][grow]"));
      mainPanel.add(jLabel4, "cell 0 0");
      mainPanel.add(directoryText, "cell 0 1, w 140!, gapright 18");
      mainPanel.add(directoryButton, "cell 0 1");
      mainPanel.add(jLabel2, "cell 0 2");
      mainPanel.add(filenameText, "cell 0 3, w 191!");
      mainPanel.add(addPointToRegion, "cell 0 4, gaptop 44, sg act, wmin 189, h 41!");
      mainPanel.add(regionText, "cell 0 5, h 27!");
      mainPanel.add(addPositionList, "cell 0 6, gaptop unrel, sg act");
      mainPanel.add(deleteRegion, "cell 0 7, sg act");
      mainPanel.add(deleteAllButton, "cell 0 8, sg act");
      mainPanel.add(startAcquisition, "cell 0 9, sg act");
      mainPanel.add(statusText, "cell 0 10");
      mainPanel.add(jLabel1, "cell 1 0");
      mainPanel.add(jScrollPane1, "cell 1 1 1 7, grow, h 274");
      mainPanel.add(jPanel1, "cell 1 8 1 3, top");

      jTabbedPane2.addTab("Main", mainPanel);

      overlapText.setHorizontalAlignment(javax.swing.JTextField.RIGHT);
      overlapText.setText("10");

      jLabel5.setText("% overlap between tiles");

      jLabel6.setText("Which axes should be set at each position?");

      mjLabel7.setText("How to handle movement along those axes?");

      zTypeDropdown.setModel(new javax.swing.DefaultComboBoxModel<>(
            ZGenerator.Type.values()));

      loadRegionsButton.setText("Load Regions From Folder");
      loadRegionsButton.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            loadRegionsButtonActionPerformed(evt);
         }
      });

      configPanel.setLayout(new MigLayout("insets 12"));
      configPanel.add(overlapText, "split 2, wmin 24");
      configPanel.add(jLabel5, "wrap 7");
      configPanel.add(jLabel6, "wrap");
      configPanel.add(axisPane, "w 299!, h 100!, wrap");
      configPanel.add(mjLabel7, "wrap");
      configPanel.add(zTypeDropdown, "wrap 28");
      configPanel.add(loadRegionsButton, "wmin 191, h 47!");

      jTabbedPane2.addTab("Config", configPanel);

      getContentPane().setLayout(new MigLayout("fill, insets 0"));
      getContentPane().add(jTabbedPane2, "grow");

      pack();
   }

   private void loadRegionsButtonActionPerformed(
         java.awt.event.ActionEvent evt) {
      File f = FileDialogs.openDir(this, "Directory of .POS files",
            new FileDialogs.FileType("LoadDir", "Load Directory",
                  "D:\\Data", true, ""));
      File newDir = new File(directoryText.getText());
      rlm_.loadRegions(f, newDir);
   }

   private void gotoLeftActionPerformed(ActionEvent evt) {
      //Go to min X and center Y coordinate
      Region r;
      PositionList bBox;
      r = rlm_.getRegion(acquireList.getSelectedIndex());
      bBox = r.boundingBox();
      final MultiStagePosition center = r.center();
      final MultiStagePosition minPos = bBox.getPosition(0);
      try {
         gui_.core().setXYPosition(minPos.getX(), center.getY());
      } catch (Exception ex) {
         handleError(ex);
      }
   }

   private void gotoRightActionPerformed(ActionEvent evt) {
      //Go to max X and center Y coordinate
      Region r;
      PositionList bBox;
      r = rlm_.getRegion(acquireList.getSelectedIndex());
      bBox = r.boundingBox();
      final MultiStagePosition center = r.center();
      final MultiStagePosition maxPos = bBox.getPosition(1);
      try {
         gui_.core().setXYPosition(maxPos.getX(), center.getY());
      } catch (Exception ex) {
         handleError(ex);
      }
   }

   private void gotoBottomActionPerformed(java.awt.event.ActionEvent evt) {
      //Go to center X and min Y coordinate
      int index;
      Region r;
      PositionList bBox;
      index = acquireList.getSelectedIndex();
      r = rlm_.getRegion(index);
      bBox = r.boundingBox();
      final MultiStagePosition center = r.center();
      final MultiStagePosition minPos = bBox.getPosition(0);
      try {
         gui_.core().setXYPosition(center.getX(), minPos.getY());
      } catch (Exception ex) {
         handleError(ex);
      }
   }

   private void gotoCenterActionPerformed(
         java.awt.event.ActionEvent evt) {
      //Go to center X and Y coordinate
      Region r;
      MultiStagePosition center;
      r = rlm_.getRegion(acquireList.getSelectedIndex());
      center = r.center();
      try {
         gui_.core().setXYPosition(center.getX(), center.getY());
      } catch (Exception ex) {
         handleError(ex);
      }
   }

   private void gotoTopActionPerformed(java.awt.event.ActionEvent evt) {
      //Go to center X and max Y coordinate
      Region r;
      PositionList bBox;
      r = rlm_.getRegion(acquireList.getSelectedIndex());
      bBox = r.boundingBox();
      final MultiStagePosition center = r.center();
      final MultiStagePosition maxPos = bBox.getPosition(1);
      try {
         gui_.core().setXYPosition(center.getX(), maxPos.getY());
      } catch (Exception ex) {
         handleError(ex);
      }
   }

   private void startAcquisitionActionPerformed(
         java.awt.event.ActionEvent evt) {
      //Loop over saved regions, updating Acquisition position list and filename and acquiring
      //start separate thread for acquisition
      Path savePath;
      savePath = Paths.get(directoryText.getText()).resolve("AMRpositionLists");
      if (savePath.toFile().exists()) {
         try {
            Files.walk(savePath)
                  .sorted(Comparator.reverseOrder())
                  .map(Path::toFile)
                  .forEach(File::delete);
         } catch (Exception ex) {
            ReportingUtils.showError(ex);
         }
      }
      try {
         Thread.sleep(50);
         savePath.toFile().mkdir();
         Thread.sleep(50);
      } catch (Exception ex) {
         ReportingUtils.showError(ex);
      }
      rlm_.saveRegions(savePath);
      AcqThread a = new AcqThread();
      a.start();
   }

   private void deleteAllButtonActionPerformed(java.awt.event.ActionEvent evt) {
      rlm_.clearRegions();
   }

   private void deleteRegionActionPerformed(java.awt.event.ActionEvent evt) {
      rlm_.deleteRegion(acquireList.getSelectedIndex());
   }

   private void addPositionListActionPerformed(java.awt.event.ActionEvent evt) {
      currentRegion_.directory = directoryText.getText();
      currentRegion_.filename = filenameText.getText();
      //make sure region name is unique
      currentRegion_ = makeUniqueRegionName(currentRegion_);
      filenameText.setText(currentRegion_.filename); //in case filename has changed
      rlm_.addRegion(currentRegion_);
      currentRegion_ =
            new Region(new PositionList(), directoryText.getText(), filenameText.getText()); //clear
      regionText.setText("Current Region: 0 images");
      logMessage("Starting new Region");
   }

   private void addPointToRegionActionPerformed(java.awt.event.ActionEvent evt) {
      // Record coordinates of core XY stage and all single axis (Z) stages
      // Build grid in XY and fit a plane to each Z axis
      // could consider adding checkboxes for which axes to track

      MultiStagePosition msp = new MultiStagePosition();
      msp.setDefaultXYStage(mmc_.getXYStageDevice());
      msp.setDefaultZStage(mmc_.getFocusDevice());
      String message = "";

      // read 1-axis stages
      try {
         StrVector stages = mmc_.getLoadedDevicesOfType(DeviceType.StageDevice);
         for (int i = 0; i < stages.size(); i++) {
            StagePosition sp = new StagePosition();
            sp.stageName = stages.get(i);
            sp.numAxes = 1;
            sp.x = mmc_.getPosition(stages.get(i));
            msp.add(sp);
            message = message + sp.stageName + ": " + Double.toString(sp.x) + " ";
         }

         StagePosition sp = new StagePosition();
         sp.stageName = mmc_.getXYStageDevice();
         sp.numAxes = 2;
         sp.x = mmc_.getXPosition(mmc_.getXYStageDevice());
         sp.y = mmc_.getYPosition(mmc_.getXYStageDevice());
         msp.add(sp);
         message = "Added point X: " + Double.toString(sp.x) + " Y: "
               + Double.toString(sp.y) + " " + message;

         currentRegion_.positions.addPosition(msp);
         //update text
         int nX = currentRegion_.getNumXTiles(getXFieldSize());
         int nY = currentRegion_.getNumYTiles(getYFieldSize());
         String fieldSize = "Current Region: " + String.valueOf(nX * nY)
               + " images (" + String.valueOf(nX) + " x " + String.valueOf(nY) + ")";
         regionText.setText(fieldSize);
         //log position added and new grid coordinates
         logMessage(message);
         logMessage("Grid now " + Integer.toString(nX) + " x " + Integer.toString(nY));
      } catch (Exception e) {
         handleError(e);
      }
   }

   private void directoryButtonActionPerformed(java.awt.event.ActionEvent evt) {
      File f = FileDialogs.openDir(this, "Directory to save to",
            new FileDialogs.FileType("SaveDir", "Save Directory",
                  "D:\\Data", true, ""));
      directoryText.setText(f.getAbsolutePath());
   }

   private void directoryTextActionPerformed(ActionEvent evt) {
      // TODO add your handling code here:
   }

   private javax.swing.JList<String> acquireList;
   private javax.swing.JButton addPositionList;
   private javax.swing.JButton deleteRegion;
   private javax.swing.JButton directoryButton;
   private javax.swing.JTextField directoryText;
   private javax.swing.JTextField filenameText;
   private javax.swing.JButton gotoBottom;
   private javax.swing.JButton gotoCenter;
   private javax.swing.JButton gotoLeft;
   private javax.swing.JButton gotoRight;
   private javax.swing.JButton gotoTop;
   private javax.swing.JButton startAcquisition;
   private javax.swing.JButton addPointToRegion;
   private javax.swing.JScrollPane axisPane;
   private javax.swing.JPanel configPanel;
   private javax.swing.JButton deleteAllButton;
   private javax.swing.JLabel jLabel1;
   private javax.swing.JLabel jLabel2;
   private javax.swing.JLabel jLabel3;
   private javax.swing.JLabel jLabel4;
   private javax.swing.JLabel jLabel5;
   private javax.swing.JLabel jLabel6;
   private javax.swing.JPanel jPanel1;
   private javax.swing.JScrollPane jScrollPane1;
   private javax.swing.JTabbedPane jTabbedPane2;
   private javax.swing.JButton loadRegionsButton;
   private javax.swing.JPanel mainPanel;
   private javax.swing.JLabel mjLabel7;
   private javax.swing.JTextField overlapText;
   private javax.swing.JLabel regionText;
   private javax.swing.JLabel statusText;
   private javax.swing.ButtonGroup zAxisButtonGroup;
   private javax.swing.JComboBox<ZGenerator.Type> zTypeDropdown;
}
