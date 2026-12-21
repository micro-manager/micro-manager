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

import com.bulenkov.iconloader.IconLoader;
import com.google.common.eventbus.Subscribe;
import com.google.common.html.HtmlEscapers;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Insets;
import java.awt.KeyboardFocusManager;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.dnd.DropTarget;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.swing.AbstractButton;
import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JTextField;
import javax.swing.JToggleButton;
import javax.swing.SwingUtilities;
import javax.swing.border.MatteBorder;
import mmcorej.CMMCore;
import mmcorej.MMCoreJ;
import mmcorej.StrVector;
import net.miginfocom.swing.MigLayout;
import org.micromanager.acquisition.internal.AcquisitionSelector;
import org.micromanager.alerts.internal.AlertClearedEvent;
import org.micromanager.alerts.internal.AlertUpdatedEvent;
import org.micromanager.alerts.internal.DefaultAlert;
import org.micromanager.alerts.internal.DefaultAlertManager;
import org.micromanager.alerts.internal.NoAlertsAvailableEvent;
import org.micromanager.events.ChannelExposureEvent;
import org.micromanager.events.ChannelGroupChangedEvent;
import org.micromanager.events.ConfigGroupChangedEvent;
import org.micromanager.events.GUIRefreshEvent;
import org.micromanager.events.StartupCompleteEvent;
import org.micromanager.events.internal.MouseMovesStageStateChangeEvent;
import org.micromanager.events.internal.ShutterDevicesEvent;
import org.micromanager.internal.dialogs.OptionsDlg;
import org.micromanager.internal.dialogs.SpecifyCropDialog;
import org.micromanager.internal.dialogs.StageControlFrame;
import org.micromanager.internal.utils.DragDropUtil;
import org.micromanager.internal.utils.GUIUtils;
import org.micromanager.internal.utils.MMKeyDispatcher;
import org.micromanager.internal.utils.NumberUtils;
import org.micromanager.internal.utils.ReportingUtils;
import org.micromanager.internal.utils.UiScale;
import org.micromanager.internal.utils.WindowPositioning;
import org.micromanager.quickaccess.internal.QuickAccessFactory;
import org.micromanager.quickaccess.internal.controls.ShutterControl;

/**
 * GUI code for the primary window of the program. And nothing else.
 */
public final class MainFrame extends JFrame {

   private static final String MICRO_MANAGER_TITLE = "Micro-Manager";
   private static final String MAIN_EXPOSURE = "exposure";

   // Size constraint for normal buttons.
   private static final String BIGBUTTON_SIZE = "w 110!, h 22!";
   // Size constraint for small buttons.
   private static final String SMALLBUTTON_SIZE = "w 30!, h 20!";

   // GUI components
   private JLabel configFile_;
   private JLabel profileName_;
   private JComboBox<String> comboBinning_;
   private JComboBox<String> shutterComboBox_;
   private JTextField textFieldExp_;
   private JComboBox<String> chanGroupSelect_;
   // Toggles activity of chanGroupSelect_ on or off.
   private boolean shouldChangeChannelGroup_;
   private JLabel labelImageDimensions_;
   private JButton toggleShutterButton_;
   private JToggleButton handMovesButton_;
   private JButton autofocusNowButton_;
   private JButton autofocusLockButton_;
   private JButton autofocusConfigureButton_;
   private JButton saveConfigButton_;
   private JLabel alertLabel_;
   private JButton alertButton_;
   private DefaultAlert displayedAlert_;

   private ConfigGroupPad configPad_;

   private final Font defaultFont_ = UiScale.font(Font.PLAIN, 10);

   private final CMMCore core_;
   private final MMStudio mmStudio_;
   private boolean exitOnClose_;

   private ConfigPadButtonPanel configPadButtonPanel_;

   private AbstractButton setRoiButton_;
   private AbstractButton clearRoiButton_;
   private AbstractButton centerQuadButton_;

   /**
    * Main Frame constructor.
    *
    * @param mmStudio implementation of Studio object.
    * @param core     Hardware interface.
    */
   @SuppressWarnings("LeakingThisInConstructor")
   public MainFrame(MMStudio mmStudio, CMMCore core) {
      super("main micro manager frame");
      org.micromanager.internal.diagnostics.ThreadExceptionLogger.setUp();

      mmStudio_ = mmStudio;
      core_ = core;

      super.setTitle(String.format("%s %s", MICRO_MANAGER_TITLE,
            MMVersion.VERSION_STRING));

      JPanel contents = new JPanel();
      // Minimize insets.
      contents.setLayout(new MigLayout("insets 1, gap 0, fill"));
      super.setContentPane(contents);

      contents.add(createComponents(), "grow");

      super.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
      setupWindowHandlers();

      // Add our own keyboard manager that handles Micro-Manager shortcuts
      MMKeyDispatcher mmKD = new MMKeyDispatcher(mmStudio_);
      KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(mmKD);
      DropTarget dropTarget = new DropTarget(this, new DragDropUtil(mmStudio_));

      setExitStrategy(OptionsDlg.getShouldCloseOnExit(mmStudio_));

      super.setJMenuBar(mmStudio.uiManager().menubar());

      setConfigText("");
      // Set minimum size so we can't resize smaller and hide some of our
      // contents. Our insets are only available after the first call to
      // pack().
      super.pack();
      super.setIconImage(Toolkit.getDefaultToolkit().getImage(
            getClass().getResource("/org/micromanager/icons/microscope.gif")));
      super.setMinimumSize(super.getSize());
      super.setBounds(100, 100, UiScale.scale(644), UiScale.scale(220));
      WindowPositioning.setUpBoundsMemory(this, this.getClass(), null);
      mmStudio_.events().registerForEvents(this);
   }

   private void setupWindowHandlers() {
      addWindowListener(new WindowAdapter() {
         // Shut down when this window is closed.
         @Override
         public void windowClosing(WindowEvent event) {
            if (mmStudio_.closeSequence(false)) {
               if (exitOnClose_) {
                  System.exit(0);
               } else {
                  dispose();
               }
            }
         }
      });
   }

   public void initializeConfigPad() {
      configPad_.initialize();
      configPadButtonPanel_.initialize();
   }

   private JButton createButton(String text, String iconPath,
                                String help, final Runnable action) {
      Icon icon = null;
      if (iconPath != null) {
         icon = IconLoader.getIcon("/org/micromanager/icons/" + iconPath);
      }
      JButton button = new JButton(text, icon);
      button.setMargin(new Insets(0, 0, 0, 0));
      button.setToolTipText(help);
      button.setFont(defaultFont_);
      button.addActionListener((ActionEvent e) -> action.run());
      return button;
   }

   private static JLabel createLabel(String text, boolean big) {
      final JLabel label = new JLabel();
      label.setFont(UiScale.font(
            big ? Font.BOLD : Font.PLAIN,
            big ? 11 : 10));
      label.setText(text);
      return label;
   }

   private JPanel createImagingSettingsWidgets() {
      JPanel subPanel = new JPanel(
            new MigLayout("flowx, fillx, insets 1, gap 0"));
      // HACK: This minor extra vertical gap aligns this text with the
      // Configuration Settings header over the config pad.
      subPanel.add(createLabel("Imaging settings", true), "gaptop 2, wrap");

      // Exposure time.
      subPanel.add(createLabel("Exposure [ms]", false), "split 2");

      textFieldExp_ = new JTextField(8);
      textFieldExp_.addFocusListener(new FocusAdapter() {
         @Override
         public void focusLost(FocusEvent fe) {
            mmStudio_.app().setExposure(getDisplayedExposureTime());
         }
      });
      textFieldExp_.setFont(defaultFont_);
      textFieldExp_.addActionListener((ActionEvent e) ->
            mmStudio_.app().setExposure(getDisplayedExposureTime()));
      subPanel.add(textFieldExp_, "gapleft push, wrap");

      // Channel group.
      subPanel.add(createLabel("Changroup", false), "split 2");

      // HACK: limit the width of this combo box, ignoring the width of the
      // entries inside of it.
      chanGroupSelect_ = new JComboBox<String>() {
         @Override
         public Dimension getMinimumSize() {
            return new Dimension(110, super.getSize().height);
         }
      };
      chanGroupSelect_.setFont(defaultFont_);
      chanGroupSelect_.addActionListener((ActionEvent e) -> {
         if (!shouldChangeChannelGroup_) {
            // We're modifying this combobox, so we don't want it making
            // changes.
            return;
         }
         String newGroup = (String) chanGroupSelect_.getSelectedItem();
         mmStudio_.getAcquisitionEngine().setChannelGroup(newGroup);
      });
      subPanel.add(chanGroupSelect_, "gapleft push, wrap");

      // Binning.
      subPanel.add(createLabel("Binning", false), "split 2");

      comboBinning_ = new JComboBox<>();
      comboBinning_.setName("Binning");
      comboBinning_.setFont(defaultFont_);
      comboBinning_.setMaximumRowCount(4);
      comboBinning_.addActionListener((ActionEvent e) ->
            mmStudio_.changeBinning(getBinMode()));
      subPanel.add(comboBinning_, "gapleft push, width 60::, wrap");

      // Shutter device.
      JPanel shutterPanel = new JPanel(
            new MigLayout("fillx, flowx, insets 0, gap 0"));
      shutterPanel.setBorder(BorderFactory.createLoweredBevelBorder());
      shutterPanel.add(createLabel("Shutter", false), "split 2");

      shutterComboBox_ = new JComboBox<>();
      shutterComboBox_.setName("Shutter");
      shutterComboBox_.setFont(defaultFont_);
      shutterComboBox_.addActionListener((ActionEvent arg0) -> {
         try {
            if (shutterComboBox_.getSelectedItem() != null) {
               core_.setShutterDevice((String) shutterComboBox_.getSelectedItem());
            }
         } catch (Exception e) {
            ReportingUtils.showError(e);
         }
      });
      shutterPanel.add(shutterComboBox_, "gapleft push, width 60::, wrap");

      // Auto/manual shutter control.
      JCheckBox autoShutterCheckBox = ShutterControl.makeAutoShutterCheckBox(mmStudio_);
      shutterPanel.add(autoShutterCheckBox, "w 72!, h 20!, split 3");

      JLabel shutterIcon = ShutterControl.makeShutterIcon(mmStudio_);
      shutterPanel.add(shutterIcon, "growx, alignx center");

      toggleShutterButton_ = ShutterControl.makeShutterButton(mmStudio_);
      shutterPanel.add(toggleShutterButton_, "growx, h 20!, wrap");
      subPanel.add(shutterPanel);
      return subPanel;
   }

   private JPanel createConfigurationControls() {
      JPanel subPanel = new JPanel(
            new MigLayout("fill, flowy, insets 1, gap 0"));
      subPanel.add(createLabel("Configuration settings", true),
            "flowx, growx, pushy 0, split 2");

      saveConfigButton_ = createButton("Save", null,
            "Save current presets to the configuration file", () ->
                  mmStudio_.uiManager().promptToSaveConfigPresets());
      subPanel.add(saveConfigButton_,
            "pushy 0, gapleft push, alignx right, w 88!, h 20!");

      configPad_ = new ConfigGroupPad(mmStudio_);
      configPadButtonPanel_ = new ConfigPadButtonPanel(mmStudio_, configPad_);
      configPad_.setFont(defaultFont_);

      // Allowing the config pad to grow horizontally and vertically requires
      // us to override its preferred size.
      subPanel.add(configPad_,
            "grow, pushy 100, alignx center, w min::9999, h min::9999, span");
      subPanel.add(configPadButtonPanel_,
            "growx, pushy 0, alignx left, w 320!, h 20!, span");
      return subPanel;
   }

   /**
    * Generate the "Snap", "Live", "Snap to album", "MDA", and "Refresh"
    * buttons.
    */
   private JPanel createCommonActionButtons() {
      JPanel subPanel = new JPanel(
            new MigLayout("flowy, insets 1, gap 1"));
      JButton snapButton =
            (JButton) QuickAccessFactory.makeGUI(
                  mmStudio_.plugins().getQuickAccessPlugins().get(
                        "org.micromanager.quickaccess.internal.controls.SnapButton"));
      snapButton.setFont(defaultFont_);
      subPanel.add(snapButton, BIGBUTTON_SIZE);

      JButton liveButton =
            (JButton) QuickAccessFactory.makeGUI(
                  mmStudio_.plugins().getQuickAccessPlugins().get(
                        "org.micromanager.quickaccess.internal.controls.LiveButton"));
      liveButton.setFont(defaultFont_);
      subPanel.add(liveButton, BIGBUTTON_SIZE);

      JButton albumButton = createButton("Album", "camera_plus_arrow.png",
            "Acquire single frame and add to an album", () -> {
               try {
                  mmStudio_.album().addImages(mmStudio_.live().snap(false));
               } catch (IOException ioEx) {
                  mmStudio_.logs().showError(ioEx);
               }
            });
      subPanel.add(albumButton, BIGBUTTON_SIZE);

      subPanel.add(AcquisitionSelector.makeSelector(mmStudio_), BIGBUTTON_SIZE);

      JButton refreshButton = createButton("Refresh", "arrow_refresh.png",
            "Refresh all GUI controls directly from the hardware", () -> {
               mmStudio_.live().setSuspended(true);
               // Let updateGUI refresh the core cache
               mmStudio_.uiManager().updateGUI(true, false);
               mmStudio_.live().setSuspended(false);
            });
      subPanel.add(refreshButton, BIGBUTTON_SIZE);

      JButton closeAllButton = (JButton) QuickAccessFactory.makeGUI(
            mmStudio_.plugins().getQuickAccessPlugins().get(
                  "org.micromanager.quickaccess.internal.controls.CloseAllButton"));
      closeAllButton.setFont(defaultFont_);
      // HACK: Windows will helpfully replace "All" with "..." unless we do
      // this.
      closeAllButton.setMargin(new Insets(0, 0, 0, 0));
      subPanel.add(closeAllButton, BIGBUTTON_SIZE);
      return subPanel;
   }

   private JPanel createAlertPanel() {
      JPanel result = new JPanel(new MigLayout("flowx, insets 2, gap 0"));
      // This icon adapted from the public domain icon at
      // https://commons.wikimedia.org/wiki/File:Echo_bell.svg
      alertButton_ = createButton(null, "bell.png",
            "You have messages requesting your attention. Click to show the Messages window.",
            () -> {
               ((DefaultAlertManager) mmStudio_.alerts()).alertsWindow().showWithoutFocus();
            });
      alertButton_.setVisible(false);
      result.add(alertButton_, "width 30!, height 20!, hidemode 2");
      alertLabel_ = new JLabel("");
      alertLabel_.setFont(defaultFont_);
      result.add(alertLabel_, "width 260!, hidemode 2");
      return result;
   }

   /**
    * Signals that an event has been updated.
    *
    * @param event information about the updated event.
    */
   @Subscribe
   public void onAlertUpdated(AlertUpdatedEvent event) {
      if (!SwingUtilities.isEventDispatchThread()) {
         SwingUtilities.invokeLater(() -> {
            onAlertUpdated(event);
         });
         return;
      }

      displayedAlert_ = event.getAlert();
      String title = displayedAlert_.getTitle();
      String text = displayedAlert_.getText();
      String newText = "";
      if (title != null) {
         newText += title + ((text != null) ? ": " : "");
      }
      if (text != null) {
         newText += text;
      }
      alertLabel_.setText(newText);
      alertButton_.setVisible(true);
      alertLabel_.setVisible(true);
      alertLabel_.invalidate();
   }

   /**
    * Signals that an Alert has been cleared.
    *
    * @param event Info aout the cleared event.
    */
   @Subscribe
   public void onAlertCleared(AlertClearedEvent event) {
      if (event.getAlert() == displayedAlert_) {
         // Hide the alert text, but leave the icon visible since other alerts
         // may still be around.
         alertLabel_.setVisible(false);
      }
   }

   @Subscribe
   public void onNoAlertsAvailable(NoAlertsAvailableEvent event) {
      alertButton_.setVisible(false);
      alertLabel_.setVisible(false);
   }

   private JPanel createComponents() {
      JPanel overPanel = new JPanel(new MigLayout("fill, flowx, insets 1, gap 0"));
      overPanel.add(createConfigProfileLine(), "growx, spanx, wrap");
      JPanel subPanel = new JPanel(new MigLayout("flowx, insets 1, gap 0"));
      subPanel.add(createCommonActionButtons(), "growy, aligny top");
      subPanel.add(createImagingSettingsWidgets(), "gapleft 10, growx, wrap");
      subPanel.add(createUtilityButtons(), "span, wrap");
      subPanel.add(createAlertPanel(), "span, wrap");
      overPanel.add(subPanel, "gapbottom push, grow 0, pushx 0");
      overPanel.add(createConfigurationControls(), "grow, wrap, , pushy 100, pushx 100");
      // Must not be a completely empty label or else our size calculations
      // fail when setting the minimum size of the frame.
      labelImageDimensions_ = createLabel(" ", false);
      labelImageDimensions_.setBorder(new MatteBorder(1, 0, 0, 0,
            new Color(200, 200, 200)));
      overPanel.add(labelImageDimensions_, "growx, pushy 0, span, gap 2 0 2 0");
      return overPanel;
   }

   private JPanel createConfigProfileLine() {
      JPanel subPanel = new JPanel(
            new MigLayout("flowx, insets 0 1 0 1, gap 0, fill"));
      subPanel.setBorder(new MatteBorder(0, 0, 1, 0,
            new Color(200, 200, 200)));
      profileName_ = new JLabel();
      profileName_.setFont(defaultFont_);
      profileName_.setText("Profile: " + mmStudio_.profile().getProfileName());
      subPanel.add(profileName_, "alignx left");
      configFile_ = new JLabel();
      configFile_.setFont(defaultFont_);
      subPanel.add(configFile_, "alignx right, gapleft push, wrap");
      return subPanel;
   }

   public void setUserName(String name) {
      profileName_.setText("Profile: " + name);
   }

   private JPanel createUtilityButtons() {
      final JPanel subPanel = new JPanel(new MigLayout("flowx, insets 1, gap 0"));
      // ROI
      final JPanel roiPanel = new JPanel(new MigLayout("flowx, insets 1, gap 0"));
      roiPanel.add(createLabel("ROI", true),
            "span 2, alignx center, growx, wrap");
      setRoiButton_ = createButton(null, "shape_handles.png",
            "Set Region Of Interest to selected rectangle", () -> {
               mmStudio_.roiManager().setROI();
            });
      roiPanel.add(setRoiButton_, SMALLBUTTON_SIZE);
      centerQuadButton_ = createButton(null, "center_quad.png",
            "Halve the width and height of the current Region of Interest "
                  + "(right-click to crop to a region of the camera chip)", () -> {
                     mmStudio_.roiManager().setCenterQuad();
                  });
      centerQuadButton_.addMouseListener(new MouseAdapter() {
         // The popup trigger arrives on press under Windows but on release
         // elsewhere, so check for it in both.
         @Override
         public void mousePressed(MouseEvent e) {
            maybeShowCropMenu(e);
         }

         @Override
         public void mouseReleased(MouseEvent e) {
            maybeShowCropMenu(e);
         }
      });
      roiPanel.add(centerQuadButton_, SMALLBUTTON_SIZE);

      clearRoiButton_ = createButton(null, "arrow_out.png",
            "Reset Region of Interest to full frame", () -> {
               mmStudio_.roiManager().clearROI();
            });
      roiPanel.add(clearRoiButton_, SMALLBUTTON_SIZE);

      subPanel.add(roiPanel);

      // Stage control
      JPanel stagePanel = new JPanel(new MigLayout("flowx, insets 1, gap 0"));
      stagePanel.add(createLabel("Stage", true),
            "span 3, alignx center, growx, wrap");
      // This icon is the public-domain icon at
      // https://openclipart.org/detail/198011/mono-move
      AbstractButton moveButton = createButton(null, "move.png",
            "Control the current stage with a virtual joystick", () -> {
               StageControlFrame.showStageControl(mmStudio_);
            });
      stagePanel.add(moveButton, SMALLBUTTON_SIZE);

      // This icon is based on the public-domain icons at
      // https://openclipart.org/detail/170328/eco-green-hand-icon
      // and
      // https://openclipart.org/detail/198011/mono-move
      handMovesButton_ = new JToggleButton(
            IconLoader.getIcon("/org/micromanager/icons/move_hand.png"));
      handMovesButton_.setToolTipText(
            "When set, you can double-click on the Snap/Live view to move the stage. "
                  + "Requires pixel sizes to be set (see Pixel Calibration), "
                  + "and that you use the hand tool.");
      handMovesButton_.addActionListener((ActionEvent e) -> {
         boolean isSelected = handMovesButton_.isSelected();
         mmStudio_.updateCenterAndDragListener(isSelected);
      });
      setHandMovesButton(mmStudio_.uiManager().menubar().getToolsMenu().getMouseMovesStage());
      stagePanel.add(handMovesButton_, SMALLBUTTON_SIZE);

      AbstractButton listButton = createButton(null, "application_view_list.png",
            "Show the Stage Position List dialog", () -> {
               mmStudio_.app().showPositionList();
            });
      stagePanel.add(listButton, SMALLBUTTON_SIZE);

      subPanel.add(stagePanel, "gapleft 16");

      // Autofocus
      JPanel autoPanel = new JPanel(new MigLayout("flowx, insets 1, gap 0"));
      autoPanel.add(createLabel("Autofocus", true),
            "span 2, alignx center, growx, wrap");
      // Icon based on the public-domain icon at
      // http://www.clker.com/clipart-267005.html
      autofocusNowButton_ = createButton(null, "binoculars.png",
            "Autofocus now", () -> {
               mmStudio_.autofocusNow();
            });
      autoPanel.add(autofocusNowButton_, SMALLBUTTON_SIZE);

      final Icon lockIcon = IconLoader.getIcon(
            "/org/micromanager/icons/lock_locked.png");
      final Icon unlockedIcon = IconLoader.getIcon(
            "/org/micromanager/icons/lock_open.png");
      autofocusLockButton_ = createButton(null,
            "lock_open.png", "Lock autofocus", () -> {
               boolean enabled = mmStudio_.isAutofocusEnabled();
               mmStudio_.setAutofocusEnabled(!enabled);
               final Icon tmpIcon = !enabled ? lockIcon : unlockedIcon;
                  SwingUtilities.invokeLater(()
                           -> autofocusLockButton_.setIcon(tmpIcon));
            });
      autoPanel.add(autofocusLockButton_, SMALLBUTTON_SIZE);

      // Icon based on the public-domain icon at
      // http://publicdomainvectors.org/en/free-clipart/Adjustable-wrench-icon-vector-image/23097.html
      autofocusConfigureButton_ = createButton(null,
            "wrench.png", "Set autofocus options", () -> {
               mmStudio_.app().showAutofocusDialog();
            });
      autoPanel.add(autofocusConfigureButton_, SMALLBUTTON_SIZE);

      subPanel.add(autoPanel, "gapleft 16");
      return subPanel;
   }

   /**
    * Shows the crop menu when the given event is the platform's popup trigger.
    *
    * <p>The menu is rebuilt on every showing so that edits to the crop presets file take
    * effect without restarting Micro-Manager.
    *
    * @param event the mouse event received by the crop button
    */
   private void maybeShowCropMenu(MouseEvent event) {
      if (!event.isPopupTrigger()) {
         return;
      }

      // Every item in this menu sets an absolute region on the camera chip.  The
      // center-quad crop is deliberately absent: it shrinks whatever ROI is currently
      // in force rather than addressing the chip, and mixing the two meanings in one
      // menu is confusing.  It remains on a plain click of the button.
      JPopupMenu menu = new JPopupMenu();

      List<CropPreset> presets = CropPreset.loadPresets();
      if (!presets.isEmpty()) {
         for (final CropPreset preset : presets) {
            final Rectangle rect = preset.toRectangle();
            JMenuItem item = new JMenuItem(preset.getName());
            item.setToolTipText("x: " + rect.x + ", y: " + rect.y
                  + ", width: " + rect.width + ", height: " + rect.height);
            item.addActionListener(e -> mmStudio_.roiManager().setAbsoluteROI(rect));
            menu.add(item);
         }
         menu.addSeparator();
      }

      JMenuItem specifyItem = new JMenuItem("Specify...");
      specifyItem.setToolTipText(
            "Type an exact Region of Interest, in camera chip coordinates");
      specifyItem.addActionListener(e ->
            new SpecifyCropDialog(mmStudio_, MainFrame.this).setVisible(true));
      menu.add(specifyItem);

      JMenuItem aboutPresetsItem = new JMenuItem("About Crop Presets...");
      aboutPresetsItem.setToolTipText(
            "Explain the crop presets file and where it lives");
      aboutPresetsItem.addActionListener(e -> showCropPresetsHelp());
      menu.add(aboutPresetsItem);

      menu.show(event.getComponent(), event.getX(), event.getY());
   }

   /**
    * Explains the crop presets file format, and offers to create a commented starter
    * file when the user does not have one yet.
    */
   private void showCropPresetsHelp() {
      File presetsFile = CropPreset.getPresetsFile();
      if (presetsFile == null) {
         mmStudio_.logs().showError(
               "Unable to determine the Micro-Manager application directory, "
                     + "so crop presets cannot be used.");
         return;
      }
      final boolean exists = presetsFile.isFile();
      // The path is the only part of this message that is not a literal, and it can
      // easily contain an ampersand, which would otherwise break the rendering.
      String escapedPath = HtmlEscapers.htmlEscaper().escape(presetsFile.getPath());

      String message = "<html><body width='460'>"
            + "<p>Crop presets are named regions of interest that you can apply from "
            + "this menu. They are read from a plain text file in the Micro-Manager "
            + "application directory:</p>"
            + "<p><tt>" + escapedPath + "</tt><br>"
            + "<i>(" + (exists ? "this file exists" : "you do not have this file yet")
            + ")</i></p>"
            + "<p>Each line describes one preset:</p>"
            + "<p><tt>&nbsp;&nbsp;name, x, y, width, height</tt></p>"
            + "<p><tt>x</tt> and <tt>y</tt> give the top left corner and may not be "
            + "negative; <tt>width</tt> and <tt>height</tt> must be positive. All four "
            + "are whole numbers of pixels measured on the <b>full sensor</b>, not on "
            + "the current ROI, so a preset always selects the same area no matter what "
            + "ROI is in force. This differs from a plain click of the crop button, "
            + "which halves whatever ROI is currently set.</p>"
            + "<p>For example:</p>"
            + "<p><tt>&nbsp;&nbsp;Center half, 128, 128, 256, 256</tt><br>"
            + "<tt>&nbsp;&nbsp;Line scan, 0, 240, 512, 32</tt></p>"
            + "<p>Blank lines and lines starting with <tt>#</tt> are ignored. A line "
            + "that cannot be read is skipped and noted in the CoreLog; the rest of the "
            + "file is still used. Preset names cannot contain a comma.</p>"
            + "<p>A preset that runs off the edge of the chip is trimmed to fit; one "
            + "that misses the chip entirely is not applied. Either way a message "
            + "appears in the Messages window.</p>"
            + "<p>The file is re-read every time this menu opens, so you do not need to "
            + "restart Micro-Manager after editing it.</p>"
            + "</body></html>";

      if (exists) {
         JOptionPane.showMessageDialog(this, new JLabel(message),
               "About Crop Presets", JOptionPane.INFORMATION_MESSAGE);
         return;
      }

      String[] options = new String[] {"Create Example File", "Close"};
      int answer = JOptionPane.showOptionDialog(this, new JLabel(message),
            "About Crop Presets", JOptionPane.DEFAULT_OPTION,
            JOptionPane.INFORMATION_MESSAGE, null, options, options[0]);
      if (answer != 0) {
         return;
      }
      try {
         File created = CropPreset.createTemplateFile();
         JOptionPane.showMessageDialog(this,
               "Created " + created.getPath() + "\n\n"
                     + "It contains commented-out examples. Edit it in a text editor, "
                     + "then re-open this menu.",
               "Crop Presets", JOptionPane.INFORMATION_MESSAGE);
      } catch (IOException ex) {
         // The application directory is often not writable, e.g. under Program Files.
         mmStudio_.logs().showError(ex, "Unable to create " + presetsFile.getPath()
               + ".\nYou may need to create this file by hand, or run Micro-Manager "
               + "from a directory you can write to.");
      }
   }

   /**
    * Displays the name of the config file in top of the main window.
    *
    * @param inputConfigFileName Name of the config file.
    */
   public void setConfigText(String inputConfigFileName) {
      // Recognize and specially treat empty config files.
      String configFile = inputConfigFileName;
      if (configFile == null || configFile.equals("")) {
         configFile = "(none)";
      }
      configFile_.setText("Config File: " + configFile);
   }

   /**
    * Bit superfluous.  Sets the exit strategy.
    *
    * @param exitOnClose whether to quit the app when closing the window.
    *                    When running as a Fiji plugin it is strange to exit the app,
    *                    whereas Micro-Manager users are used to it.
    */
   public final void setExitStrategy(boolean exitOnClose) {
      exitOnClose_ = exitOnClose;
   }

   protected void setConfigSaveButtonStatus(boolean changed) {
      saveConfigButton_.setEnabled(changed);
   }

   /**
    * Updates Status line in main window.
    *
    * @param text text to be shown
    */
   public void updateInfoDisplay(String text) {
      labelImageDimensions_.setText(text);
   }

   /**
    * Toggles the state of the shutter. Delete?
    */
   public void toggleShutter() {
      try {
         if (!toggleShutterButton_.isEnabled()) {
            return;
         }
         toggleShutterButton_.requestFocusInWindow();
         mmStudio_.shutter().setShutter(!mmStudio_.shutter().getShutter());
      } catch (Exception e1) {
         ReportingUtils.showError(e1);
      }
   }

   @Subscribe
   public void onShutterDevices(ShutterDevicesEvent event) {
      refreshShutterGUI();
   }

   private void refreshShutterGUI() {
      List<String> devices = mmStudio_.shutter().getShutterDevices();
      if (devices == null) {
         // No shutter devices available yet.
         return;
      }
      String[] items = new ArrayList<>(devices).toArray(new String[] {});
      GUIUtils.replaceComboContents(shutterComboBox_, items);
      String activeShutter = null;
      try {
         activeShutter = mmStudio_.shutter().getCurrentShutter();
      } catch (Exception e) {
         ReportingUtils.logError(e, "Error getting shutter device");
      }
      if (activeShutter != null) {
         shutterComboBox_.setSelectedItem(activeShutter);
      } else {
         shutterComboBox_.setSelectedItem("");
      }
   }

   public void updateAutofocusButtons(boolean isEnabled) {
      autofocusNowButton_.setEnabled(isEnabled);
      autofocusLockButton_.setEnabled(isEnabled);
   }

   public void onAFLockStatusChanged(boolean isLocked) {
      String iconName = isLocked ? "lock_super.png" : "lock_open.png";
      String tooltip = isLocked ? "Unlock autofocus" : "Lock autofocus";
      SwingUtilities.invokeLater(() -> {
         autofocusLockButton_.setIcon(IconLoader.getIcon("/org/micromanager/icons/" + iconName));
         autofocusLockButton_.setToolTipText(tooltip);
      });
   }

   @Subscribe
   public void onConfigGroupChanged(ConfigGroupChangedEvent event) {
      configPad_.refreshGroup(event.getGroupName(), event.getNewConfig());
   }

   @Subscribe
   public void onGUIRefresh(GUIRefreshEvent event) {
      refreshChannelGroup();
      refreshShutterGUI();
   }

   @Subscribe
   public void onStartupComplete(StartupCompleteEvent event) {
      refreshChannelGroup();
   }

   @Subscribe
   public void onChannelGroupChangedEvent(ChannelGroupChangedEvent event) {
      refreshChannelGroup();
   }

   /**
    * Recreate the contents and current selection of the chanGroupSelect_
    * combobox. We have to temporarily disable its action listener so it
    * doesn't try to change the current channel group while we do this.
    */
   private void refreshChannelGroup() {
      shouldChangeChannelGroup_ = false;
      chanGroupSelect_.removeAllItems();
      for (String group : mmStudio_.getAcquisitionEngine().getAvailableGroups()) {
         chanGroupSelect_.addItem(group);
      }
      chanGroupSelect_.setSelectedItem(core_.getChannelGroup());
      shouldChangeChannelGroup_ = true;
   }

   @Subscribe
   public void onMouseMovesStage(MouseMovesStageStateChangeEvent event) {
      setHandMovesButton(event.isEnabled());
   }

   private void setHandMovesButton(boolean state) {
      String icon = state ? "move_hand_on.png" : "move_hand.png";
      handMovesButton_.setIcon(IconLoader.getIcon(
            "/org/micromanager/icons/" + icon));
      handMovesButton_.setSelected(state);
   }

   /**
    * Event signalling that the camera exposure time associated with a
    * configgroup-configpreset has been changed.
    *
    * @param event info about the event.
    */
   @Subscribe
   public void onChannelExposure(ChannelExposureEvent event) {
      if (event.isMainExposureTime()) {
         setDisplayedExposureTime(event.getNewExposureTime());
      }
   }

   private List<String> sortBinningItems(final List<String> items) {
      ArrayList<Integer> binSizes = new ArrayList<>();

      // Check if all items are valid integers
      for (String s : items) {
         int i;
         try {
            i = Integer.parseInt(s);
         } catch (NumberFormatException e) {
            // Not a number; give up sorting and return original list
            return items;
         }
         binSizes.add(i);
      }

      Collections.sort(binSizes);
      ArrayList<String> ret = new ArrayList<>();
      for (Integer i : binSizes) {
         ret.add(i.toString());
      }
      return ret;
   }

   /**
    * Dropdown for camera binning.
    *
    * @param cameraLabel name of the camera.
    */
   public void configureBinningComboForCamera(String cameraLabel) {
      ActionListener[] listeners;

      try {
         StrVector binSizes = core_.getAllowedPropertyValues(
               cameraLabel, MMCoreJ.getG_Keyword_Binning());
         final List<String> items = sortBinningItems(Arrays.asList(binSizes.toArray()));

         listeners = comboBinning_.getActionListeners();
         for (ActionListener listener : listeners) {
            comboBinning_.removeActionListener(listener);
         }

         if (comboBinning_.getItemCount() > 0) {
            comboBinning_.removeAllItems();
         }

         for (String item : items) {
            comboBinning_.addItem(item);
         }

         comboBinning_.setMaximumRowCount(items.size());
         comboBinning_.setEditable(items.isEmpty());

         for (ActionListener listener : listeners) {
            comboBinning_.addActionListener(listener);
         }
      } catch (Exception e) {
         // getAllowedPropertyValues probably failed.
         ReportingUtils.showError(e);
      }
   }

   public void setBinSize(String binSize) {
      GUIUtils.setComboSelection(comboBinning_, binSize);
   }

   /**
    * Return the current selection from the comboBinning_ menu, or null.
    *
    * @return bin setting in UI as a String
    */
   public String getBinMode() {
      Object item = comboBinning_.getSelectedItem();
      if (item != null) {
         return item.toString();
      }
      return null;
   }

   public ConfigGroupPad getConfigPad() {
      return configPad_;
   }

   /**
    * Save our settings to the user profile.
    */
   public void savePrefs() {
      mmStudio_.profile().getSettings(MainFrame.class).putString(
            MAIN_EXPOSURE, textFieldExp_.getText());
   }

   public void setDisplayedExposureTime(double exposure) {
      textFieldExp_.setText(NumberUtils.doubleToDisplayString(exposure));
   }

   /**
    * Returns the exposure time currently displayed in the main frame.
    *
    * @return Exposure time in ms as displayed in the UI.
    */
   public double getDisplayedExposureTime() {
      try {
         return NumberUtils.displayStringToDouble(textFieldExp_.getText());
      } catch (ParseException e) {
         ReportingUtils.logError(e, "Couldn't convert displayed exposure time to double");
      }
      return -1;
   }

   /**
    * Enable/disable ROI buttons.
    * Could be useful for cameras that do not support ROIS, but this function currently
    * does not appear to be used.
    *
    * @param enabled Whether to enable (true) or disable (false) the buttons.
    */
   public void enableRoiButtons(final boolean enabled) {
      SwingUtilities.invokeLater(() -> {
         setRoiButton_.setEnabled(enabled);
         clearRoiButton_.setEnabled(enabled);
         centerQuadButton_.setEnabled(enabled);
      });
   }
}
