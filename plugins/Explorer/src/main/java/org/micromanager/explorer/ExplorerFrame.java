package org.micromanager.explorer;

import java.awt.Color;
import java.awt.Toolkit;
import java.awt.event.ActionListener;
import java.io.File;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JSeparator;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import net.miginfocom.swing.MigLayout;
import org.micromanager.Studio;
import org.micromanager.internal.utils.FileDialogs;
import org.micromanager.internal.utils.WindowPositioning;
import org.micromanager.propertymap.MutablePropertyMapView;
import org.micromanager.tileddataviewer.TiledDataViewerInspectorPanelController;

/**
 * Simple dialog for the Explorer plugin.
 * Lets the user configure a temp path and tile overlap, then start/open/stop an explore session.
 */
public class ExplorerFrame extends JFrame {

   private static final int DEFAULT_WIN_X = 100;
   private static final int DEFAULT_WIN_Y = 100;
   private static final String DIALOG_TITLE = "Explorer";
   // Size group giving the Interrupt / Start / Open Existing / Help buttons the width of the
   // widest one, so the two top rows line up.
   private static final String BUTTON_SIZE = "sgx explorerButtons";
   private static final Color INTERRUPT_ACTIVE_COLOR = new Color(200, 30, 30);
   private static final String SEPARATOR_CONSTRAINTS = "span, growx, gaptop 4, gapbottom 4, wrap";

   static final String EXPLORE_TMP_PATH = "ExploreTmpPath";
   static final String EXPLORE_OVERLAP_PERCENT = "ExploreOverlapPercent";
   static final String VESSEL_TYPE = "VesselType";
   // When true, the MDA Z-stack and channel settings are ignored and every tile is
   // acquired with the microscope's current focus position and channel preset.
   static final String USE_CURRENT_SETTINGS = "UseCurrentSettings";
   // Deprecated: superseded by STORAGE_BACKEND. Used only as the fallback default when
   // STORAGE_BACKEND has never been set; no value is ever written back under this key.
   static final String USE_OME_ZARR = "UseOmeZarrStorage";
   static final String SHOW_POSITION_LIST = "ShowPositionList";
   static final String STORAGE_BACKEND = "StorageBackend";
   static final String BACKEND_NDTIFF = "NDTiff";
   static final String BACKEND_OME_ZARR = "OMEZarr";
   static final String BACKEND_OME_BIGTIFF = "OMEBigTiff";

   private final Studio studio_;
   private final MutablePropertyMapView settings_;
   private final ExplorerManager explorerManager_;

   private boolean sessionActive_ = false;
   // True only for a live (Started) session; false for an opened (read-only) dataset.
   private boolean liveSession_ = false;

   private JButton stopButton_;
   private boolean stopButtonDefaultOpaque_;
   private JComboBox<VesselType> vesselCombo_;

   // Source of the Z-stack and channel settings. Read once at session start; the radios
   // are disabled while a session runs (see updateAnchorPanels()).
   private JRadioButton mdaSettingsRadio_;
   private JRadioButton currentSettingsRadio_;

   // Create-Positions controls (live session only).
   private JButton createPositionsButton_;
   private JComboBox<String> positionToolCombo_;
   private JCheckBox withinVesselCheck_;
   private JButton generatePositionsButton_;
   private JButton clearRoiButton_;
   private JTextArea positionStatusLabel_;
   private boolean positionDrawActive_ = false;

   // Refine-Z control (opens a separate RefineZFrame).
   private JButton refineZButton_;

   // Simple-vessel anchor (coverslips): 5 corner/center buttons.
   private JPanel simpleAnchorPanel_;
   private final List<JButton> simpleAnchorButtons_ = new ArrayList<>();

   // Multi-well anchor panel: HCS calibration status + optional well selector.
   private JPanel wellAnchorPanel_;
   private JLabel hcsStatusLabel_;
   private JComboBox<String> wellRowCombo_;
   private JSpinner wellColSpinner_;
   private JButton setWellAnchorButton_;

   public org.micromanager.PropertyMap getSettings() {
      return settings_.toPropertyMap();
   }

   /** The ExplorerManager backing this window, for external scripting/automation callers. */
   public ExplorerManager getExplorerManager() {
      return explorerManager_;
   }

   public ExplorerFrame(Studio studio) {
      studio_ = studio;
      settings_ = studio_.profile().getSettings(this.getClass());
      explorerManager_ = new ExplorerManager(studio, this);

      initComponents();

      // The vessel combo is restored from the profile before its listener is attached, so
      // push the restored value through the manager here. Otherwise a remembered multi-well
      // plate would show a stale "Not found" HCS status until the selection was changed.
      explorerManager_.setVesselType(getSelectedVessel());

      super.setLocation(DEFAULT_WIN_X, DEFAULT_WIN_Y);
      WindowPositioning.setUpLocationMemory(this, this.getClass(), null);
   }

   private void initComponents() {
      super.setTitle(DIALOG_TITLE);
      URL iconUrl = getClass().getResource("/org/micromanager/icons/microscope.gif");
      if (iconUrl != null) {
         setIconImage(Toolkit.getDefaultToolkit().getImage(iconUrl));
      }
      setDefaultCloseOperation(javax.swing.WindowConstants.DISPOSE_ON_CLOSE);
      // Label column + control column; hidemode 3 so hidden panels reserve no space.
      setLayout(new MigLayout("fillx, hidemode 3", "[][grow]"));

      // Own panel so the buttons stay grouped and centered instead of following the outer
      // columns; a size group only spans one panel, so all four buttons live in it.
      final JPanel buttonRow = new JPanel(new MigLayout("insets 0"));

      // Interrupt sits alone on the top row so it is easy to hit during an acquisition.
      stopButton_ = new JButton("Interrupt");
      stopButton_.setToolTipText("Interrupt tile acquisition after the current tile finishes.");
      stopButton_.setEnabled(false);
      stopButtonDefaultOpaque_ = stopButton_.isOpaque();
      stopButton_.addActionListener(e -> explorerManager_.interruptAcquisition());
      buttonRow.add(stopButton_, "span 3, alignx center, " + BUTTON_SIZE + ", wrap");

      JButton startButton = new JButton("Start");
      startButton.setToolTipText(
            "Start explore mode. Right-click to select tiles, left-click to acquire.");
      startButton.addActionListener(e -> explorerManager_.startExplore());
      buttonRow.add(startButton, BUTTON_SIZE);

      JButton openButton = new JButton("Open Existing");
      openButton.setToolTipText("Open a previously saved Explorer dataset.");
      openButton.addActionListener(e -> openExplore());
      buttonRow.add(openButton, BUTTON_SIZE);

      JButton helpButton = new JButton("Help");
      helpButton.addActionListener(e -> JOptionPane.showMessageDialog(
            this,
            TiledDataViewerInspectorPanelController.EXPLORE_HELP_TEXT
                  + "\n\n"
                  + "Images pass through the active Data Processing Pipeline.\n"
                  + "Configure the pipeline in MM's Data Processing Pipeline window.",
            "Explorer Help", JOptionPane.PLAIN_MESSAGE));
      buttonRow.add(helpButton, BUTTON_SIZE);
      add(buttonRow, "span, align center, wrap");

      add(new JSeparator(), SEPARATOR_CONSTRAINTS);

      // Source of the Z-stack and channel settings for each tile. Locked at session start.
      add(new JLabel("Settings:"));
      boolean useCurrent = settings_.getBoolean(USE_CURRENT_SETTINGS, false);
      mdaSettingsRadio_ = new JRadioButton("From MDA", !useCurrent);
      currentSettingsRadio_ = new JRadioButton("Current", useCurrent);
      ButtonGroup settingsGroup = new ButtonGroup();
      settingsGroup.add(mdaSettingsRadio_);
      settingsGroup.add(currentSettingsRadio_);
      mdaSettingsRadio_.setToolTipText(
            "Use the Z-stack and channel settings from the MDA window.");
      currentSettingsRadio_.setToolTipText(
            "<html>Ignore the MDA Z-stack and channel settings; acquire each tile at the<br>"
            + "current focus position with the current channel preset.</html>");
      ActionListener settingsSourceListener = e ->
            settings_.putBoolean(USE_CURRENT_SETTINGS, currentSettingsRadio_.isSelected());
      mdaSettingsRadio_.addActionListener(settingsSourceListener);
      currentSettingsRadio_.addActionListener(settingsSourceListener);
      add(mdaSettingsRadio_, "split 2");
      add(currentSettingsRadio_, "wrap");

      add(new JLabel("Tmp Path:"));
      JTextField tmpPathField = new JTextField(25);
      tmpPathField.setToolTipText(
            "Directory for temporary explore data (uses system temp dir if empty)");
      tmpPathField.setText(settings_.getString(EXPLORE_TMP_PATH,
            System.getProperty("java.io.tmpdir")));
      tmpPathField.getDocument().addDocumentListener(new DocumentListener() {
         @Override
         public void insertUpdate(DocumentEvent e) {
            settings_.putString(EXPLORE_TMP_PATH, tmpPathField.getText());
         }

         @Override
         public void removeUpdate(DocumentEvent e) {
            settings_.putString(EXPLORE_TMP_PATH, tmpPathField.getText());
         }

         @Override
         public void changedUpdate(DocumentEvent e) {
            settings_.putString(EXPLORE_TMP_PATH, tmpPathField.getText());
         }
      });
      add(tmpPathField, "split 3, growx");

      JButton fromMdaButton = new JButton("from MDA");
      fromMdaButton.setToolTipText("Copy directory root from MDA Window");
      fromMdaButton.addActionListener(e -> {
         String path = studio_.acquisitions().getAcquisitionSettings().root();
         if (path != null && !path.isEmpty()) {
            tmpPathField.setText(path);
            settings_.putString(EXPLORE_TMP_PATH, path);
         } else {
            studio_.logs().showError("No MDA directory set. Please run an MDA first.");
         }
      });
      add(fromMdaButton);

      JButton browseButton = new JButton("...");
      browseButton.setToolTipText("Browse for a temporary storage directory");
      browseButton.addActionListener(e -> {
         JFileChooser chooser = new JFileChooser();
         chooser.setDialogTitle("Select temporary storage directory");
         chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
         String current = tmpPathField.getText().trim();
         if (!current.isEmpty()) {
            chooser.setCurrentDirectory(new File(current));
         }
         if (chooser.showOpenDialog(ExplorerFrame.this) == JFileChooser.APPROVE_OPTION) {
            String path = chooser.getSelectedFile().getAbsolutePath();
            tmpPathField.setText(path);
            settings_.putString(EXPLORE_TMP_PATH, path);
         }
      });
      add(browseButton, "wrap");

      add(new JLabel("Overlap (%):"));
      SpinnerNumberModel overlapModel = new SpinnerNumberModel(10, 0, 50, 5);
      JSpinner overlapSpinner = new JSpinner(overlapModel);
      overlapSpinner.setToolTipText(
            "Percentage overlap between adjacent tiles (0-50%).");
      overlapSpinner.setValue(settings_.getInteger(EXPLORE_OVERLAP_PERCENT, 10));
      overlapSpinner.addChangeListener(e ->
            settings_.putInteger(EXPLORE_OVERLAP_PERCENT, (Integer) overlapSpinner.getValue()));
      add(overlapSpinner, "wrap");

      // Storage backend selector: NDTiff, OME-Zarr, or OME-BigTIFF (default).
      add(new JLabel("Storage:"));
      JComboBox<String> storageCombo = new JComboBox<>(new String[]{
            "NDTiff", "OME-Zarr (experimental)", "OME-BigTIFF (experimental)"});
      storageCombo.setToolTipText("<html>Storage backend for acquisitions.<br>"
            + "OME-Zarr (OME-NGFF v0.5 / Zarr v3) and OME-BigTIFF are grayscale only; "
            + "RGB falls back to NDTiff.</html>");
      // Default honors a previously-saved OME-Zarr checkbox preference, without migrating it.
      String defaultBackend = settings_.getBoolean(USE_OME_ZARR, false)
            ? BACKEND_OME_ZARR : BACKEND_OME_BIGTIFF;
      String backend = settings_.getString(STORAGE_BACKEND, defaultBackend);
      if (BACKEND_OME_ZARR.equals(backend)) {
         storageCombo.setSelectedIndex(1);
      } else if (BACKEND_OME_BIGTIFF.equals(backend)) {
         storageCombo.setSelectedIndex(2);
      } else {
         storageCombo.setSelectedIndex(0);
      }
      storageCombo.addActionListener(e -> {
         switch (storageCombo.getSelectedIndex()) {
            case 1:
               settings_.putString(STORAGE_BACKEND, BACKEND_OME_ZARR);
               break;
            case 2:
               settings_.putString(STORAGE_BACKEND, BACKEND_OME_BIGTIFF);
               break;
            default:
               settings_.putString(STORAGE_BACKEND, BACKEND_NDTIFF);
         }
      });
      add(storageCombo, "wrap");

      add(new JSeparator(), SEPARATOR_CONSTRAINTS);

      // Vessel type selector
      add(new JLabel("Vessel:"));
      vesselCombo_ = new JComboBox<>(VesselType.builtIn().toArray(new VesselType[0]));
      String savedVessel = settings_.getString(VESSEL_TYPE, VesselType.NONE.getName());
      VesselType.builtIn().stream()
            .filter(v -> v.getName().equals(savedVessel))
            .findFirst()
            .ifPresent(vesselCombo_::setSelectedItem);
      vesselCombo_.setToolTipText("Select the type of vessel on the stage");
      vesselCombo_.addActionListener(e -> {
         VesselType selected = (VesselType) vesselCombo_.getSelectedItem();
         if (selected != null) {
            settings_.putString(VESSEL_TYPE, selected.getName());
            explorerManager_.setVesselType(selected);
         }
         updateAnchorPanels();
         updatePositionToolsEnabled();
      });
      add(vesselCombo_, "wrap");

      // Panel A: simple-vessel corner/center anchor (coverslips)
      simpleAnchorPanel_ = new JPanel(new MigLayout("insets 0"));
      simpleAnchorPanel_.add(new JLabel("Anchor:"));
      for (VesselType.AnchorType at : VesselType.AnchorType.values()) {
         String label = anchorLabel(at);
         JButton btn = new JButton(label);
         btn.setToolTipText("Set current stage position as the " + label + " of the vessel");
         btn.setEnabled(false);
         btn.addActionListener(e -> explorerManager_.setVesselAnchor(at));
         simpleAnchorButtons_.add(btn);
         simpleAnchorPanel_.add(btn);
      }
      simpleAnchorPanel_.setVisible(false);
      add(simpleAnchorPanel_, "span, growx, wrap");

      // Panel B: multi-well anchor (HCS calibration + well selector)
      wellAnchorPanel_ = new JPanel(new MigLayout("insets 0"));
      wellAnchorPanel_.add(new JLabel("HCS cal:"));
      hcsStatusLabel_ = new JLabel("Not found");
      wellAnchorPanel_.add(hcsStatusLabel_, "wrap");

      wellAnchorPanel_.add(new JLabel("Anchor well:"));
      wellRowCombo_ = new JComboBox<>();
      wellRowCombo_.setToolTipText("Row of the well to use as anchor");
      wellAnchorPanel_.add(wellRowCombo_);
      wellColSpinner_ = new JSpinner(new SpinnerNumberModel(1, 1, 1, 1));
      wellColSpinner_.setToolTipText("Column of the well to use as anchor");
      wellAnchorPanel_.add(wellColSpinner_);
      setWellAnchorButton_ = new JButton("Set Anchor");
      setWellAnchorButton_.setToolTipText(
            "Set current stage position as the center of the selected well");
      setWellAnchorButton_.setEnabled(false);
      setWellAnchorButton_.addActionListener(e -> {
         int row = wellRowCombo_.getSelectedIndex();
         int col = (Integer) wellColSpinner_.getValue() - 1;
         explorerManager_.setVesselWellAnchor(row, col);
      });
      wellAnchorPanel_.add(setWellAnchorButton_, "wrap");
      wellAnchorPanel_.setVisible(false);
      add(wellAnchorPanel_, "span, growx, wrap");

      add(new JSeparator(), SEPARATOR_CONSTRAINTS);

      JCheckBox showPositionListCheck = new JCheckBox("Show Position List",
            settings_.getBoolean(SHOW_POSITION_LIST, true));
      showPositionListCheck.setToolTipText(
            "<html>Outline the positions of the Stage Position List in yellow.<br>"
            + "Only during a live (Started) session.</html>");
      showPositionListCheck.addActionListener(e -> {
         settings_.putBoolean(SHOW_POSITION_LIST, showPositionListCheck.isSelected());
         explorerManager_.setShowPositionList(showPositionListCheck.isSelected());
      });
      add(showPositionListCheck, "span, wrap");

      // Create Positions panel (live session only). Row 1 sets up the drawing, row 2 acts
      // on the drawn ROI.
      final JPanel positionPanel = new JPanel(new MigLayout("insets 0, fillx, hidemode 3"));
      createPositionsButton_ = new JButton("Create Positions");
      createPositionsButton_.setToolTipText(
            "Draw an ROI on the image, then add a tiled position list covering it.");
      createPositionsButton_.setEnabled(false);
      createPositionsButton_.addActionListener(e -> togglePositionDraw());
      positionPanel.add(createPositionsButton_);

      positionToolCombo_ = new JComboBox<>(
            new String[] {"Rectangle", "Oval", "Polygon", "Freehand"});
      positionToolCombo_.setToolTipText("Shape to draw for the position region");
      positionToolCombo_.setEnabled(false);
      positionToolCombo_.addActionListener(e -> {
         if (positionDrawActive_) {
            explorerManager_.setPositionDrawTool(selectedPositionTool());
         }
      });
      positionPanel.add(positionToolCombo_);

      withinVesselCheck_ = new JCheckBox("Only within vessel");
      withinVesselCheck_.setToolTipText(
            "Generate positions only where they fall within the vessel boundary");
      withinVesselCheck_.setEnabled(false);
      withinVesselCheck_.addActionListener(e -> {
         if (positionDrawActive_) {
            explorerManager_.updatePositionPreview(withinVesselCheck_.isSelected());
         }
      });
      positionPanel.add(withinVesselCheck_, "wrap");

      generatePositionsButton_ = new JButton("Add to Position List");
      generatePositionsButton_.setToolTipText(
            "Generate positions covering the drawn ROI using the current pixel size");
      generatePositionsButton_.setEnabled(false);
      generatePositionsButton_.addActionListener(e ->
            explorerManager_.createPositionsFromRoi(withinVesselCheck_.isSelected()));
      positionPanel.add(generatePositionsButton_, "span, split 3");

      buildRefineZPanel(positionPanel);

      clearRoiButton_ = new JButton("Clear");
      clearRoiButton_.setToolTipText("Clear the drawn ROI");
      clearRoiButton_.setEnabled(false);
      clearRoiButton_.addActionListener(e -> {
         explorerManager_.clearPositionRoi();
         setGenerateEnabled(false);
         setPositionStatus("Draw an ROI.");
      });
      positionPanel.add(clearRoiButton_, "wrap");

      // A read-only, word-wrapping JTextArea styled as a label: long status/Note text wraps to
      // multiple lines (reporting its true height to the layout, so nothing is clipped) instead
      // of widening the window.
      positionStatusLabel_ = new JTextArea("");
      // Hidden while empty so it takes up no vertical space; setPositionStatus() shows it
      // again when there is something to report.
      positionStatusLabel_.setVisible(false);
      positionStatusLabel_.setEditable(false);
      positionStatusLabel_.setFocusable(false);
      positionStatusLabel_.setLineWrap(true);
      positionStatusLabel_.setWrapStyleWord(true);
      positionStatusLabel_.setOpaque(false);
      positionStatusLabel_.setBorder(null);
      positionStatusLabel_.setFont(UIManager.getFont("Label.font"));
      // wmin 0 lets the cell shrink with the panel; wmax caps the width so text wraps.
      positionPanel.add(positionStatusLabel_, "span, growx, wmin 0, wmax 400, wrap");
      add(positionPanel, "span, growx, wrap");

      pack();
   }

   private void openExplore() {
      File result = FileDialogs.openDir(ExplorerFrame.this,
              "Select Explorer Dataset",
              FileDialogs.MM_DATA_SET);
      if (result != null) {
         File parent = result.getParentFile();
         if (parent != null) {
            FileDialogs.storePath(FileDialogs.MM_DATA_SET, parent);
         }
         // The window's own manager runs one session, live or opened. Further datasets get
         // a viewer-only manager each, so they can be open at the same time.
         if (explorerManager_.isExploring()) {
            new ExplorerManager(studio_, this, true).openExplore(result.getAbsolutePath());
         } else {
            explorerManager_.openExplore(result.getAbsolutePath());
         }
      }
   }

   /**
    * Enables or disables the Stop button.
    * Called from ExplorerManager; switches to EDT.
    */
   public void setAcquisitionInProgress(boolean inProgress) {
      SwingUtilities.invokeLater(() -> {
         if (stopButton_ == null) {
            return;
         }
         stopButton_.setEnabled(inProgress);
         // Flat fill: the Windows look and feel ignores the background of a normal JButton.
         stopButton_.setContentAreaFilled(!inProgress);
         stopButton_.setOpaque(inProgress || stopButtonDefaultOpaque_);
         stopButton_.setBackground(inProgress
               ? INTERRUPT_ACTIVE_COLOR : UIManager.getColor("Button.background"));
         stopButton_.setForeground(inProgress
               ? Color.WHITE : UIManager.getColor("Button.foreground"));
      });
   }

   /**
    * Notifies the frame that an explore session has started or stopped.
    * Enables or disables anchor controls accordingly. {@code live} is true only for a
    * Started session (not an opened, read-only dataset); Create-Positions tools are gated on it.
    * Called from ExplorerManager; switches to EDT.
    */
   public void setExploringActive(boolean active, boolean live) {
      SwingUtilities.invokeLater(() -> {
         sessionActive_ = active;
         liveSession_ = active && live;
         if (!liveSession_ && positionDrawActive_) {
            exitPositionDraw();
         }
         updateAnchorPanels();
         updatePositionToolsEnabled();
      });
   }

   /**
    * Updates the HCS calibration status label and re-evaluates well-selector enable state.
    * Called from ExplorerManager; switches to EDT.
    */
   public void setHcsCalibrationStatus(boolean found) {
      SwingUtilities.invokeLater(() -> {
         hcsStatusLabel_.setText(found ? "Found" : "Not found");
         updateAnchorPanels();
      });
   }

   /** Returns whether the "Only within vessel" checkbox is selected. */
   public boolean isWithinVesselSelected() {
      return withinVesselCheck_ != null && withinVesselCheck_.isSelected();
   }

   /**
    * Returns whether the microscope's current Z and channel settings should be used
    * instead of the MDA window's settings.
    *
    * @return true when the "Current" settings radio is selected
    */
   public boolean isUseCurrentSettingsSelected() {
      return currentSettingsRadio_ != null && currentSettingsRadio_.isSelected();
   }

   /** Returns the vessel currently selected in the combo box. */
   public VesselType getSelectedVessel() {
      VesselType v = (VesselType) vesselCombo_.getSelectedItem();
      return v != null ? v : VesselType.NONE;
   }

   private void updateAnchorPanels() {
      VesselType v = (VesselType) vesselCombo_.getSelectedItem();
      if (v == null) {
         v = VesselType.NONE;
      }
      boolean isMultiWell = !v.isNone() && v.isMultiWell();
      boolean isSimple    = !v.isNone() && !v.isMultiWell();

      simpleAnchorPanel_.setVisible(isSimple);
      wellAnchorPanel_.setVisible(isMultiWell);

      // The settings source is locked for the duration of a session: switching it mid-session
      // would change the dataset's axes shape and make already-acquired tiles disappear.
      if (mdaSettingsRadio_ != null) {
         mdaSettingsRadio_.setEnabled(!sessionActive_);
         currentSettingsRadio_.setEnabled(!sessionActive_);
      }

      simpleAnchorButtons_.forEach(b -> b.setEnabled(sessionActive_ && isSimple));

      boolean hcsFound = hcsStatusLabel_.getText().startsWith("Found");
      boolean wellAnchorEnabled = sessionActive_ && isMultiWell && !hcsFound;
      wellRowCombo_.setEnabled(wellAnchorEnabled);
      wellColSpinner_.setEnabled(wellAnchorEnabled);
      setWellAnchorButton_.setEnabled(wellAnchorEnabled);

      if (isMultiWell) {
         populateWellSelector(v);
      }

      pack();
   }

   private void populateWellSelector(VesselType v) {
      int currentRow = wellRowCombo_.getSelectedIndex();
      wellRowCombo_.removeAllItems();
      for (int r = 0; r < v.getWellRows(); r++) {
         wellRowCombo_.addItem(VesselType.getRowLabel(r));
      }
      if (currentRow >= 0 && currentRow < v.getWellRows()) {
         wellRowCombo_.setSelectedIndex(currentRow);
      }
      int currentCol = (Integer) wellColSpinner_.getValue();
      SpinnerNumberModel model = new SpinnerNumberModel(
            Math.min(currentCol, v.getWellCols()), 1, v.getWellCols(), 1);
      wellColSpinner_.setModel(model);
   }

   private ExplorerDataSource.PositionTool selectedPositionTool() {
      Object sel = positionToolCombo_.getSelectedItem();
      String name = sel != null ? sel.toString() : "Rectangle";
      switch (name) {
         case "Oval":
            return ExplorerDataSource.PositionTool.OVAL;
         case "Polygon":
            return ExplorerDataSource.PositionTool.POLYGON;
         case "Freehand":
            return ExplorerDataSource.PositionTool.FREEHAND;
         case "Rectangle":
         default:
            return ExplorerDataSource.PositionTool.RECTANGLE;
      }
   }

   private void togglePositionDraw() {
      if (positionDrawActive_) {
         exitPositionDraw();
      } else {
         positionDrawActive_ = true;
         createPositionsButton_.setText("Stop Drawing");
         explorerManager_.setPositionDrawTool(selectedPositionTool());
         setPositionStatus("Draw an ROI on the image.");
         updatePositionToolsEnabled();
      }
   }

   private void exitPositionDraw() {
      positionDrawActive_ = false;
      if (createPositionsButton_ != null) {
         createPositionsButton_.setText("Create Positions");
      }
      // setPositionDrawTool(NONE) also closes the Refine Z window and drops its points.
      explorerManager_.setPositionDrawTool(ExplorerDataSource.PositionTool.NONE);
      updatePositionToolsEnabled();
   }

   /** Enables/disables the Generate button. Called from ExplorerManager; switches to EDT. */
   public void setGenerateEnabled(boolean enabled) {
      SwingUtilities.invokeLater(() -> {
         if (generatePositionsButton_ != null) {
            generatePositionsButton_.setEnabled(enabled && liveSession_ && positionDrawActive_);
         }
         updateRefineZEnabled();
      });
   }

   /**
    * Sets the Create-Positions status text. Long messages (e.g. the pixel-size Note) wrap to
    * multiple lines rather than widening the window. Called from ExplorerManager; switches to EDT.
    */
   public void setPositionStatus(String text) {
      final String shown = (text == null) ? "" : text.trim();
      SwingUtilities.invokeLater(() -> {
         positionStatusLabel_.setText(shown);
         // Hide the (empty) status rather than leaving a blank line above the buttons.
         positionStatusLabel_.setVisible(!shown.isEmpty());
         // Re-pack so the window grows taller for a wrapped (multi-line) status, never wider.
         pack();
      });
   }

   private void updatePositionToolsEnabled() {
      if (createPositionsButton_ == null) {
         return;
      }
      createPositionsButton_.setEnabled(liveSession_);
      boolean drawing = liveSession_ && positionDrawActive_;
      // The shape can be chosen before entering draw mode, so it follows the session, not
      // the draw-mode state.
      positionToolCombo_.setEnabled(liveSession_);
      clearRoiButton_.setEnabled(drawing);
      boolean vesselSelected = !getSelectedVessel().isNone();
      withinVesselCheck_.setEnabled(drawing && vesselSelected);
      if (!drawing) {
         generatePositionsButton_.setEnabled(false);
      }
      updateRefineZEnabled();
   }

   // ===================== Refine Z =====================

   private void buildRefineZPanel(JPanel parent) {
      refineZButton_ = new JButton("Refine Z...");
      refineZButton_.setToolTipText(
            "Open the Refine Z window to measure focus at reference points and interpolate it "
            + "across the generated positions.");
      refineZButton_.setEnabled(false);
      refineZButton_.addActionListener(e -> explorerManager_.showRefineZFrame());
      parent.add(refineZButton_);
   }

   /** Enables the "Refine Z..." button when a position preview exists to refine over. */
   private void updateRefineZEnabled() {
      if (refineZButton_ == null) {
         return;
      }
      refineZButton_.setEnabled(liveSession_ && positionDrawActive_
            && generatePositionsButton_.isEnabled());
   }

   private static String anchorLabel(VesselType.AnchorType at) {
      switch (at) {
         case TOP_LEFT:     return "Top-Left";
         case TOP_RIGHT:    return "Top-Right";
         case BOTTOM_LEFT:  return "Bot-Left";
         case BOTTOM_RIGHT: return "Bot-Right";
         case CENTER:       return "Center";
         default:           return at.name();
      }
   }
}
