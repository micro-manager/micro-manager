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
import javax.swing.border.LineBorder;
import net.miginfocom.swing.MigLayout;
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
      getContentPane().setLayout(new MigLayout("fill, insets 10 9 9 9, gapy 4",
            "[][65!, fill]5[grow, fill]", "[][][][][][][grow]"));
      super.setIconImage(Toolkit.getDefaultToolkit().getImage(
            getClass().getResource("/org/micromanager/icons/microscope.gif")));
      super.setBounds(100, 100, UiScale.scale(542), UiScale.scale(298));
      WindowPositioning.setUpBoundsMemory(this, this.getClass(), null);
      setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);

      panel_ = new GraphPanel();
      panel_.setBorder(new LineBorder(Color.black, 1, false));
      getContentPane().add(panel_, "cell 2 0 1 7, grow");

      final JLabel xMinLabel = new JLabel();
      xMinLabel.setFont(UiScale.font(Font.PLAIN, 10));
      xMinLabel.setText("X Min");
      getContentPane().add(xMinLabel, "cell 0 0");

      fldXMin = new JTextField();
      getContentPane().add(fldXMin, "cell 1 0");

      final JLabel xMinLabel_1 = new JLabel();
      xMinLabel_1.setFont(UiScale.font(Font.PLAIN, 10));
      xMinLabel_1.setText("X Max");
      getContentPane().add(xMinLabel_1, "cell 0 1");

      fldXMax = new JTextField();
      getContentPane().add(fldXMax, "cell 1 1");

      final JLabel xMinLabel_2 = new JLabel();
      xMinLabel_2.setFont(UiScale.font(Font.PLAIN, 10));
      xMinLabel_2.setText("Y Min");
      getContentPane().add(xMinLabel_2, "cell 0 2, gaptop 8");

      fldYMin = new JTextField();
      getContentPane().add(fldYMin, "cell 1 2, gaptop 8");

      fldYMax = new JTextField();
      getContentPane().add(fldYMax, "cell 1 3");

      final JLabel xMinLabel_1_2 = new JLabel();
      xMinLabel_1_2.setFont(UiScale.font(Font.PLAIN, 10));
      xMinLabel_1_2.setText("Y Max");
      getContentPane().add(xMinLabel_1_2, "cell 0 3");

      final JButton btnAutoscale = new JButton();
      btnAutoscale.setFont(UiScale.font(Font.PLAIN, 10));
      btnAutoscale.addActionListener(e -> setAutoScale());
      btnAutoscale.setText("Autoscale");
      getContentPane().add(btnAutoscale, "cell 0 4 2 1, growx, gaptop 8");

      final JButton btnRefresh = new JButton();
      btnRefresh.setFont(UiScale.font(Font.PLAIN, 10));
      btnRefresh.addActionListener(e -> refreshAction.run());
      btnRefresh.setText("Refresh");
      getContentPane().add(btnRefresh, "cell 0 5 2 1, growx");
   }
}
