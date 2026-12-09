package org.micromanager.tileddataprovider;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Tests that tile positions in a resolution pyramid do not drift away from the full-resolution
 * grid as the tile index grows.
 */
public class TileGridMathTest {

   private static final int STRIDE = 1843;

   @Test
   public void levelZeroIsExact() {
      assertEquals(0, TileGridMath.levelStart(0, STRIDE, 0));
      assertEquals(300 * STRIDE, TileGridMath.levelStart(300, STRIDE, 0));
      assertEquals(-7 * STRIDE, TileGridMath.levelStart(-7, STRIDE, 0));
   }

   @Test
   public void errorStaysBelowOneLevelPixel() {
      for (int level = 0; level <= 6; level++) {
         long scale = 1L << level;
         for (int index = -1000; index <= 1000; index++) {
            long exact = (long) index * STRIDE;
            long drawn = TileGridMath.levelStart(index, STRIDE, level) * scale;
            assertTrue("level " + level + " index " + index,
                  drawn <= exact && exact - drawn < scale);
         }
      }
   }

   @Test
   public void tileWidthsDifferByAtMostOnePixel() {
      for (int level = 0; level <= 6; level++) {
         int floorWidth = STRIDE >> level;
         for (int index = -1000; index < 1000; index++) {
            int width = TileGridMath.levelStart(index + 1, STRIDE, level)
                  - TileGridMath.levelStart(index, STRIDE, level);
            assertTrue("level " + level + " index " + index,
                  width == floorWidth || width == floorWidth + 1);
         }
      }
   }

   @Test
   public void farTileDoesNotDrift() {
      // col * (stride >> level) would give 300 * 115 = 34500 here.
      assertEquals(34556, TileGridMath.levelStart(300, STRIDE, 4));
   }
}
