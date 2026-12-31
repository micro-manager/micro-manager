package org.micromanager.qpi;

import com.google.common.eventbus.Subscribe;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ExecutionException;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JSeparator;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ProgressMonitor;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.WindowConstants;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import net.miginfocom.swing.MigLayout;
import org.micromanager.PropertyMap;
import org.micromanager.Studio;
import org.micromanager.cuda.CudaFftLibrary;
import org.micromanager.data.Coords;
import org.micromanager.data.DataProvider;
import org.micromanager.data.Image;
import org.micromanager.data.Processor;
import org.micromanager.data.ProcessorConfigurator;
import org.micromanager.data.ProcessorContext;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.display.DataViewer;
import org.micromanager.display.DisplayWindow;
import org.micromanager.display.internal.event.DataViewerAddedEvent;
import org.micromanager.display.internal.event.DataViewerWillCloseEvent;
import org.micromanager.internal.utils.FileDialogs;
import org.micromanager.internal.utils.GUIUtils;
import org.micromanager.internal.utils.NumberUtils;
import org.micromanager.internal.utils.WindowPositioning;
import org.micromanager.pluginutilities.PluginUtilities;
import org.micromanager.propertymap.MutablePropertyMapView;

/**
 * Settings dialog of the QPI processor.
 */
class QPIConfigurator implements ProcessorConfigurator {
   private static final String ALL_CHANNELS = "(all channels)";
   /** Shown in the in-focus slice field instead of 0. */
   private static final String MIDDLE = "middle";
   /** Order in which existing data is processed: z runs fastest. */
   private static final String[] STACK_ORDER = {
      Coords.STAGE_POSITION, Coords.TIME_POINT, Coords.CHANNEL, Coords.Z_SLICE,
   };
   private static final String[] DOUBLE_KEYS = {
      QPIPlugin.WAVELENGTH_NM, QPIPlugin.NA_OBJECTIVE, QPIPlugin.NA_CONDENSER,
      QPIPlugin.REFRACTIVE_INDEX, QPIPlugin.IN_FOCUS_SLICE, QPIPlugin.REGULARIZATION,
      QPIPlugin.APODIZATION_ROLLOFF, QPIPlugin.Z_PADDING,
   };
   private static final String[] STRING_KEYS = {
      QPIPlugin.CHANNEL, QPIPlugin.OUTPUT_OPTION, QPIPlugin.OUTPUT_PATH, QPIPlugin.MODE,
      QPIPlugin.CUDA_DEVICE,
   };
   private static final String[] BOOLEAN_KEYS = {
      QPIPlugin.INVERT_PHASE_CONTRAST, QPIPlugin.SHOW, QPIPlugin.USE_CUDA,
   };

   private final Studio studio_;
   private final MutablePropertyMapView settings_;
   private JDialog dialog_;

   private static final String HELP_URL = "https://micro-manager.org/QPI";
   private static final String CUFFT_HINT =
         "Phase can be reconstructed on this GPU right away.  It will be faster still\n"
         + "(typically 10 to 35%, more for unusual image sizes) with NVIDIA's FFT library\n"
         + "cuFFT.  cuFFT does not come with the NVIDIA driver: it is part of the free\n"
         + "NVIDIA CUDA Toolkit.  To install it:\n"
         + "\n"
         + "1. Type nvidia-smi in a Command Prompt.  The \"CUDA Version\" in the top line\n"
         + "    is the newest toolkit version that the NVIDIA driver of this computer\n"
         + "    supports (update the driver if it is lower than 11).\n"
         + "2. Download the CUDA Toolkit, version 11, 12 or 13, but not newer than the\n"
         + "    version of step 1, from\n"
         + "        https://developer.nvidia.com/cuda-downloads\n"
         + "    (older versions: https://developer.nvidia.com/cuda-toolkit-archive).\n"
         + "3. Run the installer.  The Express installation is fine; in a Custom\n"
         + "    installation, the CUDA runtime libraries are the part that is needed.\n"
         + "4. Restart Micro-Manager.\n"
         + "\n"
         + "The plugin finds cuFFT through the environment variable CUDA_PATH, which the\n"
         + "installer sets (on Linux: CUDA_HOME, CUDA_PATH or LD_LIBRARY_PATH).  To check,\n"
         + "look in the Core Log after a reconstruction for a line like\n"
         + "        QPI: using CUDA on 0: NVIDIA RTX A4000, cuFFT (cufft64_11)\n"
         + "Without cuFFT, that line ends in \"built-in FFT\".\n"
         + "\n"
         + "This message is shown only once.";
   private JLabel nyquistLabel_;
   /** Open data sets that can be processed, by the name of their window. */
   private JComboBox<String> input_;
   private boolean registeredForDisplayEvents_ = false;

   private static QPIConfigurator shared_;

   /**
    * Returns the one settings dialog of the plugin, which is shared by the
    * processing pipeline (Plugins &gt; On-The-Fly Image Processing) and the menu
    * entry (Plugins &gt; Analysis), creating it when needed.
    *
    * @param settings settings remembered by the pipeline; may be empty
    */
   static synchronized QPIConfigurator shared(PropertyMap settings, Studio studio) {
      if (shared_ == null) {
         shared_ = new QPIConfigurator(studio);
      }
      // An open dialog shows what is stored; do not change that behind its back.
      if (shared_.dialog_ == null || !shared_.dialog_.isDisplayable()) {
         shared_.applyPipelineSettings(settings);
      }
      return shared_;
   }

   /** Whether the dialog is on screen. */
   boolean isShowing() {
      return dialog_ != null && dialog_.isDisplayable() && dialog_.isVisible();
   }

   private QPIConfigurator(Studio studio) {
      studio_ = studio;
      settings_ = studio_.profile().getSettings(this.getClass());

      // Defaults for anything never set.
      putDefault(QPIPlugin.WAVELENGTH_NM, QPIPlugin.DEFAULT_WAVELENGTH_NM);
      putDefault(QPIPlugin.NA_OBJECTIVE, QPIPlugin.DEFAULT_NA_OBJECTIVE);
      putDefault(QPIPlugin.NA_CONDENSER, QPIPlugin.DEFAULT_NA_CONDENSER);
      putDefault(QPIPlugin.REFRACTIVE_INDEX, QPIPlugin.DEFAULT_REFRACTIVE_INDEX);
      putDefault(QPIPlugin.IN_FOCUS_SLICE, 0.0);
      putDefault(QPIPlugin.Z_PADDING, 0.0);
      if (!settings_.containsKey(QPIPlugin.MODE)) {
         settings_.putString(QPIPlugin.MODE, QPIPlugin.MODE_2D);
      }
      putDefault(QPIPlugin.REGULARIZATION, QPIPlugin.DEFAULT_REGULARIZATION);
      putDefault(QPIPlugin.APODIZATION_ROLLOFF, 0.0);
      if (!settings_.containsKey(QPIPlugin.CHANNEL)) {
         settings_.putString(QPIPlugin.CHANNEL, "");
      }
      if (!settings_.containsKey(QPIPlugin.OUTPUT_OPTION)) {
         settings_.putString(QPIPlugin.OUTPUT_OPTION, QPIPlugin.OPTION_RAM);
      }
      if (!settings_.containsKey(QPIPlugin.OUTPUT_PATH)) {
         settings_.putString(QPIPlugin.OUTPUT_PATH, "");
      }
      if (!settings_.containsKey(QPIPlugin.INVERT_PHASE_CONTRAST)) {
         settings_.putBoolean(QPIPlugin.INVERT_PHASE_CONTRAST, false);
      }
      if (!settings_.containsKey(QPIPlugin.SHOW)) {
         settings_.putBoolean(QPIPlugin.SHOW, true);
      }
      if (!settings_.containsKey(QPIPlugin.USE_CUDA)) {
         settings_.putBoolean(QPIPlugin.USE_CUDA, false);
      }
   }

   /** Takes over whatever the pipeline remembered. */
   private void applyPipelineSettings(PropertyMap settings) {
      for (String key : DOUBLE_KEYS) {
         if (settings.containsKey(key)) {
            settings_.putDouble(key, settings.getDouble(key, 0.0));
         }
      }
      for (String key : STRING_KEYS) {
         if (settings.containsKey(key)) {
            settings_.putString(key, settings.getString(key, ""));
         }
      }
      for (String key : BOOLEAN_KEYS) {
         if (settings.containsKey(key)) {
            settings_.putBoolean(key, settings.getBoolean(key, false));
         }
      }
   }

   private void putDefault(String key, double value) {
      if (!settings_.containsKey(key)) {
         settings_.putDouble(key, value);
      }
   }

   /**
    * Text field tied to a numeric setting.  The setting follows the field
    * whenever its content is a valid number.
    */
   private JTextField numberField(final String key, String tooltip) {
      final boolean isSlice = QPIPlugin.IN_FOCUS_SLICE.equals(key);
      final double initial = settings_.getDouble(key, 0.0);
      final JTextField field = new JTextField(
            isSlice && initial == 0.0 ? MIDDLE : formatNumber(initial), 8);
      field.setToolTipText(tooltip);
      field.getDocument().addDocumentListener(new DocumentListener() {
         private void update() {
            if (isSlice && MIDDLE.equalsIgnoreCase(field.getText().trim())) {
               settings_.putDouble(key, 0.0);
               return;
            }
            try {
               settings_.putDouble(key, NumberUtils.displayStringToDouble(field.getText()));
               updateNyquistLabel();
            } catch (ParseException | NumberFormatException e) {
               // Incomplete input; keep the previous value.
            }
         }

         @Override
         public void insertUpdate(DocumentEvent e) {
            update();
         }

         @Override
         public void removeUpdate(DocumentEvent e) {
            update();
         }

         @Override
         public void changedUpdate(DocumentEvent e) {
            update();
         }
      });
      return field;
   }

   /** Full precision, unlike NumberUtils.doubleToDisplayString: 0.001 must survive. */
   private static String formatNumber(double value) {
      if (value == Math.rint(value) && Math.abs(value) < 1e9) {
         return Long.toString((long) value);
      }
      return Double.toString(value);
   }

   private void updateNyquistLabel() {
      if (nyquistLabel_ == null) {
         return;
      }
      final double wavelengthUm = settings_.getDouble(QPIPlugin.WAVELENGTH_NM, 0.0) / 1000.0;
      final double naObjective = settings_.getDouble(QPIPlugin.NA_OBJECTIVE, 0.0);
      final double naCondenser = settings_.getDouble(QPIPlugin.NA_CONDENSER, 0.0);
      final double n = settings_.getDouble(QPIPlugin.REFRACTIVE_INDEX, 0.0);
      if (wavelengthUm > 0.0 && naObjective > 0.0 && naObjective <= n && naCondenser >= 0.0) {
         nyquistLabel_.setText(String.format(
               "<html>Recommended z step: about %.2f um (0.5x to 1.5x)."
                     + "<br>Pixel size for full resolution: %.3f um or smaller.</html>",
               PhaseTransferFunction2D.axialNyquist(wavelengthUm, naObjective, n),
               PhaseTransferFunction2D.transverseNyquist(wavelengthUm, naCondenser,
                     naObjective)));
      } else {
         nyquistLabel_.setText("<html>Objective NA must be positive and no larger"
               + "<br>than the refractive index.</html>");
      }
   }

   @Override
   public void showGUI() {
      if (dialog_ != null && dialog_.isDisplayable()) {
         dialog_.toFront();
         return;
      }
      JPanel panel = new JPanel(new MigLayout("fillx, wrap 3", "[][grow][]"));

      panel.add(new JLabel("<html><b>Microscope</b></html>"), "span 3");
      panel.add(new JLabel("Wavelength (nm):"));
      panel.add(numberField(QPIPlugin.WAVELENGTH_NM,
            "Center wavelength of the illumination; use a narrow bandpass filter"),
            "wrap");
      panel.add(new JLabel("Objective NA:"));
      panel.add(numberField(QPIPlugin.NA_OBJECTIVE, "Numerical aperture of the objective"),
            "wrap");
      panel.add(new JLabel("Condenser NA:"));
      panel.add(numberField(QPIPlugin.NA_CONDENSER,
            "Numerical aperture of the condenser as set; about 2/3 of the objective NA"
                  + " works well"), "wrap");
      panel.add(new JLabel("Immersion index:"));
      panel.add(numberField(QPIPlugin.REFRACTIVE_INDEX,
            "Refractive index of the immersion medium: 1.0 air, 1.33 water, 1.515 oil"),
            "wrap");
      nyquistLabel_ = new JLabel();
      panel.add(nyquistLabel_, "span 3");

      panel.add(new JSeparator(), "span 3, growx");
      panel.add(new JLabel("<html><b>Reconstruction</b></html>"), "span 3");
      panel.add(new JLabel("Mode:"));
      final String mode2D = "2D: one phase image per z-stack";
      final String mode3D = "3D: phase volume";
      final JComboBox<String> modeCombo = new JComboBox<>(new String[] {mode2D, mode3D});
      modeCombo.setSelectedItem(QPIPlugin.MODE_3D.equals(
            settings_.getString(QPIPlugin.MODE, QPIPlugin.MODE_2D)) ? mode3D : mode2D);
      modeCombo.setToolTipText("<html>2D when the whole sample goes in and out of focus"
            + " together (thin sample);<br>3D when different parts come into focus at"
            + " different z. 3D needs the whole<br>sample in the stack, a z step at or"
            + " below the recommended one, and much more<br>memory and time."
            + " 2D phase is in radians, 3D phase in cycles per voxel.</html>");
      panel.add(modeCombo, "span 2, growx");
      final JLabel inFocusSliceLabel = new JLabel("In-focus slice:");
      panel.add(inFocusSliceLabel);
      final JTextField inFocusSliceField = numberField(QPIPlugin.IN_FOCUS_SLICE,
            "Slice of the z-stack that is in focus, numbered as in the image window"
                  + " (the first slice is 1), or \"" + MIDDLE + "\" for the middle slice");
      panel.add(inFocusSliceField, "wrap");
      final JButton findFocusButton = new JButton("Find In-Focus Slice");
      findFocusButton.setToolTipText("Finds the in-focus slice of the z-stack shown in the"
            + " active image window, using the microscope settings above");
      findFocusButton.addActionListener(e -> findInFocusSlice(findFocusButton,
            inFocusSliceField));
      panel.add(findFocusButton, "skip 1, span 2");
      final JLabel zPaddingLabel = new JLabel("Z padding (slices):");
      panel.add(zPaddingLabel);
      final JTextField zPaddingField = numberField(QPIPlugin.Z_PADDING,
            "Slices added to both ends of the stack before reconstruction. Increase,"
                  + " for example to 5 or 10, when top and bottom slices look alike");
      panel.add(zPaddingField, "wrap");
      // The in-focus slice belongs to the 2D model, the padding to the 3D model.
      final Runnable enableModeControls = () -> {
         final boolean threeD = mode3D.equals(modeCombo.getSelectedItem());
         inFocusSliceLabel.setEnabled(!threeD);
         inFocusSliceField.setEnabled(!threeD);
         findFocusButton.setEnabled(!threeD);
         zPaddingLabel.setEnabled(threeD);
         zPaddingField.setEnabled(threeD);
      };
      modeCombo.addActionListener(e -> {
         settings_.putString(QPIPlugin.MODE, mode3D.equals(modeCombo.getSelectedItem())
               ? QPIPlugin.MODE_3D : QPIPlugin.MODE_2D);
         enableModeControls.run();
      });
      enableModeControls.run();
      panel.add(new JLabel("Regularization:"));
      panel.add(numberField(QPIPlugin.REGULARIZATION,
            "Increase when the result is grainy, decrease when it is too smooth."
                  + " Usually within a factor of ten of 0.001"), "wrap");
      panel.add(new JLabel("Apodization roll-off:"));
      panel.add(numberField(QPIPlugin.APODIZATION_ROLLOFF,
            "0 to 1. Try 0.25 when the result shows a checkerboard at the pixel scale"),
            "wrap");
      final JCheckBox invertBox = new JCheckBox("Invert phase contrast",
            settings_.getBoolean(QPIPlugin.INVERT_PHASE_CONTRAST, false));
      invertBox.setToolTipText("Switch when dense structures appear darker than background");
      invertBox.addActionListener(e -> settings_.putBoolean(
            QPIPlugin.INVERT_PHASE_CONTRAST, invertBox.isSelected()));
      panel.add(invertBox, "span 3");

      panel.add(new JLabel("Channel:"));
      final JComboBox<String> channelCombo = new JComboBox<>();
      new PluginUtilities(studio_).populateWithChannels(channelCombo);
      channelCombo.insertItemAt(ALL_CHANNELS, 0);
      final String channel = settings_.getString(QPIPlugin.CHANNEL, "");
      if (channel.isEmpty()) {
         channelCombo.setSelectedIndex(0);
      } else {
         boolean found = false;
         for (int i = 0; i < channelCombo.getItemCount(); i++) {
            found = found || channel.equals(channelCombo.getItemAt(i));
         }
         if (!found) {
            channelCombo.addItem(channel);
         }
         channelCombo.setSelectedItem(channel);
      }
      channelCombo.setToolTipText("The brightfield channel");
      channelCombo.addActionListener(e -> {
         final Object selected = channelCombo.getSelectedItem();
         settings_.putString(QPIPlugin.CHANNEL,
               selected == null || ALL_CHANNELS.equals(selected) ? "" : (String) selected);
      });
      panel.add(channelCombo, "span 2, growx");

      // CUDA is only offered when an NVIDIA GPU, driver and our kernels are present
      final boolean cudaAvailable = CudaPhase.isAvailable();
      final JCheckBox cudaBox = new JCheckBox("Use GPU (CUDA):");
      final JComboBox<String> cudaCombo = new JComboBox<>();
      for (String device : CudaPhase.deviceNames()) {
         cudaCombo.addItem(device);
      }
      if (cudaAvailable) {
         cudaBox.setSelected(settings_.getBoolean(QPIPlugin.USE_CUDA, false));
         cudaBox.setToolTipText("<html>Reconstructs on the NVIDIA GPU, which is faster."
               + " The transfer function is still<br>computed on the CPU, once for every"
               + " change of settings or image size.</html>");
         final String savedDevice = settings_.getString(QPIPlugin.CUDA_DEVICE, "");
         if (CudaPhase.deviceNames().contains(savedDevice)) {
            cudaCombo.setSelectedItem(savedDevice);
         }
         if (cudaCombo.getSelectedItem() != null) {
            settings_.putString(QPIPlugin.CUDA_DEVICE, (String) cudaCombo.getSelectedItem());
         }
         cudaCombo.setEnabled(cudaBox.isSelected());
         cudaBox.addActionListener(e -> {
            settings_.putBoolean(QPIPlugin.USE_CUDA, cudaBox.isSelected());
            cudaCombo.setEnabled(cudaBox.isSelected());
            showCufftHintOnce();
         });
         // later, so that the dialog exists
         SwingUtilities.invokeLater(this::showCufftHintOnce);
         cudaCombo.addActionListener(e -> settings_.putString(QPIPlugin.CUDA_DEVICE,
               (String) cudaCombo.getSelectedItem()));
      } else {
         studio_.logs().logMessage("QPI: CUDA not available: "
               + CudaPhase.unavailableReason());
         cudaBox.setEnabled(false);
         cudaCombo.setEnabled(false);
         cudaBox.setToolTipText(CudaPhase.unavailableReason());
         cudaCombo.setToolTipText(CudaPhase.unavailableReason());
      }
      panel.add(cudaBox);
      panel.add(cudaCombo, "span 2, growx");

      panel.add(new JSeparator(), "span 3, growx");
      panel.add(new JLabel("<html><b>Output</b></html>"), "span 3");
      final JComboBox<String> outputCombo = new JComboBox<>(
            new String[] {QPIPlugin.OPTION_RAM, QPIPlugin.OPTION_MULTI_TIFF});
      outputCombo.setSelectedItem(settings_.getString(QPIPlugin.OUTPUT_OPTION,
            QPIPlugin.OPTION_RAM));
      final JTextField pathField = new JTextField(
            settings_.getString(QPIPlugin.OUTPUT_PATH, ""), 20);
      final JButton browseButton = new JButton("...");
      final JCheckBox showBox = new JCheckBox("Show phase images",
            settings_.getBoolean(QPIPlugin.SHOW, true));
      final Runnable enableOutputControls = () -> {
         final boolean toDisk = QPIPlugin.OPTION_MULTI_TIFF.equals(
               outputCombo.getSelectedItem());
         pathField.setEnabled(toDisk);
         browseButton.setEnabled(toDisk);
         showBox.setEnabled(toDisk);
      };
      outputCombo.addActionListener(e -> {
         settings_.putString(QPIPlugin.OUTPUT_OPTION, (String) outputCombo.getSelectedItem());
         enableOutputControls.run();
      });
      pathField.getDocument().addDocumentListener(new DocumentListener() {
         private void update() {
            settings_.putString(QPIPlugin.OUTPUT_PATH, pathField.getText());
         }

         @Override
         public void insertUpdate(DocumentEvent e) {
            update();
         }

         @Override
         public void removeUpdate(DocumentEvent e) {
            update();
         }

         @Override
         public void changedUpdate(DocumentEvent e) {
            update();
         }
      });
      browseButton.addActionListener(e -> {
         File result = FileDialogs.openDir(dialog_,
               "Directory to save phase images to", FileDialogs.MM_DATA_SET);
         if (result != null) {
            pathField.setText(result.getAbsolutePath());
         }
      });
      showBox.addActionListener(e -> settings_.putBoolean(QPIPlugin.SHOW,
            showBox.isSelected()));
      panel.add(new JLabel("Save:"));
      panel.add(outputCombo, "span 2, growx");
      panel.add(new JLabel("Directory:"));
      panel.add(pathField, "growx");
      panel.add(browseButton);
      panel.add(showBox, "span 3");
      enableOutputControls.run();

      // Processing of data that was acquired before: users choose between the
      // open data sets, which are named after their windows.
      panel.add(new JSeparator(), "span 3, growx");
      final JButton processButton = new JButton("Process");
      processButton.setToolTipText("Reconstructs phase from the z-stacks of the selected"
            + " open data set, with the settings above");
      input_ = new JComboBox<>();
      refreshInputOptions();
      processButton.addActionListener(e -> {
         final String input = (String) input_.getSelectedItem();
         processButton.setEnabled(false);
         final Thread thread = new Thread(() -> {
            try {
               processData(input);
            } finally {
               SwingUtilities.invokeLater(() -> processButton.setEnabled(true));
            }
         }, "QPI process data");
         thread.setDaemon(true);
         thread.start();
      });
      panel.add(processButton);
      panel.add(input_, "span 2, growx");

      final JButton helpButton = new JButton("Help");
      helpButton.setToolTipText("Opens " + HELP_URL + " in the web browser");
      helpButton.addActionListener(e ->
            new Thread(GUIUtils.makeURLRunnable(HELP_URL), "QPI help").start());
      panel.add(helpButton, "span 3, align right");

      updateNyquistLabel();

      dialog_ = new JDialog(studio_.app().getMainWindow(),
            "Quantitative Phase (QPI) Settings", false);
      dialog_.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
      dialog_.getContentPane().add(panel);
      dialog_.addWindowListener(new WindowAdapter() {
         @Override
         public void windowClosed(WindowEvent e) {
            unregisterForDisplayEvents();
         }
      });
      if (!registeredForDisplayEvents_) {
         studio_.displays().registerForEvents(this);
         registeredForDisplayEvents_ = true;
      }
      dialog_.pack();
      WindowPositioning.setUpLocationMemory(dialog_, this.getClass(), null);
      dialog_.setVisible(true);
   }

   private void unregisterForDisplayEvents() {
      if (registeredForDisplayEvents_) {
         registeredForDisplayEvents_ = false;
         studio_.displays().unregisterForEvents(this);
      }
   }

   @Subscribe
   public void onDisplayAboutToShow(DataViewerAddedEvent event) {
      SwingUtilities.invokeLater(this::refreshInputOptions);
   }

   @Subscribe
   public void onDisplayDestroyed(DataViewerWillCloseEvent event) {
      SwingUtilities.invokeLater(this::refreshInputOptions);
   }

   /**
    * Rebuilds the options in the drop-down menu of data sets to process.
    */
   private void refreshInputOptions() {
      if (input_ == null) {
         return;
      }
      final String currentSelection = (String) input_.getSelectedItem();
      input_.removeAllItems();
      // Don't add the same data twice (because it has multiple open windows).
      final HashSet<DataProvider> addedProviders = new HashSet<>();
      for (DisplayWindow display : studio_.displays().getAllImageWindows()) {
         if (addedProviders.add(display.getDataProvider())) {
            input_.addItem(display.getName());
         }
      }
      final DataViewer active = studio_.displays().getActiveDataViewer();
      if (active != null) {
         input_.setSelectedItem(active.getName());
      }
      if (currentSelection != null) {
         input_.setSelectedItem(currentSelection);
      }
   }

   /**
    * Reconstructs phase from the z-stacks of an open data set, with the current
    * settings.  The output goes where the settings say, as during acquisition.
    * Runs on its own thread; shows progress and can be canceled.
    *
    * @param input name of the window of the data set
    */
   private void processData(String input) {
      DataProvider source = null;
      if (input != null) {
         for (DisplayWindow display : studio_.displays().getAllImageWindows()) {
            if (display.getName().contentEquals(input)) {
               source = display.getDataProvider();
               break;
            }
         }
      }
      if (source == null) {
         studio_.logs().showError(input == null
               ? "Please open a data set with brightfield z-stacks first."
               : "The data source named " + input + " is no longer available.", dialog_);
         return;
      }
      final SummaryMetadata summary = source.getSummaryMetadata();
      // Stack after stack, so that only one stack is underway at a time.
      final List<Coords> coords = new ArrayList<>();
      for (Coords c : source.getUnorderedImageCoords()) {
         coords.add(c);
      }
      coords.sort((Coords o1, Coords o2) -> {
         for (String axis : STACK_ORDER) {
            if (o1.getIndex(axis) != o2.getIndex(axis)) {
               return o1.getIndex(axis) < o2.getIndex(axis) ? -1 : 1;
            }
         }
         return 0;
      });

      final ProgressMonitor monitor = new ProgressMonitor(dialog_,
            "Reconstructing phase...                                 \t", "", 0,
            Math.max(1, coords.size()));
      // The processor is used on its own, rather than in a pipeline, so that
      // the images it passes through are not stored a second time.
      final Processor processor = new QPIFactory(settings_.toPropertyMap(), studio_)
            .createProcessor();
      final ProcessorContext context = new ProcessorContext() {
         @Override
         public void outputImage(Image image) {
         }

         @Override
         public SummaryMetadata getSummaryMetadata() {
            return summary;
         }
      };
      try {
         processor.processSummaryMetadata(summary);
         int i = 0;
         for (Coords c : coords) {
            i++;
            monitor.setProgress(i);
            monitor.setNote("Image " + i + " of " + coords.size());
            final Image image = source.getImage(c);
            if (image != null) {
               processor.processImage(image, context);
            }
            if (monitor.isCanceled()) {
               break;
            }
         }
      } catch (IOException e) {
         studio_.logs().showError(e, "QPI: error reading data", dialog_);
      } finally {
         monitor.setNote("Finishing...");
         // waits for the reconstruction of the last stack(s)
         processor.cleanup(context);
         monitor.close();
      }
   }

   /**
    * Finds the in-focus slice of the z-stack shown in the active viewer, and
    * enters it as the in-focus slice.  The search runs in the
    * background; the button is disabled until it is done.
    */
   private void findInFocusSlice(final JButton button, final JTextField sliceField) {
      final DataViewer viewer = studio_.displays().getActiveDataViewer();
      if (viewer == null) {
         studio_.logs().showMessage("Please open a brightfield z-stack first.", dialog_);
         return;
      }
      final DataProvider provider = viewer.getDataProvider();
      final int nSlices = provider.getNextIndex(Coords.Z);
      if (nSlices < 2) {
         studio_.logs().showMessage("The active image window (" + provider.getName()
               + ") does not show a z-stack.", dialog_);
         return;
      }
      final SummaryMetadata summary = provider.getSummaryMetadata();
      final Double zStepFromSummary = summary.getZStepUm();
      if (zStepFromSummary == null || zStepFromSummary == 0.0) {
         studio_.logs().showMessage("The active data set does not record its z step.",
               dialog_);
         return;
      }
      // Use the brightfield channel when one is chosen and present in this
      // data; otherwise the channel that is being displayed.
      final Coords displayed = viewer.getDisplayPosition();
      int channelIndex = displayed.getC();
      final String channel = settings_.getString(QPIPlugin.CHANNEL, "");
      final List<String> channelNames = summary.getChannelNameList();
      if (!channel.isEmpty() && channelNames != null && channelNames.contains(channel)) {
         channelIndex = channelNames.indexOf(channel);
      }
      final Coords stackCoords = displayed.copyBuilder().c(channelIndex).build();
      final double wavelengthUm = settings_.getDouble(QPIPlugin.WAVELENGTH_NM,
            QPIPlugin.DEFAULT_WAVELENGTH_NM) / 1000.0;
      final double refractiveIndex = settings_.getDouble(QPIPlugin.REFRACTIVE_INDEX,
            QPIPlugin.DEFAULT_REFRACTIVE_INDEX);
      final double naObjective = settings_.getDouble(QPIPlugin.NA_OBJECTIVE,
            QPIPlugin.DEFAULT_NA_OBJECTIVE);
      final double naCondenser = settings_.getDouble(QPIPlugin.NA_CONDENSER,
            QPIPlugin.DEFAULT_NA_CONDENSER);
      // As in the processor: a negative z step reverses the stack direction.
      final boolean invert = settings_.getBoolean(QPIPlugin.INVERT_PHASE_CONTRAST, false)
            != (zStepFromSummary < 0.0);
      final double zStepUm = Math.abs(zStepFromSummary);
      final double regularization = settings_.getDouble(QPIPlugin.REGULARIZATION,
            QPIPlugin.DEFAULT_REGULARIZATION);
      final double rolloff = settings_.getDouble(QPIPlugin.APODIZATION_ROLLOFF, 0.0);

      final String buttonText = button.getText();
      button.setEnabled(false);
      button.setText("Searching...");
      new SwingWorker<FocusFinder.Result, Void>() {
         @Override
         protected FocusFinder.Result doInBackground() throws IOException {
            final float[][] stack = new float[nSlices][];
            double pixelSizeUm = 0.0;
            int width = 0;
            int height = 0;
            for (int z = 0; z < nSlices; z++) {
               final Image image = provider.getImage(stackCoords.copyBuilder().z(z).build());
               if (image == null) {
                  throw new IllegalArgumentException("The z-stack in the active image"
                        + " window is not complete (slice " + (z + 1) + " is missing).");
               }
               if (image.getNumComponents() != 1
                     || !(image.getBytesPerPixel() == 1 || image.getBytesPerPixel() == 2)) {
                  throw new IllegalArgumentException(
                        "Only 8 and 16 bit grayscale images can be used.");
               }
               if (z == 0) {
                  width = image.getWidth();
                  height = image.getHeight();
                  final Double fromImage = image.getMetadata().getPixelSizeUm();
                  pixelSizeUm = fromImage == null ? 0.0 : fromImage;
                  if (!(pixelSizeUm > 0.0)) {
                     throw new IllegalArgumentException("The images have no pixel size."
                           + " Please run the pixel size calibration"
                           + " (Devices > Pixel Size Calibration) and acquire again.");
                  }
               }
               stack[z] = QPIProcessor.toFloat(image);
            }
            return FocusFinder.findFocus(stack,
                  new PhaseTransferFunction2D.Parameters(height, width, nSlices, pixelSizeUm,
                        zStepUm, wavelengthUm, refractiveIndex, naObjective, naCondenser,
                        0.0, invert, 0.0, 0.0),
                  regularization, rolloff);
         }

         @Override
         protected void done() {
            button.setText(buttonText);
            button.setEnabled(true);
            try {
               final FocusFinder.Result result = get();
               // Updates the setting through the field's listener.
               sliceField.setText(Integer.toString(result.focusSlice + 1));
               final int[] perRegion = result.focusSlicePerCrop.clone();
               for (int i = 0; i < perRegion.length; i++) {
                  perRegion[i]++;
               }
               studio_.logs().showMessage("In-focus slice: " + (result.focusSlice + 1)
                     + " of " + nSlices + "."
                     + "\n\nSharpest slice in each image region: "
                     + Arrays.toString(perRegion)
                     + "\nThe image regions are the areas with the most structure (up to "
                     + FocusFinder.CROP_SIZE + " x " + FocusFinder.CROP_SIZE + " pixels)"
                     + "\nin the top left, top right, bottom left and bottom right"
                     + " quarter of the image,\nand in its central part, in that order."
                     + " The in-focus slice is their median."
                     + "\nWhen the regions disagree widely, check the result by eye.",
                     dialog_);
            } catch (InterruptedException e) {
               Thread.currentThread().interrupt();
            } catch (ExecutionException e) {
               final Throwable cause = e.getCause();
               if (cause instanceof IllegalArgumentException) {
                  studio_.logs().showMessage(cause.getMessage(), dialog_);
               } else if (cause instanceof OutOfMemoryError) {
                  studio_.logs().showMessage("Not enough memory to find the focus.",
                        dialog_);
               } else {
                  studio_.logs().showError(cause instanceof Exception
                        ? (Exception) cause : e, "Finding the in-focus slice failed.",
                        dialog_);
               }
            }
         }
      }.execute();
   }

   /**
    * Explains how to install cuFFT, the first time the GPU is selected on a computer
    * without it.
    */
   private void showCufftHintOnce() {
      if (!settings_.getBoolean(QPIPlugin.USE_CUDA, false)
            || settings_.getBoolean(QPIPlugin.CUFFT_HINT_SHOWN, false)
            || dialog_ == null || !CudaPhase.isAvailable() || CudaFftLibrary.isAvailable()) {
         return;
      }
      settings_.putBoolean(QPIPlugin.CUFFT_HINT_SHOWN, true);
      studio_.logs().logMessage("QPI: " + CudaFftLibrary.unavailableReason());
      final JTextArea text = new JTextArea(CUFFT_HINT);
      text.setEditable(false);
      text.setOpaque(false);
      text.setFont(new JLabel().getFont());
      JOptionPane.showMessageDialog(dialog_, text, "QPI: faster reconstruction on the GPU",
            JOptionPane.INFORMATION_MESSAGE);
   }

   @Override
   public PropertyMap getSettings() {
      return settings_.toPropertyMap();
   }

   @Override
   public void cleanup() {
      unregisterForDisplayEvents();
      if (dialog_ != null) {
         dialog_.dispose();
         dialog_ = null;
      }
   }
}
