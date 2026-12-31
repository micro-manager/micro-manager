// CUDA kernels for the Micro-Manager Deskew plugin.
//
// These are loaded by org.micromanager.deskew.CudaDeskew from the precompiled file
//    src/main/resources/org/micromanager/deskew/deskew_kernels.ptx
// After every change to this file, regenerate the PTX on a computer that has the NVIDIA
// CUDA toolkit installed (run from this directory) and commit it together with this file:
//
//    nvcc -ptx -O3 deskew_kernels.cu -o ../resources/org/micromanager/deskew/deskew_kernels.ptx
//
// End users only need an NVIDIA driver, not the toolkit.  A PTX file needs a driver that is
// at least as new as the toolkit it was compiled with, so prefer an older toolkit, and/or
// an explicit low target (e.g. -arch=sm_52 with CUDA 11/12), to support older drivers/GPUs.
//
// All volumes are plain buffers with x running fastest, then y, then z.
//
// The affine transform reproduces what CLIJ2's affineTransform3D does (see
// affine_transform_3d_interpolate_x.cl in clij2, derived from gputools by Martin Weigert),
// so that the CUDA and OpenCL paths of the plugin give the same output:
//  - mat (3 rows of 4) maps output pixel coordinates to input pixel coordinates,
//  - pixel centers are at +0.5,
//  - linear interpolation, with everything outside of the input being 0,
//  - conversion to the integer output type truncates.

#include <cstddef>

template <typename T>
__device__ __forceinline__ float fetch(const T* in, int w, int h, int d,
                                       int x, int y, int z) {
   if (x < 0 || y < 0 || z < 0 || x >= w || y >= h || z >= d) {
      return 0.0f;
   }
   return (float) in[((size_t) z * h + y) * w + x];
}

template <typename T>
__device__ __forceinline__ void affineTransform3D(
      const T* in, int inW, int inH, int inD,
      T* out, int outW, int outH, int outD,
      const float* mat, float maxValue) {
   const int i = blockIdx.x * blockDim.x + threadIdx.x;
   const int j = blockIdx.y * blockDim.y + threadIdx.y;
   const int k = blockIdx.z * blockDim.z + threadIdx.z;
   if (i >= outW || j >= outH || k >= outD) {
      return;
   }

   const float x = i + 0.5f;
   const float y = j + 0.5f;
   const float z = k + 0.5f;

   // position in the input, in "texel" coordinates (first pixel center at 0)
   const float u = mat[0] * x + mat[1] * y + mat[2] * z + mat[3] - 0.5f;
   const float v = mat[4] * x + mat[5] * y + mat[6] * z + mat[7] - 0.5f;
   const float w = mat[8] * x + mat[9] * y + mat[10] * z + mat[11] - 0.5f;

   float pix = 0.0f;
   // only positions within one pixel of the input can be non-zero
   if (u > -1.0f && v > -1.0f && w > -1.0f && u < inW && v < inH && w < inD) {
      const float fu = floorf(u);
      const float fv = floorf(v);
      const float fw = floorf(w);
      const int x0 = (int) fu;
      const int y0 = (int) fv;
      const int z0 = (int) fw;
      const float a = u - fu;
      const float b = v - fv;
      const float c = w - fw;

      const float c000 = fetch(in, inW, inH, inD, x0, y0, z0);
      const float c100 = fetch(in, inW, inH, inD, x0 + 1, y0, z0);
      const float c010 = fetch(in, inW, inH, inD, x0, y0 + 1, z0);
      const float c110 = fetch(in, inW, inH, inD, x0 + 1, y0 + 1, z0);
      const float c001 = fetch(in, inW, inH, inD, x0, y0, z0 + 1);
      const float c101 = fetch(in, inW, inH, inD, x0 + 1, y0, z0 + 1);
      const float c011 = fetch(in, inW, inH, inD, x0, y0 + 1, z0 + 1);
      const float c111 = fetch(in, inW, inH, inD, x0 + 1, y0 + 1, z0 + 1);

      const float c00 = c000 + a * (c100 - c000);
      const float c10 = c010 + a * (c110 - c010);
      const float c01 = c001 + a * (c101 - c001);
      const float c11 = c011 + a * (c111 - c011);
      const float c0 = c00 + b * (c10 - c00);
      const float c1 = c01 + b * (c11 - c01);
      pix = c0 + c * (c1 - c0);
   }
   if (!(pix > 0.0f)) {
      pix = 0.0f;
   } else if (pix > maxValue) {
      pix = maxValue;
   }
   out[((size_t) k * outH + j) * outW + i] = (T) pix;
}

// Projection along one axis.  mode 0: maximum, otherwise: average.
// Output image (width x height):
//    axis 0 (x): depth x height, pixel (z, y)
//    axis 1 (y): width x depth,  pixel (x, z)
//    axis 2 (z): width x height, pixel (x, y)
template <typename T>
__device__ __forceinline__ void project(
      const T* vol, int w, int h, int d, T* out, int mode, int axis) {
   const int a = blockIdx.x * blockDim.x + threadIdx.x;
   const int b = blockIdx.y * blockDim.y + threadIdx.y;
   int outW;
   int outH;
   int n;
   size_t start;
   size_t stride;
   if (axis == 0) {
      outW = d;
      outH = h;
      n = w;
      start = ((size_t) a * h + b) * w;
      stride = 1;
   } else if (axis == 1) {
      outW = w;
      outH = d;
      n = h;
      start = (size_t) b * h * w + a;
      stride = w;
   } else {
      outW = w;
      outH = h;
      n = d;
      start = (size_t) b * w + a;
      stride = (size_t) w * h;
   }
   if (a >= outW || b >= outH) {
      return;
   }
   T result = 0;
   if (mode == 0) {
      for (int i = 0; i < n; i++) {
         const T value = vol[start + i * stride];
         if (value > result) {
            result = value;
         }
      }
   } else if (n > 0) {
      unsigned long long sum = 0;
      for (int i = 0; i < n; i++) {
         sum += vol[start + i * stride];
      }
      result = (T) ((sum + n / 2) / n);
   }
   out[(size_t) b * outW + a] = result;
}

extern "C" {

__global__ void affine_transform_3d_u8(
      const unsigned char* in, int inW, int inH, int inD,
      unsigned char* out, int outW, int outH, int outD, const float* mat) {
   affineTransform3D<unsigned char>(in, inW, inH, inD, out, outW, outH, outD, mat, 255.0f);
}

__global__ void affine_transform_3d_u16(
      const unsigned short* in, int inW, int inH, int inD,
      unsigned short* out, int outW, int outH, int outD, const float* mat) {
   affineTransform3D<unsigned short>(in, inW, inH, inD, out, outW, outH, outD, mat,
         65535.0f);
}

__global__ void project_x_u8(
      const unsigned char* vol, int w, int h, int d, unsigned char* out, int mode) {
   project<unsigned char>(vol, w, h, d, out, mode, 0);
}

__global__ void project_x_u16(
      const unsigned short* vol, int w, int h, int d, unsigned short* out, int mode) {
   project<unsigned short>(vol, w, h, d, out, mode, 0);
}

__global__ void project_y_u8(
      const unsigned char* vol, int w, int h, int d, unsigned char* out, int mode) {
   project<unsigned char>(vol, w, h, d, out, mode, 1);
}

__global__ void project_y_u16(
      const unsigned short* vol, int w, int h, int d, unsigned short* out, int mode) {
   project<unsigned short>(vol, w, h, d, out, mode, 1);
}

__global__ void project_z_u8(
      const unsigned char* vol, int w, int h, int d, unsigned char* out, int mode) {
   project<unsigned char>(vol, w, h, d, out, mode, 2);
}

__global__ void project_z_u16(
      const unsigned short* vol, int w, int h, int d, unsigned short* out, int mode) {
   project<unsigned short>(vol, w, h, d, out, mode, 2);
}

}
