/*
 * DetectorJDialog.java
 *
 * Created on Feb 14, 2011, 9:48:28 AM
 */

package org.micromanager.internal.hcwizard;

import java.awt.Toolkit;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JScrollPane;
import javax.swing.JTextPane;
import net.miginfocom.swing.MigLayout;

/**
 * @author karlhoover
 */
public final class DetectorJDialog extends JDialog {
   private JTextPane detectionTextPane_;

   public boolean cancelRequest() {
      return cancelRequest_;
   }

   public void progressText(final String t) {
      detectionTextPane_.setText(t);
   }

   private boolean cancelRequest_;


   /**
    * Creates new form DetectorJDialog.
    */
   public DetectorJDialog(java.awt.Dialog parent, boolean modal) {
      super(parent, modal);
      java.net.URL iconUrl = getClass().getResource("/org/micromanager/icons/microscope.gif");
      if (iconUrl != null) {
         setIconImage(Toolkit.getDefaultToolkit().getImage(iconUrl));
      }
      initComponents();
      cancelRequest_ = false;
   }

   /**
    * This method is called from within the constructor to
    * initialize the form.
    */
   private void initComponents() {

      final JButton cancelButton = new JButton();
      final JScrollPane jScrollPane2 = new JScrollPane();
      detectionTextPane_ = new JTextPane();

      addComponentListener(new java.awt.event.ComponentAdapter() {
         public void componentShown(java.awt.event.ComponentEvent evt) {
            formComponentShown(evt);
         }
      });

      cancelButton.setText("Cancel");
      cancelButton.addActionListener(this::cancelButton_ActionPerformed);

      jScrollPane2.setViewportView(detectionTextPane_);

      getContentPane().setLayout(new MigLayout("fill"));
      getContentPane().add(jScrollPane2, "grow, push, w 361, h 156, wrap 17");
      getContentPane().add(cancelButton);

      pack();
   }

   @SuppressWarnings("checkstyle:MethodName")
   private void cancelButton_ActionPerformed(java.awt.event.ActionEvent evt) {
      System.out.print("cancelButton_ActionPerformed");
      cancelRequest_ = true;
   }

   private void formComponentShown(java.awt.event.ComponentEvent evt) {
      cancelRequest_ = false;
   }

}
