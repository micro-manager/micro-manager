package org.micromanager.qpi;

import com.google.common.eventbus.Subscribe;
import javax.swing.SwingUtilities;
import org.micromanager.MenuPlugin;
import org.micromanager.PropertyMaps;
import org.micromanager.Studio;
import org.micromanager.events.ShutdownCommencingEvent;
import org.micromanager.events.StartupCompleteEvent;
import org.scijava.plugin.Plugin;
import org.scijava.plugin.SciJavaPlugin;

/**
 * Menu entry (Plugins &gt; Analysis) that opens the settings dialog of the QPI
 * plugin, for reconstructing phase from data that is already open, without
 * adding the plugin to the processing pipeline.  It is the same dialog as the
 * one the pipeline shows, see {@link QPIConfigurator#shared}.
 *
 * <p>A dialog that is open when Micro-Manager exits is opened again at the next
 * start.</p>
 */
@Plugin(type = MenuPlugin.class)
public class QPIMenuPlugin implements MenuPlugin, SciJavaPlugin {
   private static final String DIALOG_OPEN = "DialogOpen";

   private Studio studio_;

   @Override
   public void setContext(Studio studio) {
      studio_ = studio;
      studio_.events().registerForEvents(this);
   }

   /**
    * Remembers whether the dialog is open when the application exits.
    */
   @Subscribe
   public void onShutdownCommencing(ShutdownCommencingEvent event) {
      if (!event.isCanceled()) {
         studio_.profile().getSettings(this.getClass()).putBoolean(DIALOG_OPEN,
               QPIConfigurator.shared(PropertyMaps.emptyPropertyMap(), studio_).isShowing());
      }
   }

   /**
    * Opens the dialog again when it was open at the end of the previous session.
    */
   @Subscribe
   public void onStartupComplete(StartupCompleteEvent event) {
      if (studio_.profile().getSettings(this.getClass()).getBoolean(DIALOG_OPEN, false)) {
         SwingUtilities.invokeLater(this::onPluginSelected);
      }
   }

   @Override
   public String getSubMenu() {
      return "Analysis";
   }

   @Override
   public void onPluginSelected() {
      QPIConfigurator.shared(PropertyMaps.emptyPropertyMap(), studio_).showGUI();
   }

   @Override
   public String getName() {
      return "Quantitative Phase (QPI)";
   }

   @Override
   public String getHelpText() {
      return "Reconstructs quantitative phase from brightfield z-stacks (phase from defocus)";
   }

   @Override
   public String getVersion() {
      return "0.1";
   }

   @Override
   public String getCopyright() {
      return "Regents of the University of California, 2026";
   }
}
