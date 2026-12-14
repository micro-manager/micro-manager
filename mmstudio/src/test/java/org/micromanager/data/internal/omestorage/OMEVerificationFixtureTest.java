package org.micromanager.data.internal.omestorage;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.junit.Test;
import org.micromanager.data.Coords;
import org.micromanager.data.Metadata;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.data.internal.DefaultCoords;
import org.micromanager.data.internal.DefaultDatastore;
import org.micromanager.data.internal.DefaultImage;
import org.micromanager.data.internal.DefaultMetadata;
import org.micromanager.data.internal.DefaultSummaryMetadata;

/**
 * Writes fixture datasets through the OME-Zarr and OME-BigTIFF Storages, for
 * {@code mmstudio/src/test/python/verify_ome_fixtures.py} to read back with software that does
 * not share any code with Micro-Manager (zarr-python and tifffile).
 *
 * <p>The other tests of these Storages write and read with the same libraries, which shows
 * that the Storages are consistent with themselves, but not that other software can read what
 * they write. This test only fails when writing fails; the verdict comes from the script.
 *
 * <p>The fixtures are written to the directory named by the system property
 * {@code mm.ome.fixtures}, or to {@code build/ome-fixtures} in the working directory. Each
 * fixture is a Micro-Manager dataset directory, as created for an acquisition.
 *
 * <p>Sizes, metadata values and the pixel formula are duplicated in the script; keep the two
 * in step.
 */
public class OMEVerificationFixtureTest {

   private static final int WIDTH = 96;
   private static final int HEIGHT = 64;
   private static final int NUM_TIMEPOINTS = 2;
   private static final int NUM_CHANNELS = 2;
   private static final int NUM_SLICES = 3;
   private static final int NUM_POSITIONS = 3;
   private static final double PIXEL_SIZE_UM = 0.325;
   private static final double Z_STEP_UM = 0.5;
   private static final double INTERVAL_MS = 2000.0;
   private static final int BIT_DEPTH = 12;

   private static File fixtureRoot() {
      return new File(System.getProperty("mm.ome.fixtures", "build/ome-fixtures"))
            .getAbsoluteFile();
   }

   /**
    * Returns the (emptied) dataset directory for the fixture with the given name.
    */
   private static String fixtureDir(String name) throws IOException {
      File dir = new File(fixtureRoot(), name);
      if (dir.exists()) {
         try (Stream<Path> paths = Files.walk(dir.toPath())) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
         }
      }
      return dir.getPath();
   }

   private static OMEStorageAdapter createStorage(boolean zarr, DefaultDatastore store,
                                                  String dir) throws IOException {
      OMEStorageAdapter storage = zarr ? new OMEZarrAdapter(store, dir, true)
            : new OMEBigTiffAdapter(store, dir, true);
      store.setStorage(storage);
      return storage;
   }

   private static SummaryMetadata summary(int numPositions) {
      return new DefaultSummaryMetadata.Builder()
            .channelNames("DAPI", "FITC")
            .zStepUm(Z_STEP_UM)
            .waitInterval(INTERVAL_MS)
            .axisOrder(Coords.TIME_POINT, Coords.STAGE_POSITION, Coords.Z_SLICE,
                  Coords.CHANNEL)
            .intendedDimensions(new DefaultCoords.Builder()
                  .timePoint(NUM_TIMEPOINTS).stagePosition(numPositions)
                  .zSlice(NUM_SLICES).channel(NUM_CHANNELS).build())
            .build();
   }

   private static Metadata metadata() {
      return new DefaultMetadata.Builder().pixelSizeUm(PIXEL_SIZE_UM).bitDepth(BIT_DEPTH)
            .build();
   }

   /** Pixel (x, y) of the plane at the given coordinates. */
   private static int pixelValue(int x, int y, int p, int t, int c, int z) {
      return x + y + 1000 * p + 100 * t + 10 * c + z;
   }

   /**
    * A multi-dimensional acquisition of 16-bit images, with images arriving in the order in
    * which an acquisition delivers them (position, then time, then z, then channel).
    */
   private static void writeGray16(boolean zarr, String name, int numPositions)
         throws IOException {
      DefaultDatastore store = new DefaultDatastore(null);
      final OMEStorageAdapter storage = createStorage(zarr, store, fixtureDir(name));
      store.setSummaryMetadata(summary(numPositions));
      for (int p = 0; p < numPositions; p++) {
         for (int t = 0; t < NUM_TIMEPOINTS; t++) {
            for (int z = 0; z < NUM_SLICES; z++) {
               for (int c = 0; c < NUM_CHANNELS; c++) {
                  short[] pixels = new short[WIDTH * HEIGHT];
                  for (int y = 0; y < HEIGHT; y++) {
                     for (int x = 0; x < WIDTH; x++) {
                        pixels[y * WIDTH + x] = (short) pixelValue(x, y, p, t, c, z);
                     }
                  }
                  Coords coords = new DefaultCoords.Builder()
                        .stagePosition(p).timePoint(t).channel(c).zSlice(z).build();
                  store.putImage(new DefaultImage(pixels, WIDTH, HEIGHT, 2, 1, coords,
                        metadata()));
               }
            }
         }
      }
      store.freeze();
      storage.close();
   }

   /**
    * A single 8-bit image without summary metadata, as from "Save As" of a snapped image.
    */
   private static void writeGray8(boolean zarr, String name) throws IOException {
      byte[] pixels = new byte[WIDTH * HEIGHT];
      for (int y = 0; y < HEIGHT; y++) {
         for (int x = 0; x < WIDTH; x++) {
            pixels[y * WIDTH + x] = (byte) pixelValue(x, y, 0, 0, 0, 0);
         }
      }
      DefaultDatastore store = new DefaultDatastore(null);
      OMEStorageAdapter storage = createStorage(zarr, store, fixtureDir(name));
      store.putImage(new DefaultImage(pixels, WIDTH, HEIGHT, 1, 1,
            new DefaultCoords.Builder().build(), new DefaultMetadata.Builder().build()));
      store.freeze();
      storage.close();
   }

   /**
    * Two time points of 32-bit floating point images, as produced by image processing. The
    * values are ones that an integer type could not hold: negative and fractional.
    */
   private static void writeGray32(boolean zarr, String name) throws IOException {
      DefaultDatastore store = new DefaultDatastore(null);
      OMEStorageAdapter storage = createStorage(zarr, store, fixtureDir(name));
      for (int t = 0; t < NUM_TIMEPOINTS; t++) {
         float[] pixels = new float[WIDTH * HEIGHT];
         for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
               pixels[y * WIDTH + x] = 0.5f * x - 0.25f * y + 1000.5f * t;
            }
         }
         store.putImage(new DefaultImage(pixels, WIDTH, HEIGHT, 4, 1,
               new DefaultCoords.Builder().timePoint(t).build(),
               new DefaultMetadata.Builder().pixelSizeUm(PIXEL_SIZE_UM).build()));
      }
      store.freeze();
      storage.close();
   }

   /**
    * Two time points of RGB images. Micro-Manager holds these as 4 bytes per pixel: blue,
    * green, red, unused.
    */
   private static void writeRgb(String name) throws IOException {
      DefaultDatastore store = new DefaultDatastore(null);
      OMEStorageAdapter storage = createStorage(false, store, fixtureDir(name));
      for (int t = 0; t < NUM_TIMEPOINTS; t++) {
         byte[] pixels = new byte[WIDTH * HEIGHT * 4];
         for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
               int i = 4 * (y * WIDTH + x);
               pixels[i] = (byte) x;                  // blue
               pixels[i + 1] = (byte) (y + 10 * t);   // green
               pixels[i + 2] = (byte) (x + y);        // red
            }
         }
         store.putImage(new DefaultImage(pixels, WIDTH, HEIGHT, 4, 3,
               new DefaultCoords.Builder().timePoint(t).build(),
               new DefaultMetadata.Builder().pixelSizeUm(PIXEL_SIZE_UM).build()));
      }
      store.freeze();
      storage.close();
   }

   @Test
   public void writeZarrFixtures() throws IOException {
      writeGray16(true, "zarr-single", 1);
      writeGray16(true, "zarr-multi", NUM_POSITIONS);
      writeGray8(true, "zarr-gray8");
      writeGray32(true, "zarr-float32");
      System.out.println("OME-Zarr fixtures written to " + fixtureRoot());
   }

   @Test
   public void writeBigTiffFixtures() throws IOException {
      writeGray16(false, "bigtiff-single", 1);
      writeGray16(false, "bigtiff-multi", NUM_POSITIONS);
      writeGray8(false, "bigtiff-gray8");
      writeGray32(false, "bigtiff-float32");
      writeRgb("bigtiff-rgb");
      System.out.println("OME-BigTIFF fixtures written to " + fixtureRoot());
   }
}
