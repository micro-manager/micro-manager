package org.micromanager.stitch;

import com.google.common.eventbus.Subscribe;
import java.awt.Dialog;
import java.awt.Font;
import java.awt.Point;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.geom.AffineTransform;
import java.awt.geom.NoninvertibleTransformException;
import java.awt.geom.Point2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Array;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;
import java.util.function.UnaryOperator;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JProgressBar;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import mmcorej.TaggedImage;
import mmcorej.org.json.JSONArray;
import mmcorej.org.json.JSONException;
import mmcorej.org.json.JSONObject;
import net.miginfocom.swing.MigLayout;
import org.micromanager.MultiStagePosition;
import org.micromanager.Studio;
import org.micromanager.data.Coords;
import org.micromanager.data.DataProvider;
import org.micromanager.data.Datastore;
import org.micromanager.data.Image;
import org.micromanager.data.Metadata;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.display.DisplaySettings;
import org.micromanager.display.DisplayWindow;
import org.micromanager.display.internal.DefaultDisplaySettings;
import org.micromanager.display.internal.event.DataViewerWillCloseEvent;
import org.micromanager.exporttiles.ChannelUtils;
import org.micromanager.exporttiles.TileAligner;
import org.micromanager.exporttiles.TileBlender;
import org.micromanager.exporttiles.TileSeams;
import org.micromanager.imageprocessing.ImageTransformUtils;
import org.micromanager.internal.utils.FileDialogs;
import org.micromanager.ndtiffstorage.MultiresNDTiffAPI;
import org.micromanager.ndtiffstorage.NDTiffStorage;
import org.micromanager.propertymap.MutablePropertyMapView;
import org.micromanager.tileddataprovider.NDTiffProviderAdapter;
import org.micromanager.tileddataprovider.OMEBigTiffTiledStorage;
import org.micromanager.tileddataprovider.OMEZarrMultiresStorage;
import org.micromanager.tileddataprovider.TiledDataProviderAPI;
import org.micromanager.tileddataviewer.TiledDataViewerAPI;
import org.micromanager.tileddataviewer.TiledDataViewerDataProviderAPI;
import org.micromanager.tileddataviewer.TiledDataViewerDataSource;
import org.micromanager.tileddataviewer.TiledDataViewerDataViewerAPI;
import org.micromanager.tileddataviewer.TiledDataViewerFactory;

/**
 * Dialog for the Stitch plugin.
 *
 * <p>Lets the user choose:
 * <ul>
 *   <li>Which channel to use for alignment (if multiple channels exist)</li>
 *   <li>Which z-slice to use for alignment (if multiple z-slices exist)</li>
 *   <li>Whether to blend and/or align tiles</li>
 *   <li>Output: RAM datastore (loaded into memory) or Image Stack File saved to disk</li>
 * </ul>
 *
 * <p>The stitched result is placed directly into an MM Datastore. For RAM output
 * the datastore is in-memory. For Image Stack File output it is written to disk.</p>
 */
public class StitchFrame extends JDialog {

   // Acquisition metadata copied from a representative source tile onto each exported
   // stitched tile, so the result keeps its timestamps.
   //
   // Only plane-wide values belong here. The representative tile is looked up once per
   // (z, t) plane and its tags are written to every output tile of that plane, so a tag
   // that varies between source tiles would be wrong on all but one of them.
   //
   // Deliberately excluded for that reason:
   //   XPositionUm / YPositionUm / PositionName - per-tile stage coordinates. Copying
   //      one tile's values onto the whole canvas would tell downstream consumers that
   //      every output tile sits at the same physical location. Correct values would
   //      have to be derived from each output tile's canvas position and the pixel
   //      size, which is a separate piece of work.
   //   Geometry tags (Width/Height/...) - the stitched image has its own dimensions,
   //      set explicitly below.
   private static final String[] METADATA_TAGS_TO_PROPAGATE = {
      "ElapsedTime-ms",
      "ZPositionUm",
      "Channel",
      "AcqTime",
      "Time",
   };

   // How often the pending-write queue is sampled during the Finalizing phase.
   private static final long FINALIZE_POLL_MS = 200;

   // Must match ExplorerManager.MM_DISPLAY_SETTINGS_FILE: the Explorer plugin reads this
   // file in preference to its colour heuristics when reopening a dataset.
   private static final String MM_DISPLAY_SETTINGS_FILE = "mm_display_settings.json";

   private static final String SAVE_RAM = "RAM (temporary)";
   private static final String SAVE_STACK = "Image Stack File";
   private static final String SAVE_NDTIFF = "NDTiff (TiledDataViewer)";
   private static final String SAVE_OME_ZARR = "OME-Zarr (TiledDataViewer)";
   private static final String SAVE_OME_BIGTIFF = "OME-BigTIFF (TiledDataViewer)";

   /**
    * Which {@link MultiresNDTiffAPI} implementation backs the tiled ("TiledDataViewer") output
    * path. All three write a uniform zero-overlap output-tile grid through the same interface;
    * only the on-disk container differs. OME-Zarr is grayscale-only (RGB falls back to NDTiff);
    * NDTiff and OME-BigTIFF also support RGB. OME-BigTIFF's pyramid depth is fixed at creation.
    */
   private enum TiledBackend { NDTIFF, OME_ZARR, OME_BIGTIFF }

   // Profile keys
   private static final String PREF_BLEND = "blend";
   private static final String PREF_ALIGN = "align";
   private static final String PREF_CORRECT_ORIENTATION = "correctOrientation";
   private static final String PREF_SAVE_FORMAT = "saveFormat";
   private static final String PREF_OUTPUT_DIR = "outputDir";
   private static final String PREF_NAME_PREFIX = "namePrefix";
   private static final String PREF_MAX_DISPLACEMENT = "maxDisplacement";
   private static final String PREF_WARN_CALIBRATION = "warnCalibration";

   private final Studio studio_;
   private final DisplayWindow displayWindow_;
   private final DataProvider dataProvider_;
   private final MutablePropertyMapView settings_;

   // Set by the progress dialog's Stop button to request a cooperative cancel of the export.
   // The write loop checks it per output tile and stops at a safe point, still finalizing the
   // (partial) NDTiff so it remains valid. Reset at the start of each export.
   private final java.util.concurrent.atomic.AtomicBoolean exportCancelled_ =
         new java.util.concurrent.atomic.AtomicBoolean(false);

   private JLabel alignChannelLabel_;
   private JComboBox<String> alignChannelCombo_;
   private JLabel alignZLabel_;
   private JComboBox<Integer> alignZCombo_;
   private JLabel maxDisplacementLabel_;
   private JCheckBox correctOrientationCheck_;
   private JCheckBox alignCheck_;
   private JCheckBox warnCalibrationCheck_;
   private JCheckBox blendCheck_;
   private JComboBox<String> saveFormatCombo_;
   private JTextField outputDirField_;
   private JButton browseButton_;
   private JTextField namePrefixField_;
   private JTextField maxDisplacementField_;
   // Step correction measured by the last t=0 alignment; written and read on the export thread.
   private double[] stepCorrection_;
   private int[] stepPairCounts_;
   private boolean registeredForEvents_ = false;

   /**
    * Construct and show the export dialog.
    *
    * @param studio  the MM Studio instance
    * @param display the display whose data to export
    */
   public StitchFrame(Studio studio, DisplayWindow display) {
      super(display.getWindow(), "Stitch Tiled Dataset", Dialog.ModalityType.MODELESS);
      studio_ = studio;
      displayWindow_ = display;
      dataProvider_ = display.getDataProvider();
      settings_ = studio_.profile().getSettings(StitchFrame.class);

      setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
      setLayout(new MigLayout("fillx, insets 8", "[right][grow,fill]", "[]4[]"));

      buildUI();
      updatePathControls();
      updateAlignControls();

      pack();
      Window owner = display.getWindow();
      setLocation(owner.getX() + owner.getWidth() / 2 - getWidth() / 2,
            owner.getY() + owner.getHeight() / 2 - getHeight() / 2);

      studio_.displays().registerForEvents(this);
      registeredForEvents_ = true;
      setVisible(true);
   }

   // -------------------------------------------------------------------------
   // UI construction
   // -------------------------------------------------------------------------

   private void buildUI() {
      SummaryMetadata summary = dataProvider_.getSummaryMetadata();
      List<String> channelNames = getChannelNames(summary);
      if (channelNames.isEmpty()) {
         int numCh = dataProvider_.getNextIndex(Coords.CHANNEL);
         if (numCh <= 0) {
            numCh = 1;
         }
         channelNames = new ArrayList<>();
         for (int i = 0; i < numCh; i++) {
            channelNames.add(String.valueOf(i));
         }
      }
      final int numZ = dataProvider_.getNextIndex(Coords.Z_SLICE);

      // Correct camera orientation
      add(new JLabel(""));
      correctOrientationCheck_ = new JCheckBox("Correct camera orientation (affine)");
      correctOrientationCheck_.setSelected(settings_.getBoolean(PREF_CORRECT_ORIENTATION, false));
      correctOrientationCheck_.setToolTipText("<html>Rotate/mirror tiles and place them so the "
            + "stitched image matches the stage frame (lowest stage X,Y at top-left).<br>"
            + "The correction is derived entirely from the pixel-size <b>affine transform</b>, "
            + "which encodes the camera's orientation <i>and handedness</i> relative to the stage "
            + "(including any mirror from imaging through the sample, e.g. from below).<br>"
            + "If the result comes out <b>mirror-reversed</b>, the affine is missing a reflection "
            + "term &mdash; recalibrate the pixel-size affine for your optical path rather than "
            + "expecting this option to add a mirror.</html>");
      add(correctOrientationCheck_, "wrap");

      // Align
      add(new JLabel(""));
      alignCheck_ = new JCheckBox("Align tiles (phase correlation)");
      alignCheck_.setSelected(settings_.getBoolean(PREF_ALIGN, false));
      alignCheck_.addActionListener((ActionEvent e) -> updateAlignControls());
      add(alignCheck_, "wrap");

      // Alignment channel (only active when align is checked)
      alignChannelLabel_ = new JLabel("Align channel:");
      add(alignChannelLabel_);
      alignChannelCombo_ = new JComboBox<>();
      for (String name : channelNames) {
         alignChannelCombo_.addItem(name);
      }
      add(alignChannelCombo_, "wrap");

      // Alignment z-slice (only active when align is checked)
      alignZLabel_ = new JLabel("Align z-slice:");
      add(alignZLabel_);
      alignZCombo_ = new JComboBox<>();
      for (int z = 0; z < Math.max(numZ, 1); z++) {
         alignZCombo_.addItem(z + 1);  // display 1-based
      }
      add(alignZCombo_, "wrap");

      // Max displacement cutoff (only active when align is checked)
      maxDisplacementLabel_ = new JLabel("Max displacement (px):");
      add(maxDisplacementLabel_);
      maxDisplacementField_ = new JTextField(6);
      maxDisplacementField_.setText(settings_.getString(PREF_MAX_DISPLACEMENT, ""));
      String maxDisplacementTip = "<html>How far the measured offset between two neighbouring"
            + " tiles may differ from the<br>typical offset of all neighbours. Pairs beyond"
            + " this are ignored and those tiles are<br>placed at the typical offset."
            + " Leave empty for no limit.</html>";
      maxDisplacementLabel_.setToolTipText(maxDisplacementTip);
      maxDisplacementField_.setToolTipText(maxDisplacementTip);
      add(maxDisplacementField_, "growx, wrap");

      // Also the way back from the warning dialog's "Do not show this again".
      add(new JLabel(""));
      warnCalibrationCheck_ = new JCheckBox("Warn when tiles disagree with the calibration");
      warnCalibrationCheck_.setSelected(settings_.getBoolean(PREF_WARN_CALIBRATION, true));
      warnCalibrationCheck_.setToolTipText("<html>After aligning, report when neighbouring"
            + " tiles are consistently offset from<br>where the stage positions and pixel"
            + " size calibration put them.</html>");
      warnCalibrationCheck_.addActionListener((ActionEvent e) -> settings_.putBoolean(
            PREF_WARN_CALIBRATION, warnCalibrationCheck_.isSelected()));
      add(warnCalibrationCheck_, "wrap");

      // Blend
      add(new JLabel(""));
      blendCheck_ = new JCheckBox("Blend tiles (feathered overlap)");
      blendCheck_.setSelected(settings_.getBoolean(PREF_BLEND, false));
      add(blendCheck_, "wrap");

      // Save format
      add(new JLabel("Save as:"));
      saveFormatCombo_ = new JComboBox<>(new String[]{
            SAVE_RAM, SAVE_STACK, SAVE_NDTIFF, SAVE_OME_ZARR, SAVE_OME_BIGTIFF});
      saveFormatCombo_.setSelectedItem(settings_.getString(PREF_SAVE_FORMAT, SAVE_RAM));
      saveFormatCombo_.addActionListener((ActionEvent e) -> updatePathControls());
      add(saveFormatCombo_, "wrap");

      // Directory root (enabled only for Image Stack File)
      add(new JLabel("Directory root:"));
      outputDirField_ = new JTextField(30);
      outputDirField_.setText(settings_.getString(PREF_OUTPUT_DIR, ""));
      add(outputDirField_, "growx");

      browseButton_ = new JButton("...");
      browseButton_.addActionListener((ActionEvent e) -> chooseSaveDir());
      add(browseButton_, "wrap");

      // Name prefix (enabled only for Image Stack File)
      add(new JLabel("Name prefix:"));
      namePrefixField_ = new JTextField(30);
      namePrefixField_.setText(settings_.getString(PREF_NAME_PREFIX, "stitched"));
      add(namePrefixField_, "growx, wrap");

      // Buttons
      JButton exportButton = new JButton("Export");
      exportButton.addActionListener((ActionEvent e) -> onExport());
      JButton cancelButton = new JButton("Cancel");
      cancelButton.addActionListener((ActionEvent e) -> dispose());
      add(exportButton, "span 2, split 2, tag ok, wmin button");
      add(cancelButton, "tag cancel");
   }

   // -------------------------------------------------------------------------
   // Event handlers
   // -------------------------------------------------------------------------

   @Subscribe
   public void onDataViewerClosing(DataViewerWillCloseEvent event) {
      if (event.getDataViewer().equals(displayWindow_)) {
         dispose();
      }
   }

   @Override
   public void dispose() {
      if (registeredForEvents_) {
         registeredForEvents_ = false;
         studio_.displays().unregisterForEvents(this);
      }
      super.dispose();
   }

   // -------------------------------------------------------------------------
   // UI helpers
   // -------------------------------------------------------------------------

   private void updatePathControls() {
      Object sel = saveFormatCombo_.getSelectedItem();
      boolean needsPath = SAVE_STACK.equals(sel) || isTiledFormat(sel);
      outputDirField_.setEnabled(needsPath);
      browseButton_.setEnabled(needsPath);
      namePrefixField_.setEnabled(needsPath);
   }

   /** True for any of the tiled TiledDataViewer backends (NDTiff / OME-Zarr / OME-BigTIFF). */
   private static boolean isTiledFormat(Object sel) {
      return SAVE_NDTIFF.equals(sel) || SAVE_OME_ZARR.equals(sel) || SAVE_OME_BIGTIFF.equals(sel);
   }

   /** Map the selected save-format label to its tiled backend, or null if not a tiled format. */
   private static TiledBackend tiledBackendFor(Object sel) {
      if (SAVE_NDTIFF.equals(sel)) {
         return TiledBackend.NDTIFF;
      }
      if (SAVE_OME_ZARR.equals(sel)) {
         return TiledBackend.OME_ZARR;
      }
      if (SAVE_OME_BIGTIFF.equals(sel)) {
         return TiledBackend.OME_BIGTIFF;
      }
      return null;
   }

   /**
    * Returns a leaf dataset name that does not collide with anything already in {@code outputDir},
    * appending {@code _N} if needed.
    *
    * <p>A bare-name check alone is not enough, because the OME backends do not create a directory
    * literally named {@code name}: OME-Zarr creates {@code name.ome.zarr} and OME-BigTIFF creates
    * {@code name.ome.tiff}. Probing only the bare name would therefore never see an existing OME
    * dataset, silently leaving the collision to be resolved a second time inside the storage
    * layer. All three forms are checked here so the name shown in the viewer title and stored in
    * the profile matches what actually lands on disk. Mirrors
    * {@code ExplorerManager.uniqueAcqName}.
    *
    * <p>The bare-name check still matters: it covers the image-stack format, and NDTiff when
    * written without unique-naming. Stitch's own NDTiff export passes
    * {@code createUniqueName=true}, so that backend appends a further {@code _N} of its own on
    * top of whatever this returns (see the note at the {@code datasetName} assignment).
    *
    * @param outputDir directory the dataset will be created in
    * @param candidate desired leaf name
    * @return {@code candidate}, or {@code candidate_N} for the first free N
    */
   private static String uniqueDatasetName(String outputDir, String candidate) {
      File base = new File(outputDir);
      String name = candidate;
      int suffix = 1;
      while (new File(base, name).exists()
            || new File(base, name + ".ome.zarr").exists()
            || new File(base, name + ".ome.tiff").exists()) {
         name = candidate + "_" + suffix++;
      }
      return name;
   }

   private void updateAlignControls() {
      boolean align = alignCheck_.isSelected();
      SummaryMetadata summary = dataProvider_.getSummaryMetadata();
      List<String> chNames = getChannelNames(summary);
      final int numChannels = chNames.isEmpty()
            ? Math.max(1, dataProvider_.getNextIndex(Coords.CHANNEL))
            : chNames.size();
      final int numZ = dataProvider_.getNextIndex(Coords.Z_SLICE);
      alignChannelLabel_.setEnabled(align);
      alignChannelCombo_.setEnabled(align && numChannels > 1);
      alignZLabel_.setEnabled(align);
      alignZCombo_.setEnabled(align && numZ > 1);
      maxDisplacementLabel_.setEnabled(align);
      maxDisplacementField_.setEnabled(align);
      warnCalibrationCheck_.setEnabled(align);
   }

   private void chooseSaveDir() {
      JFileChooser chooser = new JFileChooser();
      chooser.setDialogTitle("Select directory root");
      chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
      String current = outputDirField_.getText().trim();
      if (!current.isEmpty()) {
         File cur = new File(current);
         chooser.setCurrentDirectory(cur.isDirectory() ? cur : cur.getParentFile());
      } else {
         File suggested = FileDialogs.safeStartFile(
               FileDialogs.getSuggestedFile(FileDialogs.MM_DATA_SET));
         if (suggested != null) {
            File dir = suggested.isDirectory() ? suggested : suggested.getParentFile();
            if (dir != null) {
               chooser.setCurrentDirectory(dir);
            }
         }
      }
      if (chooser.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
         File file = chooser.getSelectedFile();
         outputDirField_.setText(file.getAbsolutePath());
         FileDialogs.storePath(FileDialogs.MM_DATA_SET, file);
      }
   }

   // -------------------------------------------------------------------------
   // Export logic
   // -------------------------------------------------------------------------

   private void onExport() {
      Object selectedFormat = saveFormatCombo_.getSelectedItem();
      boolean saveToStack = SAVE_STACK.equals(selectedFormat);
      final TiledBackend tiledBackend = tiledBackendFor(selectedFormat);
      boolean saveToTiled = tiledBackend != null;
      String outputDir = outputDirField_.getText().trim();
      String namePrefix = namePrefixField_.getText().trim();
      final String originalPrefix = namePrefix; // saved before uniquification for preferences
      if ((saveToStack || saveToTiled) && outputDir.isEmpty()) {
         studio_.logs().showError("Please select a directory root.", this);
         return;
      }
      if ((saveToStack || saveToTiled) && namePrefix.isEmpty()) {
         studio_.logs().showError("Please enter a name prefix.", this);
         return;
      }
      if (saveToStack || saveToTiled) {
         // Checks the bare name and each backend's actual dataset-folder form; see
         // uniqueDatasetName. Yields the leaf name only, which is what the rest of onExport wants.
         namePrefix = uniqueDatasetName(outputDir, namePrefix);
      }

      // Refuse to stitch a live (still-acquiring) dataset — write-mode readers cannot be
      // used reliably for random-access reading.
      if (!dataProvider_.isFrozen()) {
         studio_.logs().showError(
               "The acquisition is still running. Please wait for it to finish before stitching.",
               this);
         return;
      }

      // Collect all UI state now, on the EDT, before dispose() and before the thread starts.
      final String selectedChannel = alignChannelCombo_.getItemCount() > 0
            ? (String) alignChannelCombo_.getSelectedItem()
            : null;
      final int alignZ = alignZCombo_.getItemCount() > 0
            ? (Integer) alignZCombo_.getSelectedItem() - 1  // convert 1-based display to 0-based
            : 0;
      final boolean blend = blendCheck_.isSelected();
      final boolean align = alignCheck_.isSelected();
      final boolean correctOrientation = correctOrientationCheck_.isSelected();
      int maxDisplacementPx = -1;  // -1 = no cutoff
      if (align) {
         String maxDispText = maxDisplacementField_.getText().trim();
         if (!maxDispText.isEmpty()) {
            try {
               maxDisplacementPx = Integer.parseInt(maxDispText);
               if (maxDisplacementPx < 0) {
                  maxDisplacementPx = -1;
               }
            } catch (NumberFormatException ex) {
               studio_.logs().showError(
                     "Max displacement must be a non-negative integer.", this);
               return;
            }
         }
      }
      // Combine dir + prefix into the full save path
      final String outputPath = (saveToStack || saveToTiled)
            ? outputDir + File.separator + namePrefix
            : "";

      // Capture display state before dispose() closes the window.
      final DisplaySettings sourceDisplaySettings = displayWindow_.getDisplaySettings();
      // Use the (already-uniquified) namePrefix as the dataset name so repeated
      // exports get distinct viewer titles (e.g. "stitched", "stitched_1").
      // Note NDTiff always appends its own "_N" internally (buildTiledStorage passes
      // createUniqueName=true), so for that backend the on-disk folder carries one more suffix
      // than this name; the viewer follows storage.getDiskLocation(), so it still opens the
      // directory that was actually written.
      final String datasetName = namePrefix.isEmpty()
            ? dataProvider_.getName() + "_stitched" : namePrefix;

      // Persist dialog settings to profile.
      settings_.putBoolean(PREF_CORRECT_ORIENTATION, correctOrientation);
      settings_.putBoolean(PREF_ALIGN, align);
      settings_.putBoolean(PREF_BLEND, blend);
      settings_.putString(PREF_SAVE_FORMAT, (String) saveFormatCombo_.getSelectedItem());
      settings_.putString(PREF_OUTPUT_DIR, outputDir);
      settings_.putString(PREF_NAME_PREFIX, originalPrefix);
      settings_.putString(PREF_MAX_DISPLACEMENT, maxDisplacementField_.getText().trim());

      dispose();

      // Progress dialog
      // Parent the progress dialog to the source display window so it appears over it.
      final Window sourceWindow = displayWindow_ != null ? displayWindow_.getWindow() : null;
      JDialog progressDialog = new JDialog(sourceWindow, "Exporting...",
            Dialog.ModalityType.MODELESS);
      progressDialog.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
      JProgressBar bar = new JProgressBar(0, 100);
      bar.setStringPainted(true);
      // Start animated: the "Preparing" phase (adapter build, canvas sizing) has no
      // measurable progress, so an indeterminate bar shows the user it is alive until the
      // first determinate phase (Aligning/Writing) sets a 0->100 value. Hide the "0%" string
      // while indeterminate -- it is meaningless and confusing during this phase.
      bar.setStringPainted(false);
      bar.setIndeterminate(true);
      JLabel statusLabel = new JLabel("Preparing...");
      // Reset cancel state for this export and wire a Stop button.
      exportCancelled_.set(false);
      JButton stopButton = new JButton("Stop");
      stopButton.addActionListener(evt -> {
         exportCancelled_.set(true);
         stopButton.setEnabled(false);
         statusLabel.setText("Stopping...");
      });
      progressDialog.getContentPane().setLayout(
            new MigLayout("insets 12, gap 8", "[grow]"));
      progressDialog.getContentPane().add(statusLabel, "wrap");
      progressDialog.getContentPane().add(bar, "growx, wrap");
      progressDialog.getContentPane().add(stopButton, "align center");
      URL iconUrl = getClass().getResource("/org/micromanager/icons/microscope.gif");
      if (iconUrl != null) {
         progressDialog.setIconImage(Toolkit.getDefaultToolkit().getImage(iconUrl));
      }
      progressDialog.pack();
      // Position over the source window (falls back to screen-centre if it is null).
      progressDialog.setLocationRelativeTo(sourceWindow);
      progressDialog.setVisible(true);

      final boolean doBlend = blend;
      final boolean doAlign = align;
      final boolean doCorrectOrientation = correctOrientation;
      final boolean toStack = saveToStack;
      final boolean toTiled = saveToTiled;
      final TiledBackend backend = tiledBackend;
      final String destPath = outputPath;
      final int exportAlignZ = alignZ;
      final int finalMaxDisplacement = maxDisplacementPx;

      new Thread(() -> {
         // Resolve orientation BEFORE building the grid, so the same affine drives both
         // the per-tile pixel transform AND tile placement (they can never diverge).
         int[] correction = null;
         StitchDataProviderAdapter.OrientationModel orientationModel = null;
         AffineTransform calibrationAffine = null;
         int[] placementOp = null;
         stepCorrection_ = null;
         stepPairCounts_ = null;
         if (doCorrectOrientation) {
            // resolveOrientation shows its own user-facing message (and returns null) when it
            // cannot proceed -- either no affine at all, or a miscalibrated one -- so no
            // generic message is needed here.
            ResolvedOrientation resolved = resolveOrientation(dataProvider_);
            if (resolved != null) {
               correction = resolved.pixelOp;
               orientationModel = resolved.model;
               calibrationAffine = resolved.affine;
               placementOp = resolved.placementOp;
               int rot = correction != null ? correction[0] : 0;
               boolean mir = correction != null && correction[1] != 0;
               // Breadcrumb: the correction is whatever the affine encodes. A mirrored
               // result means the affine lacks a reflection term (recalibrate it), not a
               // stitcher bug. The affine already captures handedness from the optical
               // path, including imaging through the sample (e.g. from below).
               studio_.logs().logMessage(String.format(
                     "Stitch: orientation correction from pixel-size affine "
                     + "(rotation=%d deg, mirror=%b). This trusts the affine's handedness; "
                     + "if the stitch looks mirror-reversed, recalibrate the pixel-size "
                     + "affine for your optical path.", rot, mir));
            }
         }

         // Wrap the DataProvider with row/col grid knowledge. When orientationModel is
         // non-null, placement is affine-driven; otherwise it is the legacy raw behavior.
         StitchDataProviderAdapter adapter;
         try {
            adapter = new StitchDataProviderAdapter(dataProvider_, orientationModel);
         } catch (IllegalArgumentException ex) {
            final String msg = ex.getMessage();
            SwingUtilities.invokeLater(() -> {
               progressDialog.dispose();
               JOptionPane.showMessageDialog(sourceWindow,
                     "Cannot determine tile grid positions: " + msg,
                     "Export Error", JOptionPane.ERROR_MESSAGE);
            });
            return;
         }

         try {

            SummaryMetadata summary = dataProvider_.getSummaryMetadata();
            final List<String> allChannelNames = getChannelNames(summary);
            // When no channel names are set in SummaryMetadata, use integer indices as
            // String channel identifiers so that TileBlender/TileAligner can match them
            // against the Integer channel values stored in the axes map.
            final List<String> chNames;
            if (allChannelNames.isEmpty()) {
               int numCh = dataProvider_.getNextIndex(Coords.CHANNEL);
               if (numCh <= 0) {
                  numCh = 1;
               }
               List<String> indexed = new ArrayList<>();
               for (int i = 0; i < numCh; i++) {
                  indexed.add(String.valueOf(i));
               }
               chNames = indexed;
            } else {
               chNames = allChannelNames;
            }

            // baseAxes pins the z used for alignment only; channel is handled per-channel
            HashMap<String, Object> baseAxes = new HashMap<>();
            baseAxes.put("z", exportAlignZ);

            // alignAxes adds the selected channel for TileAligner (alignment uses one channel)
            HashMap<String, Object> alignAxes = new HashMap<>(baseAxes);
            if (selectedChannel != null) {
               alignAxes.put("channel", selectedChannel);
            }

            final int canvasW = adapter.getCanvasWidth();
            final int canvasH = adapter.getCanvasHeight();
            final int[] finalCorrection = correction;

            buildDatastore(adapter, baseAxes, alignAxes, chNames,
                  canvasW, canvasH, doBlend, doAlign, finalCorrection, finalMaxDisplacement,
                  toStack, toTiled, backend, destPath, datasetName, exportAlignZ,
                  sourceDisplaySettings, bar, statusLabel, progressDialog);
            showCalibrationWarning(sourceWindow, stepCorrection_, stepPairCounts_,
                  calibrationAffine, placementOp);
         } catch (OutOfMemoryError oom) {
            // OutOfMemoryError is an Error, not an Exception, so it would otherwise
            // escape the catch below and kill the export thread silently.
            // logError takes an Exception; OutOfMemoryError is an Error, so wrap it.
            studio_.logs().logError(new RuntimeException(oom),
                  "Stitch export ran out of heap memory");
            showOutOfMemoryDialog(sourceWindow, progressDialog);
         } catch (Exception ex) {
            // The tiled write path composites on worker threads (see ParallelTileWriter),
            // which wrap any worker OutOfMemoryError in a plain Exception and rethrow. Detect
            // that so the memory-specific guidance is shown instead of a generic failure.
            if (hasOutOfMemoryCause(ex)) {
               studio_.logs().logError(ex, "Stitch export ran out of heap memory");
               showOutOfMemoryDialog(sourceWindow, progressDialog);
            } else {
               studio_.logs().logError(ex, "Stitch export failed");
               String msg = ex.getMessage();
               if (msg == null) {
                  msg = ex.getClass().getSimpleName();
               }
               final String displayMsg = msg;
               SwingUtilities.invokeLater(() -> {
                  progressDialog.dispose();
                  JOptionPane.showMessageDialog(sourceWindow,
                        "Export failed: " + displayMsg,
                        "Export Error", JOptionPane.ERROR_MESSAGE);
               });
            }
         } finally {
            adapter.close();
         }
      }, "ExportMMTiles-Export").start();
   }

   /**
    * True if {@code t} or any throwable in its cause chain is an {@link OutOfMemoryError}.
    * Worker-thread OOMs from the tiled write path arrive wrapped in a plain Exception (see
    * ParallelTileWriter), so a direct {@code instanceof} check on the caught exception misses
    * them.
    */
   private static boolean hasOutOfMemoryCause(Throwable t) {
      for (Throwable cur = t; cur != null; cur = cur.getCause()) {
         if (cur instanceof OutOfMemoryError) {
            return true;
         }
         if (cur.getCause() == cur) {
            break; // defend against a self-referential cause chain
         }
      }
      return false;
   }

   /**
    * Show the memory-specific export-error dialog and dispose the progress dialog (both on the
    * EDT). Note the tiled export composites one output tile at a time across a bounded number
    * of worker threads, so an OOM here is usually GC-locker allocation starvation under heavy
    * parallel allocation rather than true heap exhaustion -- reducing composite threads often
    * helps more than raising -Xmx.
    */
   private void showOutOfMemoryDialog(java.awt.Component parent, java.awt.Window progressDialog) {
      long maxMb = Runtime.getRuntime().maxMemory() / (1024 * 1024);
      final String oomMsg =
            "Out of memory while stitching.\n\n"
            + "The JVM heap is currently about " + maxMb + " MB. This can happen even with "
            + "plenty of free memory when many parallel compositing threads allocate faster "
            + "than the garbage collector can keep up.\n\n"
            + "Things that help:\n"
            + " - Reduce the number of compositing threads.\n"
            + " - Increase the heap via ImageJ: Edit > Options > Memory & Threads, set a "
            + "larger value (e.g. 50000 MB), then restart Micro-Manager.\n"
            + " - Reduce the output region or disable alignment.";
      SwingUtilities.invokeLater(() -> {
         progressDialog.dispose();
         JOptionPane.showMessageDialog(parent, oomMsg,
               "Export Error - Out of Memory", JOptionPane.ERROR_MESSAGE);
      });
   }

   /**
    * Set the progress bar to a phase-local 0-100 value on the EDT. Each export phase
    * (Aligning, Writing, ...) drives the bar across the full 0-100 range so the user
    * always sees motion within the current phase; the status label names the phase.
    */
   private static void setPhaseProgress(JProgressBar bar, int pct) {
      final int v = Math.max(0, Math.min(100, pct));
      SwingUtilities.invokeLater(() -> {
         if (bar.isIndeterminate()) {
            bar.setIndeterminate(false);
         }
         // Show the percentage now that we have a meaningful determinate value.
         bar.setStringPainted(true);
         bar.setValue(v);
      });
   }

   /**
    * Reports finalization progress by sampling the storage's pending-write queue while the
    * given finalizer thread runs.
    *
    * <p>Finalization is a blocking call with no progress callback, but every backend
    * exposes its pending write count via {@code NDTiffAPI.getWritingQueueTaskSize()}
    * (NDTiff, OME-BigTIFF and OME-Zarr all implement it). That queue only drains during
    * this phase, so progress is the fraction of the peak depth that has been written. The
    * peak is tracked rather than assumed because the pyramid step enqueues additional
    * tasks after sampling begins, which would otherwise make progress jump backwards.
    *
    * <p>The OME-BigTIFF and OME-Zarr backends do not route this phase through that queue:
    * their {@code finishedWriting()} is a single blocking call inside the storage library
    * with no progress signal (measured at ~29 s of a 29.4 s phase for OME-BigTIFF, against
    * 1 ms for the pyramid step). For those the bar stays animated and the status label
    * shows elapsed time, so the user can see the export is alive and how long it has run
    * rather than being shown a fabricated percentage. Giving them a real bar needs a
    * progress callback added to the storage library.
    *
    * @param storage     storage being finalized
    * @param finalizer   thread running the finalization; polling stops when it dies
    * @param bar         progress bar to update
    * @param statusLabel label showing the phase name, updated with elapsed time
    */
   private static void reportFinalizeProgress(MultiresNDTiffAPI storage, Thread finalizer,
                                              JProgressBar bar, JLabel statusLabel) {
      final long startMs = System.currentTimeMillis();
      int peak = 0;
      int lastPct = 0;
      while (finalizer.isAlive()) {
         int pending = 0;
         try {
            pending = storage.getWritingQueueTaskSize();
         } catch (RuntimeException e) {
            pending = 0; // Backend cannot report a depth.
         }
         peak = Math.max(peak, pending);
         if (peak > 0) {
            // NDTiff: the queue drains during this phase, so report real progress.
            int pct = (int) Math.round(100.0 * (peak - pending) / peak);
            lastPct = Math.max(lastPct, Math.min(99, pct)); // Monotonic; 100 set on completion.
            setPhaseProgress(bar, lastPct);
         } else {
            // No measurable signal: animate, and show how long it has been running.
            final String elapsed = formatElapsed(System.currentTimeMillis() - startMs);
            SwingUtilities.invokeLater(() -> {
               if (!bar.isIndeterminate()) {
                  bar.setStringPainted(false);
                  bar.setIndeterminate(true);
               }
               statusLabel.setText("Finalizing... (" + elapsed + ")");
            });
         }
         try {
            Thread.sleep(FINALIZE_POLL_MS);
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
         }
      }
   }

   /** Formats a duration as m:ss, for the Finalizing status label. */
   private static String formatElapsed(long millis) {
      long totalSeconds = Math.max(0L, millis / 1000L);
      return (totalSeconds / 60) + ":" + String.format("%02d", totalSeconds % 60);
   }

   /**
    * Put the progress bar into indeterminate (animated) mode with a status label, for
    * phases that have no measurable sub-progress (e.g. NDTiff finalization) so the bar
    * keeps moving and the user knows the process is still alive.
    */
   private static void setIndeterminate(JProgressBar bar, JLabel statusLabel, String text) {
      SwingUtilities.invokeLater(() -> {
         statusLabel.setText(text);
         // Hide the percentage string -- it has no meaning during an indeterminate phase.
         bar.setStringPainted(false);
         bar.setIndeterminate(true);
      });
   }

   /**
    * Build an MM Datastore from the stitched/blended tile data and display it.
    *
    * <p>All pixel assembly happens here — no temp files.</p>
    */
   private void buildDatastore(StitchDataProviderAdapter adapter,
                               HashMap<String, Object> baseAxes,
                               HashMap<String, Object> alignAxes,
                               List<String> chNames,
                               int canvasW, int canvasH,
                               boolean doBlend, boolean doAlign,
                               int[] correction,
                               int maxDisplacementPx,
                               boolean toStack, boolean toTiled, TiledBackend backend,
                               String destPath,
                               String datasetName, int alignZ,
                               DisplaySettings sourceDisplaySettings,
                               JProgressBar bar, JLabel statusLabel,
                               JDialog progressDialog) throws Exception {

      // Step 1: create the output Datastore (not used for the tiled path).
      // ndtiffStorage is initialized later once canvas size and pixel type are known;
      // both are declared here so the catch block can close them on error.
      final Datastore ds;
      if (toStack) {
         ds = studio_.data().createMultipageTIFFDatastore(destPath, true, false);
      } else if (toTiled) {
         ds = null;
      } else {
         ds = studio_.data().createRAMDatastore();
      }
      MultiresNDTiffAPI ndtiffStorage = null;

      // Derive correction components (null correction = no-op)
      boolean doMirror = correction != null && correction[1] != 0;
      int rotationDeg = correction != null ? correction[0] : 0;
      // Compute output canvas from corrected tile geometry rather than naively swapping
      // the raw adapter canvas dims.  The adapter canvas is in stage-coordinate space
      // (X→width, Y→height); swapping it for 90/270° rotations is wrong when the grid
      // is not square.  Instead derive the output size from corrected tile step * grid extent.
      boolean swapCanvasDims = rotationDeg == 90 || rotationDeg == 270;
      JSONObject rawMD = adapter.getSummaryMetadata();
      int rawTileW = rawMD != null ? rawMD.optInt("Width", 0) : 0;
      int rawTileH = rawMD != null ? rawMD.optInt("Height", 0) : 0;
      int rawOverlapX = rawMD != null ? rawMD.optInt("GridPixelOverlapX", 0) : 0;
      int rawOverlapY = rawMD != null ? rawMD.optInt("GridPixelOverlapY", 0) : 0;
      int corrTileWDim = swapCanvasDims ? rawTileH : rawTileW;
      int corrTileHDim = swapCanvasDims ? rawTileW : rawTileH;
      int corrOverlapXDim = swapCanvasDims ? rawOverlapY : rawOverlapX;
      int corrOverlapYDim = swapCanvasDims ? rawOverlapX : rawOverlapY;
      int outCanvasW;
      int outCanvasH;
      if (corrTileWDim > 0 && corrTileHDim > 0 && (swapCanvasDims || doMirror)) {
         outCanvasW = (corrTileWDim - corrOverlapXDim) * adapter.getMaxCol() + corrTileWDim;
         outCanvasH = (corrTileHDim - corrOverlapYDim) * adapter.getMaxRow() + corrTileHDim;
      } else {
         outCanvasW = canvasW;
         outCanvasH = canvasH;
      }

      // The in-memory (RAM / MM Datastore) path materialises the whole canvas as a single
      // pixel array per channel. A Java array is indexed by int, so a canvas with more than
      // Integer.MAX_VALUE pixels cannot be represented and would throw a cryptic
      // NegativeArraySizeException deep in TileBlender. Reject it up front with an
      // actionable message. The tiled path has no such limit (it writes uniform output
      // tiles), so steer the user there.
      if (!toTiled) {
         long canvasPixels = (long) outCanvasW * (long) outCanvasH;
         if (canvasPixels > Integer.MAX_VALUE) {
            final String msg = "The stitched canvas is " + outCanvasW + " x " + outCanvasH
                  + " (" + canvasPixels + " pixels), which exceeds the "
                  + Integer.MAX_VALUE + "-pixel limit of a single in-memory image. "
                  + "Save to NDTiff instead -- it stores the canvas as tiles and has no "
                  + "such size limit.";
            SwingUtilities.invokeLater(() -> {
               Window owner = progressDialog.getOwner();
               progressDialog.dispose();
               JOptionPane.showMessageDialog(owner, msg,
                     "Canvas too large for in-memory export", JOptionPane.ERROR_MESSAGE);
            });
            // The caller's finally-block closes the adapter; just return here.
            return;
         }
      }

      try {
         // Step 2: detect pixel type, determine effectiveChNames, run alignment (if enabled)
         // — all before writing SummaryMetadata so the canvas size is final.
         // No measurable sub-progress here, so animate the bar (indeterminate) instead of
         // sitting at a dead 0%. The Aligning/Writing phases set a determinate 0->100 after.
         setIndeterminate(bar, statusLabel, "Computing...");

         // raw count from caller; effective count set after probe
         final int numCh = chNames.size();
         int numZ = dataProvider_.getNextIndex(Coords.Z_SLICE);
         if (numZ < 1) {
            numZ = 1;
         }
         int numT = dataProvider_.getNextIndex(Coords.TIME_POINT);
         if (numT < 1) {
            numT = 1;
         }
         // totalImages placeholder — refined after pixel type detection below
         // totalImages is set after pixel type detection (effectiveNumCh may differ for RGB)

         // Detect pixel depth from the first tile that returns a non-null image.
         Set<HashMap<String, Object>> axesSet = adapter.getAxesSet();
         if (axesSet.isEmpty()) {
            throw new IllegalStateException("Dataset contains no images.");
         }
         TaggedImage probe = null;
         for (HashMap<String, Object> probeAxes : axesSet) {
            TaggedImage candidate = adapter.getImage(probeAxes, 0);
            if (candidate != null && candidate.pix != null) {
               probe = candidate;
               break;
            }
         }
         if (probe == null) {
            throw new IllegalStateException(
                  "Dataset pixel type is not supported "
                  + "(only 8-bit grayscale, 16-bit grayscale, and RGB32 are supported).");
         }
         // Determine pixel type.
         // MM RGB32 images are stored as byte[] with 4 bytes per pixel (BGRA order).
         // BytesPerPixel/NumComponents tags are set by MMDataProviderAdapter; fall back
         // to inferring from pixel array length vs. Width/Height when tags are absent.
         final boolean is16bit = probe.pix instanceof short[];
         final boolean isRgb;
         if (probe.pix instanceof byte[] && probe.tags != null) {
            int bpp = probe.tags.optInt("BytesPerPixel", 0);
            int nc  = probe.tags.optInt("NumComponents", 0);
            studio_.logs().logMessage("Stitch: probe pix=byte[] len=" + ((byte[]) probe.pix).length
                  + " tags=" + probe.tags.toString());
            if (bpp == 4 && nc == 3) {
               isRgb = true;
            } else if (bpp == 0) {
               // Tags absent: infer from pixel count vs. image dimensions
               int pw = probe.tags.optInt("Width", 0);
               int ph = probe.tags.optInt("Height", 0);
               isRgb = pw > 0 && ph > 0
                     && ((byte[]) probe.pix).length == pw * ph * 4;
            } else {
               isRgb = false;
            }
         } else {
            studio_.logs().logMessage("Stitch: probe pix type="
                  + probe.pix.getClass().getSimpleName()
                  + " len=" + Array.getLength(probe.pix)
                  + " tags=" + (probe.tags != null ? probe.tags.toString() : "null"));
            isRgb = false;
         }
         studio_.logs().logMessage("Stitch: is16bit=" + is16bit + " isRgb=" + isRgb);

         // For RGB the whole assembled canvas is rotated (no per-tile transform), so the
         // output dims are the naive swap of raw canvas dims — exactly what transformPixels
         // returns — not the corrected-geometry formula used for grayscale.
         if (isRgb && swapCanvasDims) {
            outCanvasW = canvasH;
            outCanvasH = canvasW;
         }

         // RGB images have no channel axis — override chNames to a single null entry
         // so the channel loop runs once and no channel filtering is applied.
         final List<String> effectiveChNames;
         final int effectiveNumCh;
         if (isRgb) {
            effectiveChNames = Collections.singletonList(null);
            effectiveNumCh = 1;
         } else {
            effectiveChNames = chNames;
            effectiveNumCh = numCh;
         }
         final int totalImages = numT * numZ * effectiveNumCh;

         // If aligning, run t=0 alignment now so the canvas size is known before
         // SummaryMetadata is written (the datastore does not allow rewriting it).
         float alignOriginShiftX = 0;
         float alignOriginShiftY = 0;
         Map<Point, Point2D.Float> t0Origins = null;
         if (doAlign) {
            SwingUtilities.invokeLater(() -> statusLabel.setText("Aligning..."));
            setPhaseProgress(bar, 0);  // determinate 0%, clears the "Computing" animation
            TileAligner t0Aligner = new TileAligner(adapter, alignAxes, effectiveChNames,
                  adapter.getSummaryMetadata());
            if (doMirror || rotationDeg != 0) {
               t0Aligner.setTileTransform(doMirror, rotationDeg);
            }
            // Alignment is its own phase: drive the bar 0->100 across the alignment work.
            t0Origins = t0Aligner.computeAlignedOrigins(0, maxDisplacementPx,
                  pct -> setPhaseProgress(bar, pct));
            if (t0Origins == null) {
               String msg = "Alignment skipped: overlap is 0 px (overlapX="
                     + adapter.getOverlapX() + " overlapY=" + adapter.getOverlapY() + ")";
               studio_.logs().logMessage("Stitch: " + msg);
               SwingUtilities.invokeLater(() -> statusLabel.setText(msg));
            } else {
               String stats = t0Aligner.getLastAlignmentStats();
               stepCorrection_ = t0Aligner.getLastStepCorrection();
               stepPairCounts_ = t0Aligner.getLastStepPairCounts();
               // Labelled t=1 to match the 1-based numbering used for the other time
               // points below; this is the first one, precomputed before the loop.
               studio_.logs().logMessage("Stitch alignment t=1: " + stats);
            }
            // Adjust canvas size and origins for alignment shifts.
            // tOrigins are always in pre-rotation tile space, so use raw tile dims here.
            // For grayscale with rotation, outCanvasW/H will be swapped afterward by
            // the corrected-geometry formula; for RGB the whole canvas is rotated post-composite.
            if (t0Origins != null && rawTileW > 0 && rawTileH > 0) {
               float minX = Float.MAX_VALUE;
               float minY = Float.MAX_VALUE;
               float maxX = -Float.MAX_VALUE;
               float maxY = -Float.MAX_VALUE;
               for (Point2D.Float o : t0Origins.values()) {
                  minX = Math.min(minX, o.x);
                  minY = Math.min(minY, o.y);
                  maxX = Math.max(maxX, o.x + rawTileW);
                  maxY = Math.max(maxY, o.y + rawTileH);
               }
               final float shiftX = minX < 0 ? -minX : 0;
               final float shiftY = minY < 0 ? -minY : 0;
               if (shiftX != 0 || shiftY != 0) {
                  Map<Point, Point2D.Float> shifted = new HashMap<>();
                  for (Map.Entry<Point, Point2D.Float> e : t0Origins.entrySet()) {
                     shifted.put(e.getKey(),
                           new Point2D.Float(e.getValue().x + shiftX, e.getValue().y + shiftY));
                  }
                  t0Origins = shifted;
                  maxX += shiftX;
                  maxY += shiftY;
               }
               // Record shift so t>0 origins can be adjusted by the same amount.
               alignOriginShiftX = shiftX;
               alignOriginShiftY = shiftY;
               // For rotation, the output canvas dims swap; for RGB the whole canvas rotates
               // after composite so pre-rotation size drives the output dims.
               int preRotW = (int) Math.ceil(maxX);
               int preRotH = (int) Math.ceil(maxY);
               int newCanvasW = swapCanvasDims ? preRotH : preRotW;
               int newCanvasH = swapCanvasDims ? preRotW : preRotH;
               // Canvas can only grow from alignment — shrinking would clip real tiles.
               newCanvasW = Math.max(outCanvasW, newCanvasW);
               newCanvasH = Math.max(outCanvasH, newCanvasH);
               if (newCanvasW != outCanvasW || newCanvasH != outCanvasH) {
                  studio_.logs().logMessage("Stitch: canvas grown by alignment from "
                        + outCanvasW + "x" + outCanvasH
                        + " to " + newCanvasW + "x" + newCanvasH);
                  outCanvasW = newCanvasW;
                  outCanvasH = newCanvasH;
               }
            }
         }

         // Write SummaryMetadata now that outCanvasW/H is final (alignment may have grown it).
         SummaryMetadata srcSummary = dataProvider_.getSummaryMetadata();
         SummaryMetadata.Builder smBuilder;
         if (srcSummary != null) {
            smBuilder = srcSummary.copyBuilder();
         } else {
            smBuilder = studio_.data().summaryMetadataBuilder();
         }
         smBuilder = smBuilder
               .imageWidth(outCanvasW)
               .imageHeight(outCanvasH)
               .stagePositions(new MultiStagePosition[0]);
         if (srcSummary != null) {
            Coords srcDims = srcSummary.getIntendedDimensions();
            if (srcDims != null) {
               Coords.Builder dimBuilder = srcDims.copyBuilder();
               dimBuilder.removeAxis(Coords.STAGE_POSITION);
               smBuilder = smBuilder.intendedDimensions(dimBuilder.build());
            }
         }

         // For a tiled output, create the selected MultiresNDTiffAPI storage with a uniform
         // output tile grid. The canvas is composited into outTileSize×outTileSize tiles with
         // zero overlap.
         if (toTiled) {
            ndtiffStorage = buildTiledStorage(
                  backend, destPath, datasetName,
                  NDTIFF_OUTPUT_TILE_SIZE,
                  isRgb, is16bit, chNames,
                  outCanvasW, outCanvasH, numZ, numT,
                  pyramidDepthForCanvas(outCanvasW, outCanvasH));
         } else {
            ndtiffStorage = null;
            ds.setSummaryMetadata(smBuilder.build());
            // Wait for SummaryMetadata to be accepted (up to 10s).
            long deadline = System.currentTimeMillis() + 10000;
            while (ds.getSummaryMetadata() == null
                  && System.currentTimeMillis() < deadline) {
               Thread.sleep(100);
            }
         }

         // Build a template Metadata from the first tile (position 0, selected z).
         final Metadata.Builder templateMetaBuilder =
               probeTemplateMetadata(dataProvider_, alignZ);

         // Read tile dims for per-tile transform (blend path only)
         JSONObject blendSummaryMD = adapter.getSummaryMetadata();
         final int tileW = blendSummaryMD != null ? blendSummaryMD.optInt("Width", 0) : 0;
         final int tileH = blendSummaryMD != null ? blendSummaryMD.optInt("Height", 0) : 0;

         // Build per-tile orientation transforms.  All rotation angles (0/90/180/270)
         // are applied per-tile for both the blend and simple paths.
         // For 90/270° rotations the corrected tile dimensions are swapped, so we
         // build a corrected summary metadata for TileBlender that reflects the new dims.
         final UnaryOperator<short[]> tileTransform16;
         final UnaryOperator<byte[]> tileTransform8;
         final JSONObject correctedBlendSummaryMD;
         if (correction != null && (doMirror || rotationDeg != 0) && tileW > 0 && tileH > 0) {
            final boolean fm = doMirror;
            final int rot = rotationDeg;
            tileTransform16 = (pix) -> (short[]) ImageTransformUtils.transformPixels(
                  pix, tileW, tileH, fm, rot)[0];
            tileTransform8 = (pix) -> (byte[]) ImageTransformUtils.transformPixels(
                  pix, tileW, tileH, fm, rot)[0];
            // Corrected tile dims for the blender's geometry
            boolean swapDims = rotationDeg == 90 || rotationDeg == 270;
            int corrTileW = swapDims ? tileH : tileW;
            int corrTileH = swapDims ? tileW : tileH;
            int overlapX = blendSummaryMD != null
                  ? blendSummaryMD.optInt("GridPixelOverlapX", 0) : 0;
            int overlapY = blendSummaryMD != null
                  ? blendSummaryMD.optInt("GridPixelOverlapY", 0) : 0;
            int corrOverlapX = swapDims ? overlapY : overlapX;
            int corrOverlapY = swapDims ? overlapX : overlapY;
            try {
               JSONObject md = new JSONObject();
               md.put("Width", corrTileW);
               md.put("Height", corrTileH);
               md.put("GridPixelOverlapX", corrOverlapX);
               md.put("GridPixelOverlapY", corrOverlapY);
               correctedBlendSummaryMD = md;
            } catch (JSONException e) {
               throw new IllegalStateException("Failed to build corrected summary metadata", e);
            }
         } else {
            tileTransform16 = null;
            tileTransform8 = null;
            correctedBlendSummaryMD = blendSummaryMD;
         }

         // Writing is a fresh phase: restart the bar at a determinate 0 so it fills 0->100
         // across all (t, z, channel) output images regardless of how the prior phase left
         // it (also clears the "Computing" indeterminate animation when alignment is off).
         setPhaseProgress(bar, 0);
         int imagesWritten = 0;
         for (int t = 0; t < numT; t++) {
            if (exportCancelled_.get()) {
               break; // stop before starting a new time point
            }
            // Compute aligned origins once per time point at the selected z slice.
            // t=0 was already computed before SummaryMetadata was written; reuse it.
            Map<Point, Point2D.Float> origins;
            if (!doAlign) {
               origins = null;
            } else if (t == 0) {
               origins = t0Origins;  // already computed and canvas-adjusted above
            } else {
               final int tIdx = t;
               setIndeterminate(bar, statusLabel, "Aligning t=" + (tIdx + 1) + "...");
               HashMap<String, Object> tAlignAxes = new HashMap<>(alignAxes);
               tAlignAxes.put(Coords.TIME_POINT, t);
               TileAligner aligner = new TileAligner(adapter, tAlignAxes, effectiveChNames,
                     adapter.getSummaryMetadata());
               if (doMirror || rotationDeg != 0) {
                  aligner.setTileTransform(doMirror, rotationDeg);
               }
               origins = aligner.computeAlignedOrigins(0, maxDisplacementPx,
                     pct -> setPhaseProgress(bar, pct));
               if (origins != null) {
                  studio_.logs().logMessage("Stitch alignment t=" + (t + 1) + ": "
                        + aligner.getLastAlignmentStats());
                  // Apply the same coordinate shift used for t=0 so all origins are
                  // non-negative and fit within the already-sized canvas.
                  final float sx = alignOriginShiftX;
                  final float sy = alignOriginShiftY;
                  Map<Point, Point2D.Float> shifted = new HashMap<>();
                  boolean anyOutOfBounds = false;
                  for (Map.Entry<Point, Point2D.Float> e : origins.entrySet()) {
                     float ox = e.getValue().x + sx;
                     float oy = e.getValue().y + sy;
                     shifted.put(e.getKey(), new Point2D.Float(ox, oy));
                     // Origins are in pre-rotation tile space; compare against
                     // pre-rotation canvas extents (swapped when output is rotated 90/270°).
                     int preRotCanvasW = swapCanvasDims ? outCanvasH : outCanvasW;
                     int preRotCanvasH = swapCanvasDims ? outCanvasW : outCanvasH;
                     if (ox < 0 || oy < 0 || ox + rawTileW > preRotCanvasW
                           || oy + rawTileH > preRotCanvasH) {
                        anyOutOfBounds = true;
                     }
                  }
                  origins = shifted;
                  if (anyOutOfBounds) {
                     studio_.logs().logMessage(
                           "Stitch: t=" + (t + 1) + " alignment extends beyond canvas bounds "
                           + outCanvasW + "x" + outCanvasH
                           + " — edge tiles will be clipped.");
                  }
               }
            }
            final Map<Point, Point2D.Float> tOrigins = origins;

            // Log tile placement for every tile (t=0 only to avoid log flood for time-lapse).
            if (t == 0) {
               int nomStepX = rawTileW > 0 ? rawTileW - rawOverlapX : 0;
               int nomStepY = rawTileH > 0 ? rawTileH - rawOverlapY : 0;
               // Collect actual tiles from the origins map (aligned) or from the adapter
               // grid (nominal). Only log tiles that actually exist.
               List<Point> sortedTiles;
               if (tOrigins != null) {
                  sortedTiles = new ArrayList<>(tOrigins.keySet());
                  sortedTiles.sort((a, b) -> a.y != b.y ? a.y - b.y : a.x - b.x);
                  for (Point tile : sortedTiles) {
                     Point2D.Float o = tOrigins.get(tile);
                     int nomX = tile.x * nomStepX;
                     int nomY = tile.y * nomStepY;
                     studio_.logs().logMessage(String.format(
                           "Stitch: tile (%d,%d) origin=(%.1f,%.1f)"
                                 + " nominal=(%d,%d) delta=(%.1f,%.1f)",
                           tile.x, tile.y, o.x, o.y,
                           nomX, nomY, o.x - nomX, o.y - nomY));
                  }
               } else {
                  // Nominal placement: log only tiles that actually exist (from the adapter
                  // axes set), not the full maxRow x maxCol product -- the latter can be huge
                  // and floods the log. Cap the number of lines as a final safety net.
                  sortedTiles = new ArrayList<>();
                  Set<Point> realTiles = new HashSet<>();
                  for (HashMap<String, Object> stored : adapter.getAxesSet()) {
                     Object rowObj = stored.get(TiledDataProviderAPI.ROW_AXIS);
                     Object colObj = stored.get(TiledDataProviderAPI.COL_AXIS);
                     if (rowObj instanceof Integer && colObj instanceof Integer) {
                        realTiles.add(new Point((Integer) colObj, (Integer) rowObj));
                     }
                  }
                  sortedTiles.addAll(realTiles);
                  sortedTiles.sort((a, b) -> a.y != b.y ? a.y - b.y : a.x - b.x);
                  final int maxLogLines = 500;
                  int logged = 0;
                  for (Point tile : sortedTiles) {
                     if (logged++ >= maxLogLines) {
                        studio_.logs().logMessage("Stitch: ... (" + (sortedTiles.size()
                              - maxLogLines) + " more nominal tiles not logged)");
                        break;
                     }
                     int nomX = tile.x * nomStepX;
                     int nomY = tile.y * nomStepY;
                     studio_.logs().logMessage(String.format(
                           "Stitch: tile (%d,%d) origin=(%d, %d) [nominal, no alignment]",
                           tile.x, tile.y, nomX, nomY));
                  }
               }
            }

            for (int z = 0; z < numZ; z++) {
               // baseAxes for this t/z
               HashMap<String, Object> tzAxes = new HashMap<>(baseAxes);
               tzAxes.put("z", z);
               if (numT > 1) {
                  tzAxes.put(Coords.TIME_POINT, t);
               }

               if (toTiled) {
                  // Tiled path: composite the full canvas into a uniform output tile grid.
                  // tOrigins=null → nominal tile positions; non-null → alignment-corrected.
                  // doBlend controls feathering at overlap seams (not tile placement).
                  // For grayscale, tileTransform16/8 applies the per-tile orientation
                  // correction; correctedBlendSummaryMD reflects swapped tile dims.
                  // For RGB, composite() handles the full canvas (no per-tile transform).
                  final int tIdx = t;
                  final int zIdx = z;
                  SwingUtilities.invokeLater(() -> statusLabel.setText(
                        "Writing t=" + (tIdx + 1) + " z=" + (zIdx + 1) + "..."));
                  // One writeCanvasTiledNdtiff call per (t, z); its pct (0-100) already covers
                  // all channels and output tiles for that slice. The write phase therefore
                  // spans numT*numZ such calls: global pct = (callIdx*100 + pct)/(numT*numZ).
                  // (Do NOT divide by totalImages here -- writeCanvasTiledNdtiff returns a
                  // count of output TILES, a different unit, which previously capped the bar
                  // at ~100/numChannels percent.)
                  final int ndtiffCallsBefore = tIdx * numZ + zIdx;
                  final int ndtiffTotalCalls = numT * numZ;
                  final IntConsumer ndtiffProgress = pct ->
                        setPhaseProgress(bar,
                              (ndtiffCallsBefore * 100 + pct) / Math.max(1, ndtiffTotalCalls));
                  imagesWritten += writeCanvasTiledNdtiff(adapter, ndtiffStorage, tzAxes,
                        effectiveChNames,
                        tOrigins, doBlend, is16bit, isRgb, z, t,
                        outCanvasW, outCanvasH, NDTIFF_OUTPUT_TILE_SIZE,
                        isRgb ? blendSummaryMD : correctedBlendSummaryMD,
                        tileTransform16, tileTransform8, numZ, numT, ndtiffProgress);
               } else if (doBlend) {
                  // RGB composite() has no per-tile transform — the whole assembled canvas is
                  // rotated afterward, so the blender must use the raw (uncorrected) tile geometry.
                  // Grayscale paths apply per-tile transforms and need the corrected geometry.
                  TileBlender blender = new TileBlender(adapter,
                        new JSONObject(),
                        tzAxes, effectiveChNames,
                        isRgb ? blendSummaryMD : correctedBlendSummaryMD);

                  for (int c = 0; c < effectiveNumCh; c++) {
                     final int tIdx = t;
                     final int zIdx = z;
                     final String chName = effectiveChNames.get(c);
                     SwingUtilities.invokeLater(() -> statusLabel.setText(
                           "Blending t=" + (tIdx + 1) + " z=" + (zIdx + 1) + " " + chName + "..."));
                     final int imagesBefore = imagesWritten;
                     final IntConsumer blendProgress =
                           pct -> setPhaseProgress(bar,
                                 (imagesBefore * 100 + pct) / Math.max(1, totalImages));

                     Object pixelData;
                     int bytesPerPixel;
                     int numComponents;
                     int imgW = outCanvasW;
                     int imgH = outCanvasH;
                     if (isRgb) {
                        // For RGB, composite at the pre-rotation canvas size (the alignment-
                        // adjusted nominal canvas), then rotate the whole assembled canvas.
                        // For no-rotation case outCanvasW/H == pre-rotation size.
                        // For 90/270° rotation, outCanvasW/H was swapped from canvasW/H above,
                        // so the pre-rotation size is outCanvasH × outCanvasW.
                        int preRotW = swapCanvasDims ? outCanvasH : outCanvasW;
                        int preRotH = swapCanvasDims ? outCanvasW : outCanvasH;
                        BufferedImage bimg = blender.composite(
                              0, 0, preRotW, preRotH, 0, tOrigins, blendProgress);
                        int[] argb = new int[preRotW * preRotH];
                        bimg.getRGB(0, 0, preRotW, preRotH, argb, 0, preRotW);
                        byte[] pixels = argbToBgra(argb);
                        if (correction != null && (doMirror || rotationDeg != 0)) {
                           Object[] transformed = ImageTransformUtils.transformPixels(
                                 pixels, preRotW, preRotH, 4, doMirror, rotationDeg);
                           pixels = (byte[]) transformed[0];
                           imgW   = (Integer) transformed[1];
                           imgH   = (Integer) transformed[2];
                        }
                        pixelData = pixels;
                        bytesPerPixel = 4;
                        numComponents = 3;
                     } else if (is16bit) {
                        short[] pixels = blender.composite16(0, 0, outCanvasW, outCanvasH, 0,
                              chName, tOrigins, tileTransform16, blendProgress);
                        pixelData = pixels;
                        bytesPerPixel = 2;
                        numComponents = 1;
                     } else {
                        byte[] pixels = blender.composite8(0, 0, outCanvasW, outCanvasH, 0,
                              chName, tOrigins, tileTransform8, blendProgress);
                        pixelData = pixels;
                        bytesPerPixel = 1;
                        numComponents = 1;
                     }

                     Coords coords = studio_.data().coordsBuilder()
                           .channel(c).z(z).time(t).build();
                     Metadata meta = templateMetaBuilder.generateUUID().build();
                     Image mmImg = studio_.data().createImage(pixelData, imgW, imgH,
                           bytesPerPixel, numComponents, coords, meta);
                     ds.putImage(mmImg);
                     imagesWritten++;
                  }

               } else {
                  // Simple stitch: copy tiles, using aligned origins when available.
                  for (int c = 0; c < effectiveNumCh; c++) {
                     final String chName = effectiveChNames.get(c);
                     final int tIdx = t;
                     final int zIdx = z;
                     SwingUtilities.invokeLater(() -> statusLabel.setText(
                           "Stitching t=" + (tIdx + 1) + " z=" + (zIdx + 1)
                                 + " " + chName + "..."));
                     final int imagesBefore = imagesWritten;
                     Object[] result = stitchTiles(studio_,
                              adapter,
                              tzAxes,
                              chName,
                              outCanvasW,
                              outCanvasH,
                           correction, tOrigins, is16bit, isRgb,
                           pct -> setPhaseProgress(bar,
                                 (imagesBefore * 100 + pct) / Math.max(1, totalImages)));
                     Object canvas = result[0];
                     int bytesPerPixel = (Integer) result[1];
                     int numComponents = (Integer) result[2];
                     int stitchedW = (Integer) result[3];
                     int stitchedH = (Integer) result[4];

                     Coords coords = studio_.data().coordsBuilder()
                           .channel(c).z(z).time(t).build();
                     Metadata meta = templateMetaBuilder.generateUUID().build();
                     Image mmImg = studio_.data().createImage(canvas, stitchedW, stitchedH,
                           bytesPerPixel, numComponents, coords, meta);
                     ds.putImage(mmImg);
                     imagesWritten++;
                  }
               }
            }
         }

         SwingUtilities.invokeLater(() -> bar.setValue(100));

         if (toTiled) {
            // The pyramid was built incrementally during writing (max res level set after the
            // first tile). This call backstops the already-built levels and is a no-op when they
            // exist (OME-BigTIFF, whose depth is fixed at creation, ignores it); guard it so a
            // pyramid hiccup can never prevent finishedWriting(), which MUST always run -- an
            // unfinalized NDTiff throws NegativeArraySizeException when a viewer opens it.
            // Finalizing drains the storage's queued write tasks, which on a large canvas
            // can take minutes. Run it off the export thread so the queue depth can be
            // sampled and reported as real 0-100 progress instead of an animated bar.
            SwingUtilities.invokeLater(() -> statusLabel.setText("Finalizing..."));
            final MultiresNDTiffAPI finalizingStorage = ndtiffStorage;
            final int pyramidDepth = pyramidDepthForCanvas(outCanvasW, outCanvasH);
            // finishedWriting() used to run on this thread, so a failure propagated to the
            // caller. Capture anything thrown on the finalizer and rethrow it after the
            // join, so moving the work off-thread cannot silently swallow an error that
            // would leave an unfinalized (unopenable) dataset.
            final Throwable[] finalizeError = new Throwable[1];
            Thread finalizer = new Thread(() -> {
               try {
                  finalizingStorage.increaseMaxResolutionLevel(pyramidDepth);
               } catch (Throwable pyramidError) {
                  studio_.logs().logError(new RuntimeException(pyramidError),
                        "Stitch: pyramid (low-res) generation issue; full-resolution data is "
                        + "still valid. Zoomed-out display may be limited.");
               }
               try {
                  // Persist the source channel colors/contrast into the NDTiff (written to
                  // display_settings.txt by finishedWriting()) so that reopening the dataset
                  // (e.g. in the Explorer plugin) restores the colors set here rather than
                  // falling back to guessed palette colors.
                  writeNdtiffDisplaySettings(finalizingStorage, effectiveChNames,
                        sourceDisplaySettings);
                  finalizingStorage.finishedWriting();
                  // Written after finishedWriting() so the dataset directory exists and its
                  // final on-disk location is known.
                  writeMmDisplaySettings(finalizingStorage, sourceDisplaySettings);
               } catch (Throwable t) {
                  finalizeError[0] = t;
               }
            }, "Stitch-Finalize");
            finalizer.start();
            reportFinalizeProgress(ndtiffStorage, finalizer, bar, statusLabel);
            finalizer.join();
            if (finalizeError[0] != null) {
               throw new RuntimeException("Stitch: finalizing the dataset failed",
                     finalizeError[0]);
            }
            setPhaseProgress(bar, 100);
            final boolean wasCancelled = exportCancelled_.get();
            final MultiresNDTiffAPI finalStorage = ndtiffStorage;
            // Report the storage's actual on-disk directory (e.g. <root>/stitched_3.ome.tiff),
            // which now lives directly under the chosen root, rather than the pre-join destPath.
            final String ndtiffPath = finalStorage.getDiskLocation() != null
                  ? finalStorage.getDiskLocation() : destPath;
            final DisplaySettings dispSettings = sourceDisplaySettings;
            final boolean finalIsRgb = isRgb;
            final int finalCanvasW = outCanvasW;
            final int finalCanvasH = outCanvasH;
            SwingUtilities.invokeLater(() -> {
               // Capture the dialog's owner (the source display window) before disposing so
               // the cancelled message can be centred over it rather than the screen.
               Window owner = progressDialog.getOwner();
               progressDialog.dispose();
               if (wasCancelled) {
                  // Partial dataset was finalized and is valid, but incomplete -- don't open
                  // it as if it were a finished stitch; tell the user where it is.
                  JOptionPane.showMessageDialog(owner,
                        "Stitch cancelled. A partial dataset was saved to:\n" + ndtiffPath,
                        "Stitch Cancelled", JOptionPane.INFORMATION_MESSAGE);
                  return;
               }
               try {
                  openInTiledDataViewer(finalStorage, ndtiffPath, datasetName,
                        dispSettings, finalIsRgb, finalCanvasW, finalCanvasH);
               } catch (Exception e) {
                  studio_.logs().logError(e, "Could not open NDTiff in TiledDataViewer");
               }
            });
         } else {
            // Step 6: freeze and display via standard MM display.
            ds.freeze();
            ds.setName(datasetName);
            SwingUtilities.invokeLater(() -> {
               progressDialog.dispose();
               try {
                  studio_.displays().manage(ds);
                  studio_.displays().createDisplay(ds, null, sourceDisplaySettings);
               } catch (Exception e) {
                  studio_.logs().logError(e, "Could not display exported dataset");
               }
            });
         }

      } catch (Exception ex) {
         if (ndtiffStorage != null) {
            try {
               ndtiffStorage.close();
            } catch (Exception ignore) {
               // ignore
            }
         }
         if (ds != null) {
            try {
               ds.close();
            } catch (Exception ignore) {
               // ignore close errors
            }
         }
         throw ex;
      }
   }

   // -------------------------------------------------------------------------
   // NDTiff output helpers
   // -------------------------------------------------------------------------

   /**
    * Output tile size for NDTiff canvas export (pixels per side).
    * One tile uses outTileSize² × bytesPerPixel of memory for the pixel buffer.
    */
   private static final int NDTIFF_OUTPUT_TILE_SIZE = 2048;

   /**
    * Maximum number of parallel compositing worker threads, or 0 for "auto"
    * (availableProcessors - 1). Set to 1 to force fully single-threaded compositing if a
    * source storage ever proves unsafe for concurrent reads. NDTiff writes always remain
    * single-threaded regardless of this value.
    */
   private static final int STITCH_MAX_COMPOSITE_THREADS = 0;

   /**
    * Minimum pyramid depth for NDTiff output. The actual depth is chosen per canvas by
    * {@link #pyramidDepthForCanvas(int, int)} so the coarsest level fits in a window.
    */
   private static final int NDTIFF_MIN_RES_LEVEL = 4;

   /**
    * Largest dimension (px) the coarsest pyramid level should have. The pyramid depth is
    * chosen so the canvas downsampled by 2^depth fits within this, which keeps the fully
    * zoomed-out view small enough to drag smoothly. NDTiff caps levels at MAX_RESOLUTION_LEVEL.
    */
   private static final int NDTIFF_COARSEST_TARGET_PX = 2048;

   /**
    * Choose the NDTiff pyramid depth (number of downsampled levels) for a canvas so the
    * coarsest level's larger dimension is at most {@link #NDTIFF_COARSEST_TARGET_PX}.
    * Without enough levels, a very zoomed-out view must assemble a large image from many
    * low-res tiles on every drag, making panning sluggish. Bounded below by
    * {@link #NDTIFF_MIN_RES_LEVEL} and above by NDTiffStorage.MAX_RESOLUTION_LEVEL.
    *
    * <p>Required for multi-gigapixel canvases: without a pyramid the viewer clamps to res
    * level 0 and tries to allocate a full-canvas array, overflowing int.</p>
    */
   private static int pyramidDepthForCanvas(int canvasW, int canvasH) {
      int largest = Math.max(canvasW, canvasH);
      int depth = NDTIFF_MIN_RES_LEVEL;
      while (depth < NDTiffStorage.MAX_RESOLUTION_LEVEL
            && (largest >> depth) > NDTIFF_COARSEST_TARGET_PX) {
         depth++;
      }
      return depth;
   }

   /**
    * Composites the fully blended, alignment-corrected stitched canvas into a regular
    * uniform grid of output tiles and writes each to NDTiff storage.
    *
    * <p>Rather than writing source-grid tiles with per-tile position tags, this method
    * divides the output canvas ({@code canvasW × canvasH}) into a uniform grid of
    * {@code outTileSize × outTileSize} tiles and calls {@link TileBlender} to composite
    * each output tile from the source data. NDTiffStorage sees a clean uniform grid
    * (overlap=0) and its built-in pyramid generation works correctly at all zoom levels
    * without any per-tile position tags.</p>
    *
    * <p>Memory usage: one output tile at a time (~{@code outTileSize²×2} bytes for 16-bit),
    * regardless of total canvas size.</p>
    *
    * @return number of tile-channel images written
    */
   private int writeCanvasTiledNdtiff(
         StitchDataProviderAdapter adapter,
         MultiresNDTiffAPI ndtiffStorage,
         HashMap<String, Object> tzAxes,
         List<String> effectiveChNames,
         Map<Point, Point2D.Float> alignedOrigins,
         boolean doBlend,
         boolean is16bit, boolean isRgb,
         int z, int t,
         int canvasW, int canvasH,
         int outTileSize,
         JSONObject sourceMD,
         UnaryOperator<short[]> tileTransform16,
         UnaryOperator<byte[]> tileTransform8,
         int numZ, int numT,
         IntConsumer tileProgress)
         throws Exception {

      // TileBlender is used for canvas assembly regardless of feathering. It requires:
      //   - sourceMD: provides tile dimensions and overlap for computing step sizes.
      //   - tileOrigins: explicit per-tile canvas positions. When null, TileBlender derives
      //     nominal positions from col * (tileW - overlapX).
      //
      // doBlend controls weighted blending at overlap seams:
      //   true  → use real overlap from sourceMD; TileBlender feathers at seams.
      //   false → suppress feathering by zeroing overlap in sourceMD. But nominal positions
      //           must still use the real step (tileW - realOverlapX), so when alignedOrigins
      //           is null we pre-compute explicit nominal origins from the real step.
      final TileBlender compositor;
      final Map<Point, Point2D.Float> tileOrigins;
      if (!doBlend) {
         // Build a zero-overlap sourceMD so the compositor does not feather at seams.
         JSONObject noFeatherMD = sourceMD;
         if (sourceMD != null) {
            try {
               noFeatherMD = new JSONObject(sourceMD.toString());
               noFeatherMD.put("GridPixelOverlapX", 0);
               noFeatherMD.put("GridPixelOverlapY", 0);
            } catch (JSONException ignore) { /* keep original */ }
         }
         // With zero overlap in sourceMD, nominal step would be tileW instead of
         // tileW - realOverlap. Pre-compute explicit origins from the real step so positions
         // stay correct.
         if (alignedOrigins == null && sourceMD != null) {
            int srcTileW  = sourceMD.optInt("Width", 0);
            int srcTileH  = sourceMD.optInt("Height", 0);
            int realOverlapX = sourceMD.optInt("GridPixelOverlapX", 0);
            int realOverlapY = sourceMD.optInt("GridPixelOverlapY", 0);
            int stepX = Math.max(1, srcTileW - realOverlapX);
            int stepY = Math.max(1, srcTileH - realOverlapY);
            Map<Point, Point2D.Float> nominalOrigins = new HashMap<>();
            for (HashMap<String, Object> stored : adapter.getAxesSet()) {
               Object rowObj = stored.get(TiledDataProviderAPI.ROW_AXIS);
               Object colObj = stored.get(TiledDataProviderAPI.COL_AXIS);
               if (rowObj instanceof Integer && colObj instanceof Integer) {
                  int r = (Integer) rowObj;
                  int c = (Integer) colObj;
                  nominalOrigins.put(new Point(c, r), new Point2D.Float(c * stepX, r * stepY));
               }
            }
            tileOrigins = nominalOrigins.isEmpty() ? null : nominalOrigins;
         } else {
            tileOrigins = alignedOrigins;
         }
         compositor = new TileBlender(adapter, new JSONObject(),
               tzAxes, effectiveChNames, noFeatherMD);
         compositor.setFeather(false);
      } else {
         compositor = new TileBlender(adapter, new JSONObject(),
               tzAxes, effectiveChNames, sourceMD);
         tileOrigins = alignedOrigins;
      }

      JSONObject storageMD = ndtiffStorage.getSummaryMetadata();
      double pixelSizeUm = storageMD != null ? storageMD.optDouble("PixelSize_um", 0) : 0;

      final int numCols = (int) Math.ceil((double) canvasW / outTileSize);
      final int numRows = (int) Math.ceil((double) canvasH / outTileSize);
      final int numCh = effectiveChNames.size();
      final int totalTilesThisCall = numRows * numCols * numCh;

      // Work items are (canvasRow, canvasCol, channel) triples enumerated by a single index
      // in [0, total); the producer derives the triple from the index by arithmetic. This
      // avoids allocating a List<int[]> with one small object per output tile, which on a
      // very large canvas would be a lot of short-lived heap (and works against the
      // "one output tile at a time" memory goal).

      // Parallelise the CPU-bound compositing across worker threads, but keep the NDTiff
      // writes (and the inline pyramid build, which is NOT thread-safe) on a single writer.
      // Disk I/O is not the bottleneck (spindle vs SSD measured identical) -- compositing is.
      // The concurrency lives in ParallelTileWriter (unit-tested separately); here we only
      // supply the producer (composite a tile) and consumer (write a tile).
      //
      // THREAD-SAFETY CAVEAT: producers call compositeOutputTile concurrently, which reads
      // from the shared source storage via TileBlender. That is only safe because
      // StitchDataProviderAdapter serializes source reads (MultipageTiffReader is not
      // concurrent-read-safe). If a new source path bypasses that adapter, revisit this.
      // STITCH_MAX_COMPOSITE_THREADS=1 forces fully serial compositing as an escape hatch.
      //
      // Full parallelism (availableProcessors()-1, ~40 on a many-core box) is intentional:
      // compositing is the CPU-bound bottleneck, so throttling workers directly slows the
      // export. Earlier a GCLocker OOM appeared here (workers churning per-tile ~16 MB float
      // accumulators while the single NDTiff writer held HotSpot's GC locker in a JNI critical
      // section, starving allocation even with hundreds of GB free). That is now prevented at
      // the source: TileBlender reuses its accumulators per worker (see acquireAccumulator), so
      // steady-state allocation is near zero and thread count no longer feeds the starvation.
      // If an OOM ever recurs, STITCH_MAX_COMPOSITE_THREADS is the manual escape hatch.
      final int numWorkers = STITCH_MAX_COMPOSITE_THREADS > 0
            ? STITCH_MAX_COMPOSITE_THREADS
            : Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
      final TileBlender finalCompositor = compositor;
      final Map<Point, Point2D.Float> finalTileOrigins = tileOrigins;
      final double finalPixelSizeUm = pixelSizeUm;
      // Acquisition metadata for this (z, t) plane, taken from one representative source
      // tile.  A stitched tile is a composite of many source tiles whose timestamps differ
      // slightly; the first one for this plane is the best single answer, and it is what
      // makes elapsed time show up when the export is reopened.  Looked up once per call
      // rather than per output tile, since every tile of a plane shares it.
      final Map<String, JSONObject> sourceTagsByChannel = new HashMap<>();
      for (String chName : effectiveChNames) {
         JSONObject found = findRepresentativeSourceTags(adapter, tzAxes, isRgb ? null : chName);
         if (found != null) {
            sourceTagsByChannel.put(chName, found);
         }
      }
      // Tracks whether the pyramid depth has been set (once, on the first write).
      final boolean[] pyramidSet = {false};

      ParallelTileWriter.Producer<Object[]> producer = idx -> {
         // Decode the flat index into (canvasRow, canvasCol, channel) -- inverse of the
         // row-major (row, col, ch) enumeration. No per-item allocation.
         int ch = idx % numCh;
         int tileIndex = idx / numCh;
         int canvasCol = tileIndex % numCols;
         int canvasRow = tileIndex / numCols;
         String chName = effectiveChNames.get(ch);
         int roiX = canvasCol * outTileSize;
         int roiY = canvasRow * outTileSize;
         int roiW = Math.min(outTileSize, canvasW - roiX);
         int roiH = Math.min(outTileSize, canvasH - roiY);
         Object pixelData = compositeOutputTile(finalCompositor, finalTileOrigins,
               roiX, roiY, roiW, roiH, outTileSize, isRgb, is16bit,
               chName, tileTransform16, tileTransform8);
         HashMap<String, Object> axes = buildNdtiffAxes(canvasRow, canvasCol, z, t,
               isRgb ? null : chName, numZ, numT);
         JSONObject tags = buildNdtiffTags(
               outTileSize, outTileSize, isRgb, is16bit, finalPixelSizeUm, axes,
               sourceTagsByChannel.get(chName));
         return new Object[]{pixelData, tags, axes};
      };

      ParallelTileWriter.Consumer<Object[]> consumer = (item, consumedCount) -> {
         Object pixelData = item[0];
         JSONObject tags = (JSONObject) item[1];
         @SuppressWarnings("unchecked")
         HashMap<String, Object> axes = (HashMap<String, Object>) item[2];
         ndtiffStorage.putImageMultiRes(pixelData, tags, axes,
               isRgb, is16bit ? 16 : 8, outTileSize, outTileSize).get();
         // Set the pyramid depth once, right after the first tile is written, so every
         // subsequent putImageMultiRes builds the low-res levels inline. The inline pyramid
         // uses overwritePixels on shared low-res tiles and is NOT thread-safe, which is
         // exactly why the consumer (and this call) stays single-threaded.
         if (!pyramidSet[0]) {
            ndtiffStorage.increaseMaxResolutionLevel(pyramidDepthForCanvas(canvasW, canvasH));
            pyramidSet[0] = true;
         }
      };

      // Cooperative cancel: stop at a tile boundary. The caller still calls finishedWriting()
      // so the partial NDTiff is valid.
      return ParallelTileWriter.run(totalTilesThisCall, numWorkers, producer, consumer,
            exportCancelled_::get,
            tileProgress == null ? null : pct -> tileProgress.accept(pct));
   }

   /**
    * Composite one output ROI from source tiles and pad it to a full
    * {@code outTileSize x outTileSize} tile (NDTiff needs a consistent row stride).
    *
    * <p>Pure and thread-safe: it only reads from the (stateless) {@link TileBlender} and the
    * read-only source storage, and returns a freshly-allocated pixel array. This is the
    * CPU-bound work parallelised across composite worker threads in
    * {@link #writeCanvasTiledNdtiff}.</p>
    *
    * @return {@code short[]} (16-bit gray), {@code byte[]} (8-bit gray), or {@code byte[]}
    *         (RGB32 BGRA), each of length {@code outTileSize * outTileSize [* 4 for RGB]}.
    */
   private Object compositeOutputTile(TileBlender compositor,
                                      Map<Point, Point2D.Float> tileOrigins,
                                      int roiX, int roiY, int roiW, int roiH, int outTileSize,
                                      boolean isRgb, boolean is16bit, String chName,
                                      UnaryOperator<short[]> tileTransform16,
                                      UnaryOperator<byte[]> tileTransform8) {
      if (isRgb) {
         BufferedImage bimg =
               compositor.composite(roiX, roiY, roiW, roiH, 0, tileOrigins, pct -> { });
         int[] argb = new int[roiW * roiH];
         bimg.getRGB(0, 0, roiW, roiH, argb, 0, roiW);
         byte[] bgra = argbToBgra(argb);
         if (roiW < outTileSize || roiH < outTileSize) {
            byte[] padded = new byte[outTileSize * outTileSize * 4];
            for (int row = 0; row < roiH; row++) {
               System.arraycopy(bgra, row * roiW * 4,
                     padded, row * outTileSize * 4, roiW * 4);
            }
            return padded;
         }
         return bgra;
      } else if (is16bit) {
         short[] composited = compositor.composite16(roiX, roiY, roiW, roiH, 0,
               chName, tileOrigins, tileTransform16, pct -> { });
         if (roiW < outTileSize || roiH < outTileSize) {
            short[] padded = new short[outTileSize * outTileSize];
            for (int row = 0; row < roiH; row++) {
               System.arraycopy(composited, row * roiW, padded, row * outTileSize, roiW);
            }
            return padded;
         }
         return composited;
      } else {
         byte[] composited = compositor.composite8(roiX, roiY, roiW, roiH, 0,
               chName, tileOrigins, tileTransform8, pct -> { });
         if (roiW < outTileSize || roiH < outTileSize) {
            byte[] padded = new byte[outTileSize * outTileSize];
            for (int row = 0; row < roiH; row++) {
               System.arraycopy(composited, row * roiW, padded, row * outTileSize, roiW);
            }
            return padded;
         }
         return composited;
      }
   }

   /**
    * Builds the axes HashMap for one NDTiff image.
    * NDTiffStorage requires axes to be embedded in the tags under "Axes" AND passed
    * separately as a HashMap — this helper builds the HashMap; use buildNdtiffTags
    * to embed it in the tags object.
    * Only z/time axes that actually have more than one value are included; omitting
    * them for single-plane datasets prevents spurious scrollbars in TiledDataViewer.
    */
   private static HashMap<String, Object> buildNdtiffAxes(
         int row, int col, int z, int t, String chName, int numZ, int numT)
         throws JSONException {
      HashMap<String, Object> axes = new HashMap<>();
      axes.put("row", row);
      axes.put("column", col);
      if (numZ > 1) {
         axes.put("z", z);
      }
      if (numT > 1) {
         axes.put("time", t);
      }
      if (chName != null) {
         axes.put("channel", chName);
      }
      return axes;
   }

   /**
    * Finds the tags of one source tile belonging to the given plane, to act as the
    * representative acquisition metadata for every stitched tile of that plane.
    *
    * <p>Returns the first matching tile's tags, or null when the plane has no readable
    * source tile.  Metadata propagation is best effort: a failure here only means the
    * export lacks timestamps, so it must never abort the export.
    *
    * @param adapter source data, wrapped with grid knowledge
    * @param tzAxes  axes identifying the z/time plane being written
    * @param chName  channel to match, or null to accept any channel (RGB)
    * @return tags of a representative source tile, or null if none could be read
    */
   private static JSONObject findRepresentativeSourceTags(
         StitchDataProviderAdapter adapter, HashMap<String, Object> tzAxes, String chName) {
      try {
         // Pick the key by axes alone before touching the data. Reading an image is a
         // full tile read from disk, serialized against the compositing workers by the
         // adapter's source lock, so doing it per candidate stalls the whole export.
         HashMap<String, Object> match = null;
         HashMap<String, Object> fallbackKey = null;
         for (HashMap<String, Object> stored : adapter.getAxesSet()) {
            if (chName != null && !chName.equals(stored.get("channel"))) {
               continue;
            }
            // Must be the same z/time plane.  Only compare axes the source actually has:
            // tzAxes always carries "z", but a single-plane source has no "z" key at all,
            // and requiring it would match nothing.
            boolean planeMatches = true;
            for (Map.Entry<String, Object> e : tzAxes.entrySet()) {
               Object v = stored.get(e.getKey());
               if (v != null && !v.equals(e.getValue())) {
                  planeMatches = false;
                  break;
               }
            }
            if (planeMatches) {
               match = stored;
               break;
            }
            // Right channel but a different plane: keep as a last resort so the export
            // still carries acquisition metadata rather than none at all.
            if (fallbackKey == null) {
               fallbackKey = stored;
            }
         }
         HashMap<String, Object> chosen = match != null ? match : fallbackKey;
         if (chosen == null) {
            return null;
         }
         TaggedImage ti = adapter.getImage(chosen, 0);
         return ti != null ? ti.tags : null;
      } catch (Exception e) {
         // Best effort only; fall through to null.
      }
      return null;
   }

   /**
    * Builds the per-image tags JSONObject for NDTiff, embedding axes under "Axes".
    */
   private static JSONObject buildNdtiffTags(
         int imgW, int imgH, boolean isRgb, boolean is16bit,
         double pixelSizeUm, HashMap<String, Object> axes, JSONObject sourceTags)
         throws JSONException {
      JSONObject tags = new JSONObject();
      // Carry acquisition metadata over from a representative source tile so the exported
      // dataset keeps its timestamps and Z position.  Geometry tags are NOT copied: the
      // stitched image has its own dimensions, set below.
      if (sourceTags != null) {
         for (String key : METADATA_TAGS_TO_PROPAGATE) {
            if (sourceTags.has(key)) {
               tags.put(key, sourceTags.get(key));
            }
         }
      }
      tags.put("Width", imgW);
      tags.put("Height", imgH);
      tags.put("BytesPerPixel", isRgb ? 4 : (is16bit ? 2 : 1));
      // BitDepth is required by ImageStatsProcessor — without it, ComponentStats.bitDepth(null)
      // throws NPE inside the stats compute queue and histograms show NO DATA.
      tags.put("BitDepth", isRgb ? 8 : (is16bit ? 16 : 8));
      // PixelType is required by DefaultImage (used by the overlay renderer to fetch
      // a representative image). Without it, getAnyImage() throws and overlays are skipped.
      tags.put("PixelType", isRgb ? "RGB32" : (is16bit ? "GRAY16" : "GRAY8"));
      if (isRgb) {
         tags.put("NumComponents", 3);
      }
      // Pixel size — required by the scale bar overlay renderer.
      if (pixelSizeUm > 0) {
         tags.put("PixelSizeUm", pixelSizeUm);
      }
      // Embed axes under "Axes" key — required by NDTiffStorage.putImageMultiRes.
      JSONObject axesJson = new JSONObject();
      for (Map.Entry<String, Object> e : axes.entrySet()) {
         axesJson.put(e.getKey(), e.getValue());
      }
      tags.put("Axes", axesJson);
      return tags;
   }

   /**
    * Persist per-channel display settings (color and contrast) into the NDTiff storage in
    * the NDViewer/NDTiff format: a JSON object keyed by channel name, each value an object
    * with an integer {@code "Color"} (packed RGB) and {@code "Min"}/{@code "Max"} contrast.
    * NDTiffStorage.finishedWriting() writes this to {@code display_settings.txt}; the
    * Explorer plugin reads {@code Color} per channel name when reopening the dataset.
    *
    * <p>Best-effort: any failure is logged and ignored so it can never block finalization.</p>
    */
   private void writeNdtiffDisplaySettings(MultiresNDTiffAPI storage, List<String> channelNames,
                                           DisplaySettings sourceSettings) {
      if (storage == null || sourceSettings == null || channelNames == null) {
         return;
      }
      try {
         JSONObject ds = new JSONObject();
         for (int i = 0; i < channelNames.size(); i++) {
            String name = channelNames.get(i);
            if (name == null) {
               continue; // RGB / unnamed channel
            }
            JSONObject chJson = new JSONObject();
            try {
               java.awt.Color color = sourceSettings.getChannelColor(i);
               if (color != null) {
                  chJson.put("Color", color.getRGB() & 0xFFFFFF);
               }
            } catch (Exception e) {
               // no color for this channel; skip
            }
            try {
               org.micromanager.display.ComponentDisplaySettings comp =
                     sourceSettings.getChannelSettings(i).getComponentSettings(0);
               chJson.put("Min", comp.getScalingMinimum());
               chJson.put("Max", comp.getScalingMaximum());
            } catch (Exception e) {
               // no contrast for this channel; skip
            }
            if (chJson.length() > 0) {
               ds.put(name, chJson);
            }
         }
         if (ds.length() > 0) {
            storage.setDisplaySettings(ds);
         }
      } catch (Exception e) {
         studio_.logs().logError(e, "Stitch: could not write NDTiff display settings");
      }
   }

   /**
    * Writes the source viewer's display settings into the exported dataset as
    * {@code mm_display_settings.json}.
    *
    * <p>The per-channel color/contrast written by
    * {@link #writeNdtiffDisplaySettings} is not enough on its own: when reopening,
    * the Explorer plugin only consults those stored values from inside its
    * heuristics, which discard any color equal to white and fall back to remembered
    * or guessed colors. It prefers this file when it exists, and it round-trips the
    * complete settings (color mode, per-channel visibility, gamma, contrast) rather
    * than just color plus min/max.
    *
    * <p>Best effort: a failure here only means the export opens with guessed colors,
    * so it must never fail the export.</p>
    *
    * @param storage        finalized storage, used for its on-disk location
    * @param sourceSettings display settings captured from the source viewer
    */
   private void writeMmDisplaySettings(MultiresNDTiffAPI storage,
                                       DisplaySettings sourceSettings) {
      if (storage == null || sourceSettings == null) {
         return;
      }
      try {
         String diskLocation = storage.getDiskLocation();
         if (diskLocation == null || diskLocation.isEmpty()) {
            return;
         }
         File dataDir = new File(diskLocation);
         if (!dataDir.isDirectory()) {
            // OME-BigTIFF writes a single file; its settings belong beside it.
            dataDir = dataDir.getParentFile();
         }
         if (dataDir == null || !dataDir.isDirectory()) {
            return;
         }
         ((DefaultDisplaySettings) sourceSettings)
               .save(new File(dataDir, MM_DISPLAY_SETTINGS_FILE));
      } catch (Exception e) {
         studio_.logs().logError(e, "Stitch: could not write " + MM_DISPLAY_SETTINGS_FILE);
      }
   }

   /**
    * Creates the tiled output storage (NDTiff / OME-Zarr / OME-BigTIFF) for the stitched output
    * and writes its summary metadata.
    *
    * <p>The output uses a uniform grid of {@code outTileSize × outTileSize} tiles with zero
    * overlap. All three backends implement {@link MultiresNDTiffAPI}, so the write/read code is
    * identical; only the on-disk container differs. TiledDataViewer's built-in pyramid generation
    * works correctly at all zoom levels for a uniform zero-overlap grid.</p>
    *
    * <p>OME-Zarr is grayscale-only, so an RGB export to it silently falls back to NDTiff; NDTiff
    * and OME-BigTIFF both support RGB. OME-BigTIFF uses the library's tiled mode: the whole canvas
    * is one tiled OME-BigTIFF plane per (channel, z, time), written tile-by-tile — a single file,
    * and no frame ever exceeds a Java array. Its pyramid depth is fixed at creation, so it is
    * created with {@code maxResLevel + 1} levels covering the coarsest view; NDTiff and OME-Zarr
    * grow the pyramid on demand.</p>
    */
   private MultiresNDTiffAPI buildTiledStorage(
         TiledBackend backend,
         String path, String name,
         int outTileSize,
         boolean isRgb, boolean is16bit,
         List<String> chNames,
         int canvasWidth, int canvasHeight, int numZ, int numT,
         int maxResLevel)
         throws JSONException {
      JSONObject json = new JSONObject();
      json.put("Width", outTileSize);
      json.put("Height", outTileSize);
      // Zero overlap — tiles are placed on a uniform grid. The storage computes
      // tileWidth_ = outTileSize - 0 = outTileSize, so the grid step = outTileSize exactly.
      json.put("GridPixelOverlapX", 0);
      json.put("GridPixelOverlapY", 0);
      // Probe pixel size from the source dataset's first image metadata.
      double pixelSizeUm = probePixelSizeUm(dataProvider_);
      if (pixelSizeUm > 0) {
         json.put("PixelSize_um", pixelSizeUm);
      }
      json.put("BitDepth", is16bit ? 16 : 8);
      json.put("PixelType", isRgb ? "RGB32" : (is16bit ? "GRAY16" : "GRAY8"));
      if (!chNames.isEmpty() && !isRgb) {
         JSONArray arr = new JSONArray();
         for (String ch : chNames) {
            arr.put(ch);
         }
         json.put("ChNames", arr);
         json.put("Channels", chNames.size());
      }

      // OME-Zarr does not support RGB; fall back to NDTiff for an RGB export. OME-BigTIFF now
      // supports 8-bit RGB (stored as 3-sample chunky RGB), so it honours the user's choice.
      TiledBackend effective = backend;
      if (isRgb && effective == TiledBackend.OME_ZARR) {
         studio_.logs().showMessage("The OME-Zarr backend does not support RGB; "
               + "saving this stitch as NDTiff instead.");
         effective = TiledBackend.NDTIFF;
      }

      // Write the dataset directly into the chosen directory root, not nested inside an extra
      // wrapper folder of the same name: {@code path} is {@code <root>/<name>}, so the storage's
      // parent directory is its parent ({@code <root>}) and {@code name} becomes the dataset
      // itself (e.g. {@code <root>/stitched_3.ome.tiff}), not
      // {@code <root>/stitched_3/stitched_3.ome.tiff}.
      String parentDir = new File(path).getParent();
      if (parentDir == null) {
         parentDir = path;
      }

      switch (effective) {
         case OME_ZARR: {
            OMEZarrMultiresStorage storage =
                  new OMEZarrMultiresStorage(parentDir, name, json, 0, 0, 30);
            // Grow the pyramid to the full depth up front so every tile (including the first)
            // is downsampled to all levels as it is written.
            storage.increaseMaxResolutionLevel(maxResLevel);
            return storage;
         }
         case OME_BIGTIFF:
            // Tiled mode: the whole canvas is one tiled OME-BigTIFF plane per (channel,z,time),
            // written tile-by-tile. Pyramid depth is fixed at creation; size it for the coarsest
            // view. Tile size = the stitch output-tile size (a multiple of 16).
            return new OMEBigTiffTiledStorage(
                  parentDir, name, json,
                  canvasWidth, canvasHeight, outTileSize, outTileSize,
                  Math.max(1, chNames.size()), Math.max(1, numZ), Math.max(1, numT),
                  maxResLevel + 1, 30);
         case NDTIFF:
         default:
            return new NDTiffStorage(
                  parentDir, name, json, 0, 0, true, null, 30, null, true);
      }
   }

   /**
    * Opens a finished NDTiff storage in a TiledDataViewer window.
    * Must be called on the EDT.
    */
   private void openInTiledDataViewer(
         MultiresNDTiffAPI storage,
         String path, String name,
         DisplaySettings displaySettings,
         boolean isRgb,
         int canvasW, int canvasH) {

      final Set<HashMap<String, Object>> allAxes = storage.getAxesSet();
      JSONObject summaryJson = storage.getSummaryMetadata();

      // Build SummaryMetadata with channel names from the NDTiff summary so the provider
      // registers all channels before the viewer is created (avoids NODATA histograms).
      SummaryMetadata.Builder smb = studio_.data().summaryMetadataBuilder();
      if (summaryJson != null && summaryJson.has("ChNames")) {
         try {
            JSONArray chArr = summaryJson.getJSONArray("ChNames");
            String[] chNames = new String[chArr.length()];
            for (int i = 0; i < chArr.length(); i++) {
               chNames[i] = chArr.getString(i);
            }
            smb.channelNames(chNames);
         } catch (JSONException ignore) { /* use no-channel metadata */ }
      }
      SummaryMetadata summaryMetadata = smb.build();

      NDTiffProviderAdapter adapter =
            new NDTiffProviderAdapter(storage);
      TiledDataViewerDataProviderAPI provider =
            TiledDataViewerFactory.createDataProvider(
                  studio_.data(), adapter, name, summaryMetadata);

      // Data source delegates display requests directly to the NDTiff storage.
      TiledDataViewerDataSource dataSource =
            new StitchNdtiffDataSource(storage, isRgb, canvasW, canvasH);

      double pixelSizeUm = summaryJson != null ? summaryJson.optDouble("PixelSize_um", 0) : 0;

      TiledDataViewerDataViewerAPI viewer =
            TiledDataViewerFactory.createDataViewer(
                  studio_, dataSource, null, provider,
                  summaryJson != null ? summaryJson : new JSONObject(),
                  pixelSizeUm, isRgb);

      // Set the window title bar text.
      viewer.getTiledDataViewer().setWindowTitle(name);

      // Metadata readers for the status line and the time/Z overlays. Without these the
      // viewer opened right after a stitch shows no elapsed time (it falls back to the
      // time index) even though the timestamps were written correctly -- reopening the
      // same dataset through the Explorer plugin, which installs these, shows them fine.
      viewer.getTiledDataViewer().setReadTimeMetadataFunction(tags -> {
         try {
            if (tags != null && tags.has("ElapsedTime-ms")) {
               return tags.getLong("ElapsedTime-ms");
            }
         } catch (Exception e) {
            // No usable timestamp on this image.
         }
         return 0L;
      });
      viewer.getTiledDataViewer().setReadZMetadataFunction(
            tags -> tags == null ? 0.0 : tags.optDouble("ZPositionUm", 0.0));

      // Initialize the viewer for a loaded (already-written) dataset.
      // This reads getImageKeys() from the data source, registers all channels in the
      // display model (addChannel, scrollbars, contrast panels), and sets up scrollbar
      // extents — replacing the manual newImageArrived loop.
      // Must be called before setDisplaySettings so channels exist when pushRenderSettings
      // calls setActive.
      // Pass empty JSON so DisplaySettings uses its default constructor (preferences-based).
      // The NDTiff summary JSON does not have the "All channel settings" structure that
      // DisplaySettings expects, and passing it causes JSONExceptions for every setting read.
      viewer.getTiledDataViewer().initializeViewerToLoaded(new JSONObject());

      // Seed the initial view size to the full canvas. The data source reports null bounds
      // (to allow free zoom-out), so the viewer cannot derive the initial source-data size
      // from getBounds(); set it explicitly so the first view frames the whole stitch.
      if (canvasW > 0 && canvasH > 0) {
         viewer.getTiledDataViewer().setFullResSourceDataSize(canvasW, canvasH);
      }

      // Apply source display settings after channels have been registered.
      if (displaySettings != null) {
         viewer.setDisplaySettings(displaySettings);
      }

      // Seed histogram computation: pick one representative tile per channel, register
      // each with the provider (creates Inspector panels), then submit them all to the
      // viewer via newTileArrived to trigger ImageStatsRequest computation.
      List<Image> seedImages = new ArrayList<>();
      List<HashMap<String, Object>> seedAxesList = new ArrayList<>();
      Set<Object> seenChannels = new LinkedHashSet<>();
      for (HashMap<String, Object> axes : allAxes) {
         Object ch = axes.get("channel");
         if (!seenChannels.add(ch == null ? "" : ch)) {
            continue; // already seeded this channel
         }
         HashMap<String, Object> channelAxes = new HashMap<>();
         if (ch != null) {
            channelAxes.put("channel", ch);
         }
         try {
            Image img = provider.getDownsampledImageByAxes(axes);
            if (img != null) {
               provider.newImageArrived(img, channelAxes);
               seedImages.add(img);
               seedAxesList.add(channelAxes);
            }
         } catch (Exception e) {
            studio_.logs().logMessage(
                  "Stitch: exception fetching seed image: " + e.getMessage());
         }
      }
      if (!seedImages.isEmpty()) {
         viewer.newTileArrived(seedImages, seedAxesList);
      }

      // Save the view state (zoom/pan) to view_state.json when the viewer window closes, so
      // reopening (e.g. in Explorer) restores the zoom the user left it at. Use a WindowListener
      // rather than the MM DataViewerWillCloseEvent: closing the window goes through the
      // TiledDataViewer's internal GUI close() path, which tears the viewer down but does NOT
      // post DataViewerWillCloseEvent, so an event subscriber never fires.
      // Write to the storage's ACTUAL on-disk directory (the unique subdirectory NDTiff
      // created), not the parent `path` -- that subdir is where Explorer reads view_state.json.
      final String stateDir = storage.getDiskLocation() != null
            ? storage.getDiskLocation() : path;
      if (stateDir != null) {
         final TiledDataViewerAPI tdv = viewer.getTiledDataViewer();
         // Defer so the window exists and is realized before we look it up.
         SwingUtilities.invokeLater(() -> {
            try {
               java.awt.Component canvas = tdv.getCanvasJPanel();
               java.awt.Window window = canvas != null
                     ? SwingUtilities.getWindowAncestor(canvas) : null;
               if (window != null) {
                  window.addWindowListener(new java.awt.event.WindowAdapter() {
                     private boolean saved = false;

                     @Override
                     public void windowClosing(java.awt.event.WindowEvent e) {
                        save();
                     }

                     @Override
                     public void windowClosed(java.awt.event.WindowEvent e) {
                        save();
                     }

                     private void save() {
                        if (saved) {
                           return; // windowClosing and windowClosed can both fire; write once
                        }
                        saved = true;
                        writeViewState(tdv, stateDir);
                     }
                  });
               } else {
                  studio_.logs().logMessage(
                        "Stitch: could not attach view-state save listener (no window yet)");
               }
            } catch (Exception ex) {
               studio_.logs().logError(ex, "Stitch: failed to attach view-state save listener");
            }
         });
      }
   }

   /**
    * Write the current zoom/pan of the viewer to {@code view_state.json} in the dataset
    * directory, in the format the Explorer plugin reads on reopen
    * ({@code magnification}, {@code xView}, {@code yView}). Best-effort.
    */
   private void writeViewState(TiledDataViewerAPI viewer, String dir) {
      try {
         java.awt.geom.Point2D.Double offset = viewer.getViewOffset();
         java.awt.geom.Point2D.Double displaySize = viewer.getDisplayImageSize();
         java.awt.geom.Point2D.Double sourceSize = viewer.getFullResSourceDataSize();
         JSONObject json = new JSONObject();
         json.put("xView", offset.x);
         json.put("yView", offset.y);
         if (displaySize.x > 0 && sourceSize.x > 0) {
            json.put("magnification", displaySize.x / sourceSize.x);
         }
         java.io.File f = new java.io.File(dir, "view_state.json");
         java.nio.file.Files.write(f.toPath(),
               json.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
      } catch (Exception e) {
         studio_.logs().logError(e, "Stitch: could not write view_state.json");
      }
   }

   /**
    * Stitch tiles for a single channel into a canvas without blending.
    *
    * <p>Iterates all axes sets from the adapter and copies each tile's pixels
    * into the correct position on the canvas based on its row/column.</p>
    *
    * @param channelName the channel to stitch, or null for RGB (no channel axis)
    * @param canvasW     output canvas width in pixels (caller must supply the corrected size)
    * @param canvasH     output canvas height in pixels (caller must supply the corrected size)
    * @param correction  int[]{rotation, mirror} from
    *                    {@link ImageTransformUtils#correctionFromAffine}, or null
    * @return Object[]{pixels, bytesPerPixel, numComponents, canvasWidth, canvasHeight}
    *         where pixels is {@code short[]} (16-bit gray), {@code byte[]} (8-bit gray),
    *         or {@code byte[]} (RGB32 BGRA, 4 bytes per pixel)
    */
   private static Object[] stitchTiles(Studio studio,
                                       StitchDataProviderAdapter adapter,
                                       HashMap<String, Object> baseAxes,
                                       String channelName,
                                       int canvasW, int canvasH,
                                       int[] correction,
                                       Map<Point, Point2D.Float> tileOrigins,
                                       boolean is16bit,
                                       boolean isRgb,
                                       IntConsumer progress) {
      short[] canvas16 = null;
      byte[] canvas8 = null;
      byte[] canvasRgb = null;  // BGRA, 4 bytes per pixel

      boolean doMirror = correction != null && correction[1] != 0;
      int rotationDeg = correction != null ? correction[0] : 0;
      boolean needsTransform = correction != null && (doMirror || rotationDeg != 0);
      // Canvas dims are already corrected by the caller
      int corrCanvasW = canvasW;
      int corrCanvasH = canvasH;

      Object targetZ = baseAxes.get("z");
      Object targetT = baseAxes.get(Coords.TIME_POINT);

      // The tiles of this channel / z / time point, in a fixed order.
      List<HashMap<String, Object>> selected = new ArrayList<>();
      for (HashMap<String, Object> axes : adapter.getAxesSet()) {
         // Skip if z or time axis is present AND differs from target
         Object axisZ = axes.get("z");
         if (axisZ != null && targetZ != null && !targetZ.equals(axisZ)) {
            continue;
         }
         Object axisT = axes.get(Coords.TIME_POINT);
         if (axisT != null && targetT != null && !targetT.equals(axisT)) {
            continue;
         }
         // Channel values can be String (named channels) or Integer (stored as index).
         // For RGB (channelName == null) a channel axis must not cause tiles to be dropped.
         if (channelName != null
               && !ChannelUtils.channelValuesMatch(channelName, axes.get("channel"))) {
            continue;
         }
         if (!(axes.get("row") instanceof Integer) || !(axes.get("column") instanceof Integer)) {
            studio.logs().logMessage("Stitch: skipping tile - missing row/col axes=" + axes);
            continue;
         }
         selected.add(axes);
      }
      selected.sort((a, b) -> {
         int byRow = Integer.compare((Integer) a.get("row"), (Integer) b.get("row"));
         return byRow != 0 ? byRow
               : Integer.compare((Integer) a.get("column"), (Integer) b.get("column"));
      });
      final int total = selected.size();

      // Tile dimensions, from the first tile that can be read.
      int tw = 0;
      int th = 0;
      for (HashMap<String, Object> axes : selected) {
         TaggedImage probe = adapter.getImage(axes, 0);
         if (probe == null || probe.pix == null) {
            continue;
         }
         int nPix;
         if (probe.pix instanceof short[]) {
            nPix = ((short[]) probe.pix).length;
         } else if (probe.pix instanceof byte[]) {
            nPix = isRgb ? ((byte[]) probe.pix).length / 4 : ((byte[]) probe.pix).length;
         } else {
            continue;
         }
         int tagW = probe.tags != null ? probe.tags.optInt("Width", 0) : 0;
         if (tagW > 0 && nPix % tagW == 0) {
            tw = tagW;
            th = nPix / tagW;
         } else {
            tw = (int) Math.sqrt(nPix);
            th = tw;
         }
         break;
      }
      // A 90/270 deg rotation swaps the tile's dimensions and the overlap that goes with each.
      final boolean swapTileDims = rotationDeg == 90 || rotationDeg == 270;
      JSONObject summaryMD = adapter.getSummaryMetadata();
      final int overlapX = summaryMD != null ? summaryMD.optInt("GridPixelOverlapX", 0) : 0;
      final int overlapY = summaryMD != null ? summaryMD.optInt("GridPixelOverlapY", 0) : 0;
      final int tilePaintW = swapTileDims ? th : tw;
      final int tilePaintH = swapTileDims ? tw : th;
      // Corrected step accounts for overlap in corrected-tile space
      final int stepX = swapTileDims ? (th - overlapY) : (tw - overlapX);
      final int stepY = swapTileDims ? (tw - overlapX) : (th - overlapY);

      // Where each tile goes: aligned origins when provided, otherwise the nominal grid.
      int[] destXs = new int[total];
      int[] destYs = new int[total];
      for (int i = 0; i < total; i++) {
         int row = (Integer) selected.get(i).get("row");
         int col = (Integer) selected.get(i).get("column");
         Point2D.Float origin =
               tileOrigins != null ? tileOrigins.get(new Point(col, row)) : null;
         destXs[i] = origin != null ? (int) Math.floor(origin.x) : col * stepX;
         destYs[i] = origin != null ? (int) Math.floor(origin.y) : row * stepY;
      }
      // Overlapping pixels are taken from one tile each, independent of drawing order.
      final TileSeams seams = new TileSeams(destXs, destYs, tilePaintW, tilePaintH);
      final int elementsPerPixel = isRgb ? 4 : 1;

      for (int i = 0; i < total && tw > 0; i++) {
         HashMap<String, Object> axes = selected.get(i);
         final int row = (Integer) axes.get("row");
         final int col = (Integer) axes.get("column");
         if (progress != null) {
            progress.accept((i + 1) * 100 / total);
         }

         TaggedImage tile = adapter.getImage(axes, 0);
         if (tile == null || tile.pix == null) {
            studio.logs().logMessage("Stitch: null tile at row=" + row + " col=" + col);
            continue;
         }
         if (!(tile.pix instanceof short[]) && !(tile.pix instanceof byte[])) {
            studio.logs().logMessage("Stitch: skipping tile - unsupported pix type "
                  + tile.pix.getClass().getSimpleName());
            continue;
         }
         if (Array.getLength(tile.pix) != tw * th * elementsPerPixel) {
            studio.logs().logMessage("Stitch: skipping tile at row=" + row + " col=" + col
                  + " - size differs from the other tiles");
            continue;
         }

         // Apply orientation correction to the tile pixels
         Object tilePix = tile.pix;
         if (needsTransform) {
            int bpp = isRgb ? 4 : (is16bit ? 2 : 1);
            tilePix = ImageTransformUtils.transformPixels(
                  tilePix, tw, th, bpp, doMirror, rotationDeg)[0];
         }

         // Allocate canvas on first valid tile
         if (canvas16 == null && canvas8 == null && canvasRgb == null) {
            if (isRgb) {
               canvasRgb = new byte[corrCanvasW * corrCanvasH * 4];
            } else if (is16bit) {
               canvas16 = new short[corrCanvasW * corrCanvasH];
            } else {
               canvas8 = new byte[corrCanvasW * corrCanvasH];
            }
         }
         final Object canvas = canvasRgb != null ? canvasRgb
               : (canvas16 != null ? (Object) canvas16 : canvas8);
         if (canvas.getClass() != tilePix.getClass()) {
            studio.logs().logMessage("Stitch: skipping tile at row=" + row + " col=" + col
                  + " - pixel type differs from the other tiles");
            continue;
         }

         // Clip copy region to canvas bounds, handling negative origins from alignment.
         final int destX = destXs[i];
         final int destY = destYs[i];
         int srcX0 = Math.max(0, -destX);
         int srcY0 = Math.max(0, -destY);
         int dstX0 = Math.max(0, destX);
         int dstY0 = Math.max(0, destY);
         int copyW = Math.min(tilePaintW - srcX0, corrCanvasW - dstX0);
         int copyH = Math.min(tilePaintH - srcY0, corrCanvasH - dstY0);
         for (int ty = 0; ty < copyH; ty++) {
            int py = dstY0 + ty;
            int tx = 0;
            while (tx < copyW) {
               if (!seams.owns(i, dstX0 + tx, py)) {
                  tx++;
                  continue;
               }
               int runStart = tx;
               while (tx < copyW && seams.owns(i, dstX0 + tx, py)) {
                  tx++;
               }
               int srcOff = (srcY0 + ty) * tilePaintW + srcX0 + runStart;
               int dstOff = py * corrCanvasW + dstX0 + runStart;
               System.arraycopy(tilePix, srcOff * elementsPerPixel, canvas,
                     dstOff * elementsPerPixel, (tx - runStart) * elementsPerPixel);
            }
         }

         studio.logs().logDebugMessage("Stitch: tile row=" + row + " col=" + col
               + " destX=" + destX + " destY=" + destY);
      }

      if (canvas16 != null) {
         return new Object[]{canvas16, 2, 1, corrCanvasW, corrCanvasH};
      } else if (canvas8 != null) {
         return new Object[]{canvas8, 1, 1, corrCanvasW, corrCanvasH};
      } else if (canvasRgb != null) {
         return new Object[]{canvasRgb, 4, 3, corrCanvasW, corrCanvasH};
      } else {
         // No matching tiles found — return a blank canvas matching the expected pixel type
         if (isRgb) {
            return new Object[]{new byte[corrCanvasW * corrCanvasH * 4], 4, 3,
                  corrCanvasW, corrCanvasH};
         } else if (is16bit) {
            return new Object[]{new short[corrCanvasW * corrCanvasH], 2, 1,
                  corrCanvasW, corrCanvasH};
         } else {
            return new Object[]{new byte[corrCanvasW * corrCanvasH], 1, 1,
                  corrCanvasW, corrCanvasH};
         }
      }
   }

   // -------------------------------------------------------------------------
   // Utilities
   // -------------------------------------------------------------------------

   /**
    * Convert an ARGB {@code int[]} (as returned by {@link BufferedImage#getRGB})
    * to a BGRA {@code byte[]} (as expected by Micro-Manager RGB32 images).
    */
   private static byte[] argbToBgra(int[] argb) {
      byte[] bgra = new byte[argb.length * 4];
      for (int i = 0; i < argb.length; i++) {
         int pixel = argb[i];
         bgra[i * 4]     = (byte) (pixel & 0xFF);          // B
         bgra[i * 4 + 1] = (byte) ((pixel >> 8) & 0xFF);   // G
         bgra[i * 4 + 2] = (byte) ((pixel >> 16) & 0xFF);  // R
         bgra[i * 4 + 3] = 0;                               // A (unused)
      }
      return bgra;
   }

   /**
    * Build a template Metadata from the first available image at the given z slice.
    *
    * <p>Copies instrument-level fields (camera, binning, bitDepth, exposureMs,
    * pixelSizeUm, pixelSizeAffine, pixelAspect, roi, scopeData, userData) from a
    * representative source image. Position-specific fields (xPositionUm, yPositionUm,
    * positionName, imageNumber, elapsedTimeMs, receivedTime, fileName) are left unset
    * because they are meaningless for a stitched output.</p>
    *
    * <p>Returns a blank builder if no source image is found.</p>
    */
   private Metadata.Builder probeTemplateMetadata(DataProvider dataProvider, int z) {
      try {
         for (Coords coords : dataProvider.getUnorderedImageCoords()) {
            // Match selected z if the dataset has a z axis; otherwise take the first image
            if (coords.hasAxis(Coords.Z_SLICE) && coords.getIndex(Coords.Z_SLICE) != z) {
               continue;
            }
            Image img = dataProvider.getImage(coords);
            if (img == null) {
               continue;
            }
            Metadata src = img.getMetadata();
            if (src == null) {
               continue;
            }
            // Start from a copy, then clear position-specific fields
            return src.copyBuilderWithNewUUID()
                  .xPositionUm(null)
                  .yPositionUm(null)
                  .positionName(null)
                  .imageNumber(null)
                  .elapsedTimeMs(null)
                  .receivedTime(null)
                  .fileName(null);
         }
      } catch (Exception e) {
         // Fall through to blank builder
      }
      return studio_.data().metadataBuilder();
   }

   /**
    * Scan the DataProvider for the first image that carries a pixel size affine transform.
    *
    * @return the first non-null AffineTransform found, or null if none exists
    */
   private static double probePixelSizeUm(DataProvider dataProvider) {
      try {
         for (Coords coords : dataProvider.getUnorderedImageCoords()) {
            Image img = dataProvider.getImage(coords);
            if (img == null) {
               continue;
            }
            Metadata meta = img.getMetadata();
            if (meta == null) {
               continue;
            }
            Double px = meta.getPixelSizeUm();
            if (px != null && px > 0) {
               return px;
            }
            // Fallback: derive pixel size from the affine transform diagonal.
            AffineTransform af = meta.getPixelSizeAffine();
            if (af != null) {
               double colX = Math.sqrt(af.getScaleX() * af.getScaleX()
                     + af.getShearY() * af.getShearY());
               double colY = Math.sqrt(af.getShearX() * af.getShearX()
                     + af.getScaleY() * af.getScaleY());
               double scale = (colX + colY) / 2.0;
               if (scale > 0) {
                  return scale;
               }
            }
         }
      } catch (Exception e) {
         // ignore
      }
      return 0.0;
   }

   /**
    * Bundles the resolved orientation: the per-tile pixel operator (threaded through
    * the pixel paths as the {@code correction} int[]) and the affine-driven placement
    * model for the adapter. Either field may be null when not applicable.
    */
   private static final class ResolvedOrientation {
      final int[] pixelOp;                                   // {rotation, mirror} or null
      final StitchDataProviderAdapter.OrientationModel model; // placement model or null
      final AffineTransform affine;                           // the pixelSizeAffine used
      final int[] placementOp;                                // {rotation, mirror} behind model

      ResolvedOrientation(int[] pixelOp,
                          StitchDataProviderAdapter.OrientationModel model,
                          AffineTransform affine, int[] placementOp) {
         this.pixelOp = pixelOp;
         this.model = model;
         this.affine = affine;
         this.placementOp = placementOp;
      }
   }

   /**
    * Tells the user, without blocking, that alignment found the tiles consistently offset
    * from their stage positions, and suggests a corrected pixel-size affine when one is known.
    *
    * @param stepCorrection {@link TileAligner#getLastStepCorrection()}, or null for no warning
    * @param pairCounts     {@link TileAligner#getLastStepPairCounts()}, or null if unknown
    * @param affine         the pixelSizeAffine that placed the tiles, or null
    * @param placementOp    {rotation, mirror} orientation used for placement, or null
    */
   private void showCalibrationWarning(Window owner, double[] stepCorrection, int[] pairCounts,
                                       AffineTransform affine, int[] placementOp) {
      if (stepCorrection == null || !settings_.getBoolean(PREF_WARN_CALIBRATION, true)) {
         return;
      }
      final double[] c = stepCorrection;
      StringBuilder msg = new StringBuilder();
      msg.append("Neighbouring tiles are consistently offset from where their stage positions"
            + "\nand the pixel size calibration put them:\n\n");
      msg.append(String.format("   one tile to the right:  %+.2f%% distance, %+.2f deg%n",
            100.0 * (Math.hypot(c[0], c[2]) - 1.0), Math.toDegrees(Math.atan2(c[2], c[0]))));
      msg.append(String.format("   one tile down:          %+.2f%% distance, %+.2f deg%n%n",
            100.0 * (Math.hypot(c[1], c[3]) - 1.0), Math.toDegrees(Math.atan2(-c[1], c[3]))));
      if (pairCounts != null) {
         msg.append(String.format("Measured on %d horizontal and %d vertical tile pairs.%n%n",
               pairCounts[0], pairCounts[1]));
      }
      msg.append("Alignment corrected for this, so the stitched image is not affected.\n"
            + "The pixel size calibration for this optical path is probably slightly off.\n");
      if (affine != null && placementOp != null) {
         // Canvas steps are M = O * A^-1 times stage steps; measured ones are C * M.
         // So the affine that explains them is A' = A * O^-1 * C^-1 * O.
         AffineTransform o = ImageTransformUtils.orientationAffine(
               placementOp[0], placementOp[1] != 0);
         AffineTransform suggested = new AffineTransform(
               affine.getScaleX(), affine.getShearY(), affine.getShearX(), affine.getScaleY(),
               0, 0);
         try {
            suggested.concatenate(o.createInverse());
            suggested.concatenate(new AffineTransform(c[0], c[2], c[1], c[3], 0, 0)
                  .createInverse());
            suggested.concatenate(o);
            msg.append(String.format("%nThis affine transform would fit the data"
                  + " (Devices > Pixel Size Calibration):%n%n"
                  + "   suggested:  %10.6f  %10.6f%n               %10.6f  %10.6f%n%n"
                  + "   current:    %10.6f  %10.6f%n               %10.6f  %10.6f%n",
                  suggested.getScaleX(), suggested.getShearX(),
                  suggested.getShearY(), suggested.getScaleY(),
                  affine.getScaleX(), affine.getShearX(),
                  affine.getShearY(), affine.getScaleY()));
         } catch (NoninvertibleTransformException ex) {
            studio_.logs().logError(ex, "Stitch: could not derive a suggested affine");
         }
      } else {
         msg.append("If the camera is rotated relative to the stage, enabling"
               + "\n\"Correct camera orientation\" may help.\n");
      }
      final String text = msg.toString();
      studio_.logs().logMessage("Stitch: " + text);
      SwingUtilities.invokeLater(() -> {
         JTextArea area = new JTextArea(text);
         area.setEditable(false);
         area.setOpaque(false);
         area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, area.getFont().getSize()));
         JCheckBox dontShow = new JCheckBox("Do not show this again");
         dontShow.addActionListener(e -> {
            settings_.putBoolean(PREF_WARN_CALIBRATION, !dontShow.isSelected());
            warnCalibrationCheck_.setSelected(!dontShow.isSelected());
         });
         JOptionPane pane = new JOptionPane(new Object[] {area, dontShow},
               JOptionPane.WARNING_MESSAGE);
         JDialog dialog = pane.createDialog(owner, "Stitch: check pixel size calibration");
         dialog.setModal(false);
         dialog.setVisible(true);
      });
   }

   /**
    * Resolves the orientation correction for the "Correct camera orientation" path.
    *
    * <p>Derives a single orientation operator {@code O} from the pixelSizeAffine, folds
    * in any Image Flipper transform already applied in-acquisition (so it is not applied
    * twice), and builds the stage-to-canvas placement matrix {@code M}. The same affine is
    * the sole authority for both pixel orientation and tile placement, so they cannot
    * diverge.</p>
    *
    * @return resolved operators, or null if no usable affine is present
    */
   private ResolvedOrientation resolveOrientation(DataProvider dataProvider) {
      AffineTransform affine = probeAffineTransform(dataProvider);
      int[] o = ImageTransformUtils.correctionFromAffine(affine);
      if (o == null) {
         SwingUtilities.invokeLater(() -> studio_.logs().showMessage(
               "No pixel size affine transform found in image metadata. "
               + "Orientation correction will be skipped.", StitchFrame.this));
         return null;
      }

      // placementOp drives M; pixelOp is what we actually apply to the stored pixels.
      int[] placementOp = o;
      int[] pixelOp = o;

      // Fold in the Image Flipper: when the Flipper already transformed the pixels in
      // acquisition (flipperOp), the per-tile correction must be reduced so it is not
      // applied twice: pixelOp = O after flipperOp^-1. Placement still uses the full O,
      // because the stored stage coordinates are raw (pre-flipper).
      int[] flipperOp = probeImageFlipper(dataProvider);
      if (flipperOp != null) {
         int[] flipInv = ImageTransformUtils.invertCorrection(flipperOp[0], flipperOp[1]);
         pixelOp = ImageTransformUtils.composeCorrection(
               o[0], o[1], flipInv[0], flipInv[1]);
      }

      // The pixelSizeAffine is the sole authority for tile placement magnitude on this path:
      // M = O * A^-1 maps stage microns to canvas pixels with scale 1/affineScale. If the
      // affine is miscalibrated so its scale disagrees with the true pixel size
      // (getPixelSizeUm()), placement is wrong by that ratio -- e.g. the demo camera's
      // uncalibrated identity affine [1,0,0,1] claims 1 um/px while the real size is
      // ~0.25 um/px, so tiles pile up 4x too close ("Picasso"). We do NOT silently rescale
      // around bad calibration (that would mask a real setup error and discard genuine
      // anisotropy/rotation in a correct affine). Instead, refuse orientation correction and
      // tell the user to recalibrate. Tolerance is generous (25%) so ordinary rounding or
      // mild anisotropy does not trip it.
      double realPixelSizeUm = probePixelSizeUm(dataProvider);
      double affineScaleUm = affineScale(affine);
      if (realPixelSizeUm > 0 && affineScaleUm > 0) {
         double ratio = affineScaleUm / realPixelSizeUm;
         if (ratio < 0.75 || ratio > 1.25) {
            SwingUtilities.invokeLater(() -> studio_.logs().showMessage(String.format(
                  "Orientation correction was skipped: the pixel-size affine transform%n"
                  + "is not calibrated for this optical path.%n%n"
                  + "Its scale (%.4f um/pixel) disagrees with the image pixel size%n"
                  + "(%.4f um/pixel).%n%n"
                  + "Recalibrate the pixel-size affine (Devices > Pixel Size Calibration),%n"
                  + "or stitch without \"Correct camera orientation\".",
                  affineScaleUm, realPixelSizeUm), StitchFrame.this));
            return null;
         }
      }

      double[] m = ImageTransformUtils.stageToCanvasMatrix(
            affine, placementOp[0], placementOp[1] != 0);
      StitchDataProviderAdapter.OrientationModel model = null;
      if (m != null) {
         double[] ref = probeReferenceStageXY(dataProvider);
         model = new StitchDataProviderAdapter.OrientationModel(m, ref[0], ref[1]);
      }

      // A pixelOp that collapses to identity means "no per-tile pixel transform".
      int[] effectivePixelOp =
            (pixelOp[0] == 0 && pixelOp[1] == 0) ? null : pixelOp;
      return new ResolvedOrientation(effectivePixelOp, model, affine, placementOp);
   }

   /**
    * Reads the Image Flipper operator from the first image's user data, or null if the
    * Flipper was not in the pipeline (or its transform was the identity). The tag values
    * are written by {@code FlipperProcessor} (mirror, then rotate clockwise).
    */
   private static int[] probeImageFlipper(DataProvider dataProvider) {
      try {
         for (Coords coords : dataProvider.getUnorderedImageCoords()) {
            Image img = dataProvider.getImage(coords);
            if (img == null || img.getMetadata() == null) {
               continue;
            }
            org.micromanager.PropertyMap userData = img.getMetadata().getUserData();
            if (userData == null) {
               return null;
            }
            if (userData.containsInteger("ImageFlipper-Rotation")
                  && userData.containsString("ImageFlipper-Mirror")) {
               int rot = userData.getInteger("ImageFlipper-Rotation", 0);
               String mir = userData.getString("ImageFlipper-Mirror", "Off");
               return ImageTransformUtils.flipperFromUserData(rot, mir);
            }
            return null;
         }
      } catch (Exception e) {
         // Ignore - treat as no Flipper.
      }
      return null;
   }

   /** Returns a reference stage (X,Y) for placement deltas, or {0,0} if unavailable. */
   private static double[] probeReferenceStageXY(DataProvider dataProvider) {
      try {
         for (Coords coords : dataProvider.getUnorderedImageCoords()) {
            Image img = dataProvider.getImage(coords);
            if (img == null || img.getMetadata() == null) {
               continue;
            }
            Double x = img.getMetadata().getXPositionUm();
            Double y = img.getMetadata().getYPositionUm();
            if (x != null && y != null) {
               return new double[]{x, y};
            }
         }
      } catch (Exception e) {
         // Ignore - fall through to origin.
      }
      return new double[]{0.0, 0.0};
   }

   /**
    * Returns the scale (microns per pixel) encoded in the affine's 2x2 linear part,
    * as the average of its two column norms. Matches the fallback used by
    * {@link #probePixelSizeUm}. Returns 0 for a null or degenerate affine.
    */
   private static double affineScale(AffineTransform affine) {
      if (affine == null) {
         return 0;
      }
      double colX = Math.sqrt(affine.getScaleX() * affine.getScaleX()
            + affine.getShearY() * affine.getShearY());
      double colY = Math.sqrt(affine.getShearX() * affine.getShearX()
            + affine.getScaleY() * affine.getScaleY());
      return (colX + colY) / 2.0;
   }

   private static AffineTransform probeAffineTransform(DataProvider dataProvider) {
      try {
         for (Coords coords : dataProvider.getUnorderedImageCoords()) {
            Image img = dataProvider.getImage(coords);
            if (img == null) {
               continue;
            }
            Metadata meta = img.getMetadata();
            if (meta == null) {
               continue;
            }
            AffineTransform affine = meta.getPixelSizeAffine();
            if (affine != null) {
               return affine;
            }
         }
      } catch (Exception e) {
         // Ignore — return null
      }
      return null;
   }

   private static List<String> getChannelNames(SummaryMetadata summary) {
      if (summary == null) {
         return new ArrayList<>();
      }
      List<String> names = summary.getChannelNameList();
      return names != null ? names : new ArrayList<>();
   }


   // -------------------------------------------------------------------------
   // TiledDataViewerDataSource implementation for the NDTiff export path
   // -------------------------------------------------------------------------

   /**
    * TiledDataViewerDataSource for the canvas-tiled NDTiff export path.
    * Tiles are laid out on a uniform zero-overlap grid; NDTiffStorage handles
    * all compositing and pyramid generation internally.
    */
   private static class StitchNdtiffDataSource
         implements TiledDataViewerDataSource {

      private final MultiresNDTiffAPI storage_;
      private final boolean rgb_;
      private volatile Set<HashMap<String, Object>> imageKeysCache_ = null;
      private final int canvasW_;
      private final int canvasH_;

      StitchNdtiffDataSource(
            MultiresNDTiffAPI storage, boolean rgb,
            int canvasW, int canvasH) {
         storage_ = storage;
         rgb_ = rgb;
         canvasW_ = canvasW;
         canvasH_ = canvasH;
      }

      @Override
      public boolean isFinished() {
         return storage_.isFinished();
      }

      @Override
      public int[] getBounds() {
         // Return null (unbounded) so the viewer does not clamp zoom-out to "the whole
         // canvas fits the window" -- this matches the Explorer plugin's free zoom-out.
         // The initial view size is seeded explicitly via setFullResSourceDataSize() in
         // openInTiledDataViewer(), since with null bounds the viewer can't derive it here.
         return null;
      }

      @Override
      public mmcorej.TaggedImage getImageForDisplay(
            HashMap<String, Object> axes,
            int resolutionindex,
            double xOffset, double yOffset,
            int imageWidth, int imageHeight) {
         // Fill any missing non-spatial axes from the first stored entry so that
         // single-plane datasets (no z/channel scrollbar) still work.
         // NDTiffStorage handles grid-based tile placement internally.
         HashMap<String, Object> fullAxes = new HashMap<>(axes);
         Set<HashMap<String, Object>> stored = storage_.getAxesSet();
         if (!stored.isEmpty()) {
            HashMap<String, Object> sample = stored.iterator().next();
            for (Map.Entry<String, Object> e : sample.entrySet()) {
               String key = e.getKey();
               if (!key.equals(TiledDataProviderAPI.ROW_AXIS)
                     && !key.equals(TiledDataProviderAPI.COL_AXIS)
                     && !fullAxes.containsKey(key)) {
                  fullAxes.put(key, e.getValue());
               }
            }
         }
         return storage_.getDisplayImage(fullAxes, resolutionindex,
               (int) xOffset, (int) yOffset, imageWidth, imageHeight);
      }

      @Override
      public Set<HashMap<String, Object>> getImageKeys() {
         Set<HashMap<String, Object>> cached = imageKeysCache_;
         if (cached != null) {
            return cached;
         }
         // Strip row/col — the viewer treats each unique non-spatial axes combo
         // as a single logical plane; NDTiffStorage handles tiled compositing internally.
         Set<HashMap<String, Object>> result = new HashSet<>();
         for (HashMap<String, Object> axes : storage_.getAxesSet()) {
            HashMap<String, Object> copy = new HashMap<>(axes);
            copy.remove(TiledDataProviderAPI.ROW_AXIS);
            copy.remove(TiledDataProviderAPI.COL_AXIS);
            result.add(copy);
         }
         imageKeysCache_ = result;
         return result;
      }

      @Override
      public int getMaxResolutionIndex() {
         return storage_.getNumResLevels() - 1;
      }

      @Override
      public void increaseMaxResolutionLevel(int newMaxResolutionLevel) {
         storage_.increaseMaxResolutionLevel(newMaxResolutionLevel);
      }

      @Override
      public String getDiskLocation() {
         return storage_.getDiskLocation();
      }

      @Override
      public void close() {
         try {
            storage_.close();
         } catch (Exception ignore) {
            // In-flight reads may fail during async teardown; file handles are released regardless.
         }
      }

      @Override
      public int getImageBitDepth(HashMap<String, Object> axesPositions) {
         JSONObject meta = storage_.getSummaryMetadata();
         return meta != null ? meta.optInt("BitDepth", 16) : 16;
      }
   }
}
