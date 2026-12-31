package org.micromanager.deskew;

import java.io.IOException;
import java.text.ParseException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import javax.swing.SwingUtilities;
import net.imglib2.realtransform.AffineTransform3D;
import org.micromanager.PropertyMap;
import org.micromanager.PropertyMaps;
import org.micromanager.Studio;
import org.micromanager.cuda.CudaException;
import org.micromanager.data.Coords;
import org.micromanager.data.Datastore;
import org.micromanager.data.Image;
import org.micromanager.data.Processor;
import org.micromanager.data.ProcessorContext;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.data.internal.DefaultImage;
import org.micromanager.data.internal.PixelType;
import org.micromanager.data.internal.PropertyKey;
import org.micromanager.internal.utils.NumberUtils;


/**
 * Implements deskewing on NVIDIA GPUs using CUDA.
 *
 * <p>Does the same as {@link CliJDeskewProcessor}: one affine transform that shears, scales
 * and rotates the stack, followed by optional projections.  The geometry is identical; pixel
 * values can differ slightly, since OpenCL interpolates in hardware with limited precision
 * (see CudaVersusCliJTest).  Only create this processor when
 * {@link CudaDeskew#isAvailable()} is true.
 */
public class CudaDeskewProcessor implements Processor {
   // steps that are timed, for the debug log
   private static final String TRANSFORM = "transform";
   private static final String PROJECTIONS = "projections";
   private static final String DOWNLOAD = "volume download";
   private static final String STORING = "storing";

   private final Studio studio_;
   private final Double theta_;
   private final boolean doFullVolume_;
   private final boolean doXYProjections_;
   private final String xyProjectionMode_;
   private final boolean doOrthogonalProjections_;
   private final String orthogonalProjectionsMode_;
   private final boolean keepOriginals_;
   private final DeskewAcqManager deskewAcqManager_;
   private final PropertyMap settings_;
   private final int deviceIndex_;
   private final Map<Coords, InputStack> stacks_ = new HashMap<>();
   // kinds of errors that were already shown to the user, see reportError()
   private final Set<String> reportedErrors_ = new HashSet<>();
   private CudaDeskew cuda_;
   private Datastore fullVolumeStore_;
   private Datastore xyProjectionStore_;
   private Datastore orthogonalStore_;
   private SummaryMetadata inputSummaryMetadata_;

   /**
    * Implements deskewing using CUDA on the GPU.
    *
    * @param studio Always present Studio object
    * @param deskewAcqManager Parent DeskewAcqManager
    * @param settings PropertyMap with settings
    * @throws ParseException if angle is not a valid number
    * @throws IOException if CUDA can not be used.  Nothing is held on to in that case.
    */
   public CudaDeskewProcessor(Studio studio, DeskewAcqManager deskewAcqManager,
                              PropertyMap settings) throws ParseException, IOException {
      studio_ = studio;
      settings_ = settings;
      // this can throw a ParseException if the angle is not a valid number
      theta_ = Math.toRadians(NumberUtils.displayStringToDouble(settings_.getString(
               DeskewFrame.DEGREE, "60.0")));
      if (theta_ == 0.0) {
         studio_.logs().showError("Can not deskew LighSheet data with an angle of 0.0 degrees");
      }
      doFullVolume_ = settings_.getBoolean(DeskewFrame.FULL_VOLUME, true);
      doXYProjections_ = settings_.getBoolean(DeskewFrame.XY_PROJECTION, false);
      xyProjectionMode_ = settings_.getString(DeskewFrame.XY_PROJECTION_MODE,
               DeskewFrame.MAX);
      doOrthogonalProjections_ = settings_.getBoolean(DeskewFrame.ORTHOGONAL_PROJECTIONS,
               false);
      orthogonalProjectionsMode_ = settings_.getString(
               DeskewFrame.ORTHOGONAL_PROJECTIONS_MODE, DeskewFrame.MAX);
      keepOriginals_ = settings_.getBoolean(DeskewFrame.KEEP_ORIGINAL, true);
      deskewAcqManager_ = deskewAcqManager;

      deviceIndex_ = CudaDeskew.deviceIndex(settings_.getString(DeskewFrame.CUDA_DEVICE, null));
      // shared instance, that keeps the output volume on the GPU between acquisitions
      cuda_ = CudaDeskew.acquire(deviceIndex_);
      studio_.logs().logMessage("Deskew: using CUDA on " + cuda_.deviceName());
   }

   @Override
   public SummaryMetadata processSummaryMetadata(SummaryMetadata source) {
      inputSummaryMetadata_ = source;
      return source;
   }

   @Override
   public void processImage(Image image, ProcessorContext context) {
      if (inputSummaryMetadata_ == null) { // seems possible in asynchronous context
         inputSummaryMetadata_ = context.getSummaryMetadata();
      }
      if (cuda_ != null && isSupported(image)) {
         Coords coordsNoZPossiblyNoT = image.getCoords().copyRemovingAxes(Coords.Z);
         if (settings_.getString(DeskewFrame.OUTPUT_OPTION, "")
                  .equals(DeskewFrame.OPTION_REWRITABLE_RAM)) {
            coordsNoZPossiblyNoT = coordsNoZPossiblyNoT.copyRemovingAxes(Coords.T);
         }
         final int z = image.getCoords().getZ();
         final int nrZ = inputSummaryMetadata_.getIntendedDimensions().getZ();
         if (z == 0) {
            // a stack with these coordinates that was never completed
            InputStack old = stacks_.remove(coordsNoZPossiblyNoT);
            if (old != null) {
               release(old);
            }
            InputStack fresh = startStack(image, nrZ);
            if (fresh != null) {
               stacks_.put(coordsNoZPossiblyNoT, fresh);
            }
         }
         InputStack stack = stacks_.get(coordsNoZPossiblyNoT);
         if (stack != null && z >= 0 && z < stack.received_.length) {
            // Slices go to the GPU as they arrive, so that this work is done during the
            // acquisition of the stack rather than after its last slice.
            uploadSlice(stack, image, z);
            if (z == stack.received_.length - 1) {
               stacks_.remove(coordsNoZPossiblyNoT);
               finishStack(stack, image, coordsNoZPossiblyNoT);
            }
         }
      }

      if (keepOriginals_) {
         context.outputImage(image);
      }
   }

   @Override
   public void cleanup(ProcessorContext context) {
      freezeAndCloseIfEmpty(fullVolumeStore_);
      freezeAndCloseIfEmpty(xyProjectionStore_);
      freezeAndCloseIfEmpty(orthogonalStore_);
      for (InputStack stack : stacks_.values()) {
         release(stack);
      }
      stacks_.clear();
      if (cuda_ != null) {
         // The CUDA context and the output volume on the GPU are deliberately kept, see
         // CudaDeskew.acquire().
         CudaDeskew.release(cuda_);
         cuda_ = null;
      }
   }

   private void freezeAndCloseIfEmpty(final Datastore store) {
      if (store == null) {
         return;
      }
      try {
         store.freeze();
         if (store.getNumImages() == 0) {
            SwingUtilities.invokeLater(() -> {
               deskewAcqManager_.closeViewerFor(store);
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

   /**
    * Sizes of the deskewed volume, and the parameters of the transform that produces it.
    * Identical to what {@link CliJDeskewProcessor} calculates.
    */
   static final class Geometry {
      final double deskewStep; // how many pixels to shear each slice by
      final double xyScale;
      final double depthScale;
      final int newWidth;
      final int newHeight;
      final int newDepth;
      final double newZSizeUm;

      /**
       * Calculates the geometry.
       *
       * @param width width of the input images in pixels
       * @param height height of the input images in pixels
       * @param nrSlices number of slices in the input stack
       * @param pixelSizeUm pixel size of the input images in microns
       * @param zStepUm distance between the slices in microns (along the scan direction)
       * @param theta angle of the light sheet in radians
       */
      Geometry(int width, int height, int nrSlices, double pixelSizeUm, double zStepUm,
               double theta) {
         final double pxDepth = zStepUm * Math.sin(theta);
         final double pxDeskew = Math.sqrt(Math.pow(zStepUm, 2) - Math.pow(pxDepth, 2));
         deskewStep = pxDeskew / pixelSizeUm;

         final double pxMin = Math.min(pxDepth, pixelSizeUm); // smallest pixel dimension
         xyScale = pixelSizeUm / pxMin;
         depthScale = pxDepth / pxMin;

         newWidth = Math.abs((int) Math.ceil(xyScale * width));
         newHeight = (int) Math.ceil(xyScale * height * Math.cos(theta)
                  + nrSlices * depthScale / Math.sin(theta));
         newDepth = Math.abs((int) Math.ceil(xyScale * height * Math.sin(theta)));
         newZSizeUm = pxDepth;
      }

      /**
       * Whether the output images are small enough to be held in Java arrays.
       */
      boolean isSupported() {
         return newWidth >= 1 && newHeight >= 1 && newDepth >= 1
                  && (long) newWidth * newHeight <= Integer.MAX_VALUE
                  && (long) (newWidth + newDepth) * (newHeight + newDepth)
                           <= Integer.MAX_VALUE;
      }

      long sliceBytes(int bytesPerPixel) {
         return (long) newWidth * newHeight * bytesPerPixel;
      }

      long volumeBytes(int bytesPerPixel) {
         return sliceBytes(bytesPerPixel) * newDepth;
      }

      /**
       * Size of the three projections of the volume together.
       */
      long projectionBytes(int bytesPerPixel) {
         return ((long) newWidth * newHeight + (long) newWidth * newDepth
                  + (long) newDepth * newHeight) * bytesPerPixel;
      }

      float[] matrix(double theta) {
         return transformMatrix(deskewStep, xyScale, depthScale, theta, newHeight, newDepth);
      }
   }

   /**
    * A z stack that is uploaded to the GPU while its slices arrive.
    */
   private static final class InputStack {
      private final CudaDeskew owner_; // the instance that the memory was allocated with
      private final Geometry geometry_;
      private final int width_;
      private final int height_;
      private final int bytesPerPixel_;
      private final boolean[] received_;
      private long gpuPointer_; // 0 once released
      private long uploadNs_ = 0; // time spent allocating and uploading, for the log

      InputStack(CudaDeskew owner, long gpuPointer, Geometry geometry, int width, int height,
                 int bytesPerPixel, int nrSlices) {
         owner_ = owner;
         gpuPointer_ = gpuPointer;
         geometry_ = geometry;
         width_ = width;
         height_ = height;
         bytesPerPixel_ = bytesPerPixel;
         received_ = new boolean[nrSlices];
      }

      long sliceBytes() {
         return (long) width_ * height_ * bytesPerPixel_;
      }
   }

   /**
    * Prepares for a stack of which the first slice just arrived: checks that it can be
    * deskewed, and allocates memory for it on the GPU.  Problems are found here, rather than
    * after the whole stack was acquired.
    *
    * @param image first image of the stack
    * @param nrSlices number of slices the stack will have
    * @return the stack, or null when the stack can not be deskewed
    */
   private InputStack startStack(Image image, int nrSlices) {
      if (nrSlices < 1) {
         return null;
      }
      final Double pixelSizeUm = image.getMetadata().getPixelSizeUm();
      final Double zStepUm = inputSummaryMetadata_.getZStepUm();
      if (pixelSizeUm == null || pixelSizeUm <= 0.0 || zStepUm == null || zStepUm <= 0.0) {
         reportError("calibration", "Deskew: the pixel size and the z step size need to be "
                  + "known to deskew, data will not be deskewed.");
         return null;
      }
      final int width = image.getWidth();
      final int height = image.getHeight();
      final int bytesPerPixel = image.getBytesPerPixel();
      final Geometry geometry = new Geometry(width, height, nrSlices, pixelSizeUm, zStepUm,
               theta_);
      if (!geometry.isSupported()) {
         reportError("size", "Deskew: can not handle output size of " + geometry.newWidth
                  + " x " + geometry.newHeight + " x " + geometry.newDepth + " pixels.");
         return null;
      }
      final long inputBytes = (long) width * height * bytesPerPixel * nrSlices;
      try {
         // The output volume of the previous stack is reused, or freed if its size differs
         final long needed = inputBytes + geometry.projectionBytes(bytesPerPixel)
                  + geometry.volumeBytes(bytesPerPixel) - cuda_.retainedOutputBytes();
         final long available = cuda_.freeMemory();
         if (needed > available) {
            reportError("memory", "Deskew: input and deskewed image need "
                     + humanReadableBytes(needed)
                     + " and exceed the free GPU memory of "
                     + humanReadableBytes(available)
                     + " on GPU " + cuda_.deviceName() + ".\n"
                     + "Please choose a different GPU with more memory or reduce the image "
                     + "size.");
            return null;
         }
         final long t = System.nanoTime();
         InputStack stack = new InputStack(cuda_, cuda_.alloc(inputBytes), geometry, width,
                  height, bytesPerPixel, nrSlices);
         stack.uploadNs_ = System.nanoTime() - t;
         return stack;
      } catch (IOException e) {
         handleFailure(e, "Deskew: can not allocate " + humanReadableBytes(inputBytes)
                  + " for the input stack on the GPU, this stack will not be deskewed");
         return null;
      }
   }

   /**
    * Copies one slice to its place in the stack on the GPU.  Slices that do not fit the
    * stack, or fail to upload, are not marked as received, so that the stack is skipped.
    */
   private void uploadSlice(InputStack stack, Image image, int z) {
      if (stack.gpuPointer_ == 0 || stack.owner_ != cuda_
               || image.getWidth() != stack.width_
               || image.getHeight() != stack.height_
               || image.getBytesPerPixel() != stack.bytesPerPixel_) {
         return;
      }
      try {
         final long t = System.nanoTime();
         cuda_.upload(stack.gpuPointer_, z * stack.sliceBytes(), image.getRawPixels());
         stack.uploadNs_ += System.nanoTime() - t;
         stack.received_[z] = true;
      } catch (IOException e) {
         handleFailure(e, "Deskew: failed to copy a slice to the GPU");
      }
   }

   /**
    * Deskews a stack of which all slices arrived, and releases its memory on the GPU.
    */
   private void finishStack(InputStack stack, Image image, Coords coords) {
      final CudaDeskew cuda = cuda_;
      if (cuda == null || stack.owner_ != cuda) {
         // CUDA was restarted, or could not be restarted, while this stack was acquired
         studio_.logs().logError("Deskew: skipping z stack at " + coords
                  + " because of an earlier CUDA error.");
         release(stack);
         return;
      }
      IOException failure = null;
      // the output volume on the GPU is shared with other users of this CudaDeskew
      cuda.lockOutput();
      try {
         processStack(stack, image, coords);
      } catch (IOException e) {
         failure = e;
      } finally {
         release(stack);
         cuda.unlockOutput();
      }
      if (failure != null) {
         handleFailure(failure, "Deskewing with CUDA failed");
      }
   }

   /**
    * Frees the GPU memory of the stack.  Can be called more than once.
    */
   private void release(InputStack stack) {
      stack.owner_.free(stack.gpuPointer_);
      stack.gpuPointer_ = 0;
   }

   /**
    * Reports a failure, and replaces the CUDA context when it can no longer be used.
    */
   private void handleFailure(IOException e, String what) {
      reportError(what, what + ": " + e.getMessage());
      final boolean contextLost = e instanceof CudaException
               && !((CudaException) e).contextStillUsable();
      // closed: another user of the shared instance ran into an error and retired it
      if (cuda_ != null && (contextLost || cuda_.isClosed())) {
         restartCuda();
      }
   }

   /**
    * Replaces the (shared) CUDA instance by a new one, since after most CUDA errors nothing
    * works anymore in the context in which they happened.
    *
    * <p>After an error in a kernel, the NVIDIA driver also refuses to create a new context
    * in this process.  CUDA is then declared unusable until the application is restarted:
    * the rest of this acquisition is not deskewed, later ones are deskewed with OpenCL
    * (see DeskewFactory).
    */
   private void restartCuda() {
      // Memory of the stacks that are underway is lost with the context.  They stay in
      // stacks_ without memory, so that they are skipped once their last slice arrives.
      for (InputStack stack : stacks_.values()) {
         release(stack);
      }
      final CudaDeskew old = cuda_;
      cuda_ = null;
      CudaDeskew.retire(old);
      CudaDeskew.release(old);
      try {
         cuda_ = CudaDeskew.acquire(deviceIndex_);
         studio_.logs().logMessage("Deskew: restarted CUDA on " + cuda_.deviceName()
                  + " after an error.");
      } catch (IOException e) {
         CudaDeskew.markUnusable("CUDA stopped working after an error, restart "
                  + "Micro-Manager to use it again");
         reportError("restart", "Deskew: CUDA stopped working after an error ("
                  + e.getMessage() + ").\n"
                  + "The remainder of this acquisition will not be deskewed.  Until "
                  + "Micro-Manager is restarted, OpenCL (GPU Quality) will be used instead "
                  + "of CUDA.");
      }
   }

   /**
    * Shows an error to the user the first time that it occurs, and only logs it after that.
    * Without this, a problem that repeats for every stack results in a dialog for every
    * time point of a time-lapse.
    *
    * @param kind identifies the kind of error
    * @param message what to tell the user
    */
   private void reportError(String kind, String message) {
      if (reportedErrors_.add(kind)) {
         studio_.logs().showError(message
                  + "\n(If this happens again, it will only be written to the log.)");
      } else {
         studio_.logs().logError(message);
      }
   }

   private boolean isSupported(Image image) {
      boolean supported = image.getNumComponents() == 1
               && (image.getBytesPerPixel() == 1 || image.getBytesPerPixel() == 2)
               && (image.getRawPixels() instanceof byte[]
                  || image.getRawPixels() instanceof short[]);
      if (!supported && reportedErrors_.add("pixel type")) {
         studio_.logs().showError(
                  "CUDA deskew only supports 8 and 16 bit grayscale images.");
      }
      return supported;
   }

   /**
    * Deskews one complete stack and stores the requested outputs.  The caller must hold the
    * lock on the output volume of cuda_.
    *
    * @param stack the input stack, already on the GPU.  Its GPU memory is released as soon
    *              as it is no longer needed.
    * @param image last image of the stack, used for metadata
    * @param coords coordinates (without z) of the output
    */
   private void processStack(InputStack stack, Image image, Coords coords)
            throws IOException {
      for (boolean received : stack.received_) {
         if (!received) {
            studio_.logs().logError("Deskew: incomplete z stack at " + coords + ", skipping.");
            return;
         }
      }
      final int bytesPerPixel = stack.bytesPerPixel_;
      final int imDepth = stack.received_.length;
      final Geometry geometry = stack.geometry_;
      final int newWidth = geometry.newWidth;
      final int newHeight = geometry.newHeight;
      final int newDepth = geometry.newDepth;
      final long outputBytes = geometry.volumeBytes(bytesPerPixel);

      final DeskewTimer timer = new DeskewTimer(TRANSFORM, PROJECTIONS, DOWNLOAD, STORING);
      final long gpuOutput;
      try {
         // Kept on the GPU between stacks and acquisitions.  The kernel writes every voxel,
         // so there is no need to clear it.
         gpuOutput = cuda_.retainedOutput(outputBytes);
         cuda_.affineTransform(bytesPerPixel, stack.gpuPointer_, stack.width_, stack.height_,
                  imDepth, gpuOutput, newWidth, newHeight, newDepth, geometry.matrix(theta_));
      } catch (IOException e) {
         // do not trust the output volume after a failure
         cuda_.releaseRetainedOutput();
         throw e;
      }
      release(stack);
      timer.lap(TRANSFORM);

      // xy projection, kept so that the orthogonal view can reuse it (when the modes match)
      Object xyProjection = null;
      if (doXYProjections_) {
         final Object xy = project(CudaDeskew.AXIS_Z, bytesPerPixel, gpuOutput,
                  newWidth, newHeight, newDepth, xyProjectionMode_.equals(DeskewFrame.MAX));
         xyProjection = xy;
         timer.lap(PROJECTIONS);
         Image projection = new DefaultImage(xy, format(newWidth, newHeight, bytesPerPixel),
                  coords, image.getMetadata().copyBuilderWithNewUUID().build());
         if (xyProjectionStore_ == null) {
            String newPrefix = prefix() + "-"
                     + (xyProjectionMode_.equals(DeskewFrame.MAX) ? "Max" : "Avg")
                     + "-Projection-CUDA";
            xyProjectionStore_ = deskewAcqManager_.createStoreAndDisplay(studio_,
                     settings_,
                     inputSummaryMetadata_,
                     DeskewAcqManager.ProjectionType.YX_PROJECTION,
                     newPrefix,
                     projection.getWidth(),
                     projection.getHeight(),
                     0,
                     null);
         }
         xyProjectionStore_.putImage(projection);
         timer.lap(STORING);
      }

      if (doOrthogonalProjections_) {
         final boolean max = orthogonalProjectionsMode_.equals(DeskewFrame.MAX);
         // the pixels are only read (copied into the orthogonal view) below, so the
         // array that was already handed to the xy projection store can be shared
         final Object xy = xyProjection != null
                  && xyProjectionMode_.equals(orthogonalProjectionsMode_)
                  ? xyProjection
                  : project(CudaDeskew.AXIS_Z, bytesPerPixel, gpuOutput,
                           newWidth, newHeight, newDepth, max);
         final Object xz = project(CudaDeskew.AXIS_Y, bytesPerPixel, gpuOutput,
                  newWidth, newHeight, newDepth, max);
         final Object yz = project(CudaDeskew.AXIS_X, bytesPerPixel, gpuOutput,
                  newWidth, newHeight, newDepth, max);
         timer.lap(PROJECTIONS);
         // Same layout as the OpenCL version: xy top left, xz below it, yz to the right
         final int orthoWidth = newWidth + newDepth;
         final int orthoHeight = newHeight + newDepth;
         Object ortho = newPixels(bytesPerPixel, orthoWidth * orthoHeight);
         for (int row = 0; row < newHeight; row++) {
            System.arraycopy(xy, row * newWidth, ortho, row * orthoWidth, newWidth);
            System.arraycopy(yz, row * newDepth, ortho, row * orthoWidth + newWidth,
                     newDepth);
         }
         for (int row = 0; row < newDepth; row++) {
            System.arraycopy(xz, row * newWidth, ortho, (newHeight + row) * orthoWidth,
                     newWidth);
         }
         Image projection = new DefaultImage(ortho,
                  format(orthoWidth, orthoHeight, bytesPerPixel),
                  coords, image.getMetadata().copyBuilderWithNewUUID().build());
         if (orthogonalStore_ == null) {
            String newPrefix = prefix() + "-" + (max ? "Max" : "Avg")
                     + "-Orthogonal-Projection-CUDA";
            orthogonalStore_ = deskewAcqManager_.createStoreAndDisplay(studio_,
                     settings_,
                     inputSummaryMetadata_,
                     DeskewAcqManager.ProjectionType.ORTHOGONAL_VIEWS,
                     newPrefix,
                     projection.getWidth(),
                     projection.getHeight(),
                     0,
                     null);
         }
         orthogonalStore_.putImage(projection);
         timer.lap(STORING);
      }

      if (doFullVolume_) {
         if (fullVolumeStore_ == null) {
            String newPrefix = prefix() + "-Full-Volume-CUDA";
            fullVolumeStore_ = deskewAcqManager_.createStoreAndDisplay(studio_,
                     settings_,
                     inputSummaryMetadata_,
                     DeskewAcqManager.ProjectionType.FULL_VOLUME,
                     newPrefix,
                     newWidth,
                     newHeight,
                     newDepth,
                     geometry.newZSizeUm);
         }
         timer.lap(STORING);
         final PropertyMap format = format(newWidth, newHeight, bytesPerPixel);
         final long newSliceBytes = geometry.sliceBytes(bytesPerPixel);
         for (int i = 0; i < newDepth; i++) {
            Object pixels = newPixels(bytesPerPixel, newWidth * newHeight);
            cuda_.download(gpuOutput, i * newSliceBytes, pixels);
            timer.lap(DOWNLOAD);
            Image slice = new DefaultImage(pixels, format,
                     coords.copyBuilder().z(i).build(),
                     image.getMetadata().copyBuilderWithNewUUID()
                              .zPositionUm(i * geometry.newZSizeUm).build());
            fullVolumeStore_.putImage(slice);
            timer.lap(STORING);
         }
      }
      // only shows in the log when debug logging is enabled (Tools > Options)
      studio_.logs().logDebugMessage("Deskew CUDA timing for " + coords + ": "
               + stack.width_ + " x " + stack.height_ + " x " + imDepth + " -> "
               + newWidth + " x " + newHeight + " x " + newDepth
               + " (" + humanReadableBytes(outputBytes) + "), upload "
               + stack.uploadNs_ / 1000000 + " ms (while slices arrived), after last slice: "
               + timer.summary());
   }

   /**
    * Projects the volume on the GPU and returns the projection as a pixel array.
    */
   private Object project(int axis, int bytesPerPixel, long gpuVolume,
                          int width, int height, int depth, boolean max) throws IOException {
      final int nrPixels;
      switch (axis) {
         case CudaDeskew.AXIS_X:
            nrPixels = depth * height;
            break;
         case CudaDeskew.AXIS_Y:
            nrPixels = width * depth;
            break;
         default:
            nrPixels = width * height;
            break;
      }
      long gpuProjection = 0;
      try {
         gpuProjection = cuda_.alloc((long) nrPixels * bytesPerPixel);
         cuda_.project(axis, bytesPerPixel, gpuVolume, width, height, depth,
                  gpuProjection, max);
         Object pixels = newPixels(bytesPerPixel, nrPixels);
         cuda_.download(gpuProjection, 0, pixels);
         return pixels;
      } finally {
         cuda_.free(gpuProjection);
      }
   }

   /**
    * Calculates the matrix that maps pixel coordinates in the deskewed volume to pixel
    * coordinates in the input stack.
    *
    * <p>This reproduces exactly what CLIJ2's affineTransform3D makes of the transform
    * String used in {@link CliJDeskewProcessor}:
    * "shearYZ=-deskewStep scaleX=xyScale scaleY=xyScale scaleZ=depthScale rotateX=-theta
    * translateZ=-newDepth rotateX=180 translateZ=-newDepth translateY=-newHeight".
    * CLIJ2 concatenates the individual operations in the order given, uses the reciprocal
    * of scale factors, negates rotation angles (and calculates these as floats), and uses
    * the result without inversion as the output to input mapping.
    *
    * @return 12 floats, 3 rows of 4
    */
   static float[] transformMatrix(double deskewStep, double xyScale, double depthScale,
                                  double theta, int newHeight, int newDepth) {
      final AffineTransform3D at = new AffineTransform3D();

      AffineTransform3D op = new AffineTransform3D();
      op.set(-deskewStep, 1, 2); // shearYZ
      at.concatenate(op);

      op = new AffineTransform3D();
      op.set(1.0 / xyScale, 0, 0); // scaleX
      at.concatenate(op);

      op = new AffineTransform3D();
      op.set(1.0 / xyScale, 1, 1); // scaleY
      at.concatenate(op);

      op = new AffineTransform3D();
      op.set(1.0 / depthScale, 2, 2); // scaleZ
      at.concatenate(op);

      op = new AffineTransform3D();
      op.rotate(0, clijAngle(-Math.toDegrees(theta))); // rotateX=-theta
      at.concatenate(op);

      op = new AffineTransform3D();
      op.translate(0.0, 0.0, -newDepth); // translateZ
      at.concatenate(op);

      op = new AffineTransform3D();
      op.rotate(0, clijAngle(180.0)); // rotateX=180
      at.concatenate(op);

      op = new AffineTransform3D();
      op.translate(0.0, 0.0, -newDepth); // translateZ
      at.concatenate(op);

      op = new AffineTransform3D();
      op.translate(0.0, -newHeight, 0.0); // translateY
      at.concatenate(op);

      final float[] matrix = new float[12];
      for (int row = 0; row < 3; row++) {
         for (int col = 0; col < 4; col++) {
            matrix[row * 4 + col] = (float) at.get(row, col);
         }
      }
      return matrix;
   }

   /**
    * Converts an angle in degrees to the angle in radians that CLIJ2 uses for it,
    * including sign and float rounding.
    */
   private static double clijAngle(double degrees) {
      return (float) ((-((float) degrees) / 180.0f) * Math.PI);
   }

   private String prefix() {
      return inputSummaryMetadata_.getPrefix().isEmpty()
               ? "Untitled" : inputSummaryMetadata_.getPrefix();
   }

   private static Object newPixels(int bytesPerPixel, int nrPixels) {
      return bytesPerPixel == 1 ? new byte[nrPixels] : new short[nrPixels];
   }

   private static PropertyMap format(int width, int height, int bytesPerPixel) {
      return PropertyMaps.builder()
               .putInteger(PropertyKey.WIDTH.key(), width)
               .putInteger(PropertyKey.HEIGHT.key(), height)
               .putString(PropertyKey.PIXEL_TYPE.key(),
                        (bytesPerPixel == 1 ? PixelType.GRAY8 : PixelType.GRAY16).toString())
               .build();
   }

   private String humanReadableBytes(double numBytes) {
      String[] units = {"bytes", "kilobytes", "megabytes", "gigabytes", "terabytes"};
      int unitIndex = 0;
      while (numBytes > 1024.0 && unitIndex < units.length - 1) {
         numBytes /= 1024.0;
         unitIndex++;
      }
      double rounded = ((long) (numBytes * 10.0)) / 10.0;
      return rounded + " " + units[unitIndex];
   }

}
