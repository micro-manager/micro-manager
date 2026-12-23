package de.embl.rieslab.emu.plugin.examples.components;

import javax.swing.JToggleButton;
import org.micromanager.ApplicationUiScale;

public class ToggleSlider extends JToggleButton {

   private static final long serialVersionUID = 1L;

   private final ApplicationUiScale ui_;

   public ToggleSlider(final ApplicationUiScale ui) {
      ui_ = ui;
      this.setPreferredSize(ui_.dim(65, 28));
      this.setFocusPainted(false);

      if (getClass().getResource("/images/TogglePower-off.png") != null) {
         this.setIcon(ui_.icon(getClass().getResource("/images/ToggleSlider-off.png")));
         this.setSelectedIcon(ui_.icon(getClass().getResource("/images/ToggleSlider-on.png")));
         this.setDisabledIcon(
               ui_.icon(getClass().getResource("/images/ToggleSlider-disabled.png")));
         this.setBorderPainted(false);
         this.setBorder(null);
         this.setFocusable(false);
         this.setContentAreaFilled(false);
      }
   }
}
