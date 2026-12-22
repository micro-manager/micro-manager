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
//

package org.micromanager;

import java.awt.Dimension;
import java.awt.Font;
import java.awt.Image;
import java.awt.Rectangle;
import java.net.URL;
import javax.swing.ImageIcon;
import javax.swing.JTable;

/**
 * Provides access to the size of the user interface. The user can make the
 * whole user interface (text, and controls and windows along with it) larger
 * or smaller. Access this object via {@code Studio.app().uiScale()}.
 *
 * <p><b>What happens without any effort.</b> Components that use the default
 * fonts, and MigLayout constraints without a unit (such as
 * {@code "width 110!"}), follow the scale by themselves. When the scale
 * changes, every open window is adjusted: all fonts and sizes that were set
 * explicitly on its components are multiplied by the change.
 *
 * <p><b>What code that builds a window has to do.</b> Everything given in
 * pixels or points has to be converted when the window is built, because a
 * literal such as {@code new Dimension(75, 23)} or
 * {@code new Font("Arial", Font.PLAIN, 10)} always produces the unscaled
 * size. Use the methods of this interface for that:
 *
 * <pre>{@code
 * ApplicationUiScale ui = studio.app().uiScale();
 * button.setFont(ui.font(Font.PLAIN, 10));
 * button.setPreferredSize(ui.dim(75, 23));
 * button.setIcon(ui.icon("/org/example/icons/run.png", MyPlugin.class));
 * }</pre>
 *
 * <p>Request fonts and sizes when building a component; do not keep them in
 * static fields, since the scale may change. Code that draws by itself, or
 * that otherwise needs to know when the scale changes, can subscribe to
 * {@link org.micromanager.events.UiScaleChangedEvent}.
 *
 * <p>Text and graphics that are part of an image (overlays, annotations)
 * should not use this interface: they belong to the image, not to the user
 * interface.
 */
public interface ApplicationUiScale {
   /**
    * Client property for the root pane of a window. When set to
    * {@code Boolean.TRUE}, the window is packed after a change of the scale,
    * rather than having its current size multiplied by the change. Suitable
    * for windows that the user can not resize.
    *
    * <pre>{@code
    * dialog.getRootPane().putClientProperty(
    *       ApplicationUiScale.PACK_ON_RESCALE, Boolean.TRUE);
    * }</pre>
    */
   String PACK_ON_RESCALE = "org.micromanager.packOnRescale";

   /**
    * Client property for any {@code JComponent}. When set to
    * {@code Boolean.TRUE}, a change of the scale leaves the fonts and sizes
    * that were set explicitly on this component, and on everything inside
    * it, alone. For components that adjust themselves (see
    * {@link org.micromanager.events.UiScaleChangedEvent}) or whose size
    * should not depend on the scale, such as a view on an image.
    */
   String NO_RESCALE = "org.micromanager.noRescale";

   /**
    * Returns the scale factor chosen by the user, as stored in the current
    * user profile. Use this to show or store the setting; use
    * {@link #getPixelFactor()} or the conversion methods for sizes.
    *
    * @return scale factor; 1.0 is the default size
    */
   float getFactor();

   /**
    * Sets the scale factor and stores it in the user profile. Windows that
    * are open are adjusted; a window that does not adjust completely will do
    * so when it is opened again. Posts a
    * {@link org.micromanager.events.UiScaleChangedEvent}.
    *
    * @param factor scale factor; limited to the range 0.5 to 3.0
    */
   void setFactor(float factor);

   /**
    * Returns the number of screen pixels that one unscaled pixel is drawn
    * at. This is not necessarily equal to {@link #getFactor()}: it includes
    * scaling that the look-and-feel applies on high resolution screens, and
    * the look-and-feel may round it.
    *
    * @return screen pixels per unscaled pixel
    */
   float getPixelFactor();

   /**
    * Converts a length in unscaled pixels to screen pixels.
    *
    * @param pixels unscaled length
    * @return length at the current scale
    */
   int scale(int pixels);

   /**
    * Converts a size in unscaled pixels to screen pixels.
    *
    * @param size unscaled size
    * @return size at the current scale
    */
   Dimension scale(Dimension size);

   /**
    * Returns a size, given its unscaled width and height.
    *
    * @param width  unscaled width
    * @param height unscaled height
    * @return size at the current scale
    */
   Dimension dim(int width, int height);

   /**
    * Returns a rectangle, given its unscaled position and size. All four
    * values are scaled; meant for placing components in a container that
    * has no layout manager.
    *
    * @param x      unscaled x
    * @param y      unscaled y
    * @param width  unscaled width
    * @param height unscaled height
    * @return rectangle at the current scale
    */
   Rectangle bounds(int x, int y, int width, int height);

   /**
    * Converts a font size in points, as it would be at the default scale, to
    * the size to use at the current scale.
    *
    * @param pointSize unscaled font size
    * @return font size at the current scale
    */
   float fontSize(float pointSize);

   /**
    * Returns a font of the default family of the user interface.
    *
    * @param style     style, such as {@code Font.PLAIN}
    * @param pointSize unscaled font size (the default text size is 12)
    * @return font at the current scale
    */
   Font font(int style, float pointSize);

   /**
    * Returns a font of the given family.
    *
    * @param family    font family, such as {@code Font.MONOSPACED}
    * @param style     style, such as {@code Font.PLAIN}
    * @param pointSize unscaled font size
    * @return font at the current scale
    */
   Font font(String family, int style, float pointSize);

   /**
    * Returns an icon that draws itself at the current scale, also after the
    * scale changes. If a resource of twice the size exists next to the given
    * one, with {@code @2x} before the extension (e.g. {@code run@2x.png}),
    * it is used when the icon is drawn large.
    *
    * @param path    resource path, as for {@code Class.getResource()}
    * @param context class whose class loader finds the resource
    * @return the icon, or null if there is no such resource
    */
   ImageIcon icon(String path, Class<?> context);

   /**
    * Returns an icon that draws itself at the current scale, also after the
    * scale changes.
    *
    * @param url location of the image
    * @return the icon, or null if the image can not be read
    */
   ImageIcon icon(URL url);

   /**
    * Returns an icon that draws the given image at the current scale, also
    * after the scale changes.
    *
    * @param image image at its unscaled size
    * @return the icon
    */
   ImageIcon icon(Image image);

   /**
    * Makes the rows of a table high enough for its font. A {@code JTable}
    * keeps a fixed row height in pixels whatever its font is; call this
    * after creating the table or setting its font.
    *
    * @param table table to adjust
    */
   void fitRowHeight(JTable table);
}
