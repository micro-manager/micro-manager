package org.micromanager.qpi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.Random;
import org.jtransforms.fft.FloatFFT_1D;
import org.jtransforms.fft.FloatFFT_2D;
import org.jtransforms.fft.FloatFFT_3D;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.micromanager.cuda.CudaContext;
import org.micromanager.cuda.CudaFftLibrary;

/**
 * Compares the reconstruction on the GPU with the one on the CPU.  These tests are skipped
 * on computers without an NVIDIA GPU, and when the precompiled kernels (qpi_kernels.ptx)
 * are not on the class path.  The tests of cuFFT are skipped when that library is absent.
 */
public class CudaPhaseTest {
   /**
    * Sizes as {depth, height, width}, for every way in which the built-in transform
    * handles an axis: small and large prime factors, and lengths above
    * {@link CudaFft#FFT_CAPACITY} or half of it.
    */
   private static final int[][] SIZES = {
      {1, 64, 128}, {1, 16, 8}, {1, 60, 100}, {1, 7, 9}, {1, 96, 128}, {1, 1, 5},
      {4, 8, 16}, {5, 8, 16}, {6, 10, 12}, {11, 40, 48}, {3, 5, 7}, {14, 40, 48},
      {1, 32, 2}, {1, 128, 512}, {23, 6, 34}, {31, 12, 61}, {2, 127, 38}, {1, 5, 2304},
      {1, 3, 2053}, {1, 3003, 2}, {1, 6144, 3}, {2, 3, 8192}, {1, 7000, 3}, {3, 2, 6151},
      {1, 2, 32768}, {1, 2, 13312},
   };

   @Before
   public void needsCuda() {
      Assume.assumeTrue("CUDA not available: " + CudaPhase.unavailableReason(),
            CudaPhase.isAvailable());
   }

   private static float[] randomComplex(long count, long seed) {
      final Random random = new Random(seed);
      final float[] result = new float[(int) (2 * count)];
      for (int i = 0; i < result.length; i++) {
         result[i] = random.nextFloat() - 0.5f;
      }
      return result;
   }

   private static float[][] randomStack(int nSlices, int n, long seed) {
      final Random random = new Random(seed);
      final float[][] result = new float[nSlices][n];
      for (float[] slice : result) {
         for (int i = 0; i < n; i++) {
            slice[i] = 1000.0f + 200.0f * random.nextFloat();
         }
      }
      return result;
   }

   /** Largest difference, relative to the largest expected value. */
   private static double relativeError(float[] expected, float[] actual) {
      assertEquals(expected.length, actual.length);
      double largest = 0.0;
      double difference = 0.0;
      for (int i = 0; i < expected.length; i++) {
         largest = Math.max(largest, Math.abs(expected[i]));
         difference = Math.max(difference, Math.abs((double) expected[i] - actual[i]));
      }
      return difference / largest;
   }

   private static void checkTransforms(boolean allowCufft, long maxLines) throws IOException {
      try (CudaContext context = CudaPhase.openContext(0)) {
         for (int[] size : SIZES) {
            final long count = (long) size[0] * size[1] * size[2];
            for (boolean forward : new boolean[] {true, false}) {
               final float[] data = randomComplex(count, count);
               final float[] expected = data.clone();
               if (size[0] > 1) {
                  final FloatFFT_3D fft = new FloatFFT_3D(size[0], size[1], size[2]);
                  if (forward) {
                     fft.complexForward(expected);
                  } else {
                     fft.complexInverse(expected, false);
                  }
               } else if (size[1] == 1) {
                  // JTransforms has no 2D transform of a single row
                  final FloatFFT_1D fft = new FloatFFT_1D(size[2]);
                  if (forward) {
                     fft.complexForward(expected);
                  } else {
                     fft.complexInverse(expected, false);
                  }
               } else {
                  final FloatFFT_2D fft = new FloatFFT_2D(size[1], size[2]);
                  if (forward) {
                     fft.complexForward(expected);
                  } else {
                     fft.complexInverse(expected, false);
                  }
               }
               final long pointer = context.alloc(8L * count);
               try (CudaFft fft = new CudaFft(context, size[0], size[1], size[2],
                     allowCufft)) {
                  assertEquals(fft.method(), allowCufft, fft.usesCufft());
                  fft.maxLinesForTest_ = maxLines;
                  context.upload(pointer, 0, data);
                  fft.transform(pointer, forward);
                  context.download(pointer, 0, data);
               } finally {
                  context.free(pointer);
               }
               final double error = relativeError(expected, data);
               assertTrue(size[0] + " x " + size[1] + " x " + size[2]
                     + (forward ? " forward" : " inverse") + ": error " + error,
                     error < 1e-4);
            }
         }
      }
   }

   @Test
   public void builtInTransformMatchesJTransforms() throws IOException {
      checkTransforms(false, 0);
   }

   @Test
   public void builtInTransformInSmallGroupsOfLines() throws IOException {
      checkTransforms(false, 7);
   }

   @Test
   public void cufftMatchesJTransforms() throws IOException {
      Assume.assumeTrue("cuFFT not available: " + CudaFftLibrary.unavailableReason(),
            CudaFftLibrary.isAvailable());
      checkTransforms(true, 0);
   }

   private static void check2D(int height, int width, int nSlices, boolean allowCufft)
         throws IOException {
      final PhaseTransferFunction2D.Parameters p = new PhaseTransferFunction2D.Parameters(
            height, width, nSlices, 0.3238, 0.8, 0.532, 1.0, 0.75, 0.4, 1.0, true, 0.0, 0.0);
      final float[][] filter = PhaseTransferFunction2D.phaseInverseFilterInPlace(
            PhaseTransferFunction2D.computeTransferFunction(p), 1e-3, 0.25);
      final float[][] stack = randomStack(nSlices, height * width, 11);
      final PhaseTransferFunction2D.Accumulator acc = new PhaseTransferFunction2D.Accumulator(
            filter, height, width, new FloatFFT_2D(height, width));
      for (int z = 0; z < nSlices; z++) {
         acc.addSlice(z, stack[z]);
      }
      final float[] expected = acc.finish();
      try (CudaPhase cuda = CudaPhase.forPhase2D(0, filter, height, width, allowCufft)) {
         assertEquals(cuda.description(), allowCufft, cuda.fft().usesCufft());
         // twice: the second stack must not see anything of the first
         for (int repeat = 0; repeat < 2; repeat++) {
            final double error = relativeError(expected, cuda.reconstruct2D(stack));
            assertTrue(height + " x " + width + ": error " + error, error < 1e-3);
         }
      }
   }

   private static void check3D(int height, int width, int nSlices, int zPadding,
                               boolean allowCufft) throws IOException {
      final PhaseTransferFunction2D.Parameters p = new PhaseTransferFunction2D.Parameters(
            height, width, nSlices, 0.3238, 0.8, 0.532, 1.0, 0.75, 0.4, 0.0, true, 0.0, 0.0);
      final float[][] transferFunction =
            PhaseTransferFunction3D.computeTransferFunction(p, zPadding);
      final float[][] stack = randomStack(nSlices, height * width, 13);
      final float[][] expected = PhaseTransferFunction3D.applyInverse(stack,
            transferFunction, height, width, zPadding, 1e-3, 0.25);
      try (CudaPhase cuda = CudaPhase.forPhase3D(0, transferFunction, height, width,
            zPadding, 1e-3, 0.25, allowCufft)) {
         assertEquals(cuda.description(), allowCufft, cuda.fft().usesCufft());
         for (int repeat = 0; repeat < 2; repeat++) {
            final float[][] actual = cuda.reconstruct3D(stack);
            assertEquals(nSlices, actual.length);
            // relative to the largest value of the whole volume
            float largest = 0.0f;
            for (float[] slice : expected) {
               for (float v : slice) {
                  largest = Math.max(largest, Math.abs(v));
               }
            }
            for (int z = 0; z < nSlices; z++) {
               assertEquals(expected[z].length, actual[z].length);
               for (int i = 0; i < expected[z].length; i++) {
                  assertEquals("slice " + z + ", padding " + zPadding, expected[z][i],
                        actual[z][i], 1e-3f * largest);
               }
            }
         }
      }
   }

   @Test
   public void reconstruction2DMatchesCpuWithBuiltInTransform() throws IOException {
      check2D(64, 128, 7, false);
      check2D(50, 60, 5, false);
   }

   @Test
   public void reconstruction2DMatchesCpuWithCufft() throws IOException {
      Assume.assumeTrue("cuFFT not available: " + CudaFftLibrary.unavailableReason(),
            CudaFftLibrary.isAvailable());
      check2D(64, 128, 7, true);
      check2D(50, 60, 5, true);
   }

   @Test
   public void reconstruction3DMatchesCpuWithBuiltInTransform() throws IOException {
      check3D(32, 64, 8, 0, false);
      check3D(40, 48, 8, 3, false);
      // more padding than slices: padded with zeros
      check3D(40, 48, 5, 6, false);
   }

   @Test
   public void reconstruction3DMatchesCpuWithCufft() throws IOException {
      Assume.assumeTrue("cuFFT not available: " + CudaFftLibrary.unavailableReason(),
            CudaFftLibrary.isAvailable());
      check3D(32, 64, 8, 0, true);
      check3D(40, 48, 8, 3, true);
      check3D(40, 48, 5, 6, true);
   }

   @Test
   public void closedInstanceRefusesWork() throws IOException {
      final PhaseTransferFunction2D.Parameters p = new PhaseTransferFunction2D.Parameters(
            16, 16, 3, 0.3238, 0.8, 0.532, 1.0, 0.75, 0.4, 0.0, false, 0.0, 0.0);
      final float[][] filter = PhaseTransferFunction2D.phaseInverseFilterInPlace(
            PhaseTransferFunction2D.computeTransferFunction(p), 1e-3, 0.0);
      final CudaPhase cuda = CudaPhase.forPhase2D(0, filter, 16, 16, false);
      cuda.close();
      cuda.close();
      boolean failed = false;
      try {
         cuda.reconstruct2D(randomStack(3, 256, 1));
      } catch (IOException e) {
         failed = true;
      }
      assertTrue(failed);
      assertFalse(cuda.fft().usesCufft());
   }
}
