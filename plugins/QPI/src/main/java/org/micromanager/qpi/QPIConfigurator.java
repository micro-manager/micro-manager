package org.micromanager.qpi;

import java.io.File;
import java.text.ParseException;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.WindowConstants;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import net.miginfocom.swing.MigLayout;
import org.micromanager.PropertyMap;
import org.micromanager.Studio;
import org.micromanager.data.ProcessorConfigurator;
import org.micromanager.internal.utils.FileDialogs;
import org.micromanager.internal.utils.NumberUtils;
import org.micromanager.internal.utils.WindowPositioning;
import org.micromanager.pluginutilities.PluginUtilities;
import org.micromanager.propertymap.MutablePropertyMapView;

/**
 * Settings dialog of the QPI processor.
 */
class QPIConfigurator implements ProcessorConfigurator {
   private static final String ALL_CHANNELS = "(all channels)";
   private static final String[] DOUBLE_KEYS = {
      QPIPlugin.WAVELENGTH_NM, QPIPlugin.NA_OBJECTIVE, QPIPlugin.NA_CONDENSER,
      QPIPlugin.REFRACTIVE_INDEX, QPIPlugin.PIXEL_SIZE_UM, QPIPlugin.Z_STEP_UM,
      QPIPlugin.Z_FOCUS_OFFSET, QPIPlugin.REGULARIZATION, QPIPlugin.APODIZATION_ROLLOFF,
   };
   private static final String[] STRING_KEYS = {
      QPIPlugin.CHANNEL, QPIPlugin.OUTPUT_OPTION, QPIPlugin.OUTPUT_PATH,
   };
   private static final String[] BOOLEAN_KEYS = {
      QPIPlugin.INVERT_PHASE_CONTRAST, QPIPlugin.SHOW,
   };

   private final Studio studio_;
   private final MutablePropertyMapView settings_;
   private JDialog dialog_;
   private JLabel nyquistLabel_;

   QPIConfigurator(PropertyMap settings, Studio studio) {
      studio_ = studio;
      settings_ = studio_.profile().getSettings(this.getClass());

      // Defaults for anything never set, then whatever the pipeline remembered.
      putDefault(QPIPlugin.WAVELENGTH_NM, QPIPlugin.DEFAULT_WAVELENGTH_NM);
      putDefault(QPIPlugin.NA_OBJECTIVE, QPIPlugin.DEFAULT_NA_OBJECTIVE);
      putDefault(QPIPlugin.NA_CONDENSER, QPIPlugin.DEFAULT_NA_CONDENSER);
      putDefault(QPIPlugin.REFRACTIVE_INDEX, QPIPlugin.DEFAULT_REFRACTIVE_INDEX);
      putDefault(QPIPlugin.PIXEL_SIZE_UM, 0.0);
      putDefault(QPIPlugin.Z_STEP_UM, 0.0);
      putDefault(QPIPlugin.Z_FOCUS_OFFSET, 0.0);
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
      final JTextField field = new JTextField(
            formatNumber(settings_.getDouble(key, 0.0)), 8);
      field.setToolTipText(tooltip);
      field.getDocument().addDocumentListener(new DocumentListener() {
         private void update() {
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
      panel.add(new JLabel("Wavelength:"));
      panel.add(numberField(QPIPlugin.WAVELENGTH_NM,
            "Center wavelength of the illumination; use a narrow bandpass filter"));
      panel.add(new JLabel("nm"));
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

      panel.add(new JLabel("<html><b>Sampling</b> (0 = from acquisition)</html>"),
            "span 3, gaptop 10");
      panel.add(new JLabel("Pixel size:"));
      panel.add(numberField(QPIPlugin.PIXEL_SIZE_UM,
            "Pixel size at the sample. 0 uses the calibrated pixel size of each image"));
      panel.add(new JLabel("um"));
      panel.add(new JLabel("Z step:"));
      panel.add(numberField(QPIPlugin.Z_STEP_UM,
            "Distance between slices. 0 uses the z step of the acquisition"));
      panel.add(new JLabel("um"));

      panel.add(new JLabel("<html><b>Reconstruction</b></html>"), "span 3, gaptop 10");
      panel.add(new JLabel("Focus offset:"));
      panel.add(numberField(QPIPlugin.Z_FOCUS_OFFSET,
            "Position of the in-focus slice relative to the middle slice of the stack"));
      panel.add(new JLabel("slices"));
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

      panel.add(new JLabel("<html><b>Output</b></html>"), "span 3, gaptop 10");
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

      updateNyquistLabel();

      dialog_ = new JDialog(studio_.app().getMainWindow(),
            "Quantitative Phase (QPI) Settings", false);
      dialog_.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
      dialog_.getContentPane().add(panel);
      dialog_.pack();
      WindowPositioning.setUpLocationMemory(dialog_, this.getClass(), null);
      dialog_.setVisible(true);
   }

   @Override
   public PropertyMap getSettings() {
      return settings_.toPropertyMap();
   }

   @Override
   public void cleanup() {
      if (dialog_ != null) {
         dialog_.dispose();
         dialog_ = null;
      }
   }
}
