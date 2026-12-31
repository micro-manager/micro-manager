package org.micromanager.cuda;

import java.io.IOException;

/**
 * A failed call into the CUDA driver.
 */
public final class CudaException extends IOException {
   private static final long serialVersionUID = 1L;
   private static final int OUT_OF_MEMORY = 2;
   private final int code_;

   /**
    * Creates the exception.
    *
    * @param message description of what failed
    * @param code    the CUresult returned by the driver
    */
   public CudaException(String message, int code) {
      super(message);
      code_ = code;
   }

   /**
    * The CUresult returned by the driver.
    */
   public int code() {
      return code_;
   }

   /**
    * Whether the CUDA context can still be used.  That is only certain when memory
    * could not be allocated; after errors in a kernel the context is lost for good.
    */
   public boolean contextStillUsable() {
      return code_ == OUT_OF_MEMORY;
   }
}
