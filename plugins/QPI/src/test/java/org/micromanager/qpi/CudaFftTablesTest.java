package org.micromanager.qpi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Random;
import org.jtransforms.fft.DoubleFFT_1D;
import org.junit.Test;

/**
 * Tests the tables of Bluestein's algorithm that {@link CudaFft} sends to the GPU, by
 * carrying out on the CPU what the kernels do with them.  Needs no GPU.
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
}
