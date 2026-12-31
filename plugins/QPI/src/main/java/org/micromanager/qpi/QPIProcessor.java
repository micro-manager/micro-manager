package org.micromanager.qpi;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;
import org.jtransforms.fft.FloatFFT_2D;
import org.micromanager.PropertyMap;
import org.micromanager.PropertyMaps;
import org.micromanager.Studio;
import org.micromanager.data.Coords;
import org.micromanager.data.Datastore;
import org.micromanager.data.Image;
import org.micromanager.data.Metadata;
import org.micromanager.data.Processor;
import org.micromanager.data.ProcessorContext;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.data.internal.DefaultImage;
import org.micromanager.data.internal.PixelType;
import org.micromanager.data.internal.PropertyKey;

/**
 * Passes all images through unchanged and, for each complete brightfield
 * z-stack, writes quantitative phase to a separate datastore: one image per
 * stack in 2D mode, a volume with the slices of the stack in 3D mode.
 *
 * <p>The reconstruction runs on its own thread.  In 2D mode each slice is
 * folded into a running spectrum when it arrives, so stacks are never held in
 * memory.  In 3D mode the stack is collected and reconstructed as a whole,
 * which takes much more memory and time.</p>
 *
 * <p>When asked for in the settings and possible on this computer, stacks are
 * reconstructed on an NVIDIA GPU (see {@link CudaPhase}).  Stacks are then
 * collected in 2D mode as well.  Should the GPU fail, the stack at hand and
 * all later ones are reconstructed on the CPU.</p>
 */
class QPIProcessor implements Processor {
   /** Images waiting for reconstruction before the acquisition is held up. */
   private static final int QUEUE_CAPACITY = 32;
   private static final long CLEANUP_TIMEOUT_MINUTES = 10;

   private final PropertyMap settings_;
   private final Studio studio_;
   private final QPIFactory factory_;
   private final QPIOutputManager outputManager_;
   private final ThreadPoolExecutor executor_;

   // Set from the summary metadata; read by the worker thread.
   private volatile SummaryMetadata summary_;
   private volatile boolean disabled_ = false;

   // The fields below are used by the worker thread only.
   private boolean initialized_ = false;
   private int nSlices_;
   private int width_;
   private int height_;
   /** Channel index to process, or -1 for all channels. */
   private int channelIndex_ = -1;
   private List<String> outputChannelNames_;
   private float[][] filter_;
   private FloatFFT_2D fft_;
   private Datastore store_;
   private final Map<Coords, PhaseTransferFunction2D.Accumulator> accumulators_ =
         new HashMap<>();
   // 3D mode.
   private boolean threeD_ = false;
   private int zPadding_;
   private double regularization_;
   private double rolloff_;
   private float[][] transferFunction3D_;
   private final Map<Coords, Stack> stacks_ = new HashMap<>();
   // GPU.  Closed by cleanup(), after the worker thread has stopped.
   private CudaPhase cuda_;
   /** Whether whole stacks are collected, rather than folding slices in on arrival. */
   private boolean collectStacks_ = false;

   /** The slices of one z-stack collected so far. */
   private static final class Stack {
      final float[][] slices;
      final Coords[] coords;
      final Metadata[] metadata;
      int count = 0;

      Stack(int nSlices) {
         slices = new float[nSlices][];
         coords = new Coords[nSlices];
         metadata = new Metadata[nSlices];
      }
   }

   QPIProcessor(PropertyMap settings, Studio studio, QPIFactory factory,
                QPIOutputManager outputManager) {
      settings_ = settings;
      studio_ = studio;
      factory_ = factory;
      outputManager_ = outputManager;
      // One worker thread and a bounded queue: when reconstruction can not keep
      // up, submitting blocks, which slows the pipeline down instead of
      // accumulating images without limit.
      executor_ = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(QUEUE_CAPACITY),
            r -> {
               Thread t = new Thread(r, "QPI reconstruction");
               t.setDaemon(true);
               return t;
            },
            (r, executor) -> {
               try {
                  executor.getQueue().put(r);
               } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
               }
            });
   }

   @Override
   public SummaryMetadata processSummaryMetadata(SummaryMetadata summary) {
      summary_ = summary;
      return summary;
   }

   @Override
   public void processImage(Image image, ProcessorContext context) {
      context.outputImage(image);
      if (disabled_ || executor_.isShutdown()) {
         return;
      }
      if (summary_ == null) {
         summary_ = context.getSummaryMetadata();
      }
      if (image.getNumComponents() != 1
            || !(image.getBytesPerPixel() == 1 || image.getBytesPerPixel() == 2)) {
         return;
      }
      executor_.execute(() -> {
         try {
            handleImage(image);
         } catch (Throwable t) { // includes OutOfMemoryError
            disable("QPI: reconstruction failed and is switched off for this acquisition: "
                  + t, t);
         }
      });
   }

   /** Reports a problem once and stops reconstructing; images still pass through. */
   private void disable(String message, Throwable t) {
      if (!disabled_) {
         disabled_ = true;
         accumulators_.clear();
         stacks_.clear();
         if (t != null) {
            studio_.logs().logError(t instanceof Exception
                  ? (Exception) t : new RuntimeException(t), message);
         }
         studio_.logs().showError(message);
      }
   }

   /**
    * Switches reconstruction off before telling the user why, so that the
    * acquisition is not held up while the message is on screen.
    *
    * @return false, for use in initialize()
    */
   private boolean fail(String message) {
      disabled_ = true;
      studio_.logs().showError(message);
      return false;
   }

   private void handleImage(Image image) throws IOException {
      if (disabled_) {
         return;
      }
      if (!initialized_) {
         initialized_ = true;
         if (!initialize(image)) {
            disabled_ = true;
            return;
         }
      }
      final Coords coords = image.getCoords();
      if (channelIndex_ >= 0 && coords.getC() != channelIndex_) {
         return;
      }
      if (image.getWidth() != width_ || image.getHeight() != height_) {
         return;
      }
      final int z = coords.getZ();
      if (z < 0 || z >= nSlices_) {
         return;
      }
      final Coords key = coords.copyRemovingAxes(Coords.Z);
      if (collectStacks_) {
         Stack stack = stacks_.get(key);
         if (stack == null) {
            stack = new Stack(nSlices_);
            stacks_.put(key, stack);
         }
         if (stack.slices[z] != null) {
            throw new IllegalStateException("Slice " + z + " was already added");
         }
         stack.slices[z] = toFloat(image);
         stack.coords[z] = coords;
         stack.metadata[z] = image.getMetadata();
         stack.count++;
         if (stack.count == nSlices_) {
            stacks_.remove(key);
            if (threeD_) {
               final float[][] phase = reconstruct3D(stack.slices);
               for (int i = 0; i < nSlices_ && !disabled_; i++) {
                  outputPhase(phase[i], stack.coords[i], stack.metadata[i]);
               }
            } else {
               outputPhase(reconstruct2D(stack.slices), key, image.getMetadata());
            }
         }
         return;
      }
      PhaseTransferFunction2D.Accumulator acc = accumulators_.get(key);
      if (acc == null) {
         acc = new PhaseTransferFunction2D.Accumulator(filter_, height_, width_, fft_);
         accumulators_.put(key, acc);
      }
      acc.addSlice(z, toFloat(image));
      if (acc.isComplete()) {
         accumulators_.remove(key);
         outputPhase(acc.finish(), key, image.getMetadata());
      }
   }

   /** Reconstructs a complete stack in 2D mode: on the GPU, or else on the CPU. */
   private float[] reconstruct2D(float[][] slices) {
      if (cuda_ != null) {
         try {
            return cuda_.reconstruct2D(slices);
         } catch (IOException | RuntimeException | LinkageError e) {
            cudaFailed(e);
         }
      }
      final PhaseTransferFunction2D.Accumulator acc =
            new PhaseTransferFunction2D.Accumulator(filter_, height_, width_, fft_);
      for (int z = 0; z < slices.length; z++) {
         acc.addSlice(z, slices[z]);
      }
      return acc.finish();
   }

   /** Reconstructs a complete stack in 3D mode: on the GPU, or else on the CPU. */
   private float[][] reconstruct3D(float[][] slices) {
      if (cuda_ != null) {
         try {
            return cuda_.reconstruct3D(slices);
         } catch (IOException | RuntimeException | LinkageError e) {
            cudaFailed(e);
         }
      }
      return PhaseTransferFunction3D.applyInverse(slices, transferFunction3D_, height_,
            width_, zPadding_, regularization_, rolloff_);
   }

   /**
    * Prepares reconstruction on the GPU.  When that is not possible, the reason is
    * logged and the CPU is used.
    */
   private void openCuda() {
      if (!CudaPhase.isAvailable()) {
         studio_.logs().logMessage("QPI: CUDA not available ("
               + CudaPhase.unavailableReason() + "), using the CPU.");
         return;
      }
      try {
         final int device = CudaPhase.deviceIndex(
               settings_.getString(QPIPlugin.CUDA_DEVICE, null));
         cuda_ = threeD_
               ? CudaPhase.forPhase3D(device, transferFunction3D_, height_, width_,
                     zPadding_, regularization_, rolloff_, true)
               : CudaPhase.forPhase2D(device, filter_, height_, width_, true);
         collectStacks_ = true;
         studio_.logs().logMessage("QPI: using CUDA on " + cuda_.description());
      } catch (IOException | RuntimeException | LinkageError e) {
         studio_.logs().logMessage("QPI: CUDA can not be used (" + e.getMessage()
               + "), using the CPU.");
      }
   }

   /** Gives up on the GPU for the rest of this acquisition. */
   private void cudaFailed(Throwable t) {
      studio_.logs().logError(t instanceof Exception ? (Exception) t : new RuntimeException(t),
            "QPI: reconstruction with CUDA failed, continuing on the CPU.");
      closeCuda();
   }

   private void closeCuda() {
      final CudaPhase cuda = cuda_;
      cuda_ = null;
      if (cuda != null) {
         try {
            cuda.close();
         } catch (RuntimeException | LinkageError e) {
            studio_.logs().logError(e instanceof Exception
                  ? (Exception) e : new RuntimeException(e), "QPI: closing CUDA failed.");
         }
      }
   }

   /**
    * Reads the acquisition and plugin settings, and prepares the inverse
    * filter.  Runs on the worker thread when the first image arrives.
    *
    * @return false when there is nothing to reconstruct; the reason has been
    *         logged or shown.
    */
   private boolean initialize(Image image) {
      final SummaryMetadata summary = summary_;
      if (summary == null) {
         studio_.logs().logMessage("QPI: no summary metadata, not reconstructing.");
         return false;
      }
      nSlices_ = summary.getIntendedDimensions().getZ();
      if (nSlices_ < 2) {
         // Snap, live, or an acquisition without z-stack: nothing to do.
         studio_.logs().logMessage("QPI: no z-stack, not reconstructing.");
         return false;
      }
      width_ = image.getWidth();
      height_ = image.getHeight();

      // Pixel size and z step always come from the acquisition itself.
      final Double pixelSizeFromImage = image.getMetadata().getPixelSizeUm();
      final double pixelSizeUm = pixelSizeFromImage == null ? 0.0 : pixelSizeFromImage;
      if (!(pixelSizeUm > 0.0)) {
         return fail("The images have no pixel size, which the QPI plugin needs.\n"
               + "Please run the pixel size calibration (Devices > Pixel Size Calibration)"
               + " before using the QPI plugin.");
      }

      // The sign of the z step tells in which direction the stage moved, which
      // sets the sign of the phase contrast.  Folding it into the "invert"
      // setting makes that setting independent of the acquisition direction.
      boolean invert = settings_.getBoolean(QPIPlugin.INVERT_PHASE_CONTRAST, false);
      final Double zStepFromSummary = summary.getZStepUm();
      double zStepUm = zStepFromSummary == null ? 0.0 : zStepFromSummary;
      if (zStepUm < 0.0) {
         zStepUm = -zStepUm;
         invert = !invert;
      }
      if (!(zStepUm > 0.0)) {
         return fail("QPI: the acquisition does not record its z step,"
               + " so phase can not be reconstructed.");
      }

      // Channel selection.
      final String channel = settings_.getString(QPIPlugin.CHANNEL, "");
      List<String> channelNames = summary.getChannelNameList();
      if (channelNames == null) {
         channelNames = Collections.emptyList();
      }
      channelIndex_ = -1;
      if (!channel.isEmpty()) {
         channelIndex_ = channelNames.indexOf(channel);
         if (channelIndex_ < 0 && channelNames.size() > 1) {
            return fail("QPI: channel \"" + channel
                  + "\" is not part of this acquisition.");
         }
         // With a single (possibly unnamed) channel there is no ambiguity:
         // process it, whatever it is called.
      }
      threeD_ = QPIPlugin.MODE_3D.equals(
            settings_.getString(QPIPlugin.MODE, QPIPlugin.MODE_2D));
      final String phaseName = threeD_ ? "Phase3D" : "Phase2D";
      outputChannelNames_ = new ArrayList<>();
      if (channelIndex_ >= 0 || channelNames.size() <= 1) {
         outputChannelNames_.add(phaseName);
      } else {
         for (String name : channelNames) {
            outputChannelNames_.add(phaseName + "-" + name);
         }
      }

      final double naObjective = settings_.getDouble(QPIPlugin.NA_OBJECTIVE,
            QPIPlugin.DEFAULT_NA_OBJECTIVE);
      final double naCondenser = settings_.getDouble(QPIPlugin.NA_CONDENSER,
            QPIPlugin.DEFAULT_NA_CONDENSER);
      regularization_ = settings_.getDouble(QPIPlugin.REGULARIZATION,
            QPIPlugin.DEFAULT_REGULARIZATION);
      rolloff_ = settings_.getDouble(QPIPlugin.APODIZATION_ROLLOFF, 0.0);
      // The 2D model wants the in-focus slice relative to the middle slice
      // (index nSlices / 2, counting from 0).  The 3D model does not use it.
      final double inFocusSlice = threeD_
            ? 0.0 : settings_.getDouble(QPIPlugin.IN_FOCUS_SLICE, 0.0);
      if (inFocusSlice < 0.0 || inFocusSlice > nSlices_) {
         return fail("QPI: the in-focus slice is set to "
               + (inFocusSlice == Math.rint(inFocusSlice)
                     ? Long.toString((long) inFocusSlice) : Double.toString(inFocusSlice))
               + ", but the z-stacks of this acquisition have " + nSlices_ + " slices.\n"
               + "Please correct the in-focus slice in the QPI settings.");
      }
      final double zFocusOffset = inFocusSlice > 0.0
            ? inFocusSlice - 1.0 - (nSlices_ / 2) : 0.0;
      final PhaseTransferFunction2D.Parameters parameters;
      try {
         parameters = new PhaseTransferFunction2D.Parameters(height_, width_, nSlices_,
               pixelSizeUm, zStepUm,
               settings_.getDouble(QPIPlugin.WAVELENGTH_NM,
                     QPIPlugin.DEFAULT_WAVELENGTH_NM) / 1000.0,
               settings_.getDouble(QPIPlugin.REFRACTIVE_INDEX,
                     QPIPlugin.DEFAULT_REFRACTIVE_INDEX),
               naObjective, naCondenser,
               zFocusOffset, invert, 0.0, 0.0);
         if (naCondenser >= naObjective) {
            studio_.logs().logMessage("QPI: condenser NA is not smaller than objective NA; "
                  + "using " + PhaseTransferFunction2D.effectiveIlluminationNa(
                        naCondenser, naObjective) + " as condenser NA.");
         }
         if (threeD_) {
            zPadding_ = (int) Math.round(settings_.getDouble(QPIPlugin.Z_PADDING, 0.0));
            if (zPadding_ < 0) {
               return fail("QPI: the z padding can not be negative.");
            }
            if (!factory_.hasTransferFunction3D(parameters, zPadding_)) {
               // Check before allocating: running out of memory half-way would
               // leave the whole application short of memory.
               final String problem = memoryProblem(parameters, zPadding_);
               if (problem != null) {
                  return fail(problem);
               }
            }
            transferFunction3D_ = factory_.getTransferFunction3D(parameters, zPadding_);
         } else {
            filter_ = factory_.getFilter(parameters, regularization_, rolloff_);
            fft_ = new FloatFFT_2D(height_, width_);
         }
      } catch (IllegalArgumentException e) {
         return fail("QPI: " + e.getMessage());
      }
      collectStacks_ = threeD_;
      if (settings_.getBoolean(QPIPlugin.USE_CUDA, false)) {
         openCuda();
      }
      studio_.logs().logMessage(String.format(
            "QPI: reconstructing " + (threeD_ ? "3D" : "2D")
                  + " phase from %d-slice stacks, pixel size %.4g um, z step %.4g um"
                  + " (axial Nyquist %.3g um)", nSlices_, pixelSizeUm, zStepUm,
            PhaseTransferFunction2D.axialNyquist(parameters.wavelengthUm,
                  parameters.naDetection, parameters.refractiveIndex)));
      return true;
   }

   /**
    * Compares the memory a 3D reconstruction needs with what is free.
    *
    * @return a message for the user, or null when there is enough memory
    */
   private static String memoryProblem(PhaseTransferFunction2D.Parameters parameters,
                                       int zPadding) {
      final long needed = PhaseTransferFunction3D.estimateMemoryBytes(parameters, zPadding);
      final Runtime runtime = Runtime.getRuntime();
      long available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory());
      if (needed > available) {
         // Unreferenced data, such as a transfer function of previous
         // settings, still counts as used until it is collected.
         System.gc();
         available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory());
      }
      if (needed <= available) {
         return null;
      }
      final double gb = 1024.0 * 1024.0 * 1024.0;
      return String.format("QPI: not enough memory for a 3D reconstruction of %d slices of"
            + " %d x %d pixels:\nabout %.1f GB is needed and %.1f GB is free.\n"
            + "Use a smaller region of interest or fewer slices, or give Micro-Manager"
            + " more memory\n(Edit > Options > Memory & Threads in the ImageJ window).",
            parameters.nSlices, parameters.width, parameters.height,
            needed / gb, available / gb);
   }

   /** Converts 8 or 16 bit grayscale pixels to float. */
   static float[] toFloat(Image image) {
      final Object raw = image.getRawPixels();
      final float[] result;
      if (raw instanceof short[]) {
         final short[] pixels = (short[]) raw;
         result = new float[pixels.length];
         for (int i = 0; i < pixels.length; i++) {
            result[i] = pixels[i] & 0xffff;
         }
      } else if (raw instanceof byte[]) {
         final byte[] pixels = (byte[]) raw;
         result = new float[pixels.length];
         for (int i = 0; i < pixels.length; i++) {
            result[i] = pixels[i] & 0xff;
         }
      } else {
         throw new IllegalArgumentException("Unsupported pixel type");
      }
      return result;
   }

   /**
    * Writes one phase image to the output datastore, creating it when needed.
    *
    * @param phase pixels
    * @param imageCoords coordinates of the input: those of the stack (without
    *        z) in 2D mode, those of the corresponding slice in 3D mode
    * @param inputMetadata metadata of the input image to copy
    */
   private void outputPhase(float[] phase, Coords imageCoords, Metadata inputMetadata)
         throws IOException {
      if (store_ == null) {
         store_ = outputManager_.createStoreAndDisplay(settings_, summary_,
               outputChannelNames_, threeD_ ? nSlices_ : 0);
         if (store_ == null) {
            disabled_ = true;
            return;
         }
      }
      Coords coords = imageCoords;
      if (channelIndex_ >= 0) {
         coords = coords.copyBuilder().c(0).build();
      }
      PropertyMap format = PropertyMaps.builder()
            .putInteger(PropertyKey.WIDTH.key(), width_)
            .putInteger(PropertyKey.HEIGHT.key(), height_)
            .putString(PropertyKey.PIXEL_TYPE.key(), PixelType.GRAY32.toString())
            .build();
      store_.putImage(new DefaultImage(phase, format, coords,
            inputMetadata.copyBuilderWithNewUUID().build()));
   }

   @Override
   public void cleanup(ProcessorContext context) {
      executor_.shutdown();
      try {
         if (!executor_.awaitTermination(CLEANUP_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
            studio_.logs().logError("QPI: reconstruction did not finish in time.");
            executor_.shutdownNow();
         }
      } catch (InterruptedException e) {
         executor_.shutdownNow();
         Thread.currentThread().interrupt();
      }
      // The worker has stopped, so its fields can be used here.
      if (!accumulators_.isEmpty() || !stacks_.isEmpty()) {
         studio_.logs().logMessage("QPI: " + (accumulators_.size() + stacks_.size())
               + " incomplete z-stack(s) were not reconstructed.");
         accumulators_.clear();
         stacks_.clear();
      }
      closeCuda();
      filter_ = null;
      transferFunction3D_ = null;
      final Datastore store = store_;
      if (store != null) {
         try {
            store.freeze();
            if (store.getNumImages() == 0) {
               SwingUtilities.invokeLater(() -> {
                  outputManager_.closeViewerFor(store);
                  studio_.displays().closeDisplaysFor(store);
                  try {
                     store.close();
                  } catch (IOException e) {
                     studio_.logs().logError(e);
                  }
               });
            }
         } catch (IOException e) {
            studio_.logs().logError(e);
         }
      }
   }
}
