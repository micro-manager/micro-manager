///////////////////////////////////////////////////////////////////////////////
//PROJECT:       Micro-Manager
//SUBSYSTEM:     mmstudio
//-----------------------------------------------------------------------------
//
// AUTHOR:       Nenad Amodaj, nenad@amodaj.com, Dec 1, 2005
//
// COPYRIGHT:    University of California, San Francisco, 2006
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

package org.micromanager.internal.dialogs;

import ij.IJ;
import java.awt.Color;
import java.awt.Font;
import java.awt.Insets;
import java.awt.Toolkit;
import java.awt.Window;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.ImageIcon;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.border.LineBorder;
import net.miginfocom.layout.CC;
import net.miginfocom.layout.LC;
import net.miginfocom.swing.MigLayout;
import org.micromanager.IntroPlugin;
import org.micromanager.Studio;
import org.micromanager.internal.MMStudio;
import org.micromanager.internal.StartupSettings;
import org.micromanager.internal.dialogs.introdialogparts.ConfigSelectionUIController;
import org.micromanager.internal.dialogs.introdialogparts.FastInitializationUIController;
import org.micromanager.internal.dialogs.introdialogparts.ProfileSelectionUIController;
import org.micromanager.internal.utils.ReportingUtils;
import org.micromanager.internal.utils.ScaledIcon;
import org.micromanager.internal.utils.UiRescaler;
import org.micromanager.internal.utils.UiScale;
import org.micromanager.profile.internal.UserProfileAdmin;

/**
 * Splash screen and introduction dialog.
 * Opens up at startup and allows selection of the configuration file.
 */
public final class IntroDlg extends JDialog {

   // Not cached: follows changes of the UI scale.
   private static Font defaultFont() {
      return UiScale.font(Font.PLAIN, 10);
   }

   private boolean okFlag_ = true;

   private ProfileSelectionUIController profileController_;
   private ConfigSelectionUIController configController_;
   private UserProfileAdmin admin_;
   private boolean skipProfileSelection_ = false;
   private JPanel contentsPanel_;
   private JLabel introImage_;
   private JTextArea welcomeTextArea_;

   public static String DISCLAIMER_TEXT =
         "This software is distributed free of charge in the hope that it will be useful, "
               + "but WITHOUT ANY WARRANTY; without even the implied warranty "
               + "of merchantability or fitness for a particular purpose. In no event shall "
               + "the copyright owner or contributors be liable for any direct, indirect, "
               + "incidental, special, examplary, or consequential damages.\n\nCopyright "
               + "University of California San Francisco, 2005-2020. All rights reserved.";

   public static String SUPPORT_TEXT =
         "Micro-Manager was funded by grants from the Sandler Foundation and NIH, "
               + "and is now supported by the CZI.";

   public static String CITATION_TEXT =
         "If you have found this software useful, please cite Micro-Manager in your publications.";

   /**
    * Shows the Splash screen.
    *
    * @param studio     Instance of MMStudio.  Can not be null.
    * @param versionStr Micro-Manager version, will be displayed for the used.
    */
   public IntroDlg(Studio studio, String versionStr) {
      // Passing null here causes the dialog to have an invisible parent frame that
      // shows up in the task bar.
      super((Window) null);

      super.setIconImage(Toolkit.getDefaultToolkit().getImage(
            getClass().getResource("/org/micromanager/icons/microscope.gif")));
      // Select a plugin to use to customize the dialog.
      Map<String, IntroPlugin> plugins = studio == null
            ? Collections.emptyMap() : studio.plugins().getIntroPlugins();
      IntroPlugin plugin = null;
      if (!plugins.isEmpty()) {
         // Take the alphabetically first intro plugin we see.
         ArrayList<String> names = new ArrayList<>(plugins.keySet());
         Collections.sort(names);
         plugin = plugins.get(names.get(0));
         if (plugins.size() > 1) {
            ReportingUtils.logError("Multiple IntroPlugins found; using " + names.get(0));
         }
      }

      super.setFont(defaultFont());
      super.setTitle("Micro-Manager Startup");
      super.setName("Intro");
      super.setResizable(false);
      super.setModal(true);
      super.setUndecorated(true);
      if (!IJ.isMacOSX()) {
         ((JPanel) super.getContentPane()).setBorder(BorderFactory.createLineBorder(Color.GRAY));
      }

      LC contentsConstraints = new LC().insets("0").gridGap("0", "0");
      if (IJ.isMacOSX()) {
         // On macOS, MigLayout lets buttons extend beyond their cell by the
         // blank margin that the Aqua look-and-feel paints around them. With
         // insets of zero that puts the edges of the buttons outside of the
         // dialog, so keep the buttons within their cells here.
         contentsConstraints.noVisualPadding();
      }
      final JPanel contentsPanel = new JPanel(new MigLayout(contentsConstraints));
      JLabel introImage = new JLabel();
      Icon splash = plugin == null ? null : plugin.getSplashImage();
      if (splash == null) {
         splash = ScaledIcon.get("/org/micromanager/icons/splash.gif");
      } else if (splash instanceof ImageIcon && !(splash instanceof ScaledIcon)) {
         splash = ScaledIcon.of(((ImageIcon) splash).getImage());
      }
      introImage.setIcon(splash);
      introImage.setBorder(new LineBorder(Color.black, 1, false));
      contentsPanel.add(introImage,
            new CC().width("pref:pref:pref").pushX().alignX("center").wrap());

      final JLabel microscopeManagerLabel = new JLabel();
      microscopeManagerLabel.setFont(UiScale.font(Font.BOLD, 12));
      microscopeManagerLabel.setText("Micro-Manager Startup Configuration");
      contentsPanel.add(microscopeManagerLabel, new CC().gapLeft("5").wrap());

      final JLabel versionLabel = new JLabel();
      versionLabel.setFont(defaultFont());
      versionLabel.setText("MMStudio Version " + versionStr);
      contentsPanel.add(versionLabel, new CC().gapLeft("5").wrap());

      try {
         admin_ = ((MMStudio) studio).profileAdmin();
         profileController_ = ProfileSelectionUIController.create(studio.app(), admin_);
         StartupSettings startupSettings = StartupSettings.create(
               admin_.getNonSavingProfile(admin_.getUUIDOfCurrentProfile()));
         skipProfileSelection_ = startupSettings.shouldSkipProfileSelectionAtStartup();
         if (!skipProfileSelection_) {
            JLabel userProfileLabel = new JLabel("User Profile:");
            userProfileLabel.setFont(defaultFont());
            contentsPanel.add(userProfileLabel, new CC().gapTop("5").gapLeft("5").wrap());
            contentsPanel.add(profileController_.getUI(), new CC().growX().gapRight("5").wrap());
         }
         final JLabel loadConfigurationLabel = new JLabel();
         loadConfigurationLabel.setFont(defaultFont());
         loadConfigurationLabel.setText("Hardware Configuration File:");
         contentsPanel.add(loadConfigurationLabel, new CC().gapLeft("5").wrap());

         configController_ = ConfigSelectionUIController.create(admin_);
         contentsPanel.add(configController_.getUI(), new CC().growX().gapRight("5").wrap());

         FastInitializationUIController fastInitializationUIController =
                  FastInitializationUIController.create(admin_);
         if (fastInitializationUIController.getUI() != null) {
            contentsPanel.add(fastInitializationUIController.getUI(), new CC().gapLeft("5").wrap());
         }


      } catch (IOException e) {
         ReportingUtils.showError(e,
               "There was an error accessing the user profiles.");
      }

      JTextArea welcomeTextArea = new JTextArea() {
         @Override
         public Insets getInsets() {
            return new Insets(10, 10, 10, 10);
         }
      };
      welcomeTextArea.setBorder(BorderFactory.createEtchedBorder());
      welcomeTextArea.setWrapStyleWord(true);
      welcomeTextArea.setText(DISCLAIMER_TEXT + "\n\n" + SUPPORT_TEXT + "\n\n" + CITATION_TEXT);

      welcomeTextArea.setLineWrap(true);
      welcomeTextArea.setFont(defaultFont());
      welcomeTextArea.setFocusable(false);
      welcomeTextArea.setEditable(false);
      contentsPanel.add(welcomeTextArea, new CC().gapLeft("5").growX().gapRight("5").wrap());

      final JButton okButton = new JButton();
      okButton.setFont(defaultFont());
      okButton.addActionListener(e -> {
         okFlag_ = true;
         setVisible(false);
      });
      okButton.setText("OK");
      super.getRootPane().setDefaultButton(okButton);
      okButton.requestFocusInWindow();

      final JButton cancelButton = new JButton();
      cancelButton.setFont(defaultFont());
      cancelButton.addActionListener(e -> {
         okFlag_ = false;
         setVisible(false);
      });
      cancelButton.setText("Cancel");

      contentsPanel.add(okButton,
            new CC().split().alignX("right").sizeGroup("btns").tag("ok"));
      contentsPanel.add(cancelButton,
            new CC().alignX("right").sizeGroup("btns").tag("cancel"));

      super.setLayout(new MigLayout(new LC().fill().insets("0").gridGap("0", "0")));
      super.getContentPane().add(contentsPanel, new CC().grow().push());
      contentsPanel_ = contentsPanel;
      introImage_ = introImage;
      welcomeTextArea_ = welcomeTextArea;
      // The profile chosen in this dialog may have another UI scale.
      super.getRootPane().putClientProperty(UiRescaler.PACK_ON_RESCALE, Boolean.TRUE);
      pack();

      super.setLocationRelativeTo(null);

      super.toFront();
      super.setVisible(true);
   }

   @Override
   public void pack() {
      if (welcomeTextArea_ != null) {
         // A wrapping text area only knows its height once it has a width.
         welcomeTextArea_.setSize(Math.max(UiScale.scale(300),
               introImage_.getPreferredSize().width - UiScale.scale(10)), Short.MAX_VALUE);
         contentsPanel_.invalidate();
         // Again, in case another row makes the dialog wider than the image.
         welcomeTextArea_.setSize(contentsPanel_.getPreferredSize().width - UiScale.scale(10),
               Short.MAX_VALUE);
         contentsPanel_.invalidate();
      }
      super.pack();
   }

   public boolean okChosen() {
      return okFlag_;
   }

   /**
    * Get the UUID of the selected profile.
    *
    * @return UUID of the selected profile.
    */
   public UUID getSelectedProfileUUID() {
      if (skipProfileSelection_) {
         return admin_.getUUIDOfDefaultProfile();
      }
      return profileController_.getSelectedProfileUUID();
   }

   public String getSelectedConfigFilePath() {
      return configController_.getSelectedConfigFilePath();
   }

   /**
    * Main method for testing.
    *
    * @param args command line arguments
    */
   public static void main(String[] args) {
      IntroDlg d = new IntroDlg(null, "VERSION HERE");
      System.out.println("OK = " + d.okChosen());
      System.out.println("Profile = " + d.getSelectedProfileUUID());
      System.out.println("Config = " + d.getSelectedConfigFilePath());
      System.exit(0);
   }
}