package org.micromanager.tileddataprovider;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import mmcorej.TaggedImage;
import mmcorej.org.json.JSONObject;
import org.junit.Test;

/**
 * Tests that the indexed compositor paints exactly what painting every stored tile would, and
 * that it only decodes the tiles in view.
 */
public class TileMosaicTest {

   private static final int TILE = 16;
   private static final int OVERLAP = 4;
   private static final int STRIDE = TILE - OVERLAP;

   /** In-memory tiles; every tile is filled with a value unique to it. */
   private static final class FakeSource implements TileMosaic.TileSource {
      final List<HashMap<String, Object>> stored = new ArrayList<>();
      int reads = 0;

      static short valueOf(HashMap<String, Object> axes) {
         int row = (Integer) axes.get(TiledDataProviderAPI.ROW_AXIS);
         int col = (Integer) axes.get(TiledDataProviderAPI.COL_AXIS);
         int z = axes.containsKey("z") ? (Integer) axes.get("z") : 0;
         return (short) (1 + (row + 50) * 100 + (col + 50) + 10000 * z
               + ("B".equals(axes.get("channel")) ? 20000 : 0));
      }

      @Override
      public Object readPixels(HashMap<String, Object> axes, int resolutionLevel) {
         if (!stored.contains(axes)) {
            return null;
         }
         reads++;
         int size = TILE >> resolutionLevel;
         short[] pix = new short[size * size];
         Arrays.fill(pix, valueOf(axes));
         return pix;
      }

      @Override
      public JSONObject readMetadata(HashMap<String, Object> axes) {
         try {
            return new JSONObject().put("value", (int) valueOf(axes));
         } catch (Exception e) {
            throw new RuntimeException(e);
         }
      }

      @Override
      public int[] tileSize(HashMap<String, Object> axes, int resolutionLevel) {
         return null;
      }
   }

   private static HashMap<String, Object> axes(String channel, Integer z, int row, int col) {
      HashMap<String, Object> a = new HashMap<>();
      a.put("channel", channel);
      if (z != null) {
         a.put("z", z);
      }
      a.put(TiledDataProviderAPI.ROW_AXIS, row);
      a.put(TiledDataProviderAPI.COL_AXIS, col);
      return a;
   }

   /** Paints every stored tile that matches the request, without any index. */
   private static short[] bruteForce(FakeSource source, HashMap<String, Object> request,
                                     int level, int x, int y, int w, int h) {
      short[] out = new short[w * h];
      for (HashMap<String, Object> a : source.stored) {
         boolean matches = true;
         for (String key : request.keySet()) {
            matches &= request.get(key).equals(a.get(key));
         }
         if (!matches) {
            continue;
         }
         int size = TILE >> level;
         short[] pix = new short[size * size];
         Arrays.fill(pix, FakeSource.valueOf(a));
         TileGridMath.blitTile(out, w, h, x, y, pix, size, size,
               (Integer) a.get(TiledDataProviderAPI.COL_AXIS),
               (Integer) a.get(TiledDataProviderAPI.ROW_AXIS),
               STRIDE, STRIDE, OVERLAP, OVERLAP, level, false);
      }
      return out;
   }

   private static short[] composite(TileMosaic mosaic, HashMap<String, Object> request,
                                    int level, int x, int y, int w, int h) {
      TaggedImage img = mosaic.composite(request, level, x, y, w, h,
            TILE, TILE, OVERLAP, OVERLAP, false);
      return (short[]) img.pix;
   }

   private static void fill(FakeSource source, TileMosaic mosaic, Random rnd) {
      for (String channel : new String[] {"A", "B"}) {
         for (int z = 0; z < 2; z++) {
            for (int row = -6; row <= 9; row++) {
               for (int col = -6; col <= 9; col++) {
                  if (rnd.nextInt(4) == 0) {
                     continue;
                  }
                  HashMap<String, Object> a = axes(channel, z, row, col);
                  source.stored.add(a);
                  mosaic.add(a);
               }
            }
         }
      }
   }

   @Test
   public void matchesPaintingEveryTile() {
      FakeSource source = new FakeSource();
      TileMosaic mosaic = new TileMosaic(source);
      Random rnd = new Random(7);
      fill(source, mosaic, rnd);
      for (int i = 0; i < 400; i++) {
         int level = rnd.nextInt(3);
         int w = 1 + rnd.nextInt(i % 5 == 0 ? 300 : 40);
         int h = 1 + rnd.nextInt(i % 5 == 0 ? 300 : 40);
         int x = rnd.nextInt(260) - 110;
         int y = rnd.nextInt(260) - 110;
         HashMap<String, Object> request = new HashMap<>();
         request.put("channel", rnd.nextBoolean() ? "A" : "B");
         request.put("z", rnd.nextInt(2));
         assertArrayEquals("case " + i, bruteForce(source, request, level, x, y, w, h),
               composite(mosaic, request, level, x, y, w, h));
      }
   }

   @Test
   public void partialAxesMatchTilesWithMoreAxes() {
      FakeSource source = new FakeSource();
      TileMosaic mosaic = new TileMosaic(source);
      for (int col = 0; col < 3; col++) {
         HashMap<String, Object> a = axes("A", 0, 0, col);
         source.stored.add(a);
         mosaic.add(a);
      }
      HashMap<String, Object> request = new HashMap<>();
      request.put("channel", "A");
      assertArrayEquals(bruteForce(source, request, 0, 0, 0, 36, 12),
            composite(mosaic, request, 0, 0, 0, 36, 12));
      assertTrue(composite(mosaic, request, 0, 0, 0, 36, 12)[0] != 0);
   }

   @Test
   public void decodesOnlyTilesInViewAndCachesThem() {
      FakeSource source = new FakeSource();
      TileMosaic mosaic = new TileMosaic(source);
      for (int row = 0; row < 40; row++) {
         for (int col = 0; col < 40; col++) {
            HashMap<String, Object> a = axes("A", null, row, col);
            source.stored.add(a);
            mosaic.add(a);
         }
      }
      HashMap<String, Object> request = new HashMap<>();
      request.put("channel", "A");
      // Exactly tiles (5..6, 10..11) at full resolution.
      composite(mosaic, request, 0, 10 * STRIDE, 5 * STRIDE, 2 * STRIDE, 2 * STRIDE);
      assertEquals(4, source.reads);
      composite(mosaic, request, 0, 10 * STRIDE, 5 * STRIDE, 2 * STRIDE, 2 * STRIDE);
      assertEquals(4, source.reads);
   }

   @Test
   public void reportsTagsWhenNoTileIsInView() throws Exception {
      FakeSource source = new FakeSource();
      TileMosaic mosaic = new TileMosaic(source);
      HashMap<String, Object> a = axes("A", null, 0, 0);
      source.stored.add(a);
      mosaic.add(a);
      HashMap<String, Object> request = new HashMap<>();
      request.put("channel", "A");
      TaggedImage far = mosaic.composite(request, 0, 5000, 5000, 10, 10,
            TILE, TILE, OVERLAP, OVERLAP, false);
      assertEquals((int) FakeSource.valueOf(a), far.tags.getInt("value"));
      assertEquals(0, source.reads);
      request.put("channel", "none");
      TaggedImage nothing = mosaic.composite(request, 0, 0, 0, 10, 10,
            TILE, TILE, OVERLAP, OVERLAP, false);
      assertEquals(0, nothing.tags.length());
   }
}
