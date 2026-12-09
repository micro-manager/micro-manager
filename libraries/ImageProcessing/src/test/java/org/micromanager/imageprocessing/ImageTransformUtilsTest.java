package org.micromanager.imageprocessing;

import java.awt.geom.AffineTransform;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for the orientation math in {@link ImageTransformUtils}: affine decomposition,
 * the orientation-operator algebra (compose/invert), Image Flipper folding, and the
 * stage-to-canvas placement matrix.
 */
public class ImageTransformUtilsTest {

   // ----------------------------------------------------------------------
   // correctionFromAffine
   // ----------------------------------------------------------------------

   /** The real-world example: A = diag(-0.324, -0.324) => 180 rotation, no mirror. */
   @Test
   public void diagNegativeIs180NoMirror() {
      AffineTransform a = new AffineTransform(
            -0.3239979811076061, -7.330948792043812e-4,   // m00, m10
            6.187140617613031e-4, -0.32369706791816655,    // m01, m11
            0, 0);
      int[] c = ImageTransformUtils.correctionFromAffine(a);
      Assert.assertNotNull(c);
      Assert.assertEquals(180, c[0]);
      Assert.assertEquals(0, c[1]);
   }

   /** Identity-scale affine => no rotation, no mirror. */
   @Test
   public void positiveDiagIsZeroNoMirror() {
      AffineTransform a = new AffineTransform(0.5, 0, 0, 0.5, 0, 0);
      int[] c = ImageTransformUtils.correctionFromAffine(a);
      Assert.assertEquals(0, c[0]);
      Assert.assertEquals(0, c[1]);
   }

   /** A pure horizontal mirror (negative x-scale only) => mirror, no rotation. */
   @Test
   public void negativeXScaleIsMirrorNoRotation() {
      AffineTransform a = new AffineTransform(-0.5, 0, 0, 0.5, 0, 0);
      int[] c = ImageTransformUtils.correctionFromAffine(a);
      // De-mirroring the first column before atan2 must yield rotation 0, not 180.
      Assert.assertEquals(0, c[0]);
      Assert.assertEquals(1, c[1]);
   }

   /** A 90 deg rotation (no mirror): A = [[0,-s],[s,0]] in (m00,m10,m01,m11) order. */
   @Test
   public void rotation90NoMirror() {
      double s = 0.5;
      AffineTransform a = new AffineTransform(0, s, -s, 0, 0, 0);
      int[] c = ImageTransformUtils.correctionFromAffine(a);
      Assert.assertEquals(90, c[0]);
      Assert.assertEquals(0, c[1]);
   }

   @Test
   public void nullAffineReturnsNull() {
      Assert.assertNull(ImageTransformUtils.correctionFromAffine(null));
   }

   // ----------------------------------------------------------------------
   // invertCorrection / composeCorrection
   // ----------------------------------------------------------------------

   /** Composing an operator with its inverse yields the identity, for all 8 operators. */
   @Test
   public void invertThenComposeIsIdentity() {
      int[] rots = {0, 90, 180, 270};
      for (int m = 0; m <= 1; m++) {
         for (int r : rots) {
            int[] inv = ImageTransformUtils.invertCorrection(r, m);
            // result = inv applied after op  => compose(inv, op)
            int[] id = ImageTransformUtils.composeCorrection(inv[0], inv[1], r, m);
            Assert.assertEquals("rot for r=" + r + " m=" + m, 0, id[0]);
            Assert.assertEquals("mirror for r=" + r + " m=" + m, 0, id[1]);
            // and op after inv as well
            int[] id2 = ImageTransformUtils.composeCorrection(r, m, inv[0], inv[1]);
            Assert.assertEquals(0, id2[0]);
            Assert.assertEquals(0, id2[1]);
         }
      }
   }

   @Test
   public void invertKnownValues() {
      Assert.assertArrayEquals(new int[]{270, 0},
            ImageTransformUtils.invertCorrection(90, 0));
      Assert.assertArrayEquals(new int[]{90, 0},
            ImageTransformUtils.invertCorrection(270, 0));
      Assert.assertArrayEquals(new int[]{180, 0},
            ImageTransformUtils.invertCorrection(180, 0));
      // Mirror operators are their own rotation under inversion.
      Assert.assertArrayEquals(new int[]{90, 1},
            ImageTransformUtils.invertCorrection(90, 1));
   }

   @Test
   public void composeNonMirrorAddsRotations() {
      Assert.assertArrayEquals(new int[]{270, 0},
            ImageTransformUtils.composeCorrection(180, 0, 90, 0));
      Assert.assertArrayEquals(new int[]{0, 0},
            ImageTransformUtils.composeCorrection(270, 0, 90, 0));
   }

   // ----------------------------------------------------------------------
   // flipperFromUserData
   // ----------------------------------------------------------------------

   @Test
   public void flipperIdentityIsNull() {
      Assert.assertNull(ImageTransformUtils.flipperFromUserData(0, "Off"));
      Assert.assertNull(ImageTransformUtils.flipperFromUserData(0, null));
   }

   @Test
   public void flipperParsesRotationAndMirror() {
      Assert.assertArrayEquals(new int[]{180, 0},
            ImageTransformUtils.flipperFromUserData(180, "Off"));
      Assert.assertArrayEquals(new int[]{90, 1},
            ImageTransformUtils.flipperFromUserData(90, "On"));
      Assert.assertArrayEquals(new int[]{0, 1},
            ImageTransformUtils.flipperFromUserData(0, "On"));
   }

   /**
    * Folding rule: when the Image Flipper already applied operator O in-acquisition,
    * pixelOp = O after flipper^-1 must collapse to identity (no double correction).
    */
   @Test
   public void flipperFoldingCollapsesToIdentity() {
      int[] o = {180, 0};                       // affine says rotate 180
      int[] flip = {180, 0};                    // flipper already rotated 180
      int[] flipInv = ImageTransformUtils.invertCorrection(flip[0], flip[1]);
      int[] pixelOp = ImageTransformUtils.composeCorrection(
            o[0], o[1], flipInv[0], flipInv[1]);
      Assert.assertEquals(0, pixelOp[0]);
      Assert.assertEquals(0, pixelOp[1]);
   }

   // ----------------------------------------------------------------------
   // stageToCanvasMatrix
   // ----------------------------------------------------------------------

   /** For the example affine + its derived 180 operator, M is a positive diagonal. */
   @Test
   public void stageToCanvasIsPositiveDiagonalForExample() {
      AffineTransform a = new AffineTransform(
            -0.3239979811076061, -7.330948792043812e-4,
            6.187140617613031e-4, -0.32369706791816655,
            0, 0);
      int[] c = ImageTransformUtils.correctionFromAffine(a);
      double[] m = ImageTransformUtils.stageToCanvasMatrix(a, c[0], c[1] != 0);
      Assert.assertNotNull(m);
      // Diagonal positive (~ +1/0.324 = +3.086), off-diagonal ~ 0.
      Assert.assertTrue("m00>0", m[0] > 0);
      Assert.assertTrue("m11>0", m[3] > 0);
      Assert.assertEquals(3.086, m[0], 0.01);
      Assert.assertEquals(3.086, m[3], 0.01);
      Assert.assertEquals(0.0, m[1], 0.02);
      Assert.assertEquals(0.0, m[2], 0.02);
   }

   /**
    * Canonical convention check: the tile with the lowest stage (X,Y) must map to the
    * top-left of the canvas (smallest canvas X and Y) after applying M.
    */
   @Test
   public void lowestStageMapsToTopLeft() {
      AffineTransform a = new AffineTransform(
            -0.3239979811076061, -7.330948792043812e-4,
            6.187140617613031e-4, -0.32369706791816655,
            0, 0);
      int[] c = ImageTransformUtils.correctionFromAffine(a);
      double[] m = ImageTransformUtils.stageToCanvasMatrix(a, c[0], c[1] != 0);

      // Two tiles from the real dataset: (r0c0) high X,Y vs (r3c3) low X,Y.
      double[] hi = applyM(m, 844.11, 847.95);
      double[] lo = applyM(m, -844.71, -846.35);
      // The lowest-stage tile (lo) must be at smaller canvas X and Y (top-left).
      Assert.assertTrue("canvas X: low-stage left of high-stage", lo[0] < hi[0]);
      Assert.assertTrue("canvas Y: low-stage above high-stage", lo[1] < hi[1]);
   }

   @Test
   public void singularAffineReturnsNull() {
      AffineTransform a = new AffineTransform(0, 0, 0, 0, 0, 0);
      Assert.assertNull(ImageTransformUtils.stageToCanvasMatrix(a, 0, false));
      Assert.assertNull(ImageTransformUtils.stageToCanvasMatrix(null, 0, false));
   }

   // ----------------------------------------------------------------------
   // orientationAffine
   // ----------------------------------------------------------------------

   /** For all 8 operators the matrix must move a pixel exactly as transformPixels does. */
   @Test
   public void orientationAffineMatchesTransformPixels() {
      final int w = 5;
      final int h = 3;
      final int srcX = 1;
      final int srcY = 0;
      for (int mirror = 0; mirror <= 1; mirror++) {
         for (int rot = 0; rot < 360; rot += 90) {
            byte[] src = new byte[w * h];
            src[srcY * w + srcX] = 1;
            Object[] res = ImageTransformUtils.transformPixels(src, w, h, 1, mirror != 0, rot);
            byte[] dst = (byte[]) res[0];
            final int newW = (Integer) res[1];
            final int newH = (Integer) res[2];
            int idx = -1;
            for (int i = 0; i < dst.length; i++) {
               if (dst[i] == 1) {
                  idx = i;
               }
            }
            Assert.assertTrue(idx >= 0);
            double[] p = {srcX - (w - 1) / 2.0, srcY - (h - 1) / 2.0};
            ImageTransformUtils.orientationAffine(rot, mirror != 0)
                  .deltaTransform(p, 0, p, 0, 1);
            String msg = "rot=" + rot + " mirror=" + mirror;
            Assert.assertEquals(msg, idx % newW, p[0] + (newW - 1) / 2.0, 1e-9);
            Assert.assertEquals(msg, idx / newW, p[1] + (newH - 1) / 2.0, 1e-9);
         }
      }
   }

   /** A * O^-1 must be a positive diagonal for all 8 camera orientations. */
   @Test
   public void orientedAffineIsPositiveDiagonal() {
      double s = 0.5;
      for (int mirror = 0; mirror <= 1; mirror++) {
         for (int rot = 0; rot < 360; rot += 90) {
            AffineTransform a = ImageTransformUtils.orientationAffine(rot, mirror != 0);
            a.preConcatenate(AffineTransform.getScaleInstance(s, s));
            int[] o = ImageTransformUtils.correctionFromAffine(a);
            int[] inv = ImageTransformUtils.invertCorrection(o[0], o[1]);
            a.concatenate(ImageTransformUtils.orientationAffine(inv[0], inv[1] != 0));
            String msg = "rot=" + rot + " mirror=" + mirror;
            Assert.assertEquals(msg, s, a.getScaleX(), 1e-9);
            Assert.assertEquals(msg, s, a.getScaleY(), 1e-9);
            Assert.assertEquals(msg, 0, a.getShearX(), 1e-9);
            Assert.assertEquals(msg, 0, a.getShearY(), 1e-9);
         }
      }
   }

   /** The transpose affine (stage X = pixel y, stage Y = pixel x) is mirror + 270. */
   @Test
   public void transposeIsMirror270() {
      AffineTransform a = new AffineTransform(0, 1, 1, 0, 0, 0);
      int[] c = ImageTransformUtils.correctionFromAffine(a);
      Assert.assertEquals(270, c[0]);
      Assert.assertEquals(1, c[1]);
   }

   private static byte[] ramp(int n) {
      byte[] pix = new byte[n];
      for (int i = 0; i < n; i++) {
         pix[i] = (byte) (i + 1);
      }
      return pix;
   }

   /**
    * For every camera orientation and every Image Flipper setting: flipping and then applying
    * the resolved pixel operator must give the image the camera orientation alone calls for.
    */
   @Test
   public void resolveOrientationUndoesTheFlipper() {
      final int w = 5;
      final int h = 3;
      for (int camMirror = 0; camMirror <= 1; camMirror++) {
         for (int camRot = 0; camRot < 360; camRot += 90) {
            AffineTransform raw = ImageTransformUtils.orientationAffine(camRot, camMirror != 0);
            raw.preConcatenate(AffineTransform.getScaleInstance(0.65, 0.65));
            Object[] expected = ImageTransformUtils.transformPixels(
                  ramp(w * h), w, h, 1, camMirror != 0, camRot);
            for (int flipMirror = 0; flipMirror <= 1; flipMirror++) {
               for (int flipRot = 0; flipRot < 360; flipRot += 90) {
                  int[] r = ImageTransformUtils.resolveOrientation(
                        raw, flipRot, flipMirror != 0);
                  Object[] flipped = ImageTransformUtils.transformPixels(
                        ramp(w * h), w, h, 1, flipMirror != 0, flipRot);
                  Object[] shown = ImageTransformUtils.transformPixels(flipped[0],
                        (Integer) flipped[1], (Integer) flipped[2], 1, r[1] != 0, r[0]);
                  String msg = "camera rot=" + camRot + " mirror=" + camMirror
                        + ", flipper rot=" + flipRot + " mirror=" + flipMirror;
                  Assert.assertEquals(msg, camRot, r[2]);
                  Assert.assertEquals(msg, camMirror, r[3]);
                  Assert.assertEquals(msg, expected[1], shown[1]);
                  Assert.assertEquals(msg, expected[2], shown[2]);
                  Assert.assertArrayEquals(msg, (byte[]) expected[0], (byte[]) shown[0]);
               }
            }
         }
      }
   }

   /** Without an affine the pixels are left alone and the canvas follows the flipper. */
   @Test
   public void resolveOrientationWithoutAffineFollowsTheFlipper() {
      Assert.assertArrayEquals(new int[] {0, 0, 0, 0},
            ImageTransformUtils.resolveOrientation(null, 0, false));
      Assert.assertArrayEquals(new int[] {0, 0, 90, 1},
            ImageTransformUtils.resolveOrientation(null, 90, true));
      Assert.assertArrayEquals(new int[] {0, 0, 270, 0},
            ImageTransformUtils.resolveOrientation(null, -90, false));
   }

   /** A flipper that already matches the camera orientation leaves nothing to do. */
   @Test
   public void resolveOrientationIsIdentityWhenFlipperMatchesCamera() {
      AffineTransform transposed = new AffineTransform(0.0, 0.65, 0.65, 0.0, 0.0, 0.0);
      int[] alone = ImageTransformUtils.resolveOrientation(transposed, 0, false);
      int[] matched = ImageTransformUtils.resolveOrientation(
            transposed, alone[2], alone[3] != 0);
      Assert.assertArrayEquals(new int[] {0, 0, alone[2], alone[3]}, matched);
   }

   private static double[] applyM(double[] m, double x, double y) {
      return new double[]{m[0] * x + m[1] * y, m[2] * x + m[3] * y};
   }
}
