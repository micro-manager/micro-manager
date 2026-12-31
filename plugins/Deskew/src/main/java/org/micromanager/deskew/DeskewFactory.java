package org.micromanager.deskew;

import java.io.IOException;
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
   private boolean cudaFailureShown_ = false;
   private boolean openCLFailureShown_ = false;

   private static DeskewFactory shared_;

   /**
    * Returns the one factory that is shared by the processing pipeline and the
    * Deskew window, creating it when needed.
    */
   public static synchronized DeskewFactory shared(Studio studio) {
      if (shared_ == null) {
         shared_ = new DeskewFactory(studio);
      }
      return shared_;
   }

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
               try {
                  return new CudaDeskewProcessor(studio_, deskewAcqManager_, settings_);
               } catch (IOException e) {
                  // e.g. an NVIDIA driver that is too old for our kernels.  Deskew with
                  // OpenCL rather than not at all.
                  final String message = "Deskew: CUDA can not be used (" + e.getMessage()
                           + "), using OpenCL (GPU Quality) instead.";
                  if (cudaFailureShown_) {
                     studio_.logs().logError(message);
                  } else {
                     cudaFailureShown_ = true;
                     studio_.logs().showError(message);
                  }
               }
            } else {
               // e.g. settings originating from another computer
               studio_.logs().logMessage("Deskew: CUDA is not available ("
                        + CudaDeskew.unavailableReason() + "), using OpenCL instead.");
            }
            return createOpenCLProcessor();
         }
         // CUDA is not (or no longer) used: release the memory that is held on the GPU
         CudaDeskew.closeShared();
         if (mode.equals(DeskewFrame.QUALITY)) {
            return createOpenCLProcessor();
         }
         return new DeskewProcessor(studio_, deskewAcqManager_, settings_);
      } catch (ParseException e) {
         studio_.logs().showError(e, "Failed to parse input, or Datastore creation failed.");
         return null;
      }
   }

   /**
    * Creates the OpenCL (CLIJ) processor, falling back to the CPU processor when
    * OpenCL can not be used on this computer.
    */
   private Processor createOpenCLProcessor() throws ParseException {
      try {
         return new CliJDeskewProcessor(studio_, deskewAcqManager_, settings_);
      } catch (LinkageError | RuntimeException e) {
         // e.g. OpenCL library or driver not installed, or settings from another computer
         final String message = "Deskew: OpenCL can not be used (" + e
                  + "), using CPU (Fast) instead.";
         if (openCLFailureShown_) {
            studio_.logs().logError(message);
         } else {
            openCLFailureShown_ = true;
            studio_.logs().showError(message);
         }
         return new DeskewProcessor(studio_, deskewAcqManager_, settings_);
      }
   }

}
