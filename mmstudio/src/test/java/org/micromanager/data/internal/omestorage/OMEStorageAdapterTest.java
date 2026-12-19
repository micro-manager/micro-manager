package org.micromanager.data.internal.omestorage;

import com.google.common.io.Files;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import org.junit.Assert;
import org.junit.Test;
import org.micromanager.data.Coords;
import org.micromanager.data.Image;
import org.micromanager.data.Metadata;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.data.internal.DefaultCoords;
import org.micromanager.data.internal.DefaultDatastore;
import org.micromanager.data.internal.DefaultImage;
import org.micromanager.data.internal.DefaultMetadata;
import org.micromanager.data.internal.DefaultSummaryMetadata;

/**
 * Tests saving and loading of data through the OME-Zarr and OME-BigTIFF Storages.
 */
public class OMEStorageAdapterTest {

   private static final int WIDTH = 64;
   private static final int HEIGHT = 48;
   private static final int NUM_TIMEPOINTS = 2;
   private static final int NUM_CHANNELS = 2;
   private static final int NUM_SLICES = 3;
   private static final double PIXEL_SIZE_UM = 0.65;

   private enum Format {
      ZARR(".ome.zarr"),
      BIGTIFF(".ome.tiff");

      final String suffix;

      Format(String suffix) {
         this.suffix = suffix;
      }
   }

   private static OMEStorageAdapter createStorage(Format format, DefaultDatastore store,
                                                  String dir, boolean amInWriteMode)
         throws IOException {
      OMEStorageAdapter storage = format == Format.ZARR
            ? new OMEZarrAdapter(store, dir, amInWriteMode)
            : new OMEBigTiffAdapter(store, dir, amInWriteMode);
      store.setStorage(storage);
      return storage;
   }

   private static boolean isDatastoreDataSet(Format format, String dir) {
      return format == Format.ZARR ? OMEZarrAdapter.isDatastoreDataSet(dir)
            : OMEBigTiffAdapter.isDatastoreDataSet(dir);
   }

   private static short[] gray16Pixels(int seed) {
      short[] pixels = new short[WIDTH * HEIGHT];
      for (int i = 0; i < pixels.length; i++) {
         pixels[i] = (short) (i + 1000 * seed);
      }
      return pixels;
   }

   private static Metadata metadata() {
      return new DefaultMetadata.Builder().pixelSizeUm(PIXEL_SIZE_UM).bitDepth(12).build();
   }

   private static SummaryMetadata summary(int numPositions) {
      return new DefaultSummaryMetadata.Builder()
            .channelNames("DAPI", "FITC")
            .zStepUm(0.5)
            .waitInterval(1000.0)
            .axisOrder(Coords.TIME_POINT, Coords.STAGE_POSITION, Coords.Z_SLICE,
                  Coords.CHANNEL)
            .intendedDimensions(new DefaultCoords.Builder()
                  .timePoint(NUM_TIMEPOINTS).stagePosition(numPositions)
                  .zSlice(NUM_SLICES).channel(NUM_CHANNELS).build())
            .build();
   }

   private static int seedFor(int p, int t, int c, int z) {
      return ((p * NUM_TIMEPOINTS + t) * NUM_CHANNELS + c) * NUM_SLICES + z;
   }

   private static String writeGray16(Format format, String name, int numPositions)
         throws IOException {
      String dir = new File(Files.createTempDir(), name).getPath();
      DefaultDatastore store = new DefaultDatastore(null);
      final OMEStorageAdapter storage = createStorage(format, store, dir, true);
      store.setSummaryMetadata(summary(numPositions));
      for (int p = 0; p < numPositions; p++) {
         for (int t = 0; t < NUM_TIMEPOINTS; t++) {
            for (int c = 0; c < NUM_CHANNELS; c++) {
               for (int z = 0; z < NUM_SLICES; z++) {
                  Coords coords = new DefaultCoords.Builder()
                        .stagePosition(p).timePoint(t).channel(c).zSlice(z).build();
                  Image image = new DefaultImage(gray16Pixels(seedFor(p, t, c, z)), WIDTH,
                        HEIGHT, 2, 1, coords, metadata());
                  store.putImage(image);
                  // Images must be readable as soon as they are stored.
                  Assert.assertTrue(store.hasImage(coords));
               }
            }
         }
      }
      store.freeze();
      storage.close();
      return dir;
   }

   private static void checkGray16(Format format, String dir, String dirToOpen,
                                   int numPositions) throws IOException {
      DefaultDatastore store = new DefaultDatastore(null);
      OMEStorageAdapter storage = createStorage(format, store, dirToOpen, false);
      try {
         Assert.assertEquals("Save path is the dataset directory",
               new File(dir).getAbsolutePath(), new File(store.getSavePath()).getAbsolutePath());
         Assert.assertEquals(numPositions * NUM_TIMEPOINTS * NUM_CHANNELS * NUM_SLICES,
               storage.getNumImages());
         Assert.assertEquals(NUM_TIMEPOINTS - 1, storage.getMaxIndex(Coords.TIME_POINT));
         Assert.assertEquals(NUM_CHANNELS - 1, storage.getMaxIndex(Coords.CHANNEL));
         Assert.assertEquals(NUM_SLICES - 1, storage.getMaxIndex(Coords.Z_SLICE));
         Assert.assertEquals(numPositions - 1, storage.getMaxIndex(Coords.STAGE_POSITION));
         Assert.assertEquals(Arrays.asList("DAPI", "FITC"),
               storage.getSummaryMetadata().getChannelNameList());

         for (int p = 0; p < numPositions; p++) {
            for (int t = 0; t < NUM_TIMEPOINTS; t++) {
               for (int c = 0; c < NUM_CHANNELS; c++) {
                  for (int z = 0; z < NUM_SLICES; z++) {
                     Coords coords = new DefaultCoords.Builder()
                           .stagePosition(p).timePoint(t).channel(c).zSlice(z).build();
                     Image image = storage.getImage(coords);
                     Assert.assertNotNull("Image at " + coords, image);
                     Assert.assertEquals(coords, image.getCoords());
                     Assert.assertEquals(WIDTH, image.getWidth());
                     Assert.assertEquals(HEIGHT, image.getHeight());
                     Assert.assertEquals(2, image.getBytesPerPixel());
                     Assert.assertArrayEquals("Pixels at " + coords,
                           gray16Pixels(seedFor(p, t, c, z)), (short[]) image.getRawPixels());
                     Assert.assertEquals(PIXEL_SIZE_UM,
                           image.getMetadata().getPixelSizeUm(), 1e-9);
                  }
               }
            }
         }
         Coords first = new DefaultCoords.Builder().build();
         Assert.assertEquals(NUM_CHANNELS,
               storage.getImagesIgnoringAxes(first, Coords.CHANNEL).size());
         Assert.assertEquals(numPositions * NUM_TIMEPOINTS * NUM_CHANNELS,
               storage.getImagesMatching(new DefaultCoords.Builder().zSlice(1).build()).size());
         Assert.assertNull(storage.getImage(
               new DefaultCoords.Builder().timePoint(NUM_TIMEPOINTS).build()));
      } finally {
         store.freeze();
         storage.close();
      }
   }

   private static void roundTripGray16(Format format, int numPositions) throws IOException {
      String name = "roundtrip";
      String dir = writeGray16(format, name, numPositions);
      File libraryFolder = new File(dir, name + format.suffix);
      Assert.assertTrue("The library writes into a folder inside the dataset directory",
            libraryFolder.isDirectory());
      Assert.assertTrue(isDatastoreDataSet(format, dir));
      Assert.assertTrue(isDatastoreDataSet(format, libraryFolder.getPath()));
      // The dataset opens from the dataset directory as well as from the library's folder.
      checkGray16(format, dir, dir, numPositions);
      checkGray16(format, dir, libraryFolder.getPath(), numPositions);
   }

   @Test
   public void testZarrSinglePosition() throws IOException {
      roundTripGray16(Format.ZARR, 1);
   }

   @Test
   public void testZarrMultiPosition() throws IOException {
      roundTripGray16(Format.ZARR, 3);
   }

   @Test
   public void testBigTiffSinglePosition() throws IOException {
      roundTripGray16(Format.BIGTIFF, 1);
   }

   @Test
   public void testBigTiffMultiPosition() throws IOException {
      roundTripGray16(Format.BIGTIFF, 3);
   }

   private static void roundTripSingleImage(Format format, Object pixels, int bytesPerPixel,
                                            int numComponents) throws IOException {
      String dir = new File(Files.createTempDir(), "single").getPath();
      Coords coords = new DefaultCoords.Builder().build();
      DefaultDatastore writeStore = new DefaultDatastore(null);
      OMEStorageAdapter writeStorage = createStorage(format, writeStore, dir, true);
      // No summary metadata: the Storage has to cope with that.
      writeStore.putImage(new DefaultImage(pixels, WIDTH, HEIGHT, bytesPerPixel,
            numComponents, coords, new DefaultMetadata.Builder().build()));
      writeStore.freeze();
      writeStorage.close();

      DefaultDatastore readStore = new DefaultDatastore(null);
      OMEStorageAdapter readStorage = createStorage(format, readStore, dir, false);
      try {
         Image image = readStorage.getAnyImage();
         Assert.assertNotNull(image);
         Assert.assertEquals(bytesPerPixel, image.getBytesPerPixel());
         Assert.assertEquals(numComponents, image.getNumComponents());
         Object loaded = image.getRawPixels();
         if (pixels instanceof byte[]) {
            Assert.assertArrayEquals((byte[]) pixels, (byte[]) loaded);
         } else {
            Assert.assertArrayEquals((float[]) pixels, (float[]) loaded, 0.0f);
         }
      } finally {
         readStore.freeze();
         readStorage.close();
      }
   }

   private static float[] gray32Pixels() {
      float[] pixels = new float[WIDTH * HEIGHT];
      for (int i = 0; i < pixels.length; i++) {
         pixels[i] = i * 0.25f - 100.0f;
      }
      return pixels;
   }

   private static byte[] rgbPixels() {
      // Micro-Manager stores RGB as 4 bytes per pixel: blue, green, red, unused (0).
      byte[] pixels = new byte[WIDTH * HEIGHT * 4];
      for (int i = 0; i < WIDTH * HEIGHT; i++) {
         pixels[4 * i] = (byte) i;
         pixels[4 * i + 1] = (byte) (i + 85);
         pixels[4 * i + 2] = (byte) (i + 170);
      }
      return pixels;
   }

   @Test
   public void testBigTiffGray32() throws IOException {
      roundTripSingleImage(Format.BIGTIFF, gray32Pixels(), 4, 1);
   }

   @Test
   public void testBigTiffRgb() throws IOException {
      roundTripSingleImage(Format.BIGTIFF, rgbPixels(), 4, 3);
   }

   private static void checkZarrRejects(Object pixels, int numComponents, String reason)
         throws IOException {
      String dir = new File(Files.createTempDir(), "rejected").getPath();
      DefaultDatastore store = new DefaultDatastore(null);
      OMEStorageAdapter storage = createStorage(Format.ZARR, store, dir, true);
      try {
         store.putImage(new DefaultImage(pixels, WIDTH, HEIGHT, 4, numComponents,
               new DefaultCoords.Builder().build(), new DefaultMetadata.Builder().build()));
         Assert.fail("OME-Zarr should refuse " + reason + " images");
      } catch (IOException expected) {
         Assert.assertTrue(expected.getMessage().contains(reason));
      } finally {
         store.freeze();
         storage.close();
      }
   }

   @Test
   public void testZarrRejectsRgb() throws IOException {
      checkZarrRejects(rgbPixels(), 3, "RGB");
   }

   // Needs MM-OME-Zarr-Storage 0.3.0 or later; earlier versions fail to write float data.
   @Test
   public void testZarrGray32() throws IOException {
      roundTripSingleImage(Format.ZARR, gray32Pixels(), 4, 1);
   }

   @Test
   public void testImagesOfDifferentSizeAreRejected() throws IOException {
      for (Format format : Format.values()) {
         String dir = new File(Files.createTempDir(), "sizes").getPath();
         DefaultDatastore store = new DefaultDatastore(null);
         final OMEStorageAdapter storage = createStorage(format, store, dir, true);
         try {
            store.putImage(new DefaultImage(new short[WIDTH * HEIGHT], WIDTH, HEIGHT, 2, 1,
                  new DefaultCoords.Builder().build(), new DefaultMetadata.Builder().build()));
            try {
               store.putImage(new DefaultImage(new short[WIDTH * HEIGHT / 4], WIDTH / 2,
                     HEIGHT / 2, 2, 1, new DefaultCoords.Builder().timePoint(1).build(),
                     new DefaultMetadata.Builder().build()));
               Assert.fail(format + " should refuse an image of a different size");
            } catch (IOException expected) {
               Assert.assertTrue(expected.getMessage().contains("same size"));
            }
         } finally {
            store.freeze();
            storage.close();
         }
      }
   }
}
