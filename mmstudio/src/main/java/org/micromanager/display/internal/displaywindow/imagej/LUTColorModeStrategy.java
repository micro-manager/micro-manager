/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */

package org.micromanager.display.internal.displaywindow.imagej;

import com.google.common.base.Preconditions;
import ij.CompositeImage;
import ij.process.LUT;
import java.awt.Color;
import net.imglib2.display.ColorTable8;
import org.micromanager.internal.utils.imageanalysis.ImageUtils;

/**
 * @author mark
 */
class LUTColorModeStrategy extends AbstractColorModeStrategy {
   private final byte[] rLUT_;
   private final byte[] gLUT_;
   private final byte[] bLUT_;

   public static ColorModeStrategy create(ColorTable8 lut) {
      return new LUTColorModeStrategy(1, lut);
   }

   private LUTColorModeStrategy(int nChannels, ColorTable8 lut) {
      super(nChannels);
      Preconditions.checkArgument(lut.getComponentCount() == 3);
      Preconditions.checkArgument(lut.getLength() == 256);
      byte[][] tables = lut.getValues();
      rLUT_ = tables[0].clone();
      gLUT_ = tables[1].clone();
      bLUT_ = tables[2].clone();
   }

   @Override
   public void applyColor(int index, Color color) {
   }

   @Override
   protected LUT getLUT(int index, double gamma) {
      // Note: Same LUT for any index
      return ImageUtils.makeGammaLUT(rLUT_, gLUT_, bLUT_, gamma);
   }

   @Override
   protected int getModeForCompositeImage() {
      return CompositeImage.GRAYSCALE;
   }
}