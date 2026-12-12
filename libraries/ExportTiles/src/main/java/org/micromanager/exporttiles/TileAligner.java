package org.micromanager.exporttiles;

import ij.process.FHT;
import ij.process.FloatProcessor;
import java.awt.Point;
import java.awt.geom.Point2D;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntConsumer;
import mmcorej.TaggedImage;
import mmcorej.org.json.JSONObject;
import org.micromanager.imageprocessing.ImageTransformUtils;
import org.micromanager.tileddataprovider.TiledDataProviderAPI;

/**
 * Computes sub-pixel translation corrections for a grid of overlapping tiles
 * using pairwise cross-correlation followed by a global least-squares fit.
 *
 * <p>Each pair of adjacent tiles is cross-correlated on several blocks along their shared
 * overlap strip. The accepted pairwise translations are then combined in a weighted
 * least-squares solve to produce globally-consistent pixel origins for every tile.</p>
 */
public class TileAligner {

   private static final double CORRELATION_THRESHOLD = 0.5;
   /** Reject a pairwise shift if its magnitude along the primary axis exceeds this fraction
    *  of the overlap strip width/height.  Shifts at or near the strip edge are almost always
    *  FHT wrap-around artefacts rather than genuine sub-pixel corrections. */
   private static final double MAX_SHIFT_FRACTION = 0.75;
   private static final int MAX_BLOCK_SIDE = 512;
   private static final int MAX_BLOCKS = 16;
   /** Block shifts within this many pixels of the seam's median count as agreeing. */
   private static final double BLOCK_AGREE_PX = 3.0;
   /** Fewer pairs than this in one direction cannot establish a typical step. */
   private static final int MIN_PAIRS_FOR_MEDIAN = 3;
   /** Fewer pairs than this in either direction are too few to question the calibration. */
   private static final int MIN_PAIRS_FOR_CALIBRATION_HINT = 10;
   /** Weight of the typical-step constraint standing in for a pair that was not measured. */
   private static final double FALLBACK_WEIGHT = 0.01;
   /** A typical step off by more than this many pixels and this fraction of the step
    *  suggests that the pixel size calibration is off. */
   private static final double CALIBRATION_HINT_PX = 2.0;
   private static final double CALIBRATION_HINT_FRACTION = 0.002;

   private final TiledDataProviderAPI storage_;
   private final HashMap<String, Object> baseAxes_;
   // Per channel, the axes of one stored image; scanning the storage index per tile is slow.
   private final Map<String, HashMap<String, Object>> axesTemplates_ = new ConcurrentHashMap<>();
   private final List<String> channelNames_;
   private final int tileWidth_;
   private final int tileHeight_;
   private final int overlapX_;
   private final int overlapY_;

   /** Optional per-tile orientation correction applied before strip extraction. */
   private boolean tileTransformMirror_ = false;
   private int tileTransformRotation_ = 0;

   /** Set by the last call to computeAlignedOrigins(); null until then. */
   private String lastAlignmentStats_ = null;
   private double[] lastStepCorrection_ = null;
   private int[] lastStepPairCounts_ = null;

   /**
    * Returns a human-readable summary of the most recent alignment run, or null
    * if alignment has not been run yet.  Includes accepted/total pair counts and
    * the RMS deviation of aligned origins from nominal grid positions.
    */
   public String getLastAlignmentStats() {
      return lastAlignmentStats_;
   }

   /**
    * Returns how the typical measured step between neighbouring tiles differed from the
    * nominal step in the most recent alignment run, or null if the two agreed or there were
    * too few pairs (fewer than 10 in either direction) to tell. A non-null result means that
    * the calibration relating stage positions to pixels is probably off.
    *
    * @return 2x2 matrix C in row-major order {c00, c01, c10, c11} such that
    *         {@code measured displacement = C * nominal displacement}, in the pixel frame of
    *         the (transformed) tiles, or null
    */
   public double[] getLastStepCorrection() {
      return lastStepCorrection_ == null ? null : lastStepCorrection_.clone();
   }

   /**
    * Returns how many neighbour pairs were measured in the most recent alignment run, the
    * evidence behind {@link #getLastStepCorrection()}.
    *
    * @return {horizontal pairs, vertical pairs}, or null if alignment has not been run
    */
   public int[] getLastStepPairCounts() {
      return lastStepPairCounts_ == null ? null : lastStepPairCounts_.clone();
   }

   private static class TranslationResult {
      final Point from;  // (col, row) in Point convention (x=col, y=row)
      final Point to;
      final float dx;
      final float dy;
      // Number of blocks along the seam that agreed on this shift.
      final double weight;
      // Full-res offset from -> to that a zero measured shift stands for (strip geometry).
      final float nomDx;
      final float nomDy;
      // True for a west/east pair, false for a north/south pair.
      final boolean horizontal;

      TranslationResult(Point from, Point to, float dx, float dy, double weight,
                        float nomDx, float nomDy, boolean horizontal) {
         this.from = from;
         this.to = to;
         this.dx = dx;
         this.dy = dy;
         this.weight = weight;
         this.nomDx = nomDx;
         this.nomDy = nomDy;
         this.horizontal = horizontal;
      }
   }

   public TileAligner(TiledDataProviderAPI storage, HashMap<String, Object> baseAxes,
                      List<String> channelNames, JSONObject summaryMetadata) {
      storage_ = storage;
      baseAxes_ = baseAxes;
      channelNames_ = channelNames;
      tileWidth_ = summaryMetadata.optInt("Width", 0);
      tileHeight_ = summaryMetadata.optInt("Height", 0);
      overlapX_ = summaryMetadata.optInt("GridPixelOverlapX", 0);
      overlapY_ = summaryMetadata.optInt("GridPixelOverlapY", 0);
   }

   /**
    * Configure an optional per-tile orientation correction to apply before strip extraction.
    *
    * <p>The same transform used during blending/stitching should be passed here so that
    * phase-correlation alignment operates on corrected tile images. For 90°/270° rotations
    * the horizontal and vertical overlap values are automatically swapped so the correct
    * overlap strip width/height is used for each axis after rotation.</p>
    *
    * @param mirror   true to apply a horizontal mirror before rotation
    * @param rotation rotation in degrees: 0, 90, 180, or 270
    */
   public void setTileTransform(boolean mirror, int rotation) {
      tileTransformMirror_ = mirror;
      tileTransformRotation_ = ((rotation % 360) + 360) % 360;
   }

   /**
    * Computes corrected pixel origins for each (col, row) tile at the given resolution level.
    * Tiles without an accepted pairwise translation are placed at the typical measured step
    * from their neighbours.
    *
    * @param resLevel Resolution level (0 = full res, 1 = half res, …).
    * @return Map from Point(col, row) to corrected pixel origin at full resolution.
    *         Returns null if alignment cannot be performed (zero overlap, single tile).
    */
   public Map<Point, Point2D.Float> computeAlignedOrigins(int resLevel) {
      return computeAlignedOrigins(resLevel, -1, pct -> {});
   }

   public Map<Point, Point2D.Float> computeAlignedOrigins(int resLevel, IntConsumer progress) {
      return computeAlignedOrigins(resLevel, -1, progress);
   }

   /**
    * @param maxDisplacementPx maximum allowed difference, in full-resolution pixels, between
    *                          a pair's measured offset and the median offset of all pairs in
    *                          the same direction. Pairs beyond it are ignored and the two
    *                          tiles are held at the median offset instead. Pass -1 to
    *                          disable the cutoff.
    */
   public Map<Point, Point2D.Float> computeAlignedOrigins(int resLevel, int maxDisplacementPx,
                                                           IntConsumer progress) {
      if (overlapX_ <= 0 && overlapY_ <= 0) {
         return null;
      }

      Set<Point> tiles = collectTiles();
      if (tiles.size() <= 1) {
         return null;
      }

      // When a tile transform is active, overlap axes may be swapped.
      // After a 90°/270° rotation, what was the horizontal (X) overlap between
      // left/right tile neighbours becomes the vertical (Y) overlap, and vice versa.
      boolean swapAxes = (tileTransformRotation_ == 90 || tileTransformRotation_ == 270);
      int effectiveOverlapX = swapAxes ? overlapY_ : overlapX_;
      int effectiveOverlapY = swapAxes ? overlapX_ : overlapY_;

      // Run alignment at the coarsest available resolution to keep FHT sizes manageable.
      // Corrections are then scaled up to full-resolution pixel coords for TileBlender.
      int alignResLevel = storage_.getNumResLevels() - 1;
      int alignScale = 1 << alignResLevel;
      int dsOverlapX = effectiveOverlapX / alignScale;
      int dsOverlapY = effectiveOverlapY / alignScale;

      // Probe the first available tile at full resolution (level 0) to get actual tile
      // dimensions — summary metadata Width/Height can be wrong (e.g. Height=212 when
      // the actual tile is 3544x2396). Most tiles exist at level 0; higher levels may
      // have sparse data only near the centre.
      // If a tile transform is active, the probed dims are the post-correction dims
      // (loadTileGray applies the transform), so we read them from the tile itself.
      int actualTileW = tileWidth_;
      int actualTileH = tileHeight_;
      outer:
      for (Point t : tiles) {
         for (String chName : channelNames_) {
            HashMap<String, Object> axes = buildAxesForTile(t.y, t.x, chName);
            if (axes == null) {
               continue;
            }
            TaggedImage probe = storage_.getImage(axes, 0);  // always probe at full res
            if (probe != null && probe.pix != null) {
               int nPix;
               if (probe.pix instanceof short[]) {
                  nPix = ((short[]) probe.pix).length;
               } else if (probe.pix instanceof byte[]) {
                  int bpp = (probe.tags != null) ? probe.tags.optInt("BytesPerPixel", 1) : 1;
                  nPix = ((byte[]) probe.pix).length / bpp;
               } else {
                  continue;
               }
               if (nPix > 0) {
                  int tw = (probe.tags != null) ? probe.tags.optInt("Width", 0) : 0;
                  if (tw > 0 && nPix % tw == 0) {
                     actualTileW = tw;
                     actualTileH = nPix / tw;
                     // If the tile transform swaps axes, swap the dims to match
                     if (swapAxes) {
                        int tmp = actualTileW;
                        actualTileW = actualTileH;
                        actualTileH = tmp;
                     }
                     break outer;
                  }
               }
            }
         }
      }
      // Nominal grid step at full resolution; never derived from downsampled sizes, whose
      // rounding would shift every tile by up to alignScale pixels per grid step.
      final int fullStepX = Math.max(1, actualTileW - effectiveOverlapX);
      final int fullStepY = Math.max(1, actualTileH - effectiveOverlapY);

      List<TranslationResult> measured = computePairwiseTranslations(
              tiles, alignResLevel, dsOverlapX, dsOverlapY, alignScale, progress);

      // Count candidate pairs: each pair counted once (west+north neighbors only).
      int totalPairs = 0;
      for (Point t : tiles) {
         if (tiles.contains(new Point(t.x - 1, t.y)) && dsOverlapX > 0) {
            totalPairs++;
         }
         if (tiles.contains(new Point(t.x, t.y - 1)) && dsOverlapY > 0) {
            totalPairs++;
         }
      }

      // A miscalibrated pixel size or camera angle shifts every pair by the same amount, so
      // pairs are judged against the typical measured step, not against the nominal grid.
      final double[] hMeasured =
            medianDeviation(measured, true, fullStepX, fullStepY, alignScale);
      final double[] vMeasured =
            medianDeviation(measured, false, fullStepX, fullStepY, alignScale);
      final double[] hMed = hMeasured != null ? hMeasured : new double[] {0, 0};
      final double[] vMed = vMeasured != null ? vMeasured : new double[] {0, 0};
      final double hStepX = fullStepX + hMed[0];
      final double hStepY = hMed[1];
      final double vStepX = vMed[0];
      final double vStepY = fullStepY + vMed[1];
      List<TranslationResult> translations = new ArrayList<>();
      for (TranslationResult tr : measured) {
         double[] offset = pairOffset(tr, alignScale);
         double dev = tr.horizontal
               ? Math.hypot(offset[0] - hStepX, offset[1] - hStepY)
               : Math.hypot(offset[0] - vStepX, offset[1] - vStepY);
         if (maxDisplacementPx < 0 || dev <= maxDisplacementPx) {
            translations.add(tr);
         }
      }

      Map<Point, Point2D.Float> origins = propagateOrigins(tiles, translations, alignScale,
            hStepX, hStepY, vStepX, vStepY);

      double maxResidualPx = 0;
      for (TranslationResult tr : translations) {
         double[] offset = pairOffset(tr, alignScale);
         Point2D.Float from = origins.get(tr.from);
         Point2D.Float to = origins.get(tr.to);
         maxResidualPx = Math.max(maxResidualPx,
               Math.hypot(to.x - from.x - offset[0], to.y - from.y - offset[1]));
      }

      // Compute RMS deviation of aligned origins from nominal grid positions.
      double sumSqDev = 0;
      int nTiles = 0;
      for (Point t : tiles) {
         Point2D.Float o = origins.get(t);
         if (o != null) {
            float nomX = t.x * fullStepX;
            float nomY = t.y * fullStepY;
            float ddx = o.x - nomX;
            float ddy = o.y - nomY;
            sumSqDev += ddx * ddx + ddy * ddy;
            nTiles++;
         }
      }
      double rmsDevPx = nTiles > 0 ? Math.sqrt(sumSqDev / nTiles) : 0;

      String stats = String.format(
            "%d/%d pairs accepted (%d without a consistent correlation, %d over max"
            + " displacement), median shift H (%.1f, %.1f) V (%.1f, %.1f) px,"
            + " max seam residual %.1f px, RMS deviation from grid: %.2f px",
            translations.size(), totalPairs, totalPairs - measured.size(),
            measured.size() - translations.size(),
            hMed[0], hMed[1], vMed[0], vMed[1], maxResidualPx, rmsDevPx);
      lastStepCorrection_ = null;
      int hPairs = 0;
      for (TranslationResult tr : measured) {
         hPairs += tr.horizontal ? 1 : 0;
      }
      lastStepPairCounts_ = new int[] {hPairs, measured.size() - hPairs};
      if (hMeasured != null && vMeasured != null
            && hPairs >= MIN_PAIRS_FOR_CALIBRATION_HINT
            && measured.size() - hPairs >= MIN_PAIRS_FOR_CALIBRATION_HINT) {
         double[] c = {hStepX / fullStepX, vStepX / fullStepY,
                       hStepY / fullStepX, vStepY / fullStepY};
         double maxPx = Math.max(Math.hypot(hMed[0], hMed[1]), Math.hypot(vMed[0], vMed[1]));
         double maxFraction = Math.max(Math.max(Math.abs(c[0] - 1), Math.abs(c[3] - 1)),
               Math.max(Math.abs(c[1]), Math.abs(c[2])));
         if (maxPx > CALIBRATION_HINT_PX && maxFraction > CALIBRATION_HINT_FRACTION) {
            lastStepCorrection_ = c;
            stats += ". Neighbouring tiles are consistently offset from their stage"
                  + " positions; the pixel size (affine) calibration is probably off";
         }
      }
      lastAlignmentStats_ = stats;

      return origins;
   }

   private Set<Point> collectTiles() {
      Set<Point> result = new HashSet<>();
      for (HashMap<String, Object> stored : storage_.getAxesSet()) {
         if (!stored.containsKey(TiledDataProviderAPI.ROW_AXIS)
                 || !stored.containsKey(TiledDataProviderAPI.COL_AXIS)) {
            continue;
         }
         boolean matches = true;
         for (Map.Entry<String, Object> entry : baseAxes_.entrySet()) {
            Object storedVal = stored.get(entry.getKey());
            // Ignore axes absent from this stored entry (e.g. no z-axis in dataset)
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
            result.add(new Point(c, r)); // x=col, y=row
         }
      }
      return result;
   }

   /**
    * Loads a single tile as a float[] array (first available channel).
    * Returns null if no image is available.
    * Also fills tileDims[0]=width, tileDims[1]=height from the TaggedImage metadata.
    */
   private float[] loadTileGray(int row, int col, int resLevel, int[] tileDims) {
      for (String chName : channelNames_) {
         HashMap<String, Object> axes = buildAxesForTile(row, col, chName);
         if (axes == null) {
            continue;
         }
         TaggedImage ti = storage_.getImage(axes, resLevel);
         if (ti == null || ti.pix == null) {
            continue;
         }
         // "Width"/"Height" tags store full-resolution values; divide by scale.
         int scale = 1 << resLevel;
         int w = 0;
         int h = 0;
         if (ti.tags != null) {
            int wFull = ti.tags.optInt("Width", 0);
            int hFull = ti.tags.optInt("Height", 0);
            w = (wFull > 0) ? wFull / scale : 0;
            h = (hFull > 0) ? hFull / scale : 0;
         }
         float[] dst;
         int nPix;
         Object rawPix = ti.pix;
         if (rawPix instanceof short[]) {
            short[] src = (short[]) rawPix;
            nPix = src.length;
            // Fall back: derive from pixel count when tags are missing/wrong.
            if (w <= 0 || h <= 0 || w * h != nPix) {
               w = tileWidth_ / scale;
               if (w > 0 && nPix % w == 0) {
                  h = nPix / w;
               } else {
                  continue;
               }
            }
            // Apply per-tile orientation correction before strip extraction.
            if (tileTransformMirror_ || tileTransformRotation_ != 0) {
               Object[] xf = ImageTransformUtils.transformPixels(
                     src, w, h, tileTransformMirror_, tileTransformRotation_);
               src = (short[]) xf[0];
               w   = (Integer) xf[1];
               h   = (Integer) xf[2];
            }
            nPix = src.length;
            dst = new float[nPix];
            for (int i = 0; i < nPix; i++) {
               dst[i] = src[i] & 0xFFFF;
            }
         } else if (rawPix instanceof byte[]) {
            byte[] src = (byte[]) rawPix;
            int bpp = (ti.tags != null) ? ti.tags.optInt("BytesPerPixel", 1) : 1;
            if (bpp == 4) {
               // RGB32 (BGRA): apply correction, then convert to grayscale via luminance.
               nPix = src.length / 4;
               if (w <= 0 || h <= 0 || w * h != nPix) {
                  w = tileWidth_ / scale;
                  if (w > 0 && nPix % w == 0) {
                     h = nPix / w;
                  } else {
                     continue;
                  }
               }
               if (tileTransformMirror_ || tileTransformRotation_ != 0) {
                  Object[] xf = ImageTransformUtils.transformPixels(
                        src, w, h, 4, tileTransformMirror_, tileTransformRotation_);
                  src = (byte[]) xf[0];
                  w   = (Integer) xf[1];
                  h   = (Integer) xf[2];
               }
               nPix = src.length / 4;
               dst = new float[nPix];
               for (int i = 0; i < nPix; i++) {
                  // BGRA layout: byte 0=B, 1=G, 2=R, 3=A
                  float b = src[i * 4]     & 0xFF;
                  float g = src[i * 4 + 1] & 0xFF;
                  float r = src[i * 4 + 2] & 0xFF;
                  dst[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b;
               }
            } else {
               // 8-bit gray
               nPix = src.length;
               if (w <= 0 || h <= 0 || w * h != nPix) {
                  w = tileWidth_ / scale;
                  if (w > 0 && nPix % w == 0) {
                     h = nPix / w;
                  } else {
                     continue;
                  }
               }
               if (tileTransformMirror_ || tileTransformRotation_ != 0) {
                  Object[] xf = ImageTransformUtils.transformPixels(
                        src, w, h, tileTransformMirror_, tileTransformRotation_);
                  src = (byte[]) xf[0];
                  w   = (Integer) xf[1];
                  h   = (Integer) xf[2];
               }
               nPix = src.length;
               dst = new float[nPix];
               for (int i = 0; i < nPix; i++) {
                  dst[i] = src[i] & 0xFF;
               }
            }
         } else {
            continue;
         }
         tileDims[0] = w;
         tileDims[1] = h;
         return dst;
      }
      return null;
   }

   /**
    * Returns the next power of two >= n, capped at 4096 to keep FHT manageable.
    * Returns 0 if n <= 0.
    */
   private static int nextPow2(int n) {
      if (n <= 0) {
         return 0;
      }
      int p = 1;
      while (p < n && p < 4096) {
         p <<= 1;
      }
      return p;
   }

   /** Cache of Hann window arrays keyed by length. */
   private static final Map<Integer, double[]> HANN_CACHE = new ConcurrentHashMap<>();

   private static double[] hannWindow(int n) {
      return HANN_CACHE.computeIfAbsent(n, len -> {
         double[] w = new double[len];
         for (int i = 0; i < len; i++) {
            w[i] = 0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (len - 1)));
         }
         return w;
      });
   }

   /**
    * Cross-correlates two square image blocks using FHT (Fast Hartley Transform).
    *
    * <p>Blocks are square because FHT needs a square input, and padding a long strip to a
    * square lets the zero padding dominate the correlation.</p>
    *
    * @param side side length of both blocks, in pixels
    * @return float[] pixel data of the correlation map (padN x padN, after swapQuadrants),
    *         where padN is the next power-of-two >= side, or null if side is below 2
    */
   private static float[] crossCorrelateBlock(float[] pix1, float[] pix2, int side,
                                              int[] outSize) {
      // ImageJ's FHT rejects a 1x1 image, and one pixel carries no correlation signal.
      if (side < 2) {
         return null;
      }
      final int stripW = side;
      final int stripH = side;
      int padN = nextPow2(side);
      outSize[0] = padN;

      // Subtract mean, then apply a 2D Hann window before padding.
      // The Hann window tapers all edges smoothly to zero so that the padded
      // zeros don't create a hard discontinuity that dominates the correlation.
      double sum1 = 0;
      double sum2 = 0;
      int n = stripW * stripH;
      for (int i = 0; i < n; i++) {
         sum1 += pix1[i];
         sum2 += pix2[i];
      }
      float mean1 = (float) (sum1 / n);
      float mean2 = (float) (sum2 / n);

      // Hann window weights — cached by size since all pairs typically share dimensions.
      double[] hannX = hannWindow(stripW);
      double[] hannY = hannWindow(stripH);

      float[] zm1 = new float[n];
      float[] zm2 = new float[n];
      for (int y = 0; y < stripH; y++) {
         for (int x = 0; x < stripW; x++) {
            float w = (float) (hannY[y] * hannX[x]);
            int idx = y * stripW + x;
            zm1[idx] = (pix1[idx] - mean1) * w;
            zm2[idx] = (pix2[idx] - mean2) * w;
         }
      }

      // Copy windowed strips into padded square arrays
      float[] padded1 = new float[padN * padN];
      float[] padded2 = new float[padN * padN];
      for (int y = 0; y < stripH; y++) {
         System.arraycopy(zm1, y * stripW, padded1, y * padN, stripW);
         System.arraycopy(zm2, y * stripW, padded2, y * padN, stripW);
      }

      FloatProcessor proc1 = new FloatProcessor(padN, padN, padded1, null);
      FloatProcessor proc2 = new FloatProcessor(padN, padN, padded2, null);

      FHT h1 = new FHT(proc1);
      h1.transform();
      FHT h2 = new FHT(proc2);
      h2.transform();
      FHT corr = h1.conjugateMultiply(h2);
      corr.inverseTransform();
      corr.swapQuadrants();

      return (float[]) corr.getPixels();
   }

   /**
    * Finds the peak in the correlation map and returns the sub-pixel shift as a
    * float[2] {dx, dy}.  Quality is peak / RMS of the map.
    *
    * <p>The integer peak location is refined to sub-pixel accuracy using parabolic
    * interpolation along each axis through the three pixels centred on the peak.</p>
    *
    * <p>Shifts where the integer component equals -n/2 are on the FHT wrap-around
    * seam and are rejected (quality set to 0).</p>
    *
    * @param corrMap  Correlation map pixels (square, side = n), after swapQuadrants.
    * @param n        Side length (power of two).
    * @param quality  Output array of length 1; filled with peak / RMS ratio.
    * @return float[2] containing sub-pixel {dx, dy} shift.
    */
   private static float[] findPeak(float[] corrMap, int n, double[] quality) {
      int bestIdx = 0;
      float bestVal = corrMap[0];
      double sumSq = 0;
      for (int i = 0; i < corrMap.length; i++) {
         float v = corrMap[i];
         if (v > bestVal) {
            bestVal = v;
            bestIdx = i;
         }
         sumSq += (double) v * v;
      }
      double rms = Math.sqrt(sumSq / corrMap.length);
      quality[0] = (rms > 0) ? bestVal / rms : 0;

      int px = bestIdx % n;
      int py = bestIdx / n;
      // After swapQuadrants the DC (zero-shift) is at (n/2, n/2).
      int dx = px - n / 2;
      int dy = py - n / 2;
      // Reject the ambiguous wrap-around seam.
      if (Math.abs(dx) == n / 2 || Math.abs(dy) == n / 2) {
         quality[0] = 0;
         return new float[]{dx, dy};
      }

      // Sub-pixel refinement via parabolic interpolation along each axis.
      // For axis X: fit parabola through (px-1, v_left), (px, v_peak), (px+1, v_right).
      // Peak of parabola at: offset = 0.5 * (v_left - v_right) / (v_left - 2*v_peak + v_right)
      // Clamp neighbours rather than wrap — wrapping reads zero-padded FHT border cells
      // which produces an asymmetric parabola and biases the sub-pixel estimate.
      int pxL = Math.max(0, px - 1);
      int pxR = Math.min(n - 1, px + 1);
      int pyU = Math.max(0, py - 1);
      int pyD = Math.min(n - 1, py + 1);
      float vL = corrMap[py * n + pxL];
      float vR = corrMap[py * n + pxR];
      float vU = corrMap[pyU * n + px];
      float vD = corrMap[pyD * n + px];
      float denomX = vL - 2 * bestVal + vR;
      float denomY = vU - 2 * bestVal + vD;
      float subX = (denomX != 0) ? 0.5f * (vL - vR) / denomX : 0;
      float subY = (denomY != 0) ? 0.5f * (vU - vD) / denomY : 0;
      // Clamp sub-pixel offset to ±0.5 to avoid runaway extrapolation.
      subX = Math.max(-0.5f, Math.min(0.5f, subX));
      subY = Math.max(-0.5f, Math.min(0.5f, subY));

      return new float[]{dx + subX, dy + subY};
   }

   /**
    * Extracts a vertical strip (left or right edge) from a full tile pixel array.
    *
    * @param tilePix  Full tile pixels (tileW x tileH).
    * @param tileW    Tile width.
    * @param tileH    Tile height.
    * @param fromRight If true, take the rightmost stripW columns; otherwise leftmost.
    * @param stripW   Strip width.
    * @return float[] of size stripW x tileH.
    */
   private static float[] extractVerticalStrip(float[] tilePix, int tileW, int tileH,
                                                boolean fromRight, int stripW) {
      int startX = fromRight ? (tileW - stripW) : 0;
      float[] strip = new float[stripW * tileH];
      for (int y = 0; y < tileH; y++) {
         System.arraycopy(tilePix, y * tileW + startX, strip, y * stripW, stripW);
      }
      return strip;
   }

   /**
    * Extracts a horizontal strip (top or bottom edge) from a full tile pixel array.
    *
    * @param tilePix    Full tile pixels (tileW x tileH).
    * @param tileW      Tile width.
    * @param tileH      Tile height.
    * @param fromBottom If true, take the bottom stripH rows; otherwise topmost.
    * @param stripH     Strip height.
    * @return float[] of size tileW x stripH.
    */
   private static float[] extractHorizontalStrip(float[] tilePix, int tileW, int tileH,
                                                   boolean fromBottom, int stripH) {
      int startY = fromBottom ? (tileH - stripH) : 0;
      float[] strip = new float[tileW * stripH];
      System.arraycopy(tilePix, startY * tileW, strip, 0, tileW * stripH);
      return strip;
   }

   /** Cached tile: pixels + actual dimensions from image tags. */
   private static class TilePixels {
      final float[] pix;
      final int w;
      final int h;

      TilePixels(float[] pix, int w, int h) {
         this.pix = pix;
         this.w = w;
         this.h = h;
      }
   }

   private List<TranslationResult> computePairwiseTranslations(
           Set<Point> tiles, int resLevel,
           int dsOverlapX, int dsOverlapY, int scale,
           IntConsumer progress) {

      List<TranslationResult> results = new ArrayList<>();

      // Cache loaded tile pixels keyed by (col, row) Point.
      //
      // Memory: each pairwise comparison only needs the current tile plus its WEST
      // (same row, col-1) and NORTH (row-1, same col) neighbours. Iterating in
      // row-major order means at most the current row and the previous row are ever
      // live. We therefore evict every row older than the previous one as we advance,
      // bounding cache memory to ~2 rows of tiles instead of the whole grid (which for
      // a 1387-tile dataset at ~5 MB/tile was ~7 GB and caused OutOfMemoryError).
      Map<Point, TilePixels> pixCache = new HashMap<>();

      // Iterate row-major (row, then col) so the bounded cache always holds the needed
      // west/north neighbours.
      List<Point> ordered = new ArrayList<>(tiles);
      ordered.sort((a, b) -> a.y != b.y ? a.y - b.y : a.x - b.x);

      // Tiles are loaded on this thread; the correlations, which dominate, run on a pool.
      final int threads = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
      final ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
         Thread t = new Thread(r, "TileAligner-correlate");
         t.setDaemon(true);
         return t;
      });
      // Queued pairs hold their strips in memory, so loading may only run this far ahead.
      final int maxPending = 2 * threads;
      final ArrayDeque<Future<TranslationResult>> pending = new ArrayDeque<>();

      try {
         correlatePairs(tiles, ordered, pixCache, resLevel, dsOverlapX, dsOverlapY, scale,
               progress, pool, pending, results, maxPending);
         collect(pending, results, 0);
      } finally {
         pool.shutdownNow();
      }
      return results;
   }

   /** Waits for the oldest queued pairs until at most {@code keep} are left. */
   private static void collect(ArrayDeque<Future<TranslationResult>> pending,
                               List<TranslationResult> results, int keep) {
      while (pending.size() > keep) {
         try {
            TranslationResult tr = pending.poll().get();
            if (tr != null) {
               results.add(tr);
            }
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Tile alignment was interrupted", e);
         } catch (ExecutionException e) {
            // Rethrow errors as they are, so that callers still see an OutOfMemoryError.
            if (e.getCause() instanceof Error) {
               throw (Error) e.getCause();
            }
            throw new IllegalStateException("Tile alignment failed", e.getCause());
         }
      }
   }

   private void correlatePairs(
           Set<Point> tiles, List<Point> ordered, Map<Point, TilePixels> pixCache,
           int resLevel, int dsOverlapX, int dsOverlapY, int scale, IntConsumer progress,
           ExecutorService pool, ArrayDeque<Future<TranslationResult>> pending,
           List<TranslationResult> results, int maxPending) {
      int total = ordered.size();
      int done = 0;
      int lastRow = Integer.MIN_VALUE;
      for (Point tile : ordered) {
         progress.accept(total > 0 ? (done * 100 / total) : 0);
         done++;
         int col = tile.x;
         int row = tile.y;

         // Advanced to a new row: drop any cached tiles from rows older than the
         // previous one (row-2 and earlier) -- they can no longer be neighbours.
         if (row != lastRow) {
            final int keepFrom = row - 1;
            pixCache.keySet().removeIf(p -> p.y < keepFrom);
            lastRow = row;
         }

         TilePixels cur = getOrLoad(pixCache, row, col, resLevel);
         if (cur == null) {
            continue;
         }

         // --- Horizontal pair: current tile and its west neighbour (col-1) ---
         if (dsOverlapX > 0) {
            Point west = new Point(col - 1, row);
            if (tiles.contains(west)) {
               TilePixels westTile = getOrLoad(pixCache, row, col - 1, resLevel);
               if (westTile != null) {
                  // Use the smaller height so both strips have identical dimensions
                  int stripH = Math.min(cur.h, westTile.h);
                  int stripW = Math.min(dsOverlapX, Math.min(cur.w, westTile.w));
                  final float[] strip1 = extractVerticalStrip(westTile.pix, westTile.w,
                          stripH, true, stripW);
                  final float[] strip2 = extractVerticalStrip(cur.pix, cur.w, stripH,
                          false, stripW);
                  // Strips are the west tile's last and this tile's first stripW columns.
                  final float nomDx = (float) (westTile.w - stripW) * scale;
                  pending.add(pool.submit(() -> {
                     float[] m = measureStrip(strip1, strip2, stripW, stripH, true);
                     return m == null ? null : new TranslationResult(west, tile,
                           m[0], m[1], m[2], nomDx, 0f, true);
                  }));
                  collect(pending, results, maxPending);
               }
            }
         }

         // --- Vertical pair: current tile and its north neighbour (row-1) ---
         if (dsOverlapY > 0) {
            Point north = new Point(col, row - 1);
            if (tiles.contains(north)) {
               TilePixels northTile = getOrLoad(pixCache, row - 1, col, resLevel);
               if (northTile != null) {
                  // Use the smaller width so both strips have identical dimensions
                  int stripW = Math.min(cur.w, northTile.w);
                  int stripH = Math.min(dsOverlapY, Math.min(cur.h, northTile.h));
                  // Trim to common width if tiles differ
                  final float[] strip1 = trimStripWidth(extractHorizontalStrip(
                        northTile.pix, northTile.w, northTile.h, true, stripH),
                        northTile.w, stripH, stripW);
                  final float[] strip2 = trimStripWidth(extractHorizontalStrip(
                        cur.pix, cur.w, cur.h, false, stripH), cur.w, stripH, stripW);
                  final float nomDy = (float) (northTile.h - stripH) * scale;
                  pending.add(pool.submit(() -> {
                     float[] m = measureStrip(strip1, strip2, stripW, stripH, false);
                     return m == null ? null : new TranslationResult(north, tile,
                           m[0], m[1], m[2], 0f, nomDy, false);
                  }));
                  collect(pending, results, maxPending);
               }
            }
         }
      }
   }

   private static float[] trimStripWidth(float[] strip, int srcW, int h, int dstW) {
      if (srcW == dstW) {
         return strip;
      }
      float[] out = new float[dstW * h];
      for (int y = 0; y < h; y++) {
         System.arraycopy(strip, y * srcW, out, y * dstW, dstW);
      }
      return out;
   }

   private TilePixels getOrLoad(Map<Point, TilePixels> cache, int row, int col, int resLevel) {
      Point key = new Point(col, row);
      if (!cache.containsKey(key)) {
         int[] dims = new int[2];
         float[] pix = loadTileGray(row, col, resLevel, dims);
         cache.put(key, pix != null ? new TilePixels(pix, dims[0], dims[1]) : null);
      }
      return cache.get(key);
   }

   /**
    * Measures the shift between two overlap strips on square blocks spread along the seam.
    * Returns {dx, dy, number of agreeing blocks}, or null when the blocks do not agree.
    */
   private static float[] measureStrip(float[] pix1, float[] pix2, int stripW, int stripH,
                                       boolean horizontalPair) {
      final int side = Math.min(Math.min(stripW, stripH), MAX_BLOCK_SIDE);
      if (side < 2) {
         return null;
      }
      // The seam of a horizontal pair runs vertically, so its blocks are stacked along Y.
      final int longLen = horizontalPair ? stripH : stripW;
      final int nBlocks = Math.max(1, Math.min(MAX_BLOCKS, longLen / side));
      float[] dxs = new float[nBlocks];
      float[] dys = new float[nBlocks];
      int nValid = 0;
      float[] c1 = new float[side * side];
      float[] c2 = new float[side * side];
      int[] outSize = new int[1];
      double[] quality = new double[1];
      final int maxPrimary = (int) (side * MAX_SHIFT_FRACTION);
      for (int b = 0; b < nBlocks; b++) {
         int off = nBlocks == 1 ? 0 : (int) ((long) b * (longLen - side) / (nBlocks - 1));
         int offX = horizontalPair ? 0 : off;
         int offY = horizontalPair ? off : 0;
         for (int y = 0; y < side; y++) {
            System.arraycopy(pix1, (offY + y) * stripW + offX, c1, y * side, side);
            System.arraycopy(pix2, (offY + y) * stripW + offX, c2, y * side, side);
         }
         float[] corrMap = crossCorrelateBlock(c1, c2, side, outSize);
         if (corrMap == null) {
            continue;
         }
         float[] shift = findPeak(corrMap, outSize[0], quality);
         float primary = horizontalPair ? shift[0] : shift[1];
         if (quality[0] >= CORRELATION_THRESHOLD && Math.abs(primary) <= maxPrimary) {
            dxs[nValid] = shift[0];
            dys[nValid] = shift[1];
            nValid++;
         }
      }
      if (nValid == 0) {
         return null;
      }
      float medX = median(dxs, nValid);
      float medY = median(dys, nValid);
      double sumX = 0;
      double sumY = 0;
      int agree = 0;
      for (int i = 0; i < nValid; i++) {
         if (Math.abs(dxs[i] - medX) <= BLOCK_AGREE_PX
               && Math.abs(dys[i] - medY) <= BLOCK_AGREE_PX) {
            sumX += dxs[i];
            sumY += dys[i];
            agree++;
         }
      }
      // A single block cannot be told from a spurious peak when more blocks were available.
      if (agree < (nBlocks >= 2 ? 2 : 1)) {
         return null;
      }
      return new float[] {(float) (sumX / agree), (float) (sumY / agree), agree};
   }

   private static float median(float[] values, int count) {
      float[] sorted = Arrays.copyOf(values, count);
      Arrays.sort(sorted);
      return (count % 2 == 1) ? sorted[count / 2]
            : 0.5f * (sorted[count / 2 - 1] + sorted[count / 2]);
   }

   /** Full-resolution offset from -> to that this measurement stands for. */
   private static double[] pairOffset(TranslationResult tr, int scale) {
      return new double[] {tr.nomDx + tr.dx * scale, tr.nomDy + tr.dy * scale};
   }

   /**
    * Median deviation of the measured pair offsets from the nominal step in one direction.
    * Returns null when there are too few pairs to tell a trend from an outlier.
    */
   private static double[] medianDeviation(List<TranslationResult> translations,
                                           boolean horizontal, int fullStepX, int fullStepY,
                                           int scale) {
      float[] devX = new float[translations.size()];
      float[] devY = new float[translations.size()];
      int count = 0;
      for (TranslationResult tr : translations) {
         if (tr.horizontal != horizontal) {
            continue;
         }
         double[] offset = pairOffset(tr, scale);
         devX[count] = (float) (offset[0] - (horizontal ? fullStepX : 0));
         devY[count] = (float) (offset[1] - (horizontal ? 0 : fullStepY));
         count++;
      }
      if (count < MIN_PAIRS_FOR_MEDIAN) {
         return null;
      }
      return new double[] {median(devX, count), median(devY, count)};
   }

   private static String pairKey(Point from, boolean horizontal) {
      return from.x + "," + from.y + (horizontal ? "H" : "V");
   }

   /**
    * Globally optimises tile origins using weighted least squares.
    *
    * <p>Each accepted pairwise translation contributes one constraint:
    * {@code pos[to] - pos[from] = stripOffset + measuredShift * scale}. Neighbours without an
    * accepted translation are tied together at the typical step (hStep / vStep) with a low
    * weight, so a tile that could not be measured stays attached to its neighbours instead of
    * falling back to the nominal grid. The first tile is anchored, and the system is solved
    * independently for X and Y via the (sparse) normal equations.</p>
    *
    * <p>Results are at full resolution.</p>
    */
   private Map<Point, Point2D.Float> propagateOrigins(
           Set<Point> tiles, List<TranslationResult> translations, int scale,
           double hStepX, double hStepY, double vStepX, double vStepY) {

      List<Point> tileList = new ArrayList<>(tiles);
      tileList.sort((a, b) -> a.y != b.y ? a.y - b.y : a.x - b.x);
      Map<Point, Integer> idx = new HashMap<>();
      for (int i = 0; i < tileList.size(); i++) {
         idx.put(tileList.get(i), i);
      }
      int n = tileList.size();

      // Where each tile would sit if every step were the typical one.
      double[] latX = new double[n];
      double[] latY = new double[n];
      for (int i = 0; i < n; i++) {
         Point t = tileList.get(i);
         latX[i] = t.x * hStepX + t.y * vStepX;
         latY[i] = t.x * hStepY + t.y * vStepY;
      }

      // The system is a diagonal plus one weighted entry per tile pair, kept sparse so that
      // memory and time grow with the number of tiles rather than with its square or cube.
      final PairSystem sys = new PairSystem(n, translations.size() + 2 * n);

      final double anchorWeight = 1e6;
      sys.addPull(0, latX[0], latY[0], anchorWeight);

      // Weak pull keeps the matrix non-singular for tiles with no neighbours at all.
      final double regWeight = 1e-3;
      for (int i = 0; i < n; i++) {
         sys.addPull(i, latX[i], latY[i], regWeight);
      }

      Set<String> measured = new HashSet<>();
      for (TranslationResult tr : translations) {
         measured.add(pairKey(tr.from, tr.horizontal));
         double[] offset = pairOffset(tr, scale);
         sys.addPair(idx.get(tr.from), idx.get(tr.to), offset[0], offset[1], tr.weight);
      }
      for (Point t : tileList) {
         Point east = new Point(t.x + 1, t.y);
         if (tiles.contains(east) && !measured.contains(pairKey(t, true))) {
            sys.addPair(idx.get(t), idx.get(east), hStepX, hStepY, FALLBACK_WEIGHT);
         }
         Point south = new Point(t.x, t.y + 1);
         if (tiles.contains(south) && !measured.contains(pairKey(t, false))) {
            sys.addPair(idx.get(t), idx.get(south), vStepX, vStepY, FALLBACK_WEIGHT);
         }
      }

      double[] solX = sys.solve(sys.rhsX, latX);
      double[] solY = sys.solve(sys.rhsY, latY);

      Map<Point, Point2D.Float> origins = new HashMap<>();
      for (int i = 0; i < n; i++) {
         origins.put(tileList.get(i), new Point2D.Float((float) solX[i], (float) solY[i]));
      }
      return origins;
   }

   /**
    * The normal equations of the placement problem: a symmetric positive-definite matrix made
    * of a diagonal plus one off-diagonal entry per tile pair, with a right-hand side for x
    * and for y.
    */
   static final class PairSystem {
      private static final double TOLERANCE = 1e-12;

      final double[] rhsX;
      final double[] rhsY;
      private final double[] diag_;
      private final int[] from_;
      private final int[] to_;
      private final double[] weight_;
      private int pairs_ = 0;

      PairSystem(int n, int maxPairs) {
         rhsX = new double[n];
         rhsY = new double[n];
         diag_ = new double[n];
         from_ = new int[maxPairs];
         to_ = new int[maxPairs];
         weight_ = new double[maxPairs];
      }

      /** Adds the constraint pos[i] = (x, y) with weight w. */
      void addPull(int i, double x, double y, double w) {
         diag_[i] += w;
         rhsX[i] += w * x;
         rhsY[i] += w * y;
      }

      /** Adds the constraint pos[to] - pos[from] = (bx, by) with weight w. */
      void addPair(int from, int to, double bx, double by, double w) {
         diag_[from] += w;
         diag_[to] += w;
         from_[pairs_] = from;
         to_[pairs_] = to;
         weight_[pairs_] = w;
         pairs_++;
         rhsX[from] -= w * bx;
         rhsX[to] += w * bx;
         rhsY[from] -= w * by;
         rhsY[to] += w * by;
      }

      private void multiply(double[] x, double[] out) {
         for (int i = 0; i < out.length; i++) {
            out[i] = diag_[i] * x[i];
         }
         for (int k = 0; k < pairs_; k++) {
            out[from_[k]] -= weight_[k] * x[to_[k]];
            out[to_[k]] -= weight_[k] * x[from_[k]];
         }
      }

      /**
       * Solves the system for one right-hand side by conjugate gradients, preconditioned
       * with the diagonal so that the heavy anchor weight does not slow convergence.
       *
       * @param rhs right-hand side
       * @param start first guess; the closer, the fewer iterations
       * @return the solution
       */
      double[] solve(double[] rhs, double[] start) {
         final int n = rhs.length;
         final double[] x = start.clone();
         final double[] r = new double[n];
         final double[] z = new double[n];
         final double[] ap = new double[n];
         multiply(x, ap);
         double rz = 0;
         for (int i = 0; i < n; i++) {
            r[i] = rhs[i] - ap[i];
            z[i] = r[i] / diag_[i];
            rz += r[i] * z[i];
         }
         final double[] p = z.clone();
         final double target = TOLERANCE * TOLERANCE * rz;
         final int maxIterations = Math.max(1000, 10 * n);
         for (int iter = 0; iter < maxIterations && rz > target && rz > 0; iter++) {
            multiply(p, ap);
            double pap = 0;
            for (int i = 0; i < n; i++) {
               pap += p[i] * ap[i];
            }
            if (!(pap > 0)) {
               break;
            }
            final double alpha = rz / pap;
            double rzNext = 0;
            for (int i = 0; i < n; i++) {
               x[i] += alpha * p[i];
               r[i] -= alpha * ap[i];
               z[i] = r[i] / diag_[i];
               rzNext += r[i] * z[i];
            }
            final double beta = rzNext / rz;
            rz = rzNext;
            for (int i = 0; i < n; i++) {
               p[i] = z[i] + beta * p[i];
            }
         }
         return x;
      }
   }

   /** Copies the axes of a stored image of this channel and points them at the given tile. */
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
         if (!stored.containsKey(TiledDataProviderAPI.ROW_AXIS)
                 || !stored.containsKey(TiledDataProviderAPI.COL_AXIS)) {
            continue;
         }
         boolean matches = true;
         for (Map.Entry<String, Object> entry : baseAxes_.entrySet()) {
            Object storedVal = stored.get(entry.getKey());
            // Ignore axes absent from this stored entry (e.g. no z-axis in dataset)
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

}
