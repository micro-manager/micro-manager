package org.micromanager.deskew;

import java.text.ParseException;
import org.micromanager.PropertyMap;
import org.micromanager.Studio;
import org.micromanager.data.Processor;
import org.micromanager.data.ProcessorFactory;

/**
 * Generate DeskewProcessors based on settings.
 */
public class DeskewFactory implements ProcessorFactory {
   private final Studio studio_;
   private final DeskewAcqManager deskewAcqManager_;
   private PropertyMap settings_;

   public DeskewFactory(Studio studio) {
      studio_ = studio;
      deskewAcqManager_ = new DeskewAcqManager(studio);
   }

   public void setSettings(PropertyMap settings) {
      settings_ = settings;
   }

   @Override
   public Processor createProcessor() {
      try {
         // For Explore mode acquisitions, return a pass-through processor
         // that doesn't interfere with the raw image flow
         if (settings_.getBoolean(DeskewFrame.EXPLORE_MODE, false)) {
            return new PassThroughProcessor();
         }

         final String mode = settings_.getString(DeskewFrame.MODE, "");
         if (mode.equals(DeskewFrame.CUDA)) {
            if (CudaDeskew.isAvailable()) {
               return new CudaDeskewProcessor(studio_, deskewAcqManager_, settings_);
            }
            // e.g. settings originating from another computer
            studio_.logs().logMessage("Deskew: CUDA is not available ("
                     + CudaDeskew.unavailableReason() + "), using OpenCL instead.");
            return new CliJDeskewProcessor(studio_, deskewAcqManager_, settings_);
         }
         // CUDA is not (or no longer) used: release the memory that is held on the GPU
         CudaDeskew.closeShared();
         if (mode.equals(DeskewFrame.QUALITY)) {
            return new CliJDeskewProcessor(studio_, deskewAcqManager_, settings_);
         }
         return new DeskewProcessor(studio_, deskewAcqManager_, settings_);
      } catch (ParseException e) {
         studio_.logs().showError(e, "Failed to parse input, or Datastore creation failed.");
         return null;
      }
   }


}