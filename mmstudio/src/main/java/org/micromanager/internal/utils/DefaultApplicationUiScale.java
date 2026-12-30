package org.micromanager.internal.utils;

import java.awt.Dimension;
import java.awt.Font;
import java.awt.Image;
import java.awt.Rectangle;
import java.awt.Window;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.util.Map;
import javax.swing.Icon;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import org.micromanager.ApplicationUiScale;
import org.micromanager.Studio;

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
      return UiScale.getFactor();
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
      float factor = storedFactor();
      if (factor != UiScale.getFactor()) {
         apply(factor);
      }
   }

   private float storedFactor() {
      return UiScale.clamp(studio_.profile().getSettings(DefaultApplicationUiScale.class)
            .getFloat(UI_SCALE, 1.0f));
   }

   // Applies the scale to windows opened from now on and to those that exist.
   private void apply(final float factor) {
      // Measuring windows and changing the look-and-feel's defaults are
      // both for the EDT only. Wait for it: at startup the windows are built
      // on the calling thread right after this, and need the new scale.
      if (!SwingUtilities.isEventDispatchThread()) {
         try {
            SwingUtilities.invokeAndWait(() -> apply(factor));
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
         } catch (InvocationTargetException e) {
            ReportingUtils.logError(e, "Failed to apply the UI scale");
         }
         return;
      }
      final float before = UiScale.fontSize(1.0f);
      final Map<Window, Dimension[]> sizesBefore = UiRescaler.contentSizes();
      // Only these were built under the old scale; a window created after
      // this point already has the new one and must not be scaled again.
      final Window[] windowsBefore = Window.getWindows();
      UiScale.apply(factor);
      final float ratio = UiScale.fontSize(1.0f) / before;
      SwingUtilities.invokeLater(() -> {
         for (Window w : windowsBefore) {
            UiRescaler.rescale(w, ratio, sizesBefore.get(w));
         }
      });
   }

   @Override
   public int scale(int pixels) {
      return UiScale.scale(pixels);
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
   public Icon icon(URL url) {
      return ScaledIcon.of(url);
   }

   @Override
   public Icon icon(Image image) {
      return ScaledIcon.of(image);
   }

   @Override
   public void fitRowHeight(JTable table) {
      UiScale.fitRowHeight(table);
   }
}
