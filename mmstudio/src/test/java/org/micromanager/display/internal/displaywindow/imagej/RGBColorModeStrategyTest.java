package org.micromanager.display.internal.displaywindow.imagej;

import ij.ImagePlus;
import ij.process.ColorProcessor;
import org.junit.Assert;
import org.junit.Test;
import org.micromanager.data.internal.Rgb64ColorProcessor;

/**
 * Tests intensity scaling of RGB images, for 8-bit and 16-bit components.
 */
public class RGBColorModeStrategyTest {

   private static int displayedPixel(ImagePlus imagePlus) {
      return ((int[]) imagePlus.getProcessor().getPixels())[0] & 0xFFFFFF;
   }

   @Test
   public void testRgb64ScalesFromSamples() {
      // One pixel, B-G-R-pad: B=1000, G=2000, R=4000
      short[] samples = new short[] {1000, 2000, 4000, 0};
      ImagePlus imagePlus = new ImagePlus("test",
            new Rgb64ColorProcessor(1, 1, new int[] {0}, samples));
      ColorModeStrategy strategy = RGBColorModeStrategy.create();
      strategy.applyModeToImagePlus(imagePlus);

      // Limits beyond the 8-bit range must be honored, not clamped to 255
      strategy.applyScaling(0, 0, 4000, true);
      strategy.applyScaling(1, 0, 4000, true);
      strategy.applyScaling(2, 0, 4000, false);
      Assert.assertEquals(0xFF8040, displayedPixel(imagePlus));

      // A range narrower than one 8-bit step still resolves the samples
      strategy.applyScaling(2, 990, 1010, false);
      Assert.assertEquals(0xFF8080, displayedPixel(imagePlus));
   }

   @Test
   public void testRgb64UnscaledShowsFullSampleRange() {
      short[] samples = new short[] {(short) 0xFFFF, (short) 0x8000, 0, 0};
      ImagePlus imagePlus = new ImagePlus("test",
            new Rgb64ColorProcessor(1, 1, new int[] {0}, samples));
      RGBColorModeStrategy.create().applyModeToImagePlus(imagePlus);
      Assert.assertEquals(0x0080FF, displayedPixel(imagePlus));
   }

   @Test
   public void testRgb32LimitsStayWithin8Bits() {
      ImagePlus imagePlus = new ImagePlus("test",
            new ColorProcessor(1, 1, new int[] {0x8040C8}));
      ColorModeStrategy strategy = RGBColorModeStrategy.create();
      strategy.applyModeToImagePlus(imagePlus);
      Assert.assertEquals(0x8040C8, displayedPixel(imagePlus));

      // Limits remembered from a 16-bit camera are capped to 255
      strategy.applyScaling(0, 0, 65535, true);
      strategy.applyScaling(1, 0, 128, true);
      strategy.applyScaling(2, 0, 200, false);
      Assert.assertEquals(0x8080FF, displayedPixel(imagePlus));
   }
}
