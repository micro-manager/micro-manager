package org.micromanager.cuda;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.LongByReference;
import com.sun.jna.ptr.PointerByReference;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * One CUDA context on one device: GPU memory, transfers, kernels that were compiled
 * to PTX beforehand (see {@link CudaDriver#readKernels(Class, String)}), and FFTs with
 * cuFFT on computers that have that library (see {@link CudaFftLibrary}).
 *
 * <p>CUDA contexts are bound to threads; every public method makes the context current
 * for the duration of the call, so instances can be used from any thread (one call at a
 * time).  Closing the context releases all GPU memory allocated through it.
 */
public final class CudaContext implements AutoCloseable {
   private final CudaLibrary lib_;
   private final int deviceIndex_;
   private final String deviceName_;
   private final Map<String, Pointer> functions_ = new HashMap<>();
   private final List<Pointer> modules_ = new ArrayList<>();
   private final List<Integer> fftPlans_ = new ArrayList<>();
   private Pointer context_;
   // page-locked host memory used as staging area for uploads and downloads
   private Pointer pinned_;
   private long pinnedBytes_;
   private boolean pinnedFailed_ = false;

   /**
    * Creates a CUDA context on the given device.
    *
    * @param deviceIndex index of the CUDA device, see {@link CudaDriver#deviceIndex(String)};
    *                    an index that does not exist selects the first device
    * @throws IOException when CUDA is not available, or the context can not be created
    */
   public CudaContext(int deviceIndex) throws IOException {
      if (!CudaDriver.isAvailable()) {
         throw new IOException(CudaDriver.unavailableReason());
      }
      lib_ = CudaDriver.library();
      List<String> names = CudaDriver.deviceNames();
      if (deviceIndex < 0 || deviceIndex >= names.size()) {
         deviceIndex = 0;
      }
      deviceIndex_ = deviceIndex;
      deviceName_ = names.get(deviceIndex);
      IntByReference device = new IntByReference();
      CudaDriver.check("cuDeviceGet", lib_.cuDeviceGet(device, deviceIndex));
      PointerByReference context = new PointerByReference();
      // cuCtxCreate makes the new context current on this thread
      CudaDriver.check("cuCtxCreate", lib_.cuCtxCreate(context, 0, device.getValue()));
      context_ = context.getValue();
      lib_.cuCtxPopCurrent(new PointerByReference());
   }

   public String deviceName() {
      return deviceName_;
   }

   public int deviceIndex() {
      return deviceIndex_;
   }

   /**
    * Whether this context was closed.  All calls that need the GPU then throw an
    * IOException.
    */
   public synchronized boolean isClosed() {
      return context_ == null;
   }

   /**
    * Loads precompiled kernels and looks up the given functions in them, after which they
    * can be started with {@link #launch}.
    *
    * @param ptx           NUL terminated PTX text, see {@link CudaDriver#readKernels}
    * @param functionNames names of the kernels
    * @throws CudaException when the driver does not accept the kernels (its code tells
    *                       why), or a function does not exist
    */
   public synchronized void loadModule(byte[] ptx, String... functionNames)
            throws IOException {
      push();
      try {
         PointerByReference module = new PointerByReference();
         CudaDriver.check("cuModuleLoadData", lib_.cuModuleLoadData(module, ptx));
         modules_.add(module.getValue());
         for (String name : functionNames) {
            PointerByReference function = new PointerByReference();
            CudaDriver.check("cuModuleGetFunction(" + name + ")",
                     lib_.cuModuleGetFunction(function, module.getValue(), name));
            functions_.put(name, function.getValue());
         }
      } finally {
         pop();
      }
   }

   /**
    * Free memory on the GPU in bytes.
    */
   public synchronized long freeMemory() throws IOException {
      push();
      try {
         LongByReference free = new LongByReference();
         LongByReference total = new LongByReference();
         CudaDriver.check("cuMemGetInfo", lib_.cuMemGetInfo(free, total));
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
   public synchronized long alloc(long bytes) throws IOException {
      push();
      try {
         LongByReference pointer = new LongByReference();
         CudaDriver.check("cuMemAlloc(" + bytes + " bytes)", lib_.cuMemAlloc(pointer, bytes));
         return pointer.getValue();
      } finally {
         pop();
      }
   }

   /**
    * Releases memory on the GPU.  Does nothing for a 0 pointer or after close().
    */
   public synchronized void free(long devicePointer) {
      if (devicePointer == 0 || context_ == null) {
         return;
      }
      if (lib_.cuCtxPushCurrent(context_) == 0) {
         lib_.cuMemFree(devicePointer);
         lib_.cuCtxPopCurrent(new PointerByReference());
      }
   }

   /**
    * Copies an array to the GPU.
    *
    * @param devicePointer destination buffer
    * @param byteOffset    offset in bytes into the destination buffer
    * @param data          byte[], short[] or float[]
    */
   public synchronized void upload(long devicePointer, long byteOffset, Object data)
            throws IOException {
      push();
      try {
         final long destination = devicePointer + byteOffset;
         if (data instanceof byte[]) {
            byte[] p = (byte[]) data;
            Pointer host = pinned(p.length);
            if (host != null) {
               host.write(0, p, 0, p.length);
               CudaDriver.check("cuMemcpyHtoD",
                        lib_.cuMemcpyHtoD(destination, host, p.length));
            } else {
               CudaDriver.check("cuMemcpyHtoD", lib_.cuMemcpyHtoD(destination, p, p.length));
            }
         } else if (data instanceof short[]) {
            short[] p = (short[]) data;
            Pointer host = pinned(2L * p.length);
            if (host != null) {
               host.write(0, p, 0, p.length);
               CudaDriver.check("cuMemcpyHtoD",
                        lib_.cuMemcpyHtoD(destination, host, 2L * p.length));
            } else {
               CudaDriver.check("cuMemcpyHtoD",
                        lib_.cuMemcpyHtoD(destination, p, 2L * p.length));
            }
         } else if (data instanceof float[]) {
            float[] p = (float[]) data;
            Pointer host = pinned(4L * p.length);
            if (host != null) {
               host.write(0, p, 0, p.length);
               CudaDriver.check("cuMemcpyHtoD",
                        lib_.cuMemcpyHtoD(destination, host, 4L * p.length));
            } else {
               CudaDriver.check("cuMemcpyHtoD",
                        lib_.cuMemcpyHtoD(destination, p, 4L * p.length));
            }
         } else {
            throw new IOException("Unsupported array type for CUDA");
         }
      } finally {
         pop();
      }
   }

   /**
    * Copies an array from the GPU.
    *
    * @param devicePointer source buffer
    * @param byteOffset    offset in bytes into the source buffer
    * @param data          byte[], short[] or float[], will be filled completely
    */
   public synchronized void download(long devicePointer, long byteOffset, Object data)
            throws IOException {
      push();
      try {
         final long source = devicePointer + byteOffset;
         if (data instanceof byte[]) {
            byte[] p = (byte[]) data;
            Pointer host = pinned(p.length);
            if (host != null) {
               CudaDriver.check("cuMemcpyDtoH", lib_.cuMemcpyDtoH(host, source, p.length));
               host.read(0, p, 0, p.length);
            } else {
               CudaDriver.check("cuMemcpyDtoH", lib_.cuMemcpyDtoH(p, source, p.length));
            }
         } else if (data instanceof short[]) {
            short[] p = (short[]) data;
            Pointer host = pinned(2L * p.length);
            if (host != null) {
               CudaDriver.check("cuMemcpyDtoH",
                        lib_.cuMemcpyDtoH(host, source, 2L * p.length));
               host.read(0, p, 0, p.length);
            } else {
               CudaDriver.check("cuMemcpyDtoH", lib_.cuMemcpyDtoH(p, source, 2L * p.length));
            }
         } else if (data instanceof float[]) {
            float[] p = (float[]) data;
            Pointer host = pinned(4L * p.length);
            if (host != null) {
               CudaDriver.check("cuMemcpyDtoH",
                        lib_.cuMemcpyDtoH(host, source, 4L * p.length));
               host.read(0, p, 0, p.length);
            } else {
               CudaDriver.check("cuMemcpyDtoH", lib_.cuMemcpyDtoH(p, source, 4L * p.length));
            }
         } else {
            throw new IOException("Unsupported array type for CUDA");
         }
      } finally {
         pop();
      }
   }

   /**
    * Starts a kernel and waits for it to finish.
    *
    * @param functionName name of a kernel that was loaded with {@link #loadModule}
    * @param grid         number of blocks in x, y and z
    * @param block        number of threads per block in x, y and z
    * @param args         kernel arguments; Long (device pointer), Integer, or Float
    */
   public synchronized void launch(String functionName, int[] grid, int[] block,
                                   Object... args) throws IOException {
      Pointer function = functions_.get(functionName);
      if (function == null) {
         throw new IOException("Unknown CUDA kernel: " + functionName);
      }
      push();
      try {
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
         CudaDriver.check(functionName, lib_.cuLaunchKernel(function,
                  grid[0], grid[1], grid[2], block[0], block[1], block[2],
                  0, null, pointers, null));
         CudaDriver.check(functionName, lib_.cuCtxSynchronize());
         // make sure the argument memory is not garbage collected before the launch
         // completed
         if (values.size() == 0 || pointers.size() == 0) {
            throw new IllegalStateException();
         }
      } finally {
         pop();
      }
   }

   /**
    * Creates a cuFFT plan for single precision complex to complex transforms of a 2D or
    * 3D array in this context.  The array is in row-major order (x runs fastest).
    * Only possible when {@link CudaFftLibrary#isAvailable()}.
    *
    * @param depth  number of planes, 1 for a 2D transform
    * @param height number of rows
    * @param width  number of columns
    * @return handle of the plan, for {@link #executeFft} and {@link #destroyFftPlan}
    * @throws IOException when cuFFT is not available or can not create the plan, for
    *                     instance for lack of GPU memory or because cuFFT and the NVIDIA
    *                     driver do not match
    */
   public synchronized int createFftPlan(int depth, int height, int width)
            throws IOException {
      final CufftLibrary cufft = CudaFftLibrary.library();
      if (cufft == null) {
         throw new IOException(CudaFftLibrary.unavailableReason());
      }
      push();
      try {
         final IntByReference plan = new IntByReference();
         final int result;
         try {
            result = depth > 1
                  ? cufft.cufftPlan3d(plan, depth, height, width, CufftLibrary.CUFFT_C2C)
                  : cufft.cufftPlan2d(plan, height, width, CufftLibrary.CUFFT_C2C);
         } catch (UnsatisfiedLinkError e) {
            throw new IOException("cuFFT can not be used: " + e.getMessage());
         }
         if (result != 0) {
            throw new IOException("cuFFT can not create a plan for " + depth + " x "
                     + height + " x " + width + " (" + fftErrorName(result) + ")");
         }
         fftPlans_.add(plan.getValue());
         return plan.getValue();
      } finally {
         pop();
      }
   }

   /**
    * Transforms an array in place with a plan of {@link #createFftPlan}.  The transform
    * is not normalized: forward followed by inverse multiplies by the number of elements.
    *
    * @param plan          handle of the plan
    * @param devicePointer complex array (pairs of floats) with the dimensions of the plan
    * @param forward       true for the forward transform, false for the inverse
    */
   public synchronized void executeFft(int plan, long devicePointer, boolean forward)
            throws IOException {
      final CufftLibrary cufft = CudaFftLibrary.library();
      if (cufft == null || !fftPlans_.contains(plan)) {
         throw new IOException("No such cuFFT plan");
      }
      push();
      try {
         final int result = cufft.cufftExecC2C(plan, devicePointer, devicePointer,
                  forward ? CufftLibrary.CUFFT_FORWARD : CufftLibrary.CUFFT_INVERSE);
         if (result != 0) {
            throw new IOException("cuFFT failed (" + fftErrorName(result) + ")");
         }
         CudaDriver.check("cuFFT", lib_.cuCtxSynchronize());
      } finally {
         pop();
      }
   }

   /**
    * Releases a plan of {@link #createFftPlan}, and the GPU memory it holds.  Does nothing
    * for an unknown plan or after close().
    */
   public synchronized void destroyFftPlan(int plan) {
      final CufftLibrary cufft = CudaFftLibrary.library();
      if (cufft == null || context_ == null || !fftPlans_.remove((Integer) plan)) {
         return;
      }
      if (lib_.cuCtxPushCurrent(context_) == 0) {
         cufft.cufftDestroy(plan);
         lib_.cuCtxPopCurrent(new PointerByReference());
      }
   }

   private static String fftErrorName(int result) {
      switch (result) {
         case 1:
            return "invalid plan (1)";
         case 2:
            return "out of GPU memory (2)";
         case 3:
            return "invalid type (3)";
         case 4:
            return "invalid value (4)";
         case 5:
            return "internal error (5)";
         case 6:
            return "execution failed (6)";
         case 7:
            return "setup failed (7)";
         case 8:
            return "invalid size (8)";
         default:
            return "cuFFT error code " + result;
      }
   }

   /**
    * Number of blocks of the given size needed to cover the given number of elements.
    */
   public static int blocks(int size, int blockSize) {
      return Math.max(1, (size + blockSize - 1) / blockSize);
   }

   /**
    * Destroys the CUDA context, which also releases all GPU memory allocated through it.
    */
   @Override
   public synchronized void close() {
      if (context_ != null) {
         if (lib_.cuCtxPushCurrent(context_) == 0) {
            final CufftLibrary cufft = CudaFftLibrary.library();
            if (cufft != null) {
               for (int plan : fftPlans_) {
                  cufft.cufftDestroy(plan);
               }
            }
            for (Pointer module : modules_) {
               lib_.cuModuleUnload(module);
            }
            if (pinned_ != null) {
               lib_.cuMemFreeHost(pinned_);
            }
            lib_.cuCtxPopCurrent(new PointerByReference());
         }
         lib_.cuCtxDestroy(context_);
         context_ = null;
         modules_.clear();
         fftPlans_.clear();
         pinned_ = null;
         pinnedBytes_ = 0;
         functions_.clear();
      }
   }

   private void push() throws IOException {
      if (context_ == null) {
         throw new IOException("CUDA context was closed");
      }
      CudaDriver.check("cuCtxPushCurrent", lib_.cuCtxPushCurrent(context_));
   }

   private void pop() {
      lib_.cuCtxPopCurrent(new PointerByReference());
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
}
