package org.micromanager.datastorebenchmark;

import java.awt.Font;
import java.awt.Toolkit;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import net.miginfocom.swing.MigLayout;
import org.micromanager.Studio;
import org.micromanager.internal.utils.WindowPositioning;
import org.micromanager.propertymap.MutablePropertyMapView;

/**
 * Dialog of the Datastore Benchmark plugin: describes the dataset to write, runs
 * {@link DatastoreBenchmark} in the background and shows its report.
 */
public final class DatastoreBenchmarkFrame extends JFrame {
   private static final String DIR = "dir";
   private static final String CSV = "csv";
   private static final String LABEL = "label";

   private final MutablePropertyMapView settings_;
   private final JTextField dirField_ = new JTextField(30);
   private final Map<String, JSpinner> spinners_ = new LinkedHashMap<>();
   private final JComboBox<String> typeCombo_ =
         new JComboBox<>(new String[] {"gray8", "gray16", "gray32", "rgb32"});
   private final JComboBox<String> dataCombo_ =
         new JComboBox<>(new String[] {"camera", "noise", "zeros"});
   private final JComboBox<String> metadataCombo_ =
         new JComboBox<>(new String[] {"full", "minimal"});
   private final Map<String, JCheckBox> backendBoxes_ = new LinkedHashMap<>();
   private final JCheckBox readBox_ = new JCheckBox("Read the data back");
   private final JCheckBox csvBox_ = new JCheckBox("Append results to csv file:");
   private final JTextField csvField_ = new JTextField(30);
   private final JTextField labelField_ = new JTextField(15);
   private final JLabel sizeLabel_ = new JLabel();
   private final JButton runButton_ = new JButton("Run");
   private final JButton stopButton_ = new JButton("Stop");
   private final JTextArea report_ = new JTextArea(22, 112);
   private AtomicBoolean stop_ = new AtomicBoolean(false);

   /**
    * Builds the dialog, with the settings of the last time it was used.
    *
    * @param studio the Micro-Manager application
    */
   public DatastoreBenchmarkFrame(Studio studio) {
      super("Datastore Benchmark");
      settings_ = studio.profile().getSettings(DatastoreBenchmarkFrame.class);
      java.net.URL iconUrl = getClass().getResource("/org/micromanager/icons/microscope.gif");
      if (iconUrl != null) {
         super.setIconImage(Toolkit.getDefaultToolkit().getImage(iconUrl));
      }
      super.setLayout(new MigLayout("fill, insets 8", "[grow]", "[][][][grow]"));
      super.add(datasetPanel(), "growx, wrap");
      super.add(outputPanel(), "growx, wrap");

      runButton_.addActionListener(new ActionListener() {
         @Override
         public void actionPerformed(ActionEvent e) {
            runBenchmark();
         }
      });
      stopButton_.setEnabled(false);
      stopButton_.setToolTipText("The backend that is running finishes; the remaining ones "
            + "are not run.");
      stopButton_.addActionListener(new ActionListener() {
         @Override
         public void actionPerformed(ActionEvent e) {
            stop_.set(true);
            stopButton_.setEnabled(false);
         }
      });
      JPanel buttons = new JPanel(new MigLayout("insets 0"));
      buttons.add(runButton_, "sg button");
      buttons.add(stopButton_, "sg button");
      buttons.add(sizeLabel_, "gapleft 16");
      super.add(buttons, "wrap");

      report_.setEditable(false);
      report_.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
      report_.setText("Writes a synthetic acquisition in each file format, reads it back, and "
            + "reports the speed.\nNo hardware is used. Do not run an acquisition at the same "
            + "time.\n");
      super.add(new JScrollPane(report_), "grow");

      updateSize();
      super.pack();
      super.setLocationRelativeTo(null);
      WindowPositioning.setUpBoundsMemory(this, DatastoreBenchmarkFrame.class, null);
   }

   private JSpinner spinner(final String option, int defaultValue, int max) {
      int value = Math.max(1, Math.min(max, settings_.getInteger(option, defaultValue)));
      JSpinner spinner = new JSpinner(new SpinnerNumberModel(value, 1, max, 1));
      spinner.addChangeListener(new javax.swing.event.ChangeListener() {
         @Override
         public void stateChanged(javax.swing.event.ChangeEvent e) {
            updateSize();
         }
      });
      spinners_.put(option, spinner);
      return spinner;
   }

   private JPanel datasetPanel() {
      JPanel panel = new JPanel(new MigLayout("insets 0", "[][][][][][][][]"));
      panel.setBorder(javax.swing.BorderFactory.createTitledBorder("Dataset to write"));

      panel.add(new JLabel("Width:"));
      panel.add(spinner("width", 2048, 32768), "w 80!");
      panel.add(new JLabel("Height:"));
      panel.add(spinner("height", 2048, 32768), "w 80!");
      panel.add(new JLabel("Pixel type:"));
      typeCombo_.setSelectedItem(settings_.getString("type", "gray16"));
      typeCombo_.setToolTipText("gray32 is 32-bit floating point; rgb32 is color");
      typeCombo_.addActionListener(new ActionListener() {
         @Override
         public void actionPerformed(ActionEvent e) {
            updateSize();
         }
      });
      panel.add(typeCombo_, "wrap");

      panel.add(new JLabel("Time points:"));
      panel.add(spinner("time", 10, 1000000), "w 80!");
      panel.add(new JLabel("Positions:"));
      panel.add(spinner("positions", 1, 100000), "w 80!");
      panel.add(new JLabel("Slices:"));
      panel.add(spinner("slices", 5, 100000), "w 80!");
      panel.add(new JLabel("Channels:"));
      panel.add(spinner("channels", 2, 1000), "w 80!, wrap");

      panel.add(new JLabel("Image content:"));
      dataCombo_.setSelectedItem(settings_.getString("data", "camera"));
      dataCombo_.setToolTipText("<html>camera: a smooth signal with noise, as from a camera"
            + "<br>noise: can not be compressed<br>zeros: compresses to nothing<br>"
            + "(of these formats, only OME-Zarr compresses)</html>");
      panel.add(dataCombo_, "span 2");
      panel.add(new JLabel("Metadata:"), "span 2, align right");
      metadataCombo_.setSelectedItem(settings_.getString("metadata", "full"));
      metadataCombo_.setToolTipText("<html>full: what an acquisition attaches to every image, "
            + "including device properties<br>minimal: next to none</html>");
      panel.add(metadataCombo_, "wrap");
      return panel;
   }

   private JPanel outputPanel() {
      JPanel panel = new JPanel(new MigLayout("insets 0", "[][grow][]"));
      panel.setBorder(javax.swing.BorderFactory.createTitledBorder("Benchmark"));

      panel.add(new JLabel("Write in directory:"));
      dirField_.setText(settings_.getString(DIR,
            new File(System.getProperty("java.io.tmpdir"), "mm-datastore-benchmark").getPath()));
      dirField_.setToolTipText("On the disk to measure. A subdirectory is created, and "
            + "deleted when done.");
      panel.add(dirField_, "growx");
      panel.add(browseButton(dirField_, true), "wrap");

      JPanel backends = new JPanel(new MigLayout("insets 0, gap 12"));
      for (String key : DatastoreBenchmark.backendKeys()) {
         JCheckBox box = new JCheckBox(DatastoreBenchmark.backendLabel(key),
               settings_.getBoolean("backend-" + key, true));
         backendBoxes_.put(key, box);
         backends.add(box);
      }
      panel.add(new JLabel("File formats:"));
      panel.add(backends, "span 2, wrap");

      panel.add(new JLabel("Runs per format:"));
      JSpinner repeats = spinner("repeats", 1, 100);
      repeats.setToolTipText("The median is reported. Use 3 or more for numbers to rely on.");
      panel.add(repeats, "split 2, w 60!");
      readBox_.setSelected(settings_.getBoolean("read", true));
      panel.add(readBox_, "gapleft 16, wrap");

      csvBox_.setSelected(settings_.getBoolean("useCsv", false));
      csvBox_.setToolTipText("For comparing computers, disks and settings: one row per "
            + "format and run is added.");
      panel.add(csvBox_);
      csvField_.setText(settings_.getString(CSV, new File(System.getProperty("user.home"),
            "mm-datastore-benchmark.csv").getPath()));
      panel.add(csvField_, "growx");
      panel.add(browseButton(csvField_, false), "wrap");
      panel.add(new JLabel("Name of this computer or disk:"));
      labelField_.setText(settings_.getString(LABEL, ""));
      labelField_.setToolTipText("Written to the csv file. Empty: the name of the computer.");
      panel.add(labelField_, "wrap");
      return panel;
   }

   private JButton browseButton(final JTextField field, final boolean directory) {
      JButton button = new JButton("...");
      button.addActionListener(new ActionListener() {
         @Override
         public void actionPerformed(ActionEvent e) {
            JFileChooser chooser = new JFileChooser(new File(field.getText()).getParentFile());
            chooser.setFileSelectionMode(directory ? JFileChooser.DIRECTORIES_ONLY
                  : JFileChooser.FILES_ONLY);
            int answer = directory ? chooser.showOpenDialog(DatastoreBenchmarkFrame.this)
                  : chooser.showSaveDialog(DatastoreBenchmarkFrame.this);
            if (answer == JFileChooser.APPROVE_OPTION) {
               field.setText(chooser.getSelectedFile().getPath());
            }
         }
      });
      return button;
   }

   private int value(String option) {
      return (Integer) spinners_.get(option).getValue();
   }

   private void updateSize() {
      if (spinners_.size() < 7) {
         return; // still being built
      }
      String type = (String) typeCombo_.getSelectedItem();
      int bytesPerPixel = "gray8".equals(type) ? 1 : "gray16".equals(type) ? 2 : 4;
      long images = (long) value("time") * value("positions") * value("slices")
            * value("channels");
      double gigabytes = (double) images * value("width") * value("height") * bytesPerPixel
            / 1e9;
      sizeLabel_.setText(String.format("%d images, %.2f GB per format", images, gigabytes));
   }

   /** The options for {@link DatastoreBenchmark}, from the dialog; also stores them. */
   private String[] options() {
      List<String> options = new ArrayList<>();
      for (Map.Entry<String, JSpinner> e : spinners_.entrySet()) {
         options.add(e.getKey() + "=" + e.getValue().getValue());
         settings_.putInteger(e.getKey(), (Integer) e.getValue().getValue());
      }
      options.add("type=" + typeCombo_.getSelectedItem());
      options.add("data=" + dataCombo_.getSelectedItem());
      options.add("metadata=" + metadataCombo_.getSelectedItem());
      settings_.putString("type", (String) typeCombo_.getSelectedItem());
      settings_.putString("data", (String) dataCombo_.getSelectedItem());
      settings_.putString("metadata", (String) metadataCombo_.getSelectedItem());

      StringBuilder backends = new StringBuilder();
      for (Map.Entry<String, JCheckBox> e : backendBoxes_.entrySet()) {
         settings_.putBoolean("backend-" + e.getKey(), e.getValue().isSelected());
         if (e.getValue().isSelected()) {
            backends.append(backends.length() == 0 ? "" : ",").append(e.getKey());
         }
      }
      if (backends.length() == 0) {
         throw new IllegalArgumentException("Select at least one file format.");
      }
      options.add("backends=" + backends);

      if (dirField_.getText().trim().isEmpty()) {
         throw new IllegalArgumentException("Give a directory to write in.");
      }
      options.add("dir=" + dirField_.getText().trim());
      settings_.putString(DIR, dirField_.getText().trim());
      options.add("read=" + readBox_.isSelected());
      settings_.putBoolean("read", readBox_.isSelected());

      settings_.putBoolean("useCsv", csvBox_.isSelected());
      settings_.putString(CSV, csvField_.getText().trim());
      settings_.putString(LABEL, labelField_.getText().trim());
      if (csvBox_.isSelected() && !csvField_.getText().trim().isEmpty()) {
         options.add("csv=" + csvField_.getText().trim());
      }
      if (!labelField_.getText().trim().isEmpty()) {
         options.add("label=" + labelField_.getText().trim());
      }
      return options.toArray(new String[0]);
   }

   private void append(final String line) {
      SwingUtilities.invokeLater(new Runnable() {
         @Override
         public void run() {
            report_.append(line + "\n");
            report_.setCaretPosition(report_.getDocument().getLength());
         }
      });
   }

   private void runBenchmark() {
      final String[] options;
      try {
         options = options();
      } catch (IllegalArgumentException e) {
         report_.setText(e.getMessage() + "\n");
         return;
      }
      report_.setText("");
      runButton_.setEnabled(false);
      stopButton_.setEnabled(true);
      final AtomicBoolean stop = new AtomicBoolean(false);
      stop_ = stop;
      Thread thread = new Thread(new Runnable() {
         @Override
         public void run() {
            try {
               DatastoreBenchmark.run(options, new Consumer<String>() {
                  @Override
                  public void accept(String line) {
                     append(line);
                  }
               }, stop);
            } catch (IllegalArgumentException e) {
               append(e.getMessage());
            } catch (Throwable t) { // show it, whatever it is: nobody else will
               append("The benchmark failed: " + t);
            } finally {
               SwingUtilities.invokeLater(new Runnable() {
                  @Override
                  public void run() {
                     runButton_.setEnabled(true);
                     stopButton_.setEnabled(false);
                  }
               });
            }
         }
      }, "Datastore benchmark");
      thread.setDaemon(true);
      thread.start();
   }
}
