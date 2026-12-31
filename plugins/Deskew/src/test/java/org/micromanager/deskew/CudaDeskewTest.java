package org.micromanager.deskew;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.util.Random;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests of {@link CudaDeskew}: the kernels, and the life cycle of the shared instances.
 * These need an NVIDIA GPU with a driver that accepts our kernels; they are skipped on
 * computers without one.
 */
public class CudaDeskewTest {
   private static final long MB = 1L << 20;

   /** Skips the tests on computers where CUDA can not be used. */
   @Before
   public void needsCuda() {
      Assume.assumeTrue("CUDA not available: " + CudaDeskew.unavailableReason(),
               CudaDeskew.isAvailable());
   }

   /** Makes sure that no test leaves a shared instance (and its GPU memory) behind. */
   @After
   public void closeSharedInstances() {
      CudaDeskew.closeShared();
   }

   private static boolean isClosed(CudaDeskew cuda) {
      try {
         cuda.freeMemory();
         return false;
      } catch (IOException e) {
         return true;
      }
   }

   private static Object randomVolume(int bytesPerPixel, int nrPixels, long seed) {
      Random rnd = new Random(seed);
      if (bytesPerPixel == 1) {
         byte[] pixels = new byte[nrPixels];
         rnd.nextBytes(pixels);
         return pixels;
      }
      short[] pixels = new short[nrPixels];
      for (int i = 0; i < nrPixels; i++) {
         pixels[i] = (short) rnd.nextInt(65536);
      }
      return pixels;
   }

   private static int get(Object pixels, int index) {
      return pixels instanceof byte[]
               ? ((byte[]) pixels)[index] & 0xff : ((short[]) pixels)[index] & 0xffff;
   }

   private static Object newPixels(int bytesPerPixel, int nrPixels) {
      return bytesPerPixel == 1 ? new byte[nrPixels] : new short[nrPixels];
   }

   // --------------------------------------------------------------------------------------
   // Kernels
   // --------------------------------------------------------------------------------------

   /** Maximum and average projections along all axes equal a plain Java calculation. */
   @Test
   public void projectionsMatchReference() throws IOException {
      final int[][] sizes = {{70, 45, 33}, {1, 1, 1}, {31, 2, 5}, {33, 1, 7}, {5, 300, 3},
         {3, 4, 200}};
      try (CudaDeskew cuda = new CudaDeskew(0)) {
         for (int[] size : sizes) {
            for (int bytesPerPixel = 1; bytesPerPixel <= 2; bytesPerPixel++) {
               checkProjections(cuda, bytesPerPixel, size[0], size[1], size[2]);
            }
         }
      }
   }

   private static void checkProjections(CudaDeskew cuda, int bytesPerPixel, int w, int h,
                                        int d) throws IOException {
      final Object volume = randomVolume(bytesPerPixel, w * h * d, w * 31 + h * 17 + d);
      final long gpuVolume = cuda.alloc((long) w * h * d * bytesPerPixel);
      cuda.upload(gpuVolume, 0, volume);
      for (int axis = 0; axis < 3; axis++) {
         final int outWidth = axis == CudaDeskew.AXIS_X ? d : w;
         final int outHeight = axis == CudaDeskew.AXIS_Y ? d : h;
         final int length = axis == CudaDeskew.AXIS_X ? w : (axis == CudaDeskew.AXIS_Y ? h : d);
         for (int mode = 0; mode < 2; mode++) {
            final long gpuOut = cuda.alloc((long) outWidth * outHeight * bytesPerPixel);
            cuda.project(axis, bytesPerPixel, gpuVolume, w, h, d, gpuOut, mode == 0);
            final Object out = newPixels(bytesPerPixel, outWidth * outHeight);
            cuda.download(gpuOut, 0, out);
            cuda.free(gpuOut);
            for (int b = 0; b < outHeight; b++) {
               for (int a = 0; a < outWidth; a++) {
                  long sum = 0;
                  int max = 0;
                  for (int i = 0; i < length; i++) {
                     final int x = axis == CudaDeskew.AXIS_X ? i : a;
                     final int y = axis == CudaDeskew.AXIS_X ? b
                              : (axis == CudaDeskew.AXIS_Y ? i : b);
                     final int z = axis == CudaDeskew.AXIS_X ? a
                              : (axis == CudaDeskew.AXIS_Y ? b : i);
                     final int value = get(volume, (z * h + y) * w + x);
                     sum += value;
                     max = Math.max(max, value);
                  }
                  final int expected = mode == 0 ? max : (int) ((sum + length / 2) / length);
                  assertEquals(bytesPerPixel + " byte(s), " + w + " x " + h + " x " + d
                           + ", axis " + axis + ", mode " + mode + ", pixel " + a + ", " + b,
                           expected, get(out, b * outWidth + a));
               }
            }
         }
      }
      cuda.free(gpuVolume);
   }

   /**
    * The affine transform equals trilinear interpolation calculated in Java, for transforms
    * with and without resampling in x.  Small differences are allowed: the kernel truncates
    * where this test does not round at all, and the GPU may round intermediate results
    * differently (which matters, as the random test data differs by up to the full range
    * between neighbouring pixels).
    */
   @Test
   public void affineTransformMatchesReference() throws IOException {
      final double[][] cases = {
         // width, height, slices, pixel size, z step, degrees
         {64, 40, 12, 0.1018, 1.0, 30.0},
         {50, 31, 20, 0.1018, 0.1, 30.0},
         {37, 45, 9, 0.2, 0.5, 60.0}};
      try (CudaDeskew cuda = new CudaDeskew(0)) {
         for (double[] c : cases) {
            for (int bytesPerPixel = 1; bytesPerPixel <= 2; bytesPerPixel++) {
               checkAffineTransform(cuda, bytesPerPixel, (int) c[0], (int) c[1], (int) c[2],
                        c[3], c[4], Math.toRadians(c[5]));
            }
         }
      }
   }

   private static void checkAffineTransform(CudaDeskew cuda, int bytesPerPixel, int w, int h,
                                            int d, double pixelSize, double zStep,
                                            double theta) throws IOException {
      final CudaDeskewProcessor.Geometry g = new CudaDeskewProcessor.Geometry(
               w, h, d, pixelSize, zStep, theta);
      final float[] m = g.matrix(theta);
      final int ow = g.newWidth;
      final int oh = g.newHeight;
      final int od = g.newDepth;
      final Object in = randomVolume(bytesPerPixel, w * h * d, 7);
      final long gpuIn = cuda.alloc((long) w * h * d * bytesPerPixel);
      final long gpuOut = cuda.alloc((long) ow * oh * od * bytesPerPixel);
      cuda.upload(gpuIn, 0, in);
      cuda.affineTransform(bytesPerPixel, gpuIn, w, h, d, gpuOut, ow, oh, od, m);
      final Object out = newPixels(bytesPerPixel, ow * oh * od);
      cuda.download(gpuOut, 0, out);
      cuda.free(gpuIn);
      cuda.free(gpuOut);

      final float maxValue = bytesPerPixel == 1 ? 255.0f : 65535.0f;
      final float tolerance = 1.0f + maxValue * 1.0e-4f;
      long nonZero = 0;
      for (int k = 0; k < od; k++) {
         for (int j = 0; j < oh; j++) {
            for (int i = 0; i < ow; i++) {
               final float x = i + 0.5f;
               final float y = j + 0.5f;
               final float z = k + 0.5f;
               final float u = m[0] * x + m[1] * y + m[2] * z + m[3] - 0.5f;
               final float v = m[4] * x + m[5] * y + m[6] * z + m[7] - 0.5f;
               final float t = m[8] * x + m[9] * y + m[10] * z + m[11] - 0.5f;
               final int x0 = (int) Math.floor(u);
               final int y0 = (int) Math.floor(v);
               final int z0 = (int) Math.floor(t);
               final float a = u - x0;
               final float b = v - y0;
               final float c = t - z0;
               float pix = 0.0f;
               for (int corner = 0; corner < 8; corner++) {
                  final int dx = corner & 1;
                  final int dy = (corner >> 1) & 1;
                  final int dz = (corner >> 2) & 1;
                  final int xx = x0 + dx;
                  final int yy = y0 + dy;
                  final int zz = z0 + dz;
                  if (xx >= 0 && yy >= 0 && zz >= 0 && xx < w && yy < h && zz < d) {
                     pix += get(in, (zz * h + yy) * w + xx)
                              * (dx == 0 ? 1.0f - a : a)
                              * (dy == 0 ? 1.0f - b : b)
                              * (dz == 0 ? 1.0f - c : c);
                  }
               }
               pix = Math.max(0.0f, Math.min(maxValue, pix));
               final int actual = get(out, (k * oh + j) * ow + i);
               if (actual != 0) {
                  nonZero++;
               }
               if (Math.abs(actual - pix) > tolerance) {
                  fail(bytesPerPixel + " byte(s), " + w + " x " + h + " x " + d + " -> "
                           + ow + " x " + oh + " x " + od + ", voxel " + i + ", " + j + ", "
                           + k + ": expected " + pix + ", got " + actual);
               }
            }
         }
      }
      // the stack must actually be in the output
      assertTrue("only " + nonZero + " non-zero voxels", nonZero > (long) w * h * d / 2);
   }

   // --------------------------------------------------------------------------------------
   // Shared instances
   // --------------------------------------------------------------------------------------

   /** The instance and its output volume survive release, and are reused. */
   @Test
   public void sharedInstanceKeepsOutputBetweenUsers() throws IOException {
      CudaDeskew first = CudaDeskew.acquire(0);
      final long freeAtStart = first.freeMemory();
      final long pointer = first.retainedOutput(256 * MB);
      assertEquals(256 * MB, first.retainedOutputBytes());
      CudaDeskew.release(first);
      assertFalse(isClosed(first));

      CudaDeskew second = CudaDeskew.acquire(0);
      assertSame(first, second);
      assertEquals(pointer, second.retainedOutput(256 * MB));
      assertTrue(freeAtStart - second.freeMemory() >= 256 * MB);

      // another size: reallocated, the old one is freed
      second.retainedOutput(384 * MB);
      assertEquals(384 * MB, second.retainedOutputBytes());
      assertTrue(freeAtStart - second.freeMemory() < 600 * MB);

      second.releaseRetainedOutput();
      assertEquals(0, second.retainedOutputBytes());
      assertTrue(freeAtStart - second.freeMemory() < 128 * MB);
      CudaDeskew.release(second);
   }

   /** closeShared closes unused instances right away, used ones when they are released. */
   @Test
   public void closeSharedWaitsForUsers() throws IOException {
      CudaDeskew cuda = CudaDeskew.acquire(0);
      CudaDeskew.release(cuda);
      CudaDeskew.closeShared();
      assertTrue(isClosed(cuda));

      cuda = CudaDeskew.acquire(0);
      CudaDeskew.closeShared();
      assertFalse(isClosed(cuda));
      CudaDeskew.release(cuda);
      assertTrue(isClosed(cuda));

      // acquiring again cancels a pending close
      CudaDeskew a = CudaDeskew.acquire(0);
      CudaDeskew.closeShared();
      CudaDeskew b = CudaDeskew.acquire(0);
      assertSame(a, b);
      CudaDeskew.release(a);
      assertFalse(isClosed(b));
      CudaDeskew.release(b);
   }

   /**
    * closeShared releases the output volume even when the instance is still in use (it does
    * not depend on every user releasing the instance), but not while the volume is locked.
    */
   @Test
   public void closeSharedReleasesOutputOfUsedInstance() throws IOException {
      CudaDeskew cuda = CudaDeskew.acquire(0);
      cuda.retainedOutput(256 * MB);
      CudaDeskew.closeShared();
      assertFalse(isClosed(cuda));
      assertEquals(0, cuda.retainedOutputBytes());

      // while a stack is being processed, the release is postponed until it is done
      cuda.lockOutput();
      cuda.retainedOutput(256 * MB);
      final Thread other = new Thread(CudaDeskew::closeShared);
      other.start();
      try {
         other.join(10000);
      } catch (InterruptedException e) {
         fail("interrupted");
      }
      assertFalse("closeShared must not wait for the lock", other.isAlive());
      assertEquals(256 * MB, cuda.retainedOutputBytes());
      cuda.unlockOutput();
      assertEquals(0, cuda.retainedOutputBytes());
      CudaDeskew.release(cuda);
   }

   /** A retired instance is closed right away, and replaced by a new one. */
   @Test
   public void retiredInstanceIsReplaced() throws IOException {
      CudaDeskew broken = CudaDeskew.acquire(0);
      assertFalse(broken.isClosed());
      CudaDeskew.retire(broken);
      assertTrue(broken.isClosed());
      assertTrue(isClosed(broken));
      CudaDeskew fresh = CudaDeskew.acquire(0);
      assertNotSame(broken, fresh);
      // the user of the retired instance still releases it
      CudaDeskew.release(broken);
      assertFalse(isClosed(fresh));
      // memory of the retired instance can be "freed" without harm
      broken.free(12345L);
      final long pointer = fresh.alloc(MB);
      fresh.free(pointer);
      CudaDeskew.release(fresh);
   }

   /** Running out of memory is reported as such, and leaves the context usable. */
   @Test
   public void outOfMemoryLeavesContextUsable() throws IOException {
      try (CudaDeskew cuda = new CudaDeskew(0)) {
         try {
            cuda.alloc(1L << 46); // 64 TB
            fail("allocation of 64 TB succeeded");
         } catch (CudaDeskew.CudaException e) {
            assertEquals(2, e.code());
            assertTrue(e.contextStillUsable());
         }
         final long pointer = cuda.alloc(MB);
         cuda.free(pointer);
      }
   }
}
