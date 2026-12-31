package org.micromanager.deskew;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import org.micromanager.cuda.CudaContext;
import org.micromanager.cuda.CudaDriver;
import org.micromanager.cuda.CudaException;

/**
 * Runs the deskew kernels (affine transform and projections) on an NVIDIA GPU using the
 * CUDA driver API, through the shared classes in org.micromanager.cuda.
 *
 * <p>Use {@link #isAvailable()} before anything else: it is false (and never throws) on
 * machines without an NVIDIA driver, without a CUDA capable device, or when the precompiled
 * kernels are not part of the build.
 *
 * <p>An instance owns one CUDA context on one device.  CUDA contexts are bound to threads;
 * every public method makes the context current for the duration of the call, so instances
 * can be used from any thread (one call at a time).
 */
final class CudaDeskew implements AutoCloseable {
   static final int AXIS_X = 0;
   static final int AXIS_Y = 1;
   static final int AXIS_Z = 2;

   private static final String PTX_RESOURCE = "/org/micromanager/deskew/deskew_kernels.ptx";
   private static final String[] FUNCTION_NAMES = {
      "affine_transform_3d_u8", "affine_transform_3d_u16",
      "project_x_u8", "project_x_u16",
      "project_y_u8", "project_y_u16",
      "project_z_u8", "project_z_u16"};

   // Set when the driver does not accept our kernels, see the constructor.
   private static String kernelsUnusableReason_ = null;

   // Long-lived instances (one per device) that are shared by all users, see acquire().
   // Guarded by the lock on CudaDeskew.class, as are users_ and closeWhenUnused_.
   private static final Map<Integer, CudaDeskew> shared_ = new HashMap<>();

   private final int deviceIndex_;
   private int users_ = 0;
   private boolean closeWhenUnused_ = false;
   // Output volume that is kept between uses, see retainedOutput()
   private final ReentrantLock outputLock_ = new ReentrantLock();
   private volatile boolean releaseOutputWhenIdle_ = false;
   private long retained_ = 0;
   private long retainedBytes_ = 0;
   private final CudaContext context_;

   // ------------------------------------------------------------------------------------
   // Static part: detection of CUDA
   // ------------------------------------------------------------------------------------

   /**
    * Whether deskewing with CUDA is possible on this computer.  Never throws.
    * The (cheap) detection is carried out once, the result is cached.
    */
   static synchronized boolean isAvailable() {
      return CudaDriver.isAvailable() && kernelsPresent() && kernelsUnusableReason_ == null;
   }

   /**
    * Human readable explanation why CUDA can not be used, empty String when it can.
    */
   static synchronized String unavailableReason() {
      if (!CudaDriver.isAvailable()) {
         return CudaDriver.unavailableReason();
      }
      if (!kernelsPresent()) {
         return "CUDA GPU found, but the CUDA deskew kernels "
                  + "(deskew_kernels.ptx) are not included in this build";
      }
      return kernelsUnusableReason_ == null ? "" : kernelsUnusableReason_;
   }

   /**
    * Names of the CUDA devices, prefixed with their index (for instance "0: NVIDIA RTX A4000")
    * so that multiple identical cards can be distinguished.  Empty when CUDA is unavailable.
    */
   static synchronized List<String> deviceNames() {
      if (!kernelsPresent()) {
         return Collections.emptyList();
      }
      return CudaDriver.deviceNames();
   }

   /**
    * Translates a name as returned by {@link #deviceNames()} into a device index.
    *
    * @param name device name, may be null
    * @return index of the device, 0 (the first device) if the name is not known
    */
   static synchronized int deviceIndex(String name) {
      return CudaDriver.deviceIndex(name);
   }

   private static boolean kernelsPresent() {
      return CudaDeskew.class.getResource(PTX_RESOURCE) != null;
   }

   private static synchronized void markKernelsUnusable(String reason) {
      kernelsUnusableReason_ = reason;
   }

   // ------------------------------------------------------------------------------------
   // Shared, long-lived instances
   // ------------------------------------------------------------------------------------

   /**
    * Returns the shared instance for the given device, creating it when needed.  Shared
    * instances (and the GPU memory they hold on to, see {@link #retainedOutput(long)})
    * stay alive after {@link #release(CudaDeskew)}, until {@link #closeShared()} is called
    * or an instance for another device is requested.
    *
    * <p>Every call must be matched by a call to {@link #release(CudaDeskew)}.  Do not call
    * close() on the instance that is returned.
    *
    * @param deviceIndex index of the CUDA device, see {@link #deviceIndex(String)}
    * @throws IOException when CUDA is not available, or the context or kernels can not
    *                     be created
    */
   static synchronized CudaDeskew acquire(int deviceIndex) throws IOException {
      if (!isAvailable()) {
         throw new IOException(unavailableReason());
      }
      if (deviceIndex < 0 || deviceIndex >= deviceNames().size()) {
         deviceIndex = 0;
      }
      // another device was selected: let go of what is held on the other device(s)
      closeSharedExcept(deviceIndex);
      CudaDeskew instance = shared_.get(deviceIndex);
      if (instance == null) {
         instance = new CudaDeskew(deviceIndex);
         shared_.put(deviceIndex, instance);
      }
      instance.closeWhenUnused_ = false;
      instance.users_++;
      return instance;
   }

   /**
    * Signals that the caller of {@link #acquire(int)} no longer uses the instance.
    * The instance itself stays alive, unless it was asked to be closed in the meantime.
    */
   static synchronized void release(CudaDeskew instance) {
      if (instance == null) {
         return;
      }
      if (instance.users_ > 0) {
         instance.users_--;
      }
      if (instance.users_ == 0 && instance.closeWhenUnused_) {
         shared_.remove(instance.deviceIndex_, instance);
         instance.close();
      }
   }

   /**
    * Closes the shared instances, which releases all GPU memory they hold.  Instances that
    * are in use are closed as soon as their last user releases them.  Does nothing when
    * there are no shared instances.
    */
   static synchronized void closeShared() {
      closeSharedExcept(-1);
   }

   private static void closeSharedExcept(int deviceIndexToKeep) {
      Iterator<Map.Entry<Integer, CudaDeskew>> it = shared_.entrySet().iterator();
      while (it.hasNext()) {
         Map.Entry<Integer, CudaDeskew> entry = it.next();
         if (entry.getKey() == deviceIndexToKeep) {
            continue;
         }
         CudaDeskew instance = entry.getValue();
         if (instance.users_ == 0) {
            it.remove();
            instance.close();
         } else {
            instance.closeWhenUnused_ = true;
            // The output volume is by far the largest amount of memory that is held.
            // Do not make its release depend on all users releasing the instance.
            instance.requestOutputRelease();
         }
      }
   }

   /**
    * Takes a shared instance out of use because its CUDA context no longer works after an
    * error.  The instance is closed right away, also when it still has users (their calls
    * then fail with an IOException, see {@link #isClosed()}).  The next call to
    * {@link #acquire(int)} tries to create a new instance.
    *
    * <p>Note that this does not help after errors in a kernel (such as "illegal address"):
    * the NVIDIA driver then refuses all further CUDA work in this process, including the
    * creation of a new context.  See {@link #markUnusable(String)}.
    */
   static synchronized void retire(CudaDeskew instance) {
      if (instance == null) {
         return;
      }
      shared_.remove(instance.deviceIndex_, instance);
      instance.close();
   }

   /**
    * Declares CUDA unusable until the application is restarted: {@link #isAvailable()}
    * returns false from now on, with the given reason.  For problems that will not go
    * away, such as a driver that refuses to work after an error in a kernel.  This holds
    * for all users of CUDA in the application, not only for deskewing.
    */
   static synchronized void markUnusable(String reason) {
      CudaDriver.markUnusable(reason);
   }

   // ------------------------------------------------------------------------------------
   // Instance: one context on one device
   // ------------------------------------------------------------------------------------

   /**
    * Creates a CUDA context on the given device and loads the deskew kernels.
    *
    * @param deviceIndex index of the CUDA device, see {@link #deviceIndex(String)}
    * @throws IOException when CUDA is not available, or the context or kernels can not
    *                     be created
    */
   CudaDeskew(int deviceIndex) throws IOException {
      if (!isAvailable()) {
         throw new IOException(unavailableReason());
      }
      final CudaContext context = new CudaContext(deviceIndex);
      boolean success = false;
      try {
         context.loadModule(CudaDriver.readKernels(CudaDeskew.class, PTX_RESOURCE),
                  FUNCTION_NAMES);
         success = true;
      } catch (CudaException e) {
         final int code = e.code();
         if (!e.getMessage().contains("cuModuleLoadData")) {
            throw e;
         }
         final String message = "The CUDA deskew kernels can not be loaded on "
                  + context.deviceName() + " (" + CudaDriver.errorName(code)
                  + ").  The NVIDIA driver may be too old for these kernels.";
         if (code == 200 || code == 218 || code == 222) {
            // The driver does not accept our kernels.  That will not change, so do
            // no longer offer CUDA (isAvailable() returns false from now on).
            markKernelsUnusable(message);
         }
         throw new CudaException(message, code);
      } finally {
         if (!success) {
            context.close();
         }
      }
      context_ = context;
      deviceIndex_ = context.deviceIndex();
   }

   String deviceName() {
      return context_.deviceName();
   }

   /**
    * Whether this instance was closed.  All calls that need the GPU then throw an
    * IOException.
    */
   boolean isClosed() {
      return context_.isClosed();
   }

   /**
    * Free memory on the GPU in bytes.
    */
   long freeMemory() throws IOException {
      return context_.freeMemory();
   }

   /**
    * Allocates memory on the GPU.
    *
    * @param bytes number of bytes
    * @return device pointer, to be released with {@link #free(long)}
    */
   long alloc(long bytes) throws IOException {
      return context_.alloc(bytes);
   }

   /**
    * Releases memory on the GPU.  Does nothing for a 0 pointer or after close().
    */
   void free(long devicePointer) {
      context_.free(devicePointer);
   }

   /**
    * Call before using the memory returned by {@link #retainedOutput(long)}, since that
    * memory is shared by all users of this instance.  Blocks while another thread uses
    * it.  Must be followed by {@link #unlockOutput()}.
    */
   void lockOutput() {
      outputLock_.lock();
   }

   /**
    * Call when done with the memory returned by {@link #retainedOutput(long)}.
    */
   void unlockOutput() {
      try {
         if (releaseOutputWhenIdle_) {
            releaseOutputWhenIdle_ = false;
            releaseRetainedOutput();
         }
      } finally {
         outputLock_.unlock();
      }
      if (releaseOutputWhenIdle_) {
         // requested between our check and the unlock
         requestOutputRelease();
      }
   }

   /**
    * Frees the memory held for {@link #retainedOutput(long)}: right away when it is not in
    * use, otherwise as soon as its current user is done with it.  Never blocks on that user.
    */
   void requestOutputRelease() {
      releaseOutputWhenIdle_ = true;
      if (outputLock_.tryLock()) {
         try {
            if (releaseOutputWhenIdle_) {
               releaseOutputWhenIdle_ = false;
               releaseRetainedOutput();
            }
         } finally {
            outputLock_.unlock();
         }
      }
   }

   /**
    * Returns GPU memory of exactly the given size that stays allocated between calls.
    * The first use of newly allocated GPU memory is slow (more than 100 ms for a few GB),
    * so that reusing the output volume saves that time for every stack.
    * When the size differs from the previous call, the memory is reallocated.
    * Callers must call {@link #lockOutput()} before and {@link #unlockOutput()} after using
    * the memory, and must not free it.
    *
    * @param bytes number of bytes
    * @return device pointer
    */
   synchronized long retainedOutput(long bytes) throws IOException {
      if (retained_ != 0 && retainedBytes_ == bytes) {
         return retained_;
      }
      releaseRetainedOutput();
      retained_ = alloc(bytes);
      retainedBytes_ = bytes;
      return retained_;
   }

   /**
    * Size in bytes of the memory that is currently held for {@link #retainedOutput(long)},
    * 0 if none.
    */
   synchronized long retainedOutputBytes() {
      return retained_ == 0 ? 0 : retainedBytes_;
   }

   /**
    * Frees the memory held for {@link #retainedOutput(long)}.
    */
   synchronized void releaseRetainedOutput() {
      free(retained_);
      retained_ = 0;
      retainedBytes_ = 0;
   }

   /**
    * Copies pixels to the GPU.
    *
    * @param devicePointer destination buffer
    * @param byteOffset    offset in bytes into the destination buffer
    * @param pixels        byte[] or short[]
    */
   void upload(long devicePointer, long byteOffset, Object pixels) throws IOException {
      checkPixels(pixels);
      context_.upload(devicePointer, byteOffset, pixels);
   }

   /**
    * Copies pixels from the GPU.
    *
    * @param devicePointer source buffer
    * @param byteOffset    offset in bytes into the source buffer
    * @param pixels        byte[] or short[], will be filled completely
    */
   void download(long devicePointer, long byteOffset, Object pixels) throws IOException {
      checkPixels(pixels);
      context_.download(devicePointer, byteOffset, pixels);
   }

   /**
    * Affine transform of a volume with linear interpolation.
    *
    * @param bytesPerPixel 1 or 2
    * @param in            device pointer to input volume (x fastest, then y, then z)
    * @param out           device pointer to output volume
    * @param matrix        12 floats (3 rows of 4), mapping output pixel coordinates to input
    *                      pixel coordinates (pixel centers are at +0.5)
    */
   void affineTransform(int bytesPerPixel,
                        long in, int inWidth, int inHeight, int inDepth,
                        long out, int outWidth, int outHeight, int outDepth,
                        float[] matrix) throws IOException {
      if (matrix.length != 12) {
         throw new IllegalArgumentException("Matrix needs 12 elements");
      }
      final long mat = context_.alloc(4L * matrix.length);
      try {
         context_.upload(mat, 0, matrix);
         final int block = 8;
         context_.launch("affine_transform_3d" + suffix(bytesPerPixel),
                  new int[] {CudaContext.blocks(outWidth, block),
                     CudaContext.blocks(outHeight, block),
                     CudaContext.blocks(outDepth, block)},
                  new int[] {block, block, block},
                  in, inWidth, inHeight, inDepth, out, outWidth, outHeight, outDepth, mat);
      } finally {
         context_.free(mat);
      }
   }

   /**
    * Projects a volume along one of its axes.  Output sizes (width x height):
    * AXIS_Z: width x height, AXIS_Y: width x depth, AXIS_X: depth x height.
    *
    * @param axis          AXIS_X, AXIS_Y, or AXIS_Z
    * @param bytesPerPixel 1 or 2
    * @param volume        device pointer to the volume
    * @param out           device pointer to the output image
    * @param max           true: maximum intensity projection, false: average
    */
   void project(int axis, int bytesPerPixel, long volume,
                int width, int height, int depth,
                long out, boolean max) throws IOException {
      final String name;
      final int outWidth;
      final int outHeight;
      switch (axis) {
         case AXIS_X:
            name = "project_x";
            outWidth = depth;
            outHeight = height;
            break;
         case AXIS_Y:
            name = "project_y";
            outWidth = width;
            outHeight = depth;
            break;
         case AXIS_Z:
            name = "project_z";
            outWidth = width;
            outHeight = height;
            break;
         default:
            throw new IllegalArgumentException("Unknown axis");
      }
      final int block = 16;
      context_.launch(name + suffix(bytesPerPixel),
               new int[] {CudaContext.blocks(outWidth, block),
                  CudaContext.blocks(outHeight, block), 1},
               new int[] {block, block, 1},
               volume, width, height, depth, out, max ? 0 : 1);
   }

   /**
    * Destroys the CUDA context, which also releases all GPU memory allocated through it.
    */
   @Override
   public synchronized void close() {
      context_.close();
      retained_ = 0;
      retainedBytes_ = 0;
   }

   // ------------------------------------------------------------------------------------
   // Helpers
   // ------------------------------------------------------------------------------------

   private static void checkPixels(Object pixels) throws IOException {
      if (!(pixels instanceof byte[]) && !(pixels instanceof short[])) {
         throw new IOException("Unsupported pixel type for CUDA");
      }
   }

   private static String suffix(int bytesPerPixel) throws IOException {
      switch (bytesPerPixel) {
         case 1:
            return "_u8";
         case 2:
            return "_u16";
         default:
            throw new IOException("CUDA deskew only supports 8 and 16 bit images");
      }
   }
}
