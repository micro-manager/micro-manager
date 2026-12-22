package org.micromanager.events.internal;

import org.micromanager.events.UiScaleChangedEvent;

/**
 * Event signalling that the size of the user interface was changed.
 */
public final class DefaultUiScaleChangedEvent implements UiScaleChangedEvent {
   private final float factor_;
   private final float pixelFactor_;
   private final float previousPixelFactor_;

   /**
    * Creates the event.
    *
    * @param factor              scale factor chosen by the user
    * @param pixelFactor         screen pixels per unscaled pixel, now
    * @param previousPixelFactor screen pixels per unscaled pixel, before
    */
   public DefaultUiScaleChangedEvent(float factor, float pixelFactor,
         float previousPixelFactor) {
      factor_ = factor;
      pixelFactor_ = pixelFactor;
      previousPixelFactor_ = previousPixelFactor;
   }

   @Override
   public float getFactor() {
      return factor_;
   }

   @Override
   public float getPixelFactor() {
      return pixelFactor_;
   }

   @Override
   public float getPreviousPixelFactor() {
      return previousPixelFactor_;
   }
}
