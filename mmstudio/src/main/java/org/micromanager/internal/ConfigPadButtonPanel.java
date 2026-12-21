///////////////////////////////////////////////////////////////////////////////
//PROJECT:       Micro-Manager
//SUBSYSTEM:     mmstudio
//-----------------------------------------------------------------------------
//
// AUTHOR:       
//
// COPYRIGHT:    University of California, San Francisco, 2014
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

package org.micromanager.internal;

import com.google.common.eventbus.Subscribe;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.Image;
import java.awt.Insets;
import java.awt.Toolkit;
import java.awt.event.ActionEvent;
import java.awt.image.FilteredImageSource;
import java.awt.image.RGBImageFilter;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;
import javax.swing.ImageIcon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingConstants;
import org.micromanager.ApplicationSkin;
import org.micromanager.Studio;
import org.micromanager.events.ApplicationSkinEvent;
import org.micromanager.internal.dialogs.GroupEditor;
import org.micromanager.internal.dialogs.PresetEditor;
import org.micromanager.internal.utils.JavaUtils;
import org.micromanager.internal.utils.ReportingUtils;
import org.micromanager.internal.utils.UiScale;

/**
 * Buttons under the ConfigPad that let the user add, remove, or edit
 * config groups and configuration within groups.
 */
public final class ConfigPadButtonPanel extends JPanel {
   private static final long serialVersionUID = 6481082898578589473L;

   private JButton addGroupButton_;
   private JButton removeGroupButton_;
   private JButton editGroupButton_;

   private JButton addPresetButton_;
   private JButton removePresetButton_;
   private JButton editPresetButton_;

   private final ConfigGroupPad configPad_;
   private final Studio studio_;

   // On Linux, the dark ("night") skin does not lighten these buttons' fixed
   // black icons, so they need an inverted (light) variant to stay readable.
   // Maps each icon button to its {normal, inverted} icons.
   private final Map<JButton, ImageIcon[]> iconsByButton_ = new HashMap<>();


   ConfigPadButtonPanel(Studio studio, ConfigGroupPad configPad) {
      studio_ = studio;
      configPad_ = configPad;
   }

   /**
    * Initializes the UI.
    */
   public void initialize() {
      createLabel("Group:");
      addGroupButton_ = createButton("", "/org/micromanager/icons/plus.png");
      addGroupButton_.setName("Add group");
      addGroupButton_.setToolTipText("Create new group of properties");
      removeGroupButton_ = createButton("", "/org/micromanager/icons/minus.png");
      removeGroupButton_.setName("Remove group");
      removeGroupButton_.setToolTipText("Delete currently selected group");
      editGroupButton_ = createButton("Edit", "");
      editGroupButton_.setName("Edit group");
      editGroupButton_.setToolTipText("Edit currently selected group");

      createLabel("Preset:");
      addPresetButton_ = createButton("", "/org/micromanager/icons/plus.png");
      addPresetButton_.setName("Add preset");
      addPresetButton_.setToolTipText(
            "Create new preset (set of values for each property in group)");
      removePresetButton_ = createButton("", "/org/micromanager/icons/minus.png");
      removePresetButton_.setName("Remove preset");
      removePresetButton_.setToolTipText("Delete currently selected preset");
      editPresetButton_ = createButton("Edit", "");
      editPresetButton_.setName("Remove preset");
      editPresetButton_.setToolTipText("Edit property values for currently selected preset");

      GridLayout layout = new GridLayout(1, 8, 2, 1);
      setLayout(layout);

      if (JavaUtils.isUnix()) {
         studio_.events().registerForEvents(this);
      }
   }

   /**
    * Keeps the plus/minus icons legible when the user toggles the day/night skin
    * at runtime. Only relevant on Linux; see {@link #createButton(String, String)}.
    *
    * @param event Reports the newly applied skin mode.
    */
   @Subscribe
   public void onApplicationSkinChanged(ApplicationSkinEvent event) {
      boolean night = event.getSkinMode() == ApplicationSkin.SkinMode.NIGHT;
      for (Map.Entry<JButton, ImageIcon[]> entry : iconsByButton_.entrySet()) {
         entry.getKey().setIcon(night ? entry.getValue()[1] : entry.getValue()[0]);
      }
   }

   /**
    * Returns a copy of the given icon with its RGB channels inverted (alpha
    * untouched), used to keep fixed-black icons visible against a dark background.
    *
    * @param icon Icon to invert.
    * @return Inverted copy of the icon.
    */
   private static ImageIcon invertIcon(ImageIcon icon) {
      Image inverted = Toolkit.getDefaultToolkit().createImage(
            new FilteredImageSource(icon.getImage().getSource(), new RGBImageFilter() {
               @Override
               public int filterRGB(int x, int y, int rgb) {
                  return (rgb & 0xFF000000) | (~rgb & 0x00FFFFFF);
               }
            }));
      return new ImageIcon(inverted);
   }

   public void format(JComponent theComp) {
      theComp.setFont(UiScale.font(Font.PLAIN, 10));
      add(theComp);
   }

   /**
    * Creates a label for the button.
    *
    * @param labelText Text to be displayed on the button.
    * @return JLabel to be displayed on the button.
    */
   public JLabel createLabel(String labelText) {
      JLabel theLabel = new JLabel(labelText);
      theLabel.setFont(UiScale.font(Font.BOLD, 10));
      theLabel.setHorizontalAlignment(SwingConstants.RIGHT);
      add(theLabel);
      return theLabel;
   }

   /**
    * Creates one of the buttons.
    *
    * @return Button with some of our styling applied.
    */
   public JButton createButton() {
      JButton theButton = new JButton();
      theButton.setIconTextGap(0);
      theButton.setMargin(new Insets(-50, -50, -50, -50));
      format(theButton);
      theButton.addActionListener(this::handleButtonPress);
      return theButton;
   }

   /**
    * Creates a button, ready to be displayed.
    *
    * @param buttonText Text for th button.
    * @param iconPath   Path to the icon to be displayed on the button.
    * @return Button that is ready to go
    */
   public JButton createButton(String buttonText, String iconPath) {
      JButton theButton = createButton();
      theButton.setText(buttonText);
      if (iconPath.length() > 0) {
         URL resource = getClass().getResource(iconPath);
         if (resource != null) {
            ImageIcon normalIcon = new ImageIcon(resource);
            if (JavaUtils.isUnix()) {
               ImageIcon invertedIcon = invertIcon(normalIcon);
               iconsByButton_.put(theButton, new ImageIcon[] {normalIcon, invertedIcon});
               boolean night = studio_.app().skin().getSkin() == ApplicationSkin.SkinMode.NIGHT;
               theButton.setIcon(night ? invertedIcon : normalIcon);
            } else {
               theButton.setIcon(normalIcon);
            }
         }
      }
      return theButton;
   }


   protected void handleButtonPress(ActionEvent e) {
      if (e.getSource() == addGroupButton_) {
         addGroup();
      }
      if (e.getSource() == removeGroupButton_) {
         removeGroup();
      }
      if (e.getSource() == editGroupButton_) {
         editGroup();
      }
      if (e.getSource() == addPresetButton_) {
         addPreset();
      }
      if (e.getSource() == removePresetButton_) {
         removePreset();
      }
      if (e.getSource() == editPresetButton_) {
         editPreset();
      }
      studio_.app().refreshGUI();
   }

   @SuppressWarnings("ResultOfObjectAllocationIgnored")
   public void addGroup() {
      new GroupEditor("", "", studio_, true);
   }


   /**
    * Removes a group from the configPad (user pressed the minus group button).
    */
   public void removeGroup() {
      String groupName = configPad_.getSelectedGroup();
      if (groupName.length() > 0) {
         int result = JOptionPane.showConfirmDialog(
               this, "Are you sure you want to remove group "
                     + groupName + " and all associated presets?",
               "Remove the " + groupName + " group?",
               JOptionPane.YES_NO_OPTION, JOptionPane.INFORMATION_MESSAGE);
         if (result == JOptionPane.OK_OPTION) {
            try {
               studio_.core().deleteConfigGroup(groupName);
               ((MMStudio) studio_).setConfigChanged(true);
            } catch (Exception e) {
               handleException(e);
            }
         }
      } else {
         JOptionPane.showMessageDialog(this,
               "To remove a group, select it on the Configurations panel first.");
      }
   }

   /**
    * Edit a group (user clicked the edit group button).
    */
   public void editGroup() {
      String groupName = configPad_.getSelectedGroup();
      if (groupName.length() == 0) {
         JOptionPane.showMessageDialog(this,
               "To edit a group, please select it first, then press the edit button.");
      } else {
         new GroupEditor(groupName, configPad_.getPresetForSelectedGroup(), studio_, false);
      }
   }


   /**
    * Add a config to a group (user pressed plus config button).
    */
   public void addPreset() {
      String groupName = configPad_.getSelectedGroup();
      if (groupName.length() == 0) {
         JOptionPane.showMessageDialog(this,
               "To add a preset to a group, please select the group first, "
                     + "then press the edit button.");
      } else {
         new PresetEditor(groupName, "", studio_, true);
      }
   }

   /**
    * Removes a preset from a group (user clicked the minus config button).
    */
   public void removePreset() {
      String groupName = configPad_.getSelectedGroup();
      if (groupName.isEmpty()) {
         JOptionPane.showMessageDialog(this,
               "To remove a preset, please select a group or preset first, "
                     + "then press the - button.");
         return;
      }
      String presetName = configPad_.getPresetForSelectedGroup();
      if (presetName == null || presetName.isEmpty()) {
         presetName = choosePreset(groupName, "for removal");
      }
      int result;
      if (studio_.core().getAvailableConfigs(groupName).size() == 1) {
         result = JOptionPane.showConfirmDialog(this, "\""
                     + presetName + "\" is the last preset for the \""
                     + groupName
                     + "\" group.\nDelete both preset and group?",
               "Remove last preset in group",
               JOptionPane.YES_NO_OPTION, JOptionPane.INFORMATION_MESSAGE);
         if (result == JOptionPane.OK_OPTION) {
            try {
               studio_.core().deleteConfig(groupName, presetName);
               studio_.core().deleteConfigGroup(groupName);
            } catch (Exception e) {
               handleException(e);
            }
         }
      } else {
         result = JOptionPane.showConfirmDialog(this,
               "Are you sure you want to remove preset "
                     + presetName
                     + " from the "
                     + groupName
                     + " group?",
               "Remove preset",
               JOptionPane.YES_NO_OPTION, JOptionPane.INFORMATION_MESSAGE);
         if (result == JOptionPane.OK_OPTION) {
            try {
               studio_.core().deleteConfig(groupName, presetName);
            } catch (Exception e) {
               handleException(e);
            }
         }

      }
   }

   /**
    * Shows select preset OptionPane.
    *
    * @param groupName Group Name from which to select a preset.
    * @param msg       Message to be added.
    * @return Preset selected.
    */
   public String choosePreset(String groupName, String msg) {
      final String[] presets = studio_.core().getAvailableConfigs(groupName).toArray();
      return (String) JOptionPane.showInputDialog(
            null,
            "Please choose a preset from the "
                  + groupName
                  + " group "
                  + msg,
            "Preset not selected.",
            JOptionPane.PLAIN_MESSAGE,
            null,
            presets,
            presets[0]);
   }

   /**
    * Edit a preset.
    */
   public void editPreset() {
      final String presetName = configPad_.getPresetForSelectedGroup();
      final String groupName = configPad_.getSelectedGroup();
      if (groupName.length() == 0) {
         JOptionPane.showMessageDialog(this,
               "To edit a preset, please select the preset first, then press the edit button.");
      } else if (presetName == null || presetName.length() == 0) {
         final String newPresetName = choosePreset(groupName, "for editing");
         if (newPresetName != null) {
            try {
               studio_.core().setConfig(groupName, newPresetName);
            } catch (Exception ex) {
               ReportingUtils.logError(ex);
            }
            new PresetEditor(groupName, newPresetName, studio_, false);

         }
      } else {
         new PresetEditor(groupName, presetName, studio_, false);
      }
   }


   public void handleException(Exception e) {
      ReportingUtils.logError(e);
   }

}
