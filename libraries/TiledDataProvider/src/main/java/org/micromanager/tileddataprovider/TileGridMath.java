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
}
