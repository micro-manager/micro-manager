package org.micromanager.qpi;

import java.io.IOException;
import java.util.List;
import org.micromanager.PropertyMap;
import org.micromanager.Studio;
import org.micromanager.acquisition.SequenceSettings;
import org.micromanager.data.Coords;
import org.micromanager.data.DataProvider;
import org.micromanager.data.Datastore;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.display.DisplayWindow;

/**
 * Creates the datastore, and optionally the display, that receives the phase
 * images.  Remembers the output of the last test acquisition so that repeated
 * test acquisitions reuse one window instead of piling up.
 */
class QPIOutputManager {
   private final Studio studio_;
   private Datastore testStore_;
   private DisplayWindow testWindow_;

   QPIOutputManager(Studio studio) {
      studio_ = studio;
   }

   /**
    * Creates the output datastore.
    *
    * @param settings plugin settings
    * @param inputSummary summary metadata of the acquisition being processed
    * @param channelNames channel names of the output
    * @param nSlices number of z slices of the output; 0 for a single phase
    *        image per z-stack
    * @return the datastore, or null when the output location is not usable
    *         (the user has been told why)
    */
   synchronized Datastore createStoreAndDisplay(PropertyMap settings,
                                                SummaryMetadata inputSummary,
                                                List<String> channelNames,
                                                int nSlices)
         throws IOException {
      boolean isTestAcq = false;
      SequenceSettings sequenceSettings = inputSummary.getSequenceSettings();
      if (sequenceSettings != null) {
         isTestAcq = sequenceSettings.isTestAcquisition();
      }
      String prefix = inputSummary.getPrefix();
      prefix = (prefix == null || prefix.isEmpty() ? "Untitled" : prefix)
            + (nSlices > 0 ? "-Phase3D" : "-Phase2D");

      final String output = settings.getString(QPIPlugin.OUTPUT_OPTION, QPIPlugin.OPTION_RAM);
      final boolean inRam = isTestAcq || !output.equals(QPIPlugin.OPTION_MULTI_TIFF);
      Datastore store;
      if (inRam) {
         store = studio_.data().createRAMDatastore();
         store.setName(prefix);
      } else {
         String path = settings.getString(QPIPlugin.OUTPUT_PATH, "");
         if (path.isEmpty()) {
            studio_.logs().showError("QPI: please choose a location to save phase images to.");
            return null;
         }
         path = studio_.data().getUniqueSaveDirectory(path + "/" + prefix);
         store = studio_.data().createMultipageTIFFDatastore(path, true, true);
      }

      if (isTestAcq) {
         if (testWindow_ != null) {
            testWindow_.close();
            testWindow_ = null;
         }
         if (testStore_ != null) {
            try {
               testStore_.freeze();
               testStore_.close();
            } catch (IOException e) {
               studio_.logs().logError(e);
            }
         }
         testStore_ = store;
      }

      // With one phase image per z-stack the output has no z axis.
      Coords.Builder dimensions = inputSummary.getIntendedDimensions().copyBuilder()
            .z(nSlices).c(channelNames.size());
      store.setSummaryMetadata(inputSummary.copyBuilder()
            .intendedDimensions(dimensions.build())
            .channelNames(channelNames)
            .prefix(prefix)
            .build());

      if (inRam || settings.getBoolean(QPIPlugin.SHOW, true)) {
         DisplayWindow display = studio_.displays().createDisplay(store);
         if (isTestAcq) {
            testWindow_ = display;
         }
      }
      return store;
   }

   /** Closes the display this manager keeps for the given data, if any. */
   synchronized void closeViewerFor(DataProvider provider) {
      if (provider == testStore_ && testWindow_ != null) {
         testWindow_.close();
         testWindow_ = null;
      }
   }
}
