package org.micromanager.exporttiles;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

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
 * the tiles were cut: on the nominal grid (also when alignment runs on downsampled tiles whose
 * size and overlap do not divide evenly), and on a grid whose every step is off by the same
 * amount, as happens when the pixel size calibration is slightly wrong.
 */
public class TileAlignerTest {

   /** Where the tiles of a synthetic dataset are cut from the scene. */
   private static final class Grid {
      int tile = 256;
      int overlap = 51;
      int cols = 3;
      int rows = 3;
      // Extra offset, beyond the nominal step, of every tile per column and per row.
      int colDx;
      int colDy;
      int rowDx;
      int rowDy;
      int margin;
      // Optional tile without any image content.
      Point blank;
      // Optional tile cut away from where the pattern above puts it.
      Point moved;
      int movedDx;
      int movedDy;

      int step() {
         return tile - overlap;
      }

      int latticeX(int col, int row) {
         return col * (step() + colDx) + row * rowDx;
      }

      int latticeY(int col, int row) {
         return col * colDy + row * (step() + rowDy);
      }

      boolean isMoved(int col, int row) {
         return moved != null && moved.x == col && moved.y == row;
      }

      int cutX(int col, int row) {
         return latticeX(col, row) + (isMoved(col, row) ? movedDx : 0);
      }

      int cutY(int col, int row) {
         return latticeY(col, row) + (isMoved(col, row) ? movedDy : 0);
      }

      int sceneWidth() {
         return 2 * margin + (cols - 1) * (step() + Math.abs(colDx))
               + (rows - 1) * Math.abs(rowDx) + tile;
      }

      int sceneHeight() {
         return 2 * margin + (rows - 1) * (step() + Math.abs(rowDy))
               + (cols - 1) * Math.abs(colDy) + tile;
      }
   }

   /** A grid whose steps are consistently off, far enough to add up to more than 30 px. */
   private static Grid skewedGrid() {
      Grid grid = new Grid();
      grid.tile = 384;
      grid.overlap = 96;
      grid.cols = 5;
      grid.rows = 4;
      grid.colDx = 6;
      grid.colDy = 10;
      grid.rowDx = -9;
      grid.rowDy = 2;
      grid.margin = 64;
      return grid;
   }

   /** Smoothed noise: enough texture to correlate on, smooth enough to survive downsampling. */
   private static float[] scene(int width, int height) {
      Random random = new Random(42);
      float[] noise = new float[width * height];
      for (int i = 0; i < noise.length; i++) {
         noise[i] = random.nextFloat();
      }
      float[] smooth = new float[width * height];
      int radius = 4;
      for (int y = 0; y < height; y++) {
         for (int x = 0; x < width; x++) {
            float sum = 0;
            int count = 0;
            for (int dy = -radius; dy <= radius; dy++) {
               for (int dx = -radius; dx <= radius; dx++) {
                  int yy = y + dy;
                  int xx = x + dx;
                  if (yy >= 0 && yy < height && xx >= 0 && xx < width) {
                     sum += noise[yy * width + xx];
                     count++;
                  }
               }
            }
            smooth[y * width + x] = sum / count;
         }
      }
      return smooth;
   }

   /** Cuts tile (col, row) from the scene and block-averages it down to the given level. */
   private static short[] tile(float[] scene, Grid grid, int col, int row, int level) {
      int scale = 1 << level;
      int size = grid.tile / scale;
      short[] pix = new short[size * size];
      if (grid.blank != null && grid.blank.x == col && grid.blank.y == row) {
         return pix;
      }
      int sceneWidth = grid.sceneWidth();
      // Negative per-row or per-column offsets must not run off the scene.
      int x0 = grid.margin + (grid.rows - 1) * Math.max(0, -grid.rowDx) + grid.cutX(col, row);
      int y0 = grid.margin + (grid.cols - 1) * Math.max(0, -grid.colDy) + grid.cutY(col, row);
      for (int y = 0; y < size; y++) {
         for (int x = 0; x < size; x++) {
            float sum = 0;
            for (int dy = 0; dy < scale; dy++) {
               for (int dx = 0; dx < scale; dx++) {
                  int sy = y0 + y * scale + dy;
                  int sx = x0 + x * scale + dx;
                  sum += scene[sy * sceneWidth + sx];
               }
            }
            pix[y * size + x] = (short) Math.round(20000f * sum / (scale * scale));
         }
      }
      return pix;
   }

   private static TiledDataProviderAPI storage(final Grid grid, final int numLevels) {
      final float[] scene = scene(grid.sceneWidth(), grid.sceneHeight());
      final Set<HashMap<String, Object>> axesSet = new HashSet<>();
      for (int row = 0; row < grid.rows; row++) {
         for (int col = 0; col < grid.cols; col++) {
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
                  tags.put("Width", grid.tile);
                  tags.put("Height", grid.tile);
                  return new TaggedImage(tile(scene, grid,
                        ((Number) axes.get(TiledDataProviderAPI.COL_AXIS)).intValue(),
                        ((Number) axes.get(TiledDataProviderAPI.ROW_AXIS)).intValue(),
                        level), tags);
               }
               throw new UnsupportedOperationException(name);
            });
   }

   /**
    * Aligns the grid and checks every origin. The moved tile, if any, is expected where it was
    * cut when {@code followMoved} is set, and on the regular pattern otherwise.
    */
   private static TileAligner assertOrigins(Grid grid, int numLevels, int maxDisplacementPx,
                                            boolean followMoved, double tolerancePx)
         throws Exception {
      JSONObject summary = new JSONObject();
      summary.put("Width", grid.tile);
      summary.put("Height", grid.tile);
      summary.put("GridPixelOverlapX", grid.overlap);
      summary.put("GridPixelOverlapY", grid.overlap);
      TileAligner aligner = new TileAligner(storage(grid, numLevels),
            new HashMap<String, Object>(), Collections.<String>singletonList(null), summary);
      Map<Point, Point2D.Float> origins =
            aligner.computeAlignedOrigins(0, maxDisplacementPx, pct -> { });
      assertNotNull(aligner.getLastAlignmentStats(), origins);
      assertEquals(grid.cols * grid.rows, origins.size());
      for (Map.Entry<Point, Point2D.Float> e : origins.entrySet()) {
         int col = e.getKey().x;
         int row = e.getKey().y;
         String where = "tile " + e.getKey() + " (" + aligner.getLastAlignmentStats() + ")";
         int expectedX = followMoved ? grid.cutX(col, row) : grid.latticeX(col, row);
         int expectedY = followMoved ? grid.cutY(col, row) : grid.latticeY(col, row);
         assertEquals(where, expectedX, e.getValue().x, tolerancePx);
         assertEquals(where, expectedY, e.getValue().y, tolerancePx);
      }
      return aligner;
   }

   @Test
   public void fullResolutionAlignmentRecoversTheGrid() throws Exception {
      TileAligner aligner = assertOrigins(new Grid(), 1, -1, true, 0.5);
      assertNull(aligner.getLastStepCorrection());
   }

   @Test
   public void downsampledAlignmentRecoversTheGrid() throws Exception {
      // At 4x, (256 - 51) / 4 and 256 / 4 - 51 / 4 round differently (51 vs 52).
      assertOrigins(new Grid(), 3, -1, true, 2.0);
   }

   @Test
   public void consistentOffsetIsFollowedBeyondMaxDisplacement() throws Exception {
      // The far corner sits about 70 px off the nominal grid, well past the 30 px limit.
      Grid grid = skewedGrid();
      double[] c = assertOrigins(grid, 1, 30, true, 1.0).getLastStepCorrection();
      assertNotNull(c);
      double step = grid.step();
      assertEquals((step + grid.colDx) / step, c[0], 0.002);
      assertEquals(grid.rowDx / step, c[1], 0.002);
      assertEquals(grid.colDy / step, c[2], 0.002);
      assertEquals((step + grid.rowDy) / step, c[3], 0.002);
   }

   @Test
   public void fewPairsFollowTheOffsetWithoutQuestioningTheCalibration() throws Exception {
      // 3 x 3 tiles give 6 pairs per direction: enough to align, too few for the hint.
      Grid grid = skewedGrid();
      grid.cols = 3;
      grid.rows = 3;
      TileAligner aligner = assertOrigins(grid, 1, 30, true, 1.0);
      assertNull(aligner.getLastStepCorrection());
      assertEquals(6, aligner.getLastStepPairCounts()[0]);
      assertEquals(6, aligner.getLastStepPairCounts()[1]);
   }

   @Test
   public void blankTileStaysOneTypicalStepFromItsNeighbours() throws Exception {
      Grid grid = skewedGrid();
      grid.blank = new Point(2, 1);
      assertOrigins(grid, 1, 30, true, 1.5);
   }

   @Test
   public void displacedTileIsFollowedWithoutMaxDisplacement() throws Exception {
      Grid grid = skewedGrid();
      grid.moved = new Point(2, 1);
      grid.movedDx = 14;
      grid.movedDy = 12;
      assertOrigins(grid, 1, -1, true, 1.0);
   }

   @Test
   public void displacedTileIsHeldAtTheTypicalStepByMaxDisplacement() throws Exception {
      Grid grid = skewedGrid();
      grid.moved = new Point(2, 1);
      grid.movedDx = 14;
      grid.movedDy = 12;
      assertOrigins(grid, 1, 8, false, 1.5);
   }

   /** Solves a dense system by Gaussian elimination with partial pivoting. */
   private static double[] solveDense(double[][] a, double[] b) {
      int n = b.length;
      for (int col = 0; col < n; col++) {
         int pivot = col;
         for (int row = col + 1; row < n; row++) {
            if (Math.abs(a[row][col]) > Math.abs(a[pivot][col])) {
               pivot = row;
            }
         }
         double[] tmpRow = a[col];
         a[col] = a[pivot];
         a[pivot] = tmpRow;
         double tmp = b[col];
         b[col] = b[pivot];
         b[pivot] = tmp;
         for (int row = col + 1; row < n; row++) {
            double factor = a[row][col] / a[col][col];
            for (int k = col; k < n; k++) {
               a[row][k] -= factor * a[col][k];
            }
            b[row] -= factor * b[col];
         }
      }
      double[] x = new double[n];
      for (int i = n - 1; i >= 0; i--) {
         double sum = b[i];
         for (int j = i + 1; j < n; j++) {
            sum -= a[i][j] * x[j];
         }
         x[i] = sum / a[i][i];
      }
      return x;
   }

   /**
    * Builds the placement system of a cols x rows grid with noisy steps and random weights,
    * leaving the last column unconnected; fills the dense copy when one is given.
    */
   private static TileAligner.PairSystem gridSystem(int cols, int rows, double[][] dense,
                                                    double[] start) {
      Random rnd = new Random(11);
      int n = cols * rows;
      TileAligner.PairSystem sys = new TileAligner.PairSystem(n, 2 * n);
      for (int i = 0; i < n; i++) {
         start[i] = (i % cols) * 100.0;
         double w = i == 0 ? 1e6 : 1e-3;
         sys.addPull(i, start[i], 0, w);
         if (dense != null) {
            dense[i][i] += w;
         }
      }
      for (int row = 0; row < rows; row++) {
         for (int col = 0; col < cols; col++) {
            int i = row * cols + col;
            int[] neighbours = {col + 2 < cols ? i + 1 : -1, row + 1 < rows ? i + cols : -1};
            for (int j : neighbours) {
               if (j < 0) {
                  continue;
               }
               double w = rnd.nextInt(3) == 0 ? 2 : 10 + 90 * rnd.nextDouble();
               double step = (j == i + 1 ? 100 : 0) + 6 * rnd.nextDouble() - 3;
               sys.addPair(i, j, step, 0, w);
               if (dense != null) {
                  dense[i][i] += w;
                  dense[j][j] += w;
                  dense[i][j] -= w;
                  dense[j][i] -= w;
               }
            }
         }
      }
      return sys;
   }

   @Test
   public void sparseSolverMatchesDenseElimination() {
      int cols = 12;
      int rows = 9;
      double[][] dense = new double[cols * rows][cols * rows];
      double[] start = new double[cols * rows];
      TileAligner.PairSystem sys = gridSystem(cols, rows, dense, start);
      double[] expected = solveDense(dense, sys.rhsX.clone());
      double[] actual = sys.solve(sys.rhsX, start);
      for (int i = 0; i < expected.length; i++) {
         assertEquals("tile " + i, expected[i], actual[i], 1e-4);
      }
   }

   @Test
   public void sparseSolverHandlesTenThousandTiles() {
      int cols = 100;
      int rows = 100;
      double[] start = new double[cols * rows];
      TileAligner.PairSystem sys = gridSystem(cols, rows, null, start);
      long t0 = System.currentTimeMillis();
      double[] x = sys.solve(sys.rhsX, start);
      assertEquals(0.0, x[0], 1e-3);
      // Each step is 100 +- 3, so the far corner cannot be far from 98 steps of 100.
      assertEquals(9800.0, x[cols * rows - 2], 300.0);
      org.junit.Assert.assertTrue("took " + (System.currentTimeMillis() - t0) + " ms",
            System.currentTimeMillis() - t0 < 20000);
   }
}
