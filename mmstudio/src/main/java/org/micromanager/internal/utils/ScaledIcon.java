package org.micromanager.internal.utils;

import java.awt.Component;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.image.BufferedImage;
import java.awt.image.FilteredImageSource;
import java.awt.image.RGBImageFilter;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.imageio.ImageIO;
import javax.swing.ImageIcon;

/**
 * An icon whose size follows the application-wide UI scale (see
 * {@link UiScale}).
 *
 * <p>The size is determined each time it is asked for, so an icon may be
 * kept in a static field and still follows later changes of the scale. When
 * a double-resolution version of a resource exists ({@code name@2x.png} next
 * to {@code name.png}), it is used whenever the icon is drawn larger than its
 * design size, whether because of the UI scale or a HiDPI screen.
 *
 * <p>This is an {@code ImageIcon} so that look-and-feels can derive a
 * disabled version from it.
 */
public final class ScaledIcon extends ImageIcon {
   private static final long serialVersionUID = 1L;
   private static final String HI_RES_SUFFIX = "@2x";
   private static final Map<String, ScaledIcon> cache_ = new ConcurrentHashMap<>();

   private final transient Image base_;
   // Twice the size of base_; null if not available.
   private final transient Image hiRes_;
   private final int baseWidth_;
   private final int baseHeight_;
   private transient BufferedImage rendered_;

   private ScaledIcon(Image base, Image hiRes) {
      super(base);
      base_ = base;
      hiRes_ = hiRes;
      baseWidth_ = Math.max(1, super.getIconWidth());
      baseHeight_ = Math.max(1, super.getIconHeight());
   }

   /**
    * Returns the icon for a classpath resource of Micro-Manager itself,
    * e.g. {@code "/org/micromanager/icons/cancel.png"}.
    *
    * @param path absolute resource path
    * @return the icon, or null if there is no such resource
    */
   public static ScaledIcon get(String path) {
      return get(path, ScaledIcon.class);
   }

   /**
    * Returns the icon for a classpath resource, located the way
    * {@code context.getResource(path)} locates it. For plugins, whose
    * resources live in their own jar.
    *
    * @param path    resource path
    * @param context class whose class loader has the resource
    * @return the icon, or null if there is no such resource
    */
   public static ScaledIcon get(String path, Class<?> context) {
      String key = context.getName() + '|' + path;
      ScaledIcon icon = cache_.get(key);
      if (icon == null) {
         icon = of(context.getResource(path));
         if (icon != null) {
            cache_.put(key, icon);
         }
      }
      return icon;
   }

   /**
    * Returns an icon for the image at the given location.
    *
    * @param url location of a PNG, GIF or JPEG image; may be null
    * @return the icon, or null if the image cannot be read
    */
   public static ScaledIcon of(URL url) {
      Image base = read(url);
      if (base == null) {
         if (url != null) {
            ReportingUtils.logError("Cannot read icon " + url);
         }
         return null;
      }
      return new ScaledIcon(base, read(hiResVersionOf(url)));
   }

   /**
    * Returns an icon showing the given image, which is taken to be drawn
    * for a standard-resolution screen at the default UI scale.
    *
    * @param image a fully loaded image
    * @return the icon
    */
   public static ScaledIcon of(Image image) {
      return new ScaledIcon(image, null);
   }

   /**
    * Returns a copy of this icon with the given filter applied to its pixels.
    */
   public ScaledIcon filtered(RGBImageFilter filter) {
      return new ScaledIcon(filter(base_, filter),
            hiRes_ == null ? null : filter(hiRes_, filter));
   }

   @Override
   public int getIconWidth() {
      return Math.max(1, Math.round(UiScale.fontSize(baseWidth_)));
   }

   @Override
   public int getIconHeight() {
      return Math.max(1, Math.round(UiScale.fontSize(baseHeight_)));
   }

   @Override
   public synchronized void paintIcon(Component c, Graphics g, int x, int y) {
      Graphics2D g2 = (Graphics2D) g.create();
      try {
         final int width = getIconWidth();
         final int height = getIconHeight();
         // A HiDPI screen shows up as a scaling transform on the graphics.
         final double screenWidth = width * Math.abs(g2.getTransform().getScaleX());
         draw(g2, sourceFor(screenWidth), x, y, width, height);
      } finally {
         g2.dispose();
      }
   }

   /**
    * Returns the icon's image at the size the icon has right now.
    */
   @Override
   public synchronized Image getImage() {
      final int width = getIconWidth();
      final int height = getIconHeight();
      if (rendered_ == null || rendered_.getWidth() != width
            || rendered_.getHeight() != height) {
         BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
         Graphics2D g2 = image.createGraphics();
         try {
            draw(g2, sourceFor(width), 0, 0, width, height);
         } finally {
            g2.dispose();
         }
         rendered_ = image;
      }
      return rendered_;
   }

   private Image sourceFor(double screenWidth) {
      return hiRes_ != null && screenWidth > baseWidth_ + 0.5 ? hiRes_ : base_;
   }

   private static void draw(Graphics2D g2, Image source, int x, int y, int width, int height) {
      g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
            RenderingHints.VALUE_INTERPOLATION_BICUBIC);
      g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
      g2.drawImage(source, x, y, width, height, null);
   }

   private static Image read(URL url) {
      if (url == null) {
         return null;
      }
      try {
         return ImageIO.read(url);
      } catch (IOException | RuntimeException e) {
         // Includes the double-resolution version simply not existing.
         return null;
      }
   }

   private static URL hiResVersionOf(URL url) {
      String location = url.toExternalForm();
      int dot = location.lastIndexOf('.');
      if (dot < location.lastIndexOf('/') || location.indexOf('?') >= 0) {
         return null;
      }
      try {
         return new URL(location.substring(0, dot) + HI_RES_SUFFIX + location.substring(dot));
      } catch (MalformedURLException e) {
         return null;
      }
   }

   private static Image filter(Image image, RGBImageFilter filter) {
      // Through ImageIcon, which waits until the filtered image is complete.
      return new ImageIcon(Toolkit.getDefaultToolkit().createImage(
            new FilteredImageSource(image.getSource(), filter))).getImage();
   }
}
