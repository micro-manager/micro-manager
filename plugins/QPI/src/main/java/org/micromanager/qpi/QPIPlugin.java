package org.micromanager.qpi;

import org.micromanager.PropertyMap;
import org.micromanager.Studio;
import org.micromanager.data.ProcessorConfigurator;
import org.micromanager.data.ProcessorFactory;
import org.micromanager.data.ProcessorPlugin;
import org.scijava.plugin.Plugin;
import org.scijava.plugin.SciJavaPlugin;

/**
 * On-the-fly processor that reconstructs quantitative phase from brightfield
 * defocus (z) stacks.  The raw images pass through unchanged; for each z-stack
 * one phase image (2D) or a phase volume (3D) is written to a separate
 * datastore.
 *
 * <p>The reconstruction is a Java port of the phase-from-defocus models of
 * waveorder (https://github.com/mehta-lab/waveorder).</p>
 */
@Plugin(type = ProcessorPlugin.class)
public class QPIPlugin implements ProcessorPlugin, SciJavaPlugin {
   // Settings keys.
   static final String WAVELENGTH_NM = "wavelengthNm";
   static final String NA_OBJECTIVE = "naObjective";
   static final String NA_CONDENSER = "naCondenser";
   static final String REFRACTIVE_INDEX = "refractiveIndex";
   /**
    * Slice of the z-stack that is in focus, counting from 1 as the image
    * window does; 0 means the middle slice.
    */
   static final String IN_FOCUS_SLICE = "inFocusSlice";
   /** MODE_2D: one phase image per z-stack; MODE_3D: a phase volume per z-stack. */
   static final String MODE = "mode";
   /** 3D only: slices added to both ends of the stack before reconstruction. */
   static final String Z_PADDING = "zPadding";
   static final String INVERT_PHASE_CONTRAST = "invertPhaseContrast";
   static final String REGULARIZATION = "regularizationStrength";
   static final String APODIZATION_ROLLOFF = "apodizationRolloff";
   /** Name of the channel to process; empty means all channels. */
   static final String CHANNEL = "channel";
   static final String OUTPUT_OPTION = "outputOption";
   static final String OUTPUT_PATH = "outputPath";
   static final String SHOW = "show";
   /** Whether to reconstruct on an NVIDIA GPU, when there is one. */
   static final String USE_CUDA = "useCuda";
   /** Name of the GPU to use, as listed by CudaPhase.deviceNames(). */
   static final String CUDA_DEVICE = "cudaDevice";
   static final String CUFFT_HINT_SHOWN = "cufftHintShown";

   static final String MODE_2D = "2D";
   static final String MODE_3D = "3D";

   static final String OPTION_RAM = "In RAM";
   static final String OPTION_MULTI_TIFF = "Image Stack File";

   // Defaults: a 20x / 0.55 air objective with green light.
   static final double DEFAULT_WAVELENGTH_NM = 532.0;
   static final double DEFAULT_NA_OBJECTIVE = 0.55;
   static final double DEFAULT_NA_CONDENSER = 0.4;
   static final double DEFAULT_REFRACTIVE_INDEX = 1.0;
   static final double DEFAULT_REGULARIZATION = 1e-3;

   private Studio studio_;

   @Override
   public void setContext(Studio studio) {
      studio_ = studio;
   }

   @Override
   public ProcessorConfigurator createConfigurator(PropertyMap settings) {
      return QPIConfigurator.shared(settings, studio_);
   }

   @Override
   public ProcessorFactory createFactory(PropertyMap settings) {
      return new QPIFactory(settings, studio_);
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
