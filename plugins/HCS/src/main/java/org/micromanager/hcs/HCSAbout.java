package org.micromanager.hcs;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.Toolkit;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JPanel;
import javax.swing.JTextPane;
import javax.swing.border.EmptyBorder;
import org.micromanager.ApplicationUiScale;


/**
 * Provides information about this plugin (mainly disclaimers).
 */
public class HCSAbout extends JDialog {
   private static final long serialVersionUID = 1L;

   private final ApplicationUiScale ui_;

   /**
    * Create the dialog.
    *
    * @param parent The HCS plugin GUI.
    */
   public HCSAbout(SiteGenerator parent, final ApplicationUiScale ui) {
      ui_ = ui;
      java.net.URL iconUrl = getClass().getResource("/org/micromanager/icons/microscope.gif");
      if (iconUrl != null) {
         setIconImage(Toolkit.getDefaultToolkit().getImage(iconUrl));
      }
      super.setModal(true);
      super.setTitle("About HCS Site Generator " + HCSPlugin.VERSION_INFO);
      super.setBounds(200, 200, ui_.scale(462), ui_.scale(273));
      super.setLocationRelativeTo(parent);
      super.getContentPane().setLayout(new BorderLayout());
      JPanel contentPanel = new JPanel();
      contentPanel.setBorder(new EmptyBorder(5, 5, 5, 5));
      super.getContentPane().add(contentPanel, BorderLayout.CENTER);
      contentPanel.setLayout(new BorderLayout(0, 0));
      JTextPane txtpnHcsModuleCopyright = new JTextPane();
      txtpnHcsModuleCopyright.setEditable(false);
      txtpnHcsModuleCopyright.setBackground(contentPanel.getBackground());
      txtpnHcsModuleCopyright.setForeground(contentPanel.getForeground());
      txtpnHcsModuleCopyright.setText("HCS Site Generator\r\n\r\n"
            + "Derived from HCS plugin by 100X Imaging Inc.\r\n"
            + "THIS SOFTWARE IS PROVIDED IN THE HOPE THAT IT MAY BE USEFUL, "
            + "WITHOUT ANY REPRESENTATIONS OR WARRANTIES, INCLUDING WITHOUT "
            + "LIMITATION THE WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A "
            + "PARTICULAR PURPOSE. IN NO EVENT SHALL AUTHOR BE LIABLE FOR INDIRECT, "
            + "EXEMPLARY, PUNITIVE, INCIDENTAL, OR CONSEQUENTIAL DAMAGES ARISING "
            + "FROM USE OF THIS SOFTWARE, REGARDLESS OF THE FORM OF ACTION, AND "
            + "WHETHER OR NOT THE AUTHOR HAS BEEN INFORMED OF, OR OTHERWISE MIGHT "
            + "HAVE ANTICIPATED, THE POSSIBILITY OF SUCH DAMAGES.\r\n\r\n");
      contentPanel.add(txtpnHcsModuleCopyright);
      JPanel buttonPane = new JPanel();
      buttonPane.setLayout(new FlowLayout(FlowLayout.RIGHT));
      super.getContentPane().add(buttonPane, BorderLayout.SOUTH);
      JButton okButton = new JButton("OK");
      okButton.addActionListener(e -> dispose());
      okButton.setActionCommand("OK");
      buttonPane.add(okButton);
      super.getRootPane().setDefaultButton(okButton);
   }

}
