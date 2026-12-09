package org.micromanager.exporttiles;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.awt.Point;
import java.awt.geom.Point2D;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import mmcorej.TaggedImage;
import mmcorej.org.json.JSONObject;
import org.junit.Test;
import org.micromanager.tileddataprovider.TiledDataProviderAPI;

/**
 * Aligns tiles cut from one synthetic image and checks that the recovered origins match where
 * the tiles were cut, including when alignment runs on downsampled tiles whose size and
 * overlap do not divide evenly by the downsampling factor.
 */
public class TileAlignerTest {

   private static final int TILE = 256;
   private static final int OVERLAP = 51;
   private static final int STEP = TILE - OVERLAP;
   private static final int GRID = 3;

   /** Smoothed noise: enough texture to correlate on, smooth enough to survive downsampling. */
   private static float[] scene(int size) {
      Random random = new Random(42);
      float[] noise = new float[size * size];
      for (int i = 0; i < noise.length; i++) {
         noise[i] = random.nextFloat();
      }
      float[] smooth = new float[size * size];
      int radius = 4;
      for (int y = 0; y < size; y++) {
         for (int x = 0; x < size; x++) {
            float sum = 0;
            int count = 0;
            for (int dy = -radius; dy <= radius; dy++) {
               for (int dx = -radius; dx <= radius; dx++) {
                  int yy = y + dy;
                  int xx = x + dx;
                  if (yy >= 0 && yy < size && xx >= 0 && xx < size) {
                     sum += noise[yy * size + xx];
                     count++;
                  }
               }
            }
            smooth[y * size + x] = sum / count;
         }
      }
      return smooth;
   }

   /** Cuts tile (col, row) from the scene and block-averages it down to the given level. */
   private static short[] tile(float[] scene, int sceneSize, int col, int row, int level) {
      int scale = 1 << level;
      int size = TILE / scale;
      short[] pix = new short[size * size];
      for (int y = 0; y < size; y++) {
         for (int x = 0; x < size; x++) {
            float sum = 0;
            for (int dy = 0; dy < scale; dy++) {
               for (int dx = 0; dx < scale; dx++) {
                  int sy = row * STEP + y * scale + dy;
                  int sx = col * STEP + x * scale + dx;
                  sum += scene[sy * sceneSize + sx];
               }
            }
            pix[y * size + x] = (short) Math.round(20000f * sum / (scale * scale));
         }
      }
      return pix;
   }

   private static TiledDataProviderAPI storage(final int numLevels) {
      final int sceneSize = (GRID - 1) * STEP + TILE;
      final float[] scene = scene(sceneSize);
      final Set<HashMap<String, Object>> axesSet = new HashSet<>();
      for (int row = 0; row < GRID; row++) {
         for (int col = 0; col < GRID; col++) {
            HashMap<String, Object> axes = new HashMap<>();
            axes.put(TiledDataProviderAPI.ROW_AXIS, row);
            axes.put(TiledDataProviderAPI.COL_AXIS, col);
            axesSet.add(axes);
         }
      }
      return (TiledDataProviderAPI) Proxy.newProxyInstance(
            TiledDataProviderAPI.class.getClassLoader(),
            new Class<?>[] {TiledDataProviderAPI.class},
            (proxy, method, args) -> {
               String name = method.getName();
               if ("getAxesSet".equals(name)) {
                  return axesSet;
               }
               if ("getNumResLevels".equals(name)) {
                  return numLevels;
               }
               if ("getImage".equals(name)) {
                  @SuppressWarnings("unchecked")
                  HashMap<String, Object> axes = (HashMap<String, Object>) args[0];
                  int level = args.length > 1 ? (Integer) args[1] : 0;
                  JSONObject tags = new JSONObject();
                  tags.put("Width", TILE);
                  tags.put("Height", TILE);
                  return new TaggedImage(tile(scene, sceneSize,
                        ((Number) axes.get(TiledDataProviderAPI.COL_AXIS)).intValue(),
                        ((Number) axes.get(TiledDataProviderAPI.ROW_AXIS)).intValue(),
                        level), tags);
               }
               throw new UnsupportedOperationException(name);
            });
   }

   private static void assertOriginsOnGrid(int numLevels, double tolerancePx) throws Exception {
      JSONObject summary = new JSONObject();
      summary.put("Width", TILE);
      summary.put("Height", TILE);
      summary.put("GridPixelOverlapX", OVERLAP);
      summary.put("GridPixelOverlapY", OVERLAP);
      TileAligner aligner = new TileAligner(storage(numLevels), new HashMap<String, Object>(),
            Collections.<String>singletonList(null), summary);
      Map<Point, Point2D.Float> origins = aligner.computeAlignedOrigins(0);
      assertNotNull(aligner.getLastAlignmentStats(), origins);
      assertEquals(GRID * GRID, origins.size());
      for (Map.Entry<Point, Point2D.Float> e : origins.entrySet()) {
         String where = "tile " + e.getKey() + " (" + aligner.getLastAlignmentStats() + ")";
         assertEquals(where, e.getKey().x * STEP, e.getValue().x, tolerancePx);
         assertEquals(where, e.getKey().y * STEP, e.getValue().y, tolerancePx);
      }
   }

   @Test
   public void fullResolutionAlignmentRecoversTheGrid() throws Exception {
      assertOriginsOnGrid(1, 0.5);
   }

   @Test
   public void downsampledAlignmentRecoversTheGrid() throws Exception {
      // At 4x, (256 - 51) / 4 and 256 / 4 - 51 / 4 round differently (51 vs 52).
      assertOriginsOnGrid(3, 2.0);
   }
}
