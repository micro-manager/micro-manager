package org.micromanager.internal.utils;

import java.awt.Dimension;
import java.awt.Font;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import javax.swing.JPanel;
import javax.swing.UIManager;
import javax.swing.plaf.FontUIResource;
import net.miginfocom.layout.PlatformDefaults;
import net.miginfocom.swing.SwingComponentWrapper;

/**
 * Application-wide UI font scale.
 *
 * <p>A single factor (1.0 = unchanged) is applied to the default fonts of the
 * installed look-and-feel and to MigLayout's logical pixel size, so that
 * components that do not pin their own font or pixel size follow it. Code
 * that needs an explicit font or pixel size should obtain it through
 * {@link #font(int, float)} and {@link #scale(int)} so that it follows the
 * factor too.
 *
 * <p>PROTOTYPE: the factor is currently read from the system property
 * {@value #PROPERTY} (e.g. {@code -Dmm.ui.fontscale=1.25}). It has to be
 * applied once, after the look-and-feel is set and before any window is
 * created.
 */
public final class UiScale {
   public static final String PROPERTY = "mm.ui.fontscale";
   public static final float MIN_FACTOR = 0.5f;
   public static final float MAX_FACTOR = 3.0f;

   private static float factor_ = 1.0f;

   private UiScale() {
   }

   /**
    * Returns the current font scale factor (1.0 = look-and-feel default).
    */
   public static float getFactor() {
      return factor_;
   }

   /**
    * Reads the factor from the system property and applies it. Call after
    * setting the look-and-feel and before creating any windows.
    */
   public static void applyFromSystemProperty() {
      String value = System.getProperty(PROPERTY);
      if (value == null) {
         return;
      }
      try {
         apply(Float.parseFloat(value));
      } catch (NumberFormatException e) {
         ReportingUtils.logError("Ignoring invalid value for " + PROPERTY + ": " + value);
      }
   }

   /**
    * Scales the look-and-feel default fonts and MigLayout's logical pixels
    * by the given factor, relative to their current values. Intended to be
    * called once per look-and-feel installation.
    */
   public static void apply(float factor) {
      factor = Math.max(MIN_FACTOR, Math.min(MAX_FACTOR, factor));
      factor_ = factor;
      if (factor == 1.0f) {
         return;
      }

      final float migHorBefore = migPixelFactor(true);
      final float migVertBefore = migPixelFactor(false);

      // Collect first, then replace: some look-and-feels derive fonts from
      // one another, and replacing while iterating could scale those twice.
      Map<Object, Font> fonts = new HashMap<>();
      for (Object key : new ArrayList<>(UIManager.getLookAndFeelDefaults().keySet())) {
         Object value = UIManager.get(key);
         if (value instanceof Font) {
            fonts.put(key, (Font) value);
         }
      }
      for (Map.Entry<Object, Font> e : fonts.entrySet()) {
         Font f = e.getValue();
         UIManager.put(e.getKey(), new FontUIResource(f.deriveFont(f.getSize2D() * factor)));
      }

      // MigLayout treats unit-less sizes ("w 110!") as logical pixels. Some
      // look-and-feels (FlatLaf) make logical pixels follow the default font
      // by themselves; for the others, set the scale factor explicitly,
      // preserving whatever DPI scaling MigLayout was already applying.
      if (!follows(migHorBefore, migPixelFactor(true), factor)) {
         PlatformDefaults.setHorizontalScaleFactor(1.0f);
         PlatformDefaults.setHorizontalScaleFactor(
               migHorBefore * factor / migPixelFactor(true));
      }
      if (!follows(migVertBefore, migPixelFactor(false), factor)) {
         PlatformDefaults.setVerticalScaleFactor(1.0f);
         PlatformDefaults.setVerticalScaleFactor(
               migVertBefore * factor / migPixelFactor(false));
      }
   }

   /**
    * Returns a font of the look-and-feel's default family at the given
    * unscaled point size, scaled by the current factor.
    */
   public static Font font(int style, float basePointSize) {
      Font base = UIManager.getFont("Label.font");
      if (base == null) {
         base = new Font(Font.DIALOG, Font.PLAIN, 12);
      }
      return base.deriveFont(style, basePointSize * factor_);
   }

   /**
    * Scales a pixel length by the current factor.
    */
   public static int scale(int pixels) {
      return Math.round(pixels * factor_);
   }

   /**
    * Scales a pixel size by the current factor.
    */
   public static Dimension scale(Dimension size) {
      return new Dimension(scale(size.width), scale(size.height));
   }

   private static float migPixelFactor(boolean horizontal) {
      return new SwingComponentWrapper(new JPanel()).getPixelUnitFactor(horizontal);
   }

   private static boolean follows(float before, float after, float factor) {
      // Look-and-feels round their scale (FlatLaf: to 0.25 steps), so accept
      // any clear move in the direction of the requested factor.
      float actual = after / before;
      return Math.abs(actual - factor) < Math.abs(1.0f - factor) / 2;
   }
}
