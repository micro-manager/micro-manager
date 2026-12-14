///////////////////////////////////////////////////////////////////////////////
//PROJECT:       Micro-Manager
//SUBSYSTEM:     Data API implementation
//-----------------------------------------------------------------------------
//
// COPYRIGHT:    Regents of the University of California, 2026
//
// LICENSE:      This file is distributed under the BSD license.
//               License text is included with the source distribution.
//
//               This file is distributed in the hope that it will be useful,
//               but WITHOUT ANY WARRANTY; without even the implied warranty
//               of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
//
//               IN NO EVENT SHALL THE COPYRIGHT OWNER OR
//               CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT,
//               INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES.

package org.micromanager.data.internal.omestorage;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The part of the MM-OME-Zarr-Storage and MM-OME-BigTiff-Storage libraries that
 * {@link OMEStorageAdapter} needs.
 *
 * <p>The two libraries expose near-identical APIs, but through unrelated types. This interface
 * lets one adapter drive both.
 */
interface OMEStore {

   /**
    * Pixels and per-image metadata of one stored image.
    */
   final class StoredImage {
      final Object pixels;
      final String metadataJson;

      StoredImage(Object pixels, String metadataJson) {
         this.pixels = pixels;
         this.metadataJson = metadataJson;
      }
   }

   /**
    * Size and pixel format shared by every image of a dataset.
    */
   final class ImageFormat {
      final int width;
      final int height;
      final int bitDepth;
      final boolean rgb;

      ImageFormat(int width, int height, int bitDepth, boolean rgb) {
         this.width = width;
         this.height = height;
         this.bitDepth = bitDepth;
         this.rgb = rgb;
      }
   }

   /**
    * What the adapter knows about a dataset at the moment it is created, used to describe the
    * dataset in the OME metadata.
    */
   final class Layout {
      /** Axes other than the position axis, in the order they are laid out on disk. */
      List<String> axes;
      /** Channel names, or null if unknown. */
      List<String> channelNames;
      /** Pixel size in microns, or null if uncalibrated. */
      Double pixelSizeUm;
      /** Distance between z slices in microns, or null if unknown. */
      Double zStepUm;
      /** Time between time points in milliseconds, or null if unknown. */
      Double intervalMs;
   }

   void putImage(Object pixels, String metadataJson, Map<String, Object> axes, boolean rgb,
                 int bitDepth, int height, int width);

   /**
    * Returns the image at the given axes, or null if there is none.
    */
   StoredImage getImage(Map<String, Object> axes);

   /**
    * Returns the format of the image at the given axes, or null if there is none.
    */
   ImageFormat getImageFormat(Map<String, Object> axes);

   Set<Map<String, Object>> getAxesSet();

   String getSummaryMetadata();

   void setCustomMetadata(String key, String json);

   void checkForWritingException() throws Exception;

   void finishedWriting();

   void close();
}
