///////////////////////////////////////////////////////////////////////////////
//FILE:          AutoWB.java
//PROJECT:       PMQI_WhiteBalance
//-----------------------------------------------------------------------------
//AUTHOR:        Andrej Bencur, abencur@photometrics.com, April 14, 2015
//COPYRIGHT:     QImaging, Surrey, BC, 2015
//LICENSE:       This file is distributed under the BSD license.
//               License text is included with the source distribution.
//               This file is distributed in the hope that it will be useful,
//               but WITHOUT ANY WARRANTY; without even the implied warranty
//               of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
//               IN NO EVENT SHALL THE COPYRIGHT OWNER OR
//               CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT,
//               INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES.

package org.micromanager.pmqi;

import javax.swing.UIManager;
import net.miginfocom.swing.MigLayout;

/**
 * @author Andrej
 */
public class WarningForm extends javax.swing.JFrame {
   String warningMessage;

   /**
    * Creates new form WarningForm
    *
    * @param warningToShow
    */
   public WarningForm(String warningToShow) {
      warningMessage = warningToShow;
      initComponents();
      lblWarningMessage.setText(warningMessage);
   }

   /**
    * This method is called from within the constructor to initialize the form.
    */
   @SuppressWarnings("unchecked")
   private void initComponents() {

      lblWarningMessage = new javax.swing.JLabel();
      btnOK = new javax.swing.JButton();

      setDefaultCloseOperation(javax.swing.WindowConstants.DISPOSE_ON_CLOSE);
      setAlwaysOnTop(true);

      // Bold, and 14/12 of the default size; the default font follows the UI scale.
      final java.awt.Font labelFont = lblWarningMessage.getFont();
      lblWarningMessage.setFont(labelFont.deriveFont(java.awt.Font.BOLD,
            labelFont.getSize2D() * 14.0f / 12.0f));
      lblWarningMessage.setHorizontalAlignment(javax.swing.SwingConstants.CENTER);
      lblWarningMessage.setText("Warning comes here");

      btnOK.setText("OK");
      btnOK.addActionListener(new java.awt.event.ActionListener() {
         public void actionPerformed(java.awt.event.ActionEvent evt) {
            btnOKActionPerformed(evt);
         }
      });

      getContentPane().setLayout(new MigLayout("fill, insets 60 90 60 90"));
      getContentPane().add(lblWarningMessage, "alignx center, wmin 206, h 86, wrap 56");
      getContentPane().add(btnOK, "alignx center");

      pack();
   }

   private void btnOKActionPerformed(
         java.awt.event.ActionEvent evt) {
      this.dispose();
   }

   /**
    * @param args the command line arguments.
    */
   public static void main(String[] args) {
      /* Set the Nimbus look and feel */
      //<editor-fold defaultstate="collapsed" desc=" Look and feel setting code (optional) ">
      /* If Nimbus (introduced in Java SE 6) is not available, stay with the default look and feel.
       * For details see http://download.oracle.com/javase/tutorial/uiswing/lookandfeel/plaf.html
       */
      try {
         for (UIManager.LookAndFeelInfo info : UIManager.getInstalledLookAndFeels()) {
            if ("Nimbus".equals(info.getName())) {
               javax.swing.UIManager.setLookAndFeel(info.getClassName());
               break;
            }
         }
      } catch (ClassNotFoundException ex) {
         java.util.logging.Logger.getLogger(WarningForm.class.getName())
               .log(java.util.logging.Level.SEVERE, null, ex);
      } catch (InstantiationException ex) {
         java.util.logging.Logger.getLogger(WarningForm.class.getName())
               .log(java.util.logging.Level.SEVERE, null, ex);
      } catch (IllegalAccessException ex) {
         java.util.logging.Logger.getLogger(WarningForm.class.getName())
               .log(java.util.logging.Level.SEVERE, null, ex);
      } catch (javax.swing.UnsupportedLookAndFeelException ex) {
         java.util.logging.Logger.getLogger(WarningForm.class.getName())
               .log(java.util.logging.Level.SEVERE, null, ex);
      }
      //</editor-fold>

      /* Create and display the form */
      java.awt.EventQueue.invokeLater(new Runnable() {
         @Override
         public void run() {
            new WarningForm("Warning message").setVisible(true);
         }
      });
   }

   private javax.swing.JButton btnOK;
   private javax.swing.JLabel lblWarningMessage;
}
