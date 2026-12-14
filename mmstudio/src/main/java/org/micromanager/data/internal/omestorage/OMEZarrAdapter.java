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

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.micromanager.data.Coords;
import org.micromanager.data.Datastore;
import org.micromanager.data.Image;
import org.micromanager.mmomezarr.AxisInfo;
import org.micromanager.mmomezarr.Channel;
import org.micromanager.mmomezarr.DimensionType;
import org.micromanager.mmomezarr.EssentialImageMetadata;
import org.micromanager.mmomezarr.OMEZarrImage;
import org.micromanager.mmomezarr.OMEZarrStorage;
import org.micromanager.mmomezarr.OMEZarrStorageConfig;

/**
 * Storage that saves data as OME-Zarr (Zarr version 3, OME-NGFF metadata), using the
 * MM-OME-Zarr-Storage library. No resolution pyramid is written.
 *
 * <p>Limitations: RGB images and 32-bit (floating point) images can not be stored.
 */
public final class OMEZarrAdapter extends OMEStorageAdapter {

   private static final String FORMAT_NAME = "OME-Zarr";
   private static final String STORE_SUFFIX = ".ome.zarr";
   private static final String DESCRIPTOR_FILE = "zarr.json";

   /**
    * Constructor.
    *
    * @param store         Datastore that uses this Storage.
    * @param dir           In write mode: the directory in which the OME-Zarr dataset will be
    *                      created. In read mode: that directory, the {@code .ome.zarr}
    *                      folder, or a directory inside that folder.
    * @param amInWriteMode Whether a new dataset is written, or an existing one is read.
    * @throws IOException if the directory can not be created, or the dataset can not be read.
    */
   public OMEZarrAdapter(Datastore store, String dir, boolean amInWriteMode)
         throws IOException {
      super(store, dir, amInWriteMode);
   }

   /**
    * Returns whether the given directory is, contains, or is part of an OME-Zarr dataset.
    *
    * @param dir directory to examine
    * @return true if an OME-Zarr dataset was found
    */
   public static boolean isOMEZarrDataSet(String dir) {
      return findStoreDir(dir, STORE_SUFFIX, DESCRIPTOR_FILE) != null;
   }

   /**
    * Returns whether the given directory is, contains, or is part of an OME-Zarr dataset that
    * was written by this class (rather than, for instance, a tiled dataset).
    *
    * @param dir directory to examine
    * @return true if an OME-Zarr dataset written by this class was found
    */
   public static boolean isDatastoreDataSet(String dir) {
      File storeDir = findStoreDir(dir, STORE_SUFFIX, DESCRIPTOR_FILE);
      return storeDir != null && fileContains(new File(storeDir, DESCRIPTOR_FILE),
            "\"" + DATASTORE_MARKER_KEY + "\"");
   }

   @Override
   protected String getFormatName() {
      return FORMAT_NAME;
   }

   @Override
   protected String getStoreSuffix() {
      return STORE_SUFFIX;
   }

   @Override
   protected String getDescriptorFileName() {
      return DESCRIPTOR_FILE;
   }

   @Override
   protected void checkSupported(List<String> axes, Image image) throws IOException {
      if (image.getNumComponents() > 1) {
         throw new IOException("RGB images can not be saved as OME-Zarr. "
               + "Please select a different file format.");
      }
      // Version 0.2.0 of MM-OME-Zarr-Storage fails to write float data (zarr-java can not
      // encode the array it is handed), and only reports so when the dataset is finished.
      // Refuse here, before any data are lost. Remove once the library can write floats.
      if (image.getBytesPerPixel() == 4) {
         throw new IOException("32-bit (floating point) images can not be saved as OME-Zarr. "
               + "Please select a different file format.");
      }
   }

   @Override
   OMEStore createStore(String dir, String name, String summaryJson, OMEStore.Layout layout) {
      OMEZarrStorageConfig config = new OMEZarrStorageConfig()
            .positionAxis(Coords.STAGE_POSITION);
      for (String axis : layout.axes) {
         AxisInfo.Builder builder = AxisInfo.builder(axis);
         if (axis.equals(Coords.TIME_POINT)) {
            builder.type(DimensionType.TIME);
            if (layout.intervalMs != null) {
               builder.unit("second").scale(layout.intervalMs / 1000.0);
            }
         } else if (axis.equals(Coords.CHANNEL)) {
            builder.type(DimensionType.CHANNEL);
            if (layout.channelNames != null) {
               List<Channel> channels = new ArrayList<>();
               for (int i = 0; i < layout.channelNames.size(); i++) {
                  String channelName = layout.channelNames.get(i);
                  channels.add(new Channel(channelName == null || channelName.isEmpty()
                        ? "Channel " + i : channelName));
               }
               builder.channels(channels);
            }
         } else if (axis.equals(Coords.Z_SLICE)) {
            builder.type(DimensionType.SPACE);
            if (layout.zStepUm != null) {
               builder.unit("micrometer").scale(layout.zStepUm);
            }
         } else {
            builder.type(DimensionType.OTHER);
         }
         config.addAxis(builder.build());
      }
      if (layout.pixelSizeUm != null) {
         config.pixelSize(layout.pixelSizeUm);
      }
      return new ZarrStore(new OMEZarrStorage(dir, name, summaryJson, config));
   }

   @Override
   OMEStore openStore(String storeDir) {
      return new ZarrStore(OMEZarrStorage.load(storeDir));
   }

   private static final class ZarrStore implements OMEStore {
      private final OMEZarrStorage storage_;

      ZarrStore(OMEZarrStorage storage) {
         storage_ = storage;
      }

      @Override
      public void putImage(Object pixels, String metadataJson, Map<String, Object> axes,
                           boolean rgb, int bitDepth, int height, int width) {
         storage_.putImage(pixels, metadataJson, axes, rgb, bitDepth, height, width);
      }

      @Override
      public StoredImage getImage(Map<String, Object> axes) {
         OMEZarrImage image = storage_.getImage(axes);
         return image == null ? null : new StoredImage(image.pix, image.metadataJson);
      }

      @Override
      public ImageFormat getImageFormat(Map<String, Object> axes) {
         EssentialImageMetadata md = storage_.getEssentialImageMetadata(axes);
         return md == null ? null
               : new ImageFormat(md.getWidth(), md.getHeight(), md.getBitDepth(), md.isRGB());
      }

      @Override
      public Set<Map<String, Object>> getAxesSet() {
         return storage_.getAxesSet();
      }

      @Override
      public String getSummaryMetadata() {
         return storage_.getSummaryMetadata();
      }

      @Override
      public void setCustomMetadata(String key, String json) {
         storage_.setCustomMetadata(key, json);
      }

      @Override
      public void checkForWritingException() throws Exception {
         storage_.checkForWritingException();
      }

      @Override
      public void finishedWriting() {
         storage_.finishedWriting();
      }

      @Override
      public void close() {
         storage_.close();
      }
   }
}
