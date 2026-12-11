package org.micromanager.exporttiles;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Tests that unblended overlaps are split halfway and that every pixel has exactly one owner.
 */
public class TileSeamsTest {

   @Test
   public void seamRunsHalfwayThroughTheOverlap() {
      // Tiles cover x 0-63 and 48-111, so the overlap 48-63 is split between 55 and 56.
      TileSeams seams = new TileSeams(new int[] {0, 48}, new int[] {0, 0}, 64, 64);
      for (int y = 0; y < 64; y++) {
         assertTrue(seams.owns(0, 55, y));
         assertFalse(seams.owns(1, 55, y));
         assertFalse(seams.owns(0, 56, y));
         assertTrue(seams.owns(1, 56, y));
      }
      assertTrue(seams.owns(0, 10, 10));
      assertTrue(seams.owns(1, 100, 10));
   }

   @Test
   public void everyCoveredPixelHasOneOwnerWhateverTheTileOrder() {
      int[] originX = {0, 50, 3, 47, 97};
      int[] originY = {0, 4, 45, 52, 1};
      int[] reversedX = {97, 47, 3, 50, 0};
      int[] reversedY = {1, 52, 45, 4, 0};
      int n = originX.length;
      TileSeams seams = new TileSeams(originX, originY, 64, 64);
      TileSeams reversed = new TileSeams(reversedX, reversedY, 64, 64);
      for (int y = 0; y < 120; y++) {
         for (int x = 0; x < 165; x++) {
            // The covering tile with the nearest centre, or -1 if two are equally near.
            int nearest = -1;
            double nearestDistance = Double.MAX_VALUE;
            boolean covered = false;
            int owners = 0;
            int reversedOwners = 0;
            for (int i = 0; i < n; i++) {
               if (x < originX[i] || x >= originX[i] + 64
                     || y < originY[i] || y >= originY[i] + 64) {
                  continue;
               }
               covered = true;
               double distance = Math.hypot(x - (originX[i] + 31.5), y - (originY[i] + 31.5));
               if (distance == nearestDistance) {
                  nearest = -1;
               } else if (distance < nearestDistance) {
                  nearestDistance = distance;
                  nearest = i;
               }
               owners += seams.owns(i, x, y) ? 1 : 0;
               reversedOwners += reversed.owns(n - 1 - i, x, y) ? 1 : 0;
            }
            String where = "pixel " + x + "," + y;
            assertEquals(where, covered ? 1 : 0, owners);
            assertEquals(where, covered ? 1 : 0, reversedOwners);
            if (nearest >= 0) {
               assertTrue(where, seams.owns(nearest, x, y));
               assertTrue(where, reversed.owns(n - 1 - nearest, x, y));
            }
         }
      }
   }
}
