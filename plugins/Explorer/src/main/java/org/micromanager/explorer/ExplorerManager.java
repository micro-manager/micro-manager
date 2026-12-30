package org.micromanager.explorer;

import com.google.common.eventbus.Subscribe;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dialog;
import java.awt.GraphicsEnvironment;
import java.awt.Point;
import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Ellipse2D;
import java.awt.geom.NoninvertibleTransformException;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.DecimalFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.swing.BorderFactory;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.WindowConstants;
import mmcorej.DeviceType;
import mmcorej.StrVector;
import mmcorej.org.json.JSONArray;
import mmcorej.org.json.JSONObject;
import org.micromanager.AutofocusPlugin;
import org.micromanager.MultiStagePosition;
import org.micromanager.PositionList;
import org.micromanager.PropertyMap;
import org.micromanager.StagePosition;
import org.micromanager.Studio;
import org.micromanager.acqj.api.AcquisitionAPI;
import org.micromanager.acqj.main.AcqEngMetadata;
import org.micromanager.acquisition.SequenceSettings;
import org.micromanager.data.Coords;
import org.micromanager.data.Datastore;
import org.micromanager.data.Image;
import org.micromanager.data.Metadata;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.data.internal.DefaultMetadata;
import org.micromanager.data.internal.DefaultSummaryMetadata;
import org.micromanager.display.ChannelDisplaySettings;
import org.micromanager.display.DisplaySettings;
import org.micromanager.display.DisplaySettingsChangedEvent;
import org.micromanager.display.internal.DefaultDisplaySettings;
import org.micromanager.display.internal.RememberedDisplaySettings;
import org.micromanager.events.NewPositionListEvent;
import org.micromanager.events.PixelSizeAffineChangedEvent;
import org.micromanager.events.PixelSizeChangedEvent;
import org.micromanager.events.ShutdownCommencingEvent;
import org.micromanager.imageprocessing.ImageTransformUtils;
import org.micromanager.internal.positionlist.utils.ZGenerator;
import org.micromanager.internal.propertymap.NonPropertyMapJSONFormats;
import org.micromanager.internal.utils.AffineUtils;
import org.micromanager.internal.utils.ColorPalettes;
import org.micromanager.internal.utils.FileDialogs;
import org.micromanager.internal.utils.imageanalysis.ImageUtils;
import org.micromanager.ndtiffstorage.EssentialImageMetadata;
import org.micromanager.ndtiffstorage.MultiresNDTiffAPI;
import org.micromanager.ndtiffstorage.NDTiffStorage;
import org.micromanager.propertymap.MutablePropertyMapView;
import org.micromanager.tileddataprovider.DatasetPathUtils;
import org.micromanager.tileddataprovider.NDTiffProviderAdapter;
import org.micromanager.tileddataprovider.OMEBigTiffMultiresStorage;
import org.micromanager.tileddataprovider.OMEBigTiffTiledStorage;
import org.micromanager.tileddataprovider.OMEZarrMultiresStorage;
import org.micromanager.tileddataviewer.TiledDataViewerAPI;
import org.micromanager.tileddataviewer.TiledDataViewerAcqInterface;
import org.micromanager.tileddataviewer.TiledDataViewerDataProviderAPI;
import org.micromanager.tileddataviewer.TiledDataViewerDataViewerAPI;
import org.micromanager.tileddataviewer.TiledDataViewerFactory;

/**
 * Manages the Explorer session.
 * Coordinates between the GUI, NDViewer, storage, and acquisition.
 *
 * <p>Key difference from DeskewExploreManager: images pass through the user's active
 * MM application pipeline (applied automatically by runAcquisitionWithSettings) instead
 * of a deskew/projection step. The plugin itself uses a PassThroughProcessor so it does
 * not add a second processing step.
 *
 * <p>Two separate size concepts are tracked:
 * <ul>
 *   <li>{@code stageTileWidthUm_}/{@code stageTileHeightUm_} - physical stage step in microns
 *       (camera FOV x pixel size, fixed for the session).</li>
 *   <li>{@code tileWidth_}/{@code tileHeight_} (pixels) - display/storage tile size derived
 *       from the pipeline-processed image; set after the first tile is acquired.</li>
 * </ul>
 */
public class ExplorerManager {

   private static final int SAVING_QUEUE_SIZE = 30;
   private static final String MM_DISPLAY_SETTINGS_FILE = "mm_display_settings.json";
   // Profile key of the viewer-wide display settings (autostretch etc.) of live sessions.
   private static final String EXPLORER_DISPLAY_SETTINGS_KEY = "ExplorerDisplaySettings";
   private static final String VIEW_STATE_FILE = "view_state.json";
   private static final java.time.format.DateTimeFormatter RECEIVED_TIME_FORMAT =
         java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS Z")
               .withZone(java.time.ZoneId.systemDefault());

   // Most recently started/opened session, for callers with no ExplorerFrame reference.
   // Cleared when that session stops.
   private static volatile ExplorerManager activeInstance_;

   private final Studio studio_;
   private final ExplorerFrame frame_;

   private TiledDataViewerAPI viewer_;
   private TiledDataViewerDataViewerAPI mm2Viewer_;
   private TiledDataViewerDataProviderAPI mm2DataProvider_;
   private MultiresNDTiffAPI storage_;
   private ExplorerDataSource dataSource_;
   private ExecutorService displayExecutor_;
   private ExecutorService acquisitionExecutor_;
   private ScheduledExecutorService stagePollingExecutor_;

   // Tracks which per-image metadata warnings have already been logged (once per session)
   private final Set<String> loggedMetadataWarnings_ = new HashSet<>();

   // Display tile dimensions (from pipeline output; set after first tile)
   private int tileWidth_ = -1;
   private int tileHeight_ = -1;
   // Pixel container size in bits (8 or 16 -- byte[] vs short[]); used by the storage backends
   // and the PixelType/BytesPerPixel tags, which must match the real array type.
   private int bitDepth_ = 16;
   // Camera-reported significant bits, which can be narrower than the container (BitDepth=8 on
   // a 16-bit PixelType). Used for the per-image "BitDepth" tag and the Inspector's range.
   private int significantBitDepth_ = 16;

   // Stage step size in microns (camera FOV; fixed for session)
   private double stageTileWidthUm_ = 0;
   private double stageTileHeightUm_ = 0;
   // Camera pixel dimensions used for initial tile-grid estimate
   private int cameraWidth_ = 512;
   private int cameraHeight_ = 512;

   // State tracking
   private volatile boolean exploring_ = false;
   private volatile boolean viewerClosing_ = false;
   private volatile boolean shutdownInProgress_ = false;
   private boolean loadedData_ = false;
   private volatile boolean keepTempDataOnClose_ = false;
   private DisplaySettings pendingMMDisplaySettings_ = null;
   private final DisplaySettingsRecorder displaySettingsRecorder_ = new DisplaySettingsRecorder();
   private JSONObject pendingViewState_ = null;
   private String storageDir_;
   private String acqName_;
   // Absolute path of the actual dataset directory (e.g. <base>/Explorer_<ts>.ome.zarr). This is
   // what is kept, moved, or deleted - storageDir_ is only its (possibly shared) parent.
   private String datasetDir_;

   private double initialStageX_ = 0;
   private double initialStageY_ = 0;
   private double pixelSizeUm_ = 1.0;
   // Affine: camera-pixel delta -> stage-micron delta. Null = use scalar fallback.
   private volatile AffineTransform pixelSizeAffine_ = null;
   // Pre-computed inverse: stage-micron delta -> camera-pixel delta.
   private volatile AffineTransform pixelSizeAffineInverse_ = null;
   // Session-start affine and its inverse, kept fixed so position calculations stay in
   // the tile-grid coordinate system even after a pixel-size change.
   private volatile AffineTransform initialPixelSizeAffine_ = null;
   private volatile AffineTransform initialPixelSizeAffineInverse_ = null;
   private double overlapPercentage_ = 10.0;
   private volatile boolean acquisitionInterrupted_ = false;
   // Longest wait for an interrupted tile acquisition to end before its dataset is closed.
   private static final long ACQUISITION_STOP_TIMEOUT_S = 30;
   private static final long DISPLAY_STOP_TIMEOUT_S = 5;
   private static final long TILE_ABANDON_TIMEOUT_MS = 5000;
   private static final long VIEWER_STOP_TIMEOUT_MS = 5000;
   private static final long ENGINE_IDLE_TIMEOUT_MS = 10000;
   private static final long ENGINE_SETTLE_MS = 250;
   // A cleanup shorter than this at MM shutdown shows no "closing" notice.
   private static final long SHUTDOWN_NOTICE_DELAY_MS = 400;
   private static final int OPENING_NOTICE_DELAY_MS = 400;
   // Outlives viewer_ (which is cleared early in a close) so the cleanup can wait for it.
   private volatile TiledDataViewerAPI closingViewer_ = null;
   // An extra window on an existing dataset; the Explorer window's state is not its to set.
   private final boolean viewerOnly_;
   // True while the acquisition thread is inside the engine's blocking acquisition call.
   private volatile boolean tileAcquisitionRunning_ = false;
   // Acquisition executor of the session closed last; its final task may still be running.
   private volatile ExecutorService closingAcquisition_ = null;
   private volatile AtomicInteger pendingBatches_ = new AtomicInteger(0);
   // True when pixel size or image dimensions differ from session initial values.
   // Blocks new tile acquisition until settings return to initial values.
   private volatile boolean settingsMismatch_ = false;
   // Active mismatch alert; dismissed when settings return to initial values.
   private org.micromanager.alerts.Alert mismatchAlert_ = null;
   // Initial values recorded at session start (for mismatch detection).
   private double initialPixelSizeUm_ = 1.0;
   private int initialCameraWidth_ = 512;
   private int initialCameraHeight_ = 512;
   private boolean isRGB_ = false;

   // Z-axis decision locked at session start. The MDA slice settings can be toggled
   // mid-session, but the dataset's axes shape must stay consistent: TiledDataViewer
   // treats "z axis absent" as different from "z axis present at index 0", so mixing
   // tiles with and without a "z" axis makes earlier tiles disappear. We therefore
   // decide once, at session start, whether every tile in this session carries a
   // z axis, and reuse that decision for all tiles regardless of later MDA edits.
   private boolean sessionUseSlices_ = false;
   private boolean sessionIsZStack_ = false;
   // Slice positions captured at session start, applied to every tile acquisition so the
   // z-axis shape is independent of later MDA slice edits. Empty when not using slices.
   private java.util.ArrayList<Double> sessionSlices_ = new java.util.ArrayList<>();
   // Set to true after the first time we notify the user that MDA slice settings were
   // overridden; prevents showing the same dialog on every subsequent tile.
   private volatile boolean mdaSliceOverrideWarningShown_ = false;
   // Set after the first failure dialog for this session; prevents one dialog per failed tile.
   private volatile boolean storeImageErrorShown_ = false;
   private volatile boolean tileAcquisitionErrorShown_ = false;
   // When true, the MDA z-stack and channel settings are ignored for this session and every
   // tile is acquired with the microscope's current focus position and channel preset. Chosen
   // in ExplorerFrame and locked at session start, along with the z-axis decision above.
   private boolean sessionUseCurrentSettings_ = false;

   // Vessel outline: type selected in ExplorerFrame, anchor set at runtime.
   // Vessel axes are assumed parallel to stage X/Y (standard setup).
   private VesselType vesselType_ = VesselType.NONE;
   private VesselType.AnchorType vesselAnchorType_ = null;
   // For simple vessels: stage position of the named anchor point.
   // For multi-well plates: stage position of the plate top-left corner.
   private double vesselAnchorStageX_ = 0;
   private double vesselAnchorStageY_ = 0;
   private int vesselAnchorWellRow_ = 0;
   private int vesselAnchorWellCol_ = 0;
   private boolean vesselUsedHcsCal_ = false;
   // True when anchor is set but stageToPixel() was not ready; retry after first tile.
   private boolean vesselOutlinePending_ = false;

   // Whether the Stage Position List is outlined on the canvas (ExplorerFrame checkbox).
   private volatile boolean showPositionList_ = true;

   // Create-Positions: number of regions already committed this session (for "Reg<n>" labels).
   private int regionCounter_ = 0;

   // Refine-Z state. Reference points (stage XY + measured Z per checked Z stage), the chosen
   // interpolation method, and the pending manual tile. Read on the EDT; the automatic collection
   // runs on a SwingWorker. Guarded where shared.
   private final java.util.List<RefineZPoint> refineZPoints_ = new java.util.ArrayList<>();
   private ZGenerator.Type refineZMethod_ = ZGenerator.Type.SHEPINTERPOLATE;
   private RefineZWorker refineZWorker_ = null;
   private static final int REFINE_Z_THUMB_PX = 256;
   // The Refine Z window while it is open (status/running route here), else null.
   private RefineZFrame refineZFrame_ = null;
   private RefineZMapFrame refineZMapFrame_ = null;
   // Last successful position preview (EDT only); lets the Z map redraw without hardware.
   private PositionGridResult positionPreview_ = null;

   // Orientation operators (mirror, then rotate CW; see ImageTransformUtils).
   // sessionCorrection*: applied by Explorer to every incoming (post-pipeline) image.
   // Written on the acquisition thread (first tile), read on the EDT: hence volatile.
   private volatile int sessionCorrectionRotation_ = 0;    // 0/90/180/270
   private volatile boolean sessionCorrectionMirror_ = false; // horizontal mirror
   // placement*: total camera -> canvas orientation (Image Flipper plus sessionCorrection).
   private volatile int placementRotation_ = 0;
   private volatile boolean placementMirror_ = false;
   private boolean flipperInPipeline_ = false;    // Image Flipper metadata seen this session
   // Raw core affines (camera pixel -> stage); the canvas affines are derived from these.
   private volatile AffineTransform rawPixelSizeAffine_ = null;
   private volatile AffineTransform rawInitialPixelSizeAffine_ = null;

   public ExplorerManager(Studio studio, ExplorerFrame frame) {
      this(studio, frame, false);
   }

   /**
    * Creates a manager for the Explorer window, or one that only shows an existing dataset.
    *
    * @param viewerOnly true for an additional window opened with openExplore(): it leaves
    *                   the Explorer window's controls alone and cannot start a session
    */
   ExplorerManager(Studio studio, ExplorerFrame frame, boolean viewerOnly) {
      studio_ = studio;
      frame_ = frame;
      viewerOnly_ = viewerOnly;
   }

   /** Returns whether tiles are being acquired (or queued to be) in this session. */
   boolean isAcquiring() {
      return exploring_ && pendingBatches_.get() > 0;
   }

   /** Most recently started/opened Explorer session, or null if none is active. */
   public static ExplorerManager getActiveInstance() {
      return activeInstance_;
   }

   /** Absolute path of the current session's dataset on disk, or null if none is active. */
   public String getDatasetPath() {
      return exploring_ ? dataLocationForMessages() : null;
   }

   /**
    * Starts the explore session.
    */
   public void startExplore() {
      if (viewerOnly_) {
         throw new IllegalStateException("This Explorer window only shows an existing dataset");
      }
      if (exploring_) {
         studio_.logs().showMessage("Explorer session already running.");
         return;
      }
      if (previousSessionStillClosing()) {
         return;
      }

      try {
         exploring_ = true;
         viewerClosing_ = false;
         resetSessionState();

         displayExecutor_ = Executors.newSingleThreadExecutor(r ->
                 new Thread(r, "Explorer viewer communication"));
         acquisitionExecutor_ = Executors.newSingleThreadExecutor(r ->
                 new Thread(r, "Explorer acquisition"));
         stagePollingExecutor_ = Executors.newSingleThreadScheduledExecutor(r ->
                 new Thread(r, "Explorer stage polling"));

         dataSource_ = new ExplorerDataSource(this);

         String tmpPathSetting = frame_.getSettings().getString(
                 ExplorerFrame.EXPLORE_TMP_PATH, "").trim();
         // Write the dataset directly into the base directory rather than nesting it inside a
         // throwaway "explorer_<random>" wrapper. acqName_ already carries a unique timestamp, so
         // the dataset directory (e.g. Explorer_<ts>.ome.zarr) is self-identifying on its own.
         Path base = tmpPathSetting.isEmpty()
                 ? new File(System.getProperty("java.io.tmpdir")).toPath()
                 : new File(tmpPathSetting).toPath();
         Files.createDirectories(base);
         storageDir_ = base.toFile().getAbsolutePath();
         acqName_ = uniqueAcqName(base, "Explorer_" + LocalDateTime.now()
                 .format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")));

         cameraWidth_ = (int) studio_.core().getImageWidth();
         cameraHeight_ = (int) studio_.core().getImageHeight();
         try {
            isRGB_ = studio_.core().getNumberOfComponents() > 1;
         } catch (Exception e) {
            studio_.logs().logError(e, "Explorer: could not determine camera component count");
            isRGB_ = false;
         }
         int reportedBitDepth = (int) studio_.core().getImageBitDepth();
         int bytesPerPixel = (int) studio_.core().getBytesPerPixel();
         significantBitDepth_ = reportedBitDepth;
         // getImageBitDepth() reports significant bits, not container size, so widen from
         // getBytesPerPixel() when they disagree. Grayscale only: getBytesPerPixel() counts all
         // components (4 for BGRA32), and RGB is always 8 bits/component.
         bitDepth_ = (!isRGB_ && reportedBitDepth <= 8 && bytesPerPixel > 1)
                 ? bytesPerPixel * 8 : reportedBitDepth;
         pixelSizeUm_ = studio_.core().getPixelSizeUm();
         if (pixelSizeUm_ <= 0) {
            pixelSizeUm_ = 1.0;
         }
         initialPixelSizeUm_ = pixelSizeUm_;
         initialCameraWidth_ = cameraWidth_;
         initialCameraHeight_ = cameraHeight_;
         settingsMismatch_ = false;

         // Lock the z-axis decision for the whole session (see field comment). Editing
         // the MDA slice settings after this point will not change the dataset's axes
         // shape, so previously acquired tiles never disappear.
         // When the user pinned this session to the microscope's current settings, the MDA
         // slice and channel settings are ignored entirely (see sessionUseCurrentSettings_).
         sessionUseCurrentSettings_ = frame_.getSettings()
                 .getBoolean(ExplorerFrame.USE_CURRENT_SETTINGS, false);
         SequenceSettings startSettings = studio_.acquisitions().getAcquisitionSettings();
         sessionUseSlices_ = !sessionUseCurrentSettings_
                 && startSettings.useSlices() && startSettings.slices().size() > 0;
         sessionIsZStack_ = sessionUseSlices_ && startSettings.slices().size() > 1;
         sessionSlices_ = sessionUseSlices_
                 ? new java.util.ArrayList<>(startSettings.slices())
                 : new java.util.ArrayList<>();
         mdaSliceOverrideWarningShown_ = false;
         storeImageErrorShown_ = false;
         tileAcquisitionErrorShown_ = false;

         initialStageX_ = studio_.core().getXPosition();
         initialStageY_ = studio_.core().getYPosition();
         overlapPercentage_ = studio_.profile().getSettings(ExplorerFrame.class)
                 .getInteger(ExplorerFrame.EXPLORE_OVERLAP_PERCENT, 10);

         // Stage step in microns = camera FOV x pixel size
         stageTileWidthUm_ = cameraWidth_ * pixelSizeUm_;
         stageTileHeightUm_ = cameraHeight_ * pixelSizeUm_;
         flipperInPipeline_ = false;
         placementRotation_ = 0;
         placementMirror_ = false;
         loadPixelSizeAffine();
         rawInitialPixelSizeAffine_ = rawPixelSizeAffine_;
         // An Image Flipper, if any, is only known after the first tile; assume none for now.
         resolveOrientation(0, false);

         // Initial tile-grid estimate uses camera dimensions (corrected after first acq)
         final int canvasW = canvasCameraWidth();
         final int canvasH = canvasCameraHeight();
         dataSource_.setTileDimensions(canvasW, canvasH);

         // Build summary metadata for storage
         SummaryMetadata summaryMetadata = buildSummaryMetadata(canvasW, canvasH);
         JSONObject summaryMetadataJson = summaryMetadataToJSON(summaryMetadata);

         int overlapX = (int) Math.round(canvasW * overlapPercentage_ / 100.0);
         int overlapY = (int) Math.round(canvasH * overlapPercentage_ / 100.0);
         summaryMetadataJson.put("GridPixelOverlapX", overlapX);
         summaryMetadataJson.put("GridPixelOverlapY", overlapY);
         String backend = studio_.profile().getSettings(ExplorerFrame.class)
                 .getString(ExplorerFrame.STORAGE_BACKEND,
                         studio_.profile().getSettings(ExplorerFrame.class)
                                 .getBoolean(ExplorerFrame.USE_OME_ZARR, false)
                                 ? ExplorerFrame.BACKEND_OME_ZARR
                                 : ExplorerFrame.BACKEND_OME_BIGTIFF);
         // Neither OME backend supports RGB; fall back to NDTiff for RGB acquisitions.
         if (isRGB_ && (ExplorerFrame.BACKEND_OME_ZARR.equals(backend)
                 || ExplorerFrame.BACKEND_OME_BIGTIFF.equals(backend))) {
            studio_.logs().showMessage("The " + backend + " backend does not support RGB; "
                    + "using NDTiff storage for this acquisition.");
            backend = ExplorerFrame.BACKEND_NDTIFF;
         }
         // No backend handles more than 16-bit grayscale, and TiledDataViewer renders only
         // byte[]/short[], so there is no fallback. The catch below cleans up via stopExplore().
         if (!isRGB_ && bitDepth_ > 16) {
            throw new UnsupportedOperationException(
                    "Explorer does not support this camera's pixel format (bit depth "
                    + bitDepth_ + "); only 8- and 16-bit grayscale, and RGB, are supported.");
         }
         if (ExplorerFrame.BACKEND_OME_ZARR.equals(backend)) {
            storage_ = new OMEZarrMultiresStorage(storageDir_, acqName_, summaryMetadataJson,
                    overlapX, overlapY, SAVING_QUEUE_SIZE);
         } else if (ExplorerFrame.BACKEND_OME_BIGTIFF.equals(backend)) {
            storage_ = new OMEBigTiffMultiresStorage(storageDir_, acqName_, summaryMetadataJson,
                    overlapX, overlapY, SAVING_QUEUE_SIZE);
         } else {
            storage_ = new NDTiffStorage(storageDir_, acqName_, summaryMetadataJson,
                    overlapX, overlapY, true, null,
                    SAVING_QUEUE_SIZE, null, true);
         }
         datasetDir_ = storage_.getDiskLocation();
         dataSource_.setStorage(storage_);

         mm2DataProvider_ = TiledDataViewerFactory.createDataProvider(
                 studio_.data(), new NDTiffProviderAdapter(storage_), acqName_, summaryMetadata);
         TiledDataViewerAcqInterface acqInterface = createAcqInterface();
         mm2Viewer_ = TiledDataViewerFactory.createDataViewer(
               studio_, dataSource_, acqInterface, mm2DataProvider_,
               summaryMetadataJson, pixelSizeUm_, isRGB_);
         mm2Viewer_.setAccumulateStats(true);

         initDisplaySettings(summaryMetadataJson);
         mm2Viewer_.registerForEvents(displaySettingsRecorder_);

         viewer_ = mm2Viewer_.getTiledDataViewer();
         closingViewer_ = viewer_;
         dataSource_.setViewer(viewer_);
         viewer_.setWindowTitle("Explorer - Right-click/drag to select, Left-click to acquire, "
               + "Left-drag to pan, Wheel to zoom, Ctrl+click to move stage");

         mm2Viewer_.setOverlayerPlugin(dataSource_);
         viewer_.setCustomCanvasMouseListener(dataSource_);

         viewer_.setReadTimeMetadataFunction(tags -> {
            try {
               if (tags.has("ElapsedTime-ms")) {
                  return tags.getLong("ElapsedTime-ms");
               }
            } catch (Exception e) {
               // Ignore
            }
            return 0L;
         });
         viewer_.setReadZMetadataFunction(tags -> tags.optDouble("ZPositionUm", 0.0));
         viewer_.setViewOffset(0, 0);

         showPositionList_ = frame_.getSettings()
                 .getBoolean(ExplorerFrame.SHOW_POSITION_LIST, true);
         // Tile dimensions are still the camera estimate; the first tile pushes again.
         pushPositionListFovs();

         startStagePositionPolling();
         studio_.events().registerForEvents(this);

         // Restore vessel type from profile; anchor is always re-set per session.
         String savedVessel = studio_.profile().getSettings(ExplorerFrame.class)
               .getString(ExplorerFrame.VESSEL_TYPE, VesselType.NONE.getName());
         vesselType_ = VesselType.builtIn().stream()
               .filter(v -> v.getName().equals(savedVessel))
               .findFirst().orElse(VesselType.NONE);
         vesselAnchorType_ = null;
         vesselUsedHcsCal_ = false;
         vesselOutlinePending_ = false;
         regionCounter_ = 0;
         synchronized (refineZPoints_) {
            refineZPoints_.clear();
         }
         frame_.setExploringActive(true, true);
         if (vesselType_.isMultiWell()) {
            Point2D.Double hcsOffset = tryReadHcsCalibration();
            frame_.setHcsCalibrationStatus(hcsOffset != null);
            if (hcsOffset != null) {
               applyHcsCalibration(hcsOffset);
            }
         } else {
            frame_.setHcsCalibrationStatus(false);
         }
         activeInstance_ = this;

      } catch (Exception e) {
         studio_.logs().showError(e, "Failed to start Explorer.");
         stopExplore();
      }
   }

   /**
    * Opens an existing explorer dataset (NDTiff, OME-BigTIFF or OME-Zarr) for viewing.
    *
    * @param selectedPath dataset directory, or any file inside it: the file chooser lets the user
    *                     pick either, so the path is normalized to the dataset root first
    */
   public void openExplore(String selectedPath) {
      if (exploring_) {
         studio_.logs().showMessage("Explorer session already running.");
         return;
      }
      if (previousSessionStillClosing()) {
         return;
      }

      // The chooser (FileDialogs.openDir) allows picking a file inside the dataset, but the
      // storage backends all expect the dataset root. Resolve before touching any state, so an
      // unrecognized selection leaves the manager idle rather than half-started.
      final String dir = DatasetPathUtils.normalizeDatasetPath(selectedPath);
      if (dir == null) {
         studio_.logs().showMessage("Not a recognized Micro-Manager dataset: " + selectedPath);
         return;
      }

      exploring_ = true;
      viewerClosing_ = false;
      loadedData_ = true;
      resetSessionState();
      // Reading a dataset takes a while; on the EDT it would stall every open viewer.
      final Runnable closeNotice = showOpeningNotice(dir);
      if (SwingUtilities.isEventDispatchThread()) {
         new Thread(() -> loadDataset(dir, closeNotice), "Explorer open dataset").start();
      } else {
         loadDataset(dir, closeNotice);
      }
   }

   /**
    * Shows a "busy" notice while a dataset is opened, unless opening finishes quickly.
    *
    * @return closes the notice; safe to call from any thread
    */
   private Runnable showOpeningNotice(String dir) {
      if (GraphicsEnvironment.isHeadless()) {
         return () -> { };
      }
      final Runnable[] closer = new Runnable[1];
      runOnEdt(() -> {
         final JDialog notice = new JDialog(frame_.isDisplayable() ? frame_ : null,
               "Explorer", Dialog.ModalityType.MODELESS);
         // The time to read a dataset's index cannot be predicted, hence no percentage.
         final JProgressBar bar = new JProgressBar();
         bar.setIndeterminate(true);
         final JPanel panel = new JPanel(new BorderLayout(0, 10));
         panel.setBorder(BorderFactory.createEmptyBorder(16, 24, 16, 24));
         panel.add(new JLabel("Opening " + new File(dir).getName() + "..."),
               BorderLayout.NORTH);
         panel.add(bar, BorderLayout.CENTER);
         notice.add(panel);
         notice.pack();
         notice.setLocationRelativeTo(frame_.isDisplayable() ? frame_ : null);
         final javax.swing.Timer showTimer = new javax.swing.Timer(
               OPENING_NOTICE_DELAY_MS, e -> notice.setVisible(true));
         showTimer.setRepeats(false);
         showTimer.start();
         closer[0] = () -> SwingUtilities.invokeLater(() -> {
            showTimer.stop();
            notice.dispose();
         });
      });
      return closer[0];
   }

   private void loadDataset(String dir, Runnable closeNotice) {
      try {

         displayExecutor_ = Executors.newSingleThreadExecutor(r ->
                 new Thread(r, "Explorer viewer communication"));
         acquisitionExecutor_ = Executors.newSingleThreadExecutor(r ->
                 new Thread(r, "Explorer acquisition"));
         stagePollingExecutor_ = Executors.newSingleThreadScheduledExecutor(r ->
                 new Thread(r, "Explorer stage polling"));

         dataSource_ = new ExplorerDataSource(this);
         dataSource_.setReadOnly(true);

         if (OMEZarrMultiresStorage.isOMEZarrDataset(dir)) {
            storage_ = new OMEZarrMultiresStorage(dir);
         } else if (OMEBigTiffMultiresStorage.isOMEBigTiffDataset(dir)) {
            // A single-plane tiled dataset (e.g. from Stitch) must use the tiled bridge; the
            // per-tile bridge only handles Explorer's own one-file-per-tile layout.
            storage_ = OMEBigTiffTiledStorage.isTiledDataset(dir)
                  ? new OMEBigTiffTiledStorage(dir)
                  : new OMEBigTiffMultiresStorage(dir);
         } else {
            // normalizeDatasetPath already established this is one of the three known formats,
            // so reaching here means NDTiff.
            storage_ = new NDTiffStorage(dir, SAVING_QUEUE_SIZE, null);
         }
         storageDir_ = new File(dir).getParent();
         acqName_ = new File(dir).getName();
         datasetDir_ = new File(dir).getAbsolutePath();
         dataSource_.setStorage(storage_);

         JSONObject summaryMetadata = storage_.getSummaryMetadata();
         final int imageWidth = summaryMetadata.optInt("Width", 512);
         final int imageHeight = summaryMetadata.optInt("Height", 512);
         bitDepth_ = summaryMetadata.optInt("BitDepth", 16);
         // Summary metadata records only the container size, not the original significant bits.
         significantBitDepth_ = bitDepth_;
         isRGB_ = "RGB32".equals(summaryMetadata.optString("PixelType", ""));
         pixelSizeUm_ = summaryMetadata.optDouble("PixelSize_um", 1.0);
         if (pixelSizeUm_ <= 0) {
            pixelSizeUm_ = 1.0;
         }

         int overlapX = summaryMetadata.optInt("GridPixelOverlapX", 0);
         if (imageWidth > 0 && overlapX > 0) {
            overlapPercentage_ = (overlapX * 100.0) / imageWidth;
         } else {
            overlapPercentage_ = 0.0;
         }

         initialStageX_ = studio_.core().getXPosition();
         initialStageY_ = studio_.core().getYPosition();

         // Determine tile dimensions from first stored image
         int tw = imageWidth;
         int th = imageHeight;
         boolean hasImages = false;
         boolean readable = false;
         for (HashMap<String, Object> axes : storage_.getAxesSet()) {
            hasImages = true;
            EssentialImageMetadata meta = storage_.getEssentialImageMetadata(axes);
            // Null for a tile whose file was not completely written (e.g. an aborted session).
            if (meta != null) {
               tw = meta.width;
               th = meta.height;
               readable = true;
               break;
            }
         }
         if (hasImages && !readable) {
            closeNotice.run();
            studio_.logs().showError("This Explorer dataset cannot be opened: none of its "
                  + "images can be read.\nIt was probably not closed properly (for example, "
                  + "Micro-Manager exited while it was being written).\n\n" + dir);
            stopExplore(false);
            return;
         }
         tileWidth_ = tw;
         tileHeight_ = th;
         dataSource_.setTileDimensions(tileWidth_, tileHeight_);

         cameraWidth_ = tileWidth_;
         cameraHeight_ = tileHeight_;
         initialPixelSizeUm_ = pixelSizeUm_;
         initialCameraWidth_ = cameraWidth_;
         initialCameraHeight_ = cameraHeight_;
         settingsMismatch_ = false;
         loadPixelSizeAffine();
         initialPixelSizeAffine_ = pixelSizeAffine_;
         initialPixelSizeAffineInverse_ = pixelSizeAffineInverse_;

         // Stage step estimate for a loaded dataset (not used for new acquisitions)
         stageTileWidthUm_ = tileWidth_ * pixelSizeUm_;
         stageTileHeightUm_ = tileHeight_ * pixelSizeUm_;

         for (HashMap<String, Object> axes : storage_.getAxesSet()) {
            Object rowObj = axes.get("row");
            Object colObj = axes.get("column");
            if (rowObj instanceof Number && colObj instanceof Number) {
               dataSource_.markTileAcquired(
                       ((Number) rowObj).intValue(),
                       ((Number) colObj).intValue());
            }
         }

         SummaryMetadata parsedSummaryMetadata = null;
         try {
            parsedSummaryMetadata = DefaultSummaryMetadata.fromPropertyMap(
                  NonPropertyMapJSONFormats.summaryMetadata().fromJSON(summaryMetadata.toString()));
         } catch (Exception e) {
            studio_.logs().logError(e, "Explorer: failed to parse stored summary metadata");
         }

         final SummaryMetadata parsedSummary = parsedSummaryMetadata;
         runOnEdt(() -> showLoadedDataset(dir, summaryMetadata, parsedSummary));

      } catch (Exception e) {
         if (!exploring_) {
            // The session was closed while the dataset was being read.
            return;
         }
         studio_.logs().logMessage("Explorer: openExplore EXCEPTION: " + e);
         closeNotice.run();
         studio_.logs().showError(e, "Failed to open Explorer dataset.");
         stopExplore(false);
      } finally {
         closeNotice.run();
      }
   }

   private void showLoadedDataset(String dir, JSONObject summaryMetadata,
         SummaryMetadata parsedSummaryMetadata) {
      // Closed while the dataset was being read (e.g. Micro-Manager is shutting down).
      if (!exploring_) {
         return;
      }
      mm2DataProvider_ = TiledDataViewerFactory.createDataProvider(
              studio_.data(), new NDTiffProviderAdapter(storage_), acqName_,
              parsedSummaryMetadata);
      TiledDataViewerAcqInterface acqInterface = createAcqInterface();
      mm2Viewer_ = TiledDataViewerFactory.createDataViewer(
            studio_, dataSource_, acqInterface, mm2DataProvider_,
            summaryMetadata, pixelSizeUm_, isRGB_);
      mm2Viewer_.setAccumulateStats(true);
      mm2Viewer_.registerForEvents(displaySettingsRecorder_);

      // Load saved MM display settings or derive from heuristics. Applying these is
      // deferred until after initializeViewerToLoaded() has registered the channels
      // (below), so the settings attach to channels that already exist in the display
      // model. The channel NAMES shown in the Inspector and overlay dropdowns come from
      // each channel's DisplaySettings .getName() (see applyDisplaySettingsHeuristics,
      // which now sets .name(...)), not from the channel scrollbar.
      File mmSettingsFile = new File(dir, MM_DISPLAY_SETTINGS_FILE);
      final DisplaySettings savedMMSettings = mmSettingsFile.canRead()
            ? DefaultDisplaySettings.getSavedDisplaySettings(mmSettingsFile) : null;

      viewer_ = mm2Viewer_.getTiledDataViewer();
      closingViewer_ = viewer_;
      dataSource_.setViewer(viewer_);
      viewer_.setWindowTitle("Explorer - " + acqName_);

      mm2Viewer_.setOverlayerPlugin(dataSource_);
      viewer_.setCustomCanvasMouseListener(dataSource_);

      viewer_.setReadTimeMetadataFunction(tags -> {
         try {
            if (tags.has("ElapsedTime-ms")) {
               return tags.getLong("ElapsedTime-ms");
            }
         } catch (Exception e) {
            // Ignore
         }
         return 0L;
      });
      viewer_.setReadZMetadataFunction(tags -> tags.optDouble("ZPositionUm", 0.0));
      viewer_.setViewOffset(0, 0);

      File viewStateFile = new File(dir, VIEW_STATE_FILE);
      final JSONObject savedViewState = loadViewState(viewStateFile);

      if (displayExecutor_ != null && viewer_ != null) {
         displayExecutor_.submit(() -> {
            try {
               List<Image> seedImages = new ArrayList<>();
               List<HashMap<String, Object>> seedAxesList = new ArrayList<>();
               Set<Object> seenChannels = new LinkedHashSet<>();
               for (HashMap<String, Object> axes : storage_.getAxesSet()) {
                  Object ch = axes.get("channel");
                  if (!seenChannels.add(ch == null ? "" : ch)) {
                     continue;
                  }
                  HashMap<String, Object> channelAxes = new HashMap<>();
                  if (ch != null) {
                     channelAxes.put("channel", ch);
                  }
                  try {
                     Image img = mm2DataProvider_.getDownsampledImageByAxes(axes);
                     if (img != null) {
                        mm2DataProvider_.newImageArrived(img, channelAxes);
                        seedImages.add(img);
                        seedAxesList.add(channelAxes);
                     }
                  } catch (Exception e) {
                     studio_.logs().logMessage(
                              "Explorer: exception fetching seed image: " + e);
                  }
               }
               if (mm2Viewer_ != null && !seedImages.isEmpty()) {
                  mm2Viewer_.newTileArrived(seedImages, seedAxesList);
               }
               // Register the (named) channels in the display model FIRST.
               viewer_.initializeViewerToLoaded(null);
               // Now that channels exist, apply display settings so they attach to the
               // named channels (colors, contrast). Done here -- not synchronously during
               // construction -- so the channel names are not lost.
               try {
                  if (savedMMSettings != null) {
                     mm2Viewer_.setDisplaySettings(savedMMSettings);
                  } else {
                     applyDisplaySettingsHeuristics(summaryMetadata);
                  }
               } catch (Exception e) {
                  studio_.logs().logError(e, "Failed to initialize DisplaySettings");
               }
               viewer_.update();

               if (savedViewState != null && viewer_ != null) {
                  double mag = savedViewState.optDouble("magnification", 0);
                  if (mag > 0) {
                     Point2D.Double displaySize = viewer_.getDisplayImageSize();
                     double newW = displaySize.x / mag;
                     double newH = displaySize.y / mag;
                     viewer_.setFullResSourceDataSize(newW, newH);
                  }
                  viewer_.setViewOffset(
                          savedViewState.optDouble("xView", 0),
                          savedViewState.optDouble("yView", 0));
                  viewer_.update();
               }
            } catch (NullPointerException e) {
               studio_.logs().logMessage("Explorer: NPE in histogram seed: " + e);
            }
         });
      }

      studio_.logs().logMessage("Explorer: opened dataset from " + dir);
      studio_.events().registerForEvents(this);
      if (!viewerOnly_) {
         activeInstance_ = this;
      }
   }

   private TiledDataViewerAcqInterface createAcqInterface() {
      return new TiledDataViewerAcqInterface() {
         @Override
         public boolean isFinished() {
            return true; // Prevents "Finish Acquisition?" dialog on close
         }

         /**
          * Called on the EDT when the user clicks the viewer's X button.
          * Shows the save/discard/cancel dialog when there is unsaved data.
          * Returns false (vetoing the close) if the user clicks Cancel.
          */
         @Override
         public boolean requestToClose() {
            return promptForUnsavedData();
         }

         @Override
         public void abort() {
         }

         @Override
         public void setPaused(boolean paused) {
         }

         @Override
         public boolean isPaused() {
            return false;
         }

         @Override
         public void waitForCompletion() {
         }
      };
   }

   public void stopExplore() {
      stopExplore(!loadedData_);
   }

   private void stopExplore(boolean deleteTempFiles) {
      if (!exploring_) {
         return;
      }
      if (activeInstance_ == this) {
         activeInstance_ = null;
      }
      try {
         studio_.events().unregisterForEvents(this);
      } catch (Exception e) {
         studio_.logs().logError(e);
      }
      exploring_ = false;
      loadedData_ = false;
      acquisitionInterrupted_ = true;
      dismissMismatchAlert();
      pendingBatches_.set(0);
      sessionCorrectionRotation_ = 0;
      sessionCorrectionMirror_   = false;
      placementRotation_         = 0;
      placementMirror_           = false;
      flipperInPipeline_         = false;
      rawPixelSizeAffine_        = null;
      rawInitialPixelSizeAffine_ = null;
      if (!viewerOnly_) {
         frame_.setExploringActive(false, false);
         // The interrupted acquisition task no longer reports its own end (its count was reset).
         frame_.setAcquisitionInProgress(false);
      }
      vesselAnchorType_ = null;
      vesselUsedHcsCal_ = false;
      vesselOutlinePending_ = false;
      final RefineZFrame refineZ = refineZFrame_;
      if (refineZ != null) {
         cancelRefineZ();
         if (SwingUtilities.isEventDispatchThread()) {
            refineZ.dispose();
         } else {
            SwingUtilities.invokeLater(refineZ::dispose);
         }
      }
      positionPreview_ = null;
      if (dataSource_ != null) {
         dataSource_.clearPendingTiles();
         dataSource_.clearVesselOutline();
         dataSource_.setPositionTool(ExplorerDataSource.PositionTool.NONE);
      }

      // Not shutdownNow(): its tasks read tiles from storage, and interrupting a thread in a
      // file read closes that file's channel for good, which then fails the dataset's finalize.
      final ExecutorService stoppingDisplay = displayExecutor_;
      if (displayExecutor_ != null) {
         displayExecutor_.shutdown();
         displayExecutor_ = null;
      }
      // Not shutdownNow(): an interrupt makes the blocking acquisition call report an error
      // and return while the engine is still running. Queued tasks see the shutdown and skip
      // their work; the tile being acquired is ended by halting the acquisition.
      final ExecutorService stoppingAcquisition = acquisitionExecutor_;
      if (acquisitionExecutor_ != null) {
         acquisitionExecutor_.shutdown();
         closingAcquisition_ = acquisitionExecutor_;
         acquisitionExecutor_ = null;
         if (tileAcquisitionRunning_) {
            studio_.acquisitions().abortAcquisition();
         }
      }
      if (stagePollingExecutor_ != null) {
         stagePollingExecutor_.shutdownNow();
         stagePollingExecutor_ = null;
      }

      final DisplaySettings mmDisplaySettingsToSave;
      final JSONObject viewStateToSave;
      if (!deleteTempFiles) {
         if (mm2Viewer_ != null) {
            DisplaySettings captured = null;
            try {
               captured = mm2Viewer_.getDisplaySettings();
            } catch (Exception e) {
               studio_.logs().logError(e);
            }
            mmDisplaySettingsToSave = captured;
         } else {
            mmDisplaySettingsToSave = pendingMMDisplaySettings_;
         }
         if (viewer_ != null) {
            JSONObject captured = null;
            try {
               captured = captureViewState(viewer_);
            } catch (Exception e) {
               studio_.logs().logError(e);
            }
            viewStateToSave = captured;
         } else {
            viewStateToSave = pendingViewState_;
         }
      } else {
         mmDisplaySettingsToSave = null;
         viewStateToSave = null;
      }
      pendingMMDisplaySettings_ = null;
      pendingViewState_ = null;

      if (mm2Viewer_ != null) {
         mm2Viewer_.unregisterForEvents(displaySettingsRecorder_);
         mm2Viewer_.close();
         mm2Viewer_ = null;
      }
      mm2DataProvider_ = null;
      viewer_ = null;

      if (dataSource_ != null) {
         dataSource_.setFinished(true);
         dataSource_ = null;
      }

      final TiledDataViewerAPI stoppingViewer = closingViewer_;
      closingViewer_ = null;
      final MultiresNDTiffAPI storageToClose = storage_;
      final boolean doDelete = deleteTempFiles;
      storage_ = null;
      if (storageToClose != null || doDelete) {
         Runnable cleanupTask = () -> {
            // shutdownNow() only interrupts: a tile still being acquired could hand images to
            // the storage after it is finalized, so wait for that task to end first.
            if (stoppingAcquisition != null) {
               try {
                  if (!stoppingAcquisition.awaitTermination(
                        ACQUISITION_STOP_TIMEOUT_S, TimeUnit.SECONDS)) {
                     studio_.logs().logError("Explorer: tile acquisition did not stop within "
                           + ACQUISITION_STOP_TIMEOUT_S + " s; closing the dataset anyway");
                  }
               } catch (InterruptedException ignored) {
                  Thread.currentThread().interrupt();
               }
            }
            // Tasks reading tiles for the display get a moment to end by themselves; one that
            // is stuck (e.g. waiting for a busy EDT during shutdown) is interrupted after all.
            if (stoppingDisplay != null) {
               try {
                  if (!stoppingDisplay.awaitTermination(
                        DISPLAY_STOP_TIMEOUT_S, TimeUnit.SECONDS)) {
                     stoppingDisplay.shutdownNow();
                  }
               } catch (InterruptedException ignored) {
                  Thread.currentThread().interrupt();
               }
            }
            // The closing viewer may still be rendering from the storage on its own threads.
            if (stoppingViewer != null
                  && !stoppingViewer.awaitRenderingStopped(VIEWER_STOP_TIMEOUT_MS)) {
               studio_.logs().logMessage("Explorer: the viewer was still rendering after "
                     + VIEWER_STOP_TIMEOUT_MS + " ms; closing the dataset anyway");
            }
            if (storageToClose != null) {
               try {
                  String diskLocation = storageToClose.getDiskLocation();
                  if (diskLocation != null) {
                     if (mmDisplaySettingsToSave != null) {
                        File mmSettingsFile = new File(diskLocation, MM_DISPLAY_SETTINGS_FILE);
                        ((DefaultDisplaySettings) mmDisplaySettingsToSave).save(mmSettingsFile);
                     }
                     if (viewStateToSave != null) {
                        File viewStateFile = new File(diskLocation, VIEW_STATE_FILE);
                        Files.write(viewStateFile.toPath(),
                                viewStateToSave.toString(2).getBytes(StandardCharsets.UTF_8));
                     }
                  }
                  if (!storageToClose.isFinished()) {
                     storageToClose.finishedWriting();
                  }
               } catch (Exception e) {
                  logStorageCloseError(e, "finalizing", doDelete);
               }
               // Always close, also after a failed finalize: open files cannot be deleted.
               try {
                  storageToClose.close();
               } catch (Exception e) {
                  logStorageCloseError(e, "closing", doDelete);
               }
            }
            if (doDelete) {
               try {
                  Thread.sleep(500);
               } catch (InterruptedException ignored) {
                  Thread.currentThread().interrupt();
               }
               deleteTempStorage();
            }
         };
         // During shutdown the JVM exits without waiting for other threads, which would leave
         // the dataset half finalized (or half deleted), so do the work before returning.
         if (shutdownInProgress_) {
            runCleanupDuringShutdown(cleanupTask);
         } else {
            new Thread(cleanupTask, "Explorer cleanup").start();
         }
      }
   }

   /**
    * Runs the cleanup to completion before returning. On the EDT it runs on a worker thread
    * behind a modal notice, which keeps the UI painting and tells the user what MM waits for.
    */
   private void runCleanupDuringShutdown(Runnable cleanupTask) {
      if (!SwingUtilities.isEventDispatchThread() || GraphicsEnvironment.isHeadless()) {
         cleanupTask.run();
         return;
      }
      final JDialog notice = new JDialog(frame_.isDisplayable() ? frame_ : null,
            "Explorer", Dialog.ModalityType.APPLICATION_MODAL);
      notice.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
      final JLabel label = new JLabel("Closing the Explorer dataset, please wait...");
      label.setBorder(BorderFactory.createEmptyBorder(16, 24, 16, 24));
      notice.add(label);
      notice.pack();
      notice.setLocationRelativeTo(frame_.isDisplayable() ? frame_ : null);
      final Thread worker = new Thread(() -> {
         try {
            cleanupTask.run();
         } finally {
            SwingUtilities.invokeLater(notice::dispose);
         }
      }, "Explorer cleanup");
      worker.start();
      try {
         worker.join(SHUTDOWN_NOTICE_DELAY_MS);
      } catch (InterruptedException e) {
         Thread.currentThread().interrupt();
      }
      if (worker.isAlive()) {
         // Blocks here, dispatching events, until the worker disposes the notice.
         notice.setVisible(true);
      }
   }

   /**
    * Tells the user to wait when the previous session's last tile is still being wound down:
    * that task shares this manager's state and would add its tile to a new session.
    */
   private boolean previousSessionStillClosing() {
      final ExecutorService closing = closingAcquisition_;
      if (closing == null || closing.isTerminated()) {
         closingAcquisition_ = null;
         return false;
      }
      studio_.logs().showMessage(
            "The previous Explorer session is still closing. Please try again in a moment.");
      return true;
   }

   /** Submits a task, doing nothing when the session closed (and shut the executor) meanwhile. */
   private static void submitUnlessClosed(ExecutorService session, Runnable task) {
      try {
         session.submit(task);
      } catch (RejectedExecutionException ignored) {
         // Closing the session has already reset everything this task would have reported.
      }
   }

   /** A dataset that is about to be deleted need not be intact, so its errors stay brief. */
   private void logStorageCloseError(Exception e, String action, boolean deleting) {
      if (deleting) {
         studio_.logs().logMessage("Explorer: " + action + " the temporary dataset failed ("
               + e + "); it is being deleted anyway");
      } else {
         studio_.logs().logError(e, "Explorer: error " + action + " the dataset");
      }
   }

   /**
    * Clears state that a previous session can leave behind. The batch count is a new object
    * because a task still running from that session lowers the count it started with.
    */
   private void resetSessionState() {
      pendingBatches_ = new AtomicInteger(0);
      shutdownInProgress_ = false;
      if (!viewerOnly_) {
         frame_.setAcquisitionInProgress(false);
      }
   }

   @Subscribe
   public void onShutdownCommencing(ShutdownCommencingEvent event) {
      if (event.isCanceled() || !exploring_) {
         return;
      }
      if (!promptForUnsavedData()) {
         event.cancelShutdown();
         return;
      }
      shutdownInProgress_ = true;
      if (viewerClosing_) {
         return;
      }
      viewerClosing_ = true;
      // Not onViewerClosed(): the viewer did not start this close, so it must be closed too,
      // or it keeps rendering from the storage that is finalized or deleted below.
      stopExplore(!loadedData_ && !keepTempDataOnClose_);
   }

   @Subscribe
   public void onPixelSizeChanged(PixelSizeChangedEvent event) {
      if (!exploring_) {
         return;
      }
      double newSize = event.getNewPixelSizeUm();
      if (newSize <= 0) {
         newSize = 1.0;
      }
      pixelSizeUm_ = newSize;
      stageTileWidthUm_  = cameraWidth_  * pixelSizeUm_;
      stageTileHeightUm_ = cameraHeight_ * pixelSizeUm_;
      loadPixelSizeAffine();
      updateStagePositionPixel();
      updateSettingsMismatch();
      pushPositionListFovs();
      // A new FOV size changes which tiles fall inside an active Create-Positions ROI, so
      // recompute the grid preview (no-op when no ROI is active).
      onPositionRoiChanged();
      redrawOverlay();
   }

   @Subscribe
   public void onPixelSizeAffineChanged(PixelSizeAffineChangedEvent event) {
      if (!exploring_) {
         return;
      }
      loadPixelSizeAffine();
      pushPositionListFovs();
      onPositionRoiChanged();
      redrawOverlay();
   }

   @Subscribe
   public void onNewPositionList(NewPositionListEvent event) {
      if (!exploring_) {
         return;
      }
      pushPositionListFovs();
      redrawOverlay();
   }

   private void dismissMismatchAlert() {
      if (mismatchAlert_ != null) {
         if (mismatchAlert_.isUsable()) {
            mismatchAlert_.dismiss();
         }
         mismatchAlert_ = null;
      }
   }

   private void updateSettingsMismatch() {
      boolean mismatch = Math.abs(pixelSizeUm_ - initialPixelSizeUm_) > 0.001 * initialPixelSizeUm_
            || cameraWidth_  != initialCameraWidth_
            || cameraHeight_ != initialCameraHeight_;
      if (mismatch != settingsMismatch_) {
         settingsMismatch_ = mismatch;
         if (dataSource_ != null) {
            dataSource_.setSettingsMismatch(mismatch);
         }
         if (mismatch) {
            mismatchAlert_ = studio_.alerts().postAlert("Explorer",
                  ExplorerManager.class,
                  "Acquisition blocked: pixel size or camera ROI has changed from session "
                  + "start. Restore settings to re-enable tile acquisition.");
         } else {
            dismissMismatchAlert();
         }
         redrawOverlay();
      }
   }

   public void onViewerClosed() {
      if (!exploring_ || viewerClosing_) {
         return;
      }
      viewerClosing_ = true;
      capturePendingViewerState();
      closeViewerReferences();
      stopExplore(!loadedData_ && !keepTempDataOnClose_);
   }

   /** Records the viewer's display settings and view for writeSettingsToTempDir(). */
   private void capturePendingViewerState() {
      if (mm2Viewer_ != null) {
         try {
            pendingMMDisplaySettings_ = mm2Viewer_.getDisplaySettings();
         } catch (Exception e) {
            studio_.logs().logError(e);
         }
      }
      if (viewer_ != null) {
         try {
            pendingViewState_ = captureViewState(viewer_);
         } catch (Exception e) {
            studio_.logs().logError(e);
         }
      }
   }

   /**
    * Shows the keep/move/delete/cancel dialog when there is unsaved Explorer data.
    * Returns true if the caller should proceed (data was kept, moved, or deleted),
    * false if the user cancelled.  Returns true immediately when there is no
    * unsaved data (loaded-data sessions, empty storage, etc.).
    * Must be called on the EDT.
    */
   private boolean promptForUnsavedData() {
      keepTempDataOnClose_ = false;
      if (loadedData_) {
         return true;
      }
      boolean hasData = false;
      try {
         hasData = storage_ != null && !storage_.isFinished()
               && !storage_.getAxesSet().isEmpty();
      } catch (Exception e) {
         studio_.logs().logMessage(
               "Explorer: could not check storage state: " + e.getMessage());
      }
      if (!hasData) {
         return true;
      }
      while (true) {
         int choice = JOptionPane.showOptionDialog(
                 null,
                 "What should happen to the acquired Explorer data?",
                 "Explorer Data",
                 JOptionPane.DEFAULT_OPTION,
                 JOptionPane.QUESTION_MESSAGE,
                 null,
                 new String[]{"Keep", "Move", "Delete", "Cancel"},
                 "Keep");
         if (choice == 3 || choice == JOptionPane.CLOSED_OPTION) {
            studio_.logs().logMessage(
                  "Explorer: close cancelled, data remains in: " + dataLocationForMessages());
            return false;
         } else if (choice == 0) {
            keepTempDataOnClose_ = true;
            JOptionPane.showMessageDialog(null, "Data kept in " + dataLocationForMessages(),
                  "Explorer Data", JOptionPane.INFORMATION_MESSAGE);
            return true;
         } else if (choice == 1) {
            JFileChooser chooser = new JFileChooser();
            chooser.setDialogTitle("Move Explorer Data To");
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            File suggested = FileDialogs.safeStartFile(
                  FileDialogs.getSuggestedFile(FileDialogs.MM_DATA_SET));
            if (suggested != null) {
               File dir = suggested.isDirectory() ? suggested : suggested.getParentFile();
               if (dir != null) {
                  chooser.setCurrentDirectory(dir);
               }
            }
            chooser.setSelectedFile(new File(
                  datasetDir_ != null ? new File(datasetDir_).getName() : acqName_));
            if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
               File destDir = chooser.getSelectedFile();
               FileDialogs.storePath(FileDialogs.MM_DATA_SET, destDir);
               // The viewer is still open here: onViewerClosed() has not captured anything.
               capturePendingViewerState();
               writeSettingsToTempDir();
               if (saveDataTo(destDir)) {
                  return true;
               }
            }
         } else {
            return true; // Delete
         }
      }
   }

   private void closeViewerReferences() {
      if (mm2Viewer_ != null) {
         mm2Viewer_.unregisterForEvents(displaySettingsRecorder_);
         mm2Viewer_.closeWithoutTiledDataViewer();
      }
      mm2Viewer_ = null;
      mm2DataProvider_ = null;
      viewer_ = null;
   }

   private boolean saveDataTo(File destDir) {
      if (storageDir_ == null) {
         return false;
      }
      if (!destDir.exists() && !destDir.mkdirs()) {
         studio_.logs().showError("Cannot create destination directory: " + destDir);
         return false;
      }
      if (!destDir.canWrite()) {
         studio_.logs().showError("Cannot write to destination directory: " + destDir);
         return false;
      }

      try {
         if (storage_ != null) {
            MultiresNDTiffAPI storageRef = storage_;
            storage_ = null;
            try {
               if (!storageRef.isFinished()) {
                  storageRef.finishedWriting();
               }
               storageRef.close();
            } catch (Exception e) {
               studio_.logs().logError(e, "Error closing storage before save");
            }
         }

         // Copy the dataset directory itself; storageDir_ may now be a base shared with other
         // datasets, so never copy the whole parent.
         File sourceDir = datasetDir_ != null ? new File(datasetDir_)
               : new File(storageDir_, acqName_);
         if (!sourceDir.exists()) {
            studio_.logs().showError("Cannot locate acquired data to save: " + sourceDir);
            return false;
         }

         Path sourcePath = sourceDir.toPath();
         // The chosen destDir becomes the dataset root directly (destDir is named by the user in
         // the Move dialog, pre-filled with the dataset's name), so the result is a single clean
         // directory with no redundant nesting.
         Path destPath = destDir.toPath();

         final int[] copyErrors = {0};
         try (Stream<Path> stream = Files.walk(sourcePath)) {
            stream.forEach(source -> {
               try {
                  Path dest = destPath.resolve(sourcePath.relativize(source));
                  if (Files.isDirectory(source)) {
                     if (!Files.exists(dest)) {
                        Files.createDirectories(dest);
                     }
                  } else {
                     Files.copy(source, dest, StandardCopyOption.REPLACE_EXISTING);
                  }
               } catch (IOException e) {
                  copyErrors[0]++;
                  studio_.logs().logError(e, "Failed to copy file: " + source);
               }
            });
         }

         if (copyErrors[0] > 0) {
            studio_.logs().showError("Save incomplete: " + copyErrors[0]
                  + " file(s) could not be copied.\n"
                  + "Your data is still in the temporary directory:\n  "
                  + dataLocationForMessages()
                  + "\nSee CoreLog for details.");
            return false;
         }

         studio_.logs().logMessage("Explorer: data saved to " + destDir.getAbsolutePath());
         studio_.logs().showMessage("Data saved to: " + destDir.getAbsolutePath());
         return true;

      } catch (Exception e) {
         studio_.logs().showError(e, "Failed to save Explorer data");
         return false;
      }
   }

   private void deleteTempStorage() {
      // Delete only this dataset, never the (possibly shared) parent base directory.
      String target = datasetDir_ != null ? datasetDir_
            : (storageDir_ != null && acqName_ != null
                  ? new File(storageDir_, acqName_).getAbsolutePath() : null);
      if (target == null) {
         return;
      }
      try {
         File dir = new File(target);
         if (dir.exists()) {
            List<Path> pathsToDelete;
            try (Stream<Path> stream = Files.walk(dir.toPath())) {
               pathsToDelete = stream.sorted(Comparator.reverseOrder())
                       .collect(java.util.stream.Collectors.toList());
            }
            for (Path path : pathsToDelete) {
               deleteWithRetry(path);
            }
            studio_.logs().logMessage("Explorer: deleted temp storage at " + target);
         }
      } catch (IOException e) {
         studio_.logs().logError(e, "Failed to delete temp storage: " + target);
      }
   }

   /** Human-readable location of the acquired dataset for user messages. */
   private String dataLocationForMessages() {
      if (datasetDir_ != null) {
         return datasetDir_;
      }
      if (storageDir_ != null && acqName_ != null) {
         return new File(storageDir_, acqName_).getAbsolutePath();
      }
      return String.valueOf(storageDir_);
   }

   /**
    * Returns a dataset name that does not collide with an existing directory under {@code base},
    * checking the bare name and every backend's dataset-folder form ({@code .ome.zarr} and
    * {@code .ome.tiff}), appending {@code _N} if needed.
    */
   private static String uniqueAcqName(Path base, String candidate) {
      String name = candidate;
      int suffix = 1;
      while (new File(base.toFile(), name).exists()
            || new File(base.toFile(), name + ".ome.zarr").exists()
            || new File(base.toFile(), name + ".ome.tiff").exists()) {
         name = candidate + "_" + suffix++;
      }
      return name;
   }

   private void deleteWithRetry(Path path) {
      int maxRetries = 5;
      long delayMs = 500;
      for (int attempt = 1; attempt <= maxRetries; attempt++) {
         try {
            Files.delete(path);
            return;
         } catch (IOException e) {
            if (attempt == maxRetries) {
               studio_.logs().logError(e, "Failed to delete after " + maxRetries
                     + " attempts: " + path);
               return;
            }
            try {
               Thread.sleep(delayMs);
               delayMs *= 2;
            } catch (InterruptedException ie) {
               Thread.currentThread().interrupt();
               return;
            }
         }
      }
   }

   /**
    * Signals all queued tile acquisitions to stop after the current tile finishes.
    */
   public void interruptAcquisition() {
      acquisitionInterrupted_ = true;
      if (dataSource_ != null) {
         dataSource_.clearPendingTiles();
         redrawOverlay();
      }
   }

   /**
    * Chooses the pixel operation and canvas orientation so that the lowest stage X/Y is the
    * canvas top-left, given the Image Flipper operator already applied by the pipeline.
    * Rebuilds the canvas affines from the raw ones.
    */
   private void resolveOrientation(int flipRotation, boolean flipMirror) {
      int[] r = ImageTransformUtils.resolveOrientation(
            rawInitialPixelSizeAffine_, flipRotation, flipMirror);
      sessionCorrectionRotation_ = r[0];
      sessionCorrectionMirror_ = r[1] != 0;
      placementRotation_ = r[2];
      placementMirror_ = r[3] != 0;
      if (r[0] != 0 || r[1] != 0) {
         studio_.logs().logMessage("Explorer: orienting tiles to the stage (rotation="
               + r[0] + ", mirror=" + sessionCorrectionMirror_ + ")");
      }

      pixelSizeAffine_ = orientAffine(rawPixelSizeAffine_);
      pixelSizeAffineInverse_ = inverseOrNull(pixelSizeAffine_);
      if (pixelSizeAffineInverse_ == null) {
         pixelSizeAffine_ = null;
      }
      initialPixelSizeAffine_ = orientAffine(rawInitialPixelSizeAffine_);
      initialPixelSizeAffineInverse_ = inverseOrNull(initialPixelSizeAffine_);
      if (initialPixelSizeAffineInverse_ == null) {
         initialPixelSizeAffine_ = null;
      }
   }

   /** True when the canvas X axis runs along the camera's Y axis (90/270 deg orientation). */
   private boolean canvasSwapsCameraAxes() {
      return placementRotation_ % 180 != 0;
   }

   /** Camera image width as oriented on the canvas (current camera ROI). */
   private int canvasCameraWidth() {
      return canvasSwapsCameraAxes() ? cameraHeight_ : cameraWidth_;
   }

   private int canvasCameraHeight() {
      return canvasSwapsCameraAxes() ? cameraWidth_ : cameraHeight_;
   }

   /** Session-start camera image width as oriented on the canvas. */
   private int canvasInitialCameraWidth() {
      return canvasSwapsCameraAxes() ? initialCameraHeight_ : initialCameraWidth_;
   }

   private int canvasInitialCameraHeight() {
      return canvasSwapsCameraAxes() ? initialCameraWidth_ : initialCameraHeight_;
   }

   /**
    * Converts a raw affine (camera pixel -> stage) into the canvas affine (canvas pixel ->
    * stage) by undoing the camera -> canvas orientation. Null in, null out.
    */
   private AffineTransform orientAffine(AffineTransform raw) {
      if (raw == null) {
         return null;
      }
      int[] inv = ImageTransformUtils.invertCorrection(
            placementRotation_, placementMirror_ ? 1 : 0);
      AffineTransform c = new AffineTransform(raw);
      c.concatenate(ImageTransformUtils.orientationAffine(inv[0], inv[1] != 0));
      return c;
   }

   private static AffineTransform inverseOrNull(AffineTransform at) {
      if (at == null) {
         return null;
      }
      try {
         return at.createInverse();
      } catch (NoninvertibleTransformException e) {
         return null;
      }
   }

   /**
    * Metadata for an image whose pixels Explorer re-oriented: the affine is made to describe
    * the stored pixels and the Image Flipper tags are neutralized, so that downstream
    * orientation correction (e.g. Stitch) does not correct the image a second time.
    */
   private Metadata orientedMetadata(Metadata md) {
      if (md == null) {
         return null;
      }
      Metadata.Builder b = md.copyBuilderPreservingUUID();
      AffineTransform raw = md.getPixelSizeAffine();
      if (raw != null) {
         b.pixelSizeAffine(orientAffine(raw));
      }
      PropertyMap userData = md.getUserData();
      if (userData != null && userData.containsInteger("ImageFlipper-Rotation")) {
         b.userData(userData.copyBuilder()
               .putInteger("ImageFlipper-Rotation", 0)
               .putString("ImageFlipper-Mirror", "Off").build());
      }
      return b.build();
   }

   /**
    * Loads and validates the pixel-size affine transform from the core.
    * Sets rawPixelSizeAffine_ and the oriented pixelSizeAffine_ / pixelSizeAffineInverse_ on
    * success, leaves them null (scalar fallback) on any failure or if the affine does not
    * match pixelSizeUm_. The MM core affine has zero translation terms, so
    * AffineTransform.transform() on a pixel-delta Point2D gives the stage-micron delta.
    */
   private void loadPixelSizeAffine() {
      rawPixelSizeAffine_ = null;
      pixelSizeAffine_ = null;
      pixelSizeAffineInverse_ = null;
      if (pixelSizeUm_ <= 0) {
         return;
      }
      try {
         AffineTransform at = AffineUtils.doubleToAffine(
               studio_.core().getPixelSizeAffine(true));
         double affinePixelSize = AffineUtils.deducePixelSize(at);
         if (Math.abs(pixelSizeUm_ - affinePixelSize) > 0.1 * pixelSizeUm_) {
            studio_.logs().logMessage("Explorer: affine pixel size " + affinePixelSize
                  + " differs from declared " + pixelSizeUm_
                  + " by >10%; using scalar coordinate conversion");
            return;
         }
         if (inverseOrNull(at) == null) {
            studio_.logs().logMessage(
                  "Explorer: pixel-size affine is singular; using scalar coordinate conversion");
            return;
         }
         rawPixelSizeAffine_ = at;
         pixelSizeAffine_ = orientAffine(at);
         pixelSizeAffineInverse_ = inverseOrNull(pixelSizeAffine_);
      } catch (Exception e) {
         studio_.logs().logMessage("Explorer: could not load pixel-size affine ("
               + e.getMessage() + "); using scalar coordinate conversion");
      }
   }

   /**
    * Acquires multiple tiles sequentially, moving the stage between positions.
    * Stage step is based on the camera FOV x pixel size (stageTileWidthUm_/stageTileHeightUm_).
    */
   public void acquireMultipleTiles(List<Point> tiles) {
      final ExecutorService session = acquisitionExecutor_;
      if (!exploring_ || session == null || tiles.isEmpty()) {
         return;
      }
      if (settingsMismatch_) {
         return;
      }

      acquisitionInterrupted_ = false;

      final AtomicInteger batches = pendingBatches_;
      int batchCount = batches.incrementAndGet();
      if (batchCount == 1) {
         dataSource_.setAcquisitionInProgress(true);
         frame_.setAcquisitionInProgress(true);
      }

      for (Point tile : tiles) {
         dataSource_.addPendingTile(tile.x, tile.y);
      }
      redrawOverlay();

      final Runnable task = () -> {
         try {
            for (Point tile : tiles) {
               if (acquisitionInterrupted_ || session.isShutdown()) {
                  break;
               }
               if (settingsMismatch_) {
                  studio_.logs().logMessage(
                        "Explorer: aborting in-flight acquisition - settings changed "
                              + "(pixel size or ROI mismatch)");
                  acquisitionInterrupted_ = true;
                  break;
               }
               moveStageAndAcquireTile(tile.x, tile.y);
            }

         } catch (InterruptedException e) {
            // The session was closed while acquiring; nothing went wrong.
            studio_.logs().logMessage("Explorer: tile acquisition stopped, session closed");
         } catch (Exception e) {
            studio_.logs().logError(e, "Explorer: error during multi-tile acquisition");
         } finally {
            if (batches.decrementAndGet() == 0) {
               final ExplorerDataSource dataSource = dataSource_;
               if (dataSource != null) {
                  dataSource.setAcquisitionInProgress(false);
               }
               frame_.setAcquisitionInProgress(false);
            }
         }
      };
      submitUnlessClosed(session, task);
   }

   /**
    * Moves the stage to tile (row, col) on the session's tile grid and acquires it. Callers must
    * submit this to {@code acquisitionExecutor_} so stage moves stay serialized.
    *
    * @return completes with true once the tile is stored; see {@link #acquireSingleTile}.
    */
   private CompletableFuture<Boolean> moveStageAndAcquireTile(int row, int col)
         throws Exception {
      // Stage step in microns: derived from camera FOV (not pipeline-output tile size).
      // The pipeline may resize images, but the stage still moves by the camera FOV.
      // Whole-pixel overlap, rounded as the tile grid and storage round it; a fractional
      // step would make the sample creep relative to the grid with every tile.
      int canvasW = canvasCameraWidth();
      int canvasH = canvasCameraHeight();
      double effectivePixelStepX = canvasW - Math.round(canvasW * overlapPercentage_ / 100.0);
      double effectivePixelStepY = canvasH - Math.round(canvasH * overlapPercentage_ / 100.0);

      double targetX;
      double targetY;
      if (pixelSizeAffine_ != null) {
         Point2D.Double pixelOffset = new Point2D.Double(
               col * effectivePixelStepX, row * effectivePixelStepY);
         Point2D.Double stageOffset = new Point2D.Double();
         pixelSizeAffine_.transform(pixelOffset, stageOffset);
         targetX = initialStageX_ + stageOffset.x;
         targetY = initialStageY_ + stageOffset.y;
      } else {
         boolean swap = canvasSwapsCameraAxes();
         double effectiveStepWidthUm  = (swap ? stageTileHeightUm_ : stageTileWidthUm_)
               * effectivePixelStepX / canvasW;
         double effectiveStepHeightUm = (swap ? stageTileWidthUm_ : stageTileHeightUm_)
               * effectivePixelStepY / canvasH;
         targetX = initialStageX_ + col * effectiveStepWidthUm;
         targetY = initialStageY_ + row * effectiveStepHeightUm;
      }

      studio_.core().setXYPosition(targetX, targetY);
      studio_.core().waitForDevice(studio_.core().getXYStageDevice());
      Thread.sleep(100);

      return acquireSingleTile(row, col, targetX, targetY);
   }

   /**
    * Moves the stage to tile (row, col) and acquires it, blocking until it is stored and
    * displayed or has failed. Safe to call from any thread; Swing state is dispatched to the
    * EDT internally. Runs on {@code acquisitionExecutor_}, so a call made during a UI-driven
    * batch acquisition queues behind it rather than racing it for the stage.
    *
    * @throws IllegalStateException if no session is active, the dataset is read-only, or the
    *     pixel size/camera ROI has changed since session start
    * @throws IOException if the tile's acquisition failed, produced no data, or every image
    *     failed to store
    */
   public void acquireTileBlocking(int row, int col) throws Exception {
      final ExecutorService session = acquisitionExecutor_;
      if (!exploring_ || session == null) {
         throw new IllegalStateException("Explorer: no active session; call startExplore() "
               + "(or open the Explorer window) first.");
      }
      if (loadedData_) {
         throw new IllegalStateException("Explorer: the open dataset is read-only (opened via "
               + "openExplore()); a live session started with startExplore() is required to "
               + "acquire new tiles.");
      }
      if (settingsMismatch_) {
         throw new IllegalStateException("Explorer: pixel size or camera ROI has changed "
               + "since session start; revert to original settings before acquiring.");
      }

      acquisitionInterrupted_ = false;
      final AtomicInteger batches = pendingBatches_;
      int batchCount = batches.incrementAndGet();
      try {
         runOnEdt(() -> {
            if (batchCount == 1) {
               dataSource_.setAcquisitionInProgress(true);
               frame_.setAcquisitionInProgress(true);
            }
            dataSource_.addPendingTile(row, col);
            redrawOverlay();
         });

         Future<CompletableFuture<Boolean>> future;
         try {
            future = session.submit(() -> {
               if (session.isShutdown()) {
                  throw new IOException(
                        "Explorer: session stopped before the tile was acquired");
               }
               return moveStageAndAcquireTile(row, col);
            });
         } catch (RejectedExecutionException e) {
            throw new IOException("Explorer: session stopped before the tile was acquired");
         }
         CompletableFuture<Boolean> stored;
         try {
            stored = future.get();
         } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            throw cause instanceof Exception ? (Exception) cause : ee;
         }
         if (!waitForTileStored(stored)) {
            throw new IOException("Explorer: failed to acquire or store tile at row="
                    + row + ", col=" + col);
         }
      } finally {
         if (batches.decrementAndGet() == 0) {
            runOnEdt(() -> {
               dataSource_.setAcquisitionInProgress(false);
               frame_.setAcquisitionInProgress(false);
            });
         }
      }
   }

   /**
    * Waits for a tile's background write. Polls so a session stopped meanwhile (whose
    * shutdownNow() drops the queued completion task) cannot hang the caller.
    */
   private boolean waitForTileStored(CompletableFuture<Boolean> stored) throws Exception {
      while (true) {
         try {
            return stored.get(500, TimeUnit.MILLISECONDS);
         } catch (TimeoutException e) {
            if (!exploring_) {
               throw new IOException("Explorer: session stopped before the tile was stored");
            }
         }
      }
   }

   /** Runs {@code r} on the EDT, blocking the caller until it completes. */
   private static void runOnEdt(Runnable r) {
      if (SwingUtilities.isEventDispatchThread()) {
         r.run();
         return;
      }
      try {
         SwingUtilities.invokeAndWait(r);
      } catch (Exception e) {
         throw new RuntimeException(e);
      }
   }

   /**
    * Acquires a single tile via the MM acquisition engine and hands its images to storage.
    * Returns once the images are acquired; the disk write (and the tile's marking/display)
    * finishes on displayExecutor_, so the next stage move overlaps the write.
    * Images pass through the active application pipeline automatically.
    * This is called from within the acquisition executor.
    *
    * @param targetX commanded stage X of this tile, used when the image metadata has none
    * @param targetY commanded stage Y of this tile, used when the image metadata has none
    * @return completes with true if at least one image for this tile was stored; false if
    *     the test acquisition failed, produced no images, or every image failed to store
    */
   private CompletableFuture<Boolean> acquireSingleTile(int row, int col,
                                                        double targetX, double targetY) {
      try {
         SequenceSettings settings = studio_.acquisitions().getAcquisitionSettings();

         // Detect if the user changed MDA slice settings mid-session and warn once. Skipped
         // when this session ignores the MDA settings anyway (sessionUseCurrentSettings_):
         // the comparison against the session snapshot would be meaningless there.
         if (!mdaSliceOverrideWarningShown_ && !sessionUseCurrentSettings_) {
            boolean currentUseSlices = settings.useSlices() && !settings.slices().isEmpty();
            boolean slicesDiffer = (currentUseSlices != sessionUseSlices_)
                    || (sessionUseSlices_ && !settings.slices().equals(sessionSlices_));
            if (slicesDiffer) {
               mdaSliceOverrideWarningShown_ = true;
               SwingUtilities.invokeLater(() ->
                     JOptionPane.showMessageDialog(
                           frame_,
                           "<html><body style='width:350px'>"
                           + "The MDA slice (z-stack) settings were changed after this "
                           + "Explorer session started.<br><br>"
                           + "To keep the z-axis consistent across all tiles already "
                           + "acquired, the Explorer will continue using the "
                           + "<b>original slice settings</b> for the rest of this session."
                           + "<br><br>"
                           + "Start a new Explorer session if you want the updated "
                           + "slice settings to take effect."
                           + "</body></html>",
                           "Explorer: MDA Settings Override",
                           JOptionPane.INFORMATION_MESSAGE));
            }
         }

         // Use the z-axis decision locked at session start, not the current MDA
         // settings, so every tile in this session has the same axes shape.
         boolean useSlices = sessionUseSlices_;
         SequenceSettings.Builder sb = settings.copyBuilder()
                 .useFrames(false)
                 .useSlices(useSlices)
                 // Use the slice positions captured at session start, not the current MDA
                 // settings, so the z planes stay consistent even if the user edits the
                 // slice list mid-session (an empty list here would yield no z planes).
                 .slices(new java.util.ArrayList<>(sessionSlices_))
                 .usePositionList(false)
                 .save(false)
                 .shouldDisplayImages(false)
                 .isTestAcquisition(true);

         // Preserve channel settings from MDA, unless this session is pinned to the
         // microscope's current settings. Set explicitly: the settings copied from the MDA
         // carry useChannels == true, so the engine would switch presets without this.
         boolean useChannels = !sessionUseCurrentSettings_ && settings.useChannels();
         sb.useChannels(useChannels);
         if (!useChannels && !useSlices) {
            // AcquisitionEventIterator requires at least one acquisition function;
            // when no channels/slices/positions are used, enable a single frame.
            sb.useFrames(true).numFrames(1).intervalMs(0);
         }

         // The flag tells a closing session that there is an acquisition to halt.
         Datastore testStore = null;
         boolean started = false;
         tileAcquisitionRunning_ = true;
         try {
            if (exploring_) {
               started = true;
               testStore = studio_.acquisitions().runAcquisitionWithSettings(sb.build(), true);
            }
         } finally {
            tileAcquisitionRunning_ = false;
         }

         if (!exploring_) {
            return started ? abandonTile(testStore) : CompletableFuture.completedFuture(false);
         }

         if (testStore == null) {
            studio_.logs().showError("Explorer: test acquisition failed at row="
                    + row + ", col=" + col);
            return CompletableFuture.completedFuture(false);
         }

         if (testStore.getNumImages() == 0) {
            studio_.logs().showError("Explorer: test acquisition produced no images at row="
                    + row + ", col=" + col);
            freezeAndClose(testStore);
            return CompletableFuture.completedFuture(false);
         }

         // If this is the first tile, update tile dimensions from actual pipeline output
         if (tileWidth_ < 0) {
            // Read dimensions from the first image (pipeline may have resized)
            Iterable<Coords> coords = testStore.getUnorderedImageCoords();
            Coords firstCoords = coords.iterator().next();
            Image firstImage = testStore.getImage(firstCoords);
            if (firstImage != null) {
               // The Image Flipper has already transformed the pixels; fold its operator into
               // the orientation so the canvas still has the lowest stage X/Y at the top-left.
               boolean placementChanged = false;
               if (!flipperInPipeline_) {
                  PropertyMap userData = firstImage.getMetadata().getUserData();
                  if (userData != null
                        && userData.containsInteger("ImageFlipper-Rotation")
                        && userData.containsString("ImageFlipper-Mirror")) {
                     final int flipRot = userData.getInteger("ImageFlipper-Rotation", 0);
                     final boolean flipMirror = "On".equals(
                           userData.getString("ImageFlipper-Mirror", "Off"));
                     flipperInPipeline_ = true;
                     final int prevRot = placementRotation_;
                     final boolean prevMirror = placementMirror_;
                     resolveOrientation(flipRot, flipMirror);
                     placementChanged = prevRot != placementRotation_
                           || prevMirror != placementMirror_;
                     studio_.logs().logMessage("Explorer: Image Flipper detected (rot="
                           + flipRot + ", mirror=" + flipMirror + ")");
                  }
               }
               // Stored tiles are the pipeline output after Explorer's own orientation step.
               boolean tileSwap = sessionCorrectionRotation_ % 180 != 0;
               tileWidth_ = tileSwap ? firstImage.getHeight() : firstImage.getWidth();
               tileHeight_ = tileSwap ? firstImage.getWidth() : firstImage.getHeight();
               dataSource_.setTileDimensions(tileWidth_, tileHeight_);
               if (vesselOutlinePending_
                     || (placementChanged && dataSource_.getVesselAreaPx() != null)) {
                  updateVesselOutline();
               }
               // Tile dimensions are now known, so stageToPixel() works: show the position list.
               pushPositionListFovs();

               // Update storage overlap metadata with actual tile dimensions
               int overlapX = (int) Math.round(tileWidth_ * overlapPercentage_ / 100.0);
               int overlapY = (int) Math.round(tileHeight_ * overlapPercentage_ / 100.0);
               try {
                  JSONObject summaryMetadata = storage_.getSummaryMetadata();
                  summaryMetadata.put("GridPixelOverlapX", overlapX);
                  summaryMetadata.put("GridPixelOverlapY", overlapY);
                  summaryMetadata.put("Width", tileWidth_);
                  summaryMetadata.put("Height", tileHeight_);
               } catch (Exception e) {
                  studio_.logs().logError(e, "Explorer: failed to update overlap metadata");
               }
            }
         }

         // Store each channel image
         SummaryMetadata summaryMeta = testStore.getSummaryMetadata();
         List<PendingStore> submitted = new ArrayList<>();

         List<Coords> allCoords = new ArrayList<>();
         testStore.getUnorderedImageCoords().forEach(allCoords::add);
         // Sort by channel, then z-slice, for consistent ordering
         allCoords.sort((a, b) -> {
            int cmp = Integer.compare(a.getChannel(), b.getChannel());
            return cmp != 0 ? cmp : Integer.compare(a.getZSlice(), b.getZSlice());
         });
         // Only attach a "z" axis when this is a genuine z-stack (more than one plane);
         // single-plane acquisitions keep their original axes and create no z slider.
         // Locked at session start so the dataset's axes shape stays consistent even if
         // the MDA slice settings are edited mid-session (see sessionIsZStack_).
         boolean isZStack = sessionIsZStack_;

         // In current-settings mode the acquisition returns a single plane at channel index 0
         // whatever the scope is set to, so the summary metadata cannot say which preset it
         // came from. Read the live preset once per tile instead: switching presets between
         // tiles then yields a correctly named channel. A preset first acquired mid-session
         // is registered from the image itself (AxesBridge.registerChannel), which is also
         // what grows the Inspector's histogram panels, so no panel appears until its
         // channel actually has data.
         String currentModeChannel = sessionUseCurrentSettings_ ? currentChannelName() : null;

         // Focus position from the core, read at most once per tile and only for images
         // whose metadata lacks Z (each device query can cost tens of ms).
         Double tileCoreZ = null;
         boolean tileCoreZRead = false;

         for (Coords c : allCoords) {
            Image img = testStore.getImage(c);
            if (img == null) {
               continue;
            }
            if (sessionCorrectionMirror_ || sessionCorrectionRotation_ != 0) {
               try {
                  Object[] result = ImageTransformUtils.transformPixels(
                        img.getRawPixels(), img.getWidth(), img.getHeight(),
                        img.getBytesPerPixel(), sessionCorrectionMirror_,
                        sessionCorrectionRotation_);
                  img = studio_.data().createImage(
                        result[0], (Integer) result[1], (Integer) result[2],
                        img.getBytesPerPixel(), img.getNumComponents(),
                        img.getCoords(), orientedMetadata(img.getMetadata()));
               } catch (Exception e) {
                  studio_.logs().logError(e, "Explorer: pixel orientation correction failed");
               }
            }
            int channelIndex = c.getChannel();
            String channelName = currentModeChannel != null
                    ? currentModeChannel : summaryMeta.getSafeChannelName(channelIndex);
            // Pass the z-slice index only for z-stacks (-1 means "no z axis").
            int zIndex = isZStack ? c.getZSlice() : -1;
            Double zUm = img.getMetadata() != null ? img.getMetadata().getZPositionUm() : null;
            if (zUm == null) {
               if (!tileCoreZRead) {
                  tileCoreZRead = true;
                  tileCoreZ = readCoreZ();
               }
               zUm = tileCoreZ;
            }
            PendingStore pending = submitImage(img, row, col, channelName, zIndex,
                  targetX, targetY, zUm);
            if (pending != null) {
               submitted.add(pending);
            }
         }

         freezeAndClose(testStore);

         CompletableFuture<Boolean> result = new CompletableFuture<>();
         Runnable completion = () -> {
            List<HashMap<String, Object>> storedAxes = new ArrayList<>();
            List<Image> storedImages = new ArrayList<>();
            try {
               for (PendingStore p : submitted) {
                  try {
                     p.write.get();
                     storedAxes.add(p.axes);
                     storedImages.add(p.image);
                  } catch (ExecutionException e) {
                     reportStoreError(e.getCause() instanceof Exception
                           ? (Exception) e.getCause() : e);
                  }
               }
               finishStoredTile(row, col, storedAxes, storedImages);
            } catch (InterruptedException e) {
               Thread.currentThread().interrupt();
            } finally {
               result.complete(!storedAxes.isEmpty());
            }
         };
         ExecutorService completionExecutor = displayExecutor_;
         try {
            if (completionExecutor == null) {
               throw new RejectedExecutionException("session stopped");
            }
            completionExecutor.submit(completion);
         } catch (RejectedExecutionException e) {
            // Session is stopping; storage still flushes the writes in finishedWriting().
            result.complete(false);
         }
         return result;

      } catch (Exception e) {
         if (!exploring_) {
            // Failures of a tile that was cut short by closing the session are expected.
            return CompletableFuture.completedFuture(false);
         }
         studio_.logs().logError(e,
                  "Explorer: error acquiring tile at row=" + row + ", col=" + col);
         if (!tileAcquisitionErrorShown_) {
            tileAcquisitionErrorShown_ = true;
            studio_.logs().showError(e, "Explorer: error acquiring tile at row="
                    + row + ", col=" + col);
         }
         return CompletableFuture.completedFuture(false);
      }
   }

   /**
    * Runs on displayExecutor_ once a tile's images are on disk: marks the tile acquired and
    * pushes it to the viewer, so the overlay/read path never sees a half-written tile.
    */
   private void finishStoredTile(int row, int col, List<HashMap<String, Object>> storedAxes,
                                 List<Image> storedImages) {
      // Snapshot every field this task touches: stopExplore() nulls them from another
      // thread, and its shutdownNow() only interrupts this task, it does not wait for it.
      if (!exploring_) {
         return;
      }
      final TiledDataViewerDataViewerAPI viewerRef = mm2Viewer_;
      final TiledDataViewerDataProviderAPI providerRef = mm2DataProvider_;
      final ExplorerDataSource dataSourceRef = dataSource_;
      if (dataSourceRef != null) {
         dataSourceRef.invalidateImageKeysCache();
         // Marking an empty tile acquired would make the overlay/read path treat it as
         // complete.
         if (!storedAxes.isEmpty()) {
            dataSourceRef.markTileAcquired(row, col);
         }
      }
      if (viewer_ != null && !storedAxes.isEmpty()) {
         final List<HashMap<String, Object>> displayAxesList = new ArrayList<>();
         for (HashMap<String, Object> axes : storedAxes) {
            HashMap<String, Object> displayAxes = new HashMap<>(axes);
            displayAxes.remove("row");
            displayAxes.remove("column");
            displayAxesList.add(displayAxes);
         }
         for (int i = 0; i < storedImages.size() && i < displayAxesList.size(); i++) {
            if (providerRef != null) {
               // Use axes-only overload so the image is re-read from storage,
               // ensuring per-image metadata tags are included.
               providerRef.newImageArrived(storedAxes.get(i));
            }
            try {
               viewer_.newImageArrived(displayAxesList.get(i));
            } catch (NullPointerException e) {
               // NDViewer histogram not yet initialized
            }
         }
         if (viewerRef != null) {
            viewerRef.newTileArrived(storedImages, displayAxesList);
            // newTileArrived has now assigned an MM channel index to any channel this
            // tile introduced; give it its name so the Inspector does not label it
            // "channel <n>" (only the session's first channel is in the metadata).
            if (providerRef != null) {
               for (HashMap<String, Object> axes : displayAxesList) {
                  Object ch = axes.get("channel");
                  if (ch instanceof String) {
                     nameChannelInDisplaySettings((String) ch,
                             providerRef.getChannelIndex((String) ch));
                  }
               }
            }
         }
         try {
            viewer_.update();
         } catch (NullPointerException e) {
            // NDViewer histogram not yet initialized
         }
      }
      if (dataSourceRef != null) {
         dataSourceRef.removePendingTile(row, col);
      }
      redrawOverlay();
   }

   /** An image handed to storage whose disk write may still be in progress. */
   private static final class PendingStore {
      final Image image;
      final HashMap<String, Object> axes;
      final Future<?> write;

      PendingStore(Image image, HashMap<String, Object> axes, Future<?> write) {
         this.image = image;
         this.axes = axes;
         this.write = write;
      }
   }

   /**
    * Ends a tile whose acquisition was cut short because the session closed. Closing wakes this
    * thread while the engine may still be delivering images, and freezing the store under it
    * makes the engine throw, so the engine is stopped and waited for first.
    *
    * @param testStore the (possibly incomplete) result of the acquisition, or null
    */
   private CompletableFuture<Boolean> abandonTile(Datastore testStore) {
      studio_.acquisitions().abortAcquisition();
      boolean interrupted = Thread.interrupted();
      final long deadline = System.currentTimeMillis() + TILE_ABANDON_TIMEOUT_MS;
      while (studio_.acquisitions().isAcquisitionRunning()
            && System.currentTimeMillis() < deadline) {
         try {
            Thread.sleep(50);
         } catch (InterruptedException e) {
            interrupted = true;
         }
      }
      awaitEngineIdle();
      if (testStore != null) {
         freezeAndClose(testStore);
      }
      if (interrupted) {
         Thread.currentThread().interrupt();
      }
      return CompletableFuture.completedFuture(false);
   }

   /**
    * An aborted acquisition reports itself finished while the engine still works through the
    * events it had queued; MM unloading the devices under those makes them fail. The engine
    * keeps the acquisition listed until it has gone through all of them.
    */
   private void awaitEngineIdle() {
      final long deadline = System.currentTimeMillis() + ENGINE_IDLE_TIMEOUT_MS;
      try {
         while (AcquisitionAPI.anyAcquisitionsRunning()) {
            if (System.currentTimeMillis() > deadline) {
               studio_.logs().logMessage("Explorer: the acquisition engine was still busy "
                     + "after " + ENGINE_IDLE_TIMEOUT_MS + " ms");
               return;
            }
            Thread.sleep(50);
         }
         // The engine's final event may still be executing when the listing clears.
         Thread.sleep(ENGINE_SETTLE_MS);
      } catch (InterruptedException e) {
         Thread.currentThread().interrupt();
      }
   }

   private void freezeAndClose(Datastore store) {
      try {
         store.freeze();
      } catch (IOException ignored) {
         studio_.logs().logError("Explorer: IOException ignored on store freeze");
      }
      try {
         store.close();
      } catch (IOException ignored) {
         studio_.logs().logError("Explorer: IOException ignored on store close");
      }
   }

   /**
    * Hands a single image to storage at the specified tile position and channel, without
    * waiting for the disk write.
    *
    * @param zIndex z-slice index for a z-stack, or -1 when there is no z axis
    *               (single-plane acquisition).
    * @param fallbackX stage X to record when the image metadata has none
    * @param fallbackY stage Y to record when the image metadata has none
    * @param zUm focus position to record, or null if unknown
    * @return the pending write, or null if the image could not be submitted
    */
   private PendingStore submitImage(Image image, int row, int col,
                                    String channelName, int zIndex,
                                    double fallbackX, double fallbackY, Double zUm) {
      if (storage_ == null) {
         studio_.logs().logError("Explorer: storage is null, cannot store image");
         return null;
      }
      try {
         Metadata md = image.getMetadata();
         JSONObject tags = initialTags(md);
         tags.put("ElapsedTime-ms", System.currentTimeMillis());
         tags.put("Width", image.getWidth());
         tags.put("Height", image.getHeight());
         // "BitDepth" is significant bits; PixelType/BytesPerPixel describe the stored array
         // type and so use bitDepth_ instead.
         tags.put("BitDepth", significantBitDepth_);
         tags.put("PixelType", isRGB_ ? "RGB32" : (bitDepth_ <= 8 ? "GRAY8" : "GRAY16"));
         tags.put("BytesPerPixel", isRGB_ ? 4 : (bitDepth_ <= 8 ? 1 : 2));
         tags.put("NumComponents", isRGB_ ? 3 : 1);
         tags.put("PixelSizeUm", pixelSizeUm_);

         // Per-image metadata for MM Inspector "Plane Metadata" panel. Values the engine
         // recorded with the image win; device queries are slow on some controllers.
         String camera = md != null ? md.getCamera() : null;
         if (camera == null || camera.isEmpty()) {
            try {
               camera = studio_.core().getCameraDevice();
            } catch (Exception ignore) {
               if (loggedMetadataWarnings_.add("Camera")) {
                  studio_.logs().logError("Explorer: camera device not found");
               }
            }
         }
         if (camera != null) {
            tags.put("Camera", camera);
         }
         Double exposureMs = md != null ? md.getExposureMs() : null;
         if (exposureMs == null) {
            try {
               exposureMs = studio_.core().getExposure();
            } catch (Exception ignore) {
               if (loggedMetadataWarnings_.add("Exposure-ms")) {
                  studio_.logs().logError("Explorer: exposure not found");
               }
            }
         }
         if (exposureMs != null) {
            tags.put("Exposure-ms", exposureMs);
         }
         // Fallback is the tile's commanded position: the stage finished moving there
         // (waitForDevice) just before the acquisition.
         Double mdX = md != null ? md.getXPositionUm() : null;
         Double mdY = md != null ? md.getYPositionUm() : null;
         tags.put("XPositionUm", mdX != null ? mdX : fallbackX);
         tags.put("YPositionUm", mdY != null ? mdY : fallbackY);
         if (zUm != null) {
            tags.put("ZPositionUm", zUm);
         }
         tags.put("UUID", java.util.UUID.randomUUID().toString());
         tags.put("ReceivedTime", RECEIVED_TIME_FORMAT.format(java.time.Instant.now()));

         AcqEngMetadata.createAxes(tags);
         AcqEngMetadata.setAxisPosition(tags, "row", row);
         AcqEngMetadata.setAxisPosition(tags, "column", col);
         AcqEngMetadata.setAxisPosition(tags, "channel", channelName);
         if (zIndex >= 0) {
            AcqEngMetadata.setAxisPosition(tags, "z", zIndex);
         }

         HashMap<String, Object> axes = AcqEngMetadata.getAxes(tags);
         Future<?> future = storage_.putImageMultiRes(
                 image.getRawPixels(),
                 tags,
                 axes,
                 isRGB_,
                 bitDepth_,
                 image.getHeight(),
                 image.getWidth());
         // Only queues work on the storage's writer thread (a no-op once the level exists).
         storage_.increaseMaxResolutionLevel(4);
         return new PendingStore(image, axes, future);

      } catch (Exception e) {
         reportStoreError(e);
         return null;
      }
   }

   /**
    * Tags holding everything the engine recorded with the image (incl. the system state when
    * the core is set to include it), as an MDA would save it; the caller adds its own on top.
    */
   private JSONObject initialTags(Metadata md) {
      if (md instanceof DefaultMetadata) {
         try {
            return new JSONObject(NonPropertyMapJSONFormats.metadata()
                  .toJSON(((DefaultMetadata) md).toPropertyMap()));
         } catch (Exception e) {
            if (loggedMetadataWarnings_.add("ImageMetadata")) {
               studio_.logs().logError(e, "Explorer: could not copy image metadata");
            }
         }
      }
      return new JSONObject();
   }

   /** Current focus position from the core, or null (logged once) if it cannot be read. */
   private Double readCoreZ() {
      try {
         return studio_.core().getPosition();
      } catch (Exception e) {
         if (loggedMetadataWarnings_.add("ZPositionUm")) {
            studio_.logs().logError("Explorer: Z position not found");
         }
         return null;
      }
   }

   private void reportStoreError(Exception e) {
      studio_.logs().logError(e, "Explorer: failed to store image");
      if (!storeImageErrorShown_) {
         storeImageErrorShown_ = true;
         studio_.logs().showError(e, "Explorer: failed to store image");
      }
   }

   // ===================== Stage position overlay =====================

   private void updateStagePositionPixel() {
      if (dataSource_ == null) {
         return;
      }
      try {
         double stageX = studio_.core().getXPosition();
         double stageY = studio_.core().getYPosition();
         Point2D.Double pixel = stageToPixel(stageX, stageY);
         dataSource_.setStagePositionPixel(pixel);
      } catch (Exception e) {
         // Stage not available
      }
   }

   private void startStagePositionPolling() {
      stagePollingExecutor_.scheduleWithFixedDelay(() -> {
         if (dataSource_ == null) {
            return;
         }
         try {
            // Detect camera ROI changes (no dedicated MM event for this)
            int newW = (int) studio_.core().getImageWidth();
            int newH = (int) studio_.core().getImageHeight();
            if (newW != cameraWidth_ || newH != cameraHeight_) {
               cameraWidth_ = newW;
               cameraHeight_ = newH;
               stageTileWidthUm_  = cameraWidth_  * pixelSizeUm_;
               stageTileHeightUm_ = cameraHeight_ * pixelSizeUm_;
               updateSettingsMismatch();
               // Camera ROI is the one stage-to-pixel input with no MM event; refresh the
               // position-list FOVs here (the event handlers cover pixel-size/affine/list changes).
               pushPositionListFovs();
               // A changed FOV size changes which tiles fall inside an active ROI; recompute the
               // grid preview too (no-op when no ROI is active).
               onPositionRoiChanged();
            }

            double stageX = studio_.core().getXPosition();
            double stageY = studio_.core().getYPosition();
            Point2D.Double pixel = stageToPixel(stageX, stageY);
            dataSource_.setStagePositionPixel(pixel);
            redrawOverlay();
         } catch (Exception e) {
            // Stage or camera not available
         }
      }, 0, 500, TimeUnit.MILLISECONDS);
   }

   private Point2D.Double stageToPixel(double stageX, double stageY) {
      int tw = dataSource_ != null ? dataSource_.getTileWidth() : -1;
      int th = dataSource_ != null ? dataSource_.getTileHeight() : -1;
      if (tw <= 0 || th <= 0 || initialPixelSizeUm_ <= 0) {
         return null;
      }
      int overlapPixelsX = (int) Math.round(tw * overlapPercentage_ / 100.0);
      int overlapPixelsY = (int) Math.round(th * overlapPercentage_ / 100.0);
      double effectiveTileWidth = tw - overlapPixelsX;
      double effectiveTileHeight = th - overlapPixelsY;
      double stageOffsetX = stageX - initialStageX_;
      double stageOffsetY = stageY - initialStageY_;

      double camPixelDeltaX;
      double camPixelDeltaY;
      if (initialPixelSizeAffineInverse_ != null) {
         // Use the session-start affine so position is always in the tile-grid coordinate system.
         Point2D.Double stageOffset = new Point2D.Double(stageOffsetX, stageOffsetY);
         Point2D.Double camDelta = new Point2D.Double();
         initialPixelSizeAffineInverse_.transform(stageOffset, camDelta);
         camPixelDeltaX = camDelta.x;
         camPixelDeltaY = camDelta.y;
      } else {
         // Use the session-start pixel size so position stays fixed in the tile-grid coordinate
         // system regardless of subsequent pixel-size changes.
         camPixelDeltaX = stageOffsetX / initialPixelSizeUm_;
         camPixelDeltaY = stageOffsetY / initialPixelSizeUm_;
      }
      // Scale from camera-pixel space to canvas (pipeline-output) pixel space.
      final int camW = canvasInitialCameraWidth();
      final int camH = canvasInitialCameraHeight();
      double pipelineScaleX = (tw > 0 && camW > 0) ? (double) tw / camW : 1.0;
      double pipelineScaleY = (th > 0 && camH > 0) ? (double) th / camH : 1.0;
      double pixelX = camPixelDeltaX * pipelineScaleX + effectiveTileWidth  / 2.0;
      double pixelY = camPixelDeltaY * pipelineScaleY + effectiveTileHeight / 2.0;
      return new Point2D.Double(pixelX, pixelY);
   }

   // ===================== Viewer interaction methods =====================

   public void pan(int dx, int dy) {
      if (viewer_ != null) {
         viewer_.pan(dx, dy);
      }
   }

   public void zoom(double factor, Point mouseLocation) {
      if (viewer_ != null) {
         viewer_.zoom(factor, mouseLocation);
      }
   }

   public Point2D.Double getViewOffset() {
      if (viewer_ != null) {
         return viewer_.getViewOffset();
      }
      return new Point2D.Double(0, 0);
   }

   public double getMagnification() {
      if (viewer_ != null) {
         return viewer_.getMagnification();
      }
      return 1.0;
   }

   public double getOverlapPercentage() {
      return overlapPercentage_;
   }

   /** Pixel size (microns) recorded at session start. */
   public double getSessionPixelSizeUm() {
      return initialPixelSizeUm_;
   }

   /**
    * Ratio of current pixel size to the session-start pixel size.
    * Used to scale the red FOV indicator on the canvas when the objective changes.
    * Returns 1.0 when there is no change.
    */
   public double getPixelSizeRatio() {
      if (initialPixelSizeUm_ <= 0) {
         return 1.0;
      }
      return pixelSizeUm_ / initialPixelSizeUm_;
   }

   public void redrawOverlay() {
      if (viewer_ != null) {
         viewer_.redrawOverlay();
      }
   }

   /**
    * Lets the Inspector's per-image panels show the selected tile (x = row, y = column).
    *
    * @param tile the selection's anchor tile, or null when nothing is selected
    */
   public void onSelectedTileChanged(Point tile) {
      final TiledDataViewerDataViewerAPI viewer = mm2Viewer_;
      if (viewer == null) {
         return;
      }
      if (tile == null) {
         viewer.clearSelectedTile();
      } else {
         viewer.selectTile(tile.x, tile.y);
      }
   }

   public boolean isExploring() {
      return exploring_;
   }

   /**
    * Moves the stage so that the given pixel position becomes the center of the FOV.
    */
   public void moveStageToPixelPosition(double pixelX, double pixelY) {
      final ExecutorService session = acquisitionExecutor_;
      if (!exploring_ || session == null) {
         return;
      }
      // A second window must not move the stage under the session that is acquiring tiles.
      final ExplorerManager main = frame_.getExplorerManager();
      if (main != this && main != null && main.isAcquiring()) {
         return;
      }
      submitUnlessClosed(session, () -> {
         try {
            Point2D.Double target = pixelToStageSessionFrame(pixelX, pixelY);
            if (target == null || session.isShutdown()) {
               return;
            }
            studio_.core().setXYPosition(target.x, target.y);
            studio_.core().waitForDevice(studio_.core().getXYStageDevice());
         } catch (Exception e) {
            studio_.logs().logError(e, "Explorer: error moving stage");
         }
      });
   }

   /**
    * Converts a full-resolution canvas pixel coordinate (the center of a tile/FOV) to the
    * stage coordinate it represents, using the SESSION-START pixel size / affine. This keeps
    * canvas positions mapped to consistent physical stage positions regardless of the current
    * objective. Returns null if the conversion is not possible (no tile dimensions yet).
    */
   private Point2D.Double pixelToStageSessionFrame(double pixelX, double pixelY) {
      int tw = dataSource_ != null ? dataSource_.getTileWidth() : canvasCameraWidth();
      int th = dataSource_ != null ? dataSource_.getTileHeight() : canvasCameraHeight();
      if (tw <= 0 || th <= 0) {
         return null;
      }
      int overlapPixelsX = (int) Math.round(tw * overlapPercentage_ / 100.0);
      int overlapPixelsY = (int) Math.round(th * overlapPercentage_ / 100.0);
      double effectiveTileWidth = tw - overlapPixelsX;
      double effectiveTileHeight = th - overlapPixelsY;

      double offsetPixelX = pixelX - effectiveTileWidth / 2.0;
      double offsetPixelY = pixelY - effectiveTileHeight / 2.0;

      final int camW = canvasInitialCameraWidth();
      final int camH = canvasInitialCameraHeight();
      double pipelineScaleX = (tw > 0 && camW > 0) ? (double) camW / tw : 1.0;
      double pipelineScaleY = (th > 0 && camH > 0) ? (double) camH / th : 1.0;

      double targetX;
      double targetY;
      if (initialPixelSizeAffine_ != null) {
         // Convert canvas-pixel delta to camera-pixel delta using initial camera dims,
         // then apply the session-start affine (forward: camera-pixel -> stage-micron).
         Point2D.Double camPixelDelta = new Point2D.Double(
               offsetPixelX * pipelineScaleX, offsetPixelY * pipelineScaleY);
         Point2D.Double stageOffset = new Point2D.Double();
         initialPixelSizeAffine_.transform(camPixelDelta, stageOffset);
         targetX = initialStageX_ + stageOffset.x;
         targetY = initialStageY_ + stageOffset.y;
      } else {
         targetX = initialStageX_ + offsetPixelX * pipelineScaleX * initialPixelSizeUm_;
         targetY = initialStageY_ + offsetPixelY * pipelineScaleY * initialPixelSizeUm_;
      }
      return new Point2D.Double(targetX, targetY);
   }

   // ===================== Create Positions =====================

   private static final DecimalFormat FMT_POS = new DecimalFormat("000");

   /**
    * Enters or leaves position-draw mode. Only allowed for a live (Started) session, not for
    * an opened (read-only) dataset. Passing {@link ExplorerDataSource.PositionTool#NONE} leaves
    * draw mode. Sets the canvas cursor accordingly.
    */
   public void setPositionDrawTool(ExplorerDataSource.PositionTool tool) {
      if (dataSource_ == null) {
         return;
      }
      if (!exploring_ || loadedData_) {
         dataSource_.setPositionTool(ExplorerDataSource.PositionTool.NONE);
         return;
      }
      boolean drawing = tool != null && tool != ExplorerDataSource.PositionTool.NONE;
      if (!drawing) {
         // Leaving draw mode ends the whole Create-Positions flow: close Refine Z and drop points.
         cancelRefineZ();
         if (refineZFrame_ != null) {
            refineZFrame_.dispose(); // disposes -> onRefineZFrameClosed disarms the canvas
         }
         synchronized (refineZPoints_) {
            refineZPoints_.clear();
         }
         dataSource_.setRefineZMarkers(null);
         dataSource_.setRefineZThumbnails(null);
      }
      dataSource_.setPositionTool(tool);
      if (viewer_ != null) {
         viewer_.getCanvasJPanel().setCursor(java.awt.Cursor.getPredefinedCursor(
               drawing ? java.awt.Cursor.CROSSHAIR_CURSOR : java.awt.Cursor.DEFAULT_CURSOR));
      }
      redrawOverlay();
   }

   /** Discards the current Create-Positions ROI. */
   public void clearPositionRoi() {
      if (dataSource_ != null) {
         dataSource_.clearPositionRoi();
         redrawOverlay();
      }
   }

   /** True when a completed Create-Positions ROI exists. */
   public boolean hasPositionRoi() {
      return dataSource_ != null && dataSource_.hasPositionRoi();
   }

   /**
    * Notifies that the ROI state changed: refreshes the live position preview (grey FOVs) and
    * the Generate button. Called from ExplorerDataSource when an ROI is completed or cleared.
    */
   public void onPositionRoiChanged() {
      SwingUtilities.invokeLater(() -> updatePositionPreview(frame_.isWithinVesselSelected()));
   }

   /**
    * Recomputes the position grid for the current ROI and shows it as grey FOV rectangles on
    * the overlay WITHOUT committing it to the MM position list. Safe to call repeatedly (on ROI
    * completion and when the "within vessel" checkbox toggles). Clears the preview when there is
    * no usable ROI.
    */
   public void updatePositionPreview(boolean withinVesselOnly) {
      positionPreview_ = null;
      if (dataSource_ == null || !exploring_ || loadedData_ || !hasPositionRoi()) {
         if (dataSource_ != null) {
            dataSource_.setGeneratedPositionCenters(null);
            redrawOverlay();
         }
         if (!viewerOnly_) {
            frame_.setGenerateEnabled(false);
         }
         updateRefineZMap();
         return;
      }
      try {
         PositionGridResult preview = computePositionGrid(withinVesselOnly);
         positionPreview_ = preview;
         dataSource_.setGeneratedPositionCenters(preview.centersPx);
         redrawOverlay();
         String status = preview.posList.getNumberOfPositions() + " positions ("
               + preview.regionLabel + ")";
         if (preview.warning != null) {
            status = preview.warning + " (" + status + ")";
         }
         frame_.setPositionStatus(status);
         frame_.setGenerateEnabled(true);
      } catch (Exception ex) {
         dataSource_.setGeneratedPositionCenters(null);
         redrawOverlay();
         frame_.setPositionStatus(ex.getMessage());
         frame_.setGenerateEnabled(false);
      }
      updateRefineZMap();
   }

   /**
    * Commits the previewed positions to the MM position list. Positions are sized using the
    * CURRENT pixel size and camera FOV. When {@code withinVesselOnly} is true the ROI is first
    * intersected with the vessel boundary. The grid is recomputed so the committed list reflects
    * the latest hardware/checkbox state, then a region counter is advanced so the next region
    * gets a fresh identifier.
    */
   public void createPositionsFromRoi(boolean withinVesselOnly) {
      if (dataSource_ == null || !exploring_ || loadedData_ || !hasPositionRoi()) {
         frame_.setPositionStatus("Draw an ROI first.");
         return;
      }
      PositionGridResult result;
      try {
         result = computePositionGrid(withinVesselOnly);
      } catch (Exception ex) {
         frame_.setPositionStatus(ex.getMessage());
         return;
      }
      PositionList existing = studio_.positions().getPositionList();
      for (int i = 0; i < result.posList.getNumberOfPositions(); i++) {
         existing.addPosition(result.posList.getPosition(i));
      }
      studio_.positions().setPositionList(existing);
      studio_.app().showPositionList();
      dataSource_.setGeneratedPositionCenters(result.centersPx);
      redrawOverlay();
      // Advance the region counter so a subsequent ROI gets the next identifier.
      regionCounter_++;
      String status = "Added " + result.posList.getNumberOfPositions() + " positions ("
            + result.regionLabel + ")";
      if (result.warning != null) {
         status = result.warning + " (" + status + ")";
      }
      frame_.setPositionStatus(status);
      // Refresh the preview (now showing the NEXT region's identifier) and keep the ROI.
      updatePositionPreview(withinVesselOnly);
   }

   /** Holds the result of a position-grid computation. */
   private static final class PositionGridResult {
      private final PositionList posList;
      // centersPx feeds the grey overlay preview, which sizes each FOV at paint time. (The ROI
      // intersection test that accepts/rejects tiles uses a compute-time rectangle locally in
      // computePositionGrid, sized to current hardware; it is not stored on the result.)
      private final java.util.List<Point2D.Double> centersPx;
      private final java.util.List<Tile> tiles;
      private final String warning;
      private final String regionLabel;

      private PositionGridResult(PositionList posList,
            java.util.List<Point2D.Double> centersPx,
            java.util.List<Tile> tiles, String warning, String regionLabel) {
         this.posList = posList;
         this.centersPx = centersPx;
         this.tiles = tiles;
         this.warning = warning;
         this.regionLabel = regionLabel;
      }
   }

   /** Returns the accepted, ordered tiles for the current ROI (used by automatic Refine Z). */
   private java.util.List<Tile> collectAcceptedTiles(boolean withinVesselOnly) throws Exception {
      return computePositionGrid(withinVesselOnly).tiles;
   }

   /**
    * Drops tiles within {@code margin} grid tiles of the edge of the occupied region, per well.
    * The edge is followed raggedly: a tile is excluded when it is within {@code margin} of the
    * first/last occupied column in its own grid row OR of the first/last occupied row in its own
    * grid column. This removes the outer ring(s) of tiles - which often only partially overlap the
    * sample and make autofocus fail - while tracking a non-rectangular (curved/diagonal) ROI
    * outline rather than a plain bounding box. Returns the kept tiles (input order preserved).
    */
   private java.util.List<Tile> excludeEdgeTiles(java.util.List<Tile> tiles, int margin) {
      if (margin <= 0 || tiles.isEmpty()) {
         return new java.util.ArrayList<>(tiles);
      }
      // Per-well occupied extents: for each (well,row) the min/max col, for each (well,col) the
      // min/max row. Non-plate tiles share a single well key of 0.
      java.util.Map<Long, int[]> colRangeByRow = new java.util.HashMap<>(); // {minCol,maxCol}
      java.util.Map<Long, int[]> rowRangeByCol = new java.util.HashMap<>(); // {minRow,maxRow}
      for (Tile t : tiles) {
         long well = wellKeyOf(t);
         long rowKey = (well << 24) ^ (t.row & 0xffffffL);
         long colKey = (well << 24) ^ (t.col & 0xffffffL);
         int[] cr = colRangeByRow.get(rowKey);
         if (cr == null) {
            colRangeByRow.put(rowKey, new int[] {t.col, t.col});
         } else {
            cr[0] = Math.min(cr[0], t.col);
            cr[1] = Math.max(cr[1], t.col);
         }
         int[] rr = rowRangeByCol.get(colKey);
         if (rr == null) {
            rowRangeByCol.put(colKey, new int[] {t.row, t.row});
         } else {
            rr[0] = Math.min(rr[0], t.row);
            rr[1] = Math.max(rr[1], t.row);
         }
      }
      java.util.List<Tile> kept = new java.util.ArrayList<>();
      for (Tile t : tiles) {
         long well = wellKeyOf(t);
         int[] cr = colRangeByRow.get((well << 24) ^ (t.row & 0xffffffL));
         int[] rr = rowRangeByCol.get((well << 24) ^ (t.col & 0xffffffL));
         boolean edge = (t.col - cr[0] < margin) || (cr[1] - t.col < margin)
               || (t.row - rr[0] < margin) || (rr[1] - t.row < margin);
         if (!edge) {
            kept.add(t);
         }
      }
      return kept;
   }

   /** Packs a tile's well {row,col} (or 0 for non-plate) into a stable long key. */
   private static long wellKeyOf(Tile t) {
      if (t.well == null) {
         return 0L;
      }
      return ((long) t.well[0] << 32) | (t.well[1] & 0xffffffffL);
   }

   /**
    * Chooses up to {@code n} tiles TOTAL, spread across the given set using farthest-point sampling
    * in stage space. On multi-well plates the total budget {@code n} is distributed across the
    * occupied wells (each occupied well gets at least one point until the budget is exhausted), so
    * dense plates do not explode into hundreds of autofocus points.
    */
   private java.util.List<Tile> chooseSpreadTiles(java.util.List<Tile> tiles, int n) {
      java.util.List<Tile> result = new java.util.ArrayList<>();
      if (tiles.isEmpty() || n <= 0) {
         return result;
      }
      // Group by well so the budget is spread across wells; non-plate -> single group.
      java.util.Map<Long, java.util.List<Tile>> byWell = new java.util.LinkedHashMap<>();
      for (Tile t : tiles) {
         byWell.computeIfAbsent(wellKeyOf(t), k -> new java.util.ArrayList<>()).add(t);
      }
      int nWells = byWell.size();
      // Distribute n across wells: a base count each, plus one extra to the first 'remainder'
      // wells. When n < nWells only the first n wells get a point (base 0, remainder n).
      int base = n / nWells;
      int remainder = n % nWells;
      int idx = 0;
      for (java.util.List<Tile> group : byWell.values()) {
         int budget = base + (idx < remainder ? 1 : 0);
         if (budget > 0) {
            result.addAll(farthestPointSample(group, Math.min(budget, group.size())));
         }
         idx++;
      }
      return result;
   }

   /**
    * Orders the chosen autofocus tiles into a short stage route to minimize XY travel. Uses a
    * greedy nearest-neighbor tour seeded at the current stage position (so the first hop is short
    * too), then a 2-opt cleanup pass to remove the obvious crossings the greedy pass leaves. Point
    * counts here are small (a handful per run), so the O(n^2)/O(n^3) cost is negligible. On
    * multi-well plates the chosen points are already spatially clustered per well, so nearest-
    * neighbor naturally finishes one well before crossing to the next.
    */
   private java.util.List<Tile> orderForTravel(java.util.List<Tile> chosen) {
      if (chosen.size() <= 2) {
         return chosen;
      }
      java.util.List<Tile> remaining = new java.util.ArrayList<>(chosen);

      // Seed at the tile nearest the current stage position when it is readable, else the first.
      double curX = 0;
      double curY = 0;
      boolean haveCur = false;
      try {
         String xy = studio_.core().getXYStageDevice();
         if (xy != null && !xy.isEmpty()) {
            curX = studio_.core().getXPosition(xy);
            curY = studio_.core().getYPosition(xy);
            haveCur = true;
         }
      } catch (Exception ignore) {
         // Stage position unavailable -- start from the first chosen tile.
      }
      Tile start = remaining.get(0);
      if (haveCur) {
         double best = Double.MAX_VALUE;
         for (Tile t : remaining) {
            double d = dist2(t.stageX, t.stageY, curX, curY);
            if (d < best) {
               best = d;
               start = t;
            }
         }
      }
      remaining.remove(start);
      java.util.List<Tile> route = new java.util.ArrayList<>(chosen.size());
      route.add(start);

      // Greedy nearest-neighbor.
      while (!remaining.isEmpty()) {
         Tile last = route.get(route.size() - 1);
         Tile next = remaining.get(0);
         double best = Double.MAX_VALUE;
         for (Tile t : remaining) {
            double d = dist2(last.stageX, last.stageY, t.stageX, t.stageY);
            if (d < best) {
               best = d;
               next = t;
            }
         }
         remaining.remove(next);
         route.add(next);
      }

      twoOpt(route);
      return route;
   }

   /** In-place 2-opt improvement of an open tour (route start/end are not joined). */
   private void twoOpt(java.util.List<Tile> route) {
      int n = route.size();
      boolean improved = true;
      while (improved) {
         improved = false;
         for (int i = 0; i < n - 1; i++) {
            for (int k = i + 1; k < n; k++) {
               // Reversing route[i..k] changes only the edges entering i and leaving k.
               double before = (i > 0 ? edge(route, i - 1, i) : 0)
                     + (k < n - 1 ? edge(route, k, k + 1) : 0);
               double after = (i > 0 ? edge(route, i - 1, k) : 0)
                     + (k < n - 1 ? edge(route, i, k + 1) : 0);
               if (after + 1e-6 < before) {
                  java.util.Collections.reverse(route.subList(i, k + 1));
                  improved = true;
               }
            }
         }
      }
   }

   /** Euclidean stage distance between route entries a and b. */
   private double edge(java.util.List<Tile> route, int a, int b) {
      Tile ta = route.get(a);
      Tile tb = route.get(b);
      return Math.sqrt(dist2(ta.stageX, ta.stageY, tb.stageX, tb.stageY));
   }

   private static double dist2(double x1, double y1, double x2, double y2) {
      double dx = x1 - x2;
      double dy = y1 - y2;
      return dx * dx + dy * dy;
   }

   /** Farthest-point sampling of {@code count} tiles from {@code group} (Euclidean stage XY). */
   private java.util.List<Tile> farthestPointSample(java.util.List<Tile> group, int count) {
      java.util.List<Tile> chosen = new java.util.ArrayList<>();
      if (group.isEmpty() || count <= 0) {
         return chosen;
      }
      // Seed with the tile nearest the group's centroid for a stable first pick.
      double cx = 0;
      double cy = 0;
      for (Tile t : group) {
         cx += t.stageX;
         cy += t.stageY;
      }
      cx /= group.size();
      cy /= group.size();
      Tile seed = group.get(0);
      double best = Double.MAX_VALUE;
      for (Tile t : group) {
         double d = (t.stageX - cx) * (t.stageX - cx) + (t.stageY - cy) * (t.stageY - cy);
         if (d < best) {
            best = d;
            seed = t;
         }
      }
      chosen.add(seed);
      while (chosen.size() < count) {
         Tile bestTile = null;
         double bestDist = -1.0;
         for (Tile t : group) {
            if (chosen.contains(t)) {
               continue;
            }
            double nearest = Double.MAX_VALUE;
            for (Tile c : chosen) {
               double dx = t.stageX - c.stageX;
               double dy = t.stageY - c.stageY;
               double d = dx * dx + dy * dy;
               if (d < nearest) {
                  nearest = d;
               }
            }
            if (nearest > bestDist) {
               bestDist = nearest;
               bestTile = t;
            }
         }
         if (bestTile == null) {
            break;
         }
         chosen.add(bestTile);
      }
      return chosen;
   }

   /**
    * Computes the tile-grid position list and FOV rectangles for the current ROI. Pure
    * computation (plus current-hardware reads); does not mutate the MM position list. A tile is
    * included if its FOV rectangle overlaps the (optionally vessel-clipped) ROI shape. Positions
    * are ordered serpentine, prefixed with a region identifier, and include every checked stage.
    */
   private PositionGridResult computePositionGrid(boolean withinVesselOnly) throws Exception {
      final Area roiAreaPx = dataSource_.getPositionRoiAreaPx();
      if (roiAreaPx == null) {
         throw new Exception("Draw an ROI first.");
      }
      if (withinVesselOnly) {
         Area vesselArea = dataSource_.getVesselAreaPx();
         if (vesselArea != null) {
            roiAreaPx.intersect(vesselArea);
         }
      }
      if (roiAreaPx.isEmpty()) {
         throw new Exception("ROI does not overlap the vessel.");
      }

      // ---- Live hardware: affine + FOV for the new position grid ----
      // The grid is sized by the CURRENT pixel size from getPixelSizeUm(); the affine is used only
      // for step-vector DIRECTION (rotation/shear). The affine's own scale can be stale (it does
      // not always vary per objective), so we normalize it to the current pixel size below.
      double livePixelSizeUm = 0.0;
      try {
         livePixelSizeUm = studio_.core().getPixelSizeUm();
      } catch (Exception ignore) {
         // Core unavailable -- fall back below.
      }
      if (livePixelSizeUm <= 0.0) {
         livePixelSizeUm = pixelSizeUm_ > 0 ? pixelSizeUm_ : 1.0;
      }
      AffineTransform pixToStage = null;
      double affineScale = 1.0;
      try {
         AffineTransform at = AffineUtils.doubleToAffine(
               studio_.core().getPixelSizeAffine(true));
         double affinePixelSize = AffineUtils.deducePixelSize(at);
         if (affinePixelSize > 0.0) {
            // Canvas orientation, so grid row/col 0 is the lowest stage X/Y like on screen.
            pixToStage = orientAffine(at);
            // Rescale the affine's vectors from its (possibly stale) pixel size to the current one
            // so directions are preserved but magnitudes match getPixelSizeUm().
            affineScale = livePixelSizeUm / affinePixelSize;
         }
      } catch (Exception ignore) {
         // No affine configured -- scalar fallback below.
      }

      // Camera image size along the canvas axes, matching the oriented affine above.
      final boolean swapAxes = canvasSwapsCameraAxes();
      int rawW = (int) studio_.core().getImageWidth();
      int rawH = (int) studio_.core().getImageHeight();
      int tileW = swapAxes ? rawH : rawW;
      int tileH = swapAxes ? rawW : rawH;
      if (tileW <= 0 || tileH <= 0) {
         throw new Exception("Cannot create positions: camera image size unavailable.");
      }

      int overlapX = (int) Math.round(tileW * overlapPercentage_ / 100.0);
      int overlapY = (int) Math.round(tileH * overlapPercentage_ / 100.0);
      int stepPxX = tileW - overlapX;
      int stepPxY = tileH - overlapY;
      if (stepPxX <= 0 || stepPxY <= 0) {
         throw new Exception("Cannot create positions: overlap is >= tile size.");
      }

      String warning = null;
      if (Math.abs(livePixelSizeUm - initialPixelSizeUm_) > 0.01 * initialPixelSizeUm_) {
         warning = String.format(
               "Note: current pixel size (%.4f um) differs from session start (%.4f um) "
               + "- positions sized for the current objective.",
               livePixelSizeUm, initialPixelSizeUm_);
      }

      // ---- Step vectors and FOV magnitudes in stage space (current hardware) ----
      final double stageStepXdx;
      final double stageStepXdy;
      final double stageStepYdx;
      final double stageStepYdy;
      double fovW;
      double fovH;
      if (pixToStage != null) {
         Point2D.Double sx = new Point2D.Double();
         Point2D.Double sy = new Point2D.Double();
         Point2D.Double fx = new Point2D.Double();
         Point2D.Double fy = new Point2D.Double();
         pixToStage.deltaTransform(new Point2D.Double(stepPxX, 0), sx);
         pixToStage.deltaTransform(new Point2D.Double(0, stepPxY), sy);
         pixToStage.deltaTransform(new Point2D.Double(tileW, 0), fx);
         pixToStage.deltaTransform(new Point2D.Double(0, tileH), fy);
         // Normalize the affine's scale to the current pixel size (see affineScale above).
         stageStepXdx = sx.x * affineScale;
         stageStepXdy = sx.y * affineScale;
         stageStepYdx = sy.x * affineScale;
         stageStepYdy = sy.y * affineScale;
         fovW = Math.hypot(fx.x, fx.y) * affineScale;
         fovH = Math.hypot(fy.x, fy.y) * affineScale;
      } else {
         stageStepXdx = stepPxX * livePixelSizeUm;
         stageStepXdy = 0;
         stageStepYdx = 0;
         stageStepYdy = stepPxY * livePixelSizeUm;
         fovW = tileW * livePixelSizeUm;
         fovH = tileH * livePixelSizeUm;
      }
      double stepMagX = Math.hypot(stageStepXdx, stageStepXdy);
      double stepMagY = Math.hypot(stageStepYdx, stageStepYdy);
      if (stepMagX <= 0 || stepMagY <= 0) {
         throw new Exception("Cannot create positions: degenerate step size.");
      }

      // ---- ROI corners -> stage space (session-start frame) ----
      Rectangle2D bbox = roiAreaPx.getBounds2D();
      Point2D.Double[] cornersPx = new Point2D.Double[] {
         new Point2D.Double(bbox.getMinX(), bbox.getMinY()),
         new Point2D.Double(bbox.getMaxX(), bbox.getMinY()),
         new Point2D.Double(bbox.getMinX(), bbox.getMaxY()),
         new Point2D.Double(bbox.getMaxX(), bbox.getMaxY())
      };
      Point2D.Double[] cornersStage = new Point2D.Double[4];
      for (int i = 0; i < 4; i++) {
         cornersStage[i] = pixelToStageSessionFrame(cornersPx[i].x, cornersPx[i].y);
         if (cornersStage[i] == null) {
            throw new Exception("Cannot create positions: tile dimensions not ready.");
         }
      }

      // ---- Grid dimensions: project corners onto unit step axes ----
      double uxX = stageStepXdx / stepMagX;
      double uxY = stageStepXdy / stepMagX;
      double uyX = stageStepYdx / stepMagY;
      double uyY = stageStepYdy / stepMagY;
      double projXMin = Double.MAX_VALUE;
      double projXMax = -Double.MAX_VALUE;
      double projYMin = Double.MAX_VALUE;
      double projYMax = -Double.MAX_VALUE;
      double sumX = 0;
      double sumY = 0;
      for (Point2D.Double c : cornersStage) {
         double px = c.x * uxX + c.y * uxY;
         double py = c.x * uyX + c.y * uyY;
         projXMin = Math.min(projXMin, px);
         projXMax = Math.max(projXMax, px);
         projYMin = Math.min(projYMin, py);
         projYMax = Math.max(projYMax, py);
         sumX += c.x;
         sumY += c.y;
      }
      double roiExtentX = projXMax - projXMin;
      double roiExtentY = projYMax - projYMin;
      int nCols = Math.max(1, (int) Math.ceil((roiExtentX + fovW - stepMagX) / stepMagX));
      int nRows = Math.max(1, (int) Math.ceil((roiExtentY + fovH - stepMagY) / stepMagY));

      // ---- Grid origin: center over the ROI bounding box ----
      double roiStageCX = sumX / 4.0;
      double roiStageCY = sumY / 4.0;
      final double originX = roiStageCX
            - (nCols - 1) / 2.0 * stageStepXdx
            - (nRows - 1) / 2.0 * stageStepYdx;
      final double originY = roiStageCY
            - (nCols - 1) / 2.0 * stageStepXdy
            - (nRows - 1) / 2.0 * stageStepYdy;

      String xyStage;
      try {
         xyStage = studio_.core().getXYStageDevice();
      } catch (Exception e) {
         xyStage = null;
      }
      if (xyStage == null || xyStage.isEmpty()) {
         throw new Exception("Cannot create positions: no XY stage device is configured.");
      }

      // FOV size in full-resolution (session-frame) canvas pixels, for the overlap test and the
      // grey preview. Sized identically to the red live-FOV indicator so the two coincide:
      // session-frame effective tile px * current/session pixel-size ratio * camera-ROI scale.
      // This is robust to a stale or rotated pixel-size affine and to camera-ROI (WxH) changes.
      final double fovPxW;
      final double fovPxH;
      final int twCanvas = dataSource_ != null ? dataSource_.getTileWidth() : -1;
      final int thCanvas = dataSource_ != null ? dataSource_.getTileHeight() : -1;
      if (twCanvas > 0 && thCanvas > 0 && initialCameraWidth_ > 0 && initialCameraHeight_ > 0) {
         final double ratio = getPixelSizeRatio();
         final double widthScale  = (double) tileW / canvasInitialCameraWidth();
         final double heightScale = (double) tileH / canvasInitialCameraHeight();
         final int ovCanvasX = (int) Math.round(twCanvas * overlapPercentage_ / 100.0);
         final int ovCanvasY = (int) Math.round(thCanvas * overlapPercentage_ / 100.0);
         fovPxW = (twCanvas - ovCanvasX) * ratio * widthScale;
         fovPxH = (thCanvas - ovCanvasY) * ratio * heightScale;
      } else {
         fovPxW = tileW;
         fovPxH = tileH;
      }

      final double overlapXUm = overlapX * livePixelSizeUm;
      final double overlapYUm = overlapY * livePixelSizeUm;

      // Region number (shared by all positions in this ROI). The per-position well prefix is
      // computed individually below so an ROI spanning several wells labels each correctly.
      // Use the NEXT region number; createPositionsFromRoi advances it on commit.
      int regionNumber = regionCounter_ + 1;
      final String regionLabel = "Reg" + regionNumber;
      boolean multiWell = vesselType_ != null && vesselType_.isMultiWell();

      // Snapshot the checked auxiliary stages (e.g. Z) once, applied to every position.
      // When Refine Z has reference points, the 1D (Z) stages it measured are interpolated
      // per tile instead of using this snapshot; other aux stages keep the snapshot.
      final List<StagePosition> auxStages = readCheckedAuxStages(xyStage);
      boolean haveRefineZ = hasRefineZPoints();
      final Set<String> refinedZStages = haveRefineZ
            ? new java.util.HashSet<>(getCheckedZStages()) : java.util.Collections.emptySet();
      // ZGenerators keyed by well key (or one global generator under key 0 when not per-well).
      final Map<Long, Map<String, ZGenerator>> zGenByWell =
            new java.util.HashMap<>();
      final Map<String, ZGenerator> zGenGlobal = haveRefineZ
            ? buildZGenerators(null) : java.util.Collections.emptyMap();

      // Group positions by well only when clipping to a multi-well vessel; otherwise the whole
      // ROI is one contiguous region and the global serpentine already minimizes travel.
      boolean groupByWell = multiWell && withinVesselOnly;

      // ---- Pass 1: collect accepted tiles (already in global serpentine row/col order) ----
      java.util.List<Tile> tiles = new java.util.ArrayList<>();
      java.util.List<Point2D.Double> centersPx = new java.util.ArrayList<>();
      for (int row = 0; row < nRows; row++) {
         for (int col = 0; col < nCols; col++) {
            int c = ((row & 1) == 0) ? col : (nCols - 1 - col); // serpentine
            double dx = c * stageStepXdx + row * stageStepYdx;
            double dy = c * stageStepXdy + row * stageStepYdy;
            double stageX = originX + dx;
            double stageY = originY + dy;

            // Include the tile if its FOV rectangle overlaps the ROI shape.
            Point2D.Double centerPx = stageToPixel(stageX, stageY);
            Rectangle2D.Double fovRect = null;
            if (centerPx != null) {
               fovRect = new Rectangle2D.Double(
                     centerPx.x - fovPxW / 2.0, centerPx.y - fovPxH / 2.0, fovPxW, fovPxH);
               if (!roiAreaPx.intersects(fovRect)) {
                  continue;
               }
            }
            if (fovRect != null) {
               // The grey overlay preview sizes each FOV at paint time, so store only the center.
               centersPx.add(centerPx);
            }
            // Compute the well whenever multi-well so both per-well ordering and per-well Z
            // interpolation work, even without within-vessel clipping.
            int[] well = multiWell ? wellIndexForStage(stageX, stageY) : null;
            tiles.add(new Tile(row, c, stageX, stageY, well));
         }
      }
      if (tiles.isEmpty()) {
         throw new Exception("No positions fall within the ROI.");
      }

      // ---- Pass 2: order tiles. When grouping by well, visit wells in a boustrophedon
      // (snake) pattern across the plate and snake the tiles within each well, so the stage
      // never jumps back and forth between wells. ----
      if (groupByWell) {
         orderTilesByWell(tiles);
      }

      // ---- Pass 3: build the position list in the chosen order ----
      PositionList posList = new PositionList();
      for (Tile t : tiles) {
         String prefix = regionLabel;
         if (multiWell) {
            String well = t.well != null
                  ? VesselType.getWellLabel(t.well[0], t.well[1])
                  : wellLabelForStage(t.stageX, t.stageY);
            if (well != null) {
               prefix = well + "-" + regionLabel;
            }
         }

         MultiStagePosition msp = new MultiStagePosition();
         msp.setDefaultXYStage(xyStage);
         msp.add(StagePosition.create2D(xyStage, t.stageX, t.stageY));
         // Non-refined aux stages keep their snapshot; refined Z stages are interpolated below.
         for (StagePosition aux : auxStages) {
            if (refinedZStages.contains(aux.getStageDeviceLabel())) {
               continue;
            }
            msp.add(StagePosition.newInstance(aux));
         }
         if (haveRefineZ) {
            // Per-well generator when this tile has a well and that well was refined, else global.
            java.util.Map<String, ZGenerator> gens =
                  zGeneratorsForTile(t, zGenGlobal, zGenByWell);
            String defaultZ = null;
            for (String zStage : refinedZStages) {
               ZGenerator gen = gens.get(zStage);
               if (gen != null) {
                  msp.add(StagePosition.create1D(zStage, gen.getZ(t.stageX, t.stageY, zStage)));
                  if (defaultZ == null) {
                     defaultZ = zStage;
                  }
               }
            }
            if (defaultZ != null) {
               msp.setDefaultZStage(defaultZ);
            }
         }
         msp.setLabel(prefix + "-Pos-" + FMT_POS.format(t.row) + "_" + FMT_POS.format(t.col));
         msp.setGridCoordinates(t.row, t.col);
         msp.setProperty("OverlapUmX", String.valueOf(overlapXUm));
         msp.setProperty("OverlapUmY", String.valueOf(overlapYUm));
         msp.setProperty("OverlapPixelsX", String.valueOf(overlapX));
         msp.setProperty("OverlapPixelsY", String.valueOf(overlapY));
         msp.setProperty("Source", "ExplorerCreatePositions");
         msp.setProperty("Region", regionLabel);
         posList.addPosition(msp);
      }
      return new PositionGridResult(posList, centersPx, tiles, warning, regionLabel);
   }

   /** One accepted grid tile, before being turned into a MultiStagePosition. */
   private static final class Tile {
      private final int row;
      private final int col;
      private final double stageX;
      private final double stageY;
      private final int[] well; // {wellRow, wellCol} when grouping by well, else null

      private Tile(int row, int col, double stageX, double stageY, int[] well) {
         this.row = row;
         this.col = col;
         this.stageX = stageX;
         this.stageY = stageY;
         this.well = well;
      }
   }

   /**
    * Re-orders the tiles in place so that all tiles of one well are visited consecutively, the
    * wells themselves are traversed in a boustrophedon (snake) pattern (left-to-right on even
    * well-rows, right-to-left on odd ones), and within each well the tiles snake by grid row/col.
    * Minimizes stage travel by never jumping back and forth between wells.
    */
   private void orderTilesByWell(java.util.List<Tile> tiles) {
      // Bucket tiles by well. LinkedHashMap keeps first-seen order as a stable fallback.
      java.util.Map<Long, java.util.List<Tile>> byWell = new java.util.LinkedHashMap<>();
      for (Tile t : tiles) {
         int wr = t.well != null ? t.well[0] : 0;
         int wc = t.well != null ? t.well[1] : 0;
         long key = ((long) wr << 32) | (wc & 0xffffffffL);
         byWell.computeIfAbsent(key, k -> new java.util.ArrayList<>()).add(t);
      }
      // Sort wells: row ascending; column ascending on even rows, descending on odd rows.
      java.util.List<Long> wellKeys = new java.util.ArrayList<>(byWell.keySet());
      wellKeys.sort((a, b) -> {
         int ra = (int) (a >> 32);
         int rb = (int) (b >> 32);
         if (ra != rb) {
            return Integer.compare(ra, rb);
         }
         int ca = (int) (a & 0xffffffffL);
         int cb = (int) (b & 0xffffffffL);
         return (ra & 1) == 0 ? Integer.compare(ca, cb) : Integer.compare(cb, ca);
      });
      tiles.clear();
      for (Long key : wellKeys) {
         java.util.List<Tile> wellTiles = byWell.get(key);
         // Snake within the well: grid row ascending; col ascending on even rows, desc on odd.
         wellTiles.sort((a, b) -> {
            if (a.row != b.row) {
               return Integer.compare(a.row, b.row);
            }
            return (a.row & 1) == 0 ? Integer.compare(a.col, b.col) : Integer.compare(b.col, a.col);
         });
         tiles.addAll(wellTiles);
      }
   }

   /**
    * Returns the well label (e.g. "B7") whose center is nearest the given stage coordinate for
    * the current multi-well vessel, or null if no vessel/anchor is available. The plate top-left
    * in stage coordinates is {@code vesselAnchorStageX_/Y_}; wells are laid out by the vessel
    * geometry (axes assumed parallel to stage X/Y).
    */
   private String wellLabelForStage(double stageX, double stageY) {
      int[] well = wellIndexForStage(stageX, stageY);
      return well != null ? VesselType.getWellLabel(well[0], well[1]) : null;
   }

   /**
    * Returns the 0-based {@code {row, col}} of the well whose center is nearest the given stage
    * coordinate for the current multi-well vessel, or null if no vessel/anchor is available.
    */
   private int[] wellIndexForStage(double stageX, double stageY) {
      if (vesselType_ == null || !vesselType_.isMultiWell()) {
         return null;
      }
      double relX = stageX - vesselAnchorStageX_ - vesselType_.getFirstWellXUm();
      double relY = stageY - vesselAnchorStageY_ - vesselType_.getFirstWellYUm();
      double spacX = vesselType_.getWellSpacingXUm();
      double spacY = vesselType_.getWellSpacingYUm();
      if (spacX <= 0 || spacY <= 0) {
         return null;
      }
      int col = (int) Math.round(relX / spacX);
      int row = (int) Math.round(relY / spacY);
      col = Math.max(0, Math.min(vesselType_.getWellCols() - 1, col));
      row = Math.max(0, Math.min(vesselType_.getWellRows() - 1, row));
      return new int[]{row, col};
   }

   /**
    * Reads the current positions of every stage that is checked ("use") in the MM Stage Position
    * List, EXCLUDING the main XY stage (which carries the grid position). The checked state is the
    * same profile setting the Position List editor uses. Failures are logged and skipped.
    */
   private java.util.List<StagePosition> readCheckedAuxStages(String mainXyStage) {
      java.util.List<StagePosition> result = new java.util.ArrayList<>();
      MutablePropertyMapView axisSettings = axisCheckedSettings();
      try {
         StrVector oneDStages = studio_.core().getLoadedDevicesOfType(DeviceType.StageDevice);
         for (int i = 0; i < oneDStages.size(); i++) {
            String name = oneDStages.get(i);
            if (!axisChecked(axisSettings, name)) {
               continue;
            }
            try {
               double pos = studio_.core().getPosition(name);
               result.add(StagePosition.create1D(name, pos));
            } catch (Exception e) {
               studio_.logs().logError(e, "Explorer: could not read position of " + name);
            }
         }
         StrVector xyStages = studio_.core().getLoadedDevicesOfType(DeviceType.XYStageDevice);
         for (int i = 0; i < xyStages.size(); i++) {
            String name = xyStages.get(i);
            if (name.equals(mainXyStage)) {
               continue;
            }
            if (!axisChecked(axisSettings, name)) {
               continue;
            }
            try {
               double x = studio_.core().getXPosition(name);
               double y = studio_.core().getYPosition(name);
               result.add(StagePosition.create2D(name, x, y));
            } catch (Exception e) {
               studio_.logs().logError(e, "Explorer: could not read position of " + name);
            }
         }
      } catch (Exception e) {
         studio_.logs().logError(e, "Explorer: could not enumerate stage devices");
      }
      return result;
   }

   /**
    * Returns the profile settings node the MM Position List editor uses to persist which stage
    * axes are checked ("use"), or null if it cannot be read (then all axes are treated as checked).
    */
   private MutablePropertyMapView axisCheckedSettings() {
      try {
         Class<?> axisModel = Class.forName(
               "org.micromanager.internal.positionlist.AxisTableModel");
         return studio_.profile().getSettings(axisModel);
      } catch (Exception e) {
         return null;
      }
   }

   /** True if the named stage axis is checked in the Position List editor (default true). */
   private boolean axisChecked(MutablePropertyMapView axisSettings, String name) {
      return axisSettings == null || axisSettings.getBoolean(name, true);
   }

   /** Returns the checked 1D stage (Z) device names, in core order. */
   private java.util.List<String> getCheckedZStages() {
      java.util.List<String> zStages = new java.util.ArrayList<>();
      MutablePropertyMapView axisSettings = axisCheckedSettings();
      try {
         StrVector oneDStages = studio_.core().getLoadedDevicesOfType(DeviceType.StageDevice);
         for (int i = 0; i < oneDStages.size(); i++) {
            String name = oneDStages.get(i);
            if (axisChecked(axisSettings, name)) {
               zStages.add(name);
            }
         }
      } catch (Exception e) {
         studio_.logs().logError(e, "Explorer: could not enumerate Z stages");
      }
      return zStages;
   }

   // ===================== Refine Z =====================

   /** Opens (or brings to front) the Refine Z window for the current session. */
   public void showRefineZFrame() {
      if (!exploring_ || loadedData_) {
         return;
      }
      if (refineZFrame_ == null || !refineZFrame_.isDisplayable()) {
         refineZFrame_ = new RefineZFrame(studio_, this, frame_);
      }
      // While the window is open, suppress ROI drawing so canvas clicks drive refinement.
      if (dataSource_ != null) {
         dataSource_.setRefineZActive(true);
      }
      refineZFrame_.setVisible(true);
      refineZFrame_.toFront();
      if (refineZFrame_.isShowMapSelected()) {
         setRefineZMapVisible(true);
      }
   }

   /** Called by the Refine Z window when it is disposed. */
   public void onRefineZFrameClosed(RefineZFrame frame) {
      if (refineZFrame_ == frame) {
         refineZFrame_ = null;
         if (refineZMapFrame_ != null) {
            refineZMapFrame_.dispose();
            refineZMapFrame_ = null;
         }
      }
      if (dataSource_ != null) {
         dataSource_.setRefineZActive(false);
      }
   }

   /** Shows or hides the colour-coded Z map that accompanies the Refine Z window. */
   public void setRefineZMapVisible(boolean visible) {
      if (!visible) {
         if (refineZMapFrame_ != null) {
            refineZMapFrame_.setVisible(false);
         }
         return;
      }
      if (refineZFrame_ == null) {
         return;
      }
      if (refineZMapFrame_ == null) {
         refineZMapFrame_ = new RefineZMapFrame(this, refineZFrame_, studio_.app().uiScale());
      }
      refineZMapFrame_.setVisible(true);
      updateRefineZMap();
   }

   /** Called by the Z map window when the user closes it with its title-bar button. */
   void onRefineZMapClosedByUser() {
      if (refineZFrame_ != null) {
         refineZFrame_.onMapClosedByUser();
      }
   }

   /**
    * Sends the previewed positions, with the Z each would receive, to the Z map window. Does
    * nothing when that window is not showing.
    */
   private void updateRefineZMap() {
      final RefineZMapFrame map = refineZMapFrame_;
      if (map == null || !map.isVisible() || dataSource_ == null) {
         return;
      }
      final List<String> zStages = getCheckedZStages();
      final boolean havePoints = hasRefineZPoints();
      List<RefineZMapFrame.Cell> cells = new ArrayList<>();
      // Uses the cached preview: recomputing the grid reads the stages, which would block the
      // EDT while an automatic Refine-Z run is moving them.
      final PositionGridResult preview = positionPreview_;
      if (preview != null) {
         final Map<String, ZGenerator> global = havePoints
               ? buildZGenerators(null) : java.util.Collections.emptyMap();
         final Map<Long, Map<String, ZGenerator>> byWell = new HashMap<>();
         for (int i = 0; i < preview.tiles.size(); i++) {
            Tile t = preview.tiles.get(i);
            Point2D.Double px = stageToPixel(t.stageX, t.stageY);
            if (px == null) {
               continue;
            }
            Map<String, ZGenerator> gens = havePoints
                  ? zGeneratorsForTile(t, global, byWell) : global;
            double[] z = new double[zStages.size()];
            for (int s = 0; s < z.length; s++) {
               ZGenerator gen = gens.get(zStages.get(s));
               z[s] = gen != null ? gen.getZ(t.stageX, t.stageY, zStages.get(s)) : Double.NaN;
            }
            String label = i < preview.posList.getNumberOfPositions()
                  ? preview.posList.getPosition(i).getLabel() : null;
            cells.add(new RefineZMapFrame.Cell(px.x, px.y, label, z));
         }
      }
      List<RefineZMapFrame.Marker> markers = new ArrayList<>();
      synchronized (refineZPoints_) {
         for (RefineZPoint p : refineZPoints_) {
            Point2D.Double px = stageToPixel(p.stageX, p.stageY);
            if (px == null) {
               continue;
            }
            double[] z = new double[zStages.size()];
            for (int s = 0; s < z.length; s++) {
               Double v = p.z.get(zStages.get(s));
               z[s] = v != null ? v : Double.NaN;
            }
            markers.add(new RefineZMapFrame.Marker(px.x, px.y, z));
         }
      }
      double[] fov = fovCanvasPx();
      map.setData(zStages, fov[0], fov[1], cells, markers);
   }

   /**
    * Returns the Z generators that decide a tile's Z: those of the tile's own well when that
    * well has reference points, else the global ones. Per-well generators are cached in byWell.
    */
   private Map<String, ZGenerator> zGeneratorsForTile(Tile t, Map<String, ZGenerator> global,
         Map<Long, Map<String, ZGenerator>> byWell) {
      if (t.well == null) {
         return global;
      }
      long wkey = ((long) t.well[0] << 32) | (t.well[1] & 0xffffffffL);
      Map<String, ZGenerator> perWell = byWell.get(wkey);
      if (perWell == null) {
         perWell = buildZGenerators(t.well);
         byWell.put(wkey, perWell);
      }
      return perWell.isEmpty() ? global : perWell;
   }

   /** Returns the current field of view as {width, height} in session-frame canvas pixels. */
   private double[] fovCanvasPx() {
      int tw = dataSource_.getTileWidth();
      int th = dataSource_.getTileHeight();
      double ratio = getPixelSizeRatio();
      double widthScale  = canvasInitialCameraWidth()  > 0
            ? (double) canvasCameraWidth()  / canvasInitialCameraWidth()  : 1.0;
      double heightScale = canvasInitialCameraHeight() > 0
            ? (double) canvasCameraHeight() / canvasInitialCameraHeight() : 1.0;
      int ovX = (int) Math.round(tw * overlapPercentage_ / 100.0);
      int ovY = (int) Math.round(th * overlapPercentage_ / 100.0);
      return new double[] {(tw - ovX) * ratio * widthScale, (th - ovY) * ratio * heightScale};
   }

   /** True while the Refine Z window is open. */
   public boolean isRefineZFrameOpen() {
      return refineZFrame_ != null && refineZFrame_.isDisplayable();
   }

   /** Routes a Refine-Z status message to the Refine Z window if open. */
   private void setRefineZStatus(String text) {
      if (refineZFrame_ != null) {
         refineZFrame_.setRefineZStatus(text);
      }
   }

   /** Routes the running state to the Refine Z window if open. */
   private void setRefineZRunningUi(boolean running) {
      if (refineZFrame_ != null) {
         refineZFrame_.setRefineZRunning(running);
      }
   }

   /** One Refine-Z reference point: stage XY, measured Z per checked stage, and well index. */
   private static final class RefineZPoint {
      private final double stageX;
      private final double stageY;
      private final java.util.Map<String, Double> z;
      private final int[] well; // {wellRow, wellCol} on multi-well plates, else null
      // In-focus thumbnail captured at this point (immutable once set); null until snapped.
      private volatile java.awt.image.BufferedImage thumb;

      private RefineZPoint(double stageX, double stageY,
            java.util.Map<String, Double> z, int[] well) {
         this.stageX = stageX;
         this.stageY = stageY;
         this.z = z;
         this.well = well;
      }
   }

   /** Sets the Z interpolation method (Weighted / Average). */
   public void setRefineZMethod(ZGenerator.Type method) {
      if (method != null) {
         refineZMethod_ = method;
         updateRefineZMap();
      }
   }

   /** True when at least one Refine-Z reference point has been collected. */
   public boolean hasRefineZPoints() {
      synchronized (refineZPoints_) {
         return !refineZPoints_.isEmpty();
      }
   }

   /** Discards all collected Refine-Z reference points and clears their markers/thumbnails. */
   public void clearRefineZ() {
      synchronized (refineZPoints_) {
         refineZPoints_.clear();
      }
      pushRefineZMarkers();
      pushRefineZThumbnails();
      setRefineZStatus("Refine Z cleared.");
   }

   /**
    * Pushes the application's Stage Position List to the overlay as yellow FOV rectangles, so the
    * user can see every position (Explorer-generated or not) while acquiring. Only the position
    * CENTERS (view-independent full-resolution pixels) are pushed; the FOV size is computed at
    * paint time from the current pixel-size ratio (in ExplorerDataSource.addPositionListFovs, the
    * same formula as the red live-FOV box), so the outlines resize with the objective/camera ROI
    * on their own. Because centers depend only on the stage-to-pixel MAPPING (not the live stage
    * position or the view), only call this when that mapping changes (new position list,
    * pixel-size/affine change, or when tile dimensions first become available); pan/zoom and FOV
    * resizing need no push. No-op unless exploring live data (a loaded dataset has no live
    * stage-to-pixel mapping).
    */
   private void pushPositionListFovs() {
      if (dataSource_ == null || !exploring_ || loadedData_) {
         return;
      }
      if (!showPositionList_) {
         dataSource_.setPositionListCenters(null);
         return;
      }
      int tw = dataSource_.getTileWidth();
      int th = dataSource_.getTileHeight();
      java.util.List<Point2D.Double> centers = new java.util.ArrayList<>();
      if (tw > 0 && th > 0) {
         // Only the position CENTERS are pushed; the FOV size is computed at paint time from the
         // current pixel-size ratio (in ExplorerDataSource.addPositionListFovs), so the yellow
         // outlines resize with the objective/camera ROI without needing a fresh push here.
         PositionList list = studio_.positions().getPositionList();
         for (int i = 0; i < list.getNumberOfPositions(); i++) {
            MultiStagePosition msp = list.getPosition(i);
            Point2D.Double stageXY = positionStageXY(msp);
            if (stageXY == null) {
               continue;
            }
            Point2D.Double centerPx = stageToPixel(stageXY.x, stageXY.y);
            if (centerPx == null) {
               continue;
            }
            centers.add(centerPx);
         }
      }
      dataSource_.setPositionListCenters(centers);
   }

   /** Shows or hides the Stage Position List outlines on the canvas. */
   public void setShowPositionList(boolean show) {
      showPositionList_ = show;
      pushPositionListFovs();
      redrawOverlay();
   }

   /**
    * Returns the XY stage coordinates of a position, or null if it carries no 2-axis stage.
    * Prefers the 2-axis entry matching the default XY stage; falls back to the first 2-axis entry
    * present so positions created elsewhere (without a matching default XY stage label) are still
    * located. Reads the stage entry directly rather than via {@code msp.getX()/getY()}, which
    * return 0.0 both for a real origin position and for a missing default XY stage - checking the
    * coordinates cannot tell those apart and would mis-locate an origin position when multiple 2D
    * stages are present.
    */
   private Point2D.Double positionStageXY(MultiStagePosition msp) {
      if (msp == null) {
         return null;
      }
      String defaultXYStage = msp.getDefaultXYStage();
      StagePosition firstXY = null;
      for (int i = 0; i < msp.size(); i++) {
         StagePosition sp = msp.get(i);
         if (sp == null || sp.getNumberOfStageAxes() != 2) {
            continue;
         }
         if (defaultXYStage != null && defaultXYStage.equals(sp.getStageDeviceLabel())) {
            return new Point2D.Double(sp.get2DPositionX(), sp.get2DPositionY());
         }
         if (firstXY == null) {
            firstXY = sp;
         }
      }
      if (firstXY != null) {
         return new Point2D.Double(firstXY.get2DPositionX(), firstXY.get2DPositionY());
      }
      return null;
   }

   /** Pushes the current reference-point markers (stage->pixel) to the data source overlay. */
   private void pushRefineZMarkers() {
      if (dataSource_ == null) {
         return;
      }
      java.util.List<Point2D.Double> markers = new java.util.ArrayList<>();
      synchronized (refineZPoints_) {
         for (RefineZPoint p : refineZPoints_) {
            Point2D.Double px = stageToPixel(p.stageX, p.stageY);
            if (px != null) {
               markers.add(px);
            }
         }
      }
      dataSource_.setRefineZMarkers(markers);
      redrawOverlay();
      updateRefineZMap();
   }

   /**
    * Pushes the in-focus thumbnails to the overlay, sizing each to the current FOV in
    * session-frame canvas pixels (the same formula as the red live-FOV indicator), centered at the
    * reference point. Recomputed on every push so it tracks pan/zoom and objective/camera changes.
    */
   private void pushRefineZThumbnails() {
      if (dataSource_ == null) {
         return;
      }
      int tw = dataSource_.getTileWidth();
      int th = dataSource_.getTileHeight();
      java.util.List<ExplorerDataSource.RefineZThumb> thumbs = new java.util.ArrayList<>();
      if (tw > 0 && th > 0) {
         double[] fov = fovCanvasPx();
         double fovW = fov[0];
         double fovH = fov[1];
         synchronized (refineZPoints_) {
            for (RefineZPoint p : refineZPoints_) {
               if (p.thumb == null) {
                  continue;
               }
               Point2D.Double centerPx = stageToPixel(p.stageX, p.stageY);
               if (centerPx == null) {
                  continue;
               }
               thumbs.add(new ExplorerDataSource.RefineZThumb(
                     centerPx.x - fovW / 2.0, centerPx.y - fovH / 2.0, fovW, fovH, p.thumb));
            }
         }
      }
      dataSource_.setRefineZThumbnails(thumbs);
      redrawOverlay();
   }

   /** Best-effort in-focus thumbnail from a snap; returns null on any failure. Call off the EDT. */
   private java.awt.image.BufferedImage grabRefineZThumbnail() {
      try {
         java.util.List<Image> images = studio_.live().snap(false);
         if (images == null || images.isEmpty()) {
            return null;
         }
         Image img = images.get(0);
         Object pixels = img.getRawPixels();
         int w = img.getWidth();
         int h = img.getHeight();
         // Same orientation correction as acquired tiles, so thumbnails match the main images.
         if (sessionCorrectionMirror_ || sessionCorrectionRotation_ != 0) {
            Object[] result = ImageTransformUtils.transformPixels(
                  pixels, w, h, img.getBytesPerPixel(),
                  sessionCorrectionMirror_, sessionCorrectionRotation_);
            pixels = result[0];
            w = (Integer) result[1];
            h = (Integer) result[2];
         }
         ij.process.ImageProcessor proc = ImageUtils.makeProcessor(
               img.getImageJPixelType(), w, h, pixels);
         if (proc == null) {
            return null;
         }
         proc.setInterpolationMethod(ij.process.ImageProcessor.BILINEAR);
         ij.process.ImageProcessor scaled = proc.resize(REFINE_Z_THUMB_PX, REFINE_Z_THUMB_PX);
         return scaled.getBufferedImage();
      } catch (Exception e) {
         studio_.logs().logError(e, "Refine Z: failed to grab thumbnail");
         return null;
      }
   }

   /** True while the automatic Refine-Z worker is running. */
   public boolean isRefineZRunning() {
      return refineZWorker_ != null && !refineZWorker_.isDone();
   }

   /** Cancels a running automatic Refine-Z run. */
   public void cancelRefineZ() {
      if (refineZWorker_ != null) {
         refineZWorker_.cancel(true);
      }
   }

   /**
    * Starts automatic Refine Z: chooses up to {@code nPoints} reference tiles spread across the
    * current previewed grid (per well on multi-well plates), then for each one moves the stage,
    * runs the selected autofocus method, and records the resulting Z of every checked Z stage.
    * Runs off the EDT.
    */
   public void startRefineZAutomatic(int nPoints, String afMethodName, boolean withinVesselOnly,
         int edgeMargin) {
      if (dataSource_ == null || !exploring_ || loadedData_ || !hasPositionRoi()) {
         setRefineZStatus("Draw an ROI first.");
         return;
      }
      if (isRefineZRunning()) {
         return;
      }
      final java.util.List<String> zStages = getCheckedZStages();
      if (zStages.isEmpty()) {
         setRefineZStatus("No Z stage is checked in the Position List.");
         return;
      }
      java.util.List<Tile> tiles;
      try {
         tiles = collectAcceptedTiles(withinVesselOnly);
      } catch (Exception ex) {
         setRefineZStatus(ex.getMessage());
         return;
      }
      if (edgeMargin > 0) {
         java.util.List<Tile> interior = excludeEdgeTiles(tiles, edgeMargin);
         // Only apply the exclusion if it leaves something to focus on; otherwise the grid is
         // too thin for the requested margin and we fall back to the full set. Warn modally so
         // the fallback is not lost under the "Refining Z..."/progress status updates that follow.
         if (!interior.isEmpty()) {
            tiles = interior;
         } else {
            JOptionPane.showMessageDialog(refineZFrame_ != null ? refineZFrame_ : frame_,
                  "The edge margin of " + edgeMargin + " tile(s) excludes every tile in this "
                  + "grid.\nRefine Z will use all tiles instead.",
                  "Refine Z", JOptionPane.WARNING_MESSAGE);
         }
      }
      java.util.List<Tile> chosen = chooseSpreadTiles(tiles, nPoints);
      if (chosen.isEmpty()) {
         setRefineZStatus("No tiles to refine.");
         return;
      }
      // The spread-sampling order is travel-arbitrary; reorder into a short stage route so
      // autofocus visits points with minimal XY motion.
      chosen = orderForTravel(chosen);
      setRefineZRunningUi(true);
      setRefineZStatus("Refining Z...");
      refineZWorker_ = new RefineZWorker(chosen, zStages, afMethodName);
      refineZWorker_.execute();
   }

   /** SwingWorker that visits chosen tiles, autofocuses, and records Z. */
   private final class RefineZWorker extends SwingWorker<Void, RefineZPoint> {
      private final java.util.List<Tile> cells_;
      private final java.util.List<String> zStages_;
      private final String afMethodName_;
      private final java.util.List<String> failures_ = new java.util.ArrayList<>();

      private RefineZWorker(java.util.List<Tile> cells, java.util.List<String> zStages,
            String afMethodName) {
         cells_ = cells;
         zStages_ = zStages;
         afMethodName_ = afMethodName;
      }

      @Override
      protected Void doInBackground() {
         AutofocusPlugin af = null;
         try {
            if (afMethodName_ != null && !afMethodName_.isEmpty()) {
               studio_.getAutofocusManager().setAutofocusMethodByName(afMethodName_);
            }
            af = studio_.getAutofocusManager().getAutofocusMethod();
         } catch (Exception e) {
            studio_.logs().logError(e, "Refine Z: could not select autofocus method");
         }
         int done = 0;
         for (Tile t : cells_) {
            if (isCancelled()) {
               break;
            }
            String failure = refineOneTile(af, t);
            if (failure != null) {
               failures_.add(failure);
            }
            done++;
            setProgress(100 * done / cells_.size());
         }
         return null;
      }

      private String refineOneTile(AutofocusPlugin af, Tile t) {
         try {
            studio_.core().setXYPosition(studio_.core().getXYStageDevice(), t.stageX, t.stageY);
            studio_.core().waitForDevice(studio_.core().getXYStageDevice());
         } catch (Exception e) {
            studio_.logs().logError(e, "Refine Z: move failed");
            return "tile (move failed: " + e.getMessage() + ")";
         }
         if (af == null) {
            return "tile (no autofocus method)";
         }
         try {
            af.fullFocus();
         } catch (Exception e) {
            studio_.logs().logError(e, "Refine Z: autofocus failed");
            return "tile (autofocus failed: " + e.getMessage() + ")";
         }
         java.util.Map<String, Double> zVals = new java.util.LinkedHashMap<>();
         try {
            for (String z : zStages_) {
               zVals.put(z, studio_.core().getPosition(z));
            }
         } catch (Exception e) {
            studio_.logs().logError(e, "Refine Z: read Z failed");
            return "tile (Z read failed)";
         }
         RefineZPoint rp = new RefineZPoint(t.stageX, t.stageY, zVals, t.well);
         // Grab the in-focus image for the overlay thumbnail (no NDTiff tile is stored).
         rp.thumb = grabRefineZThumbnail();
         publish(rp);
         return null;
      }

      @Override
      protected void process(java.util.List<RefineZPoint> chunks) {
         synchronized (refineZPoints_) {
            refineZPoints_.addAll(chunks);
         }
         pushRefineZMarkers();
         pushRefineZThumbnails();
         setRefineZStatus("Refined " + refineZPointCount() + " point(s)...");
      }

      @Override
      protected void done() {
         setRefineZRunningUi(false);
         if (isCancelled()) {
            setRefineZStatus("Refine Z cancelled (" + refineZPointCount() + " points).");
            return;
         }
         if (!failures_.isEmpty()) {
            StringBuilder sb = new StringBuilder("Autofocus skipped some tiles:\n");
            for (String f : failures_) {
               sb.append("  ").append(f).append('\n');
            }
            JOptionPane.showMessageDialog(refineZFrame_ != null ? refineZFrame_ : frame_,
                  sb.toString(), "Refine Z", JOptionPane.WARNING_MESSAGE);
         }
         setRefineZStatus("Refine Z done (" + refineZPointCount() + " points).");
         pushRefineZMarkers();
      }
   }

   private int refineZPointCount() {
      synchronized (refineZPoints_) {
         return refineZPoints_.size();
      }
   }

   /**
    * Manual Refine Z: moves the stage so the clicked full-res pixel becomes the FOV center, so the
    * operator can focus there and then capture with {@link #addManualRefineZ()}.
    */
   public void refineZManualMove(double fullResX, double fullResY) {
      if (!exploring_ || loadedData_) {
         return;
      }
      moveStageToPixelPosition(fullResX, fullResY);
   }

   /**
    * Captures the current Z of every checked Z stage at the current stage XY as a Refine-Z
    * reference point, then snaps an in-focus thumbnail (off the EDT) for the overlay.
    */
   public void addManualRefineZ() {
      if (!exploring_ || loadedData_) {
         return;
      }
      java.util.List<String> zStages = getCheckedZStages();
      if (zStages.isEmpty()) {
         setRefineZStatus("No Z stage is checked in the Position List.");
         return;
      }
      try {
         double stageX = studio_.core().getXPosition();
         double stageY = studio_.core().getYPosition();
         java.util.Map<String, Double> zVals = new java.util.LinkedHashMap<>();
         for (String z : zStages) {
            zVals.put(z, studio_.core().getPosition(z));
         }
         int[] well = (vesselType_ != null && vesselType_.isMultiWell())
               ? wellIndexForStage(stageX, stageY) : null;
         final RefineZPoint rp = new RefineZPoint(stageX, stageY, zVals, well);
         synchronized (refineZPoints_) {
            refineZPoints_.add(rp);
         }
         pushRefineZMarkers();
         setRefineZStatus("Set Z (" + refineZPointCount() + " points).");
         // Snap the in-focus image off the EDT, then push thumbnails on the EDT.
         final ExecutorService session = acquisitionExecutor_;
         if (session != null) {
            submitUnlessClosed(session, () -> {
               if (session.isShutdown()) {
                  return;
               }
               rp.thumb = grabRefineZThumbnail();
               SwingUtilities.invokeLater(this::pushRefineZThumbnails);
            });
         }
      } catch (Exception e) {
         studio_.logs().showError(e, "Refine Z: could not read stage position.");
      }
   }

   /**
    * Builds, per Z stage, a ZGenerator from the collected reference points (optionally restricted
    * to a single well). Returns an empty map when there are no usable reference points.
    */
   private java.util.Map<String, ZGenerator> buildZGenerators(int[] well) {
      java.util.List<RefineZPoint> pts = new java.util.ArrayList<>();
      synchronized (refineZPoints_) {
         for (RefineZPoint p : refineZPoints_) {
            if (well == null || p.well == null
                  || (p.well[0] == well[0] && p.well[1] == well[1])) {
               pts.add(p);
            }
         }
      }
      java.util.Map<String, ZGenerator> generators = new java.util.HashMap<>();
      if (pts.isEmpty()) {
         return generators;
      }
      // ZGenerator builds one interpolator per 1D stage present on the first position, so each
      // reference MultiStagePosition must carry every checked Z stage.
      PositionList refList = new PositionList();
      String xyStage;
      try {
         xyStage = studio_.core().getXYStageDevice();
      } catch (Exception e) {
         xyStage = "XY";
      }
      for (RefineZPoint p : pts) {
         MultiStagePosition msp = new MultiStagePosition();
         // setDefaultXYStage is REQUIRED: ZGeneratorShepard reads each reference point's XY via
         // MultiStagePosition.getX()/getY(), which return 0 unless the default XY stage is set.
         // Without it every reference point reads (0,0) and the interpolator returns a constant.
         msp.setDefaultXYStage(xyStage);
         msp.add(StagePosition.create2D(xyStage, p.stageX, p.stageY));
         for (java.util.Map.Entry<String, Double> e : p.z.entrySet()) {
            msp.add(StagePosition.create1D(e.getKey(), e.getValue()));
         }
         refList.addPosition(msp);
      }
      ZGenerator gen = ZGenerator.create(refineZMethod_, refList);
      synchronized (refineZPoints_) {
         for (String z : pts.get(0).z.keySet()) {
            generators.put(z, gen);
         }
      }
      return generators;
   }

   // ===================== Private helpers =====================

   /**
    * Returns the channel group the microscope is currently set to, or "" if none is set.
    * Used in current-settings mode, where the MDA channel group does not apply.
    */
   private String currentChannelGroup() {
      try {
         String group = studio_.core().getChannelGroup();
         return group != null ? group : "";
      } catch (Exception e) {
         return "";
      }
   }

   /**
    * Returns the name of the preset the current channel group is set to, falling back to
    * "Default" when no channel group is configured or no preset matches the current state.
    *
    * <p>This mirrors what Snap and Live do (see SnapLiveManager.makeChannelName()), so an
    * Explorer tile acquired in current-settings mode is labelled with the same channel name
    * -- and therefore picks up the same remembered display settings -- as a snapped image.
    * Explorer stores one image per channel, so only the single-camera-channel branch of
    * that method applies here.
    *
    * @return the current preset name, or "Default"
    */
   private String currentChannelName() {
      String group = currentChannelGroup();
      String preset = "";
      if (!group.isEmpty()) {
         try {
            // From the cache: this runs per tile, and the state cache is what Snap reads too.
            preset = studio_.core().getCurrentConfigFromCache(group);
         } catch (Exception e) {
            // An unset or invalid group throws rather than returning "": fall back below.
            preset = "";
         }
      }
      return (preset == null || preset.isEmpty()) ? "Default" : preset;
   }

   /**
    * Gives a channel that appeared after session start a display-settings name, so the
    * Inspector labels it with the preset name instead of a generic "channel &lt;n&gt;".
    *
    * <p>Only the channel present at session start is listed in the summary metadata, so
    * ChannelIntensityController's fallback to getSafeChannelName() cannot name a channel
    * discovered later. It prefers ChannelDisplaySettings.getName() when that is non-empty,
    * which is what this sets. The remembered color for the preset is applied too, matching
    * what initDisplaySettings() does for the first channel.
    *
    * @param channelName the preset name the tile was acquired under
    * @param index       the MM channel index the viewer assigned to it
    */
   private void nameChannelInDisplaySettings(String channelName, int index) {
      // Snapshot the viewer: this runs on the display executor, and stopExplore() can null
      // the field between the guard below and the calls that follow.
      final TiledDataViewerDataViewerAPI viewer = mm2Viewer_;
      if (viewer == null || channelName == null || channelName.isEmpty() || index < 0) {
         return;
      }
      try {
         // Runs on displayExecutor_ while the EDT (Inspector controls) and the render thread
         // (ImageMaker autostretch) commit their own DisplaySettings updates, so a plain
         // read-then-write here would drop whichever of those landed in between.
         DisplaySettings current;
         DisplaySettings updated;
         do {
            current = viewer.getDisplaySettings();
            if (current == null) {
               return;
            }
            org.micromanager.display.ChannelDisplaySettings existing =
                    current.getChannelSettings(index);
            if (existing != null && channelName.equals(existing.getName())) {
               return;
            }
            String group = currentChannelGroup();
            org.micromanager.display.ChannelDisplaySettings.Builder chBuilder =
                    existing != null ? existing.copyBuilder()
                            : studio_.displays().channelDisplaySettingsBuilder();
            chBuilder.groupName(group).name(channelName);
            // First appearance of this channel (named above only once): use its remembered
            // contrast and gamma as well, as initDisplaySettings() does for known channels.
            ChannelDisplaySettings remembered = RememberedDisplaySettings.loadChannel(
                    studio_, group, channelName, null, isRGB_);
            if (remembered != null) {
               if (!remembered.getColor().equals(Color.WHITE)) {
                  chBuilder.color(remembered.getColor());
               }
               for (int c = 0; c < remembered.getNumberOfComponents(); c++) {
                  chBuilder.component(c, remembered.getComponentSettings(c));
               }
            }
            updated = current.copyBuilderWithChannelSettings(index, chBuilder.build()).build();
         } while (!viewer.compareAndSetDisplaySettings(current, updated));
      } catch (Exception e) {
         studio_.logs().logError(e, "Explorer: could not name channel " + channelName);
      }
   }

   private SummaryMetadata buildSummaryMetadata(int width, int height) {
      try {
         SequenceSettings settings = studio_.acquisitions().getAcquisitionSettings();

         List<String> chNames = new ArrayList<>();
         // In current-settings mode the MDA channels are not acquired, so their names must
         // not be recorded here: getSafeChannelName() would then mislabel every tile. The
         // current preset is used instead (see the chNames.isEmpty() fallback below).
         if (!sessionUseCurrentSettings_ && settings.useChannels()
               && settings.channels().size() > 0) {
            for (int i = 0; i < settings.channels().size(); i++) {
               if (settings.channels().get(i).useChannel()) {
                  chNames.add(settings.channels().get(i).config());
               }
            }
         }
         if (chNames.isEmpty()) {
            // In current-settings mode, name the channel after the preset the scope is set to,
            // as Snap does. Outside that mode keep the plain "Default" fallback: the rest of
            // the code (initDisplaySettings() and the per-tile naming in
            // acquireSingleTile()) uses "Default" there, and the names must agree.
            // Only this one name is declared: TiledDataViewerDataProvider seeds its AxesBridge
            // from every name listed here and the Intensity Inspector sizes its histogram
            // panels to that count, so listing more would open a panel per unacquired preset.
            // Presets acquired later are registered from the images themselves.
            chNames.add(sessionUseCurrentSettings_ ? currentChannelName() : "Default");
         }
         // In current-settings mode the channels come from the hardware, not the MDA, so the
         // group must match: it is half of the RememberedDisplaySettings key "<group>:<name>".
         String channelGroup = sessionUseCurrentSettings_
                 ? currentChannelGroup() : settings.channelGroup();

         SummaryMetadata.Builder smb = studio_.data().summaryMetadataBuilder()
               .sequenceSettings(settings)
               .channelNames(chNames)
               .channelGroup(channelGroup)
               .userName(System.getProperty("user.name"))
               .profileName(studio_.profile().getProfileName())
               .startDate(LocalDateTime.now().toString())
               .imageWidth(width)
               .imageHeight(height)
               .initialScopeData(studio_.acquisitions().scopeData()
                     .configurationToPropertyMap(studio_.core().getSystemStateCache()));
         if (settings.useSlices() && !sessionUseCurrentSettings_) {
            smb.zStepUm(settings.sliceZStepUm());
         }
         DefaultSummaryMetadata sm = (DefaultSummaryMetadata) smb.build();
         // PixelType has no builder method - inject directly into the PropertyMap
         return DefaultSummaryMetadata.fromPropertyMap(
               sm.toPropertyMap().copyBuilder()
                     .putString("PixelType",
                              isRGB_ ? "RGB32" : (bitDepth_ <= 8 ? "GRAY8" : "GRAY16"))
                     .build());
      } catch (Exception e) {
         studio_.logs().logError(e, "Explorer: failed to build summary metadata");
         return studio_.data().summaryMetadataBuilder().build();
      }
   }

   private JSONObject summaryMetadataToJSON(SummaryMetadata sm) {
      try {
         String json = NonPropertyMapJSONFormats.summaryMetadata().toJSON(
               ((DefaultSummaryMetadata) sm).toPropertyMap());
         JSONObject md = new JSONObject(json);
         // NDTiff-specific fields not covered by SummaryMetadata API
         md.put("PixelSize_um", pixelSizeUm_);
         md.put("BitDepth", bitDepth_);
         // Alias "ChannelGroup" (NonPropertyMapJSONFormats key) as "ChGroup"
         // so applyDisplaySettingsHeuristics() and other readers can find it.
         if (md.has("ChannelGroup") && !md.has("ChGroup")) {
            md.put("ChGroup", md.get("ChannelGroup"));
         }
         return md;
      } catch (Exception e) {
         studio_.logs().logError(e, "Explorer: failed to serialize summary metadata");
         return new JSONObject();
      }
   }

   private void initDisplaySettings(JSONObject summaryMetadata) {
      try {
         SequenceSettings settings = studio_.acquisitions().getAcquisitionSettings();
         DisplaySettings.Builder dsBuilder = studio_.displays().displaySettingsBuilder();
         copyViewerWideSettings(studio_.displays().displaySettingsFromProfile(
               EXPLORER_DISPLAY_SETTINGS_KEY), dsBuilder);
         int displayChannelIndex = 0;
         // As in buildSummaryMetadata(): in current-settings mode the channels come from the
         // channel group, not the MDA, so fall through to the branch below.
         if (!sessionUseCurrentSettings_ && settings.useChannels()
               && settings.channels().size() > 0) {
            for (int i = 0; i < settings.channels().size(); i++) {
               if (settings.channels().get(i).useChannel()) {
                  String channelGroup = settings.channelGroup();
                  String channelName = settings.channels().get(i).config();
                  Color channelColor = settings.channels().get(i).color();
                  org.micromanager.display.ChannelDisplaySettings remembered =
                        RememberedDisplaySettings.loadChannel(
                              studio_, channelGroup, channelName, null, isRGB_);
                  // Everything remembered (contrast, gamma, visibility); the color is the
                  // one in the MDA channel table.
                  org.micromanager.display.ChannelDisplaySettings.Builder chBuilder =
                        (remembered != null ? remembered.copyBuilder()
                              : studio_.displays().channelDisplaySettingsBuilder())
                              .groupName(channelGroup)
                              .name(channelName)
                              .color(channelColor);
                  dsBuilder.channel(displayChannelIndex, chBuilder.build());
                  displayChannelIndex++;
               }
            }
            if (displayChannelIndex == 1) {
               dsBuilder.colorModeGrayscale();
            } else if (displayChannelIndex > 1) {
               dsBuilder.colorModeComposite();
            }
         } else {
            // Single channel (including RGB). In current-settings mode name it after the
            // preset the scope is set to, as Snap does, so it shares the remembered display
            // settings keyed on "<group>:<name>"; otherwise keep the "Default" fallback.
            String channelGroup = sessionUseCurrentSettings_
                    ? currentChannelGroup() : settings.channelGroup();
            String channelName = sessionUseCurrentSettings_
                    ? currentChannelName() : "Default";
            org.micromanager.display.ChannelDisplaySettings remembered =
                  RememberedDisplaySettings.loadChannel(
                        studio_, channelGroup, channelName, null, isRGB_);
            if (remembered != null) {
               dsBuilder.channel(0, remembered);
               displayChannelIndex = 1;
            }
            dsBuilder.colorModeGrayscale();
         }
         if (mm2Viewer_ != null) {
            mm2Viewer_.setDisplaySettings(dsBuilder.build());
         }
      } catch (Exception e) {
         studio_.logs().logError(e, "Explorer: failed to init display settings");
      }
   }

   /** Copies the settings that are not per channel; channels and color mode stay as built. */
   private static void copyViewerWideSettings(DisplaySettings from, DisplaySettings.Builder to) {
      if (from == null) {
         return;
      }
      to.autostretch(from.isAutostretchEnabled())
            .roiAutoscale(from.isROIAutoscaleEnabled())
            .autoscaleIgnoredQuantile(from.getAutoscaleIgnoredQuantile())
            .autoscaleIgnoringZeros(from.isAutoscaleIgnoringZeros())
            .uniformChannelScaling(from.isUniformChannelScalingEnabled())
            .histogramLogarithmic(from.isHistogramLogarithmic());
   }

   /**
    * Remembers display settings changes in the profile, with the policy of MM's own viewers:
    * live sessions are acquisitions and remember everything; reopened datasets only colors.
    */
   private void rememberDisplaySettings(DisplaySettingsChangedEvent event) {
      final TiledDataViewerDataViewerAPI viewer = mm2Viewer_;
      if (viewer == null || event.getDataViewer() != viewer) {
         return;
      }
      final boolean live = !loadedData_;
      DisplaySettings newSettings = event.getDisplaySettings();
      DisplaySettings oldSettings = event.getPreviousDisplaySettings();
      // Autostretched ranges can be updated in place, so on this transition unchanged-looking
      // channels still hold ranges that were never stored (see SnapLiveManager).
      boolean autostretchTurnedOff = oldSettings != null
            && oldSettings.isAutostretchEnabled() && !newSettings.isAutostretchEnabled();
      String summaryGroup = null;
      try {
         summaryGroup = viewer.getDataProvider().getSummaryMetadata().getChannelGroup();
      } catch (Exception e) {
         // Fall back to the group stored in the channel settings only
      }
      for (int ch = 0; ch < newSettings.getNumberOfChannels(); ch++) {
         ChannelDisplaySettings cds = newSettings.getChannelSettings(ch);
         if (!autostretchTurnedOff && oldSettings != null
               && ch < oldSettings.getNumberOfChannels()
               && cds.equals(oldSettings.getChannelSettings(ch))) {
            continue;
         }
         String name = cds.getName();
         if (name == null || name.isEmpty()) {
            continue; // not yet named (nameChannelInDisplaySettings): no stable key
         }
         String group = cds.getGroupName();
         if ((group == null || group.isEmpty()) && summaryGroup != null) {
            group = summaryGroup;
         }
         if (live) {
            RememberedDisplaySettings.storeChannel(studio_, group, name, cds, isRGB_);
         } else {
            RememberedDisplaySettings.storeChannelColor(studio_, group, name, cds.getColor());
         }
      }
      if (live && newSettings instanceof DefaultDisplaySettings) {
         ((DefaultDisplaySettings) newSettings).saveToProfile(EXPLORER_DISPLAY_SETTINGS_KEY);
      }
   }

   /** Subscriber on the viewer's event bus, kept apart from this class's Studio subscribers. */
   private final class DisplaySettingsRecorder {
      @Subscribe
      public void onDisplaySettingsChanged(DisplaySettingsChangedEvent event) {
         // Posted from the EDT, the render thread and the display executor; the profile
         // writes are serialized on the EDT.
         SwingUtilities.invokeLater(() -> rememberDisplaySettings(event));
      }
   }

   private void applyDisplaySettingsHeuristics(JSONObject summaryMetadata) {
      try {
         List<String> channelNames = new ArrayList<>();
         final String channelGroup = summaryMetadata.optString("ChGroup", "");
         if (summaryMetadata.has("ChNames")) {
            JSONArray chNames = summaryMetadata.getJSONArray("ChNames");
            for (int i = 0; i < chNames.length(); i++) {
               channelNames.add(chNames.getString(i));
            }
         } else {
            LinkedHashSet<String> seen = new LinkedHashSet<>();
            for (HashMap<String, Object> axes : storage_.getAxesSet()) {
               Object ch = axes.get("channel");
               if (ch != null) {
                  seen.add(ch.toString());
               }
            }
            channelNames.addAll(seen);
         }

         if (channelNames.isEmpty() || mm2Viewer_ == null) {
            return;
         }

         JSONObject storedNDVSettings = storage_.getDisplaySettings();
         DisplaySettings.Builder dsBuilder = studio_.displays().displaySettingsBuilder();
         dsBuilder = channelNames.size() > 1
               ? dsBuilder.colorModeComposite() : dsBuilder.colorModeGrayscale();
         for (int i = 0; i < channelNames.size(); i++) {
            String name = channelNames.get(i);
            Color color = null;
            if (storedNDVSettings != null) {
               try {
                  color = new Color(storedNDVSettings.getJSONObject(name).getInt("Color"));
               } catch (Exception e) {
                  // Ignore
               }
            }
            if (color == null || color.equals(Color.WHITE)) {
               org.micromanager.display.ChannelDisplaySettings remembered =
                     RememberedDisplaySettings.loadChannel(studio_, channelGroup, name, null);
               if (remembered != null && !remembered.getColor().equals(Color.WHITE)) {
                  color = remembered.getColor();
               }
            }
            if (color == null || color.equals(Color.WHITE)) {
               Color guessed = ColorPalettes.guessColor(name);
               if (!guessed.equals(Color.WHITE)) {
                  color = guessed;
               }
            }
            if (color == null || color.equals(Color.WHITE)) {
               color = ColorPalettes.getFromDefaultPalette(i);
            }
            dsBuilder.channel(i,
                  studio_.displays().channelDisplaySettingsBuilder()
                        .name(name)
                        .color(color).build());
         }
         mm2Viewer_.setDisplaySettings(dsBuilder.build());
      } catch (Exception e) {
         studio_.logs().logError(e, "Explorer: failed to apply display settings heuristics");
      }
   }

   private void writeSettingsToTempDir() {
      if (storage_ == null) {
         return;
      }
      String diskLocation = storage_.getDiskLocation();
      if (diskLocation == null) {
         return;
      }
      File dataDir = new File(diskLocation);
      if (!dataDir.exists()) {
         return;
      }
      try {
         if (pendingMMDisplaySettings_ != null) {
            File f = new File(dataDir, MM_DISPLAY_SETTINGS_FILE);
            ((DefaultDisplaySettings) pendingMMDisplaySettings_).save(f);
         }
         if (pendingViewState_ != null) {
            File f = new File(dataDir, VIEW_STATE_FILE);
            Files.write(f.toPath(),
                    pendingViewState_.toString(2).getBytes(StandardCharsets.UTF_8));
         }
      } catch (Exception e) {
         studio_.logs().logError(e, "Explorer: failed to write settings to data dir");
      }
   }

   private static JSONObject captureViewState(TiledDataViewerAPI viewer) {
      Point2D.Double offset = viewer.getViewOffset();
      Point2D.Double displaySize = viewer.getDisplayImageSize();
      Point2D.Double sourceSize = viewer.getFullResSourceDataSize();
      JSONObject json = new JSONObject();
      try {
         json.put("xView", offset.x);
         json.put("yView", offset.y);
         if (displaySize.x > 0 && sourceSize.x > 0) {
            json.put("magnification", displaySize.x / sourceSize.x);
         }
      } catch (mmcorej.org.json.JSONException e) {
         return null;
      }
      return json;
   }

   private static JSONObject loadViewState(File file) {
      if (!file.canRead()) {
         return null;
      }
      try {
         byte[] bytes = Files.readAllBytes(file.toPath());
         return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
      } catch (Exception e) {
         return null;
      }
   }

   // ===================== Vessel outline =====================

   /**
    * Called from ExplorerFrame when the operator changes the vessel type dropdown.
    * Clears any existing anchor and outline so the new vessel starts fresh.
    */
   public void setVesselType(VesselType v) {
      vesselType_ = (v != null) ? v : VesselType.NONE;
      vesselAnchorType_ = null;
      vesselUsedHcsCal_ = false;
      vesselOutlinePending_ = false;
      if (dataSource_ != null) {
         dataSource_.clearVesselOutline();
         redrawOverlay();
      }
      if (vesselType_.isMultiWell()) {
         // Report the calibration status even before a session starts: it is read from the
         // HCS plugin's profile, which does not depend on an active session. Only applying
         // it does, since that needs the pixel/stage transforms set up by startExplore().
         Point2D.Double hcsOffset = tryReadHcsCalibration();
         frame_.setHcsCalibrationStatus(hcsOffset != null);
         if (hcsOffset != null && exploring_) {
            applyHcsCalibration(hcsOffset);
         }
      } else {
         frame_.setHcsCalibrationStatus(false);
      }
      frame_.setExploringActive(exploring_, exploring_ && !loadedData_);
   }

   /**
    * Called from ExplorerFrame when an anchor button is clicked.
    * Reads the current stage position, computes the vessel outline in pixel space,
    * pushes it to ExplorerDataSource, triggers a redraw, and zooms to show the vessel.
    */
   public void setVesselAnchor(VesselType.AnchorType anchorType) {
      if (!exploring_ || vesselType_.isNone()) {
         return;
      }
      try {
         vesselAnchorStageX_ = studio_.core().getXPosition();
         vesselAnchorStageY_ = studio_.core().getYPosition();
         vesselAnchorType_   = anchorType;
         updateVesselOutline();
      } catch (Exception e) {
         studio_.logs().showError(e,
               "Explorer: could not read stage position for vessel anchor.");
      }
   }

   private void updateVesselOutline() {
      if (dataSource_ == null || vesselType_.isNone()) {
         return;
      }
      if (!vesselType_.isMultiWell() && vesselAnchorType_ == null) {
         return;
      }

      AffineTransform stageToPx = computePxPerUm() > 0
            ? stageToPixelTransform(vesselAnchorStageX_, vesselAnchorStageY_) : null;
      if (stageToPx == null) {
         vesselOutlinePending_ = true;
         return;
      }
      vesselOutlinePending_ = false;

      // MM convention: a sample's top-left has the lowest stage X and Y. Shapes are built in
      // stage space and mapped through the affine, which may flip or rotate the display.
      double wUm = vesselType_.getWidthUm();
      double hUm = vesselType_.getHeightUm();
      double minStageX;
      double minStageY;
      if (vesselType_.isMultiWell()) {
         // vesselAnchorStageX_/Y_ holds the plate top-left in stage coordinates
         // (set by applyHcsCalibration or setVesselWellAnchor).
         minStageX = vesselAnchorStageX_;
         minStageY = vesselAnchorStageY_;
      } else {
         switch (vesselAnchorType_) {
            case TOP_LEFT:
               minStageX = vesselAnchorStageX_;
               minStageY = vesselAnchorStageY_;
               break;
            case TOP_RIGHT:
               minStageX = vesselAnchorStageX_ - wUm;
               minStageY = vesselAnchorStageY_;
               break;
            case BOTTOM_LEFT:
               minStageX = vesselAnchorStageX_;
               minStageY = vesselAnchorStageY_ - hUm;
               break;
            case BOTTOM_RIGHT:
               minStageX = vesselAnchorStageX_ - wUm;
               minStageY = vesselAnchorStageY_ - hUm;
               break;
            case CENTER:
            default:
               minStageX = vesselAnchorStageX_ - wUm / 2.0;
               minStageY = vesselAnchorStageY_ - hUm / 2.0;
               break;
         }
      }
      Shape outlinePx = stageToPx.createTransformedShape(
            new Rectangle2D.Double(minStageX, minStageY, wUm, hUm));
      List<Shape> wellsPx = new ArrayList<>();
      if (vesselType_.isMultiWell()) {
         double wellW = vesselType_.getWellWidthUm();
         double wellH = vesselType_.getWellHeightUm();
         for (int r = 0; r < vesselType_.getWellRows(); r++) {
            for (int c = 0; c < vesselType_.getWellCols(); c++) {
               double wx = minStageX + vesselType_.getFirstWellXUm()
                     + c * vesselType_.getWellSpacingXUm() - wellW / 2.0;
               double wy = minStageY + vesselType_.getFirstWellYUm()
                     + r * vesselType_.getWellSpacingYUm() - wellH / 2.0;
               Shape wellUm = vesselType_.isWellsCircular()
                     ? new Ellipse2D.Double(wx, wy, wellW, wellH)
                     : new Rectangle2D.Double(wx, wy, wellW, wellH);
               wellsPx.add(stageToPx.createTransformedShape(wellUm));
            }
         }
      }
      dataSource_.setVesselOutline(vesselType_, outlinePx, wellsPx);
      redrawOverlay();
      Rectangle2D bounds = outlinePx.getBounds2D();
      zoomToVessel(bounds.getX(), bounds.getY(), bounds.getWidth(), bounds.getHeight());
   }

   /**
    * Affine equivalent of stageToPixel(), derived by probing it near (ox, oy) so it stays
    * in sync with that method. Null if the pixel mapping is not ready.
    */
   private AffineTransform stageToPixelTransform(double ox, double oy) {
      final double step = 1000.0;
      Point2D.Double p0 = stageToPixel(ox, oy);
      Point2D.Double px = stageToPixel(ox + step, oy);
      Point2D.Double py = stageToPixel(ox, oy + step);
      if (p0 == null || px == null || py == null) {
         return null;
      }
      double m00 = (px.x - p0.x) / step;
      double m10 = (px.y - p0.y) / step;
      double m01 = (py.x - p0.x) / step;
      double m11 = (py.y - p0.y) / step;
      return new AffineTransform(m00, m10, m01, m11,
            p0.x - m00 * ox - m01 * oy, p0.y - m10 * ox - m11 * oy);
   }

   private double computePxPerUm() {
      int tw = dataSource_ != null ? dataSource_.getTileWidth() : -1;
      int camW = canvasInitialCameraWidth();
      if (tw <= 0 || camW <= 0 || initialPixelSizeUm_ <= 0) {
         return -1;
      }
      return ((double) tw / camW) / initialPixelSizeUm_;
   }

   private void zoomToVessel(double tlX, double tlY, double widthPx, double heightPx) {
      if (viewer_ == null) {
         return;
      }
      final double margin = 0.15;
      final double displayW = widthPx  * (1.0 + 2 * margin);
      final double displayH = heightPx * (1.0 + 2 * margin);
      final double offsetX  = tlX - widthPx  * margin;
      final double offsetY  = tlY - heightPx * margin;
      SwingUtilities.invokeLater(() -> {
         viewer_.setViewOffset(offsetX, offsetY);
         viewer_.setFullResSourceDataSizeAspectCorrected(displayW, displayH);
      });
   }

   private void applyHcsCalibration(Point2D.Double offset) {
      // HCS formula: stage_XY = plate_definition_XY + offset.
      // Plate top-left is at plate definition (0, 0), so plateTL in stage coords = offset.
      vesselAnchorStageX_ = offset.x;
      vesselAnchorStageY_ = offset.y;
      vesselUsedHcsCal_   = true;
      vesselAnchorWellRow_ = 0;
      vesselAnchorWellCol_ = 0;
      updateVesselOutline();
   }

   /**
    * Sets the vessel anchor from the current stage position, interpreted as the center of
    * the given well (0-based row/col).  Computes the plate top-left from the well geometry.
    * Called from ExplorerFrame when the operator clicks "Set Anchor".
    */
   public void setVesselWellAnchor(int row, int col) {
      if (!exploring_ || !vesselType_.isMultiWell()) {
         return;
      }
      try {
         double stageX = studio_.core().getXPosition();
         double stageY = studio_.core().getYPosition();
         // Stage position of plate top-left = stage position of well center minus
         // how far that well's center is from the plate's top-left corner.
         vesselAnchorStageX_ = stageX
               - vesselType_.getFirstWellXUm()
               - col * vesselType_.getWellSpacingXUm();
         vesselAnchorStageY_ = stageY
               - vesselType_.getFirstWellYUm()
               - row * vesselType_.getWellSpacingYUm();
         vesselAnchorWellRow_ = row;
         vesselAnchorWellCol_ = col;
         vesselUsedHcsCal_ = false;
         vesselAnchorType_ = null;
         updateVesselOutline();
      } catch (Exception e) {
         studio_.logs().showError(e,
               "Explorer: could not read stage position for vessel well anchor.");
      }
   }

   /**
    * Reads the HCS SiteGenerator offset from the profile via reflection.
    * Returns null if HCS is not installed, not calibrated, or calibration values are NaN.
    * The returned offset satisfies: stage_XY = plate_definition_XY + offset.
    */
   private Point2D.Double tryReadHcsCalibration() {
      try {
         Class<?> sgClass = Class.forName("org.micromanager.hcs.SiteGenerator");
         java.util.List<Double> offset = studio_.profile()
               .getSettings(sgClass)
               .getDoubleList("site_offset",
                     java.util.Arrays.asList(Double.NaN, Double.NaN));
         if (offset.size() >= 2
               && Double.isFinite(offset.get(0))
               && Double.isFinite(offset.get(1))) {
            return new Point2D.Double(offset.get(0), offset.get(1));
         }
      } catch (ClassNotFoundException ignored) {
         // HCS plugin not installed
      } catch (Exception e) {
         studio_.logs().logError(e, "Explorer: error reading HCS calibration");
      }
      return null;
   }
}
