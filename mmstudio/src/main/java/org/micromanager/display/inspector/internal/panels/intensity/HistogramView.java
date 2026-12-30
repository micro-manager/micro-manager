// AUTHOR:       Nenad Amodaj, nenad@amodaj.com, October 29, 2006
//               Henry Pinkard, Chris Weisiger, Mark A. Tsuchida
//
// COPYRIGHT:    2006-2015 Regents of the University of California
//               2015-2017 Open Imaging, Inc.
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

package org.micromanager.display.inspector.internal.panels.intensity;

import com.google.common.base.Preconditions;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseMotionAdapter;
import java.awt.geom.AffineTransform;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JSpinner;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.event.ChangeEvent;
import org.apache.commons.lang3.event.EventListenerSupport;
import org.micromanager.display.internal.RgbScaling;
import org.micromanager.internal.utils.UiScale;


/**
 * Draws the Histogram and handles user interactions with the histogram.
 */
public final class HistogramView extends JPanel {

   /**
    * Listener for changes in histogram min, max and gamma.
    */
   public interface Listener {
      void histogramScalingMinChanged(int component, long newMin);

      void histogramScalingMaxChanged(int component, long newMax);

      /**
       * Called when the user edits one end of the histogram axis.
       *
       * @param component component index
       * @param newRangeMin low end of the axis, as a pixel value
       * @param newRangeMax high end of the axis, as a pixel value
       */
      void histogramAxisRangeChanged(int component, double newRangeMin, double newRangeMax);

      /**
       * Called when the user sets a float scaling bound to an exact pixel value.
       *
       * <p>The long-valued callbacks above carry a histogram bin index, which quantizes a
       * float bound to one of ~256 positions. This one carries the value as typed.
       *
       * @param component component index
       * @param newMin low end of the scaling range, as a pixel value
       * @param newMax high end of the scaling range, as a pixel value
       */
      default void histogramFloatScalingChanged(int component, double newMin,
                                                double newMax) {
      }

      void histogramGammaChanged(double newGamma);
   }

   private final EventListenerSupport<Listener> listeners_ =
         new EventListenerSupport<>(Listener.class, Listener.class.getClassLoader());

   // Data state
   private static class ComponentState {
      long[] graph_ = new long[0];
      long rangeMin_ = 0;
      long rangeMax_ = 0;
      Color color_ = Color.GRAY;
      Color highlightColor_ = Color.YELLOW;
      long highlightIntensity_ = -1; // Negative = off
      long scalingMin_ = 0;
      long scalingMax_ = rangeMax_;
      // Non-null for float images: converts bin-index longs to pixel-value strings.
      FloatCoordinateMapper floatMapper_ = null;
      // Float images only: the display limits in pixel values exactly as applied to
      // the image (not rounded or clamped to the axis). NaN = unknown; the color bar
      // then falls back to the handle positions.
      double floatDisplayMin_ = Double.NaN;
      double floatDisplayMax_ = Double.NaN;
      // Integer images: the stored scaling limits before the histogram clamps them
      // to its axis. The RGB color bar derives the limits applied to the image from
      // these. Unset (hasRawScaling_ false) = fall back to the handle positions.
      boolean hasRawScaling_ = false;
      long rawScalingMin_ = 0;
      long rawScalingMax_ = 0;
      // Optional label override for the range-max tick (e.g. "1.000" for bin-index 256).
      String rangeMaxLabel_ = null;
      // Optional label override for the range-min tick, drawn at the left of the axis.
      String rangeMinLabel_ = null;

      float[] cachedInterpolatedLogScaledGraph_;
      Path2D.Float cachedPath_;
   }

   private final List<ComponentState> componentStates_ = new ArrayList<>();
   private boolean allowGammaScaling_ = true;
   private double gamma_ = 1.0;
   private boolean fillHistograms_ = true;
   private boolean plotLogIntensity_ = false;
   private boolean roiIndicatorEnabled_ = false;
   private String overlayText_ = null;
   // 256 packed RGB values used by the color bar of single-component images.
   private int[] colorBarLut_ = null;
   private boolean colorBarRgb_ = false;
   // Highest sample value of the image processor (255 for 8-bit, 65535 for 16-bit).
   // The display caps the integer display maximum to this, independent of camera
   // bit depth, so the color bar does too.
   private long sampleMax_ = Integer.MAX_VALUE;

   // Layout state
   // All in coords relative to the panel:
   private Rectangle graphRect_;
   private Rectangle scalingMinLabelRect_;
   private Rectangle scalingMaxLabelRect_;
   private Rectangle scalingMinHandleRect_;
   private Rectangle scalingMaxHandleRect_;
   private Rectangle scalingMinAreaRect_;
   private Rectangle scalingMaxAreaRect_;
   private Rectangle gammaHandleRect_;
   private Path2D.Float cachedGammaMappingPath_;

   // UI state
   private int selectedComponent_ = 0;

   private enum Handle {
      NONE,
      SCALING_MIN,
      SCALING_MAX,
      GAMMA,
   }

   private Handle handleBeingDragged_ = Handle.NONE;
   private long scalingHandleDragOriginalValue_;
   private double gammaHandleDragOriginalValue_;
   // Hit rectangles for the two axis end labels; null until laid out during painting.
   private Rectangle rangeMinLabelRect_;
   private Rectangle rangeMaxLabelRect_;
   private boolean axisRangeEditable_ = false;


   private static final int HORIZONTAL_MARGIN = 12;
   private static final int VERTICAL_MARGIN = 12;
   private static final int MIN_GRAPH_WIDTH = 128;
   private static final int MIN_GRAPH_HEIGHT = 32;
   private static final int LUT_HANDLE_SIZE = 10;
   private static final int LUT_MINI_HANDLE_SIZE = 5;
   private static final int GAMMA_HANDLE_RADIUS = 5;
   private static final int COLOR_BAR_HEIGHT = 4;
   private static final int RGB_COLOR_BAR_ROW_HEIGHT = 2;
   private static final float INTENSITY_FONT_POINTS = 11.0f;
   private static final float OVERLAY_FONT_POINTS = 12.0f;
   private static final int OVERLAY_FONT_STYLE = Font.BOLD;
   private static final Color OVERLAY_COLOR = Color.GRAY;
   // Axis end labels are tinted when they can be double-clicked to edit the range.
   private static final Color EDITABLE_AXIS_LABEL_COLOR = new Color(0, 90, 180);
   private static final double GAMMA_MIN = 1e-1;
   private static final double GAMMA_MAX = 1e+1;


   /**
    * Instead of constructor, use this static function to create a
    * HistogramView.
    *
    * @return HistogramVCiwe instance.
    */
   public static HistogramView create() {
      final HistogramView instance = new HistogramView();

      instance.addMouseListener(new MouseAdapter() {
         @Override
         public void mouseClicked(MouseEvent e) {
            instance.mouseClicked(e);
         }

         @Override
         public void mousePressed(MouseEvent e) {
            instance.mousePressed(e);
         }

         @Override
         public void mouseReleased(MouseEvent e) {
            instance.mouseReleased(e);
         }
      });

      instance.addMouseMotionListener(new MouseMotionAdapter() {
         @Override
         public void mouseDragged(MouseEvent e) {
            instance.mouseDragged(e);
         }
      });

      return instance;
   }

   private HistogramView() {
      super.setOpaque(true);
      super.setMinimumSize(new Dimension(
            2 * UiScale.scale(HORIZONTAL_MARGIN) + UiScale.scale(MIN_GRAPH_WIDTH),
            2 * UiScale.scale(VERTICAL_MARGIN) + UiScale.scale(MIN_GRAPH_HEIGHT)));
   }

   public void addListener(Listener listener) {
      listeners_.addListener(listener, true);
   }

   public void removeListener(Listener listener) {
      listeners_.removeListener(listener);
   }

   public void setSelectedComponent(int component) {
      Preconditions.checkElementIndex(component, componentStates_.size());
      selectedComponent_ = component;
      cachedGammaMappingPath_ = null;
      repaint();
   }

   public void setComponentGraph(int component, long[] graph, long rangeMax) {
      setComponentGraph(component, graph, graph.length, rangeMax);
   }

   public void setComponentGraph(int component, long[] graph, int graphLen, long rangeMax) {
      setComponentGraph(component, graph, graphLen, 0, rangeMax);
   }

   public void setComponentGraph(int component, long[] graph, int graphLen,
                                  long rangeMin, long rangeMax) {
      Preconditions.checkArgument(component >= 0);
      Preconditions.checkArgument(graphLen <= graph.length);
      Preconditions.checkArgument(rangeMax > rangeMin);
      addComponentIfNecessary(component);
      ComponentState state = componentStates_.get(component);
      final boolean rangeChanged = (rangeMin != state.rangeMin_ || rangeMax != state.rangeMax_);
      state.graph_ = Arrays.copyOf(graph, graphLen);
      state.rangeMin_ = rangeMin;
      state.rangeMax_ = rangeMax;

      if (component == selectedComponent_ && rangeChanged) {
         nullRectsAndMappingPath();
      }
      state.cachedInterpolatedLogScaledGraph_ = null;
      state.cachedPath_ = null;
      repaint();
   }

   public void clearGraphs() {
      nullRectsAndMappingPath();
      for (ComponentState state : componentStates_) {
         clearComponentState(state);
      }
      repaint();
   }

   public void clearComponentGraph(int component) {
      if (component >= componentStates_.size()) {
         return;
      }
      if (component == selectedComponent_) {
         nullRectsAndMappingPath();
      }
      clearComponentState(componentStates_.get(component));
      repaint();
   }

   private void clearComponentState(ComponentState state) {
      state.graph_ = null;
      state.rangeMin_ = 0;
      state.rangeMax_ = 0;
      state.scalingMin_ = 0;
      state.scalingMax_ = 0;
      state.floatMapper_ = null;
      state.floatDisplayMin_ = Double.NaN;
      state.floatDisplayMax_ = Double.NaN;
      state.hasRawScaling_ = false;
      state.rangeMaxLabel_ = null;
      state.rangeMinLabel_ = null;
      state.cachedInterpolatedLogScaledGraph_ = null;
      state.cachedPath_ = null;
   }

   public void setComponentColor(int component, Color color, Color highlightColor) {
      Preconditions.checkArgument(component >= 0);
      addComponentIfNecessary(component);
      ComponentState state = componentStates_.get(component);
      state.color_ = color;
      state.highlightColor_ = highlightColor;
      repaint();
   }

   public void clearComponentHighlights() {
      for (int i = 0; i < componentStates_.size(); ++i) {
         ComponentState state = componentStates_.get(i);
         state.highlightIntensity_ = -1;
      }
      repaint();
   }

   public void setComponentHighlight(int component, long intensityValue) {
      Preconditions.checkArgument(component >= 0);
      addComponentIfNecessary(component);
      componentStates_.get(component).highlightIntensity_ = intensityValue;
      repaint();
   }

   public void setComponentScaling(int component, long scalingMin, long scalingMax) {
      Preconditions.checkArgument(component >= 0);
      addComponentIfNecessary(component);
      ComponentState state = componentStates_.get(component);
      state.scalingMin_ = scalingMin;
      state.scalingMax_ = scalingMax;
      // Any exact float limits set earlier no longer describe these handles;
      // callers that know them set them again after this call.
      state.floatDisplayMin_ = Double.NaN;
      state.floatDisplayMax_ = Double.NaN;
      state.hasRawScaling_ = false;
      if (component == selectedComponent_) { // Invalidate layout
         nullRectsAndMappingPath();
      }
      repaint();
   }

   /**
    * Sets the display limits of a float component in pixel values, as applied to
    * the image. The handles drawn by setComponentScaling() are rounded and clamped
    * to the axis; the color bar uses these unclamped values instead. Must be called
    * after setComponentScaling(), which clears them.
    *
    * @param component component index
    * @param min lowest displayed pixel value
    * @param max highest displayed pixel value
    */
   public void setComponentFloatDisplayScaling(int component, double min, double max) {
      Preconditions.checkArgument(component >= 0);
      addComponentIfNecessary(component);
      ComponentState state = componentStates_.get(component);
      state.floatDisplayMin_ = min;
      state.floatDisplayMax_ = max;
      repaint();
   }

   /**
    * Sets the scaling limits of an integer component as stored in the display
    * settings, before they are clamped to the histogram axis. The RGB color bar
    * derives the limits applied to the image from these, so that it matches the
    * image even when the stored limits lie outside the axis. Must be called after
    * setComponentScaling(), which clears them.
    *
    * @param component component index
    * @param min stored scaling minimum
    * @param max stored scaling maximum
    */
   public void setComponentRawScaling(int component, long min, long max) {
      Preconditions.checkArgument(component >= 0);
      addComponentIfNecessary(component);
      ComponentState state = componentStates_.get(component);
      state.hasRawScaling_ = true;
      state.rawScalingMin_ = min;
      state.rawScalingMax_ = max;
      repaint();
   }

   private void nullRectsAndMappingPath() {
      scalingMinLabelRect_ = null;
      scalingMaxLabelRect_ = null;
      scalingMinHandleRect_ = null;
      scalingMaxHandleRect_ = null;
      gammaHandleRect_ = null;
      cachedGammaMappingPath_ = null;
   }

   public long getComponentScalingMin(int component) {
      Preconditions.checkElementIndex(component, componentStates_.size());
      return componentStates_.get(component).scalingMin_;
   }

   public long getComponentScalingMax(int component) {
      Preconditions.checkElementIndex(component, componentStates_.size());
      return componentStates_.get(component).scalingMax_;
   }

   public void setComponentFloatMapper(int component, FloatCoordinateMapper mapper) {
      Preconditions.checkArgument(component >= 0);
      addComponentIfNecessary(component);
      componentStates_.get(component).floatMapper_ = mapper;
      if (component == selectedComponent_) {
         nullRectsAndMappingPath();
      }
      repaint();
   }

   public void setComponentRangeMaxLabel(int component, String label) {
      Preconditions.checkArgument(component >= 0);
      addComponentIfNecessary(component);
      componentStates_.get(component).rangeMaxLabel_ = label;
      rangeMinLabelRect_ = null;
      rangeMaxLabelRect_ = null;
      repaint();
   }

   /**
    * Sets the text drawn at the low end of the axis.
    *
    * @param component component index
    * @param label text to draw, or null to draw nothing
    */
   public void setComponentRangeMinLabel(int component, String label) {
      Preconditions.checkArgument(component >= 0);
      addComponentIfNecessary(component);
      componentStates_.get(component).rangeMinLabel_ = label;
      rangeMinLabelRect_ = null;
      rangeMaxLabelRect_ = null;
      repaint();
   }

   /**
    * Enables double-click editing of the two axis end labels.
    *
    * <p>Only meaningful for float images, where the axis is a real pixel-value range that
    * the user may want to choose; for integer images the axis is fixed by the bit depth.
    *
    * @param editable whether the axis ends can be edited
    */
   public void setAxisRangeEditable(boolean editable) {
      axisRangeEditable_ = editable;
      repaint();
   }

   /**
    * Sets the gamma (used in mapping input with output values) for this
    * histogram (and image).
    *
    * @param gamma Gamma value for this mapping.
    */
   public void setGamma(double gamma) {
      Preconditions.checkState(allowGammaScaling_);
      gamma_ = gamma;
      // Invalidate layout
      gammaHandleRect_ = null;
      cachedGammaMappingPath_ = null;
      repaint();
   }

   public void setLogIntensity(boolean useLog) {
      plotLogIntensity_ = useLog;
      for (ComponentState state : componentStates_) {
         state.cachedInterpolatedLogScaledGraph_ = null;
         state.cachedPath_ = null;
      }
      repaint();
   }

   public void setROIIndicator(boolean enable) {
      roiIndicatorEnabled_ = enable;
      repaint();
   }

   public void setOverlayText(String text) {
      overlayText_ = text;
      repaint();
   }

   /**
    * Sets the display LUT shown in the color bar at the top of the graph.
    *
    * @param lut 256 packed RGB values, or null to show no bar
    */
   public void setColorBarLut(int[] lut) {
      colorBarLut_ = lut == null ? null : Arrays.copyOf(lut, lut.length);
      repaint();
   }

   /**
    * Makes the color bar show RGB output, using the scaling of components 0-2.
    *
    * @param rgb whether the image is RGB
    */
   public void setColorBarRgb(boolean rgb) {
      colorBarRgb_ = rgb;
      repaint();
   }

   /**
    * Sets the highest sample value of the displayed image's pixel format (255 for
    * 8-bit, 65535 for 16-bit). The image display caps the integer display maximum
    * to this value, regardless of the camera bit depth, and the color bar of
    * single-component integer images does the same.
    *
    * @param sampleMax highest sample value of the pixel format
    */
   public void setSampleMax(long sampleMax) {
      if (sampleMax_ != sampleMax) {
         sampleMax_ = sampleMax;
         repaint();
      }
   }

   private void addComponentIfNecessary(int component) {
      while (component >= componentStates_.size()) {
         componentStates_.add(new ComponentState());
      }
      if (componentStates_.size() > 1) {
         fillHistograms_ = false;
         allowGammaScaling_ = false;
         gamma_ = 1.0;
         cachedGammaMappingPath_ = null;
         repaint();
      }
   }


   //
   // Layout
   //

   @Override
   public void invalidate() {
      // Layout is being recomputed, so invalidate our internal layout
      graphRect_ = null;
      scalingMinLabelRect_ = null;
      scalingMaxLabelRect_ = null;
      scalingMinHandleRect_ = null;
      scalingMaxHandleRect_ = null;
      scalingMinAreaRect_ = null;
      scalingMaxAreaRect_ = null;
      gammaHandleRect_ = null;
      cachedGammaMappingPath_ = null;
      for (ComponentState state : componentStates_) {
         state.cachedInterpolatedLogScaledGraph_ = null;
         state.cachedPath_ = null;
      }
      super.validate();
   }

   private Rectangle getGraphRect() {
      if (graphRect_ == null) {
         Rectangle bounds = getBounds();
         graphRect_ = new Rectangle(
               UiScale.scale(HORIZONTAL_MARGIN), UiScale.scale(VERTICAL_MARGIN),
               bounds.width - 2 * UiScale.scale(HORIZONTAL_MARGIN),
               bounds.height - 2 * UiScale.scale(VERTICAL_MARGIN));
      }
      return graphRect_;
   }

   private float getScalingHandlePos(int component, boolean top) {
      ComponentState state = componentStates_.get(component);
      float intensity = top ? state.scalingMax_ : state.scalingMin_;
      float xPos = intensityFractionToGraphXPos(intensityToFraction(state, intensity));
      return (float) (top ? Math.ceil(xPos) : Math.floor(xPos));
   }

   // See also: drawScalingHandle()
   private Rectangle getScalingHandleRect(int component, boolean top) {
      if (top && scalingMaxHandleRect_ == null
            || !top && scalingMinHandleRect_ == null) {
         Rectangle rect = getGraphRect();
         int x = (int) getScalingHandlePos(component, top);
         int y = top ? rect.y : rect.y + rect.height;

         final int s = UiScale.scale(LUT_HANDLE_SIZE);
         if (top) {
            scalingMaxHandleRect_ = new Rectangle(x, y - s, s, s);
         } else {
            scalingMinHandleRect_ = new Rectangle(x - s, y, s, s);
         }
      }
      return top ? scalingMaxHandleRect_ : scalingMinHandleRect_;
   }

   // See also: drawScalingLabel()
   private Rectangle getScalingLabelRect(int component, boolean top) {
      if (top && scalingMaxLabelRect_ == null
            || !top && scalingMinLabelRect_ == null) {
         Rectangle rect = getGraphRect();
         ComponentState state = componentStates_.get(component);
         long intensity = top ? state.scalingMax_ : state.scalingMin_;
         String text = (state.floatMapper_ != null)
               ? state.floatMapper_.formatBinIndex(intensity)
               : Long.toString(intensity);

         int x = (int) getScalingHandlePos(component, top);

         boolean drawOnLeftOfHandle = top;
         double midpoint = 0.5 * (state.rangeMin_ + state.rangeMax_);
         if (top && intensity < midpoint) {
            drawOnLeftOfHandle = false;
         } else if (!top && intensity > midpoint) {
            drawOnLeftOfHandle = true;
         }

         FontMetrics metrics = getFontMetrics(
               getFont().deriveFont(UiScale.fontSize(INTENSITY_FONT_POINTS)));
         int width = metrics.stringWidth(text);
         if (top) {
            x += drawOnLeftOfHandle ? -width - 1 : UiScale.scale(LUT_HANDLE_SIZE);
            scalingMaxLabelRect_ = new Rectangle(x, 0, width, UiScale.scale(VERTICAL_MARGIN));
         } else {
            x += drawOnLeftOfHandle ? -width - UiScale.scale(LUT_HANDLE_SIZE) : 2;
            scalingMinLabelRect_ = new Rectangle(x, rect.y + rect.height, width,
                  UiScale.scale(VERTICAL_MARGIN));
         }
      }
      return top ? scalingMaxLabelRect_ : scalingMinLabelRect_;
   }

   private Rectangle getScalingAreaRect(boolean top) {
      if (top && scalingMaxAreaRect_ == null
            || !top && scalingMinAreaRect_ == null) {
         Rectangle rect = getGraphRect();
         if (top) {
            scalingMaxAreaRect_ = new Rectangle(rect.x, 0, rect.width, rect.y);
         } else {
            scalingMinAreaRect_ = new Rectangle(rect.x, rect.y + rect.height,
                  rect.width, getBounds().height);
         }
      }
      return top ? scalingMaxAreaRect_ : scalingMinAreaRect_;
   }

   private Rectangle getGammaHandleRect() {
      if (gammaHandleRect_ == null) {
         ComponentState state = componentStates_.get(selectedComponent_);
         float loX = intensityFractionToGraphXPos(intensityToFraction(state, state.scalingMin_));
         float hiX = intensityFractionToGraphXPos(intensityToFraction(state, state.scalingMax_));
         int x = Math.round(0.5f * (loX + hiX));
         float yFrac = (float) Math.pow(0.5, gamma_);
         int y = Math.round(frequencyFractionToGraphYPos(yFrac));

         int s = UiScale.scale(GAMMA_HANDLE_RADIUS);
         gammaHandleRect_ = new Rectangle(x - s, y - s, 2 * s, 2 * s);
      }
      return gammaHandleRect_;
   }

   private float intensityToFraction(ComponentState state, float intensity) {
      long span = state.rangeMax_ - state.rangeMin_;
      if (span == 0) {
         return 0.0f;
      }
      return (intensity - state.rangeMin_) / (float) span;
   }

   private float intensityFractionToGraphXPos(float intensityFraction) {
      Rectangle rect = getGraphRect();
      return rect.x + intensityFraction * rect.width - 0.5f;
   }

   private float frequencyFractionToGraphYPos(float freqFraction) {
      Rectangle rect = getGraphRect();
      return rect.y + (1.0f - freqFraction) * rect.height - 0.5f;
   }

   private float graphXPosToIntensityFraction(float x) {
      Rectangle rect = getGraphRect();
      return (x - rect.x) / rect.width;
   }

   private float graphYPosToFrequencyFraction(float y) {
      Rectangle rect = getGraphRect();
      return 1.0f - (y + 0.5f - rect.y) / rect.height;
   }

   private double graphPosToGamma(float x, float y) {
      ComponentState state = componentStates_.get(selectedComponent_);
      float loX = intensityFractionToGraphXPos(intensityToFraction(state, state.scalingMin_));
      float hiX = intensityFractionToGraphXPos(intensityToFraction(state, state.scalingMax_));

      float xFrac = (x + 0.5f - loX) / (hiX - loX);
      float yFrac = graphYPosToFrequencyFraction(y);

      if (xFrac >= 1.0f || yFrac <= 0.0f) {
         return GAMMA_MAX;
      }
      if (xFrac <= 0.0f || yFrac >= 1.0f) {
         return GAMMA_MIN;
      }
      double gamma = Math.log(yFrac) / Math.log(xFrac);
      return Math.max(GAMMA_MIN, Math.min(GAMMA_MAX, gamma));
   }


   //
   // Drawing
   //

   @Override
   protected void paintComponent(Graphics graphics) {
      super.paintComponent(graphics);
      Graphics2D g = (Graphics2D) graphics.create();

      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
            RenderingHints.VALUE_ANTIALIAS_ON);

      int numComponents = componentStates_.size();

      drawGraphBackground(g);
      if (numComponents > 0) {
         drawRangeMaxLabel(g);
         drawRangeMinLabel(g);
      }

      for (int i = 0; i < componentStates_.size(); ++i) {
         if (i != selectedComponent_) {
            drawComponentGraph(i, g);
         }
      }
      if (numComponents > 0) {
         drawComponentGraph(selectedComponent_, g);
         drawColorBar(g);
      }

      for (int i = 0; i < componentStates_.size(); ++i) {
         if (i != selectedComponent_) {
            drawComponentScalingLimits(i, g);
            drawHighlightedIntensity(i, g);
         }
      }
      if (numComponents > 0) {
         drawComponentScalingLimits(selectedComponent_, g);
         drawHighlightedIntensity(selectedComponent_, g);
      }

      if (numComponents > 0) {
         for (int c = 0; c < numComponents; c++) {
            if (c != selectedComponent_) {
               drawScalingMiniHandles(c, g);
            }
         }
         drawScalingHandlesAndLabels(selectedComponent_, g);
         drawGammaMappingAndHandle(selectedComponent_, g);
      }

      drawLogIntensityIndicator(g);
      drawGammaIndicator(g);
      drawROIIndicator(g);
      drawOverlayText(g);
   }

   private void drawGraphBackground(Graphics2D g) {
      Rectangle rect = getGraphRect();

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setColor(Color.BLACK);
      g2d.fillRect(rect.x, rect.y, rect.width, rect.height);
   }

   private void drawRangeMaxLabel(Graphics2D g) {
      rangeMaxLabelRect_ = null;
      if (componentStates_.isEmpty()) {
         return;
      }
      final long rangeMax = componentStates_.get(0).rangeMax_;
      for (ComponentState state : componentStates_) {
         if (state.rangeMax_ != rangeMax) {
            return; // Only draw if all components have the same max
         }
      }
      ComponentState first = componentStates_.get(0);
      String text = (first.rangeMaxLabel_ != null)
            ? first.rangeMaxLabel_
            : Long.toString(rangeMax);
      Rectangle rect = getGraphRect();
      Point graphBottomRight = new Point(rect.x + rect.width, rect.y + rect.height);

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setFont(g.getFont().deriveFont(UiScale.fontSize(INTENSITY_FONT_POINTS)));
      // Measure with the derived font actually used to draw, so that the
      // position and the hit rectangle match what is on screen.
      FontMetrics metrics = g2d.getFontMetrics();
      int x = graphBottomRight.x - metrics.stringWidth(text);
      if (x <= getScalingHandlePos(selectedComponent_, false)) {
         return; // Hide when scaling lower limit handle overlaps
      }
      if (axisRangeEditable_) {
         g2d.setColor(EDITABLE_AXIS_LABEL_COLOR);
      }
      g2d.drawString(text, x, graphBottomRight.y + metrics.getAscent());
      rangeMaxLabelRect_ = new Rectangle(x, graphBottomRight.y,
            metrics.stringWidth(text), UiScale.scale(VERTICAL_MARGIN));
   }

   private void drawRangeMinLabel(Graphics2D g) {
      rangeMinLabelRect_ = null;
      if (componentStates_.isEmpty()) {
         return;
      }
      ComponentState first = componentStates_.get(0);
      if (first.rangeMinLabel_ == null) {
         return; // Only float images label the low end of the axis
      }
      final long rangeMin = first.rangeMin_;
      for (ComponentState state : componentStates_) {
         if (state.rangeMin_ != rangeMin) {
            return; // Only draw if all components have the same min
         }
      }
      String text = first.rangeMinLabel_;
      Rectangle rect = getGraphRect();

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setFont(g.getFont().deriveFont(UiScale.fontSize(INTENSITY_FONT_POINTS)));
      // Measure with the derived font actually used to draw, so that the
      // overlap checks and the hit rectangle match what is on screen.
      FontMetrics metrics = g2d.getFontMetrics();
      int x = rect.x;
      // Keep clear of the low scaling handle and of the range-max label.
      if (x + metrics.stringWidth(text) >= getScalingHandlePos(selectedComponent_, false)) {
         return;
      }
      if (rangeMaxLabelRect_ != null
            && x + metrics.stringWidth(text) >= rangeMaxLabelRect_.x) {
         return;
      }
      if (axisRangeEditable_) {
         g2d.setColor(EDITABLE_AXIS_LABEL_COLOR);
      }
      g2d.drawString(text, x, rect.y + rect.height + metrics.getAscent());
      rangeMinLabelRect_ = new Rectangle(x, rect.y + rect.height,
            metrics.stringWidth(text), UiScale.scale(VERTICAL_MARGIN));
   }

   private void drawComponentGraph(int component, Graphics2D g) {
      Path2D.Float path = getComponentGraphPath(component);
      if (path == null) {
         return;
      }
      Rectangle rect = getGraphRect();

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setClip(rect.x, rect.y, rect.width, rect.height);
      g2d.setColor(componentStates_.get(component).color_);
      if (fillHistograms_) {
         g2d.fill(path);
      } else {
         g2d.setStroke(new BasicStroke(2.0f));
         g2d.draw(path);
      }
   }

   private void drawColorBar(Graphics2D g) {
      int[] lut = colorBarLut_;
      if (!colorBarRgb_ && lut == null) {
         return;
      }
      if (colorBarRgb_ && componentStates_.size() < 3) {
         return;
      }
      // The x axis follows the selected graph (in RGB mode this may be the
      // White component, whose range can differ from the RGB components'),
      // so sample along its range. Components 0-2 are used only for scaling.
      ComponentState axisState = componentStates_.get(selectedComponent_);
      if (axisState.rangeMax_ <= 0 || axisState.rangeMax_ <= axisState.rangeMin_) {
         return;
      }
      Rectangle rect = getGraphRect();
      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
            RenderingHints.VALUE_ANTIALIAS_OFF);
      g2d.setClip(rect.x, rect.y, rect.width, rect.height);
      double span = axisState.rangeMax_ - axisState.rangeMin_;
      for (int x = rect.x; x < rect.x + rect.width; ++x) {
         double v = axisState.rangeMin_ + graphXPosToIntensityFraction(x + 0.5f) * span;
         if (colorBarRgb_) {
            // One row per component, red on top
            for (int c = 0; c < 3; ++c) {
               ComponentState s = componentStates_.get(c);
               int out = Math.round(255.0f * rgbDisplayFraction(v, s));
               g2d.setColor(new Color(out << (8 * (2 - c))));
               g2d.fillRect(x, rect.y + c * RGB_COLOR_BAR_ROW_HEIGHT,
                     1, RGB_COLOR_BAR_ROW_HEIGHT);
            }
         } else {
            // Same LUT index as ImageJ's conversion to 8 bits: (v - min) * 256 / range
            int idx = (int) (lutFraction(v, componentStates_.get(selectedComponent_),
                  sampleMax_)
                  * 256.0);
            g2d.setColor(new Color(lut[Math.max(0, Math.min(255, idx))]));
            g2d.fillRect(x, rect.y, 1, UiScale.scale(COLOR_BAR_HEIGHT));
         }
      }
   }

   private int getColorBarHeight() {
      if (colorBarRgb_) {
         return 3 * RGB_COLOR_BAR_ROW_HEIGHT;
      }
      return colorBarLut_ == null ? 0 : UiScale.scale(COLOR_BAR_HEIGHT);
   }

   /**
    * Output fraction (0-1) the RGB display applies to the given input value.
    * Uses the limits applied to the image (RgbScaling.effectiveLimits() of the
    * stored settings), not the histogram handle limits, which are clamped to the
    * histogram axis. The arithmetic mirrors RGBColorModeStrategy.getRGBLUTs().
    */
   private static float rgbDisplayFraction(double value, ComponentState state) {
      int[] limits = state.hasRawScaling_
            ? RgbScaling.effectiveLimits(state.rawScalingMin_, state.rawScalingMax_)
            : RgbScaling.effectiveLimits(state.scalingMin_, state.scalingMax_);
      float fMin = limits[0];
      float fMax = Math.min(RgbScaling.COMPONENT_MAX, limits[1]);
      return (float) Math.max(Math.min(1.0, (value - fMin) / (fMax - fMin)), 0.0);
   }

   /**
    * Fraction of the display range at the given axis position, for the LUT color bar.
    * For float images the axis position (a bin index) is mapped back to a pixel value
    * and scaled with the display limits applied to the image, which may lie outside
    * the axis.
    */
   private static double lutFraction(double axisValue, ComponentState state,
                                     long sampleMax) {
      FloatCoordinateMapper mapper = state.floatMapper_;
      if (mapper == null) {
         if (state.hasRawScaling_) {
            return integerDisplayFraction(axisValue, state.rawScalingMin_,
                  state.rawScalingMax_, sampleMax);
         }
         return scalingFraction(axisValue, state);
      }
      double pixelValue = mapper.getRangeMin() + axisValue * mapper.getBinWidth();
      double min = state.floatDisplayMin_;
      double max = state.floatDisplayMax_;
      if (Double.isNaN(min) || Double.isNaN(max)) {
         min = mapper.binIndexToPixelValue(state.scalingMin_);
         max = mapper.binIndexToPixelValue(state.scalingMax_);
      }
      double range = max - min;
      if (range <= 0) {
         return pixelValue >= max ? 1.0 : 0.0;
      }
      return Math.max(0.0, Math.min(1.0, (pixelValue - min) / range));
   }

   /**
    * Fraction of the display range at the given pixel value of an integer image,
    * using the limits the display applies rather than the histogram handle limits
    * (which are clamped to the histogram axis, e.g. 4095 for a 12-bit camera, while
    * the display applies stored limits up to the processor's sample maximum).
    * Mirrors DisplayUIController.applyDisplaySettings() and
    * AbstractColorModeStrategy.getMaxDouble().
    */
   private static double integerDisplayFraction(double value, long storedMin,
                                                long storedMax, long sampleMax) {
      int max = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, storedMax));
      int min = Math.min(max - 1, (int) Math.max(Integer.MIN_VALUE,
            Math.min(Integer.MAX_VALUE, storedMin)));
      double effectiveMax = Math.min(sampleMax, max);
      double range = effectiveMax - min;
      if (range <= 0) {
         return value >= effectiveMax ? 1.0 : 0.0;
      }
      return Math.max(0.0, Math.min(1.0, (value - min) / range));
   }

   private static double scalingFraction(double value, ComponentState state) {
      double range = state.scalingMax_ - state.scalingMin_;
      if (range <= 0) {
         return value >= state.scalingMax_ ? 1.0 : 0.0;
      }
      return Math.max(0.0, Math.min(1.0, (value - state.scalingMin_) / range));
   }

   private void drawComponentScalingLimits(int component, Graphics2D g) {
      Rectangle rect = getGraphRect();
      ComponentState state = componentStates_.get(component);
      if (state.rangeMax_ <= 0) {
         return;
      }
      float binCount = state.rangeMax_ + 1;
      float loXPos = getScalingHandlePos(component, false);
      if (loXPos < rect.x) { // Prevent from being clipped
         loXPos = rect.x;
      }
      float hiXPos = getScalingHandlePos(component, true);
      int offset = 2 * component;

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setClip(rect.x, rect.y, rect.width, rect.height);
      g2d.setColor(state.color_);
      g2d.setStroke(new BasicStroke(
            1.0f, BasicStroke.CAP_BUTT,
            BasicStroke.JOIN_MITER, 10.0f,
            new float[] {3.0f, 3.0f}, offset));
      g2d.draw(new Line2D.Float(loXPos, rect.y, loXPos, rect.y + rect.height));
      g2d.draw(new Line2D.Float(hiXPos, rect.y, hiXPos, rect.y + rect.height));
   }

   private void drawHighlightedIntensity(int component, Graphics2D g) {
      ComponentState state = componentStates_.get(component);
      if (state.rangeMax_ <= 0) {
         return;
      }
      if (state.highlightIntensity_ < 0) {
         return;
      }
      int offset = 2 * component;
      float xPos = intensityFractionToGraphXPos(
            intensityToFraction(state, state.highlightIntensity_));
      Rectangle rect = getGraphRect();

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setClip(rect.x, rect.y, rect.width, rect.height);
      g2d.setColor(state.highlightColor_);
      g2d.setStroke(new BasicStroke(
            1.5f, BasicStroke.CAP_BUTT,
            BasicStroke.JOIN_MITER, 10.0f,
            new float[] {6.0f, 6.0f}, offset));
      g2d.draw(new Line2D.Float(xPos, rect.y, xPos, rect.y + rect.height));
   }

   private void drawScalingHandlesAndLabels(int component, Graphics2D g) {
      drawScalingHandle(component, true, false, g);
      drawScalingHandle(component, false, false, g);
      drawScalingLabel(component, true, g);
      drawScalingLabel(component, false, g);
   }

   private void drawScalingMiniHandles(int component, Graphics2D g) {
      drawScalingHandle(component, true, true, g);
      drawScalingHandle(component, false, true, g);
   }

   // See also: getScalingHandleRect()
   private void drawScalingHandle(int component, boolean top, boolean mini, Graphics2D g) {
      Rectangle rect = getGraphRect();
      ComponentState state = componentStates_.get(component);
      if (state.rangeMax_ <= 0) {
         return;
      }
      float x = getScalingHandlePos(component, top);
      float y = top ? rect.y : rect.y + rect.height;
      if (x < rect.x - 1 || x > rect.x + rect.width) {
         return;
      }

      final int size = mini ? UiScale.scale(LUT_MINI_HANDLE_SIZE) : UiScale.scale(LUT_HANDLE_SIZE);
      final int s = size * (top ? -1 : 1);
      Path2D.Float path = new Path2D.Float(Path2D.WIND_EVEN_ODD, 3);
      path.moveTo(x, y);
      path.lineTo(x, y + s);
      path.lineTo(x - s, y + s);
      path.closePath();

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setStroke(new BasicStroke(1.0f));
      g2d.setColor(state.color_);
      g2d.fill(path);
      g2d.setColor(Color.BLACK);
      g2d.draw(path);
   }

   // See also: getScalingLabelRect()
   private void drawScalingLabel(final int component, final boolean top, final Graphics2D g) {
      final Rectangle rect = getGraphRect();
      ComponentState state = componentStates_.get(component);
      if (state.rangeMax_ <= 0) {
         return;
      }
      long intensity = top ? state.scalingMax_ : state.scalingMin_;
      final String text = (state.floatMapper_ != null)
            ? state.floatMapper_.formatBinIndex(intensity)
            : Long.toString(intensity);

      float x = getScalingHandlePos(component, top);
      if (x < rect.x - 1 || x > rect.x + rect.width) {
         return;
      }

      boolean drawOnLeftOfHandle = top;
      double midpoint2 = 0.5 * (state.rangeMin_ + state.rangeMax_);
      if (top && intensity < midpoint2) {
         drawOnLeftOfHandle = false;
      } else if (!top && intensity > midpoint2) {
         drawOnLeftOfHandle = true;
      }

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setFont(g.getFont().deriveFont(UiScale.fontSize(INTENSITY_FONT_POINTS)));
      FontMetrics metrics = g.getFontMetrics();
      int width = metrics.stringWidth(text);
      int vOffset = top ? -1 : metrics.getAscent() - 1;
      if (top) {
         x += drawOnLeftOfHandle ? -width - 1 : UiScale.scale(LUT_HANDLE_SIZE);
      } else {
         x += drawOnLeftOfHandle ? -width - UiScale.scale(LUT_HANDLE_SIZE) : 2;
      }
      float y = top ? rect.y : rect.y + rect.height;
      y += vOffset;
      g2d.drawString(text, x, y);
   }

   private void drawGammaMappingAndHandle(int component, Graphics2D g) {
      if (componentStates_.get(component).rangeMax_ <= 0) {
         return;
      }
      Path2D.Float path = getGammaMappingPath(component);
      Rectangle rect = getGraphRect();

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setClip(rect.x, rect.y, rect.width, rect.height);
      g2d.setColor(Color.GRAY);
      g2d.setStroke(new BasicStroke(1.5f));
      g2d.draw(path);

      if (allowGammaScaling_) {
         Rectangle handleRect = getGammaHandleRect();
         g2d.fillOval(handleRect.x, handleRect.y,
               handleRect.width, handleRect.height);
      }
   }

   private void drawLogIntensityIndicator(Graphics2D g) {
      if (!plotLogIntensity_) {
         return;
      }
      String text = "LOG-Y";
      Rectangle rect = getGraphRect();
      Point graphTopRight = new Point(rect.x + rect.width, rect.y);

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setColor(OVERLAY_COLOR);
      g2d.setFont(g.getFont().deriveFont(OVERLAY_FONT_STYLE,
            UiScale.fontSize(OVERLAY_FONT_POINTS)));
      FontMetrics metrics = g2d.getFontMetrics();
      g2d.drawString(text, graphTopRight.x - metrics.stringWidth(text) - 3,
            graphTopRight.y + getColorBarHeight() + metrics.getAscent());
   }

   private void drawGammaIndicator(Graphics2D g) {
      if (!allowGammaScaling_ || handleBeingDragged_ != Handle.GAMMA) {
         return;
      }
      String text = "gamma = " + String.format("%1.2f", gamma_);
      Rectangle rect = getGraphRect();
      Point graphBottomRight = new Point(rect.x + rect.width, rect.y + rect.height);

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setColor(OVERLAY_COLOR);
      g2d.setFont(g2d.getFont().deriveFont(OVERLAY_FONT_STYLE,
            UiScale.fontSize(OVERLAY_FONT_POINTS)));
      FontMetrics metrics = g2d.getFontMetrics();
      g2d.drawString(text, graphBottomRight.x - metrics.stringWidth(text) - 3,
            graphBottomRight.y - metrics.getMaxDescent());
   }

   private void drawROIIndicator(Graphics2D g) {
      if (!roiIndicatorEnabled_) {
         return;
      }
      String text = "ROI";
      Rectangle rect = getGraphRect();
      Point graphRight = new Point(rect.x + rect.width, rect.y + rect.height / 2);

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setColor(OVERLAY_COLOR);
      g2d.setFont(g2d.getFont().deriveFont(OVERLAY_FONT_STYLE,
            UiScale.fontSize(OVERLAY_FONT_POINTS)));
      FontMetrics metrics = g2d.getFontMetrics();
      g2d.drawString(text, graphRight.x - metrics.stringWidth(text) - 3,
            graphRight.y + metrics.getAscent() / 2);
   }

   private void drawOverlayText(Graphics2D g) {
      if (overlayText_ == null || overlayText_.isEmpty()) {
         return;
      }
      String text = overlayText_;
      Rectangle rect = getGraphRect();
      Point graphTop = new Point(rect.x + rect.width / 2, rect.y);

      Graphics2D g2d = (Graphics2D) g.create();
      g2d.setColor(OVERLAY_COLOR);
      g2d.setFont(g2d.getFont().deriveFont(OVERLAY_FONT_STYLE,
            UiScale.fontSize(OVERLAY_FONT_POINTS)));
      FontMetrics metrics = g2d.getFontMetrics();
      g2d.drawString(text, graphTop.x - metrics.stringWidth(text) / 2,
            graphTop.y + getColorBarHeight() + metrics.getAscent());
   }

   private Path2D.Float getComponentGraphPath(int component) {
      ComponentState state = componentStates_.get(component);
      if (state.cachedPath_ == null) {
         Rectangle rect = getGraphRect();
         float[] data = getComponentInterpolatedLogScaledData(component);
         float dataMax = getComponentInterpolatedLogScaledDataMax(component);
         final float dataScaling = (float) rect.height / dataMax;
         // The bins always span the full axis: callers rebin their data onto the axis
         // before handing it over.
         final float pixelsPerBin = (float) rect.width / data.length;

         if (dataMax == 0.0) {
            // A zero-area path can cause rendering artifacts (seen with Apple
            // Java 6), so skip the graph entirely
            return null;
         }

         // Find the first and last bins with non-zero count to avoid drawing
         // a flat zero-count line at the edges of the histogram.
         int firstNonZero = 0;
         while (firstNonZero < data.length && data[firstNonZero] == 0.0f) {
            firstNonZero++;
         }
         int lastNonZero = data.length - 1;
         while (lastNonZero > firstNonZero && data[lastNonZero] == 0.0f) {
            lastNonZero--;
         }

         state.cachedPath_ =
               new Path2D.Float(Path2D.WIND_EVEN_ODD, 2 * data.length + 2);
         float startX = firstNonZero * pixelsPerBin;
         state.cachedPath_.moveTo(startX, (float) rect.height);
         for (int i = firstNonZero; i <= lastNonZero; ++i) {
            float x = i * pixelsPerBin;
            float y = rect.height - dataScaling * data[i];
            state.cachedPath_.lineTo(x, y);                // Vertical
            state.cachedPath_.lineTo(x + pixelsPerBin, y); // Horizontal
         }
         state.cachedPath_.lineTo((lastNonZero + 1) * pixelsPerBin, (float) rect.height);
         if (fillHistograms_) {
            state.cachedPath_.closePath();
         }
         state.cachedPath_.transform(AffineTransform.getTranslateInstance(
               rect.x - 0.5, rect.y - 0.5));
      }
      return state.cachedPath_;
   }

   private float[] getComponentInterpolatedLogScaledData(int component) {
      Rectangle rect = getGraphRect();
      ComponentState state = componentStates_.get(component);
      if (state.cachedInterpolatedLogScaledGraph_ == null) {
         if (state.graph_ == null || state.graph_.length == 0) {
            return new float[0];
         }

         // Reduce histogram bin count to something reasonable for drawing.
         // To avoid discretization artifacts, we should try to use integer
         // (thus power-of-2) binning. Also, resample to at least 2x pixel
         // resolution when possible, to take advantage of antialiasing.
         // Assumption: state.graph_.length is a power of 2 (otherwise we would
         // need to factor it, or quality will be degraded).
         int interpolatedLen = 64;
         while (interpolatedLen < 2 * rect.width) {
            interpolatedLen *= 2;
         }
         while (interpolatedLen > state.graph_.length) {
            interpolatedLen /= 2;
         }
         if (interpolatedLen < state.graph_.length) {
            state.cachedInterpolatedLogScaledGraph_ =
                  makeInterpolatedHistogram(state.graph_, interpolatedLen);
         } else { // No interpolation necessary
            state.cachedInterpolatedLogScaledGraph_ =
                  new float[state.graph_.length];
            for (int i = 0; i < state.cachedInterpolatedLogScaledGraph_.length; ++i) {
               state.cachedInterpolatedLogScaledGraph_[i] = state.graph_[i];
            }
         }

         // Apply log scaling if requested
         if (plotLogIntensity_) {
            for (int i = 0; i < state.cachedInterpolatedLogScaledGraph_.length; ++i) {
               state.cachedInterpolatedLogScaledGraph_[i] =
                     state.cachedInterpolatedLogScaledGraph_[i] > 1.0f
                           ?
                           (float) Math.log(state.cachedInterpolatedLogScaledGraph_[i]) : 0.0f;
            }
         }
      }
      return state.cachedInterpolatedLogScaledGraph_;
   }

   private float getComponentInterpolatedLogScaledDataMax(int component) {
      float[] fGraph = getComponentInterpolatedLogScaledData(component);
      float max = 0.0f;
      for (float v : fGraph) {
         if (v > max) {
            max = v;
         }
      }
      return max;
   }

   private float[] makeInterpolatedHistogram(long[] data, int width) {
      float[] result = new float[width];
      float binsPerPixel = (float) data.length / width;
      // Distribute fractional bin values proportionally
      for (int i = 0; i < width; ++i) {
         float startBin = i * binsPerPixel;
         float endBin = startBin + binsPerPixel;
         int startFloor = (int) Math.floor(startBin);
         int endFloor = (int) Math.floor(endBin);
         result[i] += data[startFloor] * (startBin - startFloor);
         for (int k = startFloor + 1; k < endFloor; ++k) {
            result[i] += data[k];
         }
         // Bound against the source length, not the output length: the two differ
         // whenever the histogram is being resampled.
         if (endFloor + 1 < data.length) {
            result[i] += data[endFloor + 1] * (endFloor + 1 - endBin);
         }
      }
      return result;
   }

   private Path2D.Float getGammaMappingPath(int component) {
      if (cachedGammaMappingPath_ == null) {
         ComponentState state = componentStates_.get(component);
         Rectangle rect = getGraphRect();
         float loX = intensityFractionToGraphXPos(intensityToFraction(state, state.scalingMin_));
         float hiX = intensityFractionToGraphXPos(intensityToFraction(state, state.scalingMax_));
         int width = (int) Math.floor(hiX - loX);

         cachedGammaMappingPath_ = new Path2D.Float();
         cachedGammaMappingPath_.moveTo(0.0f, (float) rect.height);
         for (int x = 1; x < width - 1; ++x) {
            float xFrac = x / (hiX - loX);
            float yFrac = (float) Math.pow(xFrac, gamma_);
            cachedGammaMappingPath_.lineTo(x, (1.0f - yFrac) * rect.height);
         }
         cachedGammaMappingPath_.lineTo(hiX - loX, 0.0f);

         cachedGammaMappingPath_.transform(AffineTransform.getTranslateInstance(
               loX, frequencyFractionToGraphYPos(1.0f)));
      }
      return cachedGammaMappingPath_;
   }


   //
   // Mouse event handling
   //

   private void mouseClicked(MouseEvent e) {
      if (e.getClickCount() == 2) {
         if (axisRangeEditable_ && isPointInAxisRangeLabel(e.getPoint(), false)) {
            startAxisRangeEdit(false);
         } else if (axisRangeEditable_ && isPointInAxisRangeLabel(e.getPoint(), true)) {
            startAxisRangeEdit(true);
         } else if (isPointInScalingLabel(e.getPoint(), true)) {
            startScalingEdit(true);
         } else if (isPointInScalingLabel(e.getPoint(), false)) {
            startScalingEdit(false);
         } else if (isPointInScalingArea(e.getPoint(), true)) {
            jumpSetScaling(e.getPoint().x, true);
         } else if (isPointInScalingArea(e.getPoint(), false)) {
            jumpSetScaling(e.getPoint().x, false);
         } else if (isPointInGammaHandle(e.getPoint())) {
            setGamma(1.0);
            listeners_.fire().histogramGammaChanged(1.0);
         }
      }
   }

   private void mousePressed(MouseEvent e) {
      if (isPointInScalingHandle(e.getPoint(), true)) {
         handleBeingDragged_ = Handle.SCALING_MAX;
         startScalingHandleDrag(e.getPoint(), true);
      } else if (isPointInScalingHandle(e.getPoint(), false)) {
         handleBeingDragged_ = Handle.SCALING_MIN;
         startScalingHandleDrag(e.getPoint(), false);
      } else if (isPointInGammaHandle(e.getPoint())) {
         handleBeingDragged_ = Handle.GAMMA;
         startGammaHandleDrag(e.getPoint());
      }
   }

   private void mouseReleased(MouseEvent e) {
      try {
         switch (handleBeingDragged_) {
            case NONE:
               return;
            case SCALING_MIN:
               finishScalingHandleDrag(e.getPoint(), false);
               break;
            case SCALING_MAX:
               finishScalingHandleDrag(e.getPoint(), true);
               break;
            case GAMMA:
               finishGammaHandleDrag(e.getPoint());
               break;
            default:
               throw new AssertionError(handleBeingDragged_.name());
         }
      } finally {
         handleBeingDragged_ = Handle.NONE;
      }
   }

   private void mouseDragged(MouseEvent e) {
      switch (handleBeingDragged_) {
         case NONE:
            return;
         case SCALING_MIN:
            continueScalingHandleDrag(e.getPoint(), false);
            break;
         case SCALING_MAX:
            continueScalingHandleDrag(e.getPoint(), true);
            break;
         case GAMMA:
            continueGammaHandleDrag(e.getPoint());
            break;
         default:
            throw new AssertionError(handleBeingDragged_.name());
      }
   }

   private boolean isPointInScalingLabel(Point p, boolean top) {
      return getScalingLabelRect(selectedComponent_, top).contains(p);
   }

   private boolean isPointInScalingHandle(Point p, boolean top) {
      return getScalingHandleRect(selectedComponent_, top).contains(p);
   }

   private boolean isPointInScalingArea(Point p, boolean top) {
      return getScalingAreaRect(top).contains(p);
   }

   private boolean isPointInGammaHandle(Point p) {
      if (!allowGammaScaling_) {
         return false;
      }
      return getGammaHandleRect().contains(p);
   }

   private boolean isPointInAxisRangeLabel(Point p, boolean top) {
      Rectangle rect = top ? rangeMaxLabelRect_ : rangeMinLabelRect_;
      return rect != null && rect.contains(p);
   }

   /**
    * Opens a spinner for editing one end of the axis.
    *
    * <p>Both ends are reported together, since the listener stores them as a pair.
    *
    * @param top true to edit the high end, false for the low end
    */
   private void startAxisRangeEdit(final boolean top) {
      final ComponentState state = componentStates_.get(selectedComponent_);
      final FloatCoordinateMapper mapper = state.floatMapper_;
      if (mapper == null) {
         return;
      }
      final double axisMin = mapper.getRangeMin();
      final double axisMax = mapper.binIndexToPixelValue(mapper.getBinCount());
      final double current = top ? axisMax : axisMin;
      final double span = Math.abs(axisMax - axisMin);
      // Allow a generous range around the current axis, and a step that is fine enough to
      // be useful but not so fine that reaching a nearby value takes many clicks.
      final double limit = Math.max(1.0, span) * 1000.0;
      double step = span > 0.0 ? span / 100.0 : 1.0;
      final JSpinner spinner = new JSpinner(
            new SpinnerNumberModel(current, current - limit, current + limit, step));
      spinner.setPreferredSize(
            new Dimension(UiScale.scale(110), spinner.getPreferredSize().height));
      spinner.addChangeListener((ChangeEvent e) -> {
         double val = ((Number) spinner.getValue()).doubleValue();
         // Re-read the opposite end each time: it may have been updated by an earlier
         // change from this same spinner.
         FloatCoordinateMapper cur = componentStates_.get(selectedComponent_).floatMapper_;
         if (cur == null) {
            return;
         }
         double otherMin = cur.getRangeMin();
         double otherMax = cur.binIndexToPixelValue(cur.getBinCount());
         double newMin = top ? otherMin : val;
         double newMax = top ? val : otherMax;
         if (newMax <= newMin) {
            return; // Ignore inverted ranges rather than fighting the user mid-edit
         }
         listeners_.fire().histogramAxisRangeChanged(selectedComponent_, newMin, newMax);
      });
      JPopupMenu popup = new JPopupMenu();
      popup.add(spinner);
      popup.validate();
      Rectangle labelRect = top ? rangeMaxLabelRect_ : rangeMinLabelRect_;
      int x = (labelRect != null ? labelRect.x : getGraphRect().x)
            - popup.getPreferredSize().width / 2;
      popup.show(this, x, getBounds().height);
   }

   private void startScalingEdit(final boolean top) {
      final ComponentState state = componentStates_.get(selectedComponent_);
      if (state.floatMapper_ != null) {
         startFloatScalingEdit(top, state);
      } else {
         startIntegerScalingEdit(top, state);
      }
   }

   private void startIntegerScalingEdit(final boolean top, final ComponentState state) {
      long intensity = top ? state.scalingMax_ : state.scalingMin_;
      long min = top ? state.scalingMin_ + 1 : state.rangeMin_;
      long max = top ? state.rangeMax_ : state.scalingMax_ - 1;
      // TODO spinner model fails if not min <= value <= max!!!
      final JSpinner scalingSpinner = new JSpinner(
            new SpinnerNumberModel((int) intensity, (int) min, (int) max, 1));
      scalingSpinner.addChangeListener((ChangeEvent e) -> {
         long intensity1 = (Integer) scalingSpinner.getValue();
         if (top) {
            intensity1 = Math.max(state.scalingMin_ + 1, intensity1);
            setComponentScaling(selectedComponent_, state.scalingMin_, intensity1);
            listeners_.fire().histogramScalingMaxChanged(selectedComponent_, intensity1);
         } else {
            intensity1 = Math.min(state.scalingMax_ - 1, intensity1);
            setComponentScaling(selectedComponent_, intensity1, state.scalingMax_);
            listeners_.fire().histogramScalingMinChanged(selectedComponent_, intensity1);
         }
      });
      JPopupMenu popup = new JPopupMenu();
      popup.add(scalingSpinner);
      popup.validate();
      int x = (int) getScalingHandlePos(selectedComponent_, top)
            - popup.getPreferredSize().width / 2;
      int y = top ? -popup.getPreferredSize().height : getBounds().height;
      popup.show(this, x, y);
   }

   private void startFloatScalingEdit(final boolean top, final ComponentState state) {
      final FloatCoordinateMapper mapper = state.floatMapper_;
      long curBin = top ? state.scalingMax_ : state.scalingMin_;
      long minBin = top ? state.scalingMin_ + 1 : 0;
      long maxBin = top ? (long) mapper.getBinCount() : state.scalingMax_ - 1;
      double curVal = mapper.binIndexToPixelValue(curBin);
      double minVal = mapper.binIndexToPixelValue(minBin);
      double maxVal = mapper.binIndexToPixelValue(maxBin);
      double step = mapper.getBinWidth();
      final JSpinner spinner = new JSpinner(
            new SpinnerNumberModel(curVal, minVal, maxVal, step));
      spinner.addChangeListener((ChangeEvent e) -> {
         double val = ((Number) spinner.getValue()).doubleValue();
         long binIdx = mapper.pixelValueToBinIndex(val);
         // The handle is drawn at a bin index, but the stored range keeps the exact value
         // the user typed: rounding it to a bin here would be visible on the image.
         if (top) {
            binIdx = Math.max(state.scalingMin_ + 1, binIdx);
            setComponentScaling(selectedComponent_, state.scalingMin_, binIdx);
            listeners_.fire().histogramFloatScalingChanged(selectedComponent_,
                  mapper.binIndexToPixelValue(state.scalingMin_), val);
         } else {
            binIdx = Math.min(state.scalingMax_ - 1, binIdx);
            setComponentScaling(selectedComponent_, binIdx, state.scalingMax_);
            listeners_.fire().histogramFloatScalingChanged(selectedComponent_,
                  val, mapper.binIndexToPixelValue(state.scalingMax_));
         }
      });
      JPopupMenu popup = new JPopupMenu();
      popup.add(spinner);
      popup.validate();
      int x = (int) getScalingHandlePos(selectedComponent_, top)
            - popup.getPreferredSize().width / 2;
      int y = top ? -popup.getPreferredSize().height : getBounds().height;
      popup.show(this, x, y);
   }

   private void jumpSetScaling(int mouseX, boolean top) {
      ComponentState state = componentStates_.get(selectedComponent_);
      long intensity = Math.round(
            graphXPosToIntensityFraction(mouseX) * (state.rangeMax_ - state.rangeMin_)
            + state.rangeMin_);
      intensity = Math.max(state.rangeMin_, Math.min(state.rangeMax_, intensity));
      if (top) {
         intensity = Math.max(state.scalingMin_ + 1, intensity);
         setComponentScaling(selectedComponent_, state.scalingMin_, intensity);
         listeners_.fire().histogramScalingMaxChanged(selectedComponent_, intensity);
      } else {
         intensity = Math.min(state.scalingMax_ - 1, intensity);
         setComponentScaling(selectedComponent_, intensity, state.scalingMax_);
         listeners_.fire().histogramScalingMinChanged(selectedComponent_, intensity);
      }
   }

   private void startScalingHandleDrag(Point startPoint, boolean top) {
      ComponentState state = componentStates_.get(selectedComponent_);
      scalingHandleDragOriginalValue_ =
            top ? state.scalingMax_ : state.scalingMin_;
      handleScalingHandleMovement(startPoint, top);
   }

   private void startGammaHandleDrag(Point startPoint) {
      gammaHandleDragOriginalValue_ = gamma_;
   }

   private void continueScalingHandleDrag(Point mousePosition, boolean top) {
      handleScalingHandleMovement(mousePosition, top);
   }

   private void continueGammaHandleDrag(Point mousePosition) {
      handleGammaHandleMovement(mousePosition);
   }

   private void finishScalingHandleDrag(Point mousePosition, boolean top) {
      handleScalingHandleMovement(mousePosition, top);
   }

   private void finishGammaHandleDrag(Point mousePosition) {
      handleGammaHandleMovement(mousePosition);
   }

   private void handleScalingHandleMovement(Point mousePosition, boolean top) {
      ComponentState state = componentStates_.get(selectedComponent_);
      long intensity;
      if (getValidDragRect().contains(mousePosition)) {
         float intensityFrac = graphXPosToIntensityFraction(mousePosition.x);
         intensity = Math.round(intensityFrac * (state.rangeMax_ - state.rangeMin_)
               + state.rangeMin_);
      } else {
         intensity = scalingHandleDragOriginalValue_;
      }
      intensity = Math.max(state.rangeMin_, Math.min(state.rangeMax_, intensity));
      if (top) {
         intensity = Math.max(state.scalingMin_ + 1, intensity);
         setComponentScaling(selectedComponent_, state.scalingMin_, intensity);
         listeners_.fire().histogramScalingMaxChanged(selectedComponent_, intensity);
      } else {
         intensity = Math.min(state.scalingMax_ - 1, intensity);
         setComponentScaling(selectedComponent_, intensity, state.scalingMax_);
         listeners_.fire().histogramScalingMinChanged(selectedComponent_, intensity);
      }
   }

   private void handleGammaHandleMovement(Point mousePosition) {
      double gamma;
      if (getValidDragRect().contains(mousePosition)) {
         gamma = graphPosToGamma(mousePosition.x, mousePosition.y);
      } else {
         gamma = gammaHandleDragOriginalValue_;
      }
      setGamma(gamma);
      listeners_.fire().histogramGammaChanged(gamma);
   }

   private Rectangle getValidDragRect() {
      Rectangle frameBounds = getTopLevelAncestor().getBounds();
      Point frameLoc = frameBounds.getLocation();
      SwingUtilities.convertPointFromScreen(frameLoc, this);
      return new Rectangle(frameLoc.x, frameLoc.y,
            frameBounds.width, frameBounds.height);
   }
}