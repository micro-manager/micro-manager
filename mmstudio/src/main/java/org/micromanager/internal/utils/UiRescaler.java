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
import java.util.HashMap;
import java.util.Map;
import javax.swing.AbstractButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JMenu;
import javax.swing.JPanel;
import javax.swing.JTable;
import javax.swing.RootPaneContainer;
import javax.swing.SwingUtilities;
import javax.swing.border.Border;
import javax.swing.border.TitledBorder;
import javax.swing.plaf.UIResource;
import javax.swing.table.TableColumn;
import javax.swing.text.JTextComponent;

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
   /**
    * Root pane client property; when {@code Boolean.TRUE}, the window is
    * packed after rescaling instead of having its size multiplied.
    */
   public static final String PACK_ON_RESCALE = "org.micromanager.packOnRescale";

   /**
    * Client property for any {@code JComponent}; when {@code Boolean.TRUE},
    * the fonts and sizes set on the component, and on everything inside it,
    * are left alone.
    */
   public static final String NO_RESCALE = "org.micromanager.noRescale";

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
      rescale(window, ratio, null);
   }

   /**
    * Rescales a window and everything in it. Must be called on the EDT, after
    * the new scale was applied.
    *
    * <p>If the sizes of the window's contents under the old scale are given,
    * the window grows or shrinks as much as its contents do, so that it keeps
    * its size relative to them. Otherwise its size is multiplied by the ratio.
    *
    * @param window window to adjust
    * @param ratio new scale divided by the scale the window was built with
    * @param sizesBefore the window's entry in {@link #contentSizes()} under
    *                    the old scale; may be null
    */
   public static void rescale(Window window, float ratio, Dimension[] sizesBefore) {
      if (Math.abs(ratio - 1.0f) < 0.001f) {
         return;
      }
      try {
         // Taken now: updating the UI lays the window out again.
         final Map<Component, Dimension> textSizes = new HashMap<>();
         collectTextSizes(window, textSizes);
         rescaleTree(window, ratio);
         SwingUtilities.updateComponentTreeUI(window);
         resize(window, ratio, sizesBefore, textSizes);
         window.validate();
         window.repaint();
      } catch (RuntimeException e) {
         // One odd window should not keep the others from adjusting.
         ReportingUtils.logError(e, "Failed to rescale window " + window.getName());
      }
   }

   /**
    * Rescales a component tree that was not part of any window while the UI
    * scale changed, and so was not reached then. Must be called on the EDT.
    *
    * @param root top of the component tree
    * @param ratio current scale divided by the scale the tree was last at
    */
   public static void rescaleDetached(Component root, float ratio) {
      if (Math.abs(ratio - 1.0f) < 0.001f) {
         return;
      }
      rescaleTree(root, ratio);
      SwingUtilities.updateComponentTreeUI(root);
   }

   /**
    * Returns the sizes that the contents of all windows ask for. To be
    * called on the EDT before the new scale is applied, for use by
    * {@link #rescale(Window, float, Dimension[])}.
    */
   public static Map<Window, Dimension[]> contentSizes() {
      Map<Window, Dimension[]> sizes = new HashMap<>();
      for (Window window : Window.getWindows()) {
         try {
            sizes.put(window, measure(window));
         } catch (RuntimeException e) {
            ReportingUtils.logError(e, "Failed to measure window " + window.getName());
         }
      }
      return sizes;
   }

   private static void rescaleTree(Component c, float ratio) {
      if (c instanceof JComponent && Boolean.TRUE.equals(
            ((JComponent) c).getClientProperty(NO_RESCALE))) {
         // Opted out, along with everything inside it.
         return;
      }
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
         c.setFont(font.deriveFont(scaleFontSize(font, ratio)));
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
            titled.setTitleFont(titleFont.deriveFont(scaleFontSize(titleFont, ratio)));
         }
      }
      if (c instanceof JTable) {
         rescaleTable((JTable) c, ratio);
      }
      // A disabled icon that the look-and-feel derived still has the old size.
      if (c instanceof AbstractButton) {
         AbstractButton button = (AbstractButton) c;
         if (button.getIcon() instanceof ScaledIcon
               && button.getDisabledIcon() instanceof UIResource) {
            button.setDisabledIcon(null);
         }
      } else if (c instanceof JLabel) {
         JLabel label = (JLabel) c;
         if (label.getIcon() instanceof ScaledIcon
               && label.getDisabledIcon() instanceof UIResource) {
            label.setDisabledIcon(null);
         }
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

   // Preferred and minimum size of the contents. A window smaller than its
   // preferred size is governed by the minimum, which may scale differently.
   private static Dimension[] measure(Window window) {
      Component contents = window instanceof RootPaneContainer
            ? ((RootPaneContainer) window).getRootPane() : window;
      return new Dimension[] {contents.getPreferredSize(), contents.getMinimumSize()};
   }

   private static void resize(Window window, float ratio, Dimension[] sizesBefore,
         Map<Component, Dimension> textSizes) {
      if (containsCanvas(window)) {
         // Image windows size themselves around their image.
         return;
      }
      if (window instanceof Frame
            && (((Frame) window).getExtendedState() & Frame.MAXIMIZED_BOTH) != 0) {
         // A maximized window fills its screen whatever the scale; giving
         // it a size would leave it maximized in name only.
         if (window.isMinimumSizeSet()) {
            window.setMinimumSize(scale(window.getMinimumSize(), ratio));
         }
         return;
      }
      if (window instanceof RootPaneContainer && Boolean.TRUE.equals(((RootPaneContainer) window)
            .getRootPane().getClientProperty(PACK_ON_RESCALE))) {
         final int centerX = window.getX() + window.getWidth() / 2;
         final int centerY = window.getY() + window.getHeight() / 2;
         scaleTextSizes(textSizes, ratio);
         invalidateTree(window);
         if (window.isMinimumSizeSet()) {
            window.setMinimumSize(scale(window.getMinimumSize(), ratio));
         }
         window.pack();
         window.setLocation(centerX - window.getWidth() / 2, centerY - window.getHeight() / 2);
         return;
      }
      if (sizesBefore == null) {
         if (window.isMinimumSizeSet()) {
            window.setMinimumSize(scale(window.getMinimumSize(), ratio));
         }
         setSize(window, scale(window.getWidth(), ratio), scale(window.getHeight(), ratio));
         return;
      }
      scaleTextSizes(textSizes, ratio);
      invalidateTree(window);
      final Dimension[] sizesAfter = measure(window);
      final Component contents = window instanceof RootPaneContainer
            ? ((RootPaneContainer) window).getRootPane() : window;
      // Title bar and borders do not scale.
      final int frameWidth = window.getWidth() - contents.getWidth();
      final int frameHeight = window.getHeight() - contents.getHeight();
      final int width = frameWidth + follow(contents.getWidth(), ratio, sizesBefore[1].width,
            sizesBefore[0].width, sizesAfter[1].width, sizesAfter[0].width);
      final int height = frameHeight + follow(contents.getHeight(), ratio, sizesBefore[1].height,
            sizesBefore[0].height, sizesAfter[1].height, sizesAfter[0].height);
      // A minimum left larger than the new size would override it.
      if (window.isMinimumSizeSet()) {
         Dimension minimum = window.getMinimumSize();
         window.setMinimumSize(new Dimension(
               frameWidth + follow(minimum.width - frameWidth, ratio, sizesBefore[1].width,
                     sizesBefore[0].width, sizesAfter[1].width, sizesAfter[0].width),
               frameHeight + follow(minimum.height - frameHeight, ratio, sizesBefore[1].height,
                     sizesBefore[0].height, sizesAfter[1].height, sizesAfter[0].height)));
      }
      setSize(window, width, height);
   }

   private static void setSize(Window window, int width, int height) {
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

   /**
    * Returns the length that relates to the new minimum and preferred length
    * of the contents the way the given length relates to the old ones: the
    * same proportion of them outside that range, the same position within
    * it. That makes a change of scale and its reverse cancel out.
    */
   private static int follow(int length, float ratio, int minBefore, int prefBefore,
         int minAfter, int prefAfter) {
      if (length <= 0 || minBefore <= 0 || prefBefore <= 0 || minAfter <= 0 || prefAfter <= 0
            || minBefore > prefBefore || minAfter > prefAfter) {
         return scale(length, ratio);
      }
      final float result;
      if (length >= prefBefore) {
         result = (float) length * prefAfter / prefBefore;
      } else if (length <= minBefore) {
         result = (float) length * minAfter / minBefore;
      } else {
         result = minAfter + (float) (length - minBefore) * (prefAfter - minAfter)
               / (prefBefore - minBefore);
      }
      // Never further than the scale itself changed, nor the other way.
      return Math.round(Math.max(length * Math.min(1.0f, ratio),
            Math.min(length * Math.max(1.0f, ratio), result)));
   }

   private static void invalidateTree(Container container) {
      for (Component child : container.getComponents()) {
         if (child instanceof Container) {
            invalidateTree((Container) child);
         }
      }
      container.invalidate();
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

   // Rounded, so that repeated changes do not leave sizes like 11.999999.
   private static float scaleFontSize(Font font, float ratio) {
      return Math.round(font.getSize2D() * ratio * 100.0f) / 100.0f;
   }

   // A wrapping text component prefers the width it has, which would keep
   // its window from following the scale back down; so scale that width too.
   private static void collectTextSizes(Container container, Map<Component, Dimension> sizes) {
      boolean absolute = container instanceof JPanel && container.getLayout() == null;
      for (Component child : container.getComponents()) {
         if (child instanceof JTextComponent && !absolute) {
            sizes.put(child, child.getSize());
         } else if (child instanceof Container) {
            collectTextSizes((Container) child, sizes);
         }
      }
   }

   private static void scaleTextSizes(Map<Component, Dimension> sizes, float ratio) {
      for (Map.Entry<Component, Dimension> e : sizes.entrySet()) {
         e.getKey().setSize(scale(e.getValue(), ratio));
      }
   }
}
