package org.micromanager.qpi;

import org.micromanager.PropertyMap;
import org.micromanager.Studio;
import org.micromanager.data.Processor;
import org.micromanager.data.ProcessorFactory;

/**
 * Creates QPIProcessors.  Also holds what should outlive a single acquisition:
 * the inverse filter (expensive to compute, and unchanged as long as the image
 * size and settings stay the same) and the bookkeeping of output windows.
 */
class QPIFactory implements ProcessorFactory {
   private final PropertyMap settings_;
   private final Studio studio_;
   private final QPIOutputManager outputManager_;

   private PhaseTransferFunction2D.Parameters cachedParameters_;
   private double cachedRegularization_;
   private double cachedRolloff_;
   private float[][] cachedFilter_;

   public QPIFactory(PropertyMap settings, Studio studio) {
      settings_ = settings;
      studio_ = studio;
      outputManager_ = new QPIOutputManager(studio);
   }

   @Override
   public Processor createProcessor() {
      return new QPIProcessor(settings_, studio_, this, outputManager_);
   }

   /**
    * Returns the phase inverse filter for the given parameters, computing it
    * only when the parameters differ from those of the previous request.
    */
   synchronized float[][] getFilter(PhaseTransferFunction2D.Parameters p,
                                    double regularization, double rolloff) {
      if (cachedFilter_ != null && p.equals(cachedParameters_)
            && regularization == cachedRegularization_ && rolloff == cachedRolloff_) {
         return cachedFilter_;
      }
      // Release the previous filter before allocating the next one.
      cachedFilter_ = null;
      cachedParameters_ = null;
      final long start = System.currentTimeMillis();
      float[][] filter = PhaseTransferFunction2D.phaseInverseFilterInPlace(
            PhaseTransferFunction2D.computeTransferFunction(p), regularization, rolloff);
      studio_.logs().logMessage("QPI: computed transfer function for " + p.nSlices
            + " x " + p.height + " x " + p.width + " in "
            + (System.currentTimeMillis() - start) + " ms");
      cachedFilter_ = filter;
      cachedParameters_ = p;
      cachedRegularization_ = regularization;
      cachedRolloff_ = rolloff;
      return filter;
   }
}
