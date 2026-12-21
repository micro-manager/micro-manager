package org.micromanager.internal.utils;

import java.awt.Canvas;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dialog;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Frame;
import java.awt.Rectangle;
import java.awt.Window;
import javax.swing.JComponent;
import javax.swing.JMenu;
import javax.swing.JPanel;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import javax.swing.border.Border;
import javax.swing.border.TitledBorder;
import javax.swing.plaf.UIResource;
import javax.swing.table.TableColumn;

/**
 * Adjusts windows that already exist to a change of the UI scale (see
 * {@link UiScale}), so that the change shows without a restart.
 *
 * <p>The look-and-feel only replaces its own default fonts. Everything a
 * window pinned itself when it was built (fonts, component sizes, table
 * column widths, absolute positions) is multiplied here by the ratio between
 * the new and the old scale. Sizes that code computes again later are not
 * known here and keep their own logic.
 */
public final class UiRescaler {
   // Sizes at or above this are "unlimited" markers, not real lengths.
   private static final int UNLIMITED = 10000;

   private UiRescaler() {
   }

   /**
    * Rescales a window and everything in it. Must be called on the EDT, after
    * the new scale was applied.
    *
    * @param window window to adjust
    * @param ratio new scale divided by the scale the window was built with
    */
   public static void rescale(Window window, float ratio) {
      if (Math.abs(ratio - 1.0f) < 0.001f) {
         return;
      }
      try {
         rescaleTree(window, ratio);
         SwingUtilities.updateComponentTreeUI(window);
         resize(window, ratio);
         window.validate();
         window.repaint();
      } catch (RuntimeException e) {
         // One odd window should not keep the others from adjusting.
         ReportingUtils.logError(e, "Failed to rescale window " + window.getName());
      }
   }

   private static void rescaleTree(Component c, float ratio) {
      if (c instanceof JComponent) {
         rescaleComponent((JComponent) c, ratio);
      }
      if (c instanceof JMenu) {
         for (Component item : ((JMenu) c).getMenuComponents()) {
            rescaleTree(item, ratio);
         }
      }
      if (c instanceof Container) {
         Container container = (Container) c;
         boolean absolute = c instanceof JPanel && container.getLayout() == null;
         for (Component child : container.getComponents()) {
            if (absolute) {
               Rectangle b = child.getBounds();
               child.setBounds(scale(b.x, ratio), scale(b.y, ratio),
                     scale(b.width, ratio), scale(b.height, ratio));
            }
            rescaleTree(child, ratio);
         }
      }
   }

   private static void rescaleComponent(JComponent c, float ratio) {
      // Fonts from the look-and-feel are replaced by updateComponentTreeUI.
      Font font = c.getFont();
      if (c.isFontSet() && font != null && !(font instanceof UIResource)) {
         c.setFont(font.deriveFont(font.getSize2D() * ratio));
      }
      if (c.isMinimumSizeSet()) {
         c.setMinimumSize(scale(c.getMinimumSize(), ratio));
      }
      if (c.isPreferredSizeSet()) {
         c.setPreferredSize(scale(c.getPreferredSize(), ratio));
      }
      if (c.isMaximumSizeSet()) {
         c.setMaximumSize(scale(c.getMaximumSize(), ratio));
      }
      Border border = c.getBorder();
      if (border instanceof TitledBorder) {
         TitledBorder titled = (TitledBorder) border;
         Font titleFont = titled.getTitleFont();
         if (titleFont != null && !(titleFont instanceof UIResource)) {
            titled.setTitleFont(titleFont.deriveFont(titleFont.getSize2D() * ratio));
         }
      }
      if (c instanceof JTable) {
         rescaleTable((JTable) c, ratio);
      }
   }

   private static void rescaleTable(JTable table, float ratio) {
      // DaytimeNighttime.Table derives its row height from its font.
      if (!(table instanceof DaytimeNighttime.Table)) {
         table.setRowHeight(Math.max(1, scale(table.getRowHeight(), ratio)));
      }
      for (int i = 0; i < table.getColumnModel().getColumnCount(); i++) {
         TableColumn column = table.getColumnModel().getColumn(i);
         final int min = scale(column.getMinWidth(), ratio);
         final int pref = scale(column.getPreferredWidth(), ratio);
         final int width = scale(column.getWidth(), ratio);
         final int max = scale(column.getMaxWidth(), ratio);
         // Widen the limits before, and narrow them after, the values they clamp.
         column.setMinWidth(0);
         column.setMaxWidth(Integer.MAX_VALUE);
         column.setPreferredWidth(pref);
         column.setWidth(width);
         column.setMinWidth(min);
         column.setMaxWidth(max);
      }
   }

   private static void resize(Window window, float ratio) {
      if (containsCanvas(window)) {
         // Image windows size themselves around their image.
         return;
      }
      if (window.isMinimumSizeSet()) {
         window.setMinimumSize(scale(window.getMinimumSize(), ratio));
      }
      int width = scale(window.getWidth(), ratio);
      int height = scale(window.getHeight(), ratio);
      if (JavaUtils.isMac() && !isResizable(window)) {
         // The macOS look-and-feel does not size its controls (buttons,
         // checkboxes, the title bar) in proportion to the font, so a window
         // scaled down by the ratio can be too small for its contents. The
         // user can not correct that in a window of fixed size.
         window.invalidate();
         Dimension preferred = window.getPreferredSize();
         width = Math.max(width, preferred.width);
         height = Math.max(height, preferred.height);
      }
      window.setSize(width, height);
   }

   private static boolean isResizable(Window window) {
      if (window instanceof Dialog) {
         return ((Dialog) window).isResizable();
      }
      if (window instanceof Frame) {
         return ((Frame) window).isResizable();
      }
      return true;
   }

   private static boolean containsCanvas(Container container) {
      for (Component child : container.getComponents()) {
         if (child instanceof Canvas
               || (child instanceof Container && containsCanvas((Container) child))) {
            return true;
         }
      }
      return false;
   }

   private static Dimension scale(Dimension size, float ratio) {
      return new Dimension(scale(size.width, ratio), scale(size.height, ratio));
   }

   private static int scale(int length, float ratio) {
      return length >= UNLIMITED ? length : Math.round(length * ratio);
   }
}
