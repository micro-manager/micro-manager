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

   /** A level-N tile whose every pixel holds the given value. */
   private static short[] filledTile(int size, int value) {
      short[] pix = new short[size * size];
      java.util.Arrays.fill(pix, (short) value);
      return pix;
   }

   /** Paints a row of tiles (values 1, 2, 3, ...) and returns the middle display row. */
   private static short[] paintRow(int tile0, int overlap0, int level, int nTiles) {
      int stride0 = tile0 - overlap0;
      int tileL = tile0 >> level;
      int width = TileGridMath.levelStart(nTiles, stride0, level);
      int height = TileGridMath.levelStart(1, stride0, level);
      short[] out = new short[width * height];
      for (int col = 0; col < nTiles; col++) {
         TileGridMath.blitTile(out, width, height, 0, 0, filledTile(tileL, col + 1),
               tileL, tileL, col, 0, stride0, stride0, overlap0, overlap0, level, false);
      }
      return java.util.Arrays.copyOfRange(out, (height / 2) * width, (height / 2 + 1) * width);
   }

   @Test
   public void tilesLeaveNoGapsWithOverlap() {
      for (int level = 0; level <= 4; level++) {
         short[] row = paintRow(2048, 205, level, 9);
         for (int x = 0; x < row.length; x++) {
            int expected = 1;
            while (TileGridMath.levelStart(expected, STRIDE, level) <= x) {
               expected++;
            }
            assertEquals("level " + level + " x " + x, expected, row[x]);
         }
      }
   }

   @Test
   public void tilesLeaveNoGapsWithoutOverlapAndOddSize() {
      // Tile 2047 at level 1 is 1023 wide, but every other tile must fill 1024 pixels.
      for (int level = 0; level <= 4; level++) {
         short[] row = paintRow(2047, 0, level, 9);
         for (int x = 0; x < row.length; x++) {
            assertTrue("gap at level " + level + " x " + x, row[x] != 0);
         }
      }
   }

   @Test
   public void blitShowsTheCentreOfTheOverlap() {
      // 16-wide tile with overlap 4: the seam sits 2 pixels into the stored tile.
      short[] tile = new short[16 * 16];
      for (int i = 0; i < tile.length; i++) {
         tile[i] = (short) (i % 16);
      }
      short[] out = new short[12 * 12];
      TileGridMath.blitTile(out, 12, 12, 0, 0, tile, 16, 16, 0, 0, 12, 12, 4, 4, 0, false);
      assertEquals(2, out[0]);
      assertEquals(13, out[11]);
   }

   @Test
   public void blitClipsToTheDisplayWindow() {
      short[] out = new short[8 * 8];
      // Tile (1, 1) starts at 12; a window at offset 10 sees it from display pixel 2 on.
      TileGridMath.blitTile(out, 8, 8, 10, 10, filledTile(16, 7), 16, 16, 1, 1,
            12, 12, 4, 4, 0, false);
      assertEquals(0, out[0]);
      assertEquals(0, out[2 * 8 + 1]);
      assertEquals(7, out[2 * 8 + 2]);
      assertEquals(7, out[7 * 8 + 7]);
   }

   @Test
   public void intersectsExactlyWhenBlitPaints() {
      int size = 40;
      for (int level = 0; level <= 2; level++) {
         int tileL = 16 >> level;
         for (int offset = -30; offset <= 30; offset += 3) {
            for (int col = -4; col <= 6; col++) {
               for (int row = -4; row <= 6; row++) {
                  short[] out = new short[size * size];
                  TileGridMath.blitTile(out, size, size, offset, -offset,
                        filledTile(tileL, 7), tileL, tileL, col, row, 12, 12, 4, 4,
                        level, false);
                  boolean painted = false;
                  for (short v : out) {
                     painted |= v != 0;
                  }
                  assertEquals("level " + level + " offset " + offset + " col " + col
                        + " row " + row, painted,
                        TileGridMath.tileIntersects(size, size, offset, -offset, col, row,
                              12, 12, level));
               }
            }
         }
      }
   }

   @Test
   public void farTileDoesNotDrift() {
      // col * (stride >> level) would give 300 * 115 = 34500 here.
      assertEquals(34556, TileGridMath.levelStart(300, STRIDE, 4));
   }
}
