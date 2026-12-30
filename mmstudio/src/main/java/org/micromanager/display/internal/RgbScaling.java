///////////////////////////////////////////////////////////////////////////////
//PROJECT:       Micro-Manager
//SUBSYSTEM:     mmstudio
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

package org.micromanager.display.internal;

/**
 * Turns the scaling limits stored in ComponentDisplaySettings into the limits
 * applied to an RGB image.
 *
 * <p>Shared by the display (which applies the limits to the image) and the
 * histogram color bar (which shows the result), so that both always agree.
 */
public final class RgbScaling {
   /** Highest value of one component of an 8-bit-per-component RGB pixel. */
   public static final int COMPONENT_MAX = 255;
   /** Highest value of one component of a 16-bit-per-component RGB pixel. */
   public static final int COMPONENT_MAX_16 = 65535;

   private RgbScaling() {
   }

   /**
    * Returns the effective {min, max} applied to one RGB component.
    *
    * <p>The maximum is capped to the component range before the minimum is
    * clamped below it, so that stored limits beyond that range (e.g.
    * remembered from a 16-bit camera, or the default Long.MAX_VALUE) can never
    * produce an inverted range. The minimum is at least 1, and the range is
    * always at least 1 wide.
    *
    * @param scalingMin stored scaling minimum
    * @param scalingMax stored scaling maximum
    * @param componentMax highest component value of the pixel format, e.g.
    *                     {@link #COMPONENT_MAX}
    * @return two-element array {min, max} with
    *     1 &lt;= min &lt; max &lt;= componentMax
    */
   public static int[] effectiveLimits(long scalingMin, long scalingMax,
                                       int componentMax) {
      int max = (int) Math.max(2L, Math.min(componentMax, scalingMax));
      int min = (int) Math.max(1L, Math.min(max - 1L, scalingMin));
      return new int[] {min, max};
   }
}
