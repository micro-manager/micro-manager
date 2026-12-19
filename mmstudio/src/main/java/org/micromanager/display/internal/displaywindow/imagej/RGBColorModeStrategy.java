/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */

package org.micromanager.display.internal.displaywindow.imagej;

import com.google.common.base.Preconditions;
import ij.CompositeImage;
import ij.ImagePlus;
import ij.ImageStack;
import ij.process.ColorProcessor;
import ij.process.ImageProcessor;
import java.awt.Color;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.micromanager.data.internal.Rgb64ColorProcessor;
import org.micromanager.display.internal.RgbScaling;

/**
 * @author mark
 */
class RGBColorModeStrategy implements ColorModeStrategy {
   private ImagePlus imagePlus_;

   private final List<Integer> minima_;
   private final List<Integer> maxima_;

   private final int[][] rgbLUTs_ = new int[3][]; // componentMax_ + 1 elements each
   private int componentMax_ = RgbScaling.COMPONENT_MAX;
   private ImageProcessor unscaledRGBImage_;

   static ColorModeStrategy create() {
      return new RGBColorModeStrategy();
   }

   private RGBColorModeStrategy() {
      minima_ = new ArrayList<Integer>(Collections.nCopies(3, 0));
      maxima_ = new ArrayList<Integer>(
            Collections.nCopies(3, RgbScaling.COMPONENT_MAX_16));
   }

   private int[][] getRGBLUTs() {
      for (int c = 0; c < 3; ++c) {
         if (rgbLUTs_[c] != null) {
            continue;
         }
         int[] lut = new int[componentMax_ + 1];
         int[] limits = RgbScaling.effectiveLimits(
               minima_.get(c), maxima_.get(c), componentMax_);
         // A minimum of 0 is kept as is (effectiveLimits() returns at least 1)
         float min = Math.min(minima_.get(c), limits[0]);
         float max = limits[1];
         for (int k = 0; k < lut.length; ++k) {
            float f = (float) Math.max(Math.min(1.0, (k - min) / (max - min)), 0.0);
            lut[k] = Math.round(255.0f * f);
         }
         rgbLUTs_[c] = lut;
      }
      return rgbLUTs_;
   }

   private void apply() {
      // ColorProcessor has no way of applying a LUT, so we modify the pixel
      // values directly, keeping a copy of the original image.
      // (We previously used a trick and stored the original image in the
      // ColorProcessor's "snapshot", but that leaks internal behavior if the
      // user should select Edit > Undo.)
      if (unscaledRGBImage_ == null) {
         unscaledRGBImage_ = imagePlus_.getProcessor();
      }
      int componentMax = unscaledRGBImage_ instanceof Rgb64ColorProcessor
            ? RgbScaling.COMPONENT_MAX_16 : RgbScaling.COMPONENT_MAX;
      if (componentMax != componentMax_) {
         componentMax_ = componentMax;
         Arrays.fill(rgbLUTs_, null);
      }
      // setProcessor will set the stack to null when stacksize == 1
      // so store a reference and reset the stack if needed
      ImageStack stack = imagePlus_.getStack();
      imagePlus_.setProcessor(unscaledRGBImage_.duplicate());
      // imagePlus_.getStack() creates a new stack if stack is null, 
      // so can not be used here. Use a very indirect method:
      if (stack.size() <= 1) {
         imagePlus_.setStack(stack);
      }
      ColorProcessor proc = (ColorProcessor) imagePlus_.getProcessor();
      if (unscaledRGBImage_ instanceof Rgb64ColorProcessor) {
         applyLUTsToSamples(((Rgb64ColorProcessor) unscaledRGBImage_).getSamples(),
               proc, getRGBLUTs());
      } else {
         applyLUTs(proc, getRGBLUTs());
      }
   }

   // Scales the 16-bit samples (B-G-R-pad order) into the 8-bit pixels of proc
   private static void applyLUTsToSamples(short[] samples, ColorProcessor proc,
                                          int[][] rgbLUTs) {
      int[] rLUT = rgbLUTs[0];
      int[] gLUT = rgbLUTs[1];
      int[] bLUT = rgbLUTs[2];
      int[] pixelsARGB = (int[]) proc.getPixels();
      int n = Math.min(pixelsARGB.length,
            samples.length / Rgb64ColorProcessor.SAMPLES_PER_PIXEL);
      for (int i = 0; i < n; i++) {
         int s = i * Rgb64ColorProcessor.SAMPLES_PER_PIXEL;
         int b = bLUT[samples[s] & 0xffff];
         int g = gLUT[samples[s + 1] & 0xffff];
         int r = rLUT[samples[s + 2] & 0xffff];
         pixelsARGB[i] = (((r << 8) | g) << 8) | b;
      }
   }

   private static void applyLUTs(ColorProcessor proc, int[][] rgbLUTs) {
      int[] rLUT = rgbLUTs[0];
      int[] gLUT = rgbLUTs[1];
      int[] bLUT = rgbLUTs[2];
      int[] pixelsARGB = (int[]) proc.getPixels();
      for (int i = 0; i < pixelsARGB.length; i++) {
         int argb = pixelsARGB[i];
         int b = bLUT[argb & 0xff];
         argb >>= 8;
         int g = gLUT[argb & 0xff];
         argb >>= 8;
         int r = rLUT[argb & 0xff];
         pixelsARGB[i] = (((r << 8) | g) << 8) | b;
      }
   }

   @Override
   public void applyModeToImagePlus(ImagePlus imagePlus) {
      Preconditions.checkArgument(!(imagePlus instanceof CompositeImage));
      Preconditions.checkArgument(
            imagePlus.getProcessor() instanceof ColorProcessor);

      unscaledRGBImage_ = null;
      imagePlus_ = imagePlus;
      apply();
   }

   @Override
   public void applyHiLoHighlight(boolean enable) {
      // Not supported
   }

   @Override
   public void applyColor(int component, Color color) {
   }

   @Override
   public void applyFloatScaling(int component, double min, double max, boolean defer) {
      // RGB components are integers; getRGBLUTs() narrows this to the image's range
      applyScaling(component, (int) Math.max(0, min),
            (int) Math.min(RgbScaling.COMPONENT_MAX_16, max), defer);
   }

   @Override
   public void applyScaling(int component, int min, int max, boolean defer) {
      Preconditions.checkArgument(min >= 0);
      Preconditions.checkArgument(max >= min);
      if (min != minima_.get(component)) {
         minima_.set(component, min);
         rgbLUTs_[component] = null;
      }
      if (max != maxima_.get(component)) {
         maxima_.set(component, max);
         rgbLUTs_[component] = null;
      }
      if (!defer) {
         apply();
      }
   }

   @Override
   public void applyGamma(int component, double gamma) {
      if (gamma != 1.0) {
         throw new UnsupportedOperationException("Gamma not implemented for RGB");
      }
   }

   @Override
   public void applyVisibleInComposite(int component, boolean visible) {
   }

   @Override
   public void displayedImageDidChange() {
      unscaledRGBImage_ = null;
      apply();
   }

   @Override
   public void releaseImagePlus() {
      imagePlus_ = null;
      Arrays.fill(rgbLUTs_, null);
      unscaledRGBImage_ = null;
   }
}