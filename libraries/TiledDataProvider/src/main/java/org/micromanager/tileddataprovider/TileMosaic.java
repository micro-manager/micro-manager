package org.micromanager.tileddataprovider;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import mmcorej.TaggedImage;
import mmcorej.org.json.JSONObject;

/**
 * Composites the display image of a tiled dataset whose backend stores one image per tile.
 *
 * <p>Tiles are indexed by their non-grid axes and grid position, so a render looks up the
 * tiles in view instead of scanning every stored image, and decoded tiles are cached between
 * renders. Thread-safe.
 */
final class TileMosaic {

   /** Backend access to the stored tiles; axes are the caller's original (untranslated) ones. */
   interface TileSource {

      /**
       * Decodes one stored tile.
       *
       * @return its pixels (byte[] or short[]), or null when no such tile is stored
       */
      Object readPixels(HashMap<String, Object> axes, int resolutionLevel);

      /** Returns the tile's per-image metadata, or null. */
      JSONObject readMetadata(HashMap<String, Object> axes);

      /** Returns the stored {width, height} of the tile at a level, or null if unknown. */
      int[] tileSize(HashMap<String, Object> axes, int resolutionLevel);
   }

   private static final String ROW = TiledDataProviderAPI.ROW_AXIS;
   private static final String COL = TiledDataProviderAPI.COL_AXIS;

   private final TileSource source_;
   private final DecodedTileCache cache_ = new DecodedTileCache();
   // Non-grid axes -> (row, col) -> full axes of the stored tile.
   private final Map<Map<String, Object>, Map<Long, HashMap<String, Object>>> groups_ =
         new ConcurrentHashMap<>();

   TileMosaic(TileSource source) {
      source_ = source;
   }

   /** Registers a stored (or about to be stored) tile; axes without a grid position are ignored. */
   void add(HashMap<String, Object> axes) {
      Integer row = intOf(axes.get(ROW));
      Integer col = intOf(axes.get(COL));
      if (row == null || col == null) {
         return;
      }
      Map<String, Object> group = new HashMap<>(axes);
      group.remove(ROW);
      group.remove(COL);
      groups_.computeIfAbsent(group, k -> new ConcurrentHashMap<>())
            .put(gridKey(row, col), axes);
   }

   /** Drops the cached pixels of a tile that is being (re)written; see DecodedTileCache. */
   void invalidate(HashMap<String, Object> axes, Future<?> write) {
      cache_.invalidate(axes, write);
   }

   /** Releases the cached pixels; the tile index is kept. */
   void clearCache() {
      cache_.clear();
   }

   /**
    * Builds the display image for a viewport at a pyramid level.
    *
    * @param axes non-grid axes to show; tiles with additional axes also match
    * @param resolutionLevel pyramid level; 0 is full resolution
    * @param xOffset level-pixel x of the image's left edge
    * @param yOffset level-pixel y of the image's top edge
    * @param imageWidth width of the image to build
    * @param imageHeight height of the image to build
    * @param tileWidth full-resolution tile width
    * @param tileHeight full-resolution tile height
    * @param overlapX full-resolution tile overlap in x
    * @param overlapY full-resolution tile overlap in y
    * @param isByte true for byte[] pixels, false for short[]
    * @return the image, with the tags of one of the tiles (empty when there are none)
    */
   TaggedImage composite(HashMap<String, Object> axes, int resolutionLevel,
                         int xOffset, int yOffset, int imageWidth, int imageHeight,
                         int tileWidth, int tileHeight, int overlapX, int overlapY,
                         boolean isByte) {
      Map<String, Object> base = new HashMap<>(axes);
      base.remove(ROW);
      base.remove(COL);

      int strideX0 = Math.max(1, tileWidth - overlapX);
      int strideY0 = Math.max(1, tileHeight - overlapY);

      int n = imageWidth * imageHeight;
      Object out = isByte ? new byte[n] : new short[n];
      JSONObject tags = null;
      HashMap<String, Object> anyTile = null;

      for (Map<Long, HashMap<String, Object>> tiles : matchingGroups(base)) {
         List<HashMap<String, Object>> visible = new ArrayList<>();
         HashMap<String, Object> any = collectVisible(tiles, visible, resolutionLevel,
               xOffset, yOffset, imageWidth, imageHeight, strideX0, strideY0);
         if (anyTile == null) {
            anyTile = any;
         }
         for (HashMap<String, Object> a : visible) {
            Object pix = tilePixels(a, resolutionLevel);
            if (pix == null) {
               continue;
            }
            if (tags == null) {
               tags = source_.readMetadata(a);
            }
            int[] size = source_.tileSize(a, resolutionLevel);
            int tw = size != null ? size[0] : (tileWidth >> resolutionLevel);
            int th = size != null ? size[1] : (tileHeight >> resolutionLevel);
            // Display seamless (non-overlapping) tiles: show only the center "effective" region
            // of each stored tile, so the painted tile matches the (tile - overlap) grid square.
            TileGridMath.blitTile(out, imageWidth, imageHeight, xOffset, yOffset,
                  pix, tw, th, intOf(a.get(COL)), intOf(a.get(ROW)), strideX0, strideY0,
                  overlapX, overlapY, resolutionLevel, isByte);
         }
      }
      if (tags == null && anyTile != null) {
         // No tile in view: still report representative tags, as callers expect them.
         tags = source_.readMetadata(anyTile);
      }
      if (tags == null) {
         tags = new JSONObject();
      }
      return new TaggedImage(out, tags);
   }

   /** Groups whose non-grid axes contain every entry of {@code base}. */
   private List<Map<Long, HashMap<String, Object>>> matchingGroups(Map<String, Object> base) {
      List<Map<Long, HashMap<String, Object>>> result = new ArrayList<>();
      for (Map.Entry<Map<String, Object>, Map<Long, HashMap<String, Object>>> e
            : groups_.entrySet()) {
         if (e.getKey().entrySet().containsAll(base.entrySet())) {
            result.add(e.getValue());
         }
      }
      return result;
   }

   /**
    * Adds the tiles of one group that fall inside the viewport to {@code visible}.
    *
    * @return some tile of the group (in view or not), or null when the group is empty
    */
   private static HashMap<String, Object> collectVisible(
         Map<Long, HashMap<String, Object>> tiles, List<HashMap<String, Object>> visible,
         int level, int xOffset, int yOffset, int imageWidth, int imageHeight,
         int strideX0, int strideY0) {
      // One tile more than the viewport on each side; tileIntersects makes the exact call.
      final long colMin = Math.max(Integer.MIN_VALUE,
            Math.floorDiv((long) xOffset << level, (long) strideX0) - 1);
      final long colMax = Math.min(Integer.MAX_VALUE - 1,
            Math.floorDiv(((long) xOffset + imageWidth) << level, (long) strideX0) + 1);
      final long rowMin = Math.max(Integer.MIN_VALUE,
            Math.floorDiv((long) yOffset << level, (long) strideY0) - 1);
      final long rowMax = Math.min(Integer.MAX_VALUE - 1,
            Math.floorDiv(((long) yOffset + imageHeight) << level, (long) strideY0) + 1);
      final long cols = colMax - colMin + 1;
      final long rows = rowMax - rowMin + 1;

      HashMap<String, Object> any = null;
      if (cols <= 0 || rows <= 0 || cols >= tiles.size() || rows >= tiles.size()
            || cols * rows >= tiles.size()) {
         // The viewport spans more grid cells than there are tiles: walk the tiles instead.
         for (HashMap<String, Object> a : tiles.values()) {
            any = a;
            if (TileGridMath.tileIntersects(imageWidth, imageHeight, xOffset, yOffset,
                  intOf(a.get(COL)), intOf(a.get(ROW)), strideX0, strideY0, level)) {
               visible.add(a);
            }
         }
         return any;
      }
      for (long row = rowMin; row <= rowMax; row++) {
         for (long col = colMin; col <= colMax; col++) {
            HashMap<String, Object> a = tiles.get(gridKey((int) row, (int) col));
            if (a != null && TileGridMath.tileIntersects(imageWidth, imageHeight, xOffset,
                  yOffset, (int) col, (int) row, strideX0, strideY0, level)) {
               visible.add(a);
               any = a;
            }
         }
      }
      if (any == null) {
         for (HashMap<String, Object> a : tiles.values()) {
            return a;
         }
      }
      return any;
   }

   /** The array may be shared with the cache and must not be modified. */
   private Object tilePixels(HashMap<String, Object> axes, int resolutionLevel) {
      Object cached = cache_.get(axes, resolutionLevel);
      if (cached != null) {
         return cached;
      }
      long generation = cache_.generation();
      Object pix = source_.readPixels(axes, resolutionLevel);
      if (pix != null) {
         cache_.put(axes, resolutionLevel, pix, generation);
      }
      return pix;
   }

   private static long gridKey(int row, int col) {
      return ((long) row << 32) | (col & 0xffffffffL);
   }

   private static Integer intOf(Object o) {
      return (o instanceof Number) ? ((Number) o).intValue() : null;
   }
}
