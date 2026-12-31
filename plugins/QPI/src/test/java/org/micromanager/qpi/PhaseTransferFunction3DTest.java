package org.micromanager.qpi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;

/**
 * Compares the Java 3D phase reconstruction, and the focus search built on
 * it, with reference output of waveorder.  The reference files are produced
 * by src/test/python/make_reference.py.
 */
public class PhaseTransferFunction3DTest {
   private static final int NZ = 8;
   private static final int HEIGHT = 40;
   private static final int WIDTH = 48;
   private static final int Z_PADDING = 3;

   private static float[] readFloats(String name) throws IOException {
      try (InputStream in = PhaseTransferFunction3DTest.class.getResourceAsStream(
            "/org/micromanager/qpi/testdata/" + name)) {
         assertNotNull("Missing test data " + name, in);
         ByteArrayOutputStream bytes = new ByteArrayOutputStream();
         byte[] buffer = new byte[65536];
         int n;
         while ((n = in.read(buffer)) > 0) {
            bytes.write(buffer, 0, n);
         }
         ByteBuffer bb = ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
         float[] result = new float[bb.remaining() / 4];
         bb.asFloatBuffer().get(result);
         return result;
      }
   }

   private static PhaseTransferFunction2D.Parameters parameters() {
      return new PhaseTransferFunction2D.Parameters(HEIGHT, WIDTH, NZ,
            0.3238, 0.8, 0.532, 1.0, 0.75, 0.4, 0.0, true, 0.0, 0.0);
   }

   private static float[][] readStack() throws IOException {
      final int n = HEIGHT * WIDTH;
      float[] flat = readFloats("small3d_stack.raw");
      assertEquals(NZ * n, flat.length);
      float[][] stack = new float[NZ][n];
      for (int z = 0; z < NZ; z++) {
         System.arraycopy(flat, z * n, stack[z], 0, n);
      }
      return stack;
   }

   @Test
   public void reconstructionMatchesWaveorder() throws IOException {
      final int n = HEIGHT * WIDTH;
      float[] expected = readFloats("small3d_phase.raw");
      assertEquals(NZ * n, expected.length);
      float[][] phase = PhaseTransferFunction3D.reconstruct(readStack(), parameters(),
            Z_PADDING, 1e-3, 0.0);
      double maxDiff = 0.0;
      double maxRef = 0.0;
      for (int z = 0; z < NZ; z++) {
         for (int i = 0; i < n; i++) {
            maxDiff = Math.max(maxDiff, Math.abs(phase[z][i] - expected[z * n + i]));
            maxRef = Math.max(maxRef, Math.abs(expected[z * n + i]));
         }
      }
      assertTrue("Reference data is all zero", maxRef > 0.0);
      assertTrue("3D reconstruction differs from waveorder: " + maxDiff / maxRef,
            maxDiff / maxRef < 1e-2);
   }

   @Test
   public void focusIsFoundAtTheCenterOfASimulatedSphere() throws IOException {
      // The simulated sphere sits in the middle of the stack.
      FocusFinder.Result result = FocusFinder.findFocus(readStack(), parameters(), 1e-3, 0.0);
      // One crop for each quadrant and one for the center of the image.
      assertEquals(5, result.focusSlicePerCrop.length);
      assertEquals(result.focusSlice - NZ / 2, result.zFocusOffset);
      System.out.println("focus offset " + result.zFocusOffset + ", per crop "
            + java.util.Arrays.toString(result.focusSlicePerCrop));
      assertTrue("Focus offset " + result.zFocusOffset, Math.abs(result.zFocusOffset) <= 1);
   }
}
