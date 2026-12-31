package org.micromanager.qpi;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Random;
import org.jtransforms.fft.DoubleFFT_1D;
import org.junit.Test;

/**
 * Tests the tables that {@link CudaFft} sends to the GPU, by carrying out on the CPU what
 * the kernels do with them.  Needs no GPU.
 */
public class CudaFftTablesTest {

   @Test
   public void convolutionLengthIsSmallestPowerOfTwoThatFits() {
      // at least 2n - 1
      assertEquals(8, CudaFft.convolutionLength(3));
      assertEquals(8, CudaFft.convolutionLength(4));
      assertEquals(16, CudaFft.convolutionLength(5));
      assertEquals(32, CudaFft.convolutionLength(11));
      assertEquals(32, CudaFft.convolutionLength(16));
      assertEquals(64, CudaFft.convolutionLength(17));
      assertEquals(8192, CudaFft.convolutionLength(2304));
   }

   @Test
   public void tablesGiveTheFourierTransform() {
      final Random random = new Random(7);
      for (int n : new int[] {3, 5, 6, 7, 11, 12, 21, 100, 1200, 2304}) {
         for (boolean forward : new boolean[] {true, false}) {
            final int m = CudaFft.convolutionLength(n);
            final float[][] tables = CudaFft.bluesteinTables(n, m, forward);
            final float[] chirp = tables[0];
            final float[] kernel = tables[1];
            assertEquals(2 * n, chirp.length);
            assertEquals(2 * m, kernel.length);

            final double[] x = new double[2 * n];
            for (int i = 0; i < x.length; i++) {
               x[i] = random.nextDouble() - 0.5;
            }
            // bluestein_in
            final double[] a = new double[2 * m];
            for (int j = 0; j < n; j++) {
               a[2 * j] = x[2 * j] * chirp[2 * j] - x[2 * j + 1] * chirp[2 * j + 1];
               a[2 * j + 1] = x[2 * j] * chirp[2 * j + 1] + x[2 * j + 1] * chirp[2 * j];
            }
            // forward transform, bluestein_multiply, inverse transform
            final DoubleFFT_1D fftM = new DoubleFFT_1D(m);
            fftM.complexForward(a);
            for (int j = 0; j < m; j++) {
               final double re = a[2 * j] * kernel[2 * j] - a[2 * j + 1] * kernel[2 * j + 1];
               final double im = a[2 * j] * kernel[2 * j + 1] + a[2 * j + 1] * kernel[2 * j];
               a[2 * j] = re;
               a[2 * j + 1] = im;
            }
            fftM.complexInverse(a, false);
            // bluestein_out
            final double[] result = new double[2 * n];
            for (int j = 0; j < n; j++) {
               final double cr = chirp[2 * j] / (double) m;
               final double ci = chirp[2 * j + 1] / (double) m;
               result[2 * j] = a[2 * j] * cr - a[2 * j + 1] * ci;
               result[2 * j + 1] = a[2 * j] * ci + a[2 * j + 1] * cr;
            }

            final double[] expected = x.clone();
            if (forward) {
               new DoubleFFT_1D(n).complexForward(expected);
            } else {
               new DoubleFFT_1D(n).complexInverse(expected, false);
            }
            double largest = 0.0;
            double difference = 0.0;
            for (int i = 0; i < expected.length; i++) {
               largest = Math.max(largest, Math.abs(expected[i]));
               difference = Math.max(difference, Math.abs(expected[i] - result[i]));
            }
            // the tables are single precision
            assertTrue("n = " + n + (forward ? " forward" : " inverse") + ": error "
                  + difference / largest, difference / largest < 1e-5);
         }
      }
   }

   @Test
   public void radicesMultiplyToTheLength() {
      for (int n = 2; n <= CudaFft.FFT_CAPACITY; n++) {
         final int[] radices = CudaFft.radices(n);
         int rest = n;
         while (rest % 2 == 0) {
            rest /= 2;
         }
         for (int p = 3; p <= CudaFft.FFT_MAX_RADIX; p += 2) {
            while (rest % p == 0) {
               rest /= p;
            }
         }
         if (rest != 1) {
            assertNull("n = " + n, radices);
            continue;
         }
         assertNotNull("n = " + n, radices);
         int product = 1;
         for (int p : radices) {
            assertTrue("n = " + n, p >= 2 && p <= CudaFft.FFT_MAX_RADIX);
            product *= p;
         }
         assertEquals(n, product);
      }
      assertNull(CudaFft.radices(1));
      assertNull(CudaFft.radices(2 * CudaFft.FFT_CAPACITY));
      assertArrayEquals(new int[] {2, 23}, CudaFft.radices(46));
      assertNull(CudaFft.radices(58));
   }

   @Test
   public void reorderingOfPowersOfTwoIsItsOwnInverse() {
      // fft_lines_bluestein relies on this
      for (int n = 2; n <= CudaFft.FFT_CAPACITY; n *= 2) {
         final float[] perm = CudaFft.linesPlan(n, CudaFft.radices(n))[0];
         for (int j = 0; j < n; j++) {
            assertEquals("n = " + n, j, (int) perm[(int) perm[j]]);
         }
      }
   }

   @Test
   public void longLinesAreSplitInTwoLengthsThatFit() {
      assertNull(CudaFft.split(CudaFft.FFT_CAPACITY));
      // prime factor 29
      assertNull(CudaFft.split(2 * 29 * 128));
      for (int n : new int[] {8192, 7000, 9568 * 2, 16384, 1 << 24, 6144 * 6144}) {
         final int[] split = CudaFft.split(n);
         assertNotNull("n = " + n, split);
         assertEquals(n, split[0] * split[1]);
         assertNotNull("n = " + n, CudaFft.radices(split[0]));
         assertNotNull("n = " + n, CudaFft.radices(split[1]));
      }
      // would need a length above the capacity
      assertNull(CudaFft.split(1 << 26));
   }

   @Test
   public void bluesteinLengthCanBeTransformed() {
      // fft_lines_bluestein needs a power of two
      assertEquals(4096, CudaFft.bluesteinLength(1031));
      assertEquals(4096, CudaFft.bluesteinLength(2048));
      // too long for that: the shortest length that fft_lines can transform
      final int m = CudaFft.bluesteinLength(2053);
      assertTrue(m >= 2 * 2053 - 1 && m < 4200);
      assertNotNull(CudaFft.radices(m));
      // no such length
      assertEquals(16384, CudaFft.bluesteinLength(6151));
   }

   /** Stage of fft_lines: the function fftLinesButterfly of qpi_kernels.cu, for any radix. */
   private static void stage(double[] buf, int n, int p, int len, float[] roots,
                             double conj) {
      final int step = n / (p * len);
      final double[] tr = new double[p];
      final double[] ti = new double[p];
      for (int e = 0; e < n / p; e++) {
         final int group = e / len;
         final int k = e - group * len;
         final int base = group * p * len + k;
         for (int r = 0; r < p; r++) {
            final double wr = roots[2 * r * k * step];
            final double wi = conj * roots[2 * r * k * step + 1];
            final double xr = buf[2 * (base + r * len)];
            final double xi = buf[2 * (base + r * len) + 1];
            tr[r] = xr * wr - xi * wi;
            ti[r] = xr * wi + xi * wr;
         }
         for (int q = 0; q < p; q++) {
            double sr = 0.0;
            double si = 0.0;
            for (int r = 0; r < p; r++) {
               final int t = ((r * q) % p) * (n / p);
               final double wr = roots[2 * t];
               final double wi = conj * roots[2 * t + 1];
               sr += tr[r] * wr - ti[r] * wi;
               si += tr[r] * wi + ti[r] * wr;
            }
            buf[2 * (base + q * len)] = sr;
            buf[2 * (base + q * len) + 1] = si;
         }
      }
   }

   @Test
   public void linesPlanGivesTheFourierTransform() {
      final Random random = new Random(3);
      for (int n : new int[] {2, 3, 8, 12, 30, 32, 46, 128, 1200, 2304, 4199, 6144}) {
         for (boolean forward : new boolean[] {true, false}) {
            final int[] radices = CudaFft.radices(n);
            final float[][] plan = CudaFft.linesPlan(n, radices);
            assertEquals(radices.length, plan[2].length);
            final double[] x = new double[2 * n];
            for (int i = 0; i < x.length; i++) {
               x[i] = random.nextDouble() - 0.5;
            }
            // fftLinesLoad
            final double[] buf = new double[2 * n];
            for (int j = 0; j < n; j++) {
               buf[2 * (int) plan[0][j]] = x[2 * j];
               buf[2 * (int) plan[0][j] + 1] = x[2 * j + 1];
            }
            int len = 1;
            for (float radix : plan[2]) {
               stage(buf, n, (int) radix, len, plan[1], forward ? 1.0 : -1.0);
               len *= (int) radix;
            }

            final double[] expected = x.clone();
            if (forward) {
               new DoubleFFT_1D(n).complexForward(expected);
            } else {
               new DoubleFFT_1D(n).complexInverse(expected, false);
            }
            double largest = 0.0;
            double difference = 0.0;
            for (int i = 0; i < expected.length; i++) {
               largest = Math.max(largest, Math.abs(expected[i]));
               difference = Math.max(difference, Math.abs(expected[i] - buf[i]));
            }
            // the table is single precision
            assertTrue("n = " + n + (forward ? " forward" : " inverse") + ": error "
                  + difference / largest, difference / largest < 1e-5);
         }
      }
   }
}
