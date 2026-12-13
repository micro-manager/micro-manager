package org.micromanager.tileddataprovider;

/**
 * Pixel arithmetic for a tile grid viewed at a level of a power-of-two resolution pyramid.
 */
final class TileGridMath {

   private TileGridMath() {
   }

   /**
    * Returns where a tile starts, in pixels of the given pyramid level.
    *
    * <p>The start is the tile's exact full-resolution position scaled down, so the rounding
    * error stays below one level pixel however far the tile is from the origin.
    *
    * @param index tile column or row index; may be negative
    * @param stride0 distance between adjacent tile origins in full-resolution pixels
    * @param level pyramid level; 0 is full resolution, each level halves the size
    * @return start position of the tile in level pixels
    */
   static int levelStart(int index, int stride0, int level) {
      return (int) Math.floorDiv((long) index * stride0, 1L << level);
   }

   /**
    * Returns whether {@link #blitTile} would paint at least one pixel of the given tile, so
    * callers can skip reading tiles that lie outside the display image.
    *
    * @param dstW display image width
    * @param dstH display image height
    * @param xOffset level-pixel x of the display image's left edge
    * @param yOffset level-pixel y of the display image's top edge
    * @param col tile column index
    * @param row tile row index
    * @param strideX0 full-resolution distance between tile columns
    * @param strideY0 full-resolution distance between tile rows
    * @param level pyramid level; 0 is full resolution
    * @return true when the tile's span overlaps the display image
    */
   static boolean tileIntersects(int dstW, int dstH, int xOffset, int yOffset,
                                 int col, int row, int strideX0, int strideY0, int level) {
      // long: the display offset and a far tile's start can sum past the int range
      long destX0 = (long) levelStart(col, strideX0, level) - xOffset;
      long destY0 = (long) levelStart(row, strideY0, level) - yOffset;
      long destX1 = (long) levelStart(col + 1, strideX0, level) - xOffset;
      long destY1 = (long) levelStart(row + 1, strideY0, level) - yOffset;
      return Math.max(0, destX0) < Math.min(dstW, destX1)
            && Math.max(0, destY0) < Math.min(dstH, destY1);
   }

   /**
    * Copies the seamless part of one stored tile into a display image at a pyramid level.
    *
    * <p>The tile fills exactly the span from its own start to the next tile's start, so
    * neighbours never leave a gap; where the stored tile is too small, its edge is repeated.
    *
    * @param dst display image pixels, byte[] or short[]
    * @param dstW display image width
    * @param dstH display image height
    * @param xOffset level-pixel x of the display image's left edge
    * @param yOffset level-pixel y of the display image's top edge
    * @param src stored tile pixels at this level, same type as dst
    * @param srcW stored tile width at this level
    * @param srcH stored tile height at this level
    * @param col tile column index
    * @param row tile row index
    * @param strideX0 full-resolution distance between tile columns
    * @param strideY0 full-resolution distance between tile rows
    * @param overlapX full-resolution horizontal overlap between neighbouring tiles
    * @param overlapY full-resolution vertical overlap between neighbouring tiles
    * @param level pyramid level; 0 is full resolution
    * @param isByte true for byte[] pixels, false for short[]
    */
   static void blitTile(Object dst, int dstW, int dstH, int xOffset, int yOffset,
                        Object src, int srcW, int srcH, int col, int row,
                        int strideX0, int strideY0, int overlapX, int overlapY,
                        int level, boolean isByte) {
      if (srcW <= 0 || srcH <= 0) {
         return;
      }
      final int startX = levelStart(col, strideX0, level);
      final int startY = levelStart(row, strideY0, level);
      final int spanW = levelStart(col + 1, strideX0, level) - startX;
      final int spanH = levelStart(row + 1, strideY0, level) - startY;
      final int srcX0 = sourceStart(overlapX, level, spanW, srcW);
      final int srcY0 = sourceStart(overlapY, level, spanH, srcH);
      final int destX0 = startX - xOffset;
      final int destY0 = startY - yOffset;
      final int xEnd = Math.min(dstW, destX0 + spanW);
      final int yEnd = Math.min(dstH, destY0 + spanH);
      for (int y = Math.max(0, destY0); y < yEnd; y++) {
         int srcRow = Math.min(srcH - 1, srcY0 + (y - destY0)) * srcW;
         int dstRow = y * dstW;
         for (int x = Math.max(0, destX0); x < xEnd; x++) {
            int srcIdx = srcRow + Math.min(srcW - 1, srcX0 + (x - destX0));
            if (isByte) {
               ((byte[]) dst)[dstRow + x] = ((byte[]) src)[srcIdx];
            } else {
               ((short[]) dst)[dstRow + x] = ((short[]) src)[srcIdx];
            }
         }
      }
   }

   /**
    * Returns the first source pixel to show: half the overlap in, moved back when the stored
    * tile is too short to fill the span from there.
    */
   private static int sourceStart(int overlap0, int level, int span, int srcSize) {
      int start = (overlap0 / 2) >> level;
      return Math.max(0, Math.min(start, srcSize - span));
   }
}
