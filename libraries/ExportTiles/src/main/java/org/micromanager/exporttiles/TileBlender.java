package org.micromanager.exporttiles;

import java.awt.Point;
import java.awt.geom.Point2D;
import java.awt.image.BufferedImage;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;
import java.util.function.UnaryOperator;
import mmcorej.TaggedImage;
import mmcorej.org.json.JSONObject;
import org.micromanager.tileddataprovider.TiledDataProviderAPI;

/**
 * Composites tiles from a MultiresNDTiffAPI storage into a single RGB image
 * using linear feathering in overlap zones to eliminate hard seam boundaries.
 *
 * <p>For each pixel in the output, all tiles that cover that pixel contribute
 * with a weight proportional to how far the pixel is from the tile edge.
 * Pixels at the centre of a tile get weight ≈ 1; pixels deep in the overlap
 * zone fade smoothly to 0. The final colour is the weighted average of all
 * contributing tiles.</p>
 */
public class TileBlender {

   private final TiledDataProviderAPI storage_;
   private final JSONObject displaySettings_;
   private final HashMap<String, Object> baseAxes_;
   // Per channel, the axes of one stored image; scanning the storage index per tile is slow.
   private final java.util.Map<String, HashMap<String, Object>> axesTemplates_ =
         new java.util.concurrent.ConcurrentHashMap<>();
   private final List<String> channelNames_;
   private final int overlapX_;
   private final int overlapY_;
   private final int tileWidth_;
   private final int tileHeight_;
   private volatile boolean feather_ = true;

   // Per-thread reusable float accumulator scratch buffers. The tiled export composites
   // thousands of same-sized output tiles across ~N worker threads (see StitchFrame's
   // ParallelTileWriter); allocating fresh float[] accumulators on every composite call
   // produced enough short-lived garbage to starve the JVM's GC-locker (a worker's ~16 MB
   // float[] allocation would fail with OutOfMemoryError while the single NDTiff writer sat
   // in a JNI critical section holding the GC locker, even with hundreds of GB free). Reusing
   // one set of buffers per worker collapses that allocation churn. Index 0-3 hold up to four
   // accumulators (r/g/b/w for RGB; val/w for 16- and 8-bit). Buffers grow on demand and are
   // cleared before each use, so callers always see zeroed accumulators.
   private final ThreadLocal<float[][]> scratchAccumulators_ =
         ThreadLocal.withInitial(() -> new float[4][]);

   /**
    * Returns a zeroed float accumulator of at least {@code len} elements, reused across
    * composite calls on the calling thread. {@code slot} (0-3) selects which of the up-to-four
    * per-thread accumulators to return, so a single composite call can hold several distinct
    * buffers at once. The returned array's length may exceed {@code len}; callers must only
    * index {@code [0, len)}.
    */
   private float[] acquireAccumulator(int slot, int len) {
      float[][] pool = scratchAccumulators_.get();
      float[] buf = pool[slot];
      if (buf == null || buf.length < len) {
         buf = new float[len];
         pool[slot] = buf;
      } else {
         java.util.Arrays.fill(buf, 0, len, 0f);
      }
      return buf;
   }

   /**
    * @param storage         Source storage with multi-resolution tile data.
    * @param displaySettings Per-channel color/contrast settings from NDViewer.
    * @param baseAxes        Non-channel axes (e.g. current z position).
    * @param channelNames    Channel names to composite (null means no channel axis).
    * @param summaryMetadata Summary metadata containing tile dimensions and overlap.
    */
   public TileBlender(TiledDataProviderAPI storage, JSONObject displaySettings,
                      HashMap<String, Object> baseAxes, List<String> channelNames,
                      JSONObject summaryMetadata) {
      storage_ = storage;
      displaySettings_ = displaySettings;
      baseAxes_ = baseAxes;
      channelNames_ = channelNames;
      overlapX_ = summaryMetadata.optInt("GridPixelOverlapX", 0);
      overlapY_ = summaryMetadata.optInt("GridPixelOverlapY", 0);
      tileWidth_ = summaryMetadata.optInt("Width", 0);
      tileHeight_ = summaryMetadata.optInt("Height", 0);
   }

   /**
    * Chooses what happens where tiles overlap. With feathering (the default) overlapping
    * tiles are cross-faded. Without it every output pixel is copied from one tile, the one
    * whose centre is nearest (see {@link TileSeams}), so nothing is averaged.
    */
   public void setFeather(boolean feather) {
      feather_ = feather;
   }

   /**
    * Puts the tiles {row, col, originX, originY, seam index} in row-then-column order and,
    * when not feathering, works out the seams between those that touch the ROI.
    *
    * @return the seams, or null when feathering
    */
   private TileSeams prepareTiles(List<int[]> tileList, int roiX, int roiY, int roiW,
                                  int roiH, int tileW, int tileH) {
      tileList.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0])
            : Integer.compare(a[1], b[1]));
      if (feather_) {
         return null;
      }
      int[] originX = new int[tileList.size()];
      int[] originY = new int[tileList.size()];
      int count = 0;
      for (int[] entry : tileList) {
         if (entry[2] < roiX + roiW && entry[2] + tileW > roiX
               && entry[3] < roiY + roiH && entry[3] + tileH > roiY) {
            originX[count] = entry[2];
            originY[count] = entry[3];
            entry[4] = count++;
         }
      }
      return new TileSeams(java.util.Arrays.copyOf(originX, count),
            java.util.Arrays.copyOf(originY, count), tileW, tileH);
   }

   /** Weight of a tile's pixel: the feather ramp, or 1 / 0 for owned / not owned pixels. */
   private static float weight(TileSeams seams, int seamIdx, int px, int py, int tx, int ty,
                               int tileW, int tileH, int halfOX, int halfOY) {
      if (seams != null) {
         return seams.owns(seamIdx, px, py) ? 1f : 0f;
      }
      float wx = ramp(tx + 1, halfOX) * ramp(tileW - tx, halfOX);
      float wy = ramp(ty + 1, halfOY) * ramp(tileH - ty, halfOY);
      return wx * wy;
   }

   /**
    * Composite tiles covering the given ROI at the requested resolution level.
    *
    * @param roiX       Left edge of ROI in full-resolution pixels.
    * @param roiY       Top edge of ROI in full-resolution pixels.
    * @param roiW       Width of ROI in full-resolution pixels.
    * @param roiH       Height of ROI in full-resolution pixels.
    * @param resLevel   Resolution level (0 = full res, 1 = half res, …).
    * @return 8-bit RGB BufferedImage with blended tile seams.
    */
   public BufferedImage composite(int roiX, int roiY, int roiW, int roiH, int resLevel) {
      return composite(roiX, roiY, roiW, roiH, resLevel, null, pct -> {});
   }

   /**
    * Composite tiles covering the given ROI, using optionally corrected tile origins.
    *
    * @param roiX       Left edge of ROI in full-resolution pixels.
    * @param roiY       Top edge of ROI in full-resolution pixels.
    * @param roiW       Width of ROI in full-resolution pixels.
    * @param roiH       Height of ROI in full-resolution pixels.
    * @param resLevel   Resolution level (0 = full res, 1 = half res, …).
    * @param tileOrigins Optional map from Point(col, row) to corrected pixel origin at full
    *                    resolution. Pass null to use nominal grid positions.
    * @return 8-bit RGB BufferedImage with blended tile seams.
    */
   public BufferedImage composite(int roiX, int roiY, int roiW, int roiH, int resLevel,
                                  Map<Point, Point2D.Float> tileOrigins) {
      return composite(roiX, roiY, roiW, roiH, resLevel, tileOrigins, pct -> {});
   }

   public BufferedImage composite(int roiX, int roiY, int roiW, int roiH, int resLevel,
                                  Map<Point, Point2D.Float> tileOrigins, IntConsumer progress) {
      int scale = 1 << resLevel;
      int dsRoiX = Math.floorDiv(roiX, scale);
      int dsRoiY = Math.floorDiv(roiY, scale);
      int dsRoiW = Math.max(1, roiW / scale);
      int dsRoiH = Math.max(1, roiH / scale);

      // Downsampled tile dimensions (storage returns tiles of this size at resLevel).
      // Summary metadata Width/Height may be wrong (e.g. Height=212 when actual tile
      // is 3544x2396). Always validate against actual pixel count from the first image.
      int gridTileW = tileWidth_;
      int gridTileH = tileHeight_;
      // Probe at full resolution (level 0) to get actual tile dimensions.
      // "Width" tag stores full-res value; divide by scale for downsampled dimensions.
      outer:
      for (HashMap<String, Object> stored : storage_.getAxesSet()) {
         TaggedImage probe = storage_.getImage(stored, 0);
         if (probe == null || probe.pix == null) {
            continue;
         }
         int twFull = (probe.tags != null) ? probe.tags.optInt("Width", 0) : 0;
         int nPix;
         if (probe.pix instanceof short[]) {
            nPix = ((short[]) probe.pix).length;
         } else if (probe.pix instanceof byte[]) {
            int bpp = (probe.tags != null) ? probe.tags.optInt("BytesPerPixel", 1) : 1;
            String pt = (probe.tags != null) ? probe.tags.optString("PixelType", "") : "";
            // Treat as RGB32 (4 bytes/pixel) when BytesPerPixel==4, PixelType=="RGB32",
            // or when BytesPerPixel was not written but PixelType indicates RGB.
            if (bpp == 1 && "RGB32".equals(pt)) {
               bpp = 4;
            }
            nPix = ((byte[]) probe.pix).length / bpp;
         } else {
            continue;
         }
         if (twFull > 0 && nPix % twFull == 0) {
            gridTileW = twFull;
            gridTileH = nPix / twFull;
            break outer;
         }
         int sq = (int) Math.round(Math.sqrt(nPix));
         if (sq * sq == nPix) {
            gridTileW = sq;
            gridTileH = sq;
            break outer;
         }
      }
      final int dsTileW = gridTileW / scale;
      final int dsTileH = gridTileH / scale;
      int dsOverlapX = overlapX_ / scale;
      int dsOverlapY = overlapY_ / scale;
      // Full-res step: subtracting after downsampling rounds each term and drifts per tile.
      final int stepX = Math.max(1, gridTileW - overlapX_);
      final int stepY = Math.max(1, gridTileH - overlapY_);

      // Guard against zero-overlap case
      int halfOX = Math.max(1, dsOverlapX / 2);
      int halfOY = Math.max(1, dsOverlapY / 2);

      // Accumulator arrays: weighted colour sums + total weight per pixel.
      // Reused per-thread (see acquireAccumulator) to avoid per-tile allocation churn.
      final int accLen = dsRoiW * dsRoiH;
      float[] rAcc = acquireAccumulator(0, accLen);
      float[] gAcc = acquireAccumulator(1, accLen);
      float[] bAcc = acquireAccumulator(2, accLen);
      float[] wAcc = acquireAccumulator(3, accLen);

      // Get the set of tiles that actually have data at the current z position
      Set<Point> tilesWithData = getTilesWithData();

      // Build the list of (tile, tileOriginX, tileOriginY) to process.
      // Always iterate tilesWithData directly — the nominal grid range is unreliable
      // when tile indices are negative (Magellan explore) or when tileWidth_/tileHeight_
      // are zero in the summary metadata.  The intersection check below filters to ROI.
      java.util.List<int[]> tileList = new java.util.ArrayList<>();
      for (Point tile : tilesWithData) {
         int col = tile.x;
         int row = tile.y;
         Point2D.Float corrected = tileOrigins != null ? tileOrigins.get(tile) : null;
         int ox = corrected != null
               ? (int) Math.floor(corrected.x / scale) : nominalOrigin(col, stepX, scale);
         int oy = corrected != null
               ? (int) Math.floor(corrected.y / scale) : nominalOrigin(row, stepY, scale);
         tileList.add(new int[]{row, col, ox, oy, -1});
      }

      int numChannels = channelNames_.size();
      final TileSeams seams = prepareTiles(tileList, dsRoiX, dsRoiY, dsRoiW, dsRoiH,
            dsTileW, dsTileH);
      int totalTiles = tileList.size();
      int doneTiles = 0;

      for (int[] entry : tileList) {
         progress.accept(totalTiles > 0 ? (doneTiles * 100 / totalTiles) : 0);
         doneTiles++;
         int row = entry[0];
         int col = entry[1];
         int tileOriginX = entry[2];
         int tileOriginY = entry[3];
         int seamIdx = entry[4];

         // Intersection of this tile with the ROI in downsampled pixel coordinates
         int interX0 = Math.max(dsRoiX, tileOriginX);
         int interY0 = Math.max(dsRoiY, tileOriginY);
         int interX1 = Math.min(dsRoiX + dsRoiW, tileOriginX + dsTileW);
         int interY1 = Math.min(dsRoiY + dsRoiH, tileOriginY + dsTileH);
         if (interX0 >= interX1 || interY0 >= interY1) {
            continue;
         }

         // Accumulate blend weights (independent of channel data)
         for (int py = interY0; py < interY1; py++) {
            for (int px = interX0; px < interX1; px++) {
               int tx = px - tileOriginX;
               int ty = py - tileOriginY;
               float w = weight(seams, seamIdx, px, py, tx, ty,
                     dsTileW, dsTileH, halfOX, halfOY);
               int outIdx = (py - dsRoiY) * dsRoiW + (px - dsRoiX);
               wAcc[outIdx] += w;
            }
         }

         // Accumulate each channel into the weighted colour buffers
         for (int c = 0; c < numChannels; c++) {
            String chName = channelNames_.get(c);
            String displayKey = (chName != null) ? chName : "NO_CHANNEL_PRESENT";

            int color = 0xFFFFFF;
            int cMin  = 0;
            int cMax  = 65535;
            boolean cMaxExplicit = false;  // true when display settings provided a Max value
            if (displaySettings_ != null) {
               try {
                  JSONObject chSettings = displaySettings_.optJSONObject(displayKey);
                  if (chSettings != null) {
                     color = chSettings.optInt("Color", 0xFFFFFF) & 0xFFFFFF;
                     cMin  = chSettings.optInt("Min", 0);
                     cMax  = chSettings.optInt("Max", 65535);
                     cMaxExplicit = chSettings.has("Max");
                  }
               } catch (Exception e) {
                  // use defaults
               }
            }
            final float range = Math.max(1f, cMax - cMin);
            final float chR = ((color >> 16) & 0xFF) / 255f;
            final float chG = ((color >>  8) & 0xFF) / 255f;
            final float chB = (color         & 0xFF) / 255f;

            HashMap<String, Object> axes = buildAxesForTile(row, col, chName);
            if (axes == null) {
               continue;
            }

            // Always read at level 0; sample with stride=scale to produce downsampled output.
            TaggedImage taggedImage = storage_.getImage(axes, 0);
            if (taggedImage == null || taggedImage.pix == null) {
               continue;
            }

            if (taggedImage.pix instanceof byte[]) {
               byte[] tilePix = (byte[]) taggedImage.pix;
               int bpp = (taggedImage.tags != null)
                     ? taggedImage.tags.optInt("BytesPerPixel", 1) : 1;
               int nc  = (taggedImage.tags != null)
                     ? taggedImage.tags.optInt("NumComponents", 1) : 1;
               String pixelType = (taggedImage.tags != null)
                     ? taggedImage.tags.optString("PixelType", "") : "";
               int fullTileW = (taggedImage.tags != null)
                     ? taggedImage.tags.optInt("Width", 0) : 0;
               int fullTileH = (taggedImage.tags != null)
                     ? taggedImage.tags.optInt("Height", 0) : 0;
               boolean isRGB32 = (bpp == 4 && nc == 3) || "RGB32".equals(pixelType)
                     || (fullTileW > 0 && fullTileH > 0
                        && tilePix.length == fullTileW * fullTileH * 4);
               if (isRGB32) {
                  // RGB32 (BGRA byte[], 4 bytes per pixel): extract R/G/B and apply
                  // per-channel contrast (cMin/cMax are in [0,255] for 8-bit components).
                  if (fullTileW <= 0) {
                     fullTileW = dsTileW * scale;
                  }
                  // cMin/cMax from display settings are 16-bit scale; clamp to 8-bit range.
                  final float rgb32Min = Math.min(255f, Math.max(0f, cMin));
                  final float rgb32Range = Math.max(1f, Math.min(255f, cMax) - rgb32Min);
                  for (int py = interY0; py < interY1; py++) {
                     for (int px = interX0; px < interX1; px++) {
                        int tx = px - tileOriginX;
                        int ty = py - tileOriginY;
                        float w = weight(seams, seamIdx, px, py, tx, ty,
                              dsTileW, dsTileH, halfOX, halfOY);
                        if (w == 0f) {
                           continue;
                        }
                        int byteOff = ((ty * scale) * fullTileW + (tx * scale)) * 4;
                        if (byteOff < 0 || byteOff + 2 >= tilePix.length) {
                           continue;
                        }
                        // BGRA layout: byte 0=B, 1=G, 2=R, 3=A
                        float tB = Math.min(1f, Math.max(0f,
                              ((tilePix[byteOff]     & 0xFF) - rgb32Min) / rgb32Range));
                        float tG = Math.min(1f, Math.max(0f,
                              ((tilePix[byteOff + 1] & 0xFF) - rgb32Min) / rgb32Range));
                        float tR = Math.min(1f, Math.max(0f,
                              ((tilePix[byteOff + 2] & 0xFF) - rgb32Min) / rgb32Range));
                        int outIdx = (py - dsRoiY) * dsRoiW + (px - dsRoiX);
                        rAcc[outIdx] += tR * w;
                        gAcc[outIdx] += tG * w;
                        bAcc[outIdx] += tB * w;
                     }
                  }
               } else {
                  // 8-bit grayscale: apply min/max normalisation and channel-color mapping.
                  // Default cMax to 255 (not 65535) when display settings did not provide
                  // an explicit Max — 8-bit values normalised against 65535 would be ~black.
                  final float range8 = Math.max(1f, (!cMaxExplicit ? 255 : cMax) - cMin);
                  if (fullTileW <= 0 || (tilePix.length % fullTileW) != 0) {
                     int sq = (int) Math.round(Math.sqrt(tilePix.length));
                     fullTileW = (sq * sq == tilePix.length) ? sq : dsTileW * scale;
                  }
                  for (int py = interY0; py < interY1; py++) {
                     for (int px = interX0; px < interX1; px++) {
                        int tx = px - tileOriginX;
                        int ty = py - tileOriginY;
                        float w = weight(seams, seamIdx, px, py, tx, ty,
                              dsTileW, dsTileH, halfOX, halfOY);
                        if (w == 0f) {
                           continue;
                        }
                        int tileIdx = (ty * scale) * fullTileW + (tx * scale);
                        if (tileIdx < 0 || tileIdx >= tilePix.length) {
                           continue;
                        }
                        float norm = Math.min(1f, Math.max(0f,
                              ((tilePix[tileIdx] & 0xFF) - cMin) / range8));
                        int outIdx = (py - dsRoiY) * dsRoiW + (px - dsRoiX);
                        rAcc[outIdx] += norm * chR * w;
                        gAcc[outIdx] += norm * chG * w;
                        bAcc[outIdx] += norm * chB * w;
                     }
                  }
               }
            } else if (taggedImage.pix instanceof short[]) {
               short[] tilePix = (short[]) taggedImage.pix;
               // Determine full-resolution tile width from tags or pixel count.
               int fullTileW = (taggedImage.tags != null)
                     ? taggedImage.tags.optInt("Width", 0) : 0;
               if (fullTileW <= 0 || tilePix.length % fullTileW != 0) {
                  int sq = (int) Math.round(Math.sqrt(tilePix.length));
                  fullTileW = (sq * sq == tilePix.length) ? sq : dsTileW * scale;
               }

               for (int py = interY0; py < interY1; py++) {
                  for (int px = interX0; px < interX1; px++) {
                     int tx = px - tileOriginX;
                     int ty = py - tileOriginY;
                     float w = weight(seams, seamIdx, px, py, tx, ty,
                           dsTileW, dsTileH, halfOX, halfOY);
                     if (w == 0f) {
                        continue;
                     }

                     // Map downsampled pixel coords to full-res tile coords via stride
                     int tileIdx = (ty * scale) * fullTileW + (tx * scale);
                     if (tileIdx < 0 || tileIdx >= tilePix.length) {
                        continue; // safety guard for edge tiles
                     }
                     float norm = Math.min(1f, Math.max(0f,
                             ((tilePix[tileIdx] & 0xFFFF) - cMin) / range));

                     int outIdx = (py - dsRoiY) * dsRoiW + (px - dsRoiX);
                     rAcc[outIdx] += norm * chR * w;
                     gAcc[outIdx] += norm * chG * w;
                     bAcc[outIdx] += norm * chB * w;
                  }
               }
            }
         }
      }

      // Build 8-bit RGB output image; normalise by weight where coverage > 0
      BufferedImage out = new BufferedImage(dsRoiW, dsRoiH, BufferedImage.TYPE_INT_RGB);
      for (int i = 0; i < dsRoiW * dsRoiH; i++) {
         float w = wAcc[i];
         int r;
         int g;
         int b;
         if (w > 0f) {
            r = Math.min(255, (int) (rAcc[i] / w * 255));
            g = Math.min(255, (int) (gAcc[i] / w * 255));
            b = Math.min(255, (int) (bAcc[i] / w * 255));
         } else {
            r = 0;
            g = 0;
            b = 0;
         }
         out.setRGB(i % dsRoiW, i / dsRoiW, (r << 16) | (g << 8) | b);
      }
      return out;
   }

   /**
    * Composite a single channel of tiles into a 16-bit grayscale canvas using feathered blending.
    *
    * <p>Identical blending logic to {@link #composite} but operates directly on
    * raw 16-bit pixel values — no colour/contrast mapping, no 8-bit downscale.</p>
    *
    * @param roiX        Left edge of ROI in full-resolution pixels.
    * @param roiY        Top edge of ROI in full-resolution pixels.
    * @param roiW        Width of ROI in full-resolution pixels.
    * @param roiH        Height of ROI in full-resolution pixels.
    * @param resLevel    Resolution level (0 = full res, 1 = half res, …).
    * @param channelName The channel name to composite, or null for no channel axis.
    * @param tileOrigins Optional map from Point(col,row) to corrected pixel origin.
    *                    Pass null to use nominal grid positions.
    * @param progress    Callback receiving 0–100 percent completion.
    * @return short[] of length roiW*roiH with blended 16-bit pixel values.
    */
   public short[] composite16(int roiX, int roiY, int roiW, int roiH, int resLevel,
                               String channelName,
                               Map<Point, Point2D.Float> tileOrigins, IntConsumer progress) {
      return composite16(roiX, roiY, roiW, roiH, resLevel, channelName, tileOrigins, null,
            progress);
   }

   /**
    * Composite a single channel of tiles into a 16-bit grayscale canvas using feathered blending.
    *
    * <p>Identical to {@link #composite16(int, int, int, int, int, String, Map, IntConsumer)}
    * but accepts an optional per-tile transform applied to each tile's pixel array immediately
    * after it is fetched from storage and before it is blended into the canvas.
    * The transform must produce pixel data whose dimensions are consistent with the tile
    * width and height implied by the summary metadata passed to the constructor — including
    * any swapped dimensions for 90/270° rotations, provided the caller supplied corrected
    * summary metadata with the post-rotation tile size.</p>
    *
    * @param tileTransform Optional transform applied to each tile's {@code short[]} pixel array
    *                      before blending. Pass null for no transform.
    */
   public short[] composite16(int roiX, int roiY, int roiW, int roiH, int resLevel,
                               String channelName,
                               Map<Point, Point2D.Float> tileOrigins,
                               UnaryOperator<short[]> tileTransform,
                               IntConsumer progress) {
      int scale = 1 << resLevel;
      int dsRoiX = Math.floorDiv(roiX, scale);
      int dsRoiY = Math.floorDiv(roiY, scale);
      int dsRoiW = Math.max(1, roiW / scale);
      int dsRoiH = Math.max(1, roiH / scale);

      int gridTileW = tileWidth_;
      int gridTileH = tileHeight_;
      // When a tileTransform is provided the caller passes corrected summary metadata
      // (e.g. with swapped Width/Height for 90/270° rotations), so tileWidth_/tileHeight_
      // already reflect the post-transform dimensions.  Skip the probe-based override in
      // that case to avoid reverting to the pre-transform image tag dimensions.
      if (tileTransform == null) {
         outer16:
         for (HashMap<String, Object> stored : storage_.getAxesSet()) {
            TaggedImage probe = storage_.getImage(stored, 0);
            if (probe != null && probe.pix instanceof short[]) {
               int nPix = ((short[]) probe.pix).length;
               int twFull = (probe.tags != null) ? probe.tags.optInt("Width", 0) : 0;
               if (twFull > 0 && nPix % twFull == 0) {
                  gridTileW = twFull;
                  gridTileH = nPix / twFull;
                  break outer16;
               }
               int sq = (int) Math.round(Math.sqrt(nPix));
               if (sq * sq == nPix) {
                  gridTileW = sq;
                  gridTileH = sq;
                  break outer16;
               }
            }
         }
      }
      final int dsTileW = gridTileW / scale;
      final int dsTileH = gridTileH / scale;
      int dsOverlapX = overlapX_ / scale;
      int dsOverlapY = overlapY_ / scale;
      // Full-res step: subtracting after downsampling rounds each term and drifts per tile.
      final int stepX = Math.max(1, gridTileW - overlapX_);
      final int stepY = Math.max(1, gridTileH - overlapY_);
      int halfOX = Math.max(1, dsOverlapX / 2);
      int halfOY = Math.max(1, dsOverlapY / 2);

      // Reused per-thread (see acquireAccumulator) to avoid per-tile allocation churn.
      final int accLen = dsRoiW * dsRoiH;
      float[] valAcc = acquireAccumulator(0, accLen);
      float[] wAcc   = acquireAccumulator(1, accLen);

      Set<Point> tilesWithData = getTilesWithData();
      java.util.List<int[]> tileList = new java.util.ArrayList<>();
      for (Point tile : tilesWithData) {
         int col = tile.x;
         int row = tile.y;
         Point2D.Float corrected = tileOrigins != null ? tileOrigins.get(tile) : null;
         int ox = corrected != null
               ? (int) Math.floor(corrected.x / scale) : nominalOrigin(col, stepX, scale);
         int oy = corrected != null
               ? (int) Math.floor(corrected.y / scale) : nominalOrigin(row, stepY, scale);
         tileList.add(new int[]{row, col, ox, oy, -1});
      }

      String chName = channelName;

      final TileSeams seams = prepareTiles(tileList, dsRoiX, dsRoiY, dsRoiW, dsRoiH,
            dsTileW, dsTileH);
      int totalTiles = tileList.size();
      int doneTiles = 0;

      for (int[] entry : tileList) {
         progress.accept(totalTiles > 0 ? (doneTiles * 100 / totalTiles) : 0);
         doneTiles++;
         int row = entry[0];
         int col = entry[1];
         int tileOriginX = entry[2];
         int tileOriginY = entry[3];
         int seamIdx = entry[4];

         int interX0 = Math.max(dsRoiX, tileOriginX);
         int interY0 = Math.max(dsRoiY, tileOriginY);
         int interX1 = Math.min(dsRoiX + dsRoiW, tileOriginX + dsTileW);
         int interY1 = Math.min(dsRoiY + dsRoiH, tileOriginY + dsTileH);
         if (interX0 >= interX1 || interY0 >= interY1) {
            continue;
         }

         HashMap<String, Object> axes = buildAxesForTile(row, col, chName);
         if (axes == null) {
            continue;
         }
         TaggedImage taggedImage = storage_.getImage(axes, 0);
         if (taggedImage == null || !(taggedImage.pix instanceof short[])) {
            continue;
         }
         short[] tilePix = (short[]) taggedImage.pix;
         if (tileTransform != null) {
            tilePix = tileTransform.apply(tilePix);
         }
         // When a transform is applied, use the blender's expected tile width (derived from
         // the corrected summary metadata) rather than the original image tag, which may
         // reflect pre-transform dimensions and will be wrong for 90/270° rotations.
         int fullTileW;
         if (tileTransform != null) {
            fullTileW = dsTileW * scale;
         } else {
            fullTileW = (taggedImage.tags != null) ? taggedImage.tags.optInt("Width", 0) : 0;
            if (fullTileW <= 0 || tilePix.length % fullTileW != 0) {
               int sq = (int) Math.round(Math.sqrt(tilePix.length));
               fullTileW = (sq * sq == tilePix.length) ? sq : dsTileW * scale;
            }
         }

         for (int py = interY0; py < interY1; py++) {
            for (int px = interX0; px < interX1; px++) {
               int tx = px - tileOriginX;
               int ty = py - tileOriginY;
               float w = weight(seams, seamIdx, px, py, tx, ty,
                     dsTileW, dsTileH, halfOX, halfOY);
               if (w == 0f) {
                  continue;
               }
               int tileIdx = (ty * scale) * fullTileW + (tx * scale);
               if (tileIdx < 0 || tileIdx >= tilePix.length) {
                  continue;
               }
               int outIdx = (py - dsRoiY) * dsRoiW + (px - dsRoiX);
               valAcc[outIdx] += (tilePix[tileIdx] & 0xFFFF) * w;
               wAcc[outIdx]   += w;
            }
         }
      }
      progress.accept(100);

      short[] out = new short[dsRoiW * dsRoiH];
      for (int i = 0; i < out.length; i++) {
         float w = wAcc[i];
         out[i] = w > 0f ? (short) Math.min(65535, Math.round(valAcc[i] / w)) : 0;
      }
      return out;
   }

   /**
    * Composite a single channel of tiles into an 8-bit grayscale canvas using feathered blending.
    *
    * <p>Identical blending logic to {@link #composite16} but operates on {@code byte[]} tiles.</p>
    *
    * @param tileTransform Optional transform applied to each tile's {@code byte[]} pixel array
    *                      before blending. Pass null for no transform.
    * @return byte[] of length roiW*roiH with blended 8-bit pixel values.
    */
   public byte[] composite8(int roiX, int roiY, int roiW, int roiH, int resLevel,
                             String channelName,
                             Map<Point, Point2D.Float> tileOrigins,
                             UnaryOperator<byte[]> tileTransform,
                             IntConsumer progress) {
      int scale = 1 << resLevel;
      int dsRoiX = Math.floorDiv(roiX, scale);
      int dsRoiY = Math.floorDiv(roiY, scale);
      int dsRoiW = Math.max(1, roiW / scale);
      int dsRoiH = Math.max(1, roiH / scale);

      int gridTileW = tileWidth_;
      int gridTileH = tileHeight_;
      // Skip probe-based dimension override when a tileTransform is provided — the
      // caller already passed corrected summary metadata so tileWidth_/tileHeight_
      // reflect the post-transform dimensions.
      if (tileTransform == null) {
         outer8:
         for (HashMap<String, Object> stored : storage_.getAxesSet()) {
            TaggedImage probe = storage_.getImage(stored, 0);
            if (probe != null && probe.pix instanceof byte[]) {
               int nPix = ((byte[]) probe.pix).length;
               int twFull = (probe.tags != null) ? probe.tags.optInt("Width", 0) : 0;
               if (twFull > 0 && nPix % twFull == 0) {
                  gridTileW = twFull;
                  gridTileH = nPix / twFull;
                  break outer8;
               }
               int sq = (int) Math.round(Math.sqrt(nPix));
               if (sq * sq == nPix) {
                  gridTileW = sq;
                  gridTileH = sq;
                  break outer8;
               }
            }
         }
      }
      final int dsTileW = gridTileW / scale;
      final int dsTileH = gridTileH / scale;
      int dsOverlapX = overlapX_ / scale;
      int dsOverlapY = overlapY_ / scale;
      // Full-res step: subtracting after downsampling rounds each term and drifts per tile.
      final int stepX = Math.max(1, gridTileW - overlapX_);
      final int stepY = Math.max(1, gridTileH - overlapY_);
      int halfOX = Math.max(1, dsOverlapX / 2);
      int halfOY = Math.max(1, dsOverlapY / 2);

      // Reused per-thread (see acquireAccumulator) to avoid per-tile allocation churn.
      final int accLen = dsRoiW * dsRoiH;
      float[] valAcc = acquireAccumulator(0, accLen);
      float[] wAcc   = acquireAccumulator(1, accLen);

      Set<Point> tilesWithData = getTilesWithData();
      java.util.List<int[]> tileList = new java.util.ArrayList<>();
      for (Point tile : tilesWithData) {
         int col = tile.x;
         int row = tile.y;
         Point2D.Float corrected = tileOrigins != null ? tileOrigins.get(tile) : null;
         int ox = corrected != null
               ? (int) Math.floor(corrected.x / scale) : nominalOrigin(col, stepX, scale);
         int oy = corrected != null
               ? (int) Math.floor(corrected.y / scale) : nominalOrigin(row, stepY, scale);
         tileList.add(new int[]{row, col, ox, oy, -1});
      }

      final TileSeams seams = prepareTiles(tileList, dsRoiX, dsRoiY, dsRoiW, dsRoiH,
            dsTileW, dsTileH);
      int totalTiles = tileList.size();
      int doneTiles = 0;

      for (int[] entry : tileList) {
         progress.accept(totalTiles > 0 ? (doneTiles * 100 / totalTiles) : 0);
         doneTiles++;
         int row = entry[0];
         int col = entry[1];
         int tileOriginX = entry[2];
         int tileOriginY = entry[3];
         int seamIdx = entry[4];

         int interX0 = Math.max(dsRoiX, tileOriginX);
         int interY0 = Math.max(dsRoiY, tileOriginY);
         int interX1 = Math.min(dsRoiX + dsRoiW, tileOriginX + dsTileW);
         int interY1 = Math.min(dsRoiY + dsRoiH, tileOriginY + dsTileH);
         if (interX0 >= interX1 || interY0 >= interY1) {
            continue;
         }

         HashMap<String, Object> axes = buildAxesForTile(row, col, channelName);
         if (axes == null) {
            continue;
         }
         TaggedImage taggedImage = storage_.getImage(axes, 0);
         if (taggedImage == null || !(taggedImage.pix instanceof byte[])) {
            continue;
         }
         byte[] tilePix = (byte[]) taggedImage.pix;
         if (tileTransform != null) {
            tilePix = tileTransform.apply(tilePix);
         }
         // When a transform is applied, use the blender's expected tile width (derived from
         // the corrected summary metadata) rather than the original image tag.
         int fullTileW;
         if (tileTransform != null) {
            fullTileW = dsTileW * scale;
         } else {
            fullTileW = (taggedImage.tags != null) ? taggedImage.tags.optInt("Width", 0) : 0;
            if (fullTileW <= 0 || tilePix.length % fullTileW != 0) {
               int sq = (int) Math.round(Math.sqrt(tilePix.length));
               fullTileW = (sq * sq == tilePix.length) ? sq : dsTileW * scale;
            }
         }

         for (int py = interY0; py < interY1; py++) {
            for (int px = interX0; px < interX1; px++) {
               int tx = px - tileOriginX;
               int ty = py - tileOriginY;
               float w = weight(seams, seamIdx, px, py, tx, ty,
                     dsTileW, dsTileH, halfOX, halfOY);
               if (w == 0f) {
                  continue;
               }
               int tileIdx = (ty * scale) * fullTileW + (tx * scale);
               if (tileIdx < 0 || tileIdx >= tilePix.length) {
                  continue;
               }
               int outIdx = (py - dsRoiY) * dsRoiW + (px - dsRoiX);
               valAcc[outIdx] += (tilePix[tileIdx] & 0xFF) * w;
               wAcc[outIdx]   += w;
            }
         }
      }
      progress.accept(100);

      byte[] out = new byte[dsRoiW * dsRoiH];
      for (int i = 0; i < out.length; i++) {
         float w = wAcc[i];
         out[i] = w > 0f ? (byte) Math.min(255, Math.round(valAcc[i] / w)) : 0;
      }
      return out;
   }

   /**
    * Linear ramp: returns 0 when d<=0, 1 when d>=halfOverlap, linear in between.
    * Call with d = distance-from-edge + 1 so that the first pixel (d=1) has
    * weight 1/halfOverlap rather than 0, ensuring no pixel is ever fully zero.
    */
   private static float ramp(int d, int halfOverlap) {
      if (d <= 0) {
         return 0f;
      }
      if (d >= halfOverlap) {
         return 1f;
      }
      return (float) d / halfOverlap;
   }

   /**
    * Builds a complete axes map for retrieving a specific tile + channel from storage.
    *
    * <p>storage_.getImage() requires every axis present in the stored data (z, time,
    * position, row, column, channel, …).  We find any stored axes set that is
    * consistent with baseAxes_ and the requested channel, then override the row and
    * column entries with the tile coordinates.  Returns null if no matching entry is
    * found in the storage index.</p>
    */
   private HashMap<String, Object> buildAxesForTile(int row, int col, String chName) {
      final String key = chName == null ? "" : "c:" + chName;
      HashMap<String, Object> template = axesTemplates_.get(key);
      if (template == null) {
         template = findAxesTemplate(chName);
         if (template == null) {
            return null;
         }
         axesTemplates_.put(key, template);
      }
      HashMap<String, Object> axes = new HashMap<>(template);
      axes.put(TiledDataProviderAPI.ROW_AXIS, row);
      axes.put(TiledDataProviderAPI.COL_AXIS, col);
      return axes;
   }

   private HashMap<String, Object> findAxesTemplate(String chName) {
      for (HashMap<String, Object> stored : storage_.getAxesSet()) {
         // The stored set must contain row and column axes
         if (!stored.containsKey(TiledDataProviderAPI.ROW_AXIS)
                 || !stored.containsKey(TiledDataProviderAPI.COL_AXIS)) {
            continue;
         }
         // Every axis present in baseAxes_ must match the stored entry
         // (axes absent from the stored entry are ignored — e.g. no z-axis in dataset)
         boolean matches = true;
         for (HashMap.Entry<String, Object> entry : baseAxes_.entrySet()) {
            Object storedVal = stored.get(entry.getKey());
            if (storedVal == null) {
               continue;
            }
            if (!storedVal.equals(entry.getValue())) {
               matches = false;
               break;
            }
         }
         if (!matches) {
            continue;
         }
         // Channel must match (or be absent when chName is null)
         if (chName != null) {
            Object storedCh = stored.get("channel");
            if (!ChannelUtils.channelValuesMatch(chName, storedCh)) {
               continue;
            }
         }
         return new HashMap<>(stored);
      }
      return null;
   }

   /**
    * Returns the set of (row,col) tile Points that have data consistent with
    * baseAxes_ (i.e. at the current z / time / position).  The Point convention
    * matches NDTiffStorage: x = column, y = row.
    */
   private Set<Point> getTilesWithData() {
      Set<Point> result = new java.util.HashSet<>();
      for (HashMap<String, Object> stored : storage_.getAxesSet()) {
         if (!stored.containsKey(TiledDataProviderAPI.ROW_AXIS)
                 || !stored.containsKey(TiledDataProviderAPI.COL_AXIS)) {
            continue;
         }
         boolean matches = true;
         for (HashMap.Entry<String, Object> entry : baseAxes_.entrySet()) {
            Object storedVal = stored.get(entry.getKey());
            // Skip axes absent from this stored entry (e.g. no z-axis in dataset)
            if (storedVal == null) {
               continue;
            }
            if (!storedVal.equals(entry.getValue())) {
               matches = false;
               break;
            }
         }
         if (matches) {
            int r = ((Number) stored.get(TiledDataProviderAPI.ROW_AXIS)).intValue();
            int c = ((Number) stored.get(TiledDataProviderAPI.COL_AXIS)).intValue();
            result.add(new Point(c, r)); // Point(x=col, y=row)
         }
      }
      return result;
   }

   /**
    * Returns a tile's nominal grid origin in downsampled pixels, from its exact
    * full-resolution position, so rounding does not accumulate with the tile index.
    */
   static int nominalOrigin(int index, int fullResStep, int scale) {
      return (int) Math.floorDiv((long) index * fullResStep, (long) scale);
   }
}
