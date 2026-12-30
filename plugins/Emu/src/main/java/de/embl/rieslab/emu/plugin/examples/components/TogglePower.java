package de.embl.rieslab.emu.plugin.examples.components;

import javax.swing.JToggleButton;
import org.micromanager.ApplicationUiScale;

public class TogglePower extends JToggleButton {

   private static final long serialVersionUID = 1L;

   private final ApplicationUiScale ui_;

   public TogglePower(final ApplicationUiScale ui) {
      ui_ = ui;
      this.setPreferredSize(ui_.dim(30, 30));
      this.setFocusPainted(false);

      if (getClass().getResource("/images/TogglePower-off.png") != null) {
         this.setIcon(ui_.icon(getClass().getResource("/images/TogglePower-off.png")));
         this.setSelectedIcon(ui_.icon(getClass().getResource("/images/TogglePower-on.png")));
         this.setRolloverIcon(
               ui_.icon(getClass().getResource("/images/TogglePower-rollover.png")));
         this.setDisabledIcon(
               ui_.icon(getClass().getResource("/images/TogglePower-disabled.png")));
         this.setBorderPainted(false);
         this.setBorder(null);
         this.setFocusable(false);
         this.setContentAreaFilled(false);
      }
   }
}
