package org.micromanager.deskew;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.LongByReference;
import com.sun.jna.ptr.PointerByReference;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Runs the deskew kernels (affine transform and projections) on an NVIDIA GPU using the
 * CUDA driver API.  This is the only class that talks to {@link CudaLibrary}.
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
   private static final Set<String> V2_FUNCTIONS = new HashSet<>(Arrays.asList(
            "cuDeviceTotalMem", "cuCtxCreate", "cuCtxDestroy", "cuCtxPushCurrent",
            "cuCtxPopCurrent", "cuMemGetInfo", "cuMemAlloc", "cuMemFree", "cuMemcpyHtoD",
            "cuMemcpyDtoH", "cuMemAllocHost"));
   private static final String[] FUNCTION_NAMES = {
      "affine_transform_3d_u8", "affine_transform_3d_u16",
      "project_x_u8", "project_x_u16",
      "project_y_u8", "project_y_u16",
      "project_z_u8", "project_z_u16"};

   private static boolean probed_ = false;
   private static boolean unusable_ = false; // see markUnusable()
   private static CudaLibrary lib_;
   private static String unavailableReason_ = "";
   private static List<String> deviceNames_ = Collections.emptyList();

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
   private final String deviceName_;
   private final Map<String, Pointer> functions_ = new HashMap<>();
   private Pointer context_;
   private Pointer module_;
   // page-locked host memory used as staging area for uploads and downloads
   private Pointer pinned_;
   private long pinnedBytes_;
   private boolean pinnedFailed_ = false;

   // ------------------------------------------------------------------------------------
   // Static part: detection of CUDA
   // ------------------------------------------------------------------------------------

   /**
    * Whether deskewing with CUDA is possible on this computer.  Never throws.
    * The (cheap) detection is carried out once, the result is cached.
    */
   static synchronized boolean isAvailable() {
      probe();
      return lib_ != null && !unusable_;
   }

   /**
    * Human readable explanation why CUDA can not be used, empty String when it can.
    */
   static synchronized String unavailableReason() {
      probe();
      return unavailableReason_;
   }

   /**
    * Names of the CUDA devices, prefixed with their index (for instance "0: NVIDIA RTX A4000")
    * so that multiple identical cards can be distinguished.  Empty when CUDA is unavailable.
    */
   static synchronized List<String> deviceNames() {
      probe();
      return deviceNames_;
   }

   /**
    * Translates a name as returned by {@link #deviceNames()} into a device index.
    *
    * @param name device name, may be null
    * @return index of the device, 0 (the first device) if the name is not known
    */
   static synchronized int deviceIndex(String name) {
      probe();
      int index = deviceNames_.indexOf(name);
      return Math.max(index, 0);
   }

   private static void probe() {
      if (probed_) {
         return;
      }
      probed_ = true;
      try {
         if (Native.POINTER_SIZE != 8 || Native.SIZE_T_SIZE != 8) {
            unavailableReason_ = "CUDA deskew needs a 64-bit Java";
            return;
         }
         CudaLibrary lib = loadLibrary();
         if (lib == null) {
            unavailableReason_ = "No NVIDIA CUDA driver found";
            return;
         }
         int result = lib.cuInit(0);
         if (result != 0) {
            unavailableReason_ = "CUDA initialization failed: " + errorName(result);
            return;
         }
         IntByReference count = new IntByReference();
         result = lib.cuDeviceGetCount(count);
         if (result != 0 || count.getValue() < 1) {
            unavailableReason_ = "No CUDA capable GPU found";
            return;
         }
         List<String> names = new ArrayList<>();
         for (int i = 0; i < count.getValue(); i++) {
            IntByReference device = new IntByReference();
            byte[] name = new byte[256];
            if (lib.cuDeviceGet(device, i) == 0
                     && lib.cuDeviceGetName(name, name.length, device.getValue()) == 0) {
               names.add(i + ": " + Native.toString(name));
            } else {
               names.add(i + ": CUDA device");
            }
         }
         if (CudaDeskew.class.getResource(PTX_RESOURCE) == null) {
            unavailableReason_ = "CUDA GPU found, but the CUDA deskew kernels "
                     + "(deskew_kernels.ptx) are not included in this build";
            return;
         }
         deviceNames_ = Collections.unmodifiableList(names);
         lib_ = lib;
      } catch (Throwable t) {
         // UnsatisfiedLinkError, NoClassDefFoundError (JNA missing), ...
         lib_ = null;
         deviceNames_ = Collections.emptyList();
         unavailableReason_ = "CUDA not usable: " + t;
      }
   }

   private static CudaLibrary loadLibrary() {
      final String[] candidates;
      if (Platform.isWindows()) {
         candidates = new String[] {"nvcuda"};
      } else if (Platform.isLinux()) {
         candidates = new String[] {"cuda", "libcuda.so.1"};
      } else {
         return null;
      }
      Map<String, Object> options = new HashMap<>();
      options.put(Library.OPTION_FUNCTION_MAPPER, new com.sun.jna.FunctionMapper() {
         @Override
         public String getFunctionName(NativeLibrary library, Method method) {
            String name = method.getName();
            return V2_FUNCTIONS.contains(name) ? name + "_v2" : name;
         }
      });
      for (String candidate : candidates) {
         try {
            return (CudaLibrary) Native.loadLibrary(candidate, CudaLibrary.class, options);
         } catch (UnsatisfiedLinkError e) {
            // try the next candidate
         }
      }
      return null;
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
    * away, such as a driver that does not accept our kernels, or a driver that refuses to
    * work after an error in a kernel.
    */
   static synchronized void markUnusable(String reason) {
      unusable_ = true;
      unavailableReason_ = reason;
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
      List<String> names = deviceNames();
      if (deviceIndex < 0 || deviceIndex >= names.size()) {
         deviceIndex = 0;
      }
      deviceIndex_ = deviceIndex;
      deviceName_ = names.get(deviceIndex);
      IntByReference device = new IntByReference();
      check("cuDeviceGet", lib_.cuDeviceGet(device, deviceIndex));
      PointerByReference context = new PointerByReference();
      // cuCtxCreate makes the new context current on this thread
      check("cuCtxCreate", lib_.cuCtxCreate(context, 0, device.getValue()));
      context_ = context.getValue();
      boolean success = false;
      try {
         PointerByReference module = new PointerByReference();
         int result = lib_.cuModuleLoadData(module, readPtx());
         if (result != 0) {
            final String message = "The CUDA deskew kernels can not be loaded on "
                     + deviceName_ + " (" + errorName(result) + ").  The NVIDIA driver may "
                     + "be too old for these kernels.";
            if (result == 200 || result == 218 || result == 222) {
               // The driver does not accept our kernels.  That will not change, so do
               // no longer offer CUDA (isAvailable() returns false from now on).
               markUnusable(message);
            }
            throw new CudaException(message, result);
         }
         module_ = module.getValue();
         for (String name : FUNCTION_NAMES) {
            PointerByReference function = new PointerByReference();
            check("cuModuleGetFunction(" + name + ")",
                     lib_.cuModuleGetFunction(function, module_, name));
            functions_.put(name, function.getValue());
         }
         success = true;
      } finally {
         lib_.cuCtxPopCurrent(new PointerByReference());
         if (!success) {
            lib_.cuCtxDestroy(context_);
            context_ = null;
         }
      }
   }

   String deviceName() {
      return deviceName_;
   }

   /**
    * Whether this instance was closed.  All calls that need the GPU then throw an
    * IOException.
    */
   synchronized boolean isClosed() {
      return context_ == null;
   }

   /**
    * Free memory on the GPU in bytes.
    */
   synchronized long freeMemory() throws IOException {
      push();
      try {
         LongByReference free = new LongByReference();
         LongByReference total = new LongByReference();
         check("cuMemGetInfo", lib_.cuMemGetInfo(free, total));
         return free.getValue();
      } finally {
         pop();
      }
   }

   /**
    * Allocates memory on the GPU.
    *
    * @param bytes number of bytes
    * @return device pointer, to be released with {@link #free(long)}
    */
   synchronized long alloc(long bytes) throws IOException {
      push();
      try {
         LongByReference pointer = new LongByReference();
         check("cuMemAlloc(" + bytes + " bytes)", lib_.cuMemAlloc(pointer, bytes));
         return pointer.getValue();
      } finally {
         pop();
      }
   }

   /**
    * Releases memory on the GPU.  Does nothing for a 0 pointer or after close().
    */
   synchronized void free(long devicePointer) {
      if (devicePointer == 0 || context_ == null) {
         return;
      }
      if (lib_.cuCtxPushCurrent(context_) == 0) {
         lib_.cuMemFree(devicePointer);
         lib_.cuCtxPopCurrent(new PointerByReference());
      }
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
   synchronized void upload(long devicePointer, long byteOffset, Object pixels)
            throws IOException {
      push();
      try {
         if (pixels instanceof byte[]) {
            byte[] p = (byte[]) pixels;
            Pointer host = pinned(p.length);
            if (host != null) {
               host.write(0, p, 0, p.length);
               check("cuMemcpyHtoD",
                        lib_.cuMemcpyHtoD(devicePointer + byteOffset, host, p.length));
            } else {
               check("cuMemcpyHtoD",
                        lib_.cuMemcpyHtoD(devicePointer + byteOffset, p, p.length));
            }
         } else if (pixels instanceof short[]) {
            short[] p = (short[]) pixels;
            Pointer host = pinned(2L * p.length);
            if (host != null) {
               host.write(0, p, 0, p.length);
               check("cuMemcpyHtoD",
                        lib_.cuMemcpyHtoD(devicePointer + byteOffset, host, 2L * p.length));
            } else {
               check("cuMemcpyHtoD",
                        lib_.cuMemcpyHtoD(devicePointer + byteOffset, p, 2L * p.length));
            }
         } else {
            throw new IOException("Unsupported pixel type for CUDA");
         }
      } finally {
         pop();
      }
   }

   /**
    * Copies pixels from the GPU.
    *
    * @param devicePointer source buffer
    * @param byteOffset    offset in bytes into the source buffer
    * @param pixels        byte[] or short[], will be filled completely
    */
   synchronized void download(long devicePointer, long byteOffset, Object pixels)
            throws IOException {
      push();
      try {
         if (pixels instanceof byte[]) {
            byte[] p = (byte[]) pixels;
            Pointer host = pinned(p.length);
            if (host != null) {
               check("cuMemcpyDtoH",
                        lib_.cuMemcpyDtoH(host, devicePointer + byteOffset, p.length));
               host.read(0, p, 0, p.length);
            } else {
               check("cuMemcpyDtoH",
                        lib_.cuMemcpyDtoH(p, devicePointer + byteOffset, p.length));
            }
         } else if (pixels instanceof short[]) {
            short[] p = (short[]) pixels;
            Pointer host = pinned(2L * p.length);
            if (host != null) {
               check("cuMemcpyDtoH",
                        lib_.cuMemcpyDtoH(host, devicePointer + byteOffset, 2L * p.length));
               host.read(0, p, 0, p.length);
            } else {
               check("cuMemcpyDtoH",
                        lib_.cuMemcpyDtoH(p, devicePointer + byteOffset, 2L * p.length));
            }
         } else {
            throw new IOException("Unsupported pixel type for CUDA");
         }
      } finally {
         pop();
      }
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
   synchronized void affineTransform(int bytesPerPixel,
                                     long in, int inWidth, int inHeight, int inDepth,
                                     long out, int outWidth, int outHeight, int outDepth,
                                     float[] matrix) throws IOException {
      if (matrix.length != 12) {
         throw new IllegalArgumentException("Matrix needs 12 elements");
      }
      push();
      long mat = 0;
      try {
         LongByReference pointer = new LongByReference();
         check("cuMemAlloc", lib_.cuMemAlloc(pointer, 4L * matrix.length));
         mat = pointer.getValue();
         check("cuMemcpyHtoD", lib_.cuMemcpyHtoD(mat, matrix, 4L * matrix.length));
         final int block = 8;
         launch("affine_transform_3d" + suffix(bytesPerPixel),
                  new int[] {blocks(outWidth, block), blocks(outHeight, block),
                     blocks(outDepth, block)},
                  new int[] {block, block, block},
                  in, inWidth, inHeight, inDepth, out, outWidth, outHeight, outDepth, mat);
      } finally {
         if (mat != 0) {
            lib_.cuMemFree(mat);
         }
         pop();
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
   synchronized void project(int axis, int bytesPerPixel, long volume,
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
      push();
      try {
         final int block = 16;
         launch(name + suffix(bytesPerPixel),
                  new int[] {blocks(outWidth, block), blocks(outHeight, block), 1},
                  new int[] {block, block, 1},
                  volume, width, height, depth, out, max ? 0 : 1);
      } finally {
         pop();
      }
   }

   /**
    * Destroys the CUDA context, which also releases all GPU memory allocated through it.
    */
   @Override
   public synchronized void close() {
      if (context_ != null) {
         if (lib_.cuCtxPushCurrent(context_) == 0) {
            if (module_ != null) {
               lib_.cuModuleUnload(module_);
            }
            if (pinned_ != null) {
               lib_.cuMemFreeHost(pinned_);
            }
            lib_.cuCtxPopCurrent(new PointerByReference());
         }
         lib_.cuCtxDestroy(context_);
         context_ = null;
         module_ = null;
         pinned_ = null;
         pinnedBytes_ = 0;
         retained_ = 0;
         retainedBytes_ = 0;
         functions_.clear();
      }
   }

   // ------------------------------------------------------------------------------------
   // Helpers
   // ------------------------------------------------------------------------------------

   private void push() throws IOException {
      if (context_ == null) {
         throw new IOException("CUDA context was closed");
      }
      check("cuCtxPushCurrent", lib_.cuCtxPushCurrent(context_));
   }

   /**
    * Returns page-locked host memory of at least the given size, to be used as staging
    * area for a transfer.  The buffer is kept and reused until close().  The context must
    * be current.
    *
    * @return the buffer, or null when page-locked memory can not be allocated (callers
    *         then transfer directly from/to the Java array, which is slower)
    */
   private Pointer pinned(long bytes) {
      if (pinned_ != null && pinnedBytes_ >= bytes) {
         return pinned_;
      }
      if (pinnedFailed_) {
         return null;
      }
      if (pinned_ != null) {
         lib_.cuMemFreeHost(pinned_);
         pinned_ = null;
         pinnedBytes_ = 0;
      }
      try {
         PointerByReference pointer = new PointerByReference();
         if (lib_.cuMemAllocHost(pointer, bytes) == 0 && pointer.getValue() != null) {
            pinned_ = pointer.getValue();
            pinnedBytes_ = bytes;
            return pinned_;
         }
      } catch (UnsatisfiedLinkError e) {
         // function not exported by this driver, use the slow path
      }
      pinnedFailed_ = true;
      return null;
   }

   private void pop() {
      lib_.cuCtxPopCurrent(new PointerByReference());
   }

   /**
    * Launches a kernel and waits for it to finish.  The context must be current.
    *
    * @param args kernel arguments; Long (device pointer), Integer, or Float
    */
   private void launch(String functionName, int[] grid, int[] block, Object... args)
            throws IOException {
      Pointer function = functions_.get(functionName);
      if (function == null) {
         throw new IOException("Unknown CUDA kernel: " + functionName);
      }
      // kernelParams is an array of pointers, one to each argument value
      final int slot = 8;
      Memory values = new Memory((long) slot * args.length);
      Memory pointers = new Memory((long) Native.POINTER_SIZE * args.length);
      for (int i = 0; i < args.length; i++) {
         long offset = (long) slot * i;
         if (args[i] instanceof Long) {
            values.setLong(offset, (Long) args[i]);
         } else if (args[i] instanceof Integer) {
            values.setInt(offset, (Integer) args[i]);
         } else if (args[i] instanceof Float) {
            values.setFloat(offset, (Float) args[i]);
         } else {
            throw new IllegalArgumentException("Unsupported kernel argument type");
         }
         pointers.setPointer((long) Native.POINTER_SIZE * i, values.share(offset));
      }
      check(functionName, lib_.cuLaunchKernel(function,
               grid[0], grid[1], grid[2], block[0], block[1], block[2],
               0, null, pointers, null));
      check(functionName, lib_.cuCtxSynchronize());
      // make sure the argument memory is not garbage collected before the launch completed
      if (values.size() == 0 || pointers.size() == 0) {
         throw new IllegalStateException();
      }
   }

   private static int blocks(int size, int blockSize) {
      return Math.max(1, (size + blockSize - 1) / blockSize);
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

   private static byte[] readPtx() throws IOException {
      try (InputStream in = CudaDeskew.class.getResourceAsStream(PTX_RESOURCE)) {
         if (in == null) {
            throw new IOException("CUDA deskew kernels not found");
         }
         ByteArrayOutputStream out = new ByteArrayOutputStream();
         byte[] buffer = new byte[8192];
         int n;
         while ((n = in.read(buffer)) > 0) {
            out.write(buffer, 0, n);
         }
         out.write(0); // cuModuleLoadData needs a NUL terminated text
         return out.toByteArray();
      }
   }

   private static void check(String what, int result) throws IOException {
      if (result != 0) {
         throw new CudaException("CUDA error in " + what + ": " + errorName(result), result);
      }
   }

   /**
    * A failed call into the CUDA driver.
    */
   static final class CudaException extends IOException {
      private static final long serialVersionUID = 1L;
      private static final int OUT_OF_MEMORY = 2;
      private final int code_;

      CudaException(String message, int code) {
         super(message);
         code_ = code;
      }

      /**
       * The CUresult returned by the driver.
       */
      int code() {
         return code_;
      }

      /**
       * Whether the CUDA context can still be used.  That is only certain when memory
       * could not be allocated; after errors in a kernel the context is lost for good.
       */
      boolean contextStillUsable() {
         return code_ == OUT_OF_MEMORY;
      }
   }

   private static String errorName(int result) {
      switch (result) {
         case 1:
            return "invalid value (1)";
         case 2:
            return "out of GPU memory (2)";
         case 3:
            return "not initialized (3)";
         case 100:
            return "no CUDA capable device (100)";
         case 101:
            return "invalid device (101)";
         case 200:
            return "invalid kernel image (200)";
         case 201:
            return "invalid context (201)";
         case 209:
            return "no binary for this GPU (209)";
         case 218:
            return "invalid PTX (218)";
         case 222:
            return "unsupported PTX version (222)";
         case 500:
            return "not found (500)";
         case 700:
            return "illegal address (700)";
         case 719:
            return "launch failed (719)";
         default:
            return "CUDA error code " + result;
      }
   }
}
