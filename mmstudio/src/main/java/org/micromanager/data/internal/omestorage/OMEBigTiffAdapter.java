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
import org.micromanager.mmomebigtiff.AxisInfo;
import org.micromanager.mmomebigtiff.Channel;
import org.micromanager.mmomebigtiff.DimensionType;
import org.micromanager.mmomebigtiff.EssentialImageMetadata;
import org.micromanager.mmomebigtiff.OMEBigTiffImage;
import org.micromanager.mmomebigtiff.OMEBigTiffStorage;
import org.micromanager.mmomebigtiff.OMEBigTiffStorageConfig;

/**
 * Storage that saves data as OME-BigTIFF, using the MM-OME-BigTiff-Storage library. One
 * {@code .ome.tif} file is written per stage position. No resolution pyramid is written.
 *
 * <p>Limitation: OME-TIFF only knows the time, channel, z and position axes; data with other
 * axes can not be stored.
 */
public final class OMEBigTiffAdapter extends OMEStorageAdapter {

   private static final String FORMAT_NAME = "OME-BigTIFF";
   private static final String STORE_SUFFIX = ".ome.tiff";
   private static final String DESCRIPTOR_FILE = "mm-bigtiff.json";

   /**
    * Constructor.
    *
    * @param store         Datastore that uses this Storage.
    * @param dir           In write mode: the directory in which the OME-BigTIFF dataset will
    *                      be created. In read mode: that directory, or the {@code .ome.tiff}
    *                      folder inside it.
    * @param amInWriteMode Whether a new dataset is written, or an existing one is read.
    * @throws IOException if the directory can not be created, or the dataset can not be read.
    */
   public OMEBigTiffAdapter(Datastore store, String dir, boolean amInWriteMode)
         throws IOException {
      super(store, dir, amInWriteMode);
   }

   /**
    * Returns whether the given directory is, or contains, an OME-BigTIFF dataset written by
    * the MM-OME-BigTiff-Storage library.
    *
    * @param dir directory to examine
    * @return true if an OME-BigTIFF dataset was found
    */
   public static boolean isOMEBigTiffDataSet(String dir) {
      return findStoreDir(dir, STORE_SUFFIX, DESCRIPTOR_FILE) != null;
   }

   /**
    * Returns whether the given directory is, or contains, an OME-BigTIFF dataset that was
    * written by this class (rather than, for instance, a tiled dataset).
    *
    * @param dir directory to examine
    * @return true if an OME-BigTIFF dataset written by this class was found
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
      Set<String> unsupported = nonStandardAxes(axes);
      if (!unsupported.isEmpty()) {
         throw new IOException("OME-BigTIFF can only store the time, channel, z and position "
               + "axes, but this data also has: " + unsupported
               + ". Please select a different file format.");
      }
   }

   @Override
   OMEStore createStore(String dir, String name, String summaryJson, OMEStore.Layout layout) {
      OMEBigTiffStorageConfig config = new OMEBigTiffStorageConfig()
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
      return new BigTiffStore(new OMEBigTiffStorage(dir, name, summaryJson, config));
   }

   @Override
   OMEStore openStore(String storeDir) {
      return new BigTiffStore(OMEBigTiffStorage.load(storeDir));
   }

   private static final class BigTiffStore implements OMEStore {
      private final OMEBigTiffStorage storage_;

      BigTiffStore(OMEBigTiffStorage storage) {
         storage_ = storage;
      }

      @Override
      public void putImage(Object pixels, String metadataJson, Map<String, Object> axes,
                           boolean rgb, int bitDepth, int height, int width) {
         storage_.putImage(pixels, metadataJson, axes, rgb, bitDepth, height, width);
      }

      @Override
      public StoredImage getImage(Map<String, Object> axes) {
         OMEBigTiffImage image = storage_.getImage(axes);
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
