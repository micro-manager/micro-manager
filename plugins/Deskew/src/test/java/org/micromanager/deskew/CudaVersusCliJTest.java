package org.micromanager.deskew;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import ij.ImagePlus;
import ij.ImageStack;
import ij.process.ShortProcessor;
import java.io.IOException;
import net.haesleinhuepf.clij.clearcl.ClearCLBuffer;
import net.haesleinhuepf.clij2.CLIJ2;
import org.junit.Assume;
import org.junit.Test;

/**
 * Compares deskewing with CUDA ({@link CudaDeskew}) to deskewing with OpenCL (CLIJ2, as
 * used by {@link CliJDeskewProcessor}).  Needs an NVIDIA GPU as well as OpenCL; skipped
 * when either is missing.
 *
 * <p>The two are not bit-identical: CLIJ2 lets the GPU interpolate (OpenCL image sampler),
 * which works with weights of limited precision, whereas the CUDA kernel interpolates with
 * floats.  The test therefore uses smooth data and tolerances.
 */
public class CudaVersusCliJTest {
   // Grey values, for data that spans about 2000 - 38000.  Measured on an NVIDIA RTX 6000
   // Ada: mean difference 2.5 - 3.2, largest difference 73 - 197.
   private static final double MAX_MEAN_DIFFERENCE = 10.0;
   private static final long MAX_DIFFERENCE = 500;

   /**
    * Smooth test data (so that small differences in the interpolation weights give small
    * differences in the result), with structure in all directions.
    */
   private static short[][] smoothStack(int w, int h, int d) {
      short[][] stack = new short[d][w * h];
      for (int z = 0; z < d; z++) {
         for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
               final double value = 20000.0
                        + 8000.0 * Math.sin(x / 9.0)
                        + 6000.0 * Math.cos(y / 7.0 + z / 5.0)
                        + 4000.0 * Math.sin((x + 2.0 * y + 3.0 * z) / 11.0);
               stack[z][y * w + x] = (short) Math.round(value);
            }
         }
      }
      return stack;
   }

   private static short[][] deskewWithCuda(short[][] stack, int w, int h,
                                           CudaDeskewProcessor.Geometry g, double theta)
            throws IOException {
      final int d = stack.length;
      try (CudaDeskew cuda = new CudaDeskew(0)) {
         final long sliceBytes = 2L * w * h;
         final long gpuIn = cuda.alloc(sliceBytes * d);
         for (int z = 0; z < d; z++) {
            cuda.upload(gpuIn, z * sliceBytes, stack[z]);
         }
         final long gpuOut = cuda.alloc(g.volumeBytes(2));
         cuda.affineTransform(2, gpuIn, w, h, d, gpuOut, g.newWidth, g.newHeight, g.newDepth,
                  g.matrix(theta));
         short[][] result = new short[g.newDepth][g.newWidth * g.newHeight];
         for (int z = 0; z < g.newDepth; z++) {
            cuda.download(gpuOut, z * g.sliceBytes(2), result[z]);
         }
         return result;
      }
   }

   private static short[][] deskewWithCliJ(CLIJ2 clij2, short[][] stack, int w, int h,
                                           CudaDeskewProcessor.Geometry g, double theta) {
      ImageStack ijStack = new ImageStack(w, h);
      for (short[] slice : stack) {
         ijStack.addSlice(new ShortProcessor(w, h, slice, null));
      }
      ClearCLBuffer in = clij2.push(new ImagePlus("in", ijStack));
      ClearCLBuffer out = clij2.create(new long[] {g.newWidth, g.newHeight, g.newDepth},
               in.getNativeType());
      try {
         clij2.affineTransform3D(in, out, CliJDeskewProcessor.transformString(
                  g.deskewStep, g.xyScale, g.depthScale, theta, g.newHeight, g.newDepth));
         ImageStack resultStack = clij2.pull(out).getStack();
         short[][] result = new short[g.newDepth][];
         for (int z = 0; z < g.newDepth; z++) {
            result[z] = (short[]) resultStack.getProcessor(z + 1).getPixels();
         }
         return result;
      } finally {
         clij2.release(in);
         clij2.release(out);
      }
   }

   private static void compare(int w, int h, int d, double pixelSize, double zStep,
                               double degrees) throws IOException {
      CLIJ2 clij2 = null;
      try {
         clij2 = CLIJ2.getInstance();
      } catch (Throwable t) {
         Assume.assumeNoException("OpenCL (CLIJ2) not available", t);
      }
      final double theta = Math.toRadians(degrees);
      final CudaDeskewProcessor.Geometry g = new CudaDeskewProcessor.Geometry(
               w, h, d, pixelSize, zStep, theta);
      final short[][] stack = smoothStack(w, h, d);
      final short[][] cuda = deskewWithCuda(stack, w, h, g, theta);
      final short[][] clij = deskewWithCliJ(clij2, stack, w, h, g, theta);
      assertEquals(cuda.length, clij.length);

      final long nrVoxels = (long) g.newWidth * g.newHeight * g.newDepth;
      long zeroInOneOnly = 0;
      long maxDifference = 0;
      double sumDifference = 0.0;
      long nonZeroInBoth = 0;
      for (int z = 0; z < cuda.length; z++) {
         assertEquals(cuda[z].length, clij[z].length);
         for (int i = 0; i < cuda[z].length; i++) {
            final int a = cuda[z][i] & 0xffff;
            final int b = clij[z][i] & 0xffff;
            if (a != 0 && b != 0) {
               // The edge of the stack, where the data fades into the zeros around it, is
               // left out: there, values are large and change by thousands per pixel.
               nonZeroInBoth++;
               if (Math.min(a, b) > 5000) {
                  maxDifference = Math.max(maxDifference, Math.abs(a - b));
                  sumDifference += Math.abs(a - b);
               }
            } else if (a != b) {
               zeroInOneOnly++;
            }
         }
      }
      final String what = w + " x " + h + " x " + d + " -> " + g.newWidth + " x " + g.newHeight
               + " x " + g.newDepth + ": " + nonZeroInBoth + " of " + nrVoxels
               + " voxels with data, " + zeroInOneOnly + " zero in one only, max difference "
               + maxDifference + ", mean difference " + sumDifference / nonZeroInBoth;
      System.out.println("CUDA versus CLIJ2, " + what);
      // the stack is in the output of both, at the same place
      assertTrue(what, nonZeroInBoth > nrVoxels / 20);
      assertTrue(what, zeroInOneOnly < nonZeroInBoth / 50);
      // and has the same values, apart from the precision of the interpolation
      assertTrue(what, sumDifference / nonZeroInBoth < MAX_MEAN_DIFFERENCE);
      assertTrue(what, maxDifference < MAX_DIFFERENCE);
   }


   /** No resampling in x and y (slices further apart than the pixel size). */
   @Test
   public void sameResultWithCoarseZStep() throws IOException {
      Assume.assumeTrue("CUDA not available: " + CudaDeskew.unavailableReason(),
               CudaDeskew.isAvailable());
      compare(160, 96, 20, 0.1018, 1.0, 30.0);
   }

   /** Resampling in x and y (slices closer together than the pixel size). */
   @Test
   public void sameResultWithFineZStep() throws IOException {
      Assume.assumeTrue("CUDA not available: " + CudaDeskew.unavailableReason(),
               CudaDeskew.isAvailable());
      compare(120, 64, 40, 0.1018, 0.1, 30.0);
   }

   /** Another angle. */
   @Test
   public void sameResultAtSixtyDegrees() throws IOException {
      Assume.assumeTrue("CUDA not available: " + CudaDeskew.unavailableReason(),
               CudaDeskew.isAvailable());
      compare(100, 80, 30, 0.2, 0.5, 60.0);
   }
}
