package org.micromanager.data.internal;

import com.google.common.io.Files;
import ij.CompositeImage;
import ij.ImagePlus;
import ij.io.Opener;
import ij.process.ColorProcessor;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;
import java.awt.Color;
import java.io.File;
import java.io.IOException;
import org.junit.Assert;
import org.junit.Test;
import org.micromanager.data.Coords;
import org.micromanager.data.Image;
import org.micromanager.data.Metadata;
import org.micromanager.data.internal.multipagetiff.StorageMultipageTiff;
import org.micromanager.data.internal.ndtiff.NDTiffAdapter;

/**
 * Tests for RGB64 image support: 8 bytes per pixel stored as four 16-bit
 * components in B-G-R-pad order, with only the low 12 bits of each sample
 * valid. This is the format delivered by cameras such as the Zeiss AxioCam
 * in color mode; without RGB64 support, every frame is rejected with an
 * "Unsupported pixel type" error.
 *
 * <p>All tests in this class should FAIL before the RGB64 implementation
 * and PASS after it.
 */
public class Rgb64ImageTest {

   // ------------------------------------------------------------------
   // PixelType enum tests
   // ------------------------------------------------------------------

   @Test
   public void testPixelTypeValueFor() {
      PixelType pt = PixelType.valueFor(8, 2, 3);
      Assert.assertEquals(PixelType.RGB64, pt);
   }

   @Test
   public void testPixelTypeValueOfImageJConstant() {
      PixelType pt = PixelType.valueOfImageJConstant(3);
      Assert.assertEquals(PixelType.RGB64, pt);
   }

   @Test
   public void testPixelTypeImageJConstantRoundTrip() {
      Assert.assertEquals(3, PixelType.RGB64.imageJConstant());
      Assert.assertEquals(PixelType.RGB64,
            PixelType.valueOfImageJConstant(PixelType.RGB64.imageJConstant()));
   }

   @Test
   public void testPixelTypeDimensions() {
      Assert.assertEquals(8, PixelType.RGB64.getBytesPerPixel());
      Assert.assertEquals(2, PixelType.RGB64.getBytesPerComponent());
      Assert.assertEquals(3, PixelType.RGB64.getNumberOfComponents());
   }

   @Test
   public void testPixelTypeComponentSampleOffsets() {
      // Components are R-G-B; samples are stored B-G-R-pad (same as RGB32).
      for (int component = 0; component < 3; component++) {
         Assert.assertEquals(2 - component,
               PixelType.RGB64.getComponentSampleOffset(component));
         Assert.assertEquals(PixelType.RGB32.getComponentSampleOffset(component),
               PixelType.RGB64.getComponentSampleOffset(component));
      }
   }

   @Test
   public void testExistingPixelTypesUnchanged() {
      Assert.assertEquals(PixelType.GRAY8, PixelType.valueFor(1, 1, 1));
      Assert.assertEquals(PixelType.GRAY16, PixelType.valueFor(2, 2, 1));
      Assert.assertEquals(PixelType.GRAY32, PixelType.valueFor(4, 4, 1));
      Assert.assertEquals(PixelType.RGB32, PixelType.valueFor(4, 1, 3));
      Assert.assertEquals(PixelType.GRAY8, PixelType.valueOfImageJConstant(0));
      Assert.assertEquals(PixelType.GRAY16, PixelType.valueOfImageJConstant(1));
      Assert.assertEquals(PixelType.GRAY32, PixelType.valueOfImageJConstant(2));
      Assert.assertEquals(PixelType.RGB32, PixelType.valueOfImageJConstant(4));
   }

   @Test
   public void testValueForRejectsUnsupportedCombos() {
      assertValueForThrows(2, 1, 1);
      assertValueForThrows(8, 2, 4);
      assertValueForThrows(2, 2, 4);
      assertValueForThrows(8, 1, 4);
   }

   private static void assertValueForThrows(int bytesPerPixel,
         int bytesPerComponent, int numberOfComponents) {
      try {
         PixelType.valueFor(bytesPerPixel, bytesPerComponent, numberOfComponents);
         Assert.fail("valueFor(" + bytesPerPixel + ", " + bytesPerComponent
               + ", " + numberOfComponents
               + ") should throw UnsupportedOperationException");
      } catch (UnsupportedOperationException expected) {
         // OK
      }
   }

   // ------------------------------------------------------------------
   // DefaultImage construction tests
   // ------------------------------------------------------------------

   // 2x2 BGR0 12-bit pattern, identical to the hardware-validated harness.
   private static short[] makeTwoByTwoPixels() {
      short[] px = new short[16];
      px[0] = 0x111;
      px[1] = 0x222;
      px[2] = 0x333;
      px[3] = 0;
      px[4] = 0x444;
      px[5] = 0x555;
      px[6] = 0x666;
      px[7] = 0;
      px[8] = 0x777;
      px[9] = 0x888;
      px[10] = 0x999;
      px[11] = 0;
      px[12] = 0xAAA;
      px[13] = 0xBBB;
      px[14] = 0xCCC;
      px[15] = 0;
      return px;
   }

   private static DefaultImage makeRgb64Image(short[] px, int w, int h) {
      Coords coords = new DefaultCoords.Builder().build();
      // The camera delivers 12 valid bits per sample
      Metadata metadata = new DefaultMetadata.Builder().bitDepth(12).build();
      return new DefaultImage(px, w, h, 8, 3, coords, metadata);
   }

   @Test
   public void testRgb64ImageConstruction() {
      DefaultImage img = makeRgb64Image(makeTwoByTwoPixels(), 2, 2);
      Assert.assertNotNull(img);
      Assert.assertEquals(PixelType.RGB64, img.getPixelType());
      Assert.assertEquals(2, img.getWidth());
      Assert.assertEquals(2, img.getHeight());
      Assert.assertEquals(8, img.getBytesPerPixel());
      Assert.assertEquals(3, img.getNumComponents());
      Assert.assertTrue("getRawPixels() should return short[]",
            img.getRawPixels() instanceof short[]);
   }

   @Test
   public void testRgb64ImageCopyConstruction() {
      DefaultImage img = makeRgb64Image(makeTwoByTwoPixels(), 2, 2);
      DefaultImage copy =
            new DefaultImage(img, img.getCoords(), img.getMetadata());
      Assert.assertEquals(PixelType.RGB64, copy.getPixelType());
      Assert.assertArrayEquals((short[]) img.getRawPixels(),
            (short[]) copy.getRawPixels());
   }

   @Test
   public void testRgb64ImageGetRawPixelsCopyIsIndependent() {
      short[] original = makeTwoByTwoPixels();
      DefaultImage img = makeRgb64Image(original, 2, 2);
      Object copy = img.getRawPixelsCopy();
      Assert.assertTrue("getRawPixelsCopy() should return short[]",
            copy instanceof short[]);
      Assert.assertNotSame("Copy should be a different array", original, copy);
      Assert.assertArrayEquals("Copy should have same values", original,
            (short[]) copy);
   }

   @Test
   public void testRgb64ComponentIntensities() {
      DefaultImage img = makeRgb64Image(makeTwoByTwoPixels(), 2, 2);
      // Pixel (0,0): B=0x111, G=0x222, R=0x333, plus an ignored pad sample.
      // Components are in R-G-B order.
      Assert.assertEquals(0x333, img.getComponentIntensityAt(0, 0, 0));
      Assert.assertEquals(0x222, img.getComponentIntensityAt(0, 0, 1));
      Assert.assertEquals(0x111, img.getComponentIntensityAt(0, 0, 2));
      Assert.assertEquals(3, img.getComponentIntensitiesAt(0, 0).length);
   }

   // ------------------------------------------------------------------
   // ImageJ converter tests
   // ------------------------------------------------------------------

   @Test
   public void testCreateProcessorConverts12BitBgr0ToArgb() {
      DefaultImage img = makeRgb64Image(makeTwoByTwoPixels(), 2, 2);
      ImageProcessor processor = DefaultImageJConverter.createProcessor(img, true);
      Assert.assertNotNull("RGB64 image should convert to a processor", processor);
      Assert.assertTrue("RGB64 image should convert to ColorProcessor",
            processor instanceof ColorProcessor);
      Assert.assertEquals(2, processor.getWidth());
      Assert.assertEquals(2, processor.getHeight());
      // Correct >>4 BGR0->RGB downscale of the 12-bit input:
      // px0 B=0x111,G=0x222,R=0x333 -> 0x332211
      // px1 B=0x444,G=0x555,R=0x666 -> 0x665544
      // px2 B=0x777,G=0x888,R=0x999 -> 0x998877
      // px3 B=0xAAA,G=0xBBB,R=0xCCC -> 0xCCBBAA
      Assert.assertEquals(0x332211, processor.getPixel(0, 0) & 0xFFFFFF);
      Assert.assertEquals(0x665544, processor.getPixel(1, 0) & 0xFFFFFF);
      Assert.assertEquals(0x998877, processor.getPixel(0, 1) & 0xFFFFFF);
      Assert.assertEquals(0xCCBBAA, processor.getPixel(1, 1) & 0xFFFFFF);
   }

   @Test
   public void testCreateProcessorHandlesLargerRgb64Image() {
      int w = 7;
      int h = 5;
      short[] px = new short[w * h * 4];
      for (int p = 0; p < w * h; p++) {
         px[4 * p] = (short) ((p * 7 + 1) & 0xFFF);       // B
         px[4 * p + 1] = (short) ((p * 13 + 2) & 0xFFF);  // G
         px[4 * p + 2] = (short) ((p * 29 + 3) & 0xFFF);  // R
         px[4 * p + 3] = 0;                               // pad
      }
      ImageProcessor processor =
            DefaultImageJConverter.createProcessor(makeRgb64Image(px, w, h), true);
      Assert.assertNotNull(processor);
      Assert.assertEquals(w, processor.getWidth());
      Assert.assertEquals(h, processor.getHeight());
      for (int y = 0; y < h; y++) {
         for (int x = 0; x < w; x++) {
            int p = y * w + x;
            int expected = (((px[4 * p + 2] & 0xFFF) >> 4) << 16)
                  | (((px[4 * p + 1] & 0xFFF) >> 4) << 8)
                  | ((px[4 * p] & 0xFFF) >> 4);
            Assert.assertEquals("Pixel (" + x + ", " + y + ") mismatch",
                  expected, processor.getPixel(x, y) & 0xFFFFFF);
         }
      }
   }

   @Test
   public void testCreateProcessorKeepsSamples() {
      short[] px = makeTwoByTwoPixels();
      ImageProcessor processor = DefaultImageJConverter.createProcessor(
            makeRgb64Image(px, 2, 2), false);
      Assert.assertTrue(processor instanceof Rgb64ColorProcessor);
      Assert.assertSame(px, ((Rgb64ColorProcessor) processor).getSamples());
   }

   @Test
   public void testCreateProcessorWithoutBitDepthAssumes16Bits() {
      short[] px = new short[] {(short) 0xFFFF, (short) 0x8000, 0x0100, 0};
      Coords coords = new DefaultCoords.Builder().build();
      Metadata metadata = new DefaultMetadata.Builder().build();
      ImageProcessor processor = DefaultImageJConverter.createProcessor(
            new DefaultImage(px, 1, 1, 8, 3, coords, metadata), true);
      Assert.assertEquals(0x0180FF, processor.getPixel(0, 0) & 0xFFFFFF);
   }

   @Test
   public void testCreateBlankProcessor() {
      DefaultImage img = makeRgb64Image(makeTwoByTwoPixels(), 2, 2);
      ImageProcessor processor = DefaultImageJConverter.createBlankProcessor(img);
      Assert.assertNotNull("RGB64 image should have a blank processor", processor);
      Assert.assertTrue(processor instanceof ColorProcessor);
      Assert.assertEquals(2, processor.getWidth());
      Assert.assertEquals(2, processor.getHeight());
      Assert.assertEquals(0, processor.getPixel(0, 0) & 0xFFFFFF);
   }

   @Test
   public void testExistingConverterPathsUnchanged() {
      Coords coords = new DefaultCoords.Builder().build();
      Metadata metadata = new DefaultMetadata.Builder().build();
      // GRAY16
      short[] gray16 = new short[4];
      gray16[0] = 1000;
      ImageProcessor p16 = DefaultImageJConverter.createProcessor(
            new DefaultImage(gray16, 2, 2, 2, 1, coords, metadata), true);
      Assert.assertTrue("GRAY16 should convert to ShortProcessor",
            p16 instanceof ShortProcessor);
      // RGB32 (4 bytes per pixel: B-G-R plus pad)
      byte[] rgb32 = new byte[16];
      rgb32[0] = 10;
      rgb32[1] = 20;
      rgb32[2] = 30;
      ImageProcessor prgb = DefaultImageJConverter.createProcessor(
            new DefaultImage(rgb32, 2, 2, 4, 3, coords, metadata), true);
      Assert.assertTrue("RGB32 should convert to ColorProcessor",
            prgb instanceof ColorProcessor);
      Assert.assertEquals(0x1E140A, prgb.getPixel(0, 0) & 0xFFFFFF);
   }

   // ------------------------------------------------------------------
   // Storage tests
   // ------------------------------------------------------------------

   // Samples use the full 16 bits, and differ per component and per pixel.
   private static DefaultImage makeStorageTestImage(int w, int h) {
      short[] px = new short[w * h * 4];
      for (int p = 0; p < w * h; p++) {
         px[4 * p] = (short) (p * 7 + 1);          // B
         px[4 * p + 1] = (short) (p * 13 + 20000); // G
         px[4 * p + 2] = (short) (p * 29 + 50000); // R
      }
      return makeRgb64Image(px, w, h);
   }

   private static void assertSameRgb64(Image expected, Image actual) {
      Assert.assertNotNull("Loaded image should not be null", actual);
      Assert.assertEquals(8, actual.getBytesPerPixel());
      Assert.assertEquals(3, actual.getNumComponents());
      Assert.assertEquals(expected.getWidth(), actual.getWidth());
      Assert.assertEquals(expected.getHeight(), actual.getHeight());
      Assert.assertArrayEquals((short[]) expected.getRawPixels(),
            (short[]) actual.getRawPixels());
   }

   @Test
   public void testMultipageTiffRoundTrip() throws Exception {
      Image image = makeStorageTestImage(64, 48);
      String path = Files.createTempDir().getPath() + "/rgb64_multipage";

      DefaultDatastore writeStore = new DefaultDatastore(null);
      StorageMultipageTiff writeStorage = new StorageMultipageTiff(
            null, writeStore, path, true, false, false);
      writeStore.setStorage(writeStorage);
      writeStore.setSummaryMetadata(new DefaultSummaryMetadata.Builder().build());
      writeStore.putImage(image);
      writeStore.freeze();
      writeStorage.close();

      DefaultDatastore readStore = new DefaultDatastore(null);
      StorageMultipageTiff readStorage = new StorageMultipageTiff(
            null, readStore, path, false, false, false);
      assertSameRgb64(image, readStorage.getImage(image.getCoords()));
      readStorage.close();
   }

   @Test
   public void testRgb32MultipageTiffRoundTrip() throws Exception {
      byte[] px = new byte[64 * 48 * 4];
      for (int p = 0; p < 64 * 48; p++) {
         px[4 * p] = (byte) (p * 7 + 1);
         px[4 * p + 1] = (byte) (p * 13 + 90);
         px[4 * p + 2] = (byte) (p * 29 + 170);
      }
      Coords coords = new DefaultCoords.Builder().build();
      Image image = new DefaultImage(px, 64, 48, 4, 3, coords,
            new DefaultMetadata.Builder().build());
      String path = Files.createTempDir().getPath() + "/rgb32_multipage";

      DefaultDatastore writeStore = new DefaultDatastore(null);
      StorageMultipageTiff writeStorage = new StorageMultipageTiff(
            null, writeStore, path, true, false, false);
      writeStore.setStorage(writeStorage);
      writeStore.setSummaryMetadata(new DefaultSummaryMetadata.Builder().build());
      writeStore.putImage(image);
      writeStore.freeze();
      writeStorage.close();

      DefaultDatastore readStore = new DefaultDatastore(null);
      StorageMultipageTiff readStorage = new StorageMultipageTiff(
            null, readStore, path, false, false, false);
      Image loaded = readStorage.getImage(coords);
      Assert.assertNotNull(loaded);
      Assert.assertEquals(3, loaded.getNumComponents());
      Assert.assertArrayEquals(px, (byte[]) loaded.getRawPixels());
      readStorage.close();
   }

   @Test
   public void testSinglePlaneTiffSeriesRoundTrip() throws Exception {
      // Images are stored in a folder per position, as in an acquisition
      Image source = makeStorageTestImage(64, 48);
      Image image = source.copyWithMetadata(
            source.getMetadata().copyBuilderPreservingUUID().positionName("Pos0").build());
      String path = Files.createTempDir().getPath() + "/rgb64_series";

      DefaultDatastore writeStore = new DefaultDatastore(null);
      StorageSinglePlaneTiffSeries writeStorage =
            new StorageSinglePlaneTiffSeries(writeStore, path, true);
      writeStore.setStorage(writeStorage);
      writeStore.setSummaryMetadata(new DefaultSummaryMetadata.Builder().build());
      writeStore.putImage(image);
      writeStore.freeze();
      writeStorage.close();

      DefaultDatastore readStore = new DefaultDatastore(null);
      StorageSinglePlaneTiffSeries readStorage =
            new StorageSinglePlaneTiffSeries(readStore, path, false);
      assertSameRgb64(image, readStorage.getImage(image.getCoords()));
      readStorage.close();
   }

   @Test
   public void testNDTiffRefusesRgb64() throws Exception {
      File dir = new File(Files.createTempDir(), "rgb64_ndtiff");
      NDTiffAdapter adapter = new NDTiffAdapter(
            new DefaultDatastore(null), dir.getPath(), true);
      try {
         adapter.putImage(makeStorageTestImage(8, 8));
         Assert.fail("NDTiff should refuse RGB64 images");
      } catch (IOException expected) {
         Assert.assertTrue(expected.getMessage().contains("RGB64"));
      }
   }

   private static void assertRgbComposite(ImagePlus imp, int frames) {
      Assert.assertNotNull(imp);
      Assert.assertEquals(3, imp.getNChannels());
      Assert.assertEquals(1, imp.getNSlices());
      Assert.assertEquals(frames, imp.getNFrames());
      Assert.assertTrue(imp.isComposite());
      Assert.assertEquals(Color.RED.getRGB(), ((CompositeImage) imp).getChannelLut(1).getRGB(255));
      Assert.assertEquals(Color.BLUE.getRGB(), ((CompositeImage) imp).getChannelLut(3).getRGB(255));
   }

   @Test
   public void testImageJOpensMultipageTimelapseAsRgbComposite() throws Exception {
      String path = Files.createTempDir().getPath() + "/rgb64_ij_multipage";
      DefaultDatastore store = new DefaultDatastore(null);
      StorageMultipageTiff storage = new StorageMultipageTiff(
            null, store, path, true, false, false);
      store.setStorage(storage);
      store.setSummaryMetadata(new DefaultSummaryMetadata.Builder()
            .intendedDimensions(new DefaultCoords.Builder().t(2).build()).build());
      for (int t = 0; t < 2; t++) {
         store.putImage(makeStorageTestImage(64, 48).copyAtCoords(
               new DefaultCoords.Builder().t(t).build()));
      }
      store.freeze();
      storage.close();

      File[] files = new File(path).listFiles((dir, name) -> name.endsWith(".tif"));
      assertRgbComposite(new Opener().openImage(files[0].getPath()), 2);
   }

   @Test
   public void testImageJOpensSeriesFileAsRgbComposite() throws Exception {
      Image source = makeStorageTestImage(64, 48);
      Image image = source.copyWithMetadata(
            source.getMetadata().copyBuilderPreservingUUID().positionName("Pos0").build());
      String path = Files.createTempDir().getPath() + "/rgb64_ij_series";
      DefaultDatastore store = new DefaultDatastore(null);
      StorageSinglePlaneTiffSeries storage = new StorageSinglePlaneTiffSeries(store, path, true);
      store.setStorage(storage);
      store.setSummaryMetadata(new DefaultSummaryMetadata.Builder().build());
      store.putImage(image);
      store.freeze();
      storage.close();

      File[] files = new File(path, "Pos0").listFiles((dir, name) -> name.endsWith(".tif"));
      assertRgbComposite(new Opener().openImage(files[0].getPath()), 1);
   }
}
