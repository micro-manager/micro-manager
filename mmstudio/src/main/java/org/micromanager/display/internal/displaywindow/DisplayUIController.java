// Copyright (C) 2015-2017 Open Imaging, Inc.
//           (C) 2015 Regents of the University of California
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

package org.micromanager.display.internal.displaywindow;

import com.bulenkov.iconloader.IconLoader;
import com.google.common.base.Joiner;
import com.google.common.base.Preconditions;
import com.google.common.eventbus.Subscribe;
import ij.ImagePlus;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsEnvironment;
import java.awt.Insets;
import java.awt.LayoutManager;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.awt.event.MouseWheelEvent;
import java.awt.event.WindowEvent;
import java.awt.event.WindowListener;
import java.awt.geom.Rectangle2D;
import java.io.Closeable;
import java.io.IOException;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JRootPane;
import javax.swing.JSpinner;
import javax.swing.JToggleButton;
import javax.swing.KeyStroke;
import javax.swing.SpinnerModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import javax.swing.event.ChangeEvent;
import net.miginfocom.layout.CC;
import net.miginfocom.layout.LC;
import net.miginfocom.swing.MigLayout;
import org.micromanager.ApplicationSkin;
import org.micromanager.Studio;
import org.micromanager.data.Coords;
import org.micromanager.data.Image;
import org.micromanager.data.Metadata;
import org.micromanager.data.internal.DefaultCoords;
import org.micromanager.display.ChannelDisplaySettings;
import org.micromanager.display.ComponentDisplaySettings;
import org.micromanager.display.DisplaySettings;
import org.micromanager.display.DisplayWindowControlsFactory;
import org.micromanager.display.internal.DefaultComponentDisplaySettings;
import org.micromanager.display.internal.RememberedDisplaySettings;
import org.micromanager.display.internal.RgbScaling;
import org.micromanager.display.internal.animate.AnimationController;
import org.micromanager.display.internal.displaywindow.imagej.ImageJBridge;
import org.micromanager.display.internal.displaywindow.imagej.MMImageCanvas;
import org.micromanager.display.internal.event.DataViewerMousePixelInfoChangedEvent;
import org.micromanager.display.internal.event.DisplayKeyPressEvent;
import org.micromanager.display.internal.event.DisplayMouseEvent;
import org.micromanager.display.internal.event.DisplayMouseWheelEvent;
import org.micromanager.display.internal.gearmenu.GearButton;
import org.micromanager.display.internal.imagestats.BoundsRectAndMask;
import org.micromanager.display.internal.imagestats.ComponentStats;
import org.micromanager.display.internal.imagestats.ImageStats;
import org.micromanager.display.internal.imagestats.ImagesAndStats;
import org.micromanager.display.overlay.Overlay;
import org.micromanager.events.LiveModeEvent;
import org.micromanager.events.internal.ChannelColorEvent;
import org.micromanager.internal.utils.CoalescentEDTRunnablePool;
import org.micromanager.internal.utils.CoalescentEDTRunnablePool.CoalescentRunnable;
import org.micromanager.internal.utils.ColorMaps;
import org.micromanager.internal.utils.GUIUtils;
import org.micromanager.internal.utils.Geometry;
import org.micromanager.internal.utils.JavaUtils;
import org.micromanager.internal.utils.MustCallOnEDT;
import org.micromanager.internal.utils.NumberUtils;
import org.micromanager.internal.utils.PopupButton;
import org.micromanager.internal.utils.ReportingUtils;
import org.micromanager.internal.utils.ThreadFactoryFactory;
import org.micromanager.internal.utils.UiScale;
import org.micromanager.internal.utils.WindowPositioning;
import org.micromanager.internal.utils.performance.PerformanceMonitor;
import org.micromanager.internal.utils.performance.TimeIntervalRunningQuantile;

/**
 * Manages the JFrame(s) for image displays.
 *
 * <p>This is a controller object that coordinates and routes activity. It also
 * creates and destroys the actual JFrame.
 *
 * <p>This is the object that holds the state describing which images are
 * currently displayed (as opposed to {@code DisplayController}'s notion of
 * the current display position, which may update faster than the actual UI.
 *
 * @author Mark A. Tsuchida
 */
public final class DisplayUIController implements Closeable, WindowListener,
      MDScrollBarPanel.Listener {
   private final Studio studio_;
   private DisplayController displayController_;
   private AnimationController<Coords> animationController_;

   // All fields must only be accessed from the EDT unless otherwise noted.

   private DisplayWindowControlsFactory controlsFactory_;

   private JFrame frame_; // Not null if not closed
   private JFrame fullScreenFrame_; // Not null iff in full-screen mode

   // We place all components in a JPanel, so that they can be transferred
   // en bloc to and from the full screen window.
   private final JPanel contentPanel_;

   // Other UI components to which we need access after creation
   private JLabel noImagesMessageLabel_;
   private JPanel canvasPanel_;
   private JPanel canvasBorderPanel_;
   private JComponent topControlPanel_;
   private JComponent bottomControlPanel_;
   private JButton fullScreenButton_;
   private JButton zoomInButton_;
   private JButton zoomOutButton_;
   private JLabel pixelInfoLabel_;
   private JLabel imageInfoLabel_;
   private JLabel newImageIndicator_;
   private JLabel fpsLabel_;
   private JLabel cameraFpsLabel_;
   private JLabel infoLabel_;
   private PopupButton playbackFpsButton_;
   private SaveButton saveButton_;
   private GearButton gearButton_;
   private JSpinner playbackFpsSpinner_;
   private MDScrollBarPanel scrollBarPanel_;

   // Subcomponents of the N-dimensional scroll bar panel
   // We need to look up in both directions, and don't need the efficiency of
   // a map for the small number of elements, so use lists of pairs.
   private final List<Map.Entry<String, JToggleButton>> axisAnimationButtons_ =
         new ArrayList<>();
   private final List<Map.Entry<String, PopupButton>> axisPositionButtons_ =
         new ArrayList<>();
   private List<Map.Entry<String, PopupButton>> axisLinkButtons_ =
         new ArrayList<>();
   private final List<Map.Entry<String, JButton>> axisLockButtons_ =
         new ArrayList<>();

   private static final Icon PLAY_ICON = IconLoader.getIcon(
         "/org/micromanager/icons/play.png");
   private static final Icon PAUSE_ICON = IconLoader.getIcon(
         "/org/micromanager/icons/pause.png");
   private static final Icon UNLOCKED_ICON = IconLoader.getIcon(
         "/org/micromanager/icons/lock_open.png");
   // TODO: Make Icons same size so that they are not moving around when changing
   private static final Icon BLACK_LOCKED_ICON = IconLoader.getIcon(
         "/org/micromanager/icons/lock_locked.png");
   private static final Icon RED_LOCKED_ICON = IconLoader.getIcon(
         "/org/micromanager/icons/lock_super.png");

   private final Insets buttonInsets_ = new Insets(0, 5, 0, 5);

   private ImageJBridge ijBridge_;
   // ImageJ channel count when display settings were last applied; channels added
   // after that have no scaling/color/gamma in ImageJ until settings are re-applied.
   private int appliedChannelCount_ = 0;

   // Data display state of the UI (which may lag behind the display
   // controller's notion of what's current)
   private final List<String> displayedAxes_ = new ArrayList<>();
   private final List<Integer> displayedAxisLengths_ = new ArrayList<>();
   // O(1) lookup for axis indices
   private final Map<String, Integer> displayedAxesIndexMap_ = new HashMap<>();
   private ImagesAndStats displayedImages_;
   private Double cachedPixelSize_ = -1.0;
   private boolean isPreview_ = false;
   private static ChannelColorEvent channelColorEvent_;

   private BoundsRectAndMask lastSeenSelection_;

   private Rectangle mouseLocationOnImage_; // null if mouse outside of canvas

   private long lastAnimationIntervalAdjustmentNs_;

   private final ScheduledExecutorService scheduledExecutor_ =
         Executors.newSingleThreadScheduledExecutor(ThreadFactoryFactory
               .createThreadFactory("DisplayUIController"));

   final ScheduledThreadPoolExecutor skippedImageDisplayExecutor_;
   private ScheduledFuture<?> scheduledDisplayFuture_;

   // Display rate estimation
   private static final int DISPLAY_INTERVAL_SMOOTH_N_SAMPLES = 50;
   private final AtomicBoolean repaintScheduledForNewImages_ =
         new AtomicBoolean(false);
   private final AtomicReference<TimeIntervalRunningQuantile>
         displayIntervalEstimator_ =
         new AtomicReference<>(TimeIntervalRunningQuantile.create(
               DISPLAY_INTERVAL_SMOOTH_N_SAMPLES));

   private CoalescentEDTRunnablePool runnablePool_ =
         CoalescentEDTRunnablePool.create();

   private PerformanceMonitor perfMon_;

   private long nrLiveFramesReceived_ = 0;
   private long lastImageNumber_ = 0;
   private long nrInLongestAxis_ = 0;
   private int digitsInLongestAxis_ = 1;
   private double durationMs_ = 0.0;
   private double lastElapsedTimeMs_ = 0.0;
   private double fps_ = 0.0;

   private static final int MIN_CANVAS_HEIGHT = 100;
   private static final int BORDER_THICKNESS = 2;


   @MustCallOnEDT
   static DisplayUIController create(Studio studio,
                                     DisplayController parent,
                                     DisplayWindowControlsFactory controlsFactory,
                                     AnimationController<Coords> animationController) {
      DisplayUIController instance = new DisplayUIController(studio, parent,
            controlsFactory, animationController);
      parent.registerForEvents(instance);
      parent.registerForEvents(new DisplayUIKeyListener(instance));
      studio.events().registerForEvents(instance);
      instance.frame_.addWindowListener(instance);
      return instance;
   }

   @MustCallOnEDT
   private DisplayUIController(Studio studio,
                               DisplayController parent,
                               DisplayWindowControlsFactory controlsFactory,
                               AnimationController<Coords> animationController) {
      studio_ = studio;
      displayController_ = parent;
      animationController_ = animationController;
      controlsFactory_ = controlsFactory;
      frame_ = makeFrame(false);
      contentPanel_ = buildInitialUI();
      frame_.add(contentPanel_);
      frame_.validate();
      skippedImageDisplayExecutor_ =
               new ScheduledThreadPoolExecutor(1);
      skippedImageDisplayExecutor_.setRemoveOnCancelPolicy(true);
   }

   public void setPerformanceMonitor(PerformanceMonitor perfMon) {
      perfMon_ = perfMon;
   }

   @MustCallOnEDT
   private JFrame makeFrame(boolean fullScreen) {
      JFrame frame;
      if (!fullScreen) {
         frame = new JFrame("image display window");
         frame.setIconImage(Toolkit.getDefaultToolkit().getImage(
               getClass().getResource("/org/micromanager/icons/microscope.gif")));
         frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
         frame.setBounds(320, 320, UiScale.scale(480), UiScale.scale(320));

         // TODO Determine initial window bounds using a CascadingWindowPositioner:
         // - (Setting canvas zoom has been handled by DisplayController (ImageJLink))
         // - Determine the frame size to show the entire image at current zoom
         // - Fetch last-used top-left from profile
         // - If no other viewer frames are open, use the last-used top-left (but
         //   see below for adjustment when window doesn't fit in screen)
         // - Add cascading offset to top-left if any other viewer frames are open
         //   - Normally, offset is x=y=d, where d = frame_.getInsets().top
         //   - But if that offset would cause window to go off bottom (not right),
         //     then set absolute y to top of available screen area. In this case,
         //     the x position should be computed as 2*d plus the intersection of
         //     the top of the available screen area with the 45-degree line
         //     extending upper-left from the top-left of the previous (x, y) (with
         //     a minimum x of 0)
         //   - If frame's x is <100 from the right edge of available screen area,
         //     shift down by d and set absolute x to left edge of monitor
         //   - Finally, if the previous step leaves the vert overlap <100,
         //     set absolute x and y to top-left of available screen area.
         // - Having determined the top-left position, set the width and height
         //   such that bottom of frame does not extend beyond available screen
         //   area and width of frame is no more than the width of available screen
         //   area.
         // - In any case, the screen to use is the screen in which a viewer window
         //   was last found (not created).
      } else {
         frame = new JFrame();
         frame.setUndecorated(true);
         frame.setResizable(false);
         GraphicsConfiguration gc = frame_.getGraphicsConfiguration();
         if (gc == null) {
            gc = GraphicsEnvironment.getLocalGraphicsEnvironment()
                  .getDefaultScreenDevice().getDefaultConfiguration();
         }
         frame.setBounds(GUIUtils.getFullScreenBounds(gc));
         frame.setExtendedState(JFrame.MAXIMIZED_BOTH);
      }
      setTitle(frame);
      JRootPane rootPane = frame.getRootPane();
      String copyText = "Copy";
      KeyStroke copyKeyStroke = KeyStroke.getKeyStroke(KeyEvent.VK_C,
            Toolkit.getDefaultToolkit().getMenuShortcutKeyMask());
      rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(copyKeyStroke, copyText);
      rootPane.getActionMap().put(copyText, new CopyAsDisplayed(studio_, this));
      return frame;
   }

   @MustCallOnEDT
   @Override
   public void close() {
      setVisible(false);
      if (ijBridge_ != null) {
         ijBridge_.mm2ijWindowClosed();
         ijBridge_ = null;
      }
      // unregister from the two event busses we are registered to
      studio_.events().unregisterForEvents(this);
      displayController_.unregisterForEvents(this);

      // make objects available for garbage collection
      scrollBarPanel_.removeListener(this);
      scrollBarPanel_ = null;
      playbackFpsSpinner_.removeChangeListener(this::handlePlaybackFpsSpinner);
      playbackFpsButton_.removePopupButtonListener((PopupButton button) -> {
         playbackFpsSpinner_.setValue(displayController_.getPlaybackSpeedFps());
      });
      playbackFpsSpinner_ = null;
      for (MouseListener ml : saveButton_.getMouseListeners()) {
         saveButton_.removeMouseListener(ml);
      }
      saveButton_ = null;
      gearButton_.cleanup();
      gearButton_ = null;
      playbackFpsButton_ = null;
      scrollBarPanel_ = null;

      axisLinkButtons_ = null;
      displayController_ = null;
      animationController_ = null;
      controlsFactory_ = null;
      displayedImages_ = null;
      perfMon_ = null;
      runnablePool_ = null;

      if (fullScreenFrame_ != null) {
         fullScreenFrame_.dispose();
         fullScreenFrame_ = null;
      }
      if (frame_ != null) {
         frame_.dispose();
         frame_ = null;
      }
      bottomControlPanel_ = null;
   }

   @MustCallOnEDT
   public JFrame getFrame() {
      return fullScreenFrame_ == null ? frame_ : fullScreenFrame_;
   }

   @MustCallOnEDT
   public ImagePlus getIJImagePlus() {
      return ijBridge_.getIJImagePlus();
   }

   @MustCallOnEDT
   public void setWindowPositioning(String key) {
      if (frame_ != null) {
         WindowPositioning.setUpBoundsMemory(frame_, DisplayUIController.class, key);
      }
   }

   /**
    * Not ideal, but the Image Exporter needs access to the canvas to grab images.
    *
    * @return ImageJCanvas for this viewer
    */
   public MMImageCanvas getIJImageCanvas() {
      return ijBridge_.getIJImageCanvas();
   }

   @MustCallOnEDT
   private JPanel buildInitialUI() {
      JPanel contentPanel = new JPanel();
      contentPanel.setLayout(new MigLayout("insets 1, gap 1 1, fill",
            "[grow, fill]",
            "[] 0 [grow, fill] related []"));

      canvasPanel_ = new JPanel(new MigLayout("insets 0, fill"));
      noImagesMessageLabel_ = new JLabel("Waiting for Image...");
      noImagesMessageLabel_.setEnabled(false);
      canvasPanel_.add(noImagesMessageLabel_, "align center");

      topControlPanel_ = buildTopControls();
      bottomControlPanel_ = buildBottomControls();

      contentPanel.add(topControlPanel_, "growx, wrap");
      contentPanel.add(canvasPanel_, "align center, grow, wrap");
      contentPanel.add(bottomControlPanel_, "align center, growx, wrap");

      // Prevent controls from getting obscured by shrinking the frame
      int minWidth = Math.max(Math.max(topControlPanel_.getMinimumSize().width,
            bottomControlPanel_.getMinimumSize().width), canvasPanel_.getMinimumSize().width);
      int minHeight = topControlPanel_.getMinimumSize().height
            + MIN_CANVAS_HEIGHT
            + bottomControlPanel_.getMinimumSize().height;
      Insets frameInsets = frame_.getInsets();
      minWidth += frameInsets.left + frameInsets.right;
      minHeight += frameInsets.top + frameInsets.bottom;
      frame_.setMinimumSize(new Dimension(minWidth, minHeight));

      return contentPanel;
   }

   @MustCallOnEDT
   private void setupDisplayUI(ImagesAndStats images) {
      if (ijBridge_ != null) {
         return;
      }

      ijBridge_ = ImageJBridge.create(this, images);
      if (ijBridge_.getIJImageCanvas() == null) {
         studio_.logs().logMessage("ImageJBridge failed to create an ImageJ canvas");
      }
      double zoomRatio = getDisplayController().getDisplaySettings().getZoomRatio();
      if (zoomRatio <= 0) {
         zoomRatio = 1.0;
      }
      ijBridge_.mm2ijSetZoom(zoomRatio);

      canvasPanel_.removeAll();
      noImagesMessageLabel_ = null;

      canvasBorderPanel_ = new JPanel(new MigLayout("insets 0, fill"));
      canvasBorderPanel_.setBorder(BorderFactory.createLineBorder(
            Color.BLACK, BORDER_THICKNESS));
      canvasBorderPanel_.add(ijBridge_.getIJImageCanvas());
      canvasPanel_.add(canvasBorderPanel_, "align center");

      // Allow canvas to shrink when user resizes window
      ijBridge_.getIJImageCanvas().setMinimumSize(new Dimension(1, 1));

      updateZoomUIState();
      canvasDidChangeSize();

   }

   @MustCallOnEDT
   private JPanel makeValidationRootJPanel(LayoutManager layoutManager) {
      // Create a JPanel that doesn't propagate layout invalidation upward.
      // This should reduce repaings of the canvas, which lives outside of the
      // panel created here. However, it is not clear how much this helps in
      // practice: a revalidation within a JPanel created here still seems to
      // interfere with smooth canvas animation (OS X 10.10/JDK 1.6).
      return new JPanel(layoutManager) {
         @Override
         public boolean isValidateRoot() {
            return true;
         }
      };
   }

   @MustCallOnEDT
   private JComponent buildTopControls() {
      final JPanel panel = makeValidationRootJPanel(
            new MigLayout("insets 0, gap 1 1, fillx"));
      final JPanel buttonPanel = new JPanel(new MigLayout("insets 0, gap 1 1"));

      fullScreenButton_ = new JButton();
      fullScreenButton_.setFont(GUIUtils.buttonFont());
      fullScreenButton_.addActionListener((ActionEvent e) -> {
         setFullScreenMode(!isFullScreenMode());
      });
      setFullScreenMode(isFullScreenMode()); // Sync button state
      buttonPanel.add(fullScreenButton_);

      zoomInButton_ = new JButton(
            IconLoader.getIcon("/org/micromanager/icons/zoom_in.png"));
      zoomInButton_.setToolTipText("Zoom in");
      zoomInButton_.addActionListener((ActionEvent e) -> {
         zoomIn();
      });
      zoomInButton_.setEnabled(false); // No canvas yet
      buttonPanel.add(zoomInButton_);

      zoomOutButton_ = new JButton(
            IconLoader.getIcon("/org/micromanager/icons/zoom_out.png"));
      zoomOutButton_.setToolTipText("Zoom out");
      zoomOutButton_.addActionListener((ActionEvent e) -> {
         zoomOut();
      });
      zoomOutButton_.setEnabled(false); // No canvas yet
      buttonPanel.add(zoomOutButton_);

      panel.add(buttonPanel, "split 3");
      panel.add(new JPanel(), "growx");

      infoLabel_ = new JLabel("No Image yet");
      panel.add(infoLabel_, "wrap");

      return panel;
   }

   @MustCallOnEDT
   private JComponent buildBottomControls() {
      final JPanel panel = makeValidationRootJPanel(
            new MigLayout(new LC().insets("1").gridGap("0", "0").fillX()));

      Coords intendedDimensions = displayController_.getDataProvider().getSummaryMetadata()
            .getIntendedDimensions();
      for (String axis : intendedDimensions.getAxes()) {
         nrInLongestAxis_ = Math.max(intendedDimensions.getIndex(axis), nrInLongestAxis_);
      }
      if (nrInLongestAxis_ > 0) {
         digitsInLongestAxis_ = (int) Math.floor(Math.log10(nrInLongestAxis_)) + 1;
      }

      pixelInfoLabel_ = new JLabel(" ");
      pixelInfoLabel_.setFont(pixelInfoLabel_.getFont().deriveFont(UiScale.fontSize(10.0f)));
      pixelInfoLabel_.setMinimumSize(new Dimension(0, 10));
      panel.add(pixelInfoLabel_, new CC().split(3));
      imageInfoLabel_ = new JLabel("Image Info here");
      imageInfoLabel_.setFont(pixelInfoLabel_.getFont().deriveFont(UiScale.fontSize(10.0f)));
      panel.add(imageInfoLabel_, new CC().growX());

      SpinnerModel fpsModel = new FpsSpinnerNumberModel(10.0, 1.0, 1000.0);
      playbackFpsSpinner_ = new JSpinner(fpsModel);
      playbackFpsSpinner_.addChangeListener(this::handlePlaybackFpsSpinner);
      playbackFpsButton_ = PopupButton.create("", playbackFpsSpinner_);
      playbackFpsButton_.setFont(playbackFpsButton_.getFont().deriveFont(UiScale.fontSize(10.0f)));
      int width = 24 + playbackFpsButton_.getFontMetrics(
            playbackFpsButton_.getFont()).stringWidth("Playback: 9999.0 fps");
      Dimension fpsButtonSize = new Dimension(width,
            pixelInfoLabel_.getPreferredSize().height + 12);
      playbackFpsButton_.setMinimumSize(fpsButtonSize);
      playbackFpsButton_.setMaximumSize(fpsButtonSize);
      playbackFpsButton_.setPreferredSize(fpsButtonSize);
      playbackFpsButton_.setMargin(buttonInsets_);
      playbackFpsButton_.addPopupButtonListener((PopupButton button) -> {
         playbackFpsSpinner_.setValue(displayController_.getPlaybackSpeedFps());
      });
      setPlaybackFpsIndicator(displayController_.getPlaybackSpeedFps());
      playbackFpsButton_.setVisible(false);
      panel.add(playbackFpsButton_, new CC().hideMode(2).wrap());

      MDScrollBarPanel.ControlsFactory leftFactory =
            this::makeScrollBarLeftControls;
      MDScrollBarPanel.ControlsFactory rightFactory =
            this::makeScrollBarRightControls;
      scrollBarPanel_ = MDScrollBarPanel.create(leftFactory, rightFactory);
      scrollBarPanel_.addListener(this);
      panel.add(scrollBarPanel_, new CC().growX().pushX().split(2).wrap());


      JPanel customControlsPanel =
            new JPanel(new MigLayout(new LC().insets("0").gridGap("1", "0")));
      if (controlsFactory_ != null) {
         for (Component c : controlsFactory_.makeControls(displayController_)) {
            customControlsPanel.add(c);
         }
      }

      panel.add(customControlsPanel, new CC().split());

      final JPanel tmp2Panel = new JPanel();
      newImageIndicator_ = new JLabel("NEW IMAGE");
      newImageIndicator_.setFont(newImageIndicator_.getFont()
            .deriveFont(UiScale.fontSize(10.0f)).deriveFont(Font.BOLD));
      newImageIndicator_.setVisible(false);
      tmp2Panel.add(newImageIndicator_, new CC().hideMode(2));
      fpsLabel_ = new JLabel(" ");
      fpsLabel_.setFont(fpsLabel_.getFont().deriveFont(UiScale.fontSize(10.0f)));
      tmp2Panel.add(fpsLabel_, new CC());
      cameraFpsLabel_ = new JLabel(" ");
      cameraFpsLabel_.setFont(fpsLabel_.getFont().deriveFont(UiScale.fontSize(10.0f)));
      tmp2Panel.add(cameraFpsLabel_, new CC());
      panel.add(tmp2Panel, new CC().growX());

      saveButton_ = new SaveButton(studio_, displayController_);
      panel.add(saveButton_);
      gearButton_ = new GearButton(displayController_, studio_);
      panel.add(gearButton_, new CC().push());

      // automatic calculation of minimum size of bottom panel
      // can be misleading because no minimum size for the scrollbars is included.
      // So, help out a bit by setting a reasonable minimum
      panel.setMinimumSize(UiScale.dim(400, 55));

      return panel;
   }

   @MustCallOnEDT
   private JComponent makeScrollBarLeftControls(final String axis, final int height) {
      JPanel ret = new JPanel(new MigLayout(
            new LC().insets("0").gridGap("0", "0").fillX()));

      JToggleButton animateButton = null;
      for (Map.Entry<String, JToggleButton> e : axisAnimationButtons_) {
         if (axis.equals(e.getKey())) {
            animateButton = e.getValue();
            break;
         }
      }
      if (animateButton == null) {
         animateButton = new JToggleButton(axis.substring(0, 1));
         animateButton.setFont(animateButton.getFont().deriveFont(UiScale.fontSize(10.0f)));
         int fontWidth = animateButton.getFontMetrics(animateButton.getFont())
               .stringWidth("z");
         int offset = 28;
         if (JavaUtils.isWindows()) {
            offset = 22;
            animateButton.setBorderPainted(false);
         }
         int width = offset + PLAY_ICON.getIconWidth() + fontWidth;
         Dimension size = new Dimension(width, height);
         animateButton.setMinimumSize(size);
         animateButton.setMaximumSize(size);
         animateButton.setPreferredSize(size);
         animateButton.setHorizontalAlignment(SwingConstants.LEFT);
         animateButton.setHorizontalTextPosition(SwingConstants.RIGHT);
         // At least on Windows, the night skin foreground color is ignored by the look and feel
         // set explicitly to white if we are on Windows in night mode, non-standard colors
         // appear to be ignored.
         if (JavaUtils.isWindows() && studio_.app().skin().getSkin().equals(
               ApplicationSkin.SkinMode.NIGHT)) {
            animateButton.setForeground(Color.WHITE);
         }
         animateButton.setIcon(PLAY_ICON);
         animateButton.setSelectedIcon(PAUSE_ICON);
         animateButton.setMargin(buttonInsets_);
         animateButton.addActionListener(this::handleAxisAnimateButton);
         axisAnimationButtons_.add(new AbstractMap.SimpleEntry<>(
               axis, animateButton));
      }
      ret.add(animateButton, new CC());

      PopupButton positionButton = null;
      for (Map.Entry<String, PopupButton> e : axisPositionButtons_) {
         if (axis.equals(e.getKey())) {
            positionButton = e.getValue();
            break;
         }
      }
      if (positionButton == null) {

         SpinnerModel axisModel = new SpinnerNumberModel(1, 1, 1, 1);
         final JSpinner axisSpinner = new JSpinner(axisModel);
         axisSpinner.addChangeListener((ChangeEvent e) -> {
            handleAxisSpinner(axis, axisSpinner, e);
         });
         axisSpinner.setFont(axisSpinner.getFont().deriveFont(UiScale.fontSize(10.0f)));
         // setting a minimum size on the spinner does not seem to have any effects
         positionButton = PopupButton.create("", axisSpinner);
         positionButton.setFont(positionButton.getFont().deriveFont(UiScale.fontSize(10.0f)));
         int offset = 0;
         if (JavaUtils.isWindows()) {
            offset = 10;
            positionButton.setBorderPainted(false);
         }
         StringBuilder sb = new StringBuilder();
         for (int i = 0; i < digitsInLongestAxis_; i++) {
            sb.append('9');
         }
         sb.append('/');
         // Not sure why, but we need more space on the right
         for (int i = 0; i < digitsInLongestAxis_ + 4; i++) {
            sb.append('9');
         }
         int width = offset + positionButton.getFontMetrics(positionButton.getFont())
               .stringWidth(sb.toString());
         positionButton.setHorizontalAlignment(SwingConstants.LEFT);
         Dimension size = new Dimension(width, height);
         positionButton.setMinimumSize(size);
         positionButton.setMaximumSize(size);
         positionButton.setPreferredSize(size);
         positionButton.setMargin(buttonInsets_);
         // at least on Windows, the night skin foreground color is ignored by the look and feel
         // Set explicitly to white if we are on Windows in night mode
         if (JavaUtils.isWindows() && studio_.app().skin().getSkin().equals(
               ApplicationSkin.SkinMode.NIGHT)) {
            positionButton.setForeground(Color.WHITE);
         }
         axisPositionButtons_.add(new AbstractMap.SimpleEntry<>(
               axis, positionButton));
      }
      ret.add(positionButton, new CC());

      return ret;
   }

   @MustCallOnEDT
   private JComponent makeScrollBarRightControls(final String axis, int height) {
      JPanel ret = new JPanel(new MigLayout(
            new LC().insets("0").gridGap("0", "0").fillX()));

      PopupButton linkButton = null;
      for (Map.Entry<String, PopupButton> e : axisLinkButtons_) {
         if (axis.equals(e.getKey())) {
            linkButton = e.getValue();
            break;
         }
      }
      if (linkButton == null) {
         final AxisLinker linker = AxisLinker.create(
               displayController_.getLinkManager(),
               displayController_, axis);
         final JPopupMenu linkPopup = new JPopupMenu();
         linkButton = PopupButton.create(IconLoader.getIcon(
               "/org/micromanager/icons/linkflat.png"), linkPopup);
         linkButton.addPopupButtonListener((PopupButton button) -> {
            linker.updatePopupMenu(linkPopup);
         });
         linkButton.setDisabledIcon(IconLoader.getDisabledIcon(linkButton.getIcon()));
         Dimension size = new Dimension(3 * height / 2, height);
         linkButton.setMinimumSize(size);
         linkButton.setMaximumSize(size);
         linkButton.setPreferredSize(size);
         axisLinkButtons_.add(new AbstractMap.SimpleEntry<>(axis, linkButton));
      }
      ret.add(linkButton, new CC());

      JButton lockButton = null;
      for (Map.Entry<String, JButton> e : axisLockButtons_) {
         if (axis.equals(e.getKey())) {
            lockButton = e.getValue();
            break;
         }
      }
      if (lockButton == null) {

         lockButton = new JButton();
         Dimension size = new Dimension(UNLOCKED_ICON.getIconWidth() + 6,
               MDScrollBarPanel.ROW_HEIGHT);
         lockButton.setMinimumSize(size);
         lockButton.setPreferredSize(size);
         lockButton.setIcon(UNLOCKED_ICON);
         lockButton.addActionListener((ActionEvent e) -> {
            handleLockButton(axis, e);
         });
         // TODO: Right-click menu
         // lockButton.setComponentPopupMenu(new JPopupMenu());
         axisLockButtons_.add(new AbstractMap.SimpleEntry<>(
               axis, lockButton));
      }

      ret.add(lockButton, new CC());

      return ret;
   }

   @MustCallOnEDT
   void expandDisplayedRangeToInclude(Coords... coords) {
      expandDisplayedRangeToInclude(Arrays.asList(coords));
   }

   @MustCallOnEDT
   void expandDisplayedRangeToInclude(Collection<Coords> coords) {
      if (noImagesMessageLabel_ != null) {
         noImagesMessageLabel_.setText("Preparing to Display...");
      }

      boolean axesChanged = false;

      for (Coords c : coords) {
         for (String axis : c.getAxes()) {
            if (axis != null) {
               int index = c.getIndex(axis);
               // Use O(1) HashMap lookup instead of O(N) ArrayList.indexOf()
               Integer axisIndexObj = displayedAxesIndexMap_.get(axis);
               if (axisIndexObj == null) {
                  int newAxisIndex = displayedAxes_.size();
                  displayedAxes_.add(axis);
                  displayedAxisLengths_.add(index + 1);
                  displayedAxesIndexMap_.put(axis, newAxisIndex);
                  axesChanged = true;
               } else {
                  int axisIndex = axisIndexObj;
                  int oldLength = displayedAxisLengths_.get(axisIndex);
                  int newLength = Math.max(oldLength, index + 1);
                  if (newLength != oldLength) {
                     displayedAxisLengths_.set(axisIndex, newLength);
                     axesChanged = true;
                  }
               }
            } else {
               studio_.logs().logError("Null axis in Coords: " + c);
            }
         }
      }

      // Skip expensive UI rebuilding if axes haven't changed
      // But always ensure ImageJ knows about axis extents (critical for display updates)
      if (!axesChanged) {
         if (perfMon_ != null) {
            perfMon_.sampleTimeInterval("expandDisplayedRange early exit - no change");
         }
         // Still need to ensure ImageJ is informed about axis extents
         if (ijBridge_ != null) {
            ijBridge_.mm2ijEnsureDisplayAxisExtents();
            applyDisplaySettingsIfChannelsAdded();
         }
         return;
      }

      // Axes changed - rebuild scrollbar panel and update UI
      List<String> scrollableAxes = new ArrayList<>();
      Map<String, Integer> scrollableLengths = new HashMap<>();
      for (int i = 0; i < displayedAxes_.size(); ++i) {
         if (displayedAxisLengths_.get(i) > 1) {
            scrollableAxes.add(displayedAxes_.get(i));
            scrollableLengths.put(displayedAxes_.get(i), displayedAxisLengths_.get(i));
         }
      }
      // Reorder scrollable axes to match axis order of data provider
      // Cache ordered axes lookup outside the comparator to avoid O(N²) HashMap creation
      final List<String> orderedAxes = displayController_.getOrderedAxes();
      final Map<String, Integer> axisOrderMap = new HashMap<>(orderedAxes.size());
      for (int i = 0; i < orderedAxes.size(); i++) {
         axisOrderMap.put(orderedAxes.get(i), i);
      }

      scrollableAxes.sort((String o1, String o2) -> {
         if (o1.equals(o2)) {
            return 0;
         }
         if (axisOrderMap.containsKey(o1) && axisOrderMap.containsKey(o2)) {
            return axisOrderMap.get(o1) > axisOrderMap.get(o2) ? 1 : -1;
         }
         return 0; // Ugly, TODO: Report?
      });

      scrollBarPanel_.setAxes(scrollableAxes);
      for (int i = 0; i < scrollableAxes.size(); ++i) {
         final String currentAxis = scrollableAxes.get(i);
         scrollBarPanel_.setAxisLength(currentAxis,
               scrollableLengths.get(currentAxis));
         updateAxisPositionIndicator(currentAxis, -1,
               scrollableLengths.get(currentAxis));
      }

      playbackFpsButton_.setVisible(!scrollableAxes.isEmpty());

      if (ijBridge_ != null) {
         ijBridge_.mm2ijEnsureDisplayAxisExtents();
         applyDisplaySettingsIfChannelsAdded();
      }
   }

   @MustCallOnEDT
   private void applyDisplaySettingsIfChannelsAdded() {
      if (ijBridge_ != null && ijBridge_.getIJNumberOfChannels() > appliedChannelCount_) {
         applyDisplaySettings(displayController_.getDisplaySettings());
      }
   }

   private ScheduledFuture<?> scheduleSkippedImages(ImagesAndStats images) {
      final ImagesAndStats skippedImages_ = images;
      Runnable task = () -> SwingUtilities.invokeLater(() -> {
         displayImages(skippedImages_);
      });
      return skippedImageDisplayExecutor_.schedule(task, 1, TimeUnit.SECONDS);
   }

   @MustCallOnEDT
   void displayImages(ImagesAndStats images) {
      if (scheduledDisplayFuture_ != null && !scheduledDisplayFuture_.isDone()) {
         scheduledDisplayFuture_.cancel(false);
      }
      if (repaintScheduledForNewImages_.get()) {
         scheduledDisplayFuture_ = scheduleSkippedImages(images);
         return;
      }

      repaintScheduledForNewImages_.set(true);

      boolean firstTime = false;
      if (ijBridge_ == null) {
         firstTime = true;
         setupDisplayUI(images);  // creates ijBridge amongst other things
      }

      displayedImages_ = images;
      Coords nominalCoords = images.getRequest().getNominalCoords();

      // A display request may come in ahead of an expand-range request, so
      // make sure to update our range first
      expandDisplayedRangeToInclude(nominalCoords);
      expandDisplayedRangeToInclude(getAllDisplayedCoords());

      updateSliders(images);

      if (firstTime) {
         // We need to set the displaySettings after the ijBridge was created
         // (in the setupDisplayUI function), and after the display range
         // has been expanded to include all Coords in the "images"
         // If we do not do so, only one channel will be shown
         // If we call applyDisplaySettings every time, the Display fps 
         // will never be shown
         applyDisplaySettings(displayController_.getDisplaySettings());
      }

      // info label: The only aspect that can change is pixel size.  To avoid
      // redrawing the info line (which may be expensive), check if pixelsize
      // changed (which can happen for the snap/live window) and only redraw the 
      // info label if it changed.
      Double currentPixelSize = images.getRequest().getImage(0).getMetadata().getPixelSizeUm();
      if (currentPixelSize == null) {
         currentPixelSize = 0.0;
      }
      if (!currentPixelSize.equals(cachedPixelSize_)) {
         infoLabel_.setText(this.getInfoString(images));
         ijBridge_.mm2ijSetMetadata();
         cachedPixelSize_ = currentPixelSize;
      }

      ijBridge_.mm2ijSetDisplayPosition(nominalCoords);
      applyAutostretch(images, displayController_.getDisplaySettings());

      if (mouseLocationOnImage_ != null) {
         updatePixelInformation(); // TODO Can skip if identical images
      }

      imageInfoLabel_.setText(getImageInfoLabel(images));

   }

   void setImageInfoLabel(ImagesAndStats images) {
      imageInfoLabel_.setText(getImageInfoLabel(images));
   }

   void updateSliders(ImagesAndStats images) {
      Coords nominalCoords = images.getRequest().getNominalCoords();
      for (String axis : scrollBarPanel_.getAxes()) {
         int index = 0;
         if (nominalCoords.hasAxis(axis)) {
            index = nominalCoords.getIndex(axis);
         }
         scrollBarPanel_.setAxisPosition(axis, index);
         updateAxisPositionIndicator(axis, index, -1);
      }
   }

   /**
    * Creates the string in the bottom of the viewer showing the time, z-height,
    * channel and position the image shown was taken.
    *
    * @param images Set of images and stats for which to create an info label.
    * @return Info Label.
    */
   private String getImageInfoLabel(ImagesAndStats images) {
      StringBuilder sb = new StringBuilder();
      // feeble and ugly way of getting the correct metadata
      Coords nominalCoords = images.getRequest().getNominalCoords();
      Metadata metadata = null;
      if (nominalCoords.hasC()) {
         for (Image image : images.getRequest().getImages()) {
            if (image.getCoords().getC() == nominalCoords.getC()) {
               metadata = image.getMetadata();
            }
         }
      } else {
         metadata = images.getRequest().getImages().get(0).getMetadata();
      }
      if (metadata == null) {
         return "No Image";
      }
      for (int i = 0; i < displayedAxes_.size(); ++i) {
         if (displayedAxisLengths_.get(i) > 1) {
            switch (displayedAxes_.get(i)) {
               case Coords.P:
                  String positionName = metadata.getPositionName("");
                  sb.append(positionName).append(" ");
                  break;
               case Coords.T:
                  double elapsedTimeMs = metadata.getElapsedTimeMs(-1.0);
                  if (elapsedTimeMs < 0) {
                     sb.append(" t=").append(nominalCoords.getT()).append(" ");
                  } else if (elapsedTimeMs > 3600000) {
                     int hrs = (int) (elapsedTimeMs / 3600000);
                     sb.append(NumberUtils.doubleToDisplayString(hrs, 0))
                           .append(":")
                           .append(NumberUtils.doubleToDisplayString(
                                 (elapsedTimeMs % (hrs * 3600000)) / 60000.0, 0))
                           .append("hr ");
                  } else if (elapsedTimeMs > 60000) {
                     int mins = (int) (elapsedTimeMs / 60000);
                     sb.append(NumberUtils.doubleToDisplayString(mins, 0))
                           .append(":")
                           .append(NumberUtils.doubleToDisplayString(
                                 (elapsedTimeMs % (mins * 60000)) / 1000.0, 0))
                           .append("min ");
                  } else if (elapsedTimeMs > 10000) {
                     sb.append(NumberUtils.doubleToDisplayString(
                           (elapsedTimeMs / 1000), 1)).append("s ");
                  } else {
                     sb.append(elapsedTimeMs).append("ms ");
                  }
                  break;
               case Coords.Z:
                  Double zPositionUm = metadata.getZPositionUm();
                  if (zPositionUm != null) {
                     sb.append(NumberUtils.doubleToDisplayString(zPositionUm, 2))
                           .append("um ");
                  }
                  break;
               case Coords.C:
                  int channelIndex = nominalCoords.getC();
                  sb.append(displayController_
                        .getChannelName(nominalCoords.getC())).append(" ");
                  break;
               default:
                  break;
            }
         }
      }

      return sb.toString();
   }

   @MustCallOnEDT
   public void applyDisplaySettings(DisplaySettings settings) {
      // Note: This applies to color settings, zoom and playback fps
      // Note that this function will be called every time the 
      // uiController_.setDisplaySettings function is called, so make sure that
      // function will not be called from within here, as an infinite loop will
      // ensue.

      if (ijBridge_ == null) {
         return;
      }

      int nChannels = ijBridge_.getIJNumberOfChannels();
      appliedChannelCount_ = nChannels;
      boolean autostretch = settings.isAutostretchEnabled()
            && displayedImages_ != null;

      // NS 2018-02-05: RGB display is quite broken, and it is unclear to me
      // what the intentions are.  For now, at least get images to display, and
      // someone with more interest in RGB can try to fix things.

      boolean isRGB = ijBridge_.isIJRGB();

      if (!isRGB) {
         switch (settings.getColorMode()) {
            case COLOR:
               if (!ijBridge_.isIJColorModeColor()) {
                  ijBridge_.mm2ijSetColorModeColor(settings.getAllChannelColors());
               }
               break;
            case COMPOSITE:
               if (!ijBridge_.isIJColorModeComposite()) {
                  ijBridge_.mm2ijSetColorModeComposite(settings.getAllChannelColors());
               }
               break;
            case GRAYSCALE:
               if (!ijBridge_.isIJColorModeGrayscale()) {
                  ijBridge_.mm2ijSetColorModeGrayscale();
               }
               ijBridge_.mm2ijSetHighlightSaturatedPixels(false);
               break;
            case HIGHLIGHT_LIMITS:
               if (!ijBridge_.isIJColorModeGrayscale()) {
                  ijBridge_.mm2ijSetColorModeGrayscale();
               }
               ijBridge_.mm2ijSetHighlightSaturatedPixels(true);
               break;
            case FIRE:
               ijBridge_.mm2ijSetColorModeLUT(ColorMaps.fireColorMap());
               break;
            case RED_HOT:
               ijBridge_.mm2ijSetColorModeLUT(ColorMaps.redHotColorMap());
               break;
            case INVERTED_GRAYSCALE:
               ijBridge_.mm2ijSetColorModeLUT(ColorMaps.invertedGrayColorMap());
               break;
            case SPECTRUM:
            default:
               ijBridge_.mm2ijSetColorModeGrayscale(); // Fallback
               break;
         }

         for (int i = 0; i < nChannels; ++i) {
            ChannelDisplaySettings channelSettings
                  = settings.getChannelSettings(i);
            // Update RememberedSettings for this channel: the color always, the
            // other channel settings only if this display asks for it.
            // Unnamed channels (no ChNames) would otherwise all share one profile key;
            // use the same fallback name the Inspector shows.
            String channelName = channelSettings.getName();
            if (channelName.isEmpty()) {
               channelName = displayController_.getDataProvider().getSummaryMetadata()
                     .getSafeChannelName(i);
            }
            ChannelDisplaySettings rememberedSettings =
                  RememberedDisplaySettings.loadChannel(studio_,
                        channelSettings.getGroupName(), channelName, null);
            if (!rememberedSettings.getColor().equals(channelSettings.getColor())) {
               // To ensure that we do not respond to the event posted by us
               // (which will result in a continuous loop), remember our event
               // so that it can be ignored in the event handler.
               // This requires that the event bus is synchronous (which it is now),
               // that this code always runs on the same thread (it should
               // always run on the EDT), and that this variable is a static
               // variable shared by all instances if DisplayUIController.
               // In other words, this is a bit of a feeble construction, and it
               // is not so clear the current behavior is desirable.
               channelColorEvent_ = new ChannelColorEvent(
                     channelSettings.getGroupName(),
                     channelName,
                     channelSettings.getColor());
               studio_.events().post(channelColorEvent_);
            }
            if (displayController_.isRememberChannelSettings()) {
               RememberedDisplaySettings.storeChannel(studio_,
                     channelSettings.getGroupName(),
                     channelName,
                     channelSettings);
            } else {
               // Viewers of saved data (and the Snap/Live window, which remembers
               // its settings per camera itself) only share the channel color.
               RememberedDisplaySettings.storeChannelColor(studio_,
                     channelSettings.getGroupName(),
                     channelName,
                     channelSettings.getColor());
            }

            ComponentDisplaySettings componentSettings =
                  channelSettings.getComponentSettings(0);
            // TODO: Remember changes in component display settings?
            ijBridge_.mm2ijSetChannelColor(i, channelSettings.getColor());
            if (!autostretch) {
               ComponentStats cStats = getDisplayedComponentStats(i, 0);
               if (cStats != null && cStats.isFloat()) {
                  applyFloatIntensityScaling(i, componentSettings, cStats, false);
               } else {
                  int max = (int) Math.min(Integer.MAX_VALUE,
                        componentSettings.getScalingMaximum());
                  if (max < 1) {
                     max = 1;
                  }
                  int min = (int) componentSettings.getScalingMinimum();
                  min = Math.min(max - 1, min);
                  ijBridge_.mm2ijSetIntensityScaling(i, min, max, false);
               }
            }
            double gamma = componentSettings.getScalingGamma();
            ijBridge_.mm2ijSetIntensityGamma(i, gamma);
            if (settings.getColorMode() == DisplaySettings.ColorMode.COMPOSITE) {
               ijBridge_.mm2ijSetVisibleChannels(i, channelSettings.isVisible());
            }
         }
         if (autostretch) {
            applyAutostretch(displayedImages_, settings);
         }
      } else {
         // RGB: remember the settings under the channel's RGB key, apart from
         // the grayscale settings of the same channel (see RememberedDisplaySettings).
         // As for grayscale, only displays that ask for it do so: viewers of saved
         // data (and the Snap/Live window, which remembers its settings per camera
         // itself) must not alter the defaults.
         if (displayController_.isRememberChannelSettings()) {
            ChannelDisplaySettings rgbChannelSettings = settings.getChannelSettings(0);
            String rgbChannelName = rgbChannelSettings.getName();
            if (rgbChannelName.isEmpty()) {
               rgbChannelName = displayController_.getDataProvider().getSummaryMetadata()
                     .getSafeChannelName(0);
            }
            RememberedDisplaySettings.storeChannel(studio_,
                  rgbChannelSettings.getGroupName(), rgbChannelName, rgbChannelSettings,
                  true);
         }
         for (int chNr = 0; chNr < nChannels; chNr++) {
            int nComponents = settings.getChannelSettings(0).getNumberOfComponents();
            for (int i = 0; i < nComponents; ++i) {
               ComponentDisplaySettings componentSettings
                     = settings.getChannelSettings(0).getComponentSettings(i);
               boolean defer = i < nComponents - 1;
               ComponentStats cStats = getDisplayedComponentStats(chNr, i);
               if (cStats != null && cStats.isFloat()) {
                  applyFloatIntensityScaling(i, componentSettings, cStats, defer);
               } else {
                  int[] limits = RgbScaling.effectiveLimits(
                        componentSettings.getScalingMinimum(),
                        componentSettings.getScalingMaximum());
                  ijBridge_.mm2ijSetIntensityScaling(i, limits[0], limits[1], defer);
               }
            }
         }
      }

      ijBridge_.mm2ijSetZoom(settings.getZoomRatio());

      displayController_.setPlaybackSpeedFps(settings.getPlaybackFPS());

   }

   /**
    * Pushes the scaling range for one component of a float image to ImageJ.
    *
    * <p>When the settings carry a real float range (pixel values), it is used directly.
    * That range is independent of the current image, so the display no longer rescales
    * itself as one steps through a time lapse.
    *
    * <p>Otherwise we fall back to the legacy interpretation, in which the stored longs are
    * histogram bin indices resolved against the current image's binning. That fallback is
    * inherently image-dependent, and is kept only for settings saved before the float range
    * existed.
    *
    * @param ijIndex ImageJ channel/component index to apply to
    * @param componentSettings settings holding the range
    * @param cStats statistics of the currently displayed image, for the legacy fallback
    * @param defer whether to defer the ImageJ repaint
    */
   @MustCallOnEDT
   private void applyFloatIntensityScaling(int ijIndex,
                                           ComponentDisplaySettings componentSettings,
                                           ComponentStats cStats,
                                           boolean defer) {
      double binWidth = cStats.getBinWidthDouble();
      double fMin;
      double fMax;
      if (componentSettings.hasFloatScaling()) {
         // Already guaranteed non-empty by hasFloatScaling(), and used exactly as stored:
         // widening it by the current image's bin width would make the range the user set
         // depend on which image happens to be on screen.
         fMin = componentSettings.getFloatScalingMinimum();
         fMax = componentSettings.getFloatScalingMaximum();
      } else {
         long storedMin = componentSettings.getScalingMinimum();
         long storedMax = componentSettings.getScalingMaximum();
         int binCount = cStats.getHistogramBinCount();
         double rangeMin = cStats.getHistogramRangeMinDouble();
         long clampedMax = (storedMax == Long.MAX_VALUE) ? binCount
               : Math.min(binCount, storedMax);
         long clampedMin = Math.max(0, Math.min(clampedMax - 1, storedMin));
         fMin = rangeMin + clampedMin * binWidth;
         fMax = rangeMin + clampedMax * binWidth;
         // The bin arithmetic can collapse the range; ImageJ misbehaves when min == max.
         double minSpan = binWidth > 0.0 ? binWidth : Math.ulp(fMin);
         fMax = Math.max(fMin + minSpan, fMax);
      }
      ijBridge_.mm2ijSetFloatIntensityScaling(ijIndex, fMin, fMax, defer);
   }

   @MustCallOnEDT
   private void applyAutostretch(ImagesAndStats images, DisplaySettings settings) {
      if (images == null || !settings.isAutostretchEnabled()) {
         return;
      }

      // TODO "uniform" scaling

      int nChannels = ijBridge_.getIJNumberOfChannels();
      double q = settings.getAutoscaleIgnoredQuantile();
      for (int ch = 0; ch < nChannels; ++ch) {
         int statsIndex = 0;
         for (int i = 0; i < images.getRequest().getNumberOfImages(); ++i) {
            Coords c = images.getRequest().getImage(i).getCoords();
            if (c.hasAxis(Coords.CHANNEL)) {
               if (c.getChannel() == ch) {
                  statsIndex = i;
                  break;
               }
            }
         }

         ImageStats stats;
         try {
            stats = images.getResult().get(statsIndex);
         } catch (IndexOutOfBoundsException e) {
            continue;
         }

         int nComponents = stats.getNumberOfComponents();
         if (nComponents > 1
               && displayController_.isMultiComponentAutostretchManagedExternally()) {
            // The intensity inspector handles RGB autostretch (it honours the
            // selected component and white balance).
            continue;
         }
         boolean ignoreZeros = settings.isAutoscaleIgnoringZeros();
         for (int compo = 0; compo < nComponents; compo++) {
            long min;
            long max;
            if (ignoreZeros) {
               min = 0L;
               max = stats.getComponentStats(compo).getAutoscaleMaxForQuantileIgnoringZeros(q);
            } else {
               long[] minMax = new long[2];
               stats.getComponentStats(compo).getAutoscaleMinMaxForQuantile(q, minMax);
               min = minMax[0];
               max = minMax[1];
            }


            // NS 2019-08-15: We really do need to write the min and max to
            // the DisplaySettings (there already is a work-around in the
            // IntensityInspectorPanelController handleAutostretch function, but
            // the min and max value in the DisplaySettings should be these ones
            // at any point in time, and not only when the Autostretch checkbox
            // is checked.
            // I know that the correct way is to construct a complete new DisplaySettings
            // object with completely new ComnponentDisplaySettings, but it seems
            // more than a little bit excessive to do that on every autostrech update
            // so we take the shortcut here
            //
            // Mark T. 2022-05-19: It is not stated above _why_ it is
            // that the autostretched min/max in the DisplaySettings need to
            // be always up to date. The intended semantics were that the
            // scaling min/max should be considered invalid when autostretch
            // is enabled, so any code that relies on those values is
            // incorrect. However, one could say that thanks to those
            // semantics, "correct" components should not have a problem even
            // if the scaling min/max is mutated, as long as this is only done
            // when autostretch is enabled. So I'm leaving this as is for now.
            // Fortunately, we don't have to worry about autostretch having
            // been switched off before we reach here, since we are only
            // modifying the DisplaySettings instance passed to us, which had
            // autostretch enabled (see, immutability is really nice!).
            // It will still be nice to remove this if we ever can.
            int ijIndex = nComponents > 1 ? compo : ch;
            boolean defer = nComponents > 1 && compo < nComponents - 1;

            ComponentStats cStats = stats.getComponentStats(compo);
            DefaultComponentDisplaySettings dcds = (DefaultComponentDisplaySettings)
                  settings.getChannelSettings(ch).getComponentSettings(compo);
            if (cStats.isFloat()) {
               // Recompute the quantiles in pixel values: the long-valued autoscale above
               // rounds them, which for data spanning less than a unit collapses the range
               // to 0..1 and then widens it past the data. Storing pixel values also means
               // switching autostretch off leaves behind a range that is meaningful on its
               // own rather than a bin index tied to this one image.
               double fMin;
               double fMax;
               if (ignoreZeros) {
                  fMin = 0.0;
                  fMax = cStats.getFloatAutoscaleMaxForQuantileIgnoringZeros(q);
               } else {
                  double[] fMinMax = new double[2];
                  cStats.getFloatAutoscaleMinMaxForQuantile(q, fMinMax);
                  fMin = fMinMax[0];
                  fMax = fMinMax[1];
               }
               dcds.hackFloatScalingMinimum(fMin);
               dcds.hackFloatScalingMaximum(fMax);
               ijBridge_.mm2ijSetFloatIntensityScaling(ijIndex, fMin, fMax, defer);
            } else {
               dcds.hackScalingMinimum(min);
               dcds.hackScalingMaximum(max);
               if (nComponents > 1) {
                  // RGB: same limits as applyDisplaySettings() and the histogram bar
                  int[] limits = RgbScaling.effectiveLimits(min, max);
                  ijBridge_.mm2ijSetIntensityScaling(ijIndex, limits[0], limits[1], defer);
               } else {
                  ijBridge_.mm2ijSetIntensityScaling(ijIndex, (int) min, (int) max, defer);
               }
            }
         }
      }
   }

   private ComponentStats getDisplayedComponentStats(int channel, int component) {
      if (displayedImages_ == null) {
         return null;
      }
      try {
         int statsIndex = 0;
         for (int i = 0; i < displayedImages_.getRequest().getNumberOfImages(); ++i) {
            Coords c = displayedImages_.getRequest().getImage(i).getCoords();
            if (c.hasAxis(Coords.CHANNEL) && c.getChannel() == channel) {
               statsIndex = i;
               break;
            }
         }
         return displayedImages_.getResult().get(statsIndex).getComponentStats(component);
      } catch (IndexOutOfBoundsException e) {
         return null;
      }
   }

   @MustCallOnEDT
   public void overlaysChanged() {
      if (ijBridge_ == null) {
         return;
      }
      ijBridge_.mm2ijRepaint();
   }

   void setPlaybackFpsIndicator(double fps) {
      if (!SwingUtilities.isEventDispatchThread()) {
         SwingUtilities.invokeLater(() -> {
            playbackFpsButton_.setText(String.format("Playback: %.1f fps", fps));
         });
         return;
      }
      playbackFpsButton_.setText(String.format("Playback: %.1f fps", fps));
   }

   void setNewImageIndicator(boolean show) {
      // NS: I am not sure what this means to the user in the snap/live window,
      // and it takes up space, so don't show in preview windows
      if (!SwingUtilities.isEventDispatchThread()) {
         SwingUtilities.invokeLater(() -> {
            newImageIndicator_.setVisible(show && !isPreview_);
         });
         return;
      }
      newImageIndicator_.setVisible(show && !isPreview_);
   }

   private void updateAxisPositionIndicator(final String axis,
                                            final int position, final int length) {
      if (!SwingUtilities.isEventDispatchThread()) {
         SwingUtilities.invokeLater(() -> {
            updateAxisPositionIndicator(axis, position, length);
         });
         return;
      }

      int checkedLength = length;
      if (checkedLength < 0) {
         // Use O(1) HashMap lookup instead of O(N) ArrayList.indexOf()
         Integer axisIndexObj = displayedAxesIndexMap_.get(axis);
         if (axisIndexObj == null) {
            return;
         }
         checkedLength = displayedAxisLengths_.get(axisIndexObj);
      }
      if (checkedLength <= 1) {
         return; // Not displayed
      }
      int checkedPosition = position;
      if (checkedPosition < 0 && scrollBarPanel_ != null) {
         checkedPosition = scrollBarPanel_.getAxisPosition(axis);
      }
      for (Map.Entry<String, PopupButton> e : axisPositionButtons_) {
         if (axis.equals(e.getKey())) {
            int formatLength1 = digitsInLongestAxis_ + 1;
            String formatString = "%" + formatLength1 + "d/%" + formatLength1 + "d";
            e.getValue().setText(String.format(formatString,
                  checkedPosition + 1, checkedLength));
            if (animationController_ != null && !animationController_.isAnimating()) {
               JComponent popup = e.getValue().getPopupComponent();
               if (popup instanceof JSpinner) {
                  JSpinner js = (JSpinner) popup;
                  js.setModel(new SpinnerNumberModel(checkedPosition + 1, 1, checkedLength, 1));
               }
            }
            break;
         }

      }
   }

   @MustCallOnEDT
   public void setVisible(boolean visible) {
      frame_.setVisible(visible);
      // TODO Full screen
   }

   /**
    * Brings the display to the front.
    */
   @MustCallOnEDT
   public void toFront() {
      frame_.toFront();
      // TODO Full screen
      // TODO XXX Tell ImageJ
   }

   @MustCallOnEDT
   boolean isFullScreenMode() {
      return fullScreenFrame_ != null;
   }

   @MustCallOnEDT
   void setFullScreenMode(boolean fullScreen) {
      Window activeWindow = javax.swing.FocusManager.getCurrentManager().getActiveWindow();
      boolean reactivateWindow = false;
      if (fullScreen) {
         if (!isFullScreenMode()) {
            reactivateWindow = !frame_.isActive();
            frame_.setVisible(false);
            fullScreenFrame_ = makeFrame(true);
            fullScreenFrame_.add(contentPanel_);
            contentPanel_.invalidate();
            fullScreenFrame_.validate();
            fullScreenFrame_.setVisible(true);
            fullScreenFrame_.addWindowListener(this);
         }
         fullScreenButton_.setText("Exit Full Screen");
         fullScreenButton_.setIcon(IconLoader.getIcon(
               "/org/micromanager/icons/windowed.png"));
         fullScreenButton_.setToolTipText("Exit full screen mode");
      } else {
         if (isFullScreenMode()) {
            reactivateWindow = !fullScreenFrame_.isActive();
            fullScreenFrame_.removeWindowListener(this);
            fullScreenFrame_.setVisible(false);
            frame_.add(contentPanel_);
            contentPanel_.invalidate();
            frame_.validate();
            frame_.setVisible(true);
            fullScreenFrame_.dispose();
            fullScreenFrame_ = null;
         }
         fullScreenButton_.setText(null);
         fullScreenButton_.setIcon(IconLoader.getIcon(
               "/org/micromanager/icons/fullscreen.png"));
         fullScreenButton_.setToolTipText("View in full screen mode");
      }
      if (reactivateWindow) {
         activeWindow.toFront();
      }
   }


   /**
    * Updates the title of this display window.
    */
   public void updateTitle() {
      if (frame_ != null) {

         runnablePool_.invokeAsLateAsPossibleWithCoalescence(new CoalescentRunnable() {
            @Override
            public Class<?> getCoalescenceClass() {
               return getClass();
            }

            @Override
            public CoalescentRunnable coalesceWith(CoalescentRunnable later) {
               return later;
            }

            @Override
            public void run() {
               if (frame_ != null) { // it could have been disposed in the mean time
                  setTitle(frame_);
               }
            }
         });
      }
   }

   /**
    * Actually sets the title to this Display.
    */
   @MustCallOnEDT
   private void setTitle(JFrame frame) {
      StringBuilder sb = new StringBuilder();
      sb.append(displayController_.getName());
      isPreview_ = isPreview(displayController_.getName());
      if (ijBridge_ != null) {
         sb.append(" (")
               .append(NumberUtils.doubleToDisplayString(ijBridge_.getIJZoom() * 100))
               .append("%)");
      } else {
         sb.append(" (100%)");
      }
      // TODO: add save status, and listen for changes
      frame.setTitle(sb.toString());
   }

   private boolean isPreview(String title) {
      return title.startsWith("Preview");
   }

   public void zoomIn() {
      ijBridge_.mm2ijZoomIn();
   }

   public void zoomOut() {
      ijBridge_.mm2ijZoomOut();
   }

   public void canvasNeedsSwap() {
      canvasBorderPanel_.removeAll();
      canvasBorderPanel_.add(ijBridge_.getIJImageCanvas());
      if (isFullScreenMode()) {
         fullScreenFrame_.validate();
      } else {
         frame_.validate();
      }
   }

   /**
    * Callback for the ImageJ code.  Do not call directly.
    * Used to update the Micro-Manager code of the new zoom factor.
    *
    * @param factor Newly set Zoom factor.
    */
   public void uiDidSetZoom(double factor) {
      updateZoomUIState();
      displayController_.setDisplaySettings(displayController_.getDisplaySettings()
            .copyBuilder()
            .zoomRatio(factor)
            .build());
      updateTitle();
      canvasDidChangeSize();
   }

   public void canvasDidChangeSize() {
      // TODO XXX The following should also execute when we detect that the
      // frame has been moved from one monitor to another

      // We can rely on our sanitized canvas to report the max image size as
      // its max size
      Dimension canvasMaxSize = ijBridge_.getIJImageCanvas().getMaximumSize();
      if (isFullScreenMode()) {
         Insets frameInsets = fullScreenFrame_.getInsets();
         final int MARGIN = 16;
         int newCanvasWidth = Math.min(canvasMaxSize.width,
               fullScreenFrame_.getWidth()
                     - frameInsets.left
                     - frameInsets.right
                     - MARGIN);
         int newCanvasHeight = Math.min(canvasMaxSize.height,
               canvasPanel_.getHeight() - MARGIN);
         ijBridge_.getIJImageCanvas().setPreferredSize(
               new Dimension(newCanvasWidth, newCanvasHeight));
         ijBridge_.getIJImageCanvas().invalidate();
         // Although we don't want to pack, it is essential to call validate
         // here, despite the call to invalidate; otherwise the AWT component
         // (canvas) is sporadically drawn incorrectly
         fullScreenFrame_.validate();
      } else {
         GraphicsConfiguration gConfig = frame_.getGraphicsConfiguration();
         Rectangle screenBounds = Geometry.insettedRectangle(
               gConfig.getBounds(),
               Toolkit.getDefaultToolkit().getScreenInsets(gConfig));

         Insets frameInsets = frame_.getInsets();
         int newCanvasWidth = Math.min(canvasMaxSize.width,
               screenBounds.x + screenBounds.width - frameInsets.left - frameInsets.right
                     - 2 * BORDER_THICKNESS - frame_.getX());
         int newCanvasHeight = Math.min(canvasMaxSize.height,
               screenBounds.y + screenBounds.height - frameInsets.top - frameInsets.bottom
                     - 2 * BORDER_THICKNESS
                     - topControlPanel_.getSize().height
                     - bottomControlPanel_.getSize().height
                     - frame_.getY());
         ijBridge_.getIJImageCanvas().setPreferredSize(
               new Dimension(newCanvasWidth, newCanvasHeight));
         ijBridge_.getIJImageCanvas().invalidate();

         frame_.pack(); // Includes validation

         // NS: I find the autonomous movement of the window highly annoying
         // Uncomment if you disagree and want the window to move all by itself
         // If we extended beyond bottom or right of the screen, move up/left
         /*
         int newFrameX = Math.min(frame_.getX(),
               screenBounds.x + screenBounds.width - frame_.getWidth());
         newFrameX = Math.max(1, newFrameX);
         int newFrameY = Math.min(frame_.getY(),
               screenBounds.y + screenBounds.height - frame_.getHeight());
         newFrameY = Math.max(1, newFrameY);
         frame_.setLocation(newFrameX, newFrameY);
         */
      }

      ijBridge_.mm2ijRepaint();
   }

   private void updateZoomUIState() {
      if (zoomInButton_ == null || zoomOutButton_ == null) {
         return;
      }
      if (ijBridge_ == null) {
         return;
      }
      zoomInButton_.setEnabled(!ijBridge_.isIJZoomedAllTheWayIn());
      zoomOutButton_.setEnabled(!ijBridge_.isIJZoomedAllTheWayOut());
   }

   public void selectionMayHaveChanged(final BoundsRectAndMask selection) {
      if (selection != lastSeenSelection_) {
         if (selection == null || !selection.equals(lastSeenSelection_)) {
            runnablePool_.invokeAsLateAsPossibleWithCoalescence(new CoalescentRunnable() {
               @Override
               public Class<?> getCoalescenceClass() {
                  return getClass();
               }

               @Override
               public CoalescentRunnable coalesceWith(CoalescentRunnable later) {
                  return later;
               }

               @Override
               public void run() {
                  // it is possible the controller was closed in the interim
                  if (displayController_ != null) {
                     displayController_.selectionDidChange(selection);
                  }
               }
            });
         }
      }
      lastSeenSelection_ = selection;
   }

   /**
    * a key was pressed on the display Canvas.  Post as an event.
    * Let the caller know if any of the event handlers consumed the keypress
    *
    * @param e KeyEvent generated by the key press on our canvas
    * @return true if action was taken by one of the handlers, false otherwise
    */
   public boolean keyPressOnImageConsumed(KeyEvent e) {
      DisplayKeyPressEvent displayKeyPressEvent = new DisplayKeyPressEvent(e);
      displayController_.postDisplayEvent(displayKeyPressEvent);
      return displayKeyPressEvent.wasConsumed();
   }


   /**
    * Notify the UI controller that a mouse event occurred on the image canvas.
    *
    * <p>If {@code imageLocation} is null or empty, the indicator is hidden. The
    * {@code imageLocation} parameter can be a rectangle containing more than
    * one pixel, for example if the point comes from a zoomed-out canvas.
    *
    * @param e             MouseEvent that occurred on the Canvas. Use its getId() function
    *                      to discover what kind of Mouse Event happened.
    * @param imageLocation the image coordinates of the pixel for which
    *                      information should be displayed (in image coordinates)
    * @param ijToolId      ID of tool selected in ImageJ tool-bar
    */
   public void mouseEventOnImage(final MouseEvent e, final Rectangle imageLocation,
                                 final int ijToolId) {
      displayController_.postDisplayEvent(new DisplayMouseEvent(
            e, imageLocation, ijToolId));
      switch (e.getID()) {
         case MouseEvent.MOUSE_MOVED:
         case MouseEvent.MOUSE_ENTERED:
         case MouseEvent.MOUSE_EXITED:
            if (imageLocation == null
                  || imageLocation.width == 0 || imageLocation.height == 0) {
               if (mouseLocationOnImage_ == null) {
                  return;
               }
               mouseLocationOnImage_ = null;
               updatePixelInformation();
            } else {
               if (imageLocation.equals(mouseLocationOnImage_)) {
                  return;
               }
               mouseLocationOnImage_ = new Rectangle(imageLocation);
               updatePixelInformation();
            }
            break;
         default:
            break;
      }
   }

   public void mouseWheelMoved(MouseWheelEvent e) {
      displayController_.postDisplayEvent(new DisplayMouseWheelEvent(e));
   }

   private void updatePixelInformation() {
      if (displayedImages_ == null || mouseLocationOnImage_ == null) {
         displayController_.postDisplayEvent(
               DataViewerMousePixelInfoChangedEvent.createUnavailable());
         return;
      }

      List<Image> images = new ArrayList<>(
            displayedImages_.getRequest().getImages());
      if (images.isEmpty()) {
         displayController_.postDisplayEvent(
               DataViewerMousePixelInfoChangedEvent.createUnavailable());
         return;
      }

      // Perhaps we could compute the mean or median pixel info for the rect.
      // But for now we just use the center point.
      final Point center = new Point(
            mouseLocationOnImage_.x + mouseLocationOnImage_.width / 2,
            mouseLocationOnImage_.y + mouseLocationOnImage_.height / 2);

      if (center.y >= images.get(0).getHeight()
            || center.x >= images.get(0).getWidth()) {
         displayController_.postDisplayEvent(
               DataViewerMousePixelInfoChangedEvent.createUnavailable());
         return;
      }

      if (images.get(images.size() - 1).getCoords().hasAxis(Coords.CHANNEL)) {
         try {
            displayController_.postDisplayEvent(
                  DataViewerMousePixelInfoChangedEvent
                        .fromAxesAndImages(center.x, center.y,
                              new String[] {Coords.CHANNEL}, images));
         } catch (IllegalArgumentException iea) {
            StringBuilder coordString = new StringBuilder();
            for (Image img : images) {
               coordString.append(img.getCoords().toString()).append(" ");
            }
            ReportingUtils.logError("Request to display mousePixel Info failed for these images : "
                  + coordString);
            displayController_.postDisplayEvent(
                  DataViewerMousePixelInfoChangedEvent.createUnavailable());
         }
      } else {
         displayController_.postDisplayEvent(
               DataViewerMousePixelInfoChangedEvent.fromImage(
                     center.x, center.y, images.get(0)));
      }
   }

   public void paintOverlays(Graphics2D g, Rectangle destRect,
                             Rectangle2D.Float viewPort) {
      Preconditions.checkState(displayedImages_ != null);

      DisplaySettings displaySettings = displayController_.getDisplaySettings();
      List<Image> images = displayedImages_.getRequest().getImages();
      Coords nominalCoords = displayedImages_.getRequest().getNominalCoords();
      // The eternal problem of missing axes rises its ugly head again
      // This really  should be solved in a systematic way rather than patching
      // all the stuff that breaks!!!
      if (!nominalCoords.hasC()) {
         nominalCoords = nominalCoords.copyBuilder().c(0).build();
      }
      Image primaryImage = null;
      for (Image image : images) {
         if (image.getCoords().getChannel() == nominalCoords.getChannel()) {
            primaryImage = image;
         }
      }
      if (primaryImage != null) {
         List<Overlay> overlays = displayController_.getOverlays();
         for (Overlay overlay : overlays) {
            if (overlay.isVisible()) {
               overlay.paintOverlay(g, destRect, displaySettings,
                       images, primaryImage, viewPort);
            }
         }
      } else {
         studio_.logs().logError("DisplayUIController failed to find a primary image.");
      }
   }

   public void paintDidFinish() {
      if (perfMon_ != null) {
         perfMon_.sampleTimeInterval("Repaint completed");
      }

      // Paints occur both by our requesting a new image to be displayed and
      // for other reasons. To compute the display rate, we want to count only
      // the former case.
      boolean countAsNewDisplayedImage =
            repaintScheduledForNewImages_.compareAndSet(true, false);
      if (countAsNewDisplayedImage) {
         if (perfMon_ != null) {
            perfMon_.sampleTimeInterval("Repaint counted as new display");
         }

         displayIntervalEstimator_.get().sample();
         if (displayController_.isAnimating()) {
            adjustAnimationTickIntervalMs(
                  displayIntervalEstimator_.get().getQuantile(0.5));
         }
         if (perfMon_ != null) {
            perfMon_.sample("Display interval 25th percentile",
                  displayIntervalEstimator_.get().getQuantile(0.25));
            perfMon_.sample("Display interval 50th percentile",
                  displayIntervalEstimator_.get().getQuantile(0.5));
            perfMon_.sample("Display interval 75th percentile",
                  displayIntervalEstimator_.get().getQuantile(0.75));
         }
         showFPS();
      }
   }

   private void adjustAnimationTickIntervalMs(double achievedMedianMs) {
      // Avoid adjusting too frequently
      if (System.nanoTime() - lastAnimationIntervalAdjustmentNs_ < 500000000L) {
         return;
      }

      // The ideal interval normally matches the animation fps, but at low fps
      // we get less jitter by using a shorter tick interval. In that case,
      // the animation controller will skip ticks that don't advance the
      // animation by at least 1 frame.
      double animationFPS = animationController_.getAnimationRateFPS();
      double lowJitterFPS = animationFPS
            * Math.max(1.0, Math.floor(60.0 / animationFPS));
      int idealIntervalMs = Math.max(17, (int) Math.round(1000.0 / lowJitterFPS));

      int targetMs;
      if (achievedMedianMs < 1.1 * 1000.0 / animationFPS) {
         targetMs = idealIntervalMs;
      } else {
         // Aim for a little faster, to allow for adaptive speed-up
         targetMs = (int) Math.max(idealIntervalMs, 0.9 * achievedMedianMs);
      }

      // Limit slew rate (25% per 500 ms)
      int currentSettingMs = animationController_.getTickIntervalMs();
      targetMs = (int) Math.max(0.75 * currentSettingMs,
            Math.min(1.25 * currentSettingMs, targetMs));

      animationController_.setTickIntervalMs(targetMs);
      lastAnimationIntervalAdjustmentNs_ = System.nanoTime();
   }

   /**
    * NS, 20190515:
    * Display fps is confusing to the user.  It is unclear what it means.
    * It also can easily be confused with Playback fps and camera fps,
    * which are more useful messages.
    * I leave the old code below for future use, but no longer call it
    * Showing camera fps instead.  Display fps is set by the user, and the code
    * should make sure that it is correct.
    * It is surprisingly difficult to estimate camera fps correctly with the
    * information we get from the core.  We are using the imageNumber, inserted
    * by the Circular Buffer to count images produced by the camera.  However,
    * when the circular buffer is full, it will reset, so we need to deduce
    * if that event took place, and calculate how many images we missed when that
    * happened.  When the camera runs very fast, and the circular buffer is
    * small, it may happen that the buffer overflows before we ever see an
    * image (or possibly, the first image we see has a higher image number
    * than the one we remembered from the last iteration, which is how we check
    * for overflows), resulting in poor fps estimates.
    * The Core is really much better suited to keep track of camera fps.
    * I'll open a ticket, but until then, this is teh best I can come up with.
    */
   private void showFPS() {
      // Show camera FPS, only in the preview window (otherwise, what does the number mean?)
      if (isPreview_) {
         List<Image> displayedImages = getDisplayedImages();
         if (displayedImages != null && displayedImages.size() > 0) {
            Metadata metadata = displayedImages.get(0).getMetadata();
            Long nr = metadata.getImageNumber();
            if (nr == null) {
               cameraFpsLabel_.setText(" ");
               return;
            }
            // The elapsedTime metadata can be inserted by the Circular buffer
            // or by the Device Adapter.  When the Circular buffer resets, (i.e.
            // after an overflow), the Circular Buffer will reset the imageNumber
            // and elapsedTimeMs to 0, however, the Device Adapter can do whatever
            // it wants.  Currently, the DemoCamera only inserts the elapsedTimeMs
            // and will report the elapsedTime from the beginning of live mode,
            // not the beginning of this Circular buffer, whereas the image number
            // (inserted by the Circular Buffer) is the image number in this buffer.
            // All of this is a bit crazy and needs refactoring, but deal with
            // it using ugly heuristics for now
            // Also note that changing the exposure time while live mode is
            // running will result in wrong estimates of camera fps
            // This really needs a better approach...
            if (nrLiveFramesReceived_ == 0) {
               durationMs_ = -metadata.getElapsedTimeMs(-1.0);
            }
            double elapsedMs = metadata.getElapsedTimeMs(-1.0);

            if (nr < lastImageNumber_) {
               // circular buffer must have overflown and was reset
               // calculate missing images from buffer size and numbers we have
               long missingImages = studio_.core().getBufferTotalCapacity()
                     - lastImageNumber_ + nr;
               nrLiveFramesReceived_ += missingImages;
               // reset also reset elapsedTimeMs_. Estimate real elapsedTime
               if (elapsedMs < lastElapsedTimeMs_ && fps_ > 0.0) {
                  durationMs_ += missingImages * (1000.0 / fps_);
               }
            } else {
               nrLiveFramesReceived_ += nr - lastImageNumber_;
               durationMs_ += elapsedMs - lastElapsedTimeMs_;
            }
            lastImageNumber_ = nr;
            lastElapsedTimeMs_ = elapsedMs;
            if (durationMs_ > 0.0) {
               fps_ = ((nrLiveFramesReceived_ - 1) * 1000.0) / durationMs_;
               if (fps_ < 2.0) {
                  cameraFpsLabel_.setText(String.format(
                        "Camera: %.3g fps", fps_));
               } else {
                  cameraFpsLabel_.setText(String.format(
                        "Camera: %d fps", (int) fps_));
               }
            }

         }
      }
      /*
      long nowNs = System.nanoTime();
      if (nowNs - fpsDisplayedTimeNs_ < 1000000 * FPS_DISPLAY_UPDATE_INTERVAL_MS) {
         if (perfMon_ != null) {
            perfMon_.sampleTimeInterval("FPS indicator update skipped");
         }
         return;
      }
      fpsDisplayedTimeNs_ = nowNs;

      double medianIntervalMs =
            displayIntervalEstimator_.get().getQuantile(0.5);
      if (medianIntervalMs <= 1e-3) {
         return; // Not computed yet.
      }
      if (medianIntervalMs > 0.99 * FPS_DISPLAY_DURATION_MS) {
         return;
      }

      double displayFPS = 1000.0 / medianIntervalMs;
      // We call it "Hz", rather than "fps", since this rate is a refresh rate
      // rather than the rate of different images appearing.
      fpsLabel_.setText(String.format("Display: %.2g Hz", displayFPS));
      if (perfMon_ != null) {
         perfMon_.sampleTimeInterval("FPS indicator updated");
      }
      
      scheduledExecutor_.schedule(new Runnable() {
         @Override
         public void run() {
            SwingUtilities.invokeLater(new Runnable() {
               @Override
               public void run() {
                  long nowNs = System.nanoTime();
                  if (nowNs - fpsDisplayedTimeNs_ < 1000000 * FPS_DISPLAY_DURATION_MS) {
                     return;
                  }
                  fpsLabel_.setText(" ");
                  if (perfMon_ != null) {
                     perfMon_.sampleTimeInterval("FPS indicator dismissed");
                  }
               }
            });
         }
      }, FPS_DISPLAY_DURATION_MS, TimeUnit.MILLISECONDS);
      */
   }

   public double getDisplayIntervalQuantile(double q) {
      return displayIntervalEstimator_.get().getQuantile(q);
   }

   public void resetDisplayIntervalEstimate() {
      displayIntervalEstimator_.set(TimeIntervalRunningQuantile.create(
            DISPLAY_INTERVAL_SMOOTH_N_SAMPLES));
   }


   //
   // Interface exposed for use by ImageJBridge and its associated objects,
   // presenting what ImageJ should think the current state of the display is.
   //

   public DisplayController getDisplayController() {
      return displayController_;
   }

   public boolean isAxisDisplayed(String axis) {
      return displayedAxesIndexMap_.containsKey(axis);
   }

   public int getDisplayedAxisLength(String axis) {
      Integer axisIndexObj = displayedAxesIndexMap_.get(axis);
      if (axisIndexObj == null) {
         return 0;
      }
      return displayedAxisLengths_.get(axisIndexObj);
   }

   public List<Coords> getAllDisplayedCoords() {
      if (displayedImages_ == null) {
         return Collections.emptyList();
      }

      List<Coords> ret = new ArrayList<>();
      for (Image image : displayedImages_.getRequest().getImages()) {
         ret.add(image.getCoords());
      }
      return ret;
   }

   /**
    * Return the coords of selected channel among the displayed images.
    *
    * @return coords of the selected channel
    */
   public Coords getMMPrincipalDisplayedCoords() {
      if (displayedImages_ == null) {
         return null;
      }
      return displayedImages_.getRequest().getNominalCoords();
   }

   public int getImageWidth() {
      try {
         return displayController_.getDataProvider().getAnyImage().getWidth();
      } catch (IOException e) {
         return 0;
      }
   }

   public int getImageHeight() {
      try {
         return displayController_.getDataProvider().getAnyImage().getHeight();
      } catch (IOException e) {
         return 0;
      }
   }

   /**
    * TODO: Formalize these Strings.
    *
    * @return Human readable String explaining the pixel Type
    */

   public String getPixelType() {
      int bytesPerPixel;
      int numComponents;
      try {
         bytesPerPixel = displayController_.getDataProvider().getAnyImage().getBytesPerPixel();
         numComponents = displayController_.getDataProvider().getAnyImage().getNumComponents();
      } catch (IOException e) {
         studio_.logs().logError(e);
         return "Unknown pixelType";
      }

      if (numComponents == 1) {
         switch (bytesPerPixel) {
            case 1:
               return "8-bit";
            case 2:
               return "16-bit";
            case 4:
               return "32-bit";
            default:
               break;
         }
      } else if (numComponents == 3) {
         switch (bytesPerPixel) {
            case 4:
               return "RGB32";
            case 8:
               return "RGB64;";
            default:
               break;
         }
      }
      return "Unknown pixelType";
   }

   /**
    * Generates the info string in the top right of the viewer.
    * showing:
    * - x-y size in microns
    * - x-y size in pixels
    * - pixelType
    * - Size in k/MB
    *
    * <p>This function is only called when the viewer is created or when the pixel
    * size changes
    *
    * @param images Images from which to generate info string
    * @return info string in top right of the viewer.
    */
   public String getInfoString(ImagesAndStats images) {
      StringBuilder infoStringB = new StringBuilder();
      Double pixelSize;
      long nrBytes;
      try {
         if (displayController_.getDataProvider().getAnyImage() == null) {
            return "No image yet";
         }
         // TODO: is 0 always the right choice?
         pixelSize = images.getRequest().getImage(0).getMetadata().getPixelSizeUm();
         nrBytes = getImageWidth() * getImageHeight()
               * images.getRequest().getImage(0).getBytesPerPixel()
               * images.getRequest().getImage(0).getNumComponents();

      } catch (IOException io) {
         return "Failed to find image";
      }

      if (pixelSize != null && pixelSize != 0.0) {
         double widthUm = getImageWidth() * pixelSize;
         double heightUm = getImageHeight() * pixelSize;
         infoStringB.append(NumberUtils.doubleToDisplayString(widthUm)).append("x")
               .append(NumberUtils.doubleToDisplayString(heightUm))
               .append("\u00B5").append("m  "); // Micro-Meter, i.e. micron
      }

      infoStringB.append(getImageWidth()).append("x").append(getImageHeight());
      infoStringB.append("px  ");

      infoStringB.append(this.getPixelType()).append(" ");

      if (nrBytes / 1000 < 1000) {
         infoStringB.append((int) nrBytes / 1024).append("KB");
      } else {
         infoStringB.append((int) nrBytes / 1048576).append("MB");
      }

      return infoStringB.toString();
   }

   public List<Image> getDisplayedImages() {
      if (displayedImages_ == null) {
         return Collections.emptyList();
      }
      return displayedImages_.getRequest().getImages();
   }


   //
   // User input handlers
   //

   private void handleAxisAnimateButton(ActionEvent event) {
      List<String> animatedAxes = new ArrayList<>();
      for (Map.Entry<String, JToggleButton> e : axisAnimationButtons_) {
         if (e.getValue().isSelected()) {
            animatedAxes.add(e.getKey());
         }
      }
      displayController_.setPlaybackAnimationAxes(
            animatedAxes.toArray(new String[] {}));
   }

   private void handleAxisSpinner(String axis, JSpinner spinner, ChangeEvent event) {
      int newPosition = (Integer) spinner.getValue() - 1;
      displayController_.setDisplayPosition(
            displayController_.getDisplayPosition().copyBuilder()
                  .index(axis, newPosition).build()
      );
   }

   private void handlePlaybackFpsSpinner(ChangeEvent event) {
      double fps = (Double) playbackFpsSpinner_.getValue();
      displayController_.setDisplaySettings(displayController_
            .getDisplaySettings().copyBuilder().playbackFPS(fps).build());
   }

   private void handleLockButton(String axis, ActionEvent event) {
      JButton button = (JButton) event.getSource();
      // TODO This is a string-based prototype; also we need to correctly init
      // the button icon
      if (button.getIcon() == UNLOCKED_ICON) {
         displayController_.setAxisAnimationLock(axis, "F");
         button.setIcon(BLACK_LOCKED_ICON);
      } else if (button.getIcon() == BLACK_LOCKED_ICON) {
         displayController_.setAxisAnimationLock(axis, "S");
         button.setIcon(RED_LOCKED_ICON);
      } else {
         displayController_.setAxisAnimationLock(axis, "U");
         button.setIcon(UNLOCKED_ICON);
      }
   }

   //
   // WindowListener for the standard and full-screen frames
   //

   @Override
   public void windowActivated(WindowEvent e) {
      displayController_.frameDidBecomeActive();
      if (ijBridge_ != null) {
         ijBridge_.mm2ijWindowActivated();
      }
   }

   @Override
   public void windowDeactivated(WindowEvent e) {
   }

   @Override
   public void windowOpened(WindowEvent e) {
   }

   @Override
   public void windowClosing(WindowEvent e) {
      if (e.getWindow() == frame_) {
         displayController_.requestToClose();
      } else if (e.getWindow() == fullScreenFrame_) {
         setFullScreenMode(false);
      }
   }

   @Override
   public void windowClosed(WindowEvent e) {
      scheduledExecutor_.shutdownNow();
   }

   @Override
   public void windowIconified(WindowEvent e) {
   }

   @Override
   public void windowDeiconified(WindowEvent e) {
   }


   //
   // NDScrollBarPanel.Listener implementation
   //

   @Override
   public void scrollBarPanelHeightWillChange(MDScrollBarPanel panel,
                                              int currentHeight) {
      panel.setVisible(false);
   }

   @Override
   public void scrollBarPanelHeightDidChange(MDScrollBarPanel panel,
                                             int oldHeight, int newHeight) {
      if (isFullScreenMode()) {
         // Canvas height will auto-adjust
         panel.setVisible(true);
         fullScreenFrame_.validate();
      } else {
         bottomControlPanel_.setMinimumSize(
               new Dimension(bottomControlPanel_.getMinimumSize().width,
                     bottomControlPanel_.getMinimumSize().height + newHeight - oldHeight));
         // Adjust window height
         frame_.setSize(frame_.getWidth(),
               frame_.getHeight() - oldHeight + newHeight);
         frame_.setMinimumSize(new Dimension(frame_.getMinimumSize().width,
               frame_.getMinimumSize().height + newHeight - oldHeight));
         panel.setVisible(true);
         frame_.validate();
         // TODO Move frame up if bottom beyond screen bottom (which means we
         // also need to shrink window if too tall for screen)
      }
   }

   @Override
   public void scrollBarPanelDidChangePositionInUI(MDScrollBarPanel panel) {
      // TODO We might want to leave out animated axes when setting the display
      // position based on user input. Also consider disabling scroll bars that
      // are being animated.
      Coords.CoordsBuilder builder = new DefaultCoords.Builder();
      for (String axis : panel.getAxes()) {
         builder.index(axis, panel.getAxisPosition(axis));
      }
      Coords position = builder.build();
      animationController_.forceDataPosition(position);
   }

   @Subscribe
   public void onEvent(DataViewerMousePixelInfoChangedEvent e) {
      if (pixelInfoLabel_ == null) {
         return;
      }
      if (!e.isInfoAvailable()) {
         pixelInfoLabel_.setText(" ");
         return;
      }

      List<String> chStrings = new ArrayList<>();
      List<Coords> coords = e.getAllCoordsSorted();
      if (coords.isEmpty()) {
         chStrings.add("NA"); // Shouldn't normally happen
      } else if (coords.size() == 1) {
         chStrings.add(e.getComponentValuesStringForCoords(coords.get(0)));
      } else {
         int lastChannel = 0;
         for (Coords c : coords) {
            if (c.getChannel() > lastChannel) {
               while (c.getChannel() > lastChannel) {
                  chStrings.add("-");
                  lastChannel++;
               }
            } else {
               lastChannel++;
            }
            chStrings.add(e.getComponentValuesStringForCoords(c));
         }
      }

      String valuesString;
      if (chStrings.size() == 1) {
         valuesString = chStrings.get(0);
      } else {
         valuesString = "[" + Joiner.on(", ").join(chStrings) + "]";
      }

      pixelInfoLabel_.setText(String.format("%s = %s",
            e.getXYString(), valuesString));
      if (pixelInfoLabel_.getSize().width > pixelInfoLabel_.getMinimumSize().width) {
         pixelInfoLabel_.setMinimumSize(new Dimension(
               pixelInfoLabel_.getSize().width, 10));
      }
   }

   @Subscribe
   public void onLiveModeEvent(LiveModeEvent liveModeEvent) {
      // Used to reset counters for camera fps measurements
      if (liveModeEvent.isOn()) {
         nrLiveFramesReceived_ = 0;
         lastImageNumber_ = 0;
         durationMs_ = 0.0;
         lastElapsedTimeMs_ = 0.0;
         fps_ = 0.0;
      }
   }

   /**
    * This event changes the color of a channel in the display.
    * The event currently only comes from the MDA window.  I do not
    * think that it is great UI to change the channel color of an
    * existing display when the channel color in the MDA is changed.
    * Leaving this code commented out for now.
    *
    * @param channelColorEvent Event indicating channel and new color
    */
   @Subscribe
   public void onChannelColorEvent(ChannelColorEvent channelColorEvent) {
      /*
      // make sure we do not respond to the event we generated ourselves
      if (!channelColorEvent.equals(channelColorEvent_)) {
         if (channelColorEvent.getColor() != null) {
            DisplaySettings oldDisplaySettings;
            DisplaySettings newDisplaySettings;
            do {
               oldDisplaySettings = displayController_.getDisplaySettings();
               int index = 0;
               boolean found = false;
               while (!found && index < oldDisplaySettings.getNumberOfChannels()) {
                  ChannelDisplaySettings channelSettings =
                        oldDisplaySettings.getChannelSettings(index);
                  if (channelSettings.getGroupName().equals(channelColorEvent.getChannelGroup())
                        && channelSettings.getName().equals(channelColorEvent.getChannel())) {
                     found = true;
                  } else {
                     index++;
                  }
               }
               if (!found) {
                  return;
               }
               ChannelDisplaySettings channelSettings
                     = oldDisplaySettings.getChannelSettings(index);
               newDisplaySettings = oldDisplaySettings
                     .copyBuilderWithChannelSettings(index,
                           channelSettings.copyBuilder().color(
                                 channelColorEvent.getColor()).build())
                     .build();
            } while (!displayController_.compareAndSetDisplaySettings(
                  oldDisplaySettings, newDisplaySettings));
         }
      }
      */
   }
}