package org.micromanager.internal.utils;

import java.awt.Dimension;
import java.awt.Font;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import javax.swing.JPanel;
import javax.swing.JTable;
import javax.swing.UIDefaults;
import javax.swing.UIManager;
import javax.swing.plaf.FontUIResource;
import net.miginfocom.layout.PlatformDefaults;
import net.miginfocom.swing.SwingComponentWrapper;

/**
 * Application-wide user interface scale.
 *
 * <p>A single factor (1.0 = unchanged) is applied to the default fonts of the
 * installed look-and-feel and to MigLayout's logical pixel size, so that
 * components that do not pin their own font or pixel size follow it. Code
 * that needs an explicit font or pixel size should obtain it through
 * {@link #font(int, float)} and {@link #scale(int)} so that it follows the
 * factor too.
 *
 * <p>The factor is stored in the user profile (see
 * {@link org.micromanager.ApplicationUiScale#setFactor(float)}). For testing,
 * the system property {@value #PROPERTY} (e.g.
 * {@code -Dmm.uiscale=1.25}) overrides the stored value.
 *
 * <p>Applying the factor affects windows created afterwards. Fonts should
 * therefore be requested when a component is built, not cached in static
 * fields.
 */
public final class UiScale {
   public static final String PROPERTY = "mm.uiscale";
   public static final float MIN_FACTOR = 0.5f;
   public static final float MAX_FACTOR = 3.0f;

   private static volatile float factor_ = 1.0f;
   private static final Set<Object> overriddenKeys_ = new HashSet<>();
   // Screen pixels per logical pixel; negative when not yet determined.
   private static volatile float pixelFactor_ = -1.0f;

   private UiScale() {
   }

   /**
    * Returns the UI scale factor in effect (1.0 = look-and-feel default).
    */
   public static float getFactor() {
      return factor_;
   }

   /**
    * Returns the given factor limited to the supported range.
    */
   public static float clamp(float factor) {
      if (Float.isNaN(factor)) {
         return 1.0f;
      }
      return Math.max(MIN_FACTOR, Math.min(MAX_FACTOR, factor));
   }

   /**
    * Applies the factor given by the system property, if any. Used at
    * startup, before the user profile is available.
    */
   public static void applyFromSystemProperty() {
      if (System.getProperty(PROPERTY) != null) {
         apply(1.0f);
      }
   }

   /**
    * Scales the look-and-feel default fonts and MigLayout's logical pixels
    * by the given factor, relative to the look-and-feel's own values. May be
    * called repeatedly; the factor does not accumulate. If the system
    * property {@value #PROPERTY} is set, it takes precedence.
    */
   public static void apply(float factor) {
      String override = System.getProperty(PROPERTY);
      if (override != null) {
         try {
            factor = Float.parseFloat(override);
         } catch (NumberFormatException e) {
            ReportingUtils.logError("Ignoring invalid value for " + PROPERTY + ": " + override);
         }
      }
      factor = clamp(factor);

      // Undo any earlier scaling, so that we always start from the
      // look-and-feel's own fonts and MigLayout's own DPI scaling.
      for (Object key : overriddenKeys_) {
         UIManager.put(key, null);
      }
      overriddenKeys_.clear();
      PlatformDefaults.setHorizontalScaleFactor(null);
      PlatformDefaults.setVerticalScaleFactor(null);
      factor_ = factor;
      pixelFactor_ = -1.0f;
      if (factor == 1.0f) {
         return;
      }

      final float migHorBefore = migPixelFactor(true);
      final float migVertBefore = migPixelFactor(false);

      // Collect first, then replace: some look-and-feels derive fonts from
      // one another, and replacing while iterating could scale those twice.
      UIDefaults lafDefaults = UIManager.getLookAndFeelDefaults();
      Map<Object, Font> fonts = new HashMap<>();
      for (Object key : new ArrayList<>(lafDefaults.keySet())) {
         Object value = lafDefaults.get(key);
         if (value instanceof Font) {
            fonts.put(key, (Font) value);
         }
      }
      for (Map.Entry<Object, Font> e : fonts.entrySet()) {
         Font f = e.getValue();
         UIManager.put(e.getKey(), new FontUIResource(f.deriveFont(f.getSize2D() * factor)));
         overriddenKeys_.add(e.getKey());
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
    * Returns the font size to use for text designed as {@code basePointSize}
    * points on a standard-resolution screen at the default scale. The result
    * is in the same logical pixels MigLayout uses for unit-less sizes, so it
    * follows the user's scale factor as well as any HiDPI scaling that the
    * look-and-feel applies through its fonts.
    */
   public static float fontSize(float basePointSize) {
      if (pixelFactor_ <= 0.0f) {
         pixelFactor_ = migPixelFactor(false);
      }
      return basePointSize * pixelFactor_;
   }

   /**
    * Returns a font of the look-and-feel's default family, sized as
    * described for {@link #fontSize(float)}.
    */
   public static Font font(int style, float basePointSize) {
      return defaultFont().deriveFont(style, fontSize(basePointSize));
   }

   /**
    * Returns a font of the given family (e.g. {@code Font.MONOSPACED}), sized
    * as described for {@link #fontSize(float)}.
    */
   public static Font font(String family, int style, float basePointSize) {
      return new Font(family, style, 1).deriveFont(fontSize(basePointSize));
   }

   /**
    * Scales a pixel length the same way font sizes are scaled.
    */
   public static int scale(int pixels) {
      return Math.round(fontSize(pixels));
   }

   /**
    * Scales a pixel size the same way font sizes are scaled.
    */
   public static Dimension scale(Dimension size) {
      return new Dimension(scale(size.width), scale(size.height));
   }

   /**
    * Returns a size of the given unscaled width and height, scaled the same
    * way font sizes are scaled.
    */
   public static Dimension dim(int width, int height) {
      return new Dimension(scale(width), scale(height));
   }

   /**
    * Returns a rectangle with all four unscaled values scaled the same way
    * font sizes are scaled. For positioning components in containers
    * without a layout manager.
    */
   public static Rectangle bounds(int x, int y, int width, int height) {
      return new Rectangle(scale(x), scale(y), scale(width), scale(height));
   }

   /**
    * Makes the rows of a table at least as high as its font needs. A plain
    * JTable keeps a fixed pixel row height regardless of its font; call this
    * after setting the table's font.
    */
   public static void fitRowHeight(JTable table) {
      Font font = table.getFont();
      if (font != null) {
         table.setRowHeight(Math.max(scale(16), table.getFontMetrics(font).getHeight()));
      }
   }

   /**
    * Returns a pixel length that was saved in the user profile, converted
    * from the scale factor it was saved under to the current one.
    *
    * @param savedPixels   the saved length; zero or less if none was saved
    * @param savedFactor   value of {@link #getFactor()} when it was saved
    * @param defaultPixels unscaled length to use if none was saved
    */
   public static int restore(int savedPixels, float savedFactor, int defaultPixels) {
      if (savedPixels <= 0) {
         return scale(defaultPixels);
      }
      if (savedFactor <= 0.0f || Float.isNaN(savedFactor)) {
         return savedPixels;
      }
      return Math.round(savedPixels * factor_ / savedFactor);
   }

   private static Font defaultFont() {
      Font base = UIManager.getFont("Label.font");
      return base != null ? base : new Font(Font.DIALOG, Font.PLAIN, 12);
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
