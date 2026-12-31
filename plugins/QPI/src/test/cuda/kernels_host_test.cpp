// Tests the arithmetic of ../../main/cuda/qpi_kernels.cu without a GPU: the element-wise
// bodies of the kernels are compiled for the host and run in ordinary loops, in the order
// in which org.micromanager.qpi.CudaFft launches the kernels.  The result is compared
// with a direct evaluation of the discrete Fourier transform in double precision.
//
// Build and run (any C++11 compiler), from this directory:
//    g++ -O2 -o kernels_host_test kernels_host_test.cpp && ./kernels_host_test
//    cl /O2 /EHsc kernels_host_test.cpp && kernels_host_test.exe
//
// This does not test the launching of kernels, nor the Java code: for those, run the
// JUnit test CudaPhaseTest on a computer with an NVIDIA GPU.

#define QPI_HOST_TEST
#include "../../main/cuda/qpi_kernels.cu"

#include <algorithm>
#include <complex>
#include <cstdio>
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

static void bluestein(float* data, qpi_int64 count, qpi_int64 stride, int n, int sign) {
   int m = 1;
   while (m < 2 * n - 1) {
      m *= 2;
   }
   // tables, as in CudaFft.bluesteinTables()
   std::vector<float> chirp(2 * n);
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
   std::vector<float> kernel(2 * m);
   for (int k = 0; k < m; k++) {
      cd sum(0.0, 0.0);
      for (int j = 0; j < m; j++) {
         sum += b[j] * std::polar(1.0, -2.0 * PI * (double) ((long long) j * k % m) / m);
      }
      kernel[2 * k] = (float) sum.real();
      kernel[2 * k + 1] = (float) sum.imag();
   }

   const qpi_int64 lines = count / n;
   const qpi_int64 chunk = std::min(lines, maxLines);
   std::vector<float> scratch(2 * chunk * m);
   for (qpi_int64 line0 = 0; line0 < lines; line0 += chunk) {
      const qpi_int64 c = std::min(chunk, lines - line0);
      const qpi_int64 scratchCount = c * m;
      for (qpi_int64 i = 0; i < scratchCount; i++) {
         bluesteinIn((size_t) i, data, scratch.data(), stride, n, line0, c, chirp.data());
      }
      radix2(scratch.data(), scratchCount, c, m, -1);
      for (qpi_int64 i = 0; i < scratchCount; i++) {
         bluesteinMultiply((size_t) i, scratch.data(), c, kernel.data());
      }
      radix2(scratch.data(), scratchCount, c, m, 1);
      for (qpi_int64 i = 0; i < c * n; i++) {
         bluesteinOut((size_t) i, data, scratch.data(), stride, n, line0, c, chirp.data(),
                      1.0f / m);
      }
   }
}

static void axis(float* data, qpi_int64 count, qpi_int64 stride, int n, int sign) {
   if (n == 1) {
      return;
   }
   if ((n & (n - 1)) == 0) {
      radix2(data, count, stride, n, sign);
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
   };
   const qpi_int64 chunks[] = {1000000, 7, 1};
   bool ok = true;
   for (const auto& size : sizes) {
      for (const qpi_int64 chunk : chunks) {
         maxLines = chunk;
         for (int sign = -1; sign <= 1; sign += 2) {
            const double error = test(size[0], size[1], size[2], sign);
            const bool pass = error < 2e-5;
            ok = ok && pass;
            printf("%2d x %3d x %3d  %s  lines at a time %7lld  error %.2e  %s\n",
                   size[0], size[1], size[2], sign < 0 ? "forward" : "inverse",
                   (long long) chunk, error, pass ? "ok" : "FAILED");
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
