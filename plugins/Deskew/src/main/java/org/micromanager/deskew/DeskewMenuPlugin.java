package org.micromanager.deskew;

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
 * Menu entry (Plugins &gt; Analysis) that opens the Deskew window, for deskewing
 * data that is already open, without adding the plugin to the processing
 * pipeline.  It is the same window as the one the pipeline shows, see
 * {@link DeskewFrame#shared}.
 *
 * <p>A window that is open when Micro-Manager exits is opened again at the next
 * start.</p>
 */
@Plugin(type = MenuPlugin.class)
public class DeskewMenuPlugin implements MenuPlugin, SciJavaPlugin {
   private static final String WINDOW_OPEN = "WindowOpen";

   private Studio studio_;

   @Override
   public void setContext(Studio studio) {
      studio_ = studio;
      studio_.events().registerForEvents(this);
   }

   /**
    * Remembers whether the window is open when the application exits.
    */
   @Subscribe
   public void onShutdownCommencing(ShutdownCommencingEvent event) {
      if (!event.isCanceled()) {
         studio_.profile().getSettings(this.getClass()).putBoolean(WINDOW_OPEN,
                  DeskewFrame.isSharedShowing());
      }
   }

   /**
    * Opens the window again when it was open at the end of the previous session.
    */
   @Subscribe
   public void onStartupComplete(StartupCompleteEvent event) {
      if (studio_.profile().getSettings(this.getClass()).getBoolean(WINDOW_OPEN, false)) {
         SwingUtilities.invokeLater(this::onPluginSelected);
      }
   }

   @Override
   public String getSubMenu() {
      return "Analysis";
   }

   @Override
   public void onPluginSelected() {
      DeskewFrame.shared(PropertyMaps.emptyPropertyMap(), studio_).showGUI();
   }

   @Override
   public String getName() {
      return "Deskew";
   }

   @Override
   public String getHelpText() {
      return "Deskews Z-stacks";
   }

   @Override
   public String getVersion() {
      return "0.1";
   }

   @Override
   public String getCopyright() {
      return "Altos Labs, 2023";
   }
}
