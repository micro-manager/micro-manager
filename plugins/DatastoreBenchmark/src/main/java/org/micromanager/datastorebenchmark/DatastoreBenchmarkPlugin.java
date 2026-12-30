package org.micromanager.datastorebenchmark;

import org.micromanager.MenuPlugin;
import org.micromanager.Studio;
import org.scijava.plugin.Plugin;
import org.scijava.plugin.SciJavaPlugin;

/**
 * Plugin that measures how fast the file formats that an acquisition can be saved in write and
 * read a dataset of a given shape, on this computer. See {@link DatastoreBenchmark}.
 */
@Plugin(type = MenuPlugin.class)
public class DatastoreBenchmarkPlugin implements MenuPlugin, SciJavaPlugin {
   public static final String MENU_NAME = "Datastore Benchmark";
   private Studio studio_;
   private DatastoreBenchmarkFrame frame_;

   @Override
   public void setContext(Studio studio) {
      studio_ = studio;
   }

   @Override
   public String getSubMenu() {
      return "Developer Tools";
   }

   @Override
   public void onPluginSelected() {
      if (frame_ == null) {
         frame_ = new DatastoreBenchmarkFrame(studio_);
      }
      frame_.setVisible(true);
      frame_.toFront();
   }

   @Override
   public String getName() {
      return MENU_NAME;
   }

   @Override
   public String getHelpText() {
      return "Measures the speed of writing and reading data in each of the file formats "
            + "that Micro-Manager can save in.";
   }

   @Override
   public String getVersion() {
      return "1.0";
   }

   @Override
   public String getCopyright() {
      return "Regents of the University of California, 2026";
   }
}
