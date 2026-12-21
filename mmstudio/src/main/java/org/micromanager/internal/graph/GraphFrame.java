///////////////////////////////////////////////////////////////////////////////
//PROJECT:       Micro-Manager
//SUBSYSTEM:     mmstudio
//-----------------------------------------------------------------------------
//
// AUTHOR:       Nenad Amodaj, nenad@amodaj.com, October 29, 2006
//
// COPYRIGHT:    University of California, San Francisco, 2006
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
// CVS:          $Id$
//

package org.micromanager.internal.graph;

import java.awt.Color;
import java.awt.Font;
import java.awt.Toolkit;
import java.text.DecimalFormat;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JTextField;
import javax.swing.SpringLayout;
import javax.swing.border.LineBorder;
import org.micromanager.internal.utils.UiScale;
import org.micromanager.internal.utils.WindowPositioning;

/**
 * XY Graph window.
 * Used by the Line Profile utility.
 */
public final class GraphFrame extends JFrame {

   private static final long serialVersionUID = -4969643705861534777L;
   private final JTextField fldYMax;
   private final JTextField fldYMin;
   private final JTextField fldXMax;
   private final JTextField fldXMin;
   private final GraphPanel panel_;

   private void updateBounds() {
      GraphData.Bounds bounds = panel_.getGraphBounds();
      DecimalFormat fmt = new DecimalFormat("#0.00");
      fldXMin.setText(fmt.format(bounds.xMin));
      fldXMax.setText(fmt.format(bounds.xMax));
      fldYMin.setText(fmt.format(bounds.yMin));
      fldYMax.setText(fmt.format(bounds.yMax));
   }

   public void setAutoScale() {
      panel_.setAutoBounds();
      updateBounds();
      refresh();
   }

   public void setData(GraphData data) {
      panel_.setData(data);
      refresh();
   }

   public void setLabels(String xLabel, String yLabel) {
      panel_.setLabels(xLabel, yLabel);
      refresh();
   }

   public void refresh() {
      GraphData.Bounds bounds = panel_.getGraphBounds();
      if (fldXMin.getText().length() > 0 && fldYMin.getText().length() > 0
            && fldXMax.getText().length() > 0 && fldYMax.getText().length() > 0) {
         bounds.xMin = Double.parseDouble(fldXMin.getText());
         bounds.xMax = Double.parseDouble(fldXMax.getText());
         bounds.yMin = Double.parseDouble(fldYMin.getText());
         bounds.yMax = Double.parseDouble(fldYMax.getText());
      }
      panel_.setBounds(bounds);
      panel_.repaint();
   }

   /**
    * This is a temporary hack to allow the setting of xlimits manually as the
    * auto identification is buggy. --Prashanth (14th May 2009).
    */
   public void setXLimits(double xmin, double xmax) {
      GraphData.Bounds bounds = panel_.getGraphBounds();
      if (fldXMin.getText().length() > 0 && fldYMin.getText().length() > 0
            && fldXMax.getText().length() > 0 && fldYMax.getText().length() > 0) {
         bounds.xMin = xmin;
         bounds.xMax = xmax;
         bounds.yMin = Double.parseDouble(fldYMin.getText());
         bounds.yMax = Double.parseDouble(fldYMax.getText());
      }
      panel_.setBounds(bounds);
      panel_.repaint();
   }

   public GraphFrame(final Runnable refreshAction) {
      super("graph frame");

      setFont(UiScale.font(Font.PLAIN, 10));

      setTitle("Graph");
      SpringLayout springLayout = new SpringLayout();
      getContentPane().setLayout(springLayout);
      super.setIconImage(Toolkit.getDefaultToolkit().getImage(
            getClass().getResource("/org/micromanager/icons/microscope.gif")));
      super.setBounds(100, 100, UiScale.scale(542), UiScale.scale(298));
      WindowPositioning.setUpBoundsMemory(this, this.getClass(), null);
      setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);

      panel_ = new GraphPanel();
      panel_.setBorder(new LineBorder(Color.black, 1, false));
      getContentPane().add(panel_);
      springLayout.putConstraint(
            SpringLayout.SOUTH, panel_, UiScale.scale(-9), SpringLayout.SOUTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.EAST, panel_, UiScale.scale(-9), SpringLayout.EAST, getContentPane());
      springLayout.putConstraint(
            SpringLayout.NORTH, panel_, UiScale.scale(10), SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.WEST, panel_, UiScale.scale(120), SpringLayout.WEST, getContentPane());

      final JLabel xMinLabel = new JLabel();
      xMinLabel.setFont(UiScale.font(Font.PLAIN, 10));
      xMinLabel.setText("X Min");
      getContentPane().add(xMinLabel);
      springLayout.putConstraint(
            SpringLayout.EAST, xMinLabel, UiScale.scale(44), SpringLayout.WEST, getContentPane());
      springLayout.putConstraint(
            SpringLayout.WEST, xMinLabel, UiScale.scale(9), SpringLayout.WEST, getContentPane());
      springLayout.putConstraint(
            SpringLayout.NORTH, xMinLabel, UiScale.scale(15), SpringLayout.NORTH, getContentPane());

      fldXMin = new JTextField();
      getContentPane().add(fldXMin);
      springLayout.putConstraint(
            SpringLayout.SOUTH, fldXMin, UiScale.scale(32), SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.EAST, fldXMin, UiScale.scale(-5), SpringLayout.WEST, panel_);
      springLayout.putConstraint(
            SpringLayout.NORTH, fldXMin, UiScale.scale(15), SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.WEST, fldXMin, UiScale.scale(50), SpringLayout.WEST, getContentPane());

      final JLabel xMinLabel_1 = new JLabel();
      xMinLabel_1.setFont(UiScale.font(Font.PLAIN, 10));
      xMinLabel_1.setText("X Max");
      getContentPane().add(xMinLabel_1);
      springLayout.putConstraint(
            SpringLayout.SOUTH, xMinLabel_1, UiScale.scale(50),
                  SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.NORTH, xMinLabel_1, UiScale.scale(36),
                  SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.EAST, xMinLabel_1, UiScale.scale(49), SpringLayout.WEST, getContentPane());
      springLayout.putConstraint(
            SpringLayout.WEST, xMinLabel_1, UiScale.scale(9), SpringLayout.WEST, getContentPane());

      fldXMax = new JTextField();
      getContentPane().add(fldXMax);
      springLayout.putConstraint(
            SpringLayout.SOUTH, fldXMax, UiScale.scale(53), SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.NORTH, fldXMax, UiScale.scale(36), SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.EAST, fldXMax, 0, SpringLayout.EAST, fldXMin);
      springLayout.putConstraint(
            SpringLayout.WEST, fldXMax, UiScale.scale(50), SpringLayout.WEST, getContentPane());

      final JLabel xMinLabel_2 = new JLabel();
      xMinLabel_2.setFont(UiScale.font(Font.PLAIN, 10));
      xMinLabel_2.setText("Y Min");
      getContentPane().add(xMinLabel_2);
      springLayout.putConstraint(
            SpringLayout.SOUTH, xMinLabel_2, UiScale.scale(79),
                  SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.NORTH, xMinLabel_2, UiScale.scale(65),
                  SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.EAST, xMinLabel_2, UiScale.scale(49), SpringLayout.WEST, getContentPane());
      springLayout.putConstraint(
            SpringLayout.WEST, xMinLabel_2, UiScale.scale(9), SpringLayout.WEST, getContentPane());

      fldYMin = new JTextField();
      getContentPane().add(fldYMin);
      springLayout.putConstraint(
            SpringLayout.SOUTH, fldYMin, UiScale.scale(82), SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.NORTH, fldYMin, UiScale.scale(65), SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.EAST, fldYMin, 0, SpringLayout.EAST, fldXMax);
      springLayout.putConstraint(
            SpringLayout.WEST, fldYMin, UiScale.scale(50), SpringLayout.WEST, getContentPane());

      fldYMax = new JTextField();
      getContentPane().add(fldYMax);
      springLayout.putConstraint(
            SpringLayout.SOUTH, fldYMax, UiScale.scale(103), SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.NORTH, fldYMax, UiScale.scale(86), SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.EAST, fldYMax, 0, SpringLayout.EAST, fldYMin);
      springLayout.putConstraint(
            SpringLayout.WEST, fldYMax, UiScale.scale(50), SpringLayout.WEST, getContentPane());

      final JLabel xMinLabel_1_2 = new JLabel();
      xMinLabel_1_2.setFont(UiScale.font(Font.PLAIN, 10));
      xMinLabel_1_2.setText("Y Max");
      getContentPane().add(xMinLabel_1_2);
      springLayout.putConstraint(
            SpringLayout.SOUTH, xMinLabel_1_2, UiScale.scale(100),
                  SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.NORTH, xMinLabel_1_2, UiScale.scale(86),
                  SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.EAST, xMinLabel_1_2, UiScale.scale(55),
                  SpringLayout.WEST, getContentPane());
      springLayout.putConstraint(
            SpringLayout.WEST, xMinLabel_1_2, UiScale.scale(9),
                  SpringLayout.WEST, getContentPane());

      final JButton btnAutoscale = new JButton();
      btnAutoscale.setFont(UiScale.font(Font.PLAIN, 10));
      btnAutoscale.addActionListener(e -> setAutoScale());
      btnAutoscale.setText("Autoscale");
      getContentPane().add(btnAutoscale);
      springLayout.putConstraint(
            SpringLayout.EAST, btnAutoscale, UiScale.scale(116),
                  SpringLayout.WEST, getContentPane());
      springLayout.putConstraint(
            SpringLayout.NORTH, btnAutoscale, UiScale.scale(115),
                  SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.WEST, btnAutoscale, UiScale.scale(25),
                  SpringLayout.WEST, getContentPane());

      final JButton btnRefresh = new JButton();
      btnRefresh.setFont(UiScale.font(Font.PLAIN, 10));
      btnRefresh.addActionListener(e -> refreshAction.run());
      btnRefresh.setText("Refresh");
      getContentPane().add(btnRefresh);
      springLayout.putConstraint(
            SpringLayout.NORTH, btnRefresh, UiScale.scale(137),
                  SpringLayout.NORTH, getContentPane());
      springLayout.putConstraint(
            SpringLayout.EAST, btnRefresh, UiScale.scale(116), SpringLayout.WEST, getContentPane());
      springLayout.putConstraint(
            SpringLayout.WEST, btnRefresh, UiScale.scale(25), SpringLayout.WEST, getContentPane());
   }
}
