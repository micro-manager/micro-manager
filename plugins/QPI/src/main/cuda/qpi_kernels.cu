// CUDA kernels for the Micro-Manager QPI plugin.
//
// These are loaded by org.micromanager.qpi.CudaPhase from the precompiled file
//    src/main/resources/org/micromanager/qpi/qpi_kernels.ptx
// After every change to this file, regenerate the PTX on a computer that has the NVIDIA
// CUDA toolkit installed (run from this directory) and commit it together with this file:
//
//    nvcc -ptx -O3 qpi_kernels.cu -o ../resources/org/micromanager/qpi/qpi_kernels.ptx
//
// End users only need an NVIDIA driver, not the toolkit.  A PTX file needs a driver that is
// at least as new as the toolkit it was compiled with, so prefer an older toolkit, and/or
// an explicit low target (e.g. -arch=sm_52 with CUDA 11/12), to support older drivers/GPUs.
//
// All arrays are plain buffers of floats.  Complex arrays hold pairs (real, imaginary);
// their sizes and indices are given in complex elements.  Every kernel is launched on a
// one-dimensional grid with one thread per element, see CudaFft.launch() in the plugin.
//
// The FFT kernels are only used on computers without NVIDIA's cuFFT library.  They
// transform along one axis of an array at a time:
//  - "stride" is the distance in elements between neighbors along that axis (1 for x,
//    width for y, width * height for z) and "n" the length of the axis,
//  - lengths that are a power of two use an in-place radix-2 transform: one launch of
//    fft_bit_reverse followed by log2(n) launches of fft_stage,
//  - other lengths use Bluestein's algorithm, which turns the transform into a
//    convolution of length m (a power of two, at least 2n - 1).  The lines along the axis
//    are copied to a scratch array ("lines" at a time, starting with line "line0"), in
//    which the position along the line is the slow index: element j of line l is at
//    j * lines + (l - line0).  The scratch array is then transformed with the radix-2
//    kernels, using stride = lines.
//
// The element-wise bodies below are plain C++, so that the arithmetic can be tested
// without a GPU: src/test/cuda/kernels_host_test.cpp compiles this file with
// QPI_HOST_TEST defined and runs the bodies in ordinary loops.

#include <cstddef>

#ifdef QPI_HOST_TEST
#include <cmath>
#define QPI_DEVICE static inline
#else
#define QPI_DEVICE __device__ __forceinline__
#endif

typedef long long qpi_int64;

// ----------------------------------------------------------------------------------------
// FFT, power of two lengths
// ----------------------------------------------------------------------------------------

// Swaps element i with the element at the bit-reversed position along the axis.
QPI_DEVICE void fftBitReverse(size_t i, float* data, qpi_int64 stride, int n, int log2n) {
   const unsigned int j = (unsigned int) ((i / (size_t) stride) % (size_t) n);
   unsigned int r = j;
   r = ((r >> 1) & 0x55555555u) | ((r & 0x55555555u) << 1);
   r = ((r >> 2) & 0x33333333u) | ((r & 0x33333333u) << 2);
   r = ((r >> 4) & 0x0F0F0F0Fu) | ((r & 0x0F0F0F0Fu) << 4);
   r = ((r >> 8) & 0x00FF00FFu) | ((r & 0x00FF00FFu) << 8);
   r = (r >> 16) | (r << 16);
   r >>= (32 - log2n);
   // each pair is swapped by the thread of its lower position only
   if (j < r) {
      const size_t k = i + (size_t) (r - j) * (size_t) stride;
      const float re = data[2 * i];
      const float im = data[2 * i + 1];
      data[2 * i] = data[2 * k];
      data[2 * i + 1] = data[2 * k + 1];
      data[2 * k] = re;
      data[2 * k + 1] = im;
   }
}

// One stage of butterflies between elements that are "half" apart along the axis.
// sign is -1 for the forward transform and +1 for the inverse.
QPI_DEVICE void fftStage(size_t i, float* data, qpi_int64 stride, int n, int half,
                         int sign) {
   const int j = (int) ((i / (size_t) stride) % (size_t) n);
   const int k = j & (2 * half - 1);
   // each butterfly is computed by the thread of its first element only
   if (k < half) {
      const size_t i2 = i + (size_t) half * (size_t) stride;
      // k / half is exact, since half is a power of two
      const float angle = (float) sign * 3.14159265358979323846f
                          * ((float) k / (float) half);
      const float wr = cosf(angle);
      const float wi = sinf(angle);
      const float ar = data[2 * i];
      const float ai = data[2 * i + 1];
      const float xr = data[2 * i2];
      const float xi = data[2 * i2 + 1];
      const float br = xr * wr - xi * wi;
      const float bi = xr * wi + xi * wr;
      data[2 * i] = ar + br;
      data[2 * i + 1] = ai + bi;
      data[2 * i2] = ar - br;
      data[2 * i2 + 1] = ai - bi;
   }
}

// ----------------------------------------------------------------------------------------
// FFT, other lengths (Bluestein)
// ----------------------------------------------------------------------------------------

// Position in the array of element j of line l along the axis.
QPI_DEVICE size_t lineElement(qpi_int64 l, int j, qpi_int64 stride, int n) {
   const size_t s = (size_t) stride;
   const size_t line = (size_t) l;
   return (line / s) * (s * (size_t) n) + (size_t) j * s + line % s;
}

// scratch = data * chirp along the axis, followed by zeros up to length m.
// i runs over the m * lines elements of the scratch array.
QPI_DEVICE void bluesteinIn(size_t i, const float* data, float* scratch,
                            qpi_int64 stride, int n, qpi_int64 line0, qpi_int64 lines,
                            const float* chirp) {
   const int j = (int) (i / (size_t) lines);
   float re = 0.0f;
   float im = 0.0f;
   if (j < n) {
      const size_t src = lineElement(line0 + (qpi_int64) (i % (size_t) lines), j, stride, n);
      const float dr = data[2 * src];
      const float di = data[2 * src + 1];
      const float cr = chirp[2 * j];
      const float ci = chirp[2 * j + 1];
      re = dr * cr - di * ci;
      im = dr * ci + di * cr;
   }
   scratch[2 * i] = re;
   scratch[2 * i + 1] = im;
}

// scratch *= kernel[position along the line].  i runs over the scratch array.
QPI_DEVICE void bluesteinMultiply(size_t i, float* scratch, qpi_int64 lines,
                                  const float* kernel) {
   const size_t j = i / (size_t) lines;
   const float dr = scratch[2 * i];
   const float di = scratch[2 * i + 1];
   const float kr = kernel[2 * j];
   const float ki = kernel[2 * j + 1];
   scratch[2 * i] = dr * kr - di * ki;
   scratch[2 * i + 1] = dr * ki + di * kr;
}

// data = scratch * chirp * scale, for the first n elements of every line.
// i runs over the first n * lines elements of the scratch array.
QPI_DEVICE void bluesteinOut(size_t i, float* data, const float* scratch,
                             qpi_int64 stride, int n, qpi_int64 line0, qpi_int64 lines,
                             const float* chirp, float scale) {
   const int j = (int) (i / (size_t) lines);
   const size_t dst = lineElement(line0 + (qpi_int64) (i % (size_t) lines), j, stride, n);
   const float dr = scratch[2 * i];
   const float di = scratch[2 * i + 1];
   const float cr = chirp[2 * j] * scale;
   const float ci = chirp[2 * j + 1] * scale;
   data[2 * dst] = dr * cr - di * ci;
   data[2 * dst + 1] = dr * ci + di * cr;
}

// ----------------------------------------------------------------------------------------
// Phase reconstruction
// ----------------------------------------------------------------------------------------

// dst (complex) = src (real) * scale + offset
QPI_DEVICE void qpiLoad(size_t i, float* dst, const float* src, float scale, float offset) {
   dst[2 * i] = src[i] * scale + offset;
   dst[2 * i + 1] = 0.0f;
}

// dst (complex) = value
QPI_DEVICE void qpiFill(size_t i, float* dst, float value) {
   dst[2 * i] = value;
   dst[2 * i + 1] = 0.0f;
}

// data *= filter
QPI_DEVICE void qpiMultiply(size_t i, float* data, const float* filter) {
   const float dr = data[2 * i];
   const float di = data[2 * i + 1];
   const float fr = filter[2 * i];
   const float fi = filter[2 * i + 1];
   data[2 * i] = fr * dr - fi * di;
   data[2 * i + 1] = fr * di + fi * dr;
}

// sum += filter * data
QPI_DEVICE void qpiMultiplyAdd(size_t i, float* sum, const float* data,
                               const float* filter) {
   const float dr = data[2 * i];
   const float di = data[2 * i + 1];
   const float fr = filter[2 * i];
   const float fi = filter[2 * i + 1];
   sum[2 * i] += fr * dr - fi * di;
   sum[2 * i + 1] += fr * di + fi * dr;
}

// dst (real) = real part of src * scale
QPI_DEVICE void qpiReal(size_t i, float* dst, const float* src, float scale) {
   dst[i] = src[2 * i] * scale;
}

// ----------------------------------------------------------------------------------------
// Kernels.  "count" is the number of elements, which may be less than the number of threads.
// ----------------------------------------------------------------------------------------

#ifndef QPI_HOST_TEST

#define QPI_THREAD ((size_t) blockIdx.x * (size_t) blockDim.x + (size_t) threadIdx.x)

extern "C" {

__global__ void fft_bit_reverse(float* data, qpi_int64 count, qpi_int64 stride, int n,
                                int log2n) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      fftBitReverse(i, data, stride, n, log2n);
   }
}

__global__ void fft_stage(float* data, qpi_int64 count, qpi_int64 stride, int n, int half,
                          int sign) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      fftStage(i, data, stride, n, half, sign);
   }
}

__global__ void bluestein_in(const float* data, float* scratch, qpi_int64 count,
                             qpi_int64 stride, int n, qpi_int64 line0, qpi_int64 lines,
                             const float* chirp) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      bluesteinIn(i, data, scratch, stride, n, line0, lines, chirp);
   }
}

__global__ void bluestein_multiply(float* scratch, qpi_int64 count, qpi_int64 lines,
                                   const float* kernel) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      bluesteinMultiply(i, scratch, lines, kernel);
   }
}

__global__ void bluestein_out(float* data, const float* scratch, qpi_int64 count,
                              qpi_int64 stride, int n, qpi_int64 line0, qpi_int64 lines,
                              const float* chirp, float scale) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      bluesteinOut(i, data, scratch, stride, n, line0, lines, chirp, scale);
   }
}

__global__ void qpi_load(float* dst, const float* src, qpi_int64 count, float scale,
                         float offset) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      qpiLoad(i, dst, src, scale, offset);
   }
}

__global__ void qpi_fill(float* dst, qpi_int64 count, float value) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      qpiFill(i, dst, value);
   }
}

__global__ void qpi_multiply(float* data, const float* filter, qpi_int64 count) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      qpiMultiply(i, data, filter);
   }
}

__global__ void qpi_multiply_add(float* sum, const float* data, const float* filter,
                                 qpi_int64 count) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      qpiMultiplyAdd(i, sum, data, filter);
   }
}

__global__ void qpi_real(float* dst, const float* src, qpi_int64 count, float scale) {
   const size_t i = QPI_THREAD;
   if (i < (size_t) count) {
      qpiReal(i, dst, src, scale);
   }
}

}  // extern "C"

#endif
