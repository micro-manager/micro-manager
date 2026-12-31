package org.micromanager.cuda;

import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Platform;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Detection of NVIDIA's FFT library cuFFT, which is only present on computers on which
 * the CUDA toolkit (or at least its cuFFT redistributable) was installed.  Code that
 * needs FFTs on the GPU should work without it, and use it when it is there: cuFFT is
 * considerably faster than simple FFT kernels, in particular for sizes that are not a
 * power of two.
 */
public final class CudaFftLibrary {
   private static boolean probed_ = false;
   private static CufftLibrary lib_;
   private static String libraryName_ = "";
   private static String unavailableReason_ = "";

   private CudaFftLibrary() {
   }

   /**
    * Whether cuFFT was found and could be loaded.  Never throws.  Note that a cuFFT that
    * is newer than the NVIDIA driver can be loaded, but fails when a plan is created.
    */
   public static synchronized boolean isAvailable() {
      probe();
      return lib_ != null;
   }

   /**
    * Human readable explanation why cuFFT can not be used, empty String when it can.
    */
   public static synchronized String unavailableReason() {
      probe();
      return unavailableReason_;
   }

   /**
    * Name of the library that was loaded, for instance "cufft64_11"; empty when none.
    */
   public static synchronized String libraryName() {
      probe();
      return libraryName_;
   }

   static synchronized CufftLibrary library() {
      probe();
      return lib_;
   }

   private static void probe() {
      if (probed_) {
         return;
      }
      probed_ = true;
      try {
         if (!CudaDriver.isAvailable()) {
            unavailableReason_ = CudaDriver.unavailableReason();
            return;
         }
         final String[] candidates;
         if (Platform.isWindows()) {
            candidates = new String[] {"cufft64_12", "cufft64_11", "cufft64_10"};
         } else if (Platform.isLinux()) {
            candidates = new String[] {"cufft", "libcufft.so.12", "libcufft.so.11",
               "libcufft.so.10"};
         } else {
            unavailableReason_ = "cuFFT is not supported on this platform";
            return;
         }
         final List<String> directories = toolkitDirectories();
         for (String candidate : candidates) {
            for (String directory : directories) {
               NativeLibrary.addSearchPath(candidate, directory);
            }
            try {
               lib_ = (CufftLibrary) Native.loadLibrary(candidate, CufftLibrary.class);
               libraryName_ = candidate;
               return;
            } catch (UnsatisfiedLinkError e) {
               // try the next candidate
            }
         }
         unavailableReason_ = "cuFFT library not found (it is part of the NVIDIA CUDA toolkit)";
      } catch (Throwable t) {
         lib_ = null;
         unavailableReason_ = "cuFFT not usable: " + t;
      }
   }

   /**
    * Directories of CUDA toolkits that hold shared libraries, from the environment
    * variables the toolkit installer sets (CUDA_PATH, CUDA_PATH_V12_4, ...).  These are
    * searched in addition to the default locations (PATH, LD_LIBRARY_PATH, ...).
    */
   private static List<String> toolkitDirectories() {
      final List<String> result = new ArrayList<>();
      for (Map.Entry<String, String> entry : System.getenv().entrySet()) {
         final String name = entry.getKey().toUpperCase();
         if (!name.equals("CUDA_PATH") && !name.startsWith("CUDA_PATH_V")
                  && !name.equals("CUDA_HOME")) {
            continue;
         }
         for (String sub : new String[] {"bin", "bin" + File.separator + "x64", "lib64"}) {
            final File directory = new File(entry.getValue(), sub);
            if (directory.isDirectory() && !result.contains(directory.getPath())) {
               result.add(directory.getPath());
            }
         }
      }
      return result;
   }
}
