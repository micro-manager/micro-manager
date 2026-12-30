package org.micromanager.tileddataviewer.internal.gui;

import java.awt.Color;
import java.util.Timer;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import mmcorej.org.json.JSONObject;
import net.miginfocom.swing.MigLayout;


/**
 *
 * @author henrypinkard
 */
public class MetadataPanel extends javax.swing.JPanel {

   private final MetadataTableModel imageMetadataModel_;
   private final MetadataTableModel summaryMetadataModel_;
   private volatile Timer updateTimer_;
   private JSONObject summaryMetadata_;

   /**
    * Creates new form MetadataPanelNew.
    */
   public MetadataPanel() {
      imageMetadataModel_ = new MetadataTableModel();
      summaryMetadataModel_ = new MetadataTableModel();
      initComponents();
   }

   public void prepareForClose() {
      if (updateTimer_ != null) {
         updateTimer_.cancel();
      }
      updateTimer_ = null;
   }

   public void setSummaryMetadata(JSONObject metadata) {
      summaryMetadata_ = metadata;
      summaryMetadataModel_.setMetadata(summaryMetadata_);
   }

   public void updateImageMetadata(JSONObject md) {
      imageMetadataModel_.setMetadata(md);
   }

   /**
    * This method is called from within the constructor to initialize the form.
    */
   @SuppressWarnings("unchecked")
   private void initComponents() {

      acqImageTabbedPane_ = new javax.swing.JTabbedPane();
      summaryMDPanel_ = new javax.swing.JPanel();
      jScrollPane2 = new javax.swing.JScrollPane();
      jTable1 = new javax.swing.JTable();
      imageMDPanel_ = new javax.swing.JPanel();
      jScrollPane1 = new javax.swing.JScrollPane();
      jTable2 = new javax.swing.JTable();

      // A plain JTable keeps a fixed pixel row height regardless of its font.
      jTable1.setRowHeight(Math.max(jTable1.getRowHeight(),
            jTable1.getFontMetrics(jTable1.getFont()).getHeight()));
      jTable2.setRowHeight(jTable1.getRowHeight());
      jTable1.setModel(summaryMetadataModel_);
      jScrollPane2.setViewportView(jTable1);

      summaryMDPanel_.setLayout(new MigLayout("fill, insets 0"));
      summaryMDPanel_.add(jScrollPane2, "grow, push, w 373, h 283");


      jTable2.setModel(imageMetadataModel_);
      jScrollPane1.setViewportView(jTable2);

      imageMDPanel_.setLayout(new MigLayout("fill, insets 0"));
      imageMDPanel_.add(jScrollPane1, "grow, push, w 373, h 283");

      acqImageTabbedPane_.addTab("Image metadata", imageMDPanel_);
      acqImageTabbedPane_.addTab("Acquisition summary metadata", summaryMDPanel_);


      Color niceBlue = new Color(0, 126, 255);
      Color labelForeground = Color.black;

      acqImageTabbedPane_.addChangeListener(e -> {
         for (int i = 0; i < acqImageTabbedPane_.getTabCount(); i++) {
            if (i == acqImageTabbedPane_.getSelectedIndex()) {
               // Change color of selected tab.
               acqImageTabbedPane_.setForegroundAt(i, niceBlue);
            } else {
               // Change color of unselected tabs.
               acqImageTabbedPane_.setForegroundAt(i, labelForeground);
            }
         }
      });

      acqImageTabbedPane_.setForegroundAt(0, niceBlue);
      acqImageTabbedPane_.setForegroundAt(1, labelForeground);


      this.setLayout(new MigLayout("fill, insets 0"));
      this.add(acqImageTabbedPane_, "grow, push");

      acqImageTabbedPane_.getAccessibleContext().setAccessibleName("");
   }


   private JTabbedPane acqImageTabbedPane_;
   private JPanel imageMDPanel_;
   private JScrollPane jScrollPane1;
   private JScrollPane jScrollPane2;
   private JTable jTable1;
   private JTable jTable2;
   private JPanel summaryMDPanel_;
}
