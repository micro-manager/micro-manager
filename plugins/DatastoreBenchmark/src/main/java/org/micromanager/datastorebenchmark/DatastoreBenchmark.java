package org.micromanager.datastorebenchmark;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.micromanager.PropertyMap;
import org.micromanager.PropertyMaps;
import org.micromanager.data.Coords;
import org.micromanager.data.Image;
import org.micromanager.data.Metadata;
import org.micromanager.data.Storage;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.data.internal.DefaultCoords;
import org.micromanager.data.internal.DefaultDatastore;
import org.micromanager.data.internal.DefaultImage;
import org.micromanager.data.internal.DefaultMetadata;
import org.micromanager.data.internal.DefaultSummaryMetadata;
import org.micromanager.data.internal.StorageRAM;
import org.micromanager.data.internal.StorageSinglePlaneTiffSeries;
import org.micromanager.data.internal.multipagetiff.StorageMultipageTiff;
import org.micromanager.data.internal.ndtiff.NDTiffAdapter;
import org.micromanager.data.internal.omestorage.OMEBigTiffAdapter;
import org.micromanager.data.internal.omestorage.OMEZarrAdapter;

/**
 * Measures how fast the Datastore backends (the file formats that an acquisition can be saved
 * in) write and read a dataset of a given shape, so that they can be compared with each other
 * and between computers.
 *
 * <p>A synthetic acquisition is sent through a Datastore, image by image, in the order in
 * which a multi-dimensional acquisition delivers images; the dataset is then closed, reopened
 * and read back. No hardware and no running Micro-Manager are needed.
 *
 * <p>In the application, use the dialog of the plugin (Plugins &gt; Developer Tools &gt;
 * Datastore Benchmark). From the command line, in the Micro-Manager directory:
 * <pre>
 * java -cp "plugins/Micro-Manager/*;mmplugins/DatastoreBenchmark.jar;ij.jar" \
 *    org.micromanager.datastorebenchmark.DatastoreBenchmark \
 *    dir=D:/benchmark width=2048 height=2048 type=gray16 time=20 channels=3 slices=10
 * </pre>
 * (use {@code :} in place of {@code ;} on macOS and Linux).
 *
 * <p>Options, all as {@code name=value}; run with {@code help} for the list with defaults.
 *
 * <p>What the numbers mean, and what to keep in mind when comparing them:
 * <ul>
 * <li>"write" is the time from the first image until the dataset is closed and everything is
 *     in the files (as far as the operating system reports; data may still be in its cache).
 *     Several backends write in the background, so the time spent handing over the images
 *     ("put") can be much shorter than that; "finish" is the remainder.</li>
 * <li>"put max" is the longest that handing over a single image took. This is what a camera
 *     that delivers images at a fixed rate has to be able to wait for.</li>
 * <li>Reading follows writing immediately, so it is mostly served from the operating system's
 *     file cache: it measures the cost of the format, not the speed of the disk. For the speed
 *     of the disk, use a dataset several times larger than the computer's memory.</li>
 * <li>The first backend that runs pays for the JVM warming up; a short dataset is written
 *     beforehand to take most of that away. Use {@code repeats} for numbers to rely on: the
 *     median is reported.</li>
 * <li>OME-Zarr compresses (zstd) and the other formats do not. How well the images compress
 *     decides the result, so choose {@code data} with care: "camera" (the default) is a smooth
 *     signal with noise, as from a real camera; "noise" does not compress at all; "zeros"
 *     compresses to nothing.</li>
 * </ul>
 */
public final class DatastoreBenchmark {

   /** The backends, in the order in which they run. */
   private enum Backend {
      RAM("ram", "RAM (no files)"),
      SINGLEPLANE("singletiff", "Separate image files"),
      MULTIPAGE("multipage", "Image stack file"),
      NDTIFF("ndtiff", "NDTiff"),
      OME_ZARR("omezarr", "OME-Zarr"),
      OME_BIGTIFF("omebigtiff", "OME-BigTIFF");

      private final String key;
      private final String label;

      Backend(String key, String label) {
         this.key = key;
         this.label = label;
      }

      static Backend forKey(String key) {
         for (Backend b : values()) {
            if (b.key.equalsIgnoreCase(key)) {
               return b;
            }
         }
         throw new IllegalArgumentException("Unknown backend \"" + key + "\"; choose from "
               + keys());
      }

      static String keys() {
         StringBuilder sb = new StringBuilder();
         for (Backend b : values()) {
            sb.append(sb.length() == 0 ? "" : ",").append(b.key);
         }
         return sb.toString();
      }
   }

   private enum PixelFormat {
      GRAY8("gray8", 1, 1), GRAY16("gray16", 2, 1), GRAY32("gray32", 4, 1), RGB32("rgb32", 4, 3);

      private final String key;
      private final int bytesPerPixel;
      private final int numComponents;

      PixelFormat(String key, int bytesPerPixel, int numComponents) {
         this.key = key;
         this.bytesPerPixel = bytesPerPixel;
         this.numComponents = numComponents;
      }

      static PixelFormat forKey(String key) {
         for (PixelFormat f : values()) {
            if (f.key.equalsIgnoreCase(key)) {
               return f;
            }
         }
         throw new IllegalArgumentException("Unknown type \"" + key
               + "\"; choose from gray8, gray16, gray32 (floating point), rgb32");
      }
   }

   /** What to write, and how. */
   private static final class Config {
      File dir = new File(System.getProperty("java.io.tmpdir"), "mm-datastore-benchmark");
      List<Backend> backends = new ArrayList<>(Arrays.asList(Backend.values()));
      int width = 2048;
      int height = 2048;
      PixelFormat format = PixelFormat.GRAY16;
      int time = 10;
      int channels = 2;
      int slices = 5;
      int positions = 1;
      String data = "camera";
      String metadata = "full";
      int repeats = 1;
      boolean read = true;
      boolean keep = false;
      boolean warmup = true;
      int timeoutSeconds = 600;
      File csv = null;
      String label = hostName();

      int numImages() {
         return time * channels * slices * positions;
      }

      long imageBytes() {
         return (long) width * height * format.bytesPerPixel;
      }

      String shape() {
         return String.format(Locale.US, "%d x %d %s, %d time points x %d positions x %d "
               + "slices x %d channels = %d images, %s", width, height, format.key, time,
               positions, slices, channels, numImages(), megabytes(numImages() * imageBytes()));
      }
   }

   private static final String HELP =
         "Options (name=value):\n"
         + "  dir=<directory>    where to write; the disk to measure. Default: mm-datastore-"
         + "benchmark in the\n"
         + "                     temporary directory. A subdirectory is created per run and "
         + "deleted afterwards.\n"
         + "  backends=<list>    comma-separated, from " + Backend.keys() + ". Default: all.\n"
         + "  width=2048 height=2048\n"
         + "  type=gray16        gray8, gray16, gray32 (floating point) or rgb32\n"
         + "  time=10 channels=2 slices=5 positions=1\n"
         + "  data=camera        camera (smooth signal with noise), noise (incompressible) or "
         + "zeros\n"
         + "  metadata=full      full (as an acquisition attaches: device properties and all) "
         + "or minimal\n"
         + "  repeats=1          how often to run each backend; the median is reported\n"
         + "  read=true          reopen the dataset and read every image\n"
         + "  keep=false         keep the datasets for inspection\n"
         + "  warmup=true        write a short dataset first, to warm up the JVM\n"
         + "  timeout=600        seconds after which a backend that has not finished is given "
         + "up on\n"
         + "  csv=<file>         append the results to this file (created with a header if new), "
         + "for comparing\n"
         + "                     computers and settings\n"
         + "  label=<text>       a name for this computer or disk in the csv file. Default: the "
         + "host name.\n";

   /** One run of one backend. Times in seconds; negative when not measured. */
   private static final class Result {
      Backend backend;
      String failure;
      double putSeconds;
      double finishSeconds;
      double putMedianMs;
      double putP99Ms;
      double putMaxMs;
      long bytesOnDisk = -1;
      long numFiles = -1;
      double openSeconds = -1;
      double readSeconds = -1;
      boolean readBackCorrect;

      double writeSeconds() {
         return putSeconds + finishSeconds;
      }
   }

   private final Config config_;
   private final Consumer<String> out_;
   private final AtomicBoolean stop_;
   private final Object[] framePool_;
   /** Backends that can not be used for this dataset, with the reason. */
   private final Map<Backend, String> unusable_ = new LinkedHashMap<>();

   private DatastoreBenchmark(Config config, Consumer<String> out, AtomicBoolean stop) {
      config_ = config;
      out_ = out;
      stop_ = stop;
      framePool_ = makeFrames(config);
      for (Backend backend : config.backends) {
         String why = knownNotToWork(backend, config.format);
         if (why != null) {
            unusable_.put(backend, why);
         }
      }
   }

   // ---------------------------------------------------------------------------------------
   // Entry points
   // ---------------------------------------------------------------------------------------

   /**
    * Runs the benchmark from the command line; the report goes to standard output.
    *
    * @param args options as {@code name=value}, see the class description
    */
   public static void main(String[] args) {
      quietLogging();
      // Without a running application, Micro-Manager's debug log goes to standard output,
      // and some backends log every image: that would be in the measurement. The application
      // logs to a file instead. So keep the console for the report and discard the rest.
      final PrintStream console = System.out;
      System.setOut(new PrintStream(new OutputStream() {
         @Override
         public void write(int b) {
         }

         @Override
         public void write(byte[] b, int off, int len) {
         }
      }));
      try {
         run(args, new Consumer<String>() {
            @Override
            public void accept(String line) {
               console.println(line);
            }
         });
         System.exit(0);
      } catch (IllegalArgumentException e) {
         System.err.println(e.getMessage() + "\n\n" + HELP);
         System.exit(2);
      }
   }

   /**
    * Runs the benchmark and returns the report; for use from a script.
    *
    * @param args options as {@code name=value}, see the class description
    * @return the report
    */
   public static String run(String[] args) {
      final StringBuilder report = new StringBuilder();
      run(args, new Consumer<String>() {
         @Override
         public void accept(String line) {
            report.append(line).append('\n');
         }
      });
      return report.toString();
   }

   /**
    * Runs the benchmark, reporting line by line as it proceeds.
    *
    * @param args options as {@code name=value}, see the class description
    * @param out  receives the report, a line at a time
    */
   public static void run(String[] args, Consumer<String> out) {
      run(args, out, new AtomicBoolean(false));
   }

   /**
    * Runs the benchmark, reporting line by line as it proceeds, until done or asked to stop.
    *
    * @param args options as {@code name=value}, see the class description
    * @param out  receives the report, a line at a time
    * @param stop set to true to stop: the backend that is running finishes, the remaining
    *             ones are not run, and what was measured is reported
    * @throws IllegalArgumentException if an option is not valid
    */
   public static void run(String[] args, Consumer<String> out, AtomicBoolean stop) {
      if (args.length == 1 && args[0].replace("-", "").equalsIgnoreCase("help")) {
         out.accept(HELP);
         return;
      }
      new DatastoreBenchmark(parse(args), out, stop).runAll();
   }

   /** The names of the backends, as the {@code backends} option takes them. */
   public static List<String> backendKeys() {
      return Arrays.asList(Backend.keys().split(","));
   }

   /** What a backend is called in the user interface of Micro-Manager. */
   public static String backendLabel(String key) {
      return Backend.forKey(key).label;
   }

   /**
    * Without a logging configuration (as on the command line; the application has its own),
    * the libraries used for the TIFF formats log every detail to the console, which is slow
    * enough to change the measurements. Limits logging to warnings, if logback is the logger.
    */
   private static void quietLogging() {
      try {
         Object root = Class.forName("org.slf4j.LoggerFactory")
               .getMethod("getLogger", String.class).invoke(null, "ROOT");
         Class<?> level = Class.forName("ch.qos.logback.classic.Level");
         root.getClass().getMethod("setLevel", level)
               .invoke(root, level.getField("WARN").get(null));
      } catch (Exception | LinkageError e) {
         // Another logger, or none: nothing to quieten.
      }
   }

   private static Config parse(String[] args) {
      Config c = new Config();
      for (String arg : args) {
         int eq = arg.indexOf('=');
         if (eq <= 0) {
            throw new IllegalArgumentException("Expected name=value but got \"" + arg + "\"");
         }
         String name = arg.substring(0, eq).trim().toLowerCase(Locale.US);
         String value = arg.substring(eq + 1).trim();
         try {
            switch (name) {
               case "dir":
                  c.dir = new File(value);
                  break;
               case "backends":
                  if (!value.equalsIgnoreCase("all")) {
                     c.backends.clear();
                     for (String key : value.split(",")) {
                        c.backends.add(Backend.forKey(key.trim()));
                     }
                  }
                  break;
               case "width":
                  c.width = positive(name, value);
                  break;
               case "height":
                  c.height = positive(name, value);
                  break;
               case "type":
                  c.format = PixelFormat.forKey(value);
                  break;
               case "time":
                  c.time = positive(name, value);
                  break;
               case "channels":
                  c.channels = positive(name, value);
                  break;
               case "slices":
                  c.slices = positive(name, value);
                  break;
               case "positions":
                  c.positions = positive(name, value);
                  break;
               case "data":
                  if (!Arrays.asList("camera", "noise", "zeros").contains(value)) {
                     throw new IllegalArgumentException(
                           "data must be camera, noise or zeros, not \"" + value + "\"");
                  }
                  c.data = value;
                  break;
               case "metadata":
                  if (!Arrays.asList("full", "minimal").contains(value)) {
                     throw new IllegalArgumentException(
                           "metadata must be full or minimal, not \"" + value + "\"");
                  }
                  c.metadata = value;
                  break;
               case "repeats":
                  c.repeats = positive(name, value);
                  break;
               case "read":
                  c.read = Boolean.parseBoolean(value);
                  break;
               case "keep":
                  c.keep = Boolean.parseBoolean(value);
                  break;
               case "timeout":
                  c.timeoutSeconds = positive(name, value);
                  break;
               case "warmup":
                  c.warmup = Boolean.parseBoolean(value);
                  break;
               case "csv":
                  c.csv = new File(value);
                  break;
               case "label":
                  c.label = value;
                  break;
               default:
                  throw new IllegalArgumentException("Unknown option \"" + name + "\"");
            }
         } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a whole number, not \"" + value
                  + "\"");
         }
      }
      if (c.imageBytes() > Integer.MAX_VALUE) {
         throw new IllegalArgumentException("Images of " + megabytes(c.imageBytes())
               + " are too large for a Java array");
      }
      return c;
   }

   private static int positive(String name, String value) {
      int n = Integer.parseInt(value);
      if (n < 1) {
         throw new IllegalArgumentException(name + " must be at least 1");
      }
      return n;
   }

   // ---------------------------------------------------------------------------------------
   // Running
   // ---------------------------------------------------------------------------------------

   private void runAll() {
      File runDir = new File(config_.dir,
            "run-" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()));
      if (!runDir.mkdirs()) {
         throw new IllegalArgumentException("Can not create directory " + runDir);
      }
      final long totalBytes = config_.numImages() * config_.imageBytes();
      final long maxHeap = Runtime.getRuntime().maxMemory();

      out_.accept("Micro-Manager Datastore benchmark");
      out_.accept("  dataset:  " + config_.shape());
      out_.accept("  content:  data=" + config_.data + ", metadata=" + config_.metadata);
      out_.accept("  computer: " + config_.label + ", " + System.getProperty("os.name") + " "
            + System.getProperty("os.arch") + ", " + Runtime.getRuntime().availableProcessors()
            + " processors, Java " + System.getProperty("java.version") + ", "
            + megabytes(maxHeap) + " maximum heap");
      out_.accept("  disk:     " + runDir + " (" + fileSystem(runDir) + ", "
            + megabytes(runDir.getUsableSpace()) + " free)");
      out_.accept("");

      if (config_.warmup) {
         warmUp(runDir);
      }

      Map<Backend, List<Result>> results = new LinkedHashMap<>();
      for (int repeat = 0; repeat < config_.repeats; repeat++) {
         for (Backend backend : config_.backends) {
            if (stop_.get()) {
               continue;
            }
            Result result;
            if (backend == Backend.RAM && totalBytes > 0.6 * maxHeap) {
               result = failed(backend, "skipped: the dataset does not fit in the Java heap "
                     + "(-Xmx)");
            } else if (backend != Backend.RAM && runDir.getUsableSpace() < 1.1 * totalBytes) {
               result = failed(backend, "skipped: not enough free disk space");
            } else if (unusable_.containsKey(backend)) {
               result = failed(backend, unusable_.get(backend));
            } else {
               File dir = new File(runDir, backend.key + "-" + (repeat + 1));
               result = runGuarded(backend, dir, config_.numImages(), config_.timeoutSeconds);
               if (!config_.keep) {
                  deleteRecursively(dir);
               }
            }
            if (!results.containsKey(backend)) {
               results.put(backend, new ArrayList<Result>());
            }
            results.get(backend).add(result);
            out_.accept(String.format(Locale.US, "  %-22s run %d: %s", backend.label,
                  repeat + 1, result.failure != null ? result.failure
                  : String.format(Locale.US, "written in %.2f s%s", result.writeSeconds(),
                        result.readSeconds < 0 ? ""
                        : String.format(Locale.US, ", read in %.2f s", result.readSeconds))));
            System.gc();
         }
      }
      if (!config_.keep) {
         deleteRecursively(runDir);
      }

      out_.accept("");
      if (stop_.get()) {
         out_.accept("Stopped before all backends had run.");
         out_.accept("");
      }
      report(results);
      if (config_.csv != null) {
         try {
            appendCsv(results, runDir);
            out_.accept("");
            out_.accept("Results appended to " + config_.csv.getAbsolutePath());
         } catch (IOException e) {
            out_.accept("Could not write " + config_.csv + ": " + e);
         }
      }
   }

   private static Result failed(Backend backend, String why) {
      Result r = new Result();
      r.backend = backend;
      r.failure = why;
      return r;
   }

   /**
    * A short dataset through every backend, so that the first measured one is not cold. A
    * backend that fails here is not run again: the measured run would fail the same way.
    */
   private void warmUp(File runDir) {
      int n = Math.min(config_.numImages(), 24);
      for (Backend backend : config_.backends) {
         if (unusable_.containsKey(backend) || stop_.get()) {
            continue;
         }
         File dir = new File(runDir, "warmup-" + backend.key);
         runGuarded(backend, dir, n, Math.min(config_.timeoutSeconds, 60));
         deleteRecursively(dir);
      }
      System.gc();
   }

   /**
    * Combinations known not to work, so that they are reported and not attempted. (The others
    * that do not work fail with a message of their own, or run into the time limit.)
    */
   private static String knownNotToWork(Backend backend, PixelFormat format) {
      if (backend == Backend.NDTIFF && format == PixelFormat.GRAY32) {
         // The NDTiff library fails on its writing thread and the dataset never finishes.
         return "not supported: NDTiff can not store 32-bit (floating point) images";
      }
      return null;
   }

   /**
    * Runs one backend on a thread of its own, with a time limit: a backend that hangs (or
    * fails) is reported and remembered as unusable, and the others still run. A thread that
    * hangs can not be stopped; it is left behind, as a daemon thread.
    */
   private Result runGuarded(final Backend backend, final File dir, final int numImages,
                             int timeoutSeconds) {
      ExecutorService executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
         @Override
         public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "Datastore benchmark: " + backend.label);
            t.setDaemon(true);
            return t;
         }
      });
      Future<Result> run = executor.submit(new Callable<Result>() {
         @Override
         public Result call() throws Exception {
            return runOnce(backend, dir, numImages, config_.read);
         }
      });
      executor.shutdown();
      String failure;
      try {
         return run.get(timeoutSeconds, TimeUnit.SECONDS);
      } catch (TimeoutException e) {
         run.cancel(true);
         failure = "failed: not finished after " + timeoutSeconds + " s (option timeout)";
      } catch (ExecutionException e) {
         failure = "failed: " + e.getCause();
      } catch (InterruptedException e) {
         Thread.currentThread().interrupt();
         failure = "failed: interrupted";
      }
      unusable_.put(backend, failure);
      return failed(backend, failure);
   }

   private Storage createStorage(Backend backend, DefaultDatastore store, File dir,
                                 boolean write) throws IOException {
      String path = dir.getPath();
      switch (backend) {
         case RAM:
            return new StorageRAM(store);
         case SINGLEPLANE:
            return new StorageSinglePlaneTiffSeries(store, path, write);
         case MULTIPAGE:
            return new StorageMultipageTiff(null, store, path, write, false, true);
         case NDTIFF:
            return new NDTiffAdapter(store, path, write);
         case OME_ZARR:
            return new OMEZarrAdapter(store, path, write);
         case OME_BIGTIFF:
            return new OMEBigTiffAdapter(store, path, write);
         default:
            throw new IllegalStateException();
      }
   }

   /**
    * Writes the first {@code numImages} images of the dataset through one backend, and reads
    * them back if asked.
    */
   private Result runOnce(Backend backend, File dir, int numImages, boolean read)
         throws IOException {
      Result r = new Result();
      r.backend = backend;

      // The coordinates and metadata are prepared beforehand: producing them is the work of
      // the acquisition engine, not of the Datastore.
      List<Coords> coords = acquisitionOrder(numImages);
      List<Metadata> metadata = new ArrayList<>(numImages);
      for (int i = 0; i < numImages; i++) {
         metadata.add(metadata(i, coords.get(i)));
      }
      long[] putNanos = new long[numImages];

      DefaultDatastore store = new DefaultDatastore(null);
      final long start = System.nanoTime();
      store.setStorage(createStorage(backend, store, dir, true));
      store.setSummaryMetadata(summaryMetadata());
      for (int i = 0; i < numImages; i++) {
         Image image = new DefaultImage(framePool_[i % framePool_.length], config_.width,
               config_.height, config_.format.bytesPerPixel, config_.format.numComponents,
               coords.get(i), metadata.get(i));
         long before = System.nanoTime();
         store.putImage(image);
         putNanos[i] = System.nanoTime() - before;
      }
      final long allPut = System.nanoTime();
      store.freeze();
      if (backend != Backend.RAM) {
         store.close();
      }
      long finished = System.nanoTime();

      r.putSeconds = (allPut - start) / 1e9;
      r.finishSeconds = (finished - allPut) / 1e9;
      Arrays.sort(putNanos);
      r.putMedianMs = putNanos[numImages / 2] / 1e6;
      r.putP99Ms = putNanos[Math.min(numImages - 1, (int) Math.ceil(numImages * 0.99) - 1)]
            / 1e6;
      r.putMaxMs = putNanos[numImages - 1] / 1e6;

      if (backend == Backend.RAM) {
         r.bytesOnDisk = 0;
         r.numFiles = 0;
         if (read) {
            Image lastWritten = null;
            long readStart = System.nanoTime();
            for (Coords c : coords) {
               lastWritten = store.getImage(c);
            }
            r.openSeconds = 0;
            r.readSeconds = (System.nanoTime() - readStart) / 1e9;
            r.readBackCorrect = samePixels(lastWritten, numImages - 1);
         }
         store.close();
         return r;
      }

      long[] size = sizeOnDisk(dir);
      r.bytesOnDisk = size[0];
      r.numFiles = size[1];

      if (read) {
         DefaultDatastore readStore = new DefaultDatastore(null);
         long openStart = System.nanoTime();
         readStore.setStorage(createStorage(backend, readStore, dir, false));
         long opened = System.nanoTime();
         try {
            if (readStore.getNumImages() != numImages) {
               throw new IOException("Reopened dataset has " + readStore.getNumImages()
                     + " images, " + numImages + " were written");
            }
            Image image = null;
            for (Coords c : coords) {
               image = readStore.getImage(c);
               if (image == null) {
                  throw new IOException("No image at " + c + " in the reopened dataset");
               }
               image.getRawPixels();
            }
            r.openSeconds = (opened - openStart) / 1e9;
            r.readSeconds = (System.nanoTime() - opened) / 1e9;
            r.readBackCorrect = samePixels(image, numImages - 1);
         } finally {
            readStore.freeze();
            readStore.close();
         }
      }
      return r;
   }

   // ---------------------------------------------------------------------------------------
   // The synthetic acquisition
   // ---------------------------------------------------------------------------------------

   /** Time, then position, then slice, with the channel changing fastest. */
   private List<Coords> acquisitionOrder(int numImages) {
      List<Coords> coords = new ArrayList<>(numImages);
      outer:
      for (int t = 0; t < config_.time; t++) {
         for (int p = 0; p < config_.positions; p++) {
            for (int z = 0; z < config_.slices; z++) {
               for (int c = 0; c < config_.channels; c++) {
                  if (coords.size() == numImages) {
                     break outer;
                  }
                  coords.add(new DefaultCoords.Builder().timePoint(t).stagePosition(p)
                        .zSlice(z).channel(c).build());
               }
            }
         }
      }
      return coords;
   }

   private SummaryMetadata summaryMetadata() {
      String[] channelNames = new String[config_.channels];
      for (int c = 0; c < config_.channels; c++) {
         channelNames[c] = "Channel-" + c;
      }
      return new DefaultSummaryMetadata.Builder()
            .prefix("benchmark")
            .channelNames(channelNames)
            .zStepUm(0.5)
            .waitInterval(1000.0)
            .axisOrder(Coords.TIME_POINT, Coords.STAGE_POSITION, Coords.Z_SLICE, Coords.CHANNEL)
            .intendedDimensions(new DefaultCoords.Builder().timePoint(config_.time)
                  .stagePosition(config_.positions).zSlice(config_.slices)
                  .channel(config_.channels).build())
            .build();
   }

   private Metadata metadata(int index, Coords coords) {
      Metadata.Builder b = new DefaultMetadata.Builder()
            .pixelSizeUm(0.325)
            .bitDepth(config_.format == PixelFormat.GRAY16 ? 12
                  : config_.format == PixelFormat.GRAY32 ? 32 : 8);
      if (config_.metadata.equals("minimal")) {
         return b.build();
      }
      // What an acquisition attaches to every image, including the state of the devices.
      PropertyMap.Builder scope = PropertyMaps.builder();
      for (int device = 0; device < 12; device++) {
         for (int property = 0; property < 8; property++) {
            scope.putString("Device" + device + "-Property" + property,
                  "value-" + (index + device * property) % 97);
         }
      }
      return b.binning(1)
            .camera("Camera")
            .elapsedTimeMs(index * 33.3)
            .exposureMs(10.0)
            .imageNumber((long) index)
            .positionName("Pos" + coords.getStagePosition())
            .receivedTime("2026-01-01 12:00:00.000 +0000")
            .roi(new java.awt.Rectangle(0, 0, config_.width, config_.height))
            .xPositionUm(100.0 * coords.getStagePosition())
            .yPositionUm(-50.0 * coords.getStagePosition())
            .zPositionUm(0.5 * coords.getZ())
            .scopeData(scope.build())
            .generateUUID()
            .build();
   }

   /**
    * A few different frames, reused in turn. More than one, so that a backend can not gain
    * from consecutive images being identical; few, so that they take little memory.
    */
   private static Object[] makeFrames(Config c) {
      int numFrames = 4;
      Object[] frames = new Object[numFrames];
      Random random = new Random(20260101);
      int n = c.width * c.height;
      for (int f = 0; f < numFrames; f++) {
         double[] values = new double[n];
         if (!c.data.equals("zeros")) {
            // camera: a smooth signal with shot noise on an offset, in 12 bits (8 for 8-bit
            // images). noise: the full range of the pixel type, uniformly.
            double range = c.format == PixelFormat.GRAY16 || c.format == PixelFormat.GRAY32
                  ? 4095 : 255;
            double offset = range / 40;
            for (int y = 0; y < c.height; y++) {
               for (int x = 0; x < c.width; x++) {
                  double v;
                  if (c.data.equals("noise")) {
                     v = random.nextDouble() * (c.format == PixelFormat.GRAY16 ? 65535 : range);
                  } else {
                     double signal = range / 3 * (0.5 + 0.5 * Math.sin((x + 40.0 * f) / 90.0)
                           * Math.cos(y / 70.0));
                     v = offset + signal + random.nextGaussian() * Math.sqrt(signal + 4);
                  }
                  values[y * c.width + x] = Math.max(0, v);
               }
            }
         }
         frames[f] = toPixels(values, c.format);
      }
      return frames;
   }

   private static Object toPixels(double[] values, PixelFormat format) {
      int n = values.length;
      switch (format) {
         case GRAY8: {
            byte[] px = new byte[n];
            for (int i = 0; i < n; i++) {
               px[i] = (byte) Math.min(255, Math.round(values[i]));
            }
            return px;
         }
         case GRAY16: {
            short[] px = new short[n];
            for (int i = 0; i < n; i++) {
               px[i] = (short) Math.min(65535, Math.round(values[i]));
            }
            return px;
         }
         case GRAY32: {
            float[] px = new float[n];
            for (int i = 0; i < n; i++) {
               px[i] = (float) values[i];
            }
            return px;
         }
         default: { // RGB32: blue, green, red, unused
            byte[] px = new byte[4 * n];
            for (int i = 0; i < n; i++) {
               int v = (int) Math.min(255, Math.round(values[i]));
               px[4 * i] = (byte) v;
               px[4 * i + 1] = (byte) (v / 2);
               px[4 * i + 2] = (byte) (255 - v);
            }
            return px;
         }
      }
   }

   /** Whether an image read back has the pixels that were written at that index. */
   private boolean samePixels(Image image, int index) {
      if (image == null) {
         return false;
      }
      Object expected = framePool_[index % framePool_.length];
      Object actual = image.getRawPixels();
      if (expected instanceof byte[] && actual instanceof byte[]) {
         return Arrays.equals((byte[]) expected, (byte[]) actual);
      } else if (expected instanceof short[] && actual instanceof short[]) {
         return Arrays.equals((short[]) expected, (short[]) actual);
      } else if (expected instanceof float[] && actual instanceof float[]) {
         return Arrays.equals((float[]) expected, (float[]) actual);
      }
      return false;
   }

   // ---------------------------------------------------------------------------------------
   // Reporting
   // ---------------------------------------------------------------------------------------

   private static double median(List<Double> values) {
      List<Double> sorted = new ArrayList<>(values);
      Collections.sort(sorted);
      int n = sorted.size();
      return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
   }

   /** The median over the repeats of one measure of the runs that succeeded. */
   private interface Measure {
      double of(Result r);
   }

   private static double medianOf(List<Result> runs, Measure measure) {
      List<Double> values = new ArrayList<>();
      for (Result r : runs) {
         if (r.failure == null) {
            values.add(measure.of(r));
         }
      }
      return values.isEmpty() ? Double.NaN : median(values);
   }

   private static String firstFailure(List<Result> runs) {
      for (Result r : runs) {
         if (r.failure != null) {
            return r.failure;
         }
      }
      return null;
   }

   private static final Measure WRITE = new Measure() {
      @Override
      public double of(Result r) {
         return r.writeSeconds();
      }
   };
   private static final Measure PUT = new Measure() {
      @Override
      public double of(Result r) {
         return r.putSeconds;
      }
   };
   private static final Measure FINISH = new Measure() {
      @Override
      public double of(Result r) {
         return r.finishSeconds;
      }
   };
   private static final Measure PUT_MEDIAN = new Measure() {
      @Override
      public double of(Result r) {
         return r.putMedianMs;
      }
   };
   private static final Measure PUT_P99 = new Measure() {
      @Override
      public double of(Result r) {
         return r.putP99Ms;
      }
   };
   private static final Measure PUT_MAX = new Measure() {
      @Override
      public double of(Result r) {
         return r.putMaxMs;
      }
   };
   private static final Measure DISK = new Measure() {
      @Override
      public double of(Result r) {
         return r.bytesOnDisk;
      }
   };
   private static final Measure FILES = new Measure() {
      @Override
      public double of(Result r) {
         return r.numFiles;
      }
   };
   private static final Measure OPEN = new Measure() {
      @Override
      public double of(Result r) {
         return r.openSeconds;
      }
   };
   private static final Measure READ = new Measure() {
      @Override
      public double of(Result r) {
         return r.readSeconds;
      }
   };

   private void report(Map<Backend, List<Result>> results) {
      final int n = config_.numImages();
      final double megabytes = n * config_.imageBytes() / 1e6;
      out_.accept(config_.repeats > 1
            ? "Results (median of " + config_.repeats + " runs):" : "Results:");
      out_.accept("");
      out_.accept(String.format(Locale.US, "%-22s %8s %8s %8s %8s %8s | %8s %8s %8s | %9s %6s",
            "WRITING", "write s", "images/s", "MB/s", "put s", "finish s",
            "put ms", "p99 ms", "max ms", "on disk", "files"));
      for (Map.Entry<Backend, List<Result>> e : results.entrySet()) {
         List<Result> runs = e.getValue();
         double write = medianOf(runs, WRITE);
         if (Double.isNaN(write)) {
            out_.accept(String.format(Locale.US, "%-22s %s", e.getKey().label,
                  firstFailure(runs)));
            continue;
         }
         double disk = medianOf(runs, DISK);
         out_.accept(String.format(Locale.US,
               "%-22s %8.2f %8.1f %8.1f %8.2f %8.2f | %8.2f %8.2f %8.1f | %9s %6.0f%s",
               e.getKey().label, write, n / write, megabytes / write,
               medianOf(runs, PUT), medianOf(runs, FINISH),
               medianOf(runs, PUT_MEDIAN), medianOf(runs, PUT_P99), medianOf(runs, PUT_MAX),
               e.getKey() == Backend.RAM ? "-" : megabytes((long) disk),
               medianOf(runs, FILES),
               firstFailure(runs) != null ? "  (some runs failed: " + firstFailure(runs) + ")"
                     : ""));
      }
      if (config_.read) {
         out_.accept("");
         out_.accept(String.format(Locale.US, "%-22s %8s %8s %8s %8s   %s",
               "READING", "open s", "read s", "images/s", "MB/s", "pixels"));
         for (Map.Entry<Backend, List<Result>> e : results.entrySet()) {
            List<Result> runs = e.getValue();
            double readSeconds = medianOf(runs, READ);
            if (Double.isNaN(readSeconds)) {
               continue;
            }
            boolean correct = true;
            for (Result r : runs) {
               correct &= r.failure != null || r.readBackCorrect;
            }
            out_.accept(String.format(Locale.US, "%-22s %8.2f %8.2f %8.1f %8.1f   %s",
                  e.getKey().label, medianOf(runs, OPEN), readSeconds, n / readSeconds,
                  megabytes / readSeconds, correct ? "as written" : "DIFFERENT FROM WRITTEN"));
         }
      }
      out_.accept("");
      out_.accept("write s: first image until the dataset is closed. put s: handing over the "
            + "images;");
      out_.accept("finish s: the remainder. put ms / p99 / max: time to hand over one image "
            + "(median,");
      out_.accept("99th percentile, longest). Reading is mostly from the operating system's "
            + "file cache.");
   }

   private void appendCsv(Map<Backend, List<Result>> results, File runDir) throws IOException {
      Path csv = config_.csv.toPath();
      List<String> lines = new ArrayList<>();
      if (!Files.exists(csv)) {
         lines.add("timestamp,label,os,arch,processors,java,max_heap_mb,file_system,backend,"
               + "run,width,height,type,time,positions,slices,channels,images,dataset_mb,"
               + "data,metadata,status,write_s,write_images_per_s,write_mb_per_s,put_s,"
               + "finish_s,put_median_ms,put_p99_ms,put_max_ms,disk_mb,files,open_s,read_s,"
               + "read_images_per_s,read_mb_per_s,read_back_correct");
      }
      String timestamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
      int n = config_.numImages();
      double megabytes = n * config_.imageBytes() / 1e6;
      String common = csvField(timestamp) + "," + csvField(config_.label) + ","
            + csvField(System.getProperty("os.name")) + ","
            + csvField(System.getProperty("os.arch")) + ","
            + Runtime.getRuntime().availableProcessors() + ","
            + csvField(System.getProperty("java.version")) + ","
            + Runtime.getRuntime().maxMemory() / (1024 * 1024) + ","
            + csvField(fileSystem(runDir.getParentFile()));
      for (Map.Entry<Backend, List<Result>> e : results.entrySet()) {
         int run = 0;
         for (Result r : e.getValue()) {
            run++;
            StringBuilder line = new StringBuilder(common);
            line.append(',').append(e.getKey().key).append(',').append(run)
                  .append(',').append(config_.width).append(',').append(config_.height)
                  .append(',').append(config_.format.key).append(',').append(config_.time)
                  .append(',').append(config_.positions).append(',').append(config_.slices)
                  .append(',').append(config_.channels).append(',').append(n)
                  .append(',').append(String.format(Locale.US, "%.1f", megabytes))
                  .append(',').append(config_.data).append(',').append(config_.metadata);
            if (r.failure != null) {
               line.append(',').append(csvField(r.failure)).append(",,,,,,,,,,,,,,,");
            } else {
               double w = r.writeSeconds();
               line.append(",ok").append(String.format(Locale.US,
                     ",%.3f,%.2f,%.2f,%.3f,%.3f,%.3f,%.3f,%.3f,%.1f,%d",
                     w, n / w, megabytes / w, r.putSeconds, r.finishSeconds, r.putMedianMs,
                     r.putP99Ms, r.putMaxMs, r.bytesOnDisk / 1e6, r.numFiles));
               if (r.readSeconds >= 0) {
                  line.append(String.format(Locale.US, ",%.3f,%.3f,%.2f,%.2f,%s",
                        r.openSeconds, r.readSeconds, n / r.readSeconds,
                        megabytes / r.readSeconds, r.readBackCorrect));
               } else {
                  line.append(",,,,,");
               }
            }
            lines.add(line.toString());
         }
      }
      Files.write(csv, lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
   }

   private static String csvField(String value) {
      return value.contains(",") || value.contains("\"")
            ? "\"" + value.replace("\"", "\"\"") + "\"" : value;
   }

   // ---------------------------------------------------------------------------------------
   // Small helpers
   // ---------------------------------------------------------------------------------------

   private static String megabytes(long bytes) {
      return bytes >= 10e9 ? String.format(Locale.US, "%.1f GB", bytes / 1e9)
            : String.format(Locale.US, "%.0f MB", bytes / 1e6);
   }

   private static String hostName() {
      try {
         return InetAddress.getLocalHost().getHostName();
      } catch (Exception e) {
         return "unknown";
      }
   }

   private static String fileSystem(File dir) {
      try {
         FileStore store = Files.getFileStore(dir.toPath());
         return store.type() + " " + store;
      } catch (IOException | RuntimeException e) {
         return "unknown file system";
      }
   }

   /** Total size in bytes and number of the files under a directory. */
   private static long[] sizeOnDisk(File dir) throws IOException {
      final long[] size = new long[2];
      if (!dir.exists()) {
         return size;
      }
      try (Stream<Path> files = Files.walk(dir.toPath())) {
         files.filter(new java.util.function.Predicate<Path>() {
            @Override
            public boolean test(Path p) {
               return Files.isRegularFile(p);
            }
         }).forEach(new Consumer<Path>() {
            @Override
            public void accept(Path p) {
               size[0] += p.toFile().length();
               size[1]++;
            }
         });
      }
      return size;
   }

   private static void deleteRecursively(File file) {
      File[] children = file.listFiles();
      if (children != null) {
         for (File child : children) {
            deleteRecursively(child);
         }
      }
      file.delete();
   }
}
