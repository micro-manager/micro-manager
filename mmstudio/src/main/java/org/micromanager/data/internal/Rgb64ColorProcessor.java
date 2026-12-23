///////////////////////////////////////////////////////////////////////////////
//PROJECT:       Micro-Manager
//SUBSYSTEM:     Data API
//-----------------------------------------------------------------------------
//
// COPYRIGHT:    University of California, San Francisco, 2026
//
// LICENSE:      This file is distributed under the BSD license.
//               License text is included with the source distribution.
//
//               This file is distributed in the hope that it will be useful,
//               but WITHOUT ANY WARRANTY; without even the implied warranty
//               of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
//
//               IN NO EVENT SHALL THE COPYRIGHT OWNER OR
//               CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT,
//               INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES.

package org.micromanager.data.internal;

import ij.process.ColorProcessor;

/**
 * ColorProcessor for an RGB64 image that also carries the 16-bit samples.
 *
 * <p>The processor's own pixels are an 8-bit rendition (ImageJ has no 16-bit
 * RGB type). Code that scales intensities can use the samples instead, so that
 * no precision is lost.
 */
public final class Rgb64ColorProcessor extends ColorProcessor {
   /** Number of 16-bit samples per pixel (B, G, R, pad). */
   public static final int SAMPLES_PER_PIXEL = 4;

   private final short[] samples_;

   /**
    * Creates the processor.
    *
    * @param width image width in pixels
    * @param height image height in pixels
    * @param pixels 8-bit rendition, one packed 0xRRGGBB int per pixel
    * @param samples four samples per pixel in B-G-R-pad order; not copied
    */
   public Rgb64ColorProcessor(int width, int height, int[] pixels, short[] samples) {
      super(width, height, pixels);
      samples_ = samples;
   }

   /**
    * Returns the 16-bit samples: four per pixel, in B-G-R-pad order.
    *
    * @return the samples (not a copy; do not modify)
    */
   public short[] getSamples() {
      return samples_;
   }
}
