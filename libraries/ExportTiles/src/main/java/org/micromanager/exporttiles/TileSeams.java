package org.micromanager.exporttiles;

/**
 * Decides which tile supplies each canvas pixel where equally sized tiles overlap and are not
 * blended: of the tiles that cover the pixel, the one whose centre is nearest. This puts a
 * straight seam halfway through each overlap, and the outcome does not depend on the order in
 * which tiles are drawn.
 */
public final class TileSeams {

   private final int[] originX_;
   private final int[] originY_;
   private final int tileW_;
   private final int tileH_;
   private final int[][] neighbours_;

   /**
    * @param originX canvas X of the left edge of each tile
    * @param originY canvas Y of the top edge of each tile
    * @param tileW   width of every tile
    * @param tileH   height of every tile
    */
   public TileSeams(int[] originX, int[] originY, int tileW, int tileH) {
      originX_ = originX.clone();
      originY_ = originY.clone();
      tileW_ = tileW;
      tileH_ = tileH;
      int n = originX_.length;
      neighbours_ = new int[n][];
      int[] found = new int[n];
      for (int i = 0; i < n; i++) {
         int count = 0;
         for (int j = 0; j < n; j++) {
            if (j != i && Math.abs((long) originX_[i] - originX_[j]) < tileW_
                  && Math.abs((long) originY_[i] - originY_[j]) < tileH_) {
               found[count++] = j;
            }
         }
         neighbours_[i] = java.util.Arrays.copyOf(found, count);
      }
   }

   /**
    * Whether the tile supplies canvas pixel (px, py). The pixel must lie inside the tile.
    * Where two tile centres are equally near, the tile with the lower index supplies it.
    *
    * @param tile index of the tile in the arrays passed to the constructor
    */
   public boolean owns(int tile, int px, int py) {
      int[] others = neighbours_[tile];
      if (others.length == 0) {
         return true;
      }
      long distance = centreDistance(px - originX_[tile], py - originY_[tile]);
      for (int other : others) {
         int tx = px - originX_[other];
         int ty = py - originY_[other];
         if (tx < 0 || ty < 0 || tx >= tileW_ || ty >= tileH_) {
            continue;
         }
         long otherDistance = centreDistance(tx, ty);
         if (otherDistance < distance || (otherDistance == distance && other < tile)) {
            return false;
         }
      }
      return true;
   }

   /** Squared distance from the tile centre, in half pixels. */
   private long centreDistance(int tx, int ty) {
      long dx = 2L * tx - (tileW_ - 1);
      long dy = 2L * ty - (tileH_ - 1);
      return dx * dx + dy * dy;
   }
}
