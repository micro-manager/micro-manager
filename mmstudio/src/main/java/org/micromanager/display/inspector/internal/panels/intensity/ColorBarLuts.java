package org.micromanager.display.inspector.internal.panels.intensity;

import ij.process.LUT;
import java.awt.Color;
import net.imglib2.display.ColorTable8;
import org.micromanager.display.DisplaySettings;
import org.micromanager.internal.utils.ColorMaps;
import org.micromanager.internal.utils.imageanalysis.ImageUtils;

/**
 * Builds the LUT shown in the histogram's color bar.
 *
 * <p>Must build the same LUTs as the color mode strategies used by the display window
 * (see DisplayUIController), so that the bar shows what the image actually looks like.
 */
final class ColorBarLuts {
   private ColorBarLuts() {
   }

   /**
    * Returns the display LUT for a single-component channel.
    *
    * @param mode color mode of the display
    * @param channelColor color of the channel
    * @param gamma gamma of the channel
    * @return 256 packed RGB values
    */
   static int[] forColorMode(DisplaySettings.ColorMode mode, Color channelColor,
                             double gamma) {
      LUT lut;
      if (mode == null) {
         mode = DisplaySettings.ColorMode.GRAYSCALE;
      }
      switch (mode) {
         case COLOR:
         case COMPOSITE:
            lut = ImageUtils.makeLUT(channelColor, gamma);
            break;
         case HIGHLIGHT_LIMITS:
            lut = ImageUtils.applyHiLoHighlight(ImageUtils.makeLUT(Color.WHITE, gamma));
            break;
         case FIRE:
            lut = fromColorTable(ColorMaps.fireColorMap(), gamma);
            break;
         case RED_HOT:
            lut = fromColorTable(ColorMaps.redHotColorMap(), gamma);
            break;
         case INVERTED_GRAYSCALE:
            lut = fromColorTable(ColorMaps.invertedGrayColorMap(), gamma);
            break;
         case GRAYSCALE:
         case SPECTRUM:
         default:
            lut = ImageUtils.makeLUT(Color.WHITE, gamma);
            break;
      }
      byte[] r = new byte[256];
      byte[] g = new byte[256];
      byte[] b = new byte[256];
      lut.getReds(r);
      lut.getGreens(g);
      lut.getBlues(b);
      int[] rgb = new int[256];
      for (int i = 0; i < 256; ++i) {
         rgb[i] = ((r[i] & 0xff) << 16) | ((g[i] & 0xff) << 8) | (b[i] & 0xff);
      }
      return rgb;
   }

   private static LUT fromColorTable(ColorTable8 table, double gamma) {
      byte[][] values = table.getValues();
      return ImageUtils.makeGammaLUT(values[0], values[1], values[2], gamma);
   }
}
