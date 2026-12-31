package org.micromanager.deskew;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.imglib2.realtransform.AffineTransform3D;
import org.junit.Test;

/**
 * Unit tests for the geometry of the deskewed volume and the transform that produces it
 * ({@link CudaDeskewProcessor.Geometry} and {@link CudaDeskewProcessor#transformMatrix}).
 * These do not need a GPU.
 */
public class DeskewGeometryTest {

   /** Output sizes for stacks that were deskewed on a microscope. */
   @Test
   public void outputSizesOfKnownStacks() {
      // 4096 x 576, 67 slices of 3 um, 30 degrees, 0.1018 um pixels
      CudaDeskewProcessor.Geometry g = new CudaDeskewProcessor.Geometry(
               4096, 576, 67, 0.1018, 3.0, Math.toRadians(30.0));
      assertEquals(4096, g.newWidth);
      assertEquals(2474, g.newHeight);
      assertEquals(288, g.newDepth);
      assertEquals(1.5, g.newZSizeUm, 1e-9);
      assertEquals(1.0, g.xyScale, 1e-9);
      assertTrue(g.isSupported());
      assertEquals(2L * 4096 * 2474, g.sliceBytes(2));
      assertEquals(2L * 4096 * 2474 * 288, g.volumeBytes(2));
      assertEquals(2L * (4096L * 2474 + 4096L * 288 + 288L * 2474), g.projectionBytes(2));

      // same camera, 201 slices of 1 um
      g = new CudaDeskewProcessor.Geometry(4096, 576, 201, 0.1018, 1.0, Math.toRadians(30.0));
      assertEquals(4096, g.newWidth);
      assertEquals(2474, g.newHeight);
      assertEquals(288, g.newDepth);
   }

   /** When the slices are closer together than the pixels, x and y are scaled up. */
   @Test
   public void fineZStepScalesXY() {
      CudaDeskewProcessor.Geometry g = new CudaDeskewProcessor.Geometry(
               515, 131, 50, 0.1018, 0.1, Math.toRadians(30.0));
      assertEquals(0.1018 / 0.05, g.xyScale, 1e-9);
      assertEquals(1.0, g.depthScale, 1e-9);
      assertEquals(1049, g.newWidth);
      assertEquals(0.05, g.newZSizeUm, 1e-9);
   }

   /** Images that do not fit into a Java array are refused. */
   @Test
   public void hugeOutputIsNotSupported() {
      CudaDeskewProcessor.Geometry g = new CudaDeskewProcessor.Geometry(
               60000, 60000, 10, 0.1, 1.0, Math.toRadians(45.0));
      assertFalse(g.isSupported());
   }

   /** x is not mixed with y and z, and is not resampled when the xy scale is 1. */
   @Test
   public void xIsIndependent() {
      CudaDeskewProcessor.Geometry g = new CudaDeskewProcessor.Geometry(
               4096, 576, 67, 0.1018, 3.0, Math.toRadians(30.0));
      float[] m = g.matrix(Math.toRadians(30.0));
      assertEquals(12, m.length);
      assertEquals(1.0f, m[0], 0.0f);
      assertEquals(0.0f, m[1], 0.0f);
      assertEquals(0.0f, m[2], 0.0f);
      assertEquals(0.0f, m[3], 0.0f);
      assertEquals(0.0f, m[4], 0.0f);
      assertEquals(0.0f, m[8], 0.0f);
   }

   /**
    * The matrix maps output to input coordinates.  Its inverse must therefore put the whole
    * input stack inside the output volume, and make it (nearly) span that volume in y and z:
    * the output size and the transform belong together.
    */
   @Test
   public void inputStackFitsTheOutputVolume() {
      final double[][] cases = {
         // width, height, slices, pixel size, z step, degrees
         {4096, 576, 67, 0.1018, 3.0, 30.0},
         {4096, 576, 201, 0.1018, 1.0, 30.0},
         {515, 131, 50, 0.1018, 0.1, 30.0},
         {700, 301, 40, 0.1, 0.5, 60.0},
         {972, 246, 175, 0.2, 0.15, 45.0}};
      for (double[] c : cases) {
         final int width = (int) c[0];
         final int height = (int) c[1];
         final int slices = (int) c[2];
         final double theta = Math.toRadians(c[5]);
         CudaDeskewProcessor.Geometry g = new CudaDeskewProcessor.Geometry(
                  width, height, slices, c[3], c[4], theta);
         float[] m = g.matrix(theta);
         AffineTransform3D outputToInput = new AffineTransform3D();
         outputToInput.set(m[0], m[1], m[2], m[3], m[4], m[5], m[6], m[7],
                  m[8], m[9], m[10], m[11]);
         AffineTransform3D inputToOutput = outputToInput.inverse();

         double[] min = {Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE};
         double[] max = {-Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
         for (int corner = 0; corner < 8; corner++) {
            double[] in = {
               (corner & 1) == 0 ? 0 : width,
               (corner & 2) == 0 ? 0 : height,
               (corner & 4) == 0 ? 0 : slices};
            double[] out = new double[3];
            inputToOutput.apply(in, out);
            for (int d = 0; d < 3; d++) {
               min[d] = Math.min(min[d], out[d]);
               max[d] = Math.max(max[d], out[d]);
            }
         }
         final String what = "case " + java.util.Arrays.toString(c) + " -> " + g.newWidth
                  + " x " + g.newHeight + " x " + g.newDepth + ", input spans "
                  + java.util.Arrays.toString(min) + " to " + java.util.Arrays.toString(max);
         final int[] size = {g.newWidth, g.newHeight, g.newDepth};
         for (int d = 0; d < 3; d++) {
            // inside the volume (2 pixels of slack for rounding of the sizes) ...
            assertTrue(what, min[d] >= -2.0);
            assertTrue(what, max[d] <= size[d] + 2.0);
            // ... and filling it
            assertTrue(what, max[d] - min[d] >= size[d] - 4.0);
         }
      }
   }
}
