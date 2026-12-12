package org.micromanager.exporttiles;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import mmcorej.TaggedImage;
import mmcorej.org.json.JSONObject;
import org.junit.Test;
import org.micromanager.tileddataprovider.TiledDataProviderAPI;

/**
 * Tests that nominal tile origins in a downsampled export follow the full-resolution grid,
 * and what ends up in the overlap between tiles with and without feathering.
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

   /** Two 64 x 64 tiles side by side with a 16 pixel overlap, filled with 100 and 200. */
   private static TileBlender twoFlatTiles() throws Exception {
      final Set<HashMap<String, Object>> axesSet = new HashSet<>();
      for (int col = 0; col < 2; col++) {
         HashMap<String, Object> axes = new HashMap<>();
         axes.put(TiledDataProviderAPI.ROW_AXIS, 0);
         axes.put(TiledDataProviderAPI.COL_AXIS, col);
         axesSet.add(axes);
      }
      JSONObject summary = new JSONObject();
      summary.put("Width", 64);
      summary.put("Height", 64);
      summary.put("GridPixelOverlapX", 16);
      summary.put("GridPixelOverlapY", 16);
      TiledDataProviderAPI storage = (TiledDataProviderAPI) Proxy.newProxyInstance(
            TiledDataProviderAPI.class.getClassLoader(),
            new Class<?>[] {TiledDataProviderAPI.class},
            (proxy, method, args) -> {
               if ("getAxesSet".equals(method.getName())) {
                  return axesSet;
               }
               if ("getImage".equals(method.getName())) {
                  @SuppressWarnings("unchecked")
                  HashMap<String, Object> axes = (HashMap<String, Object>) args[0];
                  int col = ((Number) axes.get(TiledDataProviderAPI.COL_AXIS)).intValue();
                  short[] pix = new short[64 * 64];
                  java.util.Arrays.fill(pix, (short) (col == 0 ? 100 : 200));
                  JSONObject tags = new JSONObject();
                  tags.put("Width", 64);
                  tags.put("Height", 64);
                  return new TaggedImage(pix, tags);
               }
               throw new UnsupportedOperationException(method.getName());
            });
      return new TileBlender(storage, new JSONObject(), new HashMap<String, Object>(),
            Collections.<String>singletonList(null), summary);
   }

   @Test
   public void featheringCrossFadesTheOverlap() throws Exception {
      short[] out = twoFlatTiles().composite16(0, 0, 112, 64, 0, null, null, pct -> { });
      assertEquals(100, out[32 * 112 + 40]);
      assertEquals(200, out[32 * 112 + 70]);
      int middle = out[32 * 112 + 55];
      assertTrue("overlap value " + middle, middle > 100 && middle < 200);
   }

   @Test
   public void withoutFeatheringEveryPixelComesFromOneTile() throws Exception {
      TileBlender blender = twoFlatTiles();
      blender.setFeather(false);
      short[] out = blender.composite16(0, 0, 112, 64, 0, null, null, pct -> { });
      for (int y = 0; y < 64; y++) {
         for (int x = 0; x < 112; x++) {
            assertEquals("pixel " + x + "," + y, x <= 55 ? 100 : 200, out[y * 112 + x]);
         }
      }
      // The same seam when the canvas is produced in pieces, as the tiled export does.
      short[] right = blender.composite16(50, 0, 62, 64, 0, null, null, pct -> { });
      for (int x = 0; x < 62; x++) {
         assertEquals("pixel " + (50 + x), 50 + x <= 55 ? 100 : 200, right[10 * 62 + x]);
      }
   }
}
