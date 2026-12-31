package org.micromanager.cuda;

import com.sun.jna.Library;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.LongByReference;
import com.sun.jna.ptr.PointerByReference;

/**
 * Minimal JNA binding to the CUDA driver API (nvcuda.dll on Windows, libcuda.so on Linux).
 * This library is installed by the NVIDIA display driver; no CUDA toolkit is needed.
 *
 * <p>Only the handful of functions needed by {@link CudaContext} are declared.  Several of
 * these are exported by the driver with a "_v2" suffix; that renaming is done by the
 * FunctionMapper in {@link CudaDriver}, so that the names here match the CUDA documentation.
 *
 * <p>All functions return a CUresult (0 == CUDA_SUCCESS).  CUdevice is an int, CUdeviceptr
 * is a 64-bit integer, and CUcontext, CUmodule and CUfunction are opaque pointers.  size_t is
 * mapped to long, so this binding is only valid on 64-bit platforms (checked in CudaDriver).
 */
public interface CudaLibrary extends Library {

   int cuInit(int flags);

   int cuDeviceGetCount(IntByReference count);

   int cuDeviceGet(IntByReference device, int ordinal);

   int cuDeviceGetName(byte[] name, int len, int device);

   int cuDeviceTotalMem(LongByReference bytes, int device);

   int cuCtxCreate(PointerByReference context, int flags, int device);

   int cuCtxDestroy(Pointer context);

   int cuCtxPushCurrent(Pointer context);

   int cuCtxPopCurrent(PointerByReference context);

   int cuCtxSynchronize();

   int cuMemGetInfo(LongByReference free, LongByReference total);

   /**
    * Loads a module from a NUL-terminated PTX text (or a cubin/fatbin image).
    */
   int cuModuleLoadData(PointerByReference module, byte[] image);

   int cuModuleGetFunction(PointerByReference function, Pointer module, String name);

   int cuModuleUnload(Pointer module);

   int cuMemAlloc(LongByReference devicePointer, long byteSize);

   int cuMemFree(long devicePointer);

   int cuMemcpyHtoD(long dstDevice, byte[] srcHost, long byteCount);

   int cuMemcpyHtoD(long dstDevice, short[] srcHost, long byteCount);

   int cuMemcpyHtoD(long dstDevice, float[] srcHost, long byteCount);

   int cuMemcpyHtoD(long dstDevice, Pointer srcHost, long byteCount);

   int cuMemcpyDtoH(byte[] dstHost, long srcDevice, long byteCount);

   int cuMemcpyDtoH(short[] dstHost, long srcDevice, long byteCount);

   int cuMemcpyDtoH(float[] dstHost, long srcDevice, long byteCount);

   int cuMemcpyDtoH(Pointer dstHost, long srcDevice, long byteCount);

   /**
    * Allocates page-locked ("pinned") host memory.  Transfers between such memory and the
    * GPU are considerably faster than transfers from/to ordinary memory.
    */
   int cuMemAllocHost(PointerByReference hostPointer, long byteSize);

   int cuMemFreeHost(Pointer hostPointer);

   int cuLaunchKernel(Pointer function,
                      int gridDimX, int gridDimY, int gridDimZ,
                      int blockDimX, int blockDimY, int blockDimZ,
                      int sharedMemBytes, Pointer stream,
                      Pointer kernelParams, Pointer extra);
}
