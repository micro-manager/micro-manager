package org.micromanager.exporttiles;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Tests that nominal tile origins in a downsampled export follow the full-resolution grid.
 */
public class TileBlenderTest {

   private static final int STEP = 2048 - 205;

   @Test
   public void fullResolutionOriginIsExact() {
      assertEquals(300 * STEP, TileBlender.nominalOrigin(300, STEP, 1));
      assertEquals(-7 * STEP, TileBlender.nominalOrigin(-7, STEP, 1));
   }

   @Test
   public void downsampledOriginDoesNotDrift() {
      // (2048 / 4) - (205 / 4) = 461 per tile would put tile 300 at 138300.
      assertEquals(138225, TileBlender.nominalOrigin(300, STEP, 4));
   }

   @Test
   public void errorStaysBelowOneOutputPixel() {
      for (int scale = 1; scale <= 64; scale *= 2) {
         for (int index = -500; index <= 500; index++) {
            long exact = (long) index * STEP;
            long drawn = (long) TileBlender.nominalOrigin(index, STEP, scale) * scale;
            assertTrue("scale " + scale + " index " + index,
                  drawn <= exact && exact - drawn < scale);
         }
      }
   }
}
