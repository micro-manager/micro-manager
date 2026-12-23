package org.micromanager.explorer;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Rectangle2D;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import net.miginfocom.swing.MigLayout;
import org.micromanager.ApplicationUiScale;
import org.micromanager.imageprocessing.Viridis;
import org.micromanager.internal.utils.WindowPositioning;

/**
 * Companion window to {@link RefineZFrame}: draws every position the current ROI will generate,
 * colour coded by the Z it will receive from the Refine-Z reference points, next to a colour bar
 * that maps colours to heights.
 *
 * <p>The window only displays; {@link ExplorerManager} pushes a fresh snapshot through
 * {@link #setData} whenever the reference points, the interpolation method or the ROI change.</p>
 */
public class RefineZMapFrame extends JFrame {

   private static final Color NO_Z_COLOR = new Color(128, 128, 128);
   private static final Color BACKGROUND = new Color(40, 40, 40);
   private static final int MARGIN = 10;
   private static final int MARKER_RADIUS = 5;
   private static final int BAR_LABELS = 5;

   /** One position to be generated: its centre in canvas pixels and its Z per Z stage. */
   static final class Cell {
      private final double centerX;
      private final double centerY;
      private final String label;
      private final double[] z;

      /**
       * Creates a cell.
       *
       * @param centerX centre x in full-resolution canvas pixels
       * @param centerY centre y in full-resolution canvas pixels
       * @param label position label, shown in the tooltip
       * @param z Z per Z stage, in the order of the stage list; NaN when not assigned
       */
      Cell(double centerX, double centerY, String label, double[] z) {
         this.centerX = centerX;
         this.centerY = centerY;
         this.label = label;
         this.z = z;
      }
   }

   /** One Refine-Z reference point: its location in canvas pixels and its measured Z. */
   static final class Marker {
      private final double x;
      private final double y;
      private final double[] z;

      /**
       * Creates a marker.
       *
       * @param x x in full-resolution canvas pixels
       * @param y y in full-resolution canvas pixels
       * @param z measured Z per Z stage, in the order of the stage list; NaN when missing
       */
      Marker(double x, double y, double[] z) {
         this.x = x;
         this.y = y;
         this.z = z;
      }
   }

   private final JLabel stageLabel_;
   private final JComboBox<String> stageCombo_;
   private final MapPanel mapPanel_;
   private final ColorBarPanel barPanel_;

   private List<String> stages_ = Collections.emptyList();
   private List<Cell> cells_ = Collections.emptyList();
   private List<Marker> markers_ = Collections.emptyList();
   private double cellW_ = 1.0;
   private double cellH_ = 1.0;
   private double zMin_ = Double.NaN;
   private double zMax_ = Double.NaN;
   // True while the stage combo is being repopulated, so its listener ignores the changes.
   private boolean updatingCombo_ = false;

   private final ApplicationUiScale ui_;

   /**
    * Constructs the Z map window.
    *
    * @param explorerManager notified when the user closes this window
    * @param owner window next to which this one first appears
    */
   public RefineZMapFrame(ExplorerManager explorerManager, Window owner,
         final ApplicationUiScale ui) {
      ui_ = ui;
      setTitle("Refine Z map");
      URL iconUrl = getClass().getResource("/org/micromanager/icons/microscope.gif");
      if (iconUrl != null) {
         setIconImage(Toolkit.getDefaultToolkit().getImage(iconUrl));
      }
      setDefaultCloseOperation(javax.swing.WindowConstants.HIDE_ON_CLOSE);
      addWindowListener(new WindowAdapter() {
         @Override
         public void windowClosing(WindowEvent e) {
            explorerManager.onRefineZMapClosedByUser();
         }
      });
      setLayout(new MigLayout("fill, insets 4, hidemode 3", "[grow,fill][]", "[][grow,fill]"));

      stageLabel_ = new JLabel("Z stage:");
      stageCombo_ = new JComboBox<>();
      stageCombo_.addActionListener(e -> {
         if (!updatingCombo_) {
            refresh();
         }
      });
      add(stageLabel_, "span 2, split 2, growx 0");
      add(stageCombo_, "growx 0, wrap");

      mapPanel_ = new MapPanel();
      barPanel_ = new ColorBarPanel();
      add(mapPanel_, "grow, push");
      add(barPanel_, "growy");

      setSize(ui_.scale(540), ui_.scale(420));
      if (owner != null) {
         setLocation(owner.getX() + owner.getWidth() + 10, owner.getY());
      }
      WindowPositioning.setUpBoundsMemory(this, this.getClass(), null);
      refresh();
   }

   /**
    * Replaces the displayed data. Safe to call from any thread.
    *
    * @param stages names of the Z stages, in the order used by the Z arrays
    * @param cellW width of one position's field of view, in canvas pixels
    * @param cellH height of one position's field of view, in canvas pixels
    * @param cells positions to be generated
    * @param markers Refine-Z reference points
    */
   public void setData(List<String> stages, double cellW, double cellH,
                       List<Cell> cells, List<Marker> markers) {
      final List<String> stagesCopy = new ArrayList<>(stages);
      final List<Cell> cellsCopy = new ArrayList<>(cells);
      final List<Marker> markersCopy = new ArrayList<>(markers);
      Runnable apply = () -> {
         cells_ = cellsCopy;
         markers_ = markersCopy;
         cellW_ = Math.max(1.0, cellW);
         cellH_ = Math.max(1.0, cellH);
         if (!stagesCopy.equals(stages_)) {
            Object selected = stageCombo_.getSelectedItem();
            stages_ = stagesCopy;
            updatingCombo_ = true;
            try {
               stageCombo_.removeAllItems();
               for (String stage : stages_) {
                  stageCombo_.addItem(stage);
               }
               if (selected != null && stages_.contains(selected)) {
                  stageCombo_.setSelectedItem(selected);
               }
            } finally {
               updatingCombo_ = false;
            }
         }
         refresh();
      };
      if (SwingUtilities.isEventDispatchThread()) {
         apply.run();
      } else {
         SwingUtilities.invokeLater(apply);
      }
   }

   private int stageIndex() {
      return Math.max(0, stageCombo_.getSelectedIndex());
   }

   private static double zOf(double[] z, int stageIndex) {
      return stageIndex < z.length ? z[stageIndex] : Double.NaN;
   }

   /** Recomputes the colour range for the selected stage and repaints. */
   private void refresh() {
      boolean multiStage = stages_.size() > 1;
      stageLabel_.setVisible(multiStage);
      stageCombo_.setVisible(multiStage);
      int index = stageIndex();
      double min = Double.POSITIVE_INFINITY;
      double max = Double.NEGATIVE_INFINITY;
      for (Cell cell : cells_) {
         double z = zOf(cell.z, index);
         if (!Double.isNaN(z)) {
            min = Math.min(min, z);
            max = Math.max(max, z);
         }
      }
      for (Marker marker : markers_) {
         double z = zOf(marker.z, index);
         if (!Double.isNaN(z)) {
            min = Math.min(min, z);
            max = Math.max(max, z);
         }
      }
      boolean haveZ = min <= max;
      zMin_ = haveZ ? min : Double.NaN;
      zMax_ = haveZ ? max : Double.NaN;
      revalidate();
      repaint();
   }

   private boolean flatRange() {
      return zMax_ - zMin_ < 1e-9;
   }

   private Color colorFor(double z) {
      if (Double.isNaN(z) || Double.isNaN(zMin_)) {
         return NO_Z_COLOR;
      }
      if (flatRange()) {
         return Viridis.color(0.5);
      }
      return Viridis.color((z - zMin_) / (zMax_ - zMin_));
   }

   private String formatZ(double z) {
      double range = Double.isNaN(zMin_) ? 0.0 : zMax_ - zMin_;
      return String.format(range >= 100.0 ? "%.1f" : "%.2f", z);
   }

   /** Draws the positions as coloured cells and the reference points as circles. */
   private final class MapPanel extends JPanel {
      private double scale_ = 1.0;
      private double originX_ = 0.0;
      private double originY_ = 0.0;

      private MapPanel() {
         setBackground(BACKGROUND);
         setPreferredSize(ui_.dim(400, 360));
         // A non-null tooltip text is needed for getToolTipText(MouseEvent) to be consulted.
         setToolTipText("");
      }

      /** Fits the data to the panel; returns false when there is nothing to draw. */
      private boolean computeTransform() {
         double minX = Double.POSITIVE_INFINITY;
         double minY = Double.POSITIVE_INFINITY;
         double maxX = Double.NEGATIVE_INFINITY;
         double maxY = Double.NEGATIVE_INFINITY;
         for (Cell cell : cells_) {
            minX = Math.min(minX, cell.centerX - cellW_ / 2.0);
            maxX = Math.max(maxX, cell.centerX + cellW_ / 2.0);
            minY = Math.min(minY, cell.centerY - cellH_ / 2.0);
            maxY = Math.max(maxY, cell.centerY + cellH_ / 2.0);
         }
         for (Marker marker : markers_) {
            minX = Math.min(minX, marker.x);
            maxX = Math.max(maxX, marker.x);
            minY = Math.min(minY, marker.y);
            maxY = Math.max(maxY, marker.y);
         }
         if (minX > maxX) {
            return false;
         }
         double dataW = Math.max(1.0, maxX - minX);
         double dataH = Math.max(1.0, maxY - minY);
         double availW = Math.max(1.0, getWidth() - 2.0 * MARGIN);
         double availH = Math.max(1.0, getHeight() - 2.0 * MARGIN);
         scale_ = Math.min(availW / dataW, availH / dataH);
         originX_ = MARGIN + (availW - dataW * scale_) / 2.0 - minX * scale_;
         originY_ = MARGIN + (availH - dataH * scale_) / 2.0 - minY * scale_;
         return true;
      }

      private Rectangle2D.Double cellRect(Cell cell) {
         return new Rectangle2D.Double(
               originX_ + (cell.centerX - cellW_ / 2.0) * scale_,
               originY_ + (cell.centerY - cellH_ / 2.0) * scale_,
               cellW_ * scale_, cellH_ * scale_);
      }

      @Override
      protected void paintComponent(Graphics g) {
         super.paintComponent(g);
         Graphics2D g2 = (Graphics2D) g.create();
         try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                  RenderingHints.VALUE_ANTIALIAS_ON);
            if (!computeTransform()) {
               drawMessage(g2, "Draw an ROI to see the positions.");
               return;
            }
            int index = stageIndex();
            boolean outline = cellW_ * scale_ >= 6.0 && cellH_ * scale_ >= 6.0;
            for (Cell cell : cells_) {
               Rectangle2D.Double rect = cellRect(cell);
               g2.setColor(colorFor(zOf(cell.z, index)));
               g2.fill(rect);
               if (outline) {
                  g2.setColor(BACKGROUND);
                  g2.draw(rect);
               }
            }
            for (Marker marker : markers_) {
               double cx = originX_ + marker.x * scale_;
               double cy = originY_ + marker.y * scale_;
               Ellipse2D.Double dot = new Ellipse2D.Double(cx - MARKER_RADIUS,
                     cy - MARKER_RADIUS, 2.0 * MARKER_RADIUS, 2.0 * MARKER_RADIUS);
               g2.setColor(colorFor(zOf(marker.z, index)));
               g2.fill(dot);
               g2.setStroke(new BasicStroke(3f));
               g2.setColor(Color.BLACK);
               g2.draw(dot);
               g2.setStroke(new BasicStroke(1.5f));
               g2.setColor(Color.WHITE);
               g2.draw(dot);
            }
            if (Double.isNaN(zMin_)) {
               drawMessage(g2, "No Z reference points yet.");
            }
         } finally {
            g2.dispose();
         }
      }

      private void drawMessage(Graphics2D g2, String text) {
         FontMetrics fm = g2.getFontMetrics();
         int x = (getWidth() - fm.stringWidth(text)) / 2;
         int y = MARGIN + fm.getAscent();
         g2.setColor(new Color(0, 0, 0, 160));
         g2.fillRect(x - 4, y - fm.getAscent() - 2, fm.stringWidth(text) + 8, fm.getHeight() + 4);
         g2.setColor(Color.WHITE);
         g2.drawString(text, x, y);
      }

      @Override
      public String getToolTipText(MouseEvent event) {
         if (!computeTransform()) {
            return null;
         }
         int index = stageIndex();
         for (Cell cell : cells_) {
            if (cellRect(cell).contains(event.getX(), event.getY())) {
               double z = zOf(cell.z, index);
               String label = cell.label != null ? cell.label : "Position";
               return Double.isNaN(z) ? label : label + ": Z = " + formatZ(z) + " um";
            }
         }
         return null;
      }
   }

   /** Draws the colour scale with height labels. */
   private final class ColorBarPanel extends JPanel {
      private static final int BAR_WIDTH = 18;

      private ColorBarPanel() {
         setPreferredSize(ui_.dim(96, 360));
      }

      @Override
      protected void paintComponent(Graphics g) {
         super.paintComponent(g);
         Graphics2D g2 = (Graphics2D) g.create();
         try {
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                  RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            FontMetrics fm = g2.getFontMetrics();
            g2.setColor(getForeground());
            String stage = stages_.isEmpty() ? "Z" : stages_.get(stageIndex());
            g2.drawString(stage, MARGIN, MARGIN + fm.getAscent());
            g2.drawString("(um)", MARGIN, MARGIN + fm.getAscent() + fm.getHeight());
            int top = MARGIN + 2 * fm.getHeight() + 10;
            int bottom = getHeight() - MARGIN - fm.getHeight() / 2;
            int height = bottom - top;
            if (height < 10) {
               return;
            }
            if (Double.isNaN(zMin_)) {
               g2.setColor(NO_Z_COLOR);
               g2.fillRect(MARGIN, top, BAR_WIDTH, height);
               g2.setColor(getForeground());
               g2.drawRect(MARGIN, top, BAR_WIDTH, height);
               g2.drawString("no Z", MARGIN + BAR_WIDTH + 8, top + height / 2);
               return;
            }
            boolean flat = flatRange();
            for (int y = 0; y < height; y++) {
               // Highest Z at the top of the bar.
               g2.setColor(Viridis.color(flat ? 0.5 : 1.0 - (double) y / (height - 1)));
               g2.drawLine(MARGIN, top + y, MARGIN + BAR_WIDTH - 1, top + y);
            }
            g2.setColor(getForeground());
            g2.drawRect(MARGIN, top, BAR_WIDTH, height);
            int labels = flat ? 1 : BAR_LABELS;
            for (int i = 0; i < labels; i++) {
               double fraction = flat ? 0.5 : (double) i / (labels - 1);
               int y = top + (int) Math.round((1.0 - fraction) * height);
               double z = zMin_ + fraction * (zMax_ - zMin_);
               g2.drawLine(MARGIN + BAR_WIDTH, y, MARGIN + BAR_WIDTH + 4, y);
               g2.drawString(formatZ(z), MARGIN + BAR_WIDTH + 8, y + fm.getAscent() / 2 - 1);
            }
         } finally {
            g2.dispose();
         }
      }
   }
}
