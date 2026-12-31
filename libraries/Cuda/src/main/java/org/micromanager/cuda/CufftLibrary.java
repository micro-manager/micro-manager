package org.micromanager.cuda;

import com.sun.jna.Library;
import com.sun.jna.ptr.IntByReference;

/**
 * Minimal JNA binding to NVIDIA's FFT library cuFFT (cufft64_NN.dll on Windows,
 * libcufft.so on Linux).  Unlike the CUDA driver API (see {@link CudaLibrary}), cuFFT is
 * not installed by the display driver: it is part of the CUDA toolkit.  Use it through
 * {@link CudaContext}, after checking {@link CudaFftLibrary#isAvailable()}.
 *
 * <p>All functions return a cufftResult (0 == CUFFT_SUCCESS).  A cufftHandle is a 32-bit
 * integer, device memory is passed as a 64-bit integer (as in {@link CudaLibrary}).
 * Transforms are not normalized.  Data is in row-major order: the last dimension given
 * to a plan runs fastest in memory.
 */
public interface CufftLibrary extends Library {
   int CUFFT_C2C = 0x29;
   int CUFFT_FORWARD = -1;
   int CUFFT_INVERSE = 1;

   int cufftPlan2d(IntByReference plan, int nx, int ny, int type);

   int cufftPlan3d(IntByReference plan, int nx, int ny, int nz, int type);

   /**
    * Single precision complex to complex transform; in place when idata equals odata.
    */
   int cufftExecC2C(int plan, long idata, long odata, int direction);

   int cufftDestroy(int plan);
}
