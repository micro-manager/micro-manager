// CUDA kernels for the Micro-Manager QPI plugin.
//
// These are loaded by org.micromanager.qpi.CudaPhase from the precompiled file
//    src/main/resources/org/micromanager/qpi/qpi_kernels.ptx
// After every change to this file, regenerate the PTX on a computer that has the NVIDIA
// CUDA toolkit installed (run from this directory) and commit it together with this file:
//
//    nvcc -ptx -O3 -arch=sm_50 qpi_kernels.cu -o ../resources/org/micromanager/qpi/qpi_kernels.ptx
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
//  - lengths up to QPI_FFT_CAPACITY without prime factors above QPI_FFT_MAX_RADIX use
//    fft_lines: every block copies whole lines to shared memory, transforms them there
//    (mixed radix, in place) and copies them back, so that the array is read and
//    written only once per axis,
//  - longer lengths n = n1 * n2 without large prime factors take two such steps, by way of
//    a second array: fft_lines (length n2, stride n1 * stride) and then fft_lines_outer,
//  - lengths up to QPI_FFT_CAPACITY / 2 with large prime factors use fft_lines_bluestein:
//    Bluestein's algorithm in shared memory,
//  - when there is no memory for the second array, a power of two uses an in-place
//    radix-2 transform: one launch of fft_bit_reverse and log2(n) launches of fft_stage,
//  - other lengths use Bluestein's algorithm, which turns the transform into a
//    convolution of length m (at least 2n - 1, no large prime factors).  The lines along
//    the axis are copied to a scratch array ("lines" at a time, starting with line
//    "line0"), in which the position along the line is the slow index: element j of
//    line l is at j * lines + (l - line0).  The scratch array is then transformed with
//    fft_lines or the radix-2 kernels, using stride = lines.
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
// FFT of whole lines in shared memory
// ----------------------------------------------------------------------------------------

// Complex elements that fit in the shared memory of a block (48 kB on all GPUs), and the
// largest radix.  Must match FFT_CAPACITY and FFT_MAX_RADIX in CudaFft.java.
#ifndef QPI_FFT_CAPACITY
#define QPI_FFT_CAPACITY 6144
#endif
#define QPI_FFT_MAX_RADIX 23

// Line and position along the line of element e of a block that holds nl lines; such that
// consecutive threads access neighboring memory.
QPI_DEVICE void linesIndex(int e, int nl, qpi_int64 stride, int n, int* line, int* j) {
   if (stride == 1) {
      *line = e / n;
      *j = e - *line * n;
   } else {
      *j = e / nl;
      *line = e - *j * nl;
   }
}

// buf = lines line0 ... line0 + nl - 1 of data, each in the order given by perm (the
// mixed radix digit reversal, see CudaFft.linesPlan()).
QPI_DEVICE void fftLinesLoad(int e, float* buf, const float* data, qpi_int64 line0,
                             int nl, qpi_int64 stride, int n, const float* perm) {
   int line;
   int j;
   linesIndex(e, nl, stride, n, &line, &j);
   const size_t src = lineElement(line0 + line, j, stride, n);
   const int dst = line * n + (int) perm[j];
   buf[2 * dst] = data[2 * src];
   buf[2 * dst + 1] = data[2 * src + 1];
}

QPI_DEVICE void fftLinesStore(int e, const float* buf, float* data, qpi_int64 line0,
                              int nl, qpi_int64 stride, int n) {
   int line;
   int j;
   linesIndex(e, nl, stride, n, &line, &j);
   const size_t dst = lineElement(line0 + line, j, stride, n);
   const int src = line * n + j;
   data[2 * dst] = buf[2 * src];
   data[2 * dst + 1] = buf[2 * src + 1];
}

// Butterfly e of a stage that combines p transforms of length len into one of length
// p * len.  roots[t] = exp(-2 pi i t / n); conj is 1 (forward) or -1 (inverse);
// step = n / (p * len).  The lines follow each other in buf, so they need no special care.
QPI_DEVICE void fftLinesButterfly(int e, float* buf, int n, int p, int len, int step,
                                  const float* roots, float conj) {
   const int group = e / len;
   const int k = e - group * len;
   float* x = buf + 2 * (group * p * len + k);
   const int d = 2 * len;
   const int t = 2 * k * step;
   if (p == 2) {
      const float wr = roots[t];
      const float wi = conj * roots[t + 1];
      const float br = x[d] * wr - x[d + 1] * wi;
      const float bi = x[d] * wi + x[d + 1] * wr;
      const float ar = x[0];
      const float ai = x[1];
      x[0] = ar + br;
      x[1] = ai + bi;
      x[d] = ar - br;
      x[d + 1] = ai - bi;
   } else if (p == 4) {
      const float w1r = roots[t];
      const float w1i = conj * roots[t + 1];
      const float w2r = roots[2 * t];
      const float w2i = conj * roots[2 * t + 1];
      const float w3r = roots[3 * t];
      const float w3i = conj * roots[3 * t + 1];
      const float t0r = x[0];
      const float t0i = x[1];
      const float t1r = x[d] * w1r - x[d + 1] * w1i;
      const float t1i = x[d] * w1i + x[d + 1] * w1r;
      const float t2r = x[2 * d] * w2r - x[2 * d + 1] * w2i;
      const float t2i = x[2 * d] * w2i + x[2 * d + 1] * w2r;
      const float t3r = x[3 * d] * w3r - x[3 * d + 1] * w3i;
      const float t3i = x[3 * d] * w3i + x[3 * d + 1] * w3r;
      const float a0r = t0r + t2r;
      const float a0i = t0i + t2i;
      const float a1r = t0r - t2r;
      const float a1i = t0i - t2i;
      const float b0r = t1r + t3r;
      const float b0i = t1i + t3i;
      // (t1 - t3) * exp(-conj * pi i / 2)
      const float b1r = conj * (t1i - t3i);
      const float b1i = -conj * (t1r - t3r);
      x[0] = a0r + b0r;
      x[1] = a0i + b0i;
      x[d] = a1r + b1r;
      x[d + 1] = a1i + b1i;
      x[2 * d] = a0r - b0r;
      x[2 * d + 1] = a0i - b0i;
      x[3 * d] = a1r - b1r;
      x[3 * d + 1] = a1i - b1i;
   } else {
      float tr[QPI_FFT_MAX_RADIX];
      float ti[QPI_FFT_MAX_RADIX];
      for (int r = 0; r < p; r++) {
         const float wr = roots[r * t];
         const float wi = conj * roots[r * t + 1];
         tr[r] = x[r * d] * wr - x[r * d + 1] * wi;
         ti[r] = x[r * d] * wi + x[r * d + 1] * wr;
      }
      const int pstep = 2 * (n / p);
      for (int q = 0; q < p; q++) {
         float sr = tr[0];
         float si = ti[0];
         int rq = 0;
         for (int r = 1; r < p; r++) {
            rq += q;
            if (rq >= p) {
               rq -= p;
            }
            const float wr = roots[rq * pstep];
            const float wi = conj * roots[rq * pstep + 1];
            sr += tr[r] * wr - ti[r] * wi;
            si += tr[r] * wi + ti[r] * wr;
         }
         x[q * d] = sr;
         x[q * d + 1] = si;
      }
   }
}

// Second step of the transform of lines of length n1 * n2, after lines of length n2 with
// stride n1 * stride were transformed: X[k1 n2 + k2] = sum over j of
// exp(-+2 pi i j k1 / n1) exp(-+2 pi i j k2 / (n1 n2)) Y[k2 n1 + j].

// buf = lines of length n1 of src, times twiddle[j k2], in the order given by perm.
// twiddle[t] = exp(-2 pi i t / (n1 n2)).
QPI_DEVICE void fftOuterLoad(int e, float* buf, const float* src, qpi_int64 line0, int nl,
                             qpi_int64 stride, int n1, int n2, const float* perm,
                             const float* twiddle, float conj) {
   int line;
   int j;
   linesIndex(e, nl, stride, n1, &line, &j);
   const qpi_int64 l = line0 + line;
   const int k2 = (int) ((l / stride) % n2);
   const size_t s = lineElement(l, j, stride, n1);
   const int dst = line * n1 + (int) perm[j];
   const float wr = twiddle[2 * (j * k2)];
   const float wi = conj * twiddle[2 * (j * k2) + 1];
   buf[2 * dst] = src[2 * s] * wr - src[2 * s + 1] * wi;
   buf[2 * dst + 1] = src[2 * s] * wi + src[2 * s + 1] * wr;
}

// dst[k1 n2 + k2] = element k1 of the line k2 in buf.
QPI_DEVICE void fftOuterStore(int e, const float* buf, float* dst, qpi_int64 line0, int nl,
                              qpi_int64 stride, int n1, int n2) {
   const int k1 = e / nl;
   const int line = e - k1 * nl;
   const size_t l = (size_t) (line0 + line);
   const size_t s = (size_t) stride;
   const size_t q = l / s;
   const size_t d = (((q / n2) * n1 + k1) * n2 + q % n2) * s + l % s;
   const int src = line * n1 + k1;
   dst[2 * d] = buf[2 * src];
   dst[2 * d + 1] = buf[2 * src + 1];
}

// Bluestein's algorithm in shared memory, for lines of length n and a convolution of
// length m.  Here perm must be its own inverse, see CudaFft.radices().

// buf = data * chirp in the order given by perm, followed by zeros up to length m.
QPI_DEVICE void bluesteinLinesLoad(int e, float* buf, const float* data, qpi_int64 line0,
                                   int nl, qpi_int64 stride, int n, int m,
                                   const float* perm, const float* chirp) {
   int line;
   int j;
   linesIndex(e, nl, stride, m, &line, &j);
   const int dst = line * m + (int) perm[j];
   float re = 0.0f;
   float im = 0.0f;
   if (j < n) {
      const size_t src = lineElement(line0 + line, j, stride, n);
      const float dr = data[2 * src];
      const float di = data[2 * src + 1];
      const float cr = chirp[2 * j];
      const float ci = chirp[2 * j + 1];
      re = dr * cr - di * ci;
      im = dr * ci + di * cr;
   }
   buf[2 * dst] = re;
   buf[2 * dst + 1] = im;
}

// buf *= kernel, and reorders buf for the next transform.
QPI_DEVICE void bluesteinLinesMultiply(int e, float* buf, int m, const float* perm,
                                       const float* kernel) {
   const int line = e / m;
   const int j = e - line * m;
   const int k = (int) perm[j];
   // each pair is swapped by the thread of its lower position only
   if (j <= k) {
      float* a = buf + 2 * (line * m + j);
      float* b = buf + 2 * (line * m + k);
      const float ar = a[0] * kernel[2 * j] - a[1] * kernel[2 * j + 1];
      const float ai = a[0] * kernel[2 * j + 1] + a[1] * kernel[2 * j];
      const float br = b[0] * kernel[2 * k] - b[1] * kernel[2 * k + 1];
      const float bi = b[0] * kernel[2 * k + 1] + b[1] * kernel[2 * k];
      a[0] = br;
      a[1] = bi;
      b[0] = ar;
      b[1] = ai;
   }
}

// data = buf * chirp * scale, for the first n elements of every line.
QPI_DEVICE void bluesteinLinesStore(int e, const float* buf, float* data, qpi_int64 line0,
                                    int nl, qpi_int64 stride, int n, int m,
                                    const float* chirp, float scale) {
   int line;
   int j;
   linesIndex(e, nl, stride, n, &line, &j);
   const size_t dst = lineElement(line0 + line, j, stride, n);
   const int src = line * m + j;
   const float cr = chirp[2 * j] * scale;
   const float ci = chirp[2 * j + 1] * scale;
   data[2 * dst] = buf[2 * src] * cr - buf[2 * src + 1] * ci;
   data[2 * dst + 1] = buf[2 * src] * ci + buf[2 * src + 1] * cr;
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

// Transforms all lines along an axis of src into dst (which can be src); block b handles
// lines b * linesPerBlock and up.  linesPerBlock * n must not exceed QPI_FFT_CAPACITY.
__global__ void fft_lines(const float* src, float* dst, qpi_int64 lines, qpi_int64 stride,
                          int n, int linesPerBlock, const float* perm, const float* roots,
                          const float* radices, int nRadices, float conj) {
   __shared__ float buf[2 * QPI_FFT_CAPACITY];
   const qpi_int64 line0 = (qpi_int64) blockIdx.x * linesPerBlock;
   const qpi_int64 rest = lines - line0;
   if (rest <= 0) {
      return;
   }
   const int nl = rest < linesPerBlock ? (int) rest : linesPerBlock;
   const int total = nl * n;
   for (int e = threadIdx.x; e < total; e += blockDim.x) {
      fftLinesLoad(e, buf, src, line0, nl, stride, n, perm);
   }
   __syncthreads();
   int len = 1;
   for (int s = 0; s < nRadices; s++) {
      const int p = (int) radices[s];
      const int butterflies = total / p;
      const int step = n / (p * len);
      for (int e = threadIdx.x; e < butterflies; e += blockDim.x) {
         fftLinesButterfly(e, buf, n, p, len, step, roots, conj);
      }
      __syncthreads();
      len *= p;
   }
   for (int e = threadIdx.x; e < total; e += blockDim.x) {
      fftLinesStore(e, buf, dst, line0, nl, stride, n);
   }
}

// Second step for lines of length n1 * n2; src and dst must differ.  perm, roots and
// radices are those of length n1.
__global__ void fft_lines_outer(const float* src, float* dst, qpi_int64 lines,
                                qpi_int64 stride, int n1, int n2, int linesPerBlock,
                                const float* perm, const float* roots, const float* radices,
                                int nRadices, const float* twiddle, float conj) {
   __shared__ float buf[2 * QPI_FFT_CAPACITY];
   const qpi_int64 line0 = (qpi_int64) blockIdx.x * linesPerBlock;
   const qpi_int64 rest = lines - line0;
   if (rest <= 0) {
      return;
   }
   const int nl = rest < linesPerBlock ? (int) rest : linesPerBlock;
   const int total = nl * n1;
   for (int e = threadIdx.x; e < total; e += blockDim.x) {
      fftOuterLoad(e, buf, src, line0, nl, stride, n1, n2, perm, twiddle, conj);
   }
   __syncthreads();
   int len = 1;
   for (int s = 0; s < nRadices; s++) {
      const int p = (int) radices[s];
      const int butterflies = total / p;
      const int step = n1 / (p * len);
      for (int e = threadIdx.x; e < butterflies; e += blockDim.x) {
         fftLinesButterfly(e, buf, n1, p, len, step, roots, conj);
      }
      __syncthreads();
      len *= p;
   }
   for (int e = threadIdx.x; e < total; e += blockDim.x) {
      fftOuterStore(e, buf, dst, line0, nl, stride, n1, n2);
   }
}

// As fft_lines, for lengths that need Bluestein's algorithm.  perm, roots and radices are
// those of length m; linesPerBlock * m must not exceed QPI_FFT_CAPACITY.
__global__ void fft_lines_bluestein(float* data, qpi_int64 lines, qpi_int64 stride, int n,
                                    int m, int linesPerBlock, const float* perm,
                                    const float* roots, const float* radices, int nRadices,
                                    const float* chirp, const float* kernel) {
   __shared__ float buf[2 * QPI_FFT_CAPACITY];
   const qpi_int64 line0 = (qpi_int64) blockIdx.x * linesPerBlock;
   const qpi_int64 rest = lines - line0;
   if (rest <= 0) {
      return;
   }
   const int nl = rest < linesPerBlock ? (int) rest : linesPerBlock;
   const int total = nl * m;
   for (int e = threadIdx.x; e < total; e += blockDim.x) {
      bluesteinLinesLoad(e, buf, data, line0, nl, stride, n, m, perm, chirp);
   }
   __syncthreads();
   for (int pass = 0; pass < 2; pass++) {
      int len = 1;
      for (int s = 0; s < nRadices; s++) {
         const int p = (int) radices[s];
         const int butterflies = total / p;
         const int step = m / (p * len);
         for (int e = threadIdx.x; e < butterflies; e += blockDim.x) {
            fftLinesButterfly(e, buf, m, p, len, step, roots, pass == 0 ? 1.0f : -1.0f);
         }
         __syncthreads();
         len *= p;
      }
      if (pass == 0) {
         for (int e = threadIdx.x; e < total; e += blockDim.x) {
            bluesteinLinesMultiply(e, buf, m, perm, kernel);
         }
         __syncthreads();
      }
   }
   const int count = nl * n;
   for (int e = threadIdx.x; e < count; e += blockDim.x) {
      bluesteinLinesStore(e, buf, data, line0, nl, stride, n, m, chirp, 1.0f / (float) m);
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
