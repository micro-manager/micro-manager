package org.micromanager.internal.utils;

import java.awt.Dimension;
import java.awt.Font;
import java.awt.Image;
import java.awt.Rectangle;
import java.awt.Window;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;
import javax.swing.ImageIcon;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import org.micromanager.ApplicationUiScale;
import org.micromanager.Studio;
import org.micromanager.events.internal.DefaultUiScaleChangedEvent;

/**
 * Implementation of the public UI scale API. Keeps the scale factor in the
 * user profile and applies it; the conversions are those of {@link UiScale}.
 */
public final class DefaultApplicationUiScale implements ApplicationUiScale {
   // Key into the user's profile for the UI scale factor.
   private static final String UI_SCALE = "UI scale factor";

   private final Studio studio_;

   /**
    * Creates the object and applies the scale stored in the current profile.
    *
    * @param studio Main API
    * @return the UI scale object
    */
   public static DefaultApplicationUiScale create(Studio studio) {
      DefaultApplicationUiScale uiScale = new DefaultApplicationUiScale(studio);
      uiScale.applyStoredFactor();
      return uiScale;
   }

   private DefaultApplicationUiScale(Studio studio) {
      studio_ = studio;
   }

   @Override
   public float getFactor() {
      return UiScale.clamp(studio_.profile().getSettings(DefaultApplicationUiScale.class)
            .getFloat(UI_SCALE, 1.0f));
   }

   @Override
   public void setFactor(float factor) {
      factor = UiScale.clamp(factor);
      studio_.profile().getSettings(DefaultApplicationUiScale.class)
            .putFloat(UI_SCALE, factor);
      apply(factor);
   }

   /**
    * Brings the user interface in line with the factor stored in the current
    * user profile. To be called whenever another profile becomes current.
    */
   public void applyStoredFactor() {
      float factor = getFactor();
      if (factor != UiScale.getFactor()) {
         apply(factor);
      }
   }

   // Applies the scale to windows opened from now on and to those that exist.
   private void apply(float factor) {
      final float before = UiScale.fontSize(1.0f);
      // Windows are measured under the old scale, which only the EDT may do.
      final Map<Window, Dimension[]> sizesBefore = SwingUtilities.isEventDispatchThread()
            ? UiRescaler.contentSizes() : new HashMap<>();
      // Only these were built under the old scale; a window created after
      // this point already has the new one and must not be scaled again.
      final Window[] windowsBefore = Window.getWindows();
      UiScale.apply(factor);
      final float after = UiScale.fontSize(1.0f);
      final float ratio = after / before;
      SwingUtilities.invokeLater(() -> {
         for (Window w : windowsBefore) {
            UiRescaler.rescale(w, ratio, sizesBefore.get(w));
         }
         // Tell those who look after their own sizes; the event bus does
         // not exist yet during the first part of startup.
         if (Math.abs(ratio - 1.0f) >= 0.001f && studio_.events() != null) {
            studio_.events().post(
                  new DefaultUiScaleChangedEvent(UiScale.getFactor(), after, before));
         }
      });
   }

   @Override
   public float getPixelFactor() {
      return UiScale.fontSize(1.0f);
   }

   @Override
   public int scale(int pixels) {
      return UiScale.scale(pixels);
   }

   @Override
   public Dimension scale(Dimension size) {
      return UiScale.scale(size);
   }

   @Override
   public Dimension dim(int width, int height) {
      return UiScale.dim(width, height);
   }

   @Override
   public Rectangle bounds(int x, int y, int width, int height) {
      return UiScale.bounds(x, y, width, height);
   }

   @Override
   public float fontSize(float pointSize) {
      return UiScale.fontSize(pointSize);
   }

   @Override
   public Font font(int style, float pointSize) {
      return UiScale.font(style, pointSize);
   }

   @Override
   public Font font(String family, int style, float pointSize) {
      return UiScale.font(family, style, pointSize);
   }

   @Override
   public ImageIcon icon(String path, Class<?> context) {
      return ScaledIcon.get(path, context);
   }

   @Override
   public ImageIcon icon(URL url) {
      return ScaledIcon.of(url);
   }

   @Override
   public ImageIcon icon(Image image) {
      return ScaledIcon.of(image);
   }

   @Override
   public void fitRowHeight(JTable table) {
      UiScale.fitRowHeight(table);
   }
}
