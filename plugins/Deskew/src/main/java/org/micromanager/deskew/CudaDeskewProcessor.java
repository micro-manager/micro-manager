package org.micromanager.deskew;

import java.io.IOException;
import java.text.ParseException;
import java.util.HashMap;
import java.util.Map;
import javax.swing.SwingUtilities;
import net.imglib2.realtransform.AffineTransform3D;
import org.micromanager.PropertyMap;
import org.micromanager.PropertyMaps;
import org.micromanager.Studio;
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
 * <p>Does the same as {@link CliJDeskewProcessor} (one affine transform that shears, scales
 * and rotates the stack, followed by optional projections), and is meant to produce the same
 * output.  Only create this processor when {@link CudaDeskew#isAvailable()} is true.
 */
public class CudaDeskewProcessor implements Processor {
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
   private final Map<Coords, InputStack> stacks_ = new HashMap<>();
   private CudaDeskew cuda_;
   private Datastore fullVolumeStore_;
   private Datastore xyProjectionStore_;
   private Datastore orthogonalStore_;
   private SummaryMetadata inputSummaryMetadata_;
   private boolean pixelTypeErrorShown_ = false;

   /**
    * Implements deskewing using CUDA on the GPU.
    *
    * @param studio Always present Studio object
    * @param deskewAcqManager Parent DeskewAcqManager
    * @param settings PropertyMap with settings
    * @throws ParseException if angle is not a valid number
    */
   public CudaDeskewProcessor(Studio studio, DeskewAcqManager deskewAcqManager,
                              PropertyMap settings) throws ParseException {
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

      try {
         // shared instance, that keeps the output volume on the GPU between acquisitions
         cuda_ = CudaDeskew.acquire(CudaDeskew.deviceIndex(
                  settings_.getString(DeskewFrame.CUDA_DEVICE, null)));
         studio_.logs().logMessage("Deskew: using CUDA on " + cuda_.deviceName());
      } catch (IOException e) {
         cuda_ = null;
         studio_.logs().showError(e, "Failed to initialize CUDA, data will not be deskewed.");
      }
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
               // the output volume on the GPU is shared with other users of cuda_
               try {
                  synchronized (cuda_.outputLock()) {
                     processStack(stack, image, coordsNoZPossiblyNoT);
                  }
               } catch (IOException e) {
                  studio_.logs().showError(e, "Deskewing with CUDA failed.");
               } finally {
                  release(stack);
               }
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
    * A z stack that is uploaded to the GPU while its slices arrive.
    */
   private static final class InputStack {
      private final int width_;
      private final int height_;
      private final int bytesPerPixel_;
      private final boolean[] received_;
      private long gpuPointer_; // 0 once released
      private long uploadNs_ = 0; // time spent allocating and uploading, for the log

      InputStack(long gpuPointer, int width, int height, int bytesPerPixel, int nrSlices) {
         gpuPointer_ = gpuPointer;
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
    * Allocates memory on the GPU for a stack of which the first slice just arrived.
    *
    * @param image first image of the stack
    * @param nrSlices number of slices the stack will have
    * @return the stack, or null when the memory could not be allocated
    */
   private InputStack startStack(Image image, int nrSlices) {
      if (nrSlices < 1) {
         return null;
      }
      final long bytes = (long) image.getWidth() * image.getHeight()
               * image.getBytesPerPixel() * nrSlices;
      try {
         final long t = System.nanoTime();
         InputStack stack = new InputStack(cuda_.alloc(bytes), image.getWidth(),
                  image.getHeight(), image.getBytesPerPixel(), nrSlices);
         stack.uploadNs_ = System.nanoTime() - t;
         return stack;
      } catch (IOException e) {
         studio_.logs().showError(e, "Deskew: can not allocate "
                  + humanReadableBytes(bytes) + " for the input stack on GPU "
                  + cuda_.deviceName() + ", this stack will not be deskewed.");
         return null;
      }
   }

   /**
    * Copies one slice to its place in the stack on the GPU.  Slices that do not fit the
    * stack, or fail to upload, are not marked as received, so that the stack is skipped.
    */
   private void uploadSlice(InputStack stack, Image image, int z) {
      if (stack.gpuPointer_ == 0 || image.getWidth() != stack.width_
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
         studio_.logs().logError(e, "Deskew: failed to copy slice " + z + " to the GPU.");
      }
   }


   /**
    * Frees the GPU memory of the stack.  Can be called more than once.
    */
   private void release(InputStack stack) {
      if (cuda_ != null) {
         cuda_.free(stack.gpuPointer_);
      }
      stack.gpuPointer_ = 0;
   }

   private boolean isSupported(Image image) {
      boolean supported = image.getNumComponents() == 1
               && (image.getBytesPerPixel() == 1 || image.getBytesPerPixel() == 2)
               && (image.getRawPixels() instanceof byte[]
                  || image.getRawPixels() instanceof short[]);
      if (!supported && !pixelTypeErrorShown_) {
         pixelTypeErrorShown_ = true;
         studio_.logs().showError(
                  "CUDA deskew only supports 8 and 16 bit grayscale images.");
      }
      return supported;
   }

   /**
    * Deskews one complete stack and stores the requested outputs.
    *
    * @param stack the input stack, already on the GPU.  Its GPU memory is released as soon
    *              as it is no longer needed.
    * @param image last image of the stack, used for sizes and metadata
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
      final int width = image.getWidth();
      final int height = image.getHeight();
      final int bytesPerPixel = image.getBytesPerPixel();

      // Geometry: identical to CliJDeskewProcessor
      // calculate deskew step size
      final int imDepth = stack.received_.length;
      double pxStep = inputSummaryMetadata_.getZStepUm();
      double pxSize = image.getMetadata().getPixelSizeUm();
      double pxDepth = pxStep * Math.sin(theta_);
      double pxDeskew = Math.sqrt(Math.pow(pxStep, 2) - Math.pow(pxDepth, 2));
      final double deskewStep = pxDeskew / pxSize; // how many pixels to shear each slice by

      // calculate scaling factors
      double pxMin = Math.min(pxDepth, pxSize); // smallest pixel dimension
      double xyScale = pxSize / pxMin;
      double depthScale = pxDepth / pxMin;

      // destination image size
      final int newWidth = Math.abs((int) Math.ceil(xyScale * width));
      final int newHeight = (int) Math.ceil(xyScale * height * Math.cos(theta_)
               + imDepth * depthScale / Math.sin(theta_));
      final int newDepth = Math.abs((int) Math.ceil(xyScale * height * Math.sin(theta_)));
      final double newZSizeUm = pxDepth;

      if (newWidth < 1 || newHeight < 1 || newDepth < 1
               || (long) newWidth * newHeight > Integer.MAX_VALUE
               || (long) (newWidth + newDepth) * (newHeight + newDepth) > Integer.MAX_VALUE) {
         studio_.logs().showError("Deskew: can not handle output size of " + newWidth + " x "
                  + newHeight + " x " + newDepth + " pixels.");
         return;
      }

      // check if the output fits into GPU memory (the input is already there)
      final long newSliceBytes = (long) newWidth * newHeight * bytesPerPixel;
      final long outputBytes = newSliceBytes * newDepth;
      final long projectionBytes = ((long) newWidth * newHeight + (long) newWidth * newDepth
               + (long) newDepth * newHeight) * bytesPerPixel;
      if (cuda_.retainedOutputBytes() != outputBytes) {
         // size changed, the output volume of the previous stack can not be reused
         cuda_.releaseRetainedOutput();
      }
      final long needed = (cuda_.retainedOutputBytes() == outputBytes ? 0 : outputBytes)
               + projectionBytes;
      final long available = cuda_.freeMemory();
      if (needed > available) {
         studio_.logs().showError("Deskewed image needs "
                  + humanReadableBytes(needed)
                  + " and exceeds the free GPU memory of "
                  + humanReadableBytes(available)
                  + " on GPU " + cuda_.deviceName() + ".\n"
                  + "Please choose a different GPU with more memory or reduce the image size.");
         return;
      }

      final float[] matrix = transformMatrix(deskewStep, xyScale, depthScale, theta_,
               newHeight, newDepth);

      // timing (in ns) of the various steps, logged for each stack
      long projectNs = 0; // projections on the GPU, including their download
      long downloadNs = 0; // download of the full volume
      long storeNs = 0; // handing results to the datastores (includes creating them)
      long t;
      final long startNs = System.nanoTime();
      try {
         t = System.nanoTime();
         // Kept on the GPU between stacks and acquisitions.  The kernel writes every voxel,
         // so there is no need to clear it.
         final long gpuOutput = cuda_.retainedOutput(outputBytes);
         cuda_.affineTransform(bytesPerPixel, stack.gpuPointer_, width, height, imDepth,
                  gpuOutput, newWidth, newHeight, newDepth, matrix);
         release(stack);
         final long transformNs = System.nanoTime() - t;

         // xy projection, kept so that the orthogonal view can reuse it (when the modes match)
         Object xyProjection = null;
         if (doXYProjections_) {
            t = System.nanoTime();
            Object xy = project(CudaDeskew.AXIS_Z, bytesPerPixel, gpuOutput,
                     newWidth, newHeight, newDepth, xyProjectionMode_.equals(DeskewFrame.MAX));
            xyProjection = xy;
            projectNs += System.nanoTime() - t;
            t = System.nanoTime();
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
            storeNs += System.nanoTime() - t;
         }

         if (doOrthogonalProjections_) {
            final boolean max = orthogonalProjectionsMode_.equals(DeskewFrame.MAX);
            t = System.nanoTime();
            // the pixels are only read (copied into the orthogonal view) below, so the
            // array that was already handed to the xy projection store can be shared
            Object xy = xyProjection != null
                     && xyProjectionMode_.equals(orthogonalProjectionsMode_)
                     ? xyProjection
                     : project(CudaDeskew.AXIS_Z, bytesPerPixel, gpuOutput,
                              newWidth, newHeight, newDepth, max);
            Object xz = project(CudaDeskew.AXIS_Y, bytesPerPixel, gpuOutput,
                     newWidth, newHeight, newDepth, max);
            Object yz = project(CudaDeskew.AXIS_X, bytesPerPixel, gpuOutput,
                     newWidth, newHeight, newDepth, max);
            projectNs += System.nanoTime() - t;
            t = System.nanoTime();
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
            storeNs += System.nanoTime() - t;
         }

         if (doFullVolume_) {
            t = System.nanoTime();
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
                        newZSizeUm);
            }
            storeNs += System.nanoTime() - t;
            final PropertyMap format = format(newWidth, newHeight, bytesPerPixel);
            for (int i = 0; i < newDepth; i++) {
               t = System.nanoTime();
               Object pixels = newPixels(bytesPerPixel, newWidth * newHeight);
               cuda_.download(gpuOutput, i * newSliceBytes, pixels);
               downloadNs += System.nanoTime() - t;
               t = System.nanoTime();
               Image slice = new DefaultImage(pixels, format,
                        coords.copyBuilder().z(i).build(),
                        image.getMetadata().copyBuilderWithNewUUID()
                                 .zPositionUm(i * newZSizeUm).build());
               fullVolumeStore_.putImage(slice);
               storeNs += System.nanoTime() - t;
            }
         }
         // only shows in the log when debug logging is enabled (Tools > Options)
         studio_.logs().logDebugMessage(String.format(
                  "Deskew CUDA timing for %s: %d x %d x %d -> %d x %d x %d (%s), "
                  + "upload %d ms (while slices arrived), after last slice: "
                  + "transform %d ms, projections %d ms, "
                  + "volume download %d ms, storing %d ms, total %d ms",
                  coords, width, height, imDepth, newWidth, newHeight, newDepth,
                  humanReadableBytes(outputBytes),
                  stack.uploadNs_ / 1000000, transformNs / 1000000, projectNs / 1000000,
                  downloadNs / 1000000, storeNs / 1000000,
                  (System.nanoTime() - startNs) / 1000000));
      } catch (IOException e) {
         // do not trust the output volume after a failure
         cuda_.releaseRetainedOutput();
         throw e;
      }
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
