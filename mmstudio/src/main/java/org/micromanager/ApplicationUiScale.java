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
import javax.swing.Icon;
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
 * button.setIcon(ui.icon(MyPlugin.class.getResource("/org/example/icons/run.png")));
 * }</pre>
 *
 * <p>Request fonts and sizes when building a component; do not keep them in
 * static fields, since the scale may change. Code that draws by itself
 * should request them each time it draws.
 *
 * <p>Text and graphics that are part of an image (overlays, annotations)
 * should not use this interface: they belong to the image, not to the user
 * interface.
 */
public interface ApplicationUiScale {
   /**
    * Returns the scale factor in effect, as chosen by the user. Use this to
    * show or store the setting; use the conversion methods for sizes, since
    * those also account for scaling on high resolution screens.
    *
    * @return scale factor; 1.0 is the default size
    */
   float getFactor();

   /**
    * Sets the scale factor and stores it in the user profile. Windows that
    * are open are adjusted; a window that does not adjust completely will do
    * so when it is opened again.
    *
    * <p>May be called from any thread. The change is made on the Event
    * Dispatch Thread; open windows may still be adjusting when this method
    * returns.
    *
    * @param factor scale factor; limited to the range 0.5 to 3.0
    */
   void setFactor(float factor);

   /**
    * Converts a length in unscaled pixels to screen pixels.
    *
    * @param pixels unscaled length
    * @return length at the current scale
    */
   int scale(int pixels);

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
    * scale changes. If an image of twice the size exists next to the given
    * one, with {@code @2x} before the extension (e.g. {@code run@2x.png}),
    * it is used when the icon is drawn large.
    *
    * @param url location of the image, such as
    *            {@code MyPlugin.class.getResource("/org/example/icons/run.png")}
    * @return the icon, or null if the image can not be read
    */
   Icon icon(URL url);

   /**
    * Returns an icon that draws the given image at the current scale, also
    * after the scale changes.
    *
    * @param image image at its unscaled size
    * @return the icon
    */
   Icon icon(Image image);

   /**
    * Makes the rows of a table high enough for its font. A {@code JTable}
    * keeps a fixed row height in pixels whatever its font is; call this
    * after creating the table or setting its font.
    *
    * @param table table to adjust
    */
   void fitRowHeight(JTable table);
}
