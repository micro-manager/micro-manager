// Tests the arithmetic of ../../main/cuda/qpi_kernels.cu without a GPU: the element-wise
// bodies of the kernels are compiled for the host and run in ordinary loops, in the order
// in which org.micromanager.qpi.CudaFft launches the kernels.  The result is compared
// with a direct evaluation of the discrete Fourier transform in double precision.
//
// QPI_FFT_CAPACITY is set to a small value here, so that small arrays take every path.
//
// Build and run (any C++11 compiler), from this directory:
//    g++ -O2 -o kernels_host_test kernels_host_test.cpp && ./kernels_host_test
//    cl /O2 /EHsc kernels_host_test.cpp && kernels_host_test.exe
//
// This does not test the launching of kernels, nor the Java code: for those, run the
// JUnit test CudaPhaseTest on a computer with an NVIDIA GPU.

#define QPI_HOST_TEST
// small, so that small arrays reach every way of transforming an axis
#define QPI_FFT_CAPACITY 64
#include "../../main/cuda/qpi_kernels.cu"

#include <algorithm>
#include <complex>
#include <cstdio>
#include <cstdlib>
#include <vector>

typedef std::complex<double> cd;
static const double PI = 3.14159265358979323846;

// Limits the number of lines that Bluestein handles at a time, to test the chunking.
static qpi_int64 maxLines = 1000000;

static void radix2(float* data, qpi_int64 count, qpi_int64 stride, int n, int sign) {
   int log2n = 0;
   while ((1 << log2n) < n) {
      log2n++;
   }
   for (qpi_int64 i = 0; i < count; i++) {
      fftBitReverse((size_t) i, data, stride, n, log2n);
   }
   for (int half = 1; half < n; half *= 2) {
      for (qpi_int64 i = 0; i < count; i++) {
         fftStage((size_t) i, data, stride, n, half, sign);
      }
   }
}

// Uses the radix-2 kernels for powers of two that need two steps, as CudaFft does when
// there is no memory for the second array.
static bool lowMemory = false;

// As CudaFft.radices(); empty when fft_lines can not transform lines of length n.
static std::vector<int> radicesOf(int n) {
   std::vector<int> r;
   if (n < 2 || n > QPI_FFT_CAPACITY) {
      return r;
   }
   if ((n & (n - 1)) == 0) {
      int log2n = 0;
      while ((1 << log2n) < n) {
         log2n++;
      }
      const int fours = log2n % 2 == 0 ? log2n / 4 : (log2n - 1) / 4;
      const int twos = log2n - 4 * fours;
      r.assign(fours, 4);
      if (twos == 2) {
         r.push_back(4);
      } else {
         r.insert(r.end(), twos, 2);
      }
      r.insert(r.end(), fours, 4);
      return r;
   }
   int rest = n;
   while (rest % 4 == 0) {
      r.push_back(4);
      rest /= 4;
   }
   for (int p = 2; p <= QPI_FFT_MAX_RADIX; p++) {
      while (rest % p == 0) {
         r.push_back(p);
         rest /= p;
      }
   }
   if (rest != 1) {
      r.clear();
   }
   return r;
}

// As CudaFft.split().
static bool splitOf(int n, int& n1, int& n2) {
   if (n <= QPI_FFT_CAPACITY) {
      return false;
   }
   int rest = n;
   for (int p = 2; p <= QPI_FFT_MAX_RADIX; p++) {
      while (rest % p == 0) {
         rest /= p;
      }
   }
   if (rest != 1) {
      return false;
   }
   for (n2 = (int) sqrt((double) n); n2 >= 2; n2--) {
      if (n % n2 == 0) {
         n1 = n / n2;
         return n1 <= QPI_FFT_CAPACITY;
      }
   }
   return false;
}

static std::vector<float> rootsOf(int n) {
   std::vector<float> roots(2 * n);
   for (int t = 0; t < n; t++) {
      roots[2 * t] = (float) cos(-2.0 * PI * t / n);
      roots[2 * t + 1] = (float) sin(-2.0 * PI * t / n);
   }
   return roots;
}

// As CudaFft.linesPlan().
struct Plan {
   std::vector<float> perm;
   std::vector<float> roots;
   std::vector<float> radices;
};

static Plan planOf(int n) {
   const std::vector<int> r = radicesOf(n);
   Plan plan;
   plan.perm.resize(n);
   for (int j = 0; j < n; j++) {
      int position = 0;
      int size = n;
      int rest = j;
      for (int s = (int) r.size() - 1; s >= 0; s--) {
         size /= r[s];
         position += (rest % r[s]) * size;
         rest /= r[s];
      }
      plan.perm[j] = (float) position;
   }
   plan.roots = rootsOf(n);
   for (size_t s = 0; s < r.size(); s++) {
      plan.radices.push_back((float) r[s]);
   }
   return plan;
}

// The stages of fft_lines.
static void stages(float* buf, int total, int n, const Plan& plan, float conj) {
   int len = 1;
   for (size_t s = 0; s < plan.radices.size(); s++) {
      const int p = (int) plan.radices[s];
      const int step = n / (p * len);
      for (int e = 0; e < total / p; e++) {
         fftLinesButterfly(e, buf, n, p, len, step, plan.roots.data(), conj);
      }
      len *= p;
   }
}

// Kernel fft_lines.
static void lines(const float* src, float* dst, qpi_int64 count, qpi_int64 stride, int n,
                  float conj) {
   const Plan plan = planOf(n);
   const qpi_int64 nLines = count / n;
   const int linesPerBlock = (int) std::min(nLines, (qpi_int64) (QPI_FFT_CAPACITY / n));
   std::vector<float> buf(2 * QPI_FFT_CAPACITY);
   for (qpi_int64 line0 = 0; line0 < nLines; line0 += linesPerBlock) {
      const int nl = (int) std::min((qpi_int64) linesPerBlock, nLines - line0);
      for (int e = 0; e < nl * n; e++) {
         fftLinesLoad(e, buf.data(), src, line0, nl, stride, n, plan.perm.data());
      }
      stages(buf.data(), nl * n, n, plan, conj);
      for (int e = 0; e < nl * n; e++) {
         fftLinesStore(e, buf.data(), dst, line0, nl, stride, n);
      }
   }
}

// Kernel fft_lines_outer.
static void linesOuter(const float* src, float* dst, qpi_int64 count, qpi_int64 stride,
                       int n1, int n2, float conj) {
   const Plan plan = planOf(n1);
   const std::vector<float> twiddle = rootsOf(n1 * n2);
   const qpi_int64 nLines = count / n1;
   const int linesPerBlock = (int) std::min(nLines, (qpi_int64) (QPI_FFT_CAPACITY / n1));
   std::vector<float> buf(2 * QPI_FFT_CAPACITY);
   for (qpi_int64 line0 = 0; line0 < nLines; line0 += linesPerBlock) {
      const int nl = (int) std::min((qpi_int64) linesPerBlock, nLines - line0);
      for (int e = 0; e < nl * n1; e++) {
         fftOuterLoad(e, buf.data(), src, line0, nl, stride, n1, n2, plan.perm.data(),
                      twiddle.data(), conj);
      }
      stages(buf.data(), nl * n1, n1, plan, conj);
      for (int e = 0; e < nl * n1; e++) {
         fftOuterStore(e, buf.data(), dst, line0, nl, stride, n1, n2);
      }
   }
}

// As CudaFft.transformLines().
static void smooth(float* data, qpi_int64 count, qpi_int64 stride, int n, int sign) {
   const float conj = (float) -sign;
   int n1 = 0;
   int n2 = 0;
   if (!radicesOf(n).empty()) {
      lines(data, data, count, stride, n, conj);
   } else if ((n & (n - 1)) == 0 && (lowMemory || !splitOf(n, n1, n2))) {
      radix2(data, count, stride, n, sign);
   } else if (splitOf(n, n1, n2)) {
      std::vector<float> second(2 * count);
      lines(data, second.data(), count, stride * n1, n2, conj);
      linesOuter(second.data(), data, count, stride, n1, n2, conj);
   } else {
      printf("length %d can not be transformed\n", n);
      exit(1);
   }
}

static int powerOfTwoLength(int n) {
   int m = 1;
   while (m < 2 * n - 1) {
      m *= 2;
   }
   return m;
}

// As CudaFft.bluesteinLength().
static int bluesteinLength(int n) {
   const int powerOfTwo = powerOfTwoLength(n);
   if (powerOfTwo > QPI_FFT_CAPACITY) {
      for (int m = 2 * n - 1; m <= QPI_FFT_CAPACITY; m++) {
         if (!radicesOf(m).empty()) {
            return m;
         }
      }
   }
   return powerOfTwo;
}

// As CudaFft.bluesteinTables().
static void bluesteinTables(int n, int m, int sign, std::vector<float>& chirp,
                            std::vector<float>& kernel) {
   chirp.resize(2 * n);
   std::vector<cd> b(m, cd(0.0, 0.0));
   for (int j = 0; j < n; j++) {
      const long long j2 = ((long long) j * j) % (2LL * n);
      const double angle = sign * PI * (double) j2 / n;
      chirp[2 * j] = (float) cos(angle);
      chirp[2 * j + 1] = (float) sin(angle);
      const cd conjugate(cos(angle), -sin(angle));
      b[j] = conjugate;
      if (j > 0) {
         b[m - j] = conjugate;
      }
   }
   kernel.resize(2 * m);
   for (int k = 0; k < m; k++) {
      cd sum(0.0, 0.0);
      for (int j = 0; j < m; j++) {
         sum += b[j] * std::polar(1.0, -2.0 * PI * (double) ((long long) j * k % m) / m);
      }
      kernel[2 * k] = (float) sum.real();
      kernel[2 * k + 1] = (float) sum.imag();
   }
}

// Kernel fft_lines_bluestein.
static void linesBluestein(float* data, qpi_int64 count, qpi_int64 stride, int n, int sign) {
   const int m = powerOfTwoLength(n);
   std::vector<float> chirp;
   std::vector<float> kernel;
   bluesteinTables(n, m, sign, chirp, kernel);
   const Plan plan = planOf(m);
   const qpi_int64 nLines = count / n;
   const int linesPerBlock = (int) std::min(nLines, (qpi_int64) (QPI_FFT_CAPACITY / m));
   std::vector<float> buf(2 * QPI_FFT_CAPACITY);
   for (qpi_int64 line0 = 0; line0 < nLines; line0 += linesPerBlock) {
      const int nl = (int) std::min((qpi_int64) linesPerBlock, nLines - line0);
      for (int e = 0; e < nl * m; e++) {
         bluesteinLinesLoad(e, buf.data(), data, line0, nl, stride, n, m, plan.perm.data(),
                            chirp.data());
      }
      stages(buf.data(), nl * m, m, plan, 1.0f);
      for (int e = 0; e < nl * m; e++) {
         bluesteinLinesMultiply(e, buf.data(), m, plan.perm.data(), kernel.data());
      }
      stages(buf.data(), nl * m, m, plan, -1.0f);
      for (int e = 0; e < nl * n; e++) {
         bluesteinLinesStore(e, buf.data(), data, line0, nl, stride, n, m, chirp.data(),
                             1.0f / (float) m);
      }
   }
}

static void bluestein(float* data, qpi_int64 count, qpi_int64 stride, int n, int sign) {
   const int m = bluesteinLength(n);
   std::vector<float> chirp;
   std::vector<float> kernel;
   bluesteinTables(n, m, sign, chirp, kernel);

   const qpi_int64 lines = count / n;
   const qpi_int64 chunk = std::min(lines, maxLines);
   std::vector<float> scratch(2 * chunk * m);
   for (qpi_int64 line0 = 0; line0 < lines; line0 += chunk) {
      const qpi_int64 c = std::min(chunk, lines - line0);
      const qpi_int64 scratchCount = c * m;
      for (qpi_int64 i = 0; i < scratchCount; i++) {
         bluesteinIn((size_t) i, data, scratch.data(), stride, n, line0, c, chirp.data());
      }
      smooth(scratch.data(), scratchCount, c, m, -1);
      for (qpi_int64 i = 0; i < scratchCount; i++) {
         bluesteinMultiply((size_t) i, scratch.data(), c, kernel.data());
      }
      smooth(scratch.data(), scratchCount, c, m, 1);
      for (qpi_int64 i = 0; i < c * n; i++) {
         bluesteinOut((size_t) i, data, scratch.data(), stride, n, line0, c, chirp.data(),
                      1.0f / m);
      }
   }
}

// As CudaFft.transformAxis().
static void axis(float* data, qpi_int64 count, qpi_int64 stride, int n, int sign) {
   int n1 = 0;
   int n2 = 0;
   if (n == 1) {
      return;
   }
   if (!radicesOf(n).empty() || splitOf(n, n1, n2)) {
      smooth(data, count, stride, n, sign);
   } else if (powerOfTwoLength(n) <= QPI_FFT_CAPACITY) {
      linesBluestein(data, count, stride, n, sign);
   } else {
      bluestein(data, count, stride, n, sign);
   }
}

// Direct transform along one axis, in double precision.
static void reference(std::vector<cd>& data, qpi_int64 stride, int n, int sign) {
   const qpi_int64 count = (qpi_int64) data.size();
   std::vector<cd> line(n);
   for (qpi_int64 i = 0; i < count; i++) {
      if ((i / stride) % n != 0) {
         continue;
      }
      for (int k = 0; k < n; k++) {
         cd sum(0.0, 0.0);
         for (int j = 0; j < n; j++) {
            sum += data[i + j * stride]
                   * std::polar(1.0, sign * 2.0 * PI * (double) ((long long) j * k % n) / n);
         }
         line[k] = sum;
      }
      for (int k = 0; k < n; k++) {
         data[i + k * stride] = line[k];
      }
   }
}

// Returns the largest difference, relative to the largest value of the result.
static double test(int nz, int ny, int nx, int sign) {
   const qpi_int64 count = (qpi_int64) nz * ny * nx;
   std::vector<float> data(2 * count);
   std::vector<cd> expected(count);
   unsigned int seed = 12345u + 31u * nz + 17u * ny + nx;
   for (qpi_int64 i = 0; i < 2 * count; i++) {
      seed = seed * 1664525u + 1013904223u;
      data[i] = (float) (seed >> 8) / 16777216.0f - 0.5f;
   }
   for (qpi_int64 i = 0; i < count; i++) {
      expected[i] = cd(data[2 * i], data[2 * i + 1]);
   }
   axis(data.data(), count, 1, nx, sign);
   axis(data.data(), count, nx, ny, sign);
   axis(data.data(), count, (qpi_int64) nx * ny, nz, sign);
   reference(expected, 1, nx, sign);
   reference(expected, nx, ny, sign);
   reference(expected, (qpi_int64) nx * ny, nz, sign);
   double largest = 0.0;
   double difference = 0.0;
   for (qpi_int64 i = 0; i < count; i++) {
      largest = std::max(largest, std::abs(expected[i]));
      difference = std::max(difference,
                            std::abs(expected[i] - cd(data[2 * i], data[2 * i + 1])));
   }
   return difference / largest;
}

int main() {
   const int sizes[][3] = {
      {1, 8, 16}, {1, 16, 8}, {1, 6, 10}, {1, 7, 9}, {1, 12, 16}, {1, 1, 5}, {1, 3, 1},
      {4, 8, 2}, {5, 8, 16}, {6, 10, 12}, {11, 20, 24}, {3, 5, 7}, {2, 3, 4},
      {1, 64, 100}, {1, 96, 128}, {7, 1, 1},
      // prime factors up to and above QPI_FFT_MAX_RADIX, lengths above the capacity
      {1, 5, 46}, {2, 29, 3}, {3, 2, 31}, {1, 2, 37}, {2, 58, 3}, {1, 3, 67}, {3, 69, 2},
      {1, 2, 134}, {2, 3, 256}, {1, 2, 1024}, {130, 1, 3}, {1, 1, 4096}, {1, 3, 3960},
   };
   const qpi_int64 chunks[] = {1000000, 7, 1};
   bool ok = true;
   for (const auto& size : sizes) {
      for (int variant = 0; variant < 4; variant++) {
         maxLines = chunks[variant % 3];
         lowMemory = variant == 3;
         for (int sign = -1; sign <= 1; sign += 2) {
            const double error = test(size[0], size[1], size[2], sign);
            const bool pass = error < 2e-5;
            ok = ok && pass;
            printf("%3d x %3d x %4d  %s  lines at a time %7lld%s  error %.2e  %s\n",
                   size[0], size[1], size[2], sign < 0 ? "forward" : "inverse",
                   (long long) maxLines, lowMemory ? "  low memory" : "", error,
                   pass ? "ok" : "FAILED");
         }
      }
   }

   // the element-wise kernels of the reconstruction
   float image[3] = {2.0f, 4.0f, 6.0f};
   float a[6];
   float sum[6];
   float filter[6] = {1.0f, 2.0f, 0.0f, 1.0f, -1.0f, 0.5f};
   float out[3];
   for (size_t i = 0; i < 3; i++) {
      qpiLoad(i, a, image, 0.25f, -1.0f);      // -0.5, 0, 0.5
      qpiFill(i, sum, 1.0f);
   }
   for (size_t i = 0; i < 3; i++) {
      qpiMultiplyAdd(i, sum, a, filter);       // 1 + filter * a
   }
   for (size_t i = 0; i < 3; i++) {
      qpiMultiply(i, a, filter);
      qpiReal(i, out, sum, 2.0f);
   }
   const float expectedA[6] = {-0.5f, -1.0f, 0.0f, 0.0f, -0.5f, 0.25f};
   const float expectedSum[6] = {0.5f, -1.0f, 1.0f, 0.0f, 0.5f, 0.25f};
   const float expectedOut[3] = {1.0f, 2.0f, 1.0f};
   bool elementwise = true;
   for (int i = 0; i < 6; i++) {
      elementwise = elementwise && a[i] == expectedA[i] && sum[i] == expectedSum[i];
   }
   for (int i = 0; i < 3; i++) {
      elementwise = elementwise && out[i] == expectedOut[i];
   }
   printf("element-wise kernels  %s\n", elementwise ? "ok" : "FAILED");
   ok = ok && elementwise;

   printf(ok ? "ALL OK\n" : "FAILURES\n");
   return ok ? 0 : 1;
}
