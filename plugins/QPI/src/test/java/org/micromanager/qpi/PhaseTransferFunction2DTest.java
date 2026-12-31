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
 * Compares the Java phase reconstruction with reference output of waveorder.
 * The reference files are produced by src/test/python/make_reference.py; the
 * parameters below repeat the cases of that script.
 */
public class PhaseTransferFunction2DTest {
   private static final String DATA_DIR = "/org/micromanager/qpi/testdata/";

   private static float[] readFloats(String name) throws IOException {
      try (InputStream in = PhaseTransferFunction2DTest.class.getResourceAsStream(
            DATA_DIR + name)) {
         if (in == null) {
            return null;
         }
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

   /** Largest absolute difference relative to the largest reference value. */
   private static double relativeMaxError(float[] actual, int actualOffset,
                                          float[] expected, int expectedOffset,
                                          int length) {
      double maxDiff = 0.0;
      double maxRef = 0.0;
      for (int i = 0; i < length; i++) {
         maxDiff = Math.max(maxDiff,
               Math.abs(actual[actualOffset + i] - expected[expectedOffset + i]));
         maxRef = Math.max(maxRef, Math.abs(expected[expectedOffset + i]));
      }
      assertTrue("Reference data is all zero", maxRef > 0.0);
      return maxDiff / maxRef;
   }

   private static void checkCase(String name, PhaseTransferFunction2D.Parameters p,
                                 double regularization, double rolloff)
         throws IOException {
      final int n = p.height * p.width;

      // Optional: the transfer function itself (large files, not in the repository).
      float[] tfRef = readFloats(name + "_tf.raw");
      if (tfRef != null) {
         PhaseTransferFunction2D.TransferFunction tf =
               PhaseTransferFunction2D.computeTransferFunction(p);
         assertEquals(2 * p.nSlices * n * 2, tfRef.length);
         // Errors are taken relative to the largest value in the whole transfer
         // function: the phase transfer function of the in-focus slice is zero
         // up to rounding, so a per-slice relative error is meaningless there.
         float[] absorption = new float[p.nSlices * 2 * n];
         float[] phaseTf = new float[p.nSlices * 2 * n];
         for (int z = 0; z < p.nSlices; z++) {
            System.arraycopy(tf.absorption[z], 0, absorption, z * 2 * n, 2 * n);
            System.arraycopy(tf.phase[z], 0, phaseTf, z * 2 * n, 2 * n);
         }
         double absErr = relativeMaxError(absorption, 0, tfRef, 0, absorption.length);
         double phaseErr = relativeMaxError(phaseTf, 0, tfRef, absorption.length,
               phaseTf.length);
         System.out.println(name + ": absorption TF error " + absErr
               + ", phase TF error " + phaseErr);
         assertTrue(name + " absorption TF: " + absErr, absErr < 1e-3);
         assertTrue(name + " phase TF: " + phaseErr, phaseErr < 1e-3);
      }

      float[] stackRef = readFloats(name + "_stack.raw");
      float[] phaseRef = readFloats(name + "_phase.raw");
      assertNotNull("Missing test data for " + name, stackRef);
      assertNotNull("Missing test data for " + name, phaseRef);
      assertEquals(p.nSlices * n, stackRef.length);
      assertEquals(n, phaseRef.length);
      float[][] stack = new float[p.nSlices][n];
      for (int z = 0; z < p.nSlices; z++) {
         System.arraycopy(stackRef, z * n, stack[z], 0, n);
      }
      float[] phase = PhaseTransferFunction2D.reconstruct(stack, p, regularization, rolloff);
      double err = relativeMaxError(phase, 0, phaseRef, 0, n);
      System.out.println(name + ": reconstruction error " + err);
      assertTrue(name + " reconstruction differs from waveorder: " + err, err < 1e-2);
   }

   @Test
   public void air20x() throws IOException {
      checkCase("air20x", new PhaseTransferFunction2D.Parameters(48, 64, 7,
            0.325, 1.5, 0.532, 1.0, 0.55, 0.4, 0.0, false, 0.0, 0.0), 1e-3, 0.0);
   }

   @Test
   public void oddSizesAtNyquist() throws IOException {
      checkCase("odd_nyquist", new PhaseTransferFunction2D.Parameters(45, 63, 5,
            0.25, 1.5, 0.532, 1.0, 0.55, 0.4, 0.0, false, 0.0, 0.0), 1e-2, 0.0);
   }

   @Test
   public void waterWithOffsetInversionAndApodization() throws IOException {
      checkCase("water_offset_invert_apod", new PhaseTransferFunction2D.Parameters(40, 56, 6,
            0.1, 0.3, 0.45, 1.33, 1.2, 0.9, 1.0, true, 0.0, 0.0), 1e-3, 0.25);
   }

   @Test
   public void tiltedIllumination() throws IOException {
      checkCase("tilt", new PhaseTransferFunction2D.Parameters(48, 48, 7,
            0.325, 1.5, 0.532, 1.0, 0.55, 0.4, 0.0, false, 0.1, 0.5), 1e-3, 0.0);
   }

   @Test
   public void slicesMayArriveInAnyOrder() throws IOException {
      PhaseTransferFunction2D.Parameters p = new PhaseTransferFunction2D.Parameters(48, 64, 7,
            0.325, 1.5, 0.532, 1.0, 0.55, 0.4, 0.0, false, 0.0, 0.0);
      final int n = p.height * p.width;
      float[] stackRef = readFloats("air20x_stack.raw");
      float[] phaseRef = readFloats("air20x_phase.raw");
      assertNotNull(stackRef);
      assertNotNull(phaseRef);
      float[][] filter = PhaseTransferFunction2D.phaseInverseFilterInPlace(
            PhaseTransferFunction2D.computeTransferFunction(p), 1e-3, 0.0);
      PhaseTransferFunction2D.Accumulator acc = new PhaseTransferFunction2D.Accumulator(
            filter, p.height, p.width,
            new org.jtransforms.fft.FloatFFT_2D(p.height, p.width));
      for (int z : new int[] {3, 6, 0, 5, 1, 4, 2}) {
         float[] slice = new float[n];
         System.arraycopy(stackRef, z * n, slice, 0, n);
         assertTrue(!acc.isComplete());
         acc.addSlice(z, slice);
      }
      assertTrue(acc.isComplete());
      double err = relativeMaxError(acc.finish(), 0, phaseRef, 0, n);
      assertTrue("Out-of-order reconstruction differs from waveorder: " + err, err < 1e-2);
   }

   @Test
   public void nyquistSpacingsMatchTheGuide() {
      // Values from the table in waveorder's qpi-from-defocus guide.
      assertEquals(1.61, PhaseTransferFunction2D.axialNyquist(0.532, 0.55, 1.0), 0.005);
      assertEquals(0.28, PhaseTransferFunction2D.transverseNyquist(0.532, 0.4, 0.55), 0.005);
   }
}
