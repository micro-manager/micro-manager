package org.micromanager.cuda;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Platform;
import com.sun.jna.ptr.IntByReference;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Detection of, and access to, the CUDA driver API of an NVIDIA GPU.  Only the NVIDIA
 * display driver is needed, not the CUDA toolkit.
 *
 * <p>Use {@link #isAvailable()} before anything else: it is false (and never throws) on
 * machines without an NVIDIA driver or without a CUDA capable device.  Work on the GPU is
 * done through a {@link CudaContext}.
 */
public final class CudaDriver {
   private static final Set<String> V2_FUNCTIONS = new HashSet<>(Arrays.asList(
            "cuDeviceTotalMem", "cuCtxCreate", "cuCtxDestroy", "cuCtxPushCurrent",
            "cuCtxPopCurrent", "cuMemGetInfo", "cuMemAlloc", "cuMemFree", "cuMemcpyHtoD",
            "cuMemcpyDtoH", "cuMemAllocHost"));

   private static boolean probed_ = false;
   private static boolean unusable_ = false; // see markUnusable()
   private static CudaLibrary lib_;
   private static String unavailableReason_ = "";
   private static List<String> deviceNames_ = Collections.emptyList();

   private CudaDriver() {
   }

   /**
    * Whether CUDA can be used on this computer.  Never throws.
    * The (cheap) detection is carried out once, the result is cached.
    */
   public static synchronized boolean isAvailable() {
      probe();
      return lib_ != null && !unusable_;
   }

   /**
    * Human readable explanation why CUDA can not be used, empty String when it can.
    */
   public static synchronized String unavailableReason() {
      probe();
      return unavailableReason_;
   }

   /**
    * Names of the CUDA devices, prefixed with their index (for instance "0: NVIDIA RTX A4000")
    * so that multiple identical cards can be distinguished.  Empty when CUDA is unavailable.
    */
   public static synchronized List<String> deviceNames() {
      probe();
      return deviceNames_;
   }

   /**
    * Translates a name as returned by {@link #deviceNames()} into a device index.
    *
    * @param name device name, may be null
    * @return index of the device, 0 (the first device) if the name is not known
    */
   public static synchronized int deviceIndex(String name) {
      probe();
      int index = deviceNames_.indexOf(name);
      return Math.max(index, 0);
   }

   /**
    * Declares CUDA unusable until the application is restarted: {@link #isAvailable()}
    * returns false from now on, with the given reason.  For problems that will not go
    * away, such as a driver that refuses to work after an error in a kernel.
    */
   public static synchronized void markUnusable(String reason) {
      unusable_ = true;
      unavailableReason_ = reason;
   }

   /**
    * The binding to the driver, null when CUDA is not available.
    */
   static synchronized CudaLibrary library() {
      probe();
      return lib_;
   }

   private static void probe() {
      if (probed_) {
         return;
      }
      probed_ = true;
      try {
         if (Native.POINTER_SIZE != 8 || Native.SIZE_T_SIZE != 8) {
            unavailableReason_ = "CUDA needs a 64-bit Java";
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

   /**
    * Reads precompiled kernels (a PTX text) from a resource, in the form needed by
    * {@link CudaContext#loadModule(byte[])}.
    *
    * @param owner class whose class loader holds the resource
    * @param path  resource path, for instance "/org/micromanager/deskew/deskew_kernels.ptx"
    * @return the NUL terminated text
    * @throws IOException when the resource does not exist or can not be read
    */
   public static byte[] readKernels(Class<?> owner, String path) throws IOException {
      try (InputStream in = owner.getResourceAsStream(path)) {
         if (in == null) {
            throw new IOException("CUDA kernels not found: " + path);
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

   /**
    * Throws a {@link CudaException} unless the result of a driver call is CUDA_SUCCESS.
    *
    * @param what   description of the call, used in the message
    * @param result the CUresult
    */
   public static void check(String what, int result) throws CudaException {
      if (result != 0) {
         throw new CudaException("CUDA error in " + what + ": " + errorName(result), result);
      }
   }

   /**
    * Readable name of a CUresult.
    */
   public static String errorName(int result) {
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
