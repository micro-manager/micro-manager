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

import com.google.common.eventbus.Subscribe;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.micromanager.data.Coordinates;
import org.micromanager.data.Coords;
import org.micromanager.data.DataProviderHasNewSummaryMetadataEvent;
import org.micromanager.data.Datastore;
import org.micromanager.data.Image;
import org.micromanager.data.Metadata;
import org.micromanager.data.Storage;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.data.internal.DefaultDatastore;
import org.micromanager.data.internal.DefaultImage;
import org.micromanager.data.internal.DefaultMetadata;
import org.micromanager.data.internal.DefaultSummaryMetadata;
import org.micromanager.internal.propertymap.NonPropertyMapJSONFormats;
import org.micromanager.internal.utils.ReportingUtils;

/**
 * Shared implementation of the Storages that write through the MM-OME-Zarr-Storage and
 * MM-OME-BigTiff-Storage libraries, so that both formats can be used like any other
 * Micro-Manager file format (for acquisitions, "Save As", and loading).
 *
 * <p>On disk, the Micro-Manager dataset directory contains one folder that is created by the
 * library ({@code <name>.ome.zarr} or {@code <name>.ome.tiff}). Display settings and comments
 * are stored next to that folder, so that it stays a clean OME dataset.
 *
 * <p>The library dataset is created when the first image arrives, rather than when the summary
 * metadata are set, because the pixel size is only known from the image metadata.
 *
 * <p>Every image of a dataset must have the same size and pixel type.
 */
public abstract class OMEStorageAdapter implements Storage {

   /**
    * Key of the custom metadata entry that marks a dataset as written by this adapter. Tiled
    * datasets (as written by the Explorer and Stitch plugins) use the same file formats, but
    * open in a different viewer; this entry is how the two are told apart. The same string is
    * used in {@code org.micromanager.tileddataprovider.DatasetPathUtils}, which can not depend
    * on mmstudio.
    */
   public static final String DATASTORE_MARKER_KEY = "MicroManagerDatastoreStorage";

   /** How far above a selected directory to look for the root of the dataset. */
   private static final int MAX_LEVELS_UP = 8;

   private final DefaultDatastore store_;
   private final String dir_;
   private final boolean writable_;

   // All fields below are guarded by "this".
   private OMEStore omeStore_;
   private SummaryMetadata summary_;
   private boolean frozen_ = false;
   // Axes stored on disk. Each image is addressed by an index along every one of these.
   private List<String> diskAxes_ = new ArrayList<>();
   // Axes reported to the Datastore. A superset of diskAxes_.
   private final List<String> mmAxes_ = new ArrayList<>();
   private final Set<Coords> coords_ = new LinkedHashSet<>();
   private final Map<Coords, List<Coords>> coordsByNonChannel_ = new HashMap<>();
   private final Map<String, Integer> maxIndices_ = new HashMap<>();
   private Coords firstCoords_;
   private int width_;
   private int height_;
   private int bytesPerPixel_;
   private int numComponents_;

   /**
    * Constructor.
    *
    * @param store         Datastore that uses this Storage.
    * @param dir           In write mode: the Micro-Manager dataset directory. In read mode:
    *                      that directory, the library's folder inside it, or a directory
    *                      inside the library's folder.
    * @param amInWriteMode Whether a new dataset is written, or an existing one is read.
    * @throws IOException if the directory can not be created, or the dataset can not be read.
    */
   protected OMEStorageAdapter(Datastore store, String dir, boolean amInWriteMode)
         throws IOException {
      store_ = (DefaultDatastore) store;
      writable_ = amInWriteMode;
      if (amInWriteMode) {
         dir_ = dir;
         // Display settings may be saved before the first image arrives.
         Files.createDirectories(new File(dir).toPath());
      } else {
         File storeDir = findStoreDir(dir);
         if (storeDir == null) {
            throw new IOException("No " + getFormatName() + " dataset found at " + dir);
         }
         File parent = storeDir.getParentFile();
         boolean isNested = parent != null
               && storeDir.getName().equals(parent.getName() + getStoreSuffix());
         dir_ = isNested ? parent.getPath() : storeDir.getPath();
         load(storeDir);
      }
      store_.setSavePath(dir_);
      store_.setName(new File(dir_).getName());
      // We must be notified of changes in the Datastore before everyone else,
      // so that others can read those changes out of the Datastore later.
      store_.registerForEvents(this, 0);
   }

   // ---------------------------------------------------------------------------------------
   // Format specifics
   // ---------------------------------------------------------------------------------------

   /**
    * Name of the file format, for messages shown to the user.
    */
   protected abstract String getFormatName();

   /**
    * Suffix the library appends to the name of the folder it creates.
    */
   protected abstract String getStoreSuffix();

   /**
    * Name of the file that is present in the root of every dataset of this format.
    */
   protected abstract String getDescriptorFileName();

   /**
    * Checks whether this format can store images such as the given one.
    *
    * @param axes  axes (including the position axis) that will be stored
    * @param image first image of the dataset
    * @throws IOException with a message for the user, if the format can not store the image
    */
   protected abstract void checkSupported(List<String> axes, Image image) throws IOException;

   /**
    * Creates a new library dataset. The library creates the folder {@code name + suffix} in
    * {@code dir}.
    */
   abstract OMEStore createStore(String dir, String name, String summaryJson,
                                 OMEStore.Layout layout);

   /**
    * Opens an existing library dataset for reading.
    */
   abstract OMEStore openStore(String storeDir);

   // ---------------------------------------------------------------------------------------
   // Locating datasets on disk
   // ---------------------------------------------------------------------------------------

   /**
    * Finds the folder created by the library, given a directory at, above or below it.
    *
    * @param dir            directory to start from
    * @param suffix         suffix of the library's folder
    * @param descriptorName file that is present in the root of the library's folder
    * @return the library's folder, or null if there is none
    */
   static File findStoreDir(String dir, String suffix, String descriptorName) {
      if (dir == null) {
         return null;
      }
      File start = new File(dir).getAbsoluteFile();
      if (!start.isDirectory()) {
         start = start.getParentFile();
      }
      if (start == null) {
         return null;
      }
      // The Micro-Manager dataset directory: the library's folder is one of its children.
      if (!new File(start, descriptorName).isFile()) {
         File[] children = start.listFiles();
         if (children != null) {
            Arrays.sort(children);
            for (File child : children) {
               if (child.isDirectory() && child.getName().endsWith(suffix)
                     && new File(child, descriptorName).isFile()) {
                  return child;
               }
            }
         }
      }
      // The library's folder itself, or a directory inside it.
      File candidate = start;
      for (int level = 0; level <= MAX_LEVELS_UP && candidate != null; level++) {
         if (new File(candidate, descriptorName).isFile()) {
            // Groups nested inside a dataset can carry the same descriptor file (as in
            // OME-Zarr); the root is the outermost directory that has one.
            File parent = candidate.getParentFile();
            while (parent != null && new File(parent, descriptorName).isFile()) {
               candidate = parent;
               parent = candidate.getParentFile();
            }
            return candidate;
         }
         candidate = candidate.getParentFile();
      }
      return null;
   }

   private File findStoreDir(String dir) {
      return findStoreDir(dir, getStoreSuffix(), getDescriptorFileName());
   }

   // ---------------------------------------------------------------------------------------
   // Reading an existing dataset
   // ---------------------------------------------------------------------------------------

   private synchronized void load(File storeDir) throws IOException {
      try {
         omeStore_ = openStore(storeDir.getPath());
      } catch (RuntimeException e) {
         throw new IOException("Failed to open " + getFormatName() + " dataset at "
               + storeDir, e);
      }
      try {
         String summaryJson = omeStore_.getSummaryMetadata();
         if (summaryJson != null) {
            try {
               summary_ = DefaultSummaryMetadata.fromPropertyMap(
                     NonPropertyMapJSONFormats.summaryMetadata().fromJSON(summaryJson));
            } catch (IOException | RuntimeException e) {
               ReportingUtils.logError(e, "Failed to read summary metadata of " + storeDir);
            }
         }
         if (summary_ == null) {
            summary_ = new DefaultSummaryMetadata.Builder().build();
         }
         Set<Map<String, Object>> axesSet = omeStore_.getAxesSet();
         Set<String> diskAxes = new LinkedHashSet<>();
         for (Map<String, Object> axes : axesSet) {
            for (Map.Entry<String, Object> entry : axes.entrySet()) {
               if (!(entry.getValue() instanceof Number)) {
                  throw new IOException("Axis \"" + entry.getKey() + "\" of the dataset at "
                        + storeDir + " has positions that are not numbers. Such a dataset "
                        + "can not be opened as a Micro-Manager Datastore.");
               }
               diskAxes.add(entry.getKey());
            }
         }
         diskAxes_ = new ArrayList<>(diskAxes);
         addAxes(summary_.getOrderedAxes());
         addAxes(diskAxes_);
         for (Map<String, Object> axes : axesSet) {
            if (firstCoords_ == null) {
               OMEStore.ImageFormat format = omeStore_.getImageFormat(axes);
               if (format == null) {
                  continue;
               }
               setFormat(format.width, format.height,
                     format.rgb ? 4 : bytesForBitDepth(format.bitDepth),
                     format.rgb ? 3 : 1);
            }
            addToIndex(toCoords(axes));
         }
      } catch (IOException | RuntimeException e) {
         omeStore_.close();
         omeStore_ = null;
         if (e instanceof IOException) {
            throw (IOException) e;
         }
         throw new IOException("Failed to read " + getFormatName() + " dataset at "
               + storeDir, e);
      }
   }

   private static int bytesForBitDepth(int bitDepth) {
      if (bitDepth <= 8) {
         return 1;
      }
      return bitDepth <= 16 ? 2 : 4;
   }

   // ---------------------------------------------------------------------------------------
   // Bookkeeping
   // ---------------------------------------------------------------------------------------

   private void addAxes(List<String> axes) {
      if (axes == null) {
         return;
      }
      for (String axis : axes) {
         if (!mmAxes_.contains(axis)) {
            mmAxes_.add(axis);
         }
      }
   }

   private void setFormat(int width, int height, int bytesPerPixel, int numComponents) {
      width_ = width;
      height_ = height;
      bytesPerPixel_ = bytesPerPixel;
      numComponents_ = numComponents;
   }

   private void addToIndex(Coords coords) {
      if (firstCoords_ == null) {
         firstCoords_ = coords;
      }
      coords_.add(coords);
      Coords nonChannel = coords.copyRemovingAxes(Coords.CHANNEL);
      List<Coords> sameButChannel = coordsByNonChannel_.get(nonChannel);
      if (sameButChannel == null) {
         sameButChannel = new ArrayList<>();
         coordsByNonChannel_.put(nonChannel, sameButChannel);
      }
      sameButChannel.add(coords);
      // Coords do not list axes along which the position is 0, hence go by our own axes.
      for (String axis : mmAxes_) {
         Integer max = maxIndices_.get(axis);
         if (max == null || coords.getIndex(axis) > max) {
            maxIndices_.put(axis, coords.getIndex(axis));
         }
      }
   }

   /**
    * Returns the first axis along which the given Coords have a position that this dataset
    * can not represent, or null if there is no such axis.
    */
   private String findUnstorableAxis(Coords coords) {
      for (String axis : coords.getAxes()) {
         if (coords.getIndex(axis) != 0 && !diskAxes_.contains(axis)) {
            return axis;
         }
      }
      return null;
   }

   private Map<String, Object> toAxesMap(Coords coords) {
      Map<String, Object> axes = new HashMap<>();
      for (String axis : diskAxes_) {
         axes.put(axis, coords.getIndex(axis));
      }
      return axes;
   }

   private Coords toCoords(Map<String, Object> axes) {
      Coords.Builder builder = Coordinates.builder();
      for (String axis : mmAxes_) {
         Object index = axes.get(axis);
         builder.index(axis, index instanceof Number ? ((Number) index).intValue() : 0);
      }
      return builder.build();
   }

   /**
    * Converts Coords to the form in which they are kept in the index: with a position along
    * every axis of this dataset. Returns null if the Coords can not be in this dataset.
    */
   private Coords normalize(Coords coords) {
      if (findUnstorableAxis(coords) != null) {
         return null;
      }
      return toCoords(toAxesMap(coords));
   }

   // ---------------------------------------------------------------------------------------
   // Writing
   // ---------------------------------------------------------------------------------------

   /**
    * Will be called when the event bus signals that there are new Summary Metadata.
    *
    * @param event The event gives access to the new SummaryMetadata.
    */
   @Subscribe
   public void onNewSummaryMetadata(DataProviderHasNewSummaryMetadataEvent event) {
      setSummaryMetadata(event.getSummaryMetadata());
   }

   /**
    * Sets the summary metadata to be stored with the dataset. Has no effect once the first
    * image has been stored, or when reading a dataset.
    *
    * @param summary summary metadata to store
    */
   public synchronized void setSummaryMetadata(SummaryMetadata summary) {
      if (!writable_ || summary == null) {
         return;
      }
      if (omeStore_ != null) {
         ReportingUtils.logError("Summary metadata of " + dir_
               + " can not be changed after the first image was stored.");
         return;
      }
      summary_ = summary;
      addAxes(summary.getOrderedAxes());
   }

   private void createDataset(Image firstImage) throws IOException {
      if (summary_ == null) {
         summary_ = new DefaultSummaryMetadata.Builder().build();
      }
      final Coords firstCoords = firstImage.getCoords();
      final Coords intended = summary_.getIntendedDimensions();

      Set<String> candidates = new LinkedHashSet<>();
      if (summary_.getOrderedAxes() != null) {
         candidates.addAll(summary_.getOrderedAxes());
      }
      if (intended != null) {
         candidates.addAll(intended.getAxes());
      }
      candidates.addAll(firstCoords.getAxes());

      // Time, channel and z are always stored, since Coords do not list an axis until an
      // image has a non-zero position along it, so that the first image does not tell which
      // of them will be used. These axes grow as images arrive, and one of length 1 is
      // harmless. OME orders axes as: time, channel (or other non-spatial axes), space.
      List<String> diskAxes = new ArrayList<>();
      diskAxes.add(Coords.TIME_POINT);
      for (String axis : candidates) {
         if (nonStandardAxes(Arrays.asList(axis)).contains(axis)) {
            diskAxes.add(axis);
         }
      }
      diskAxes.add(Coords.CHANNEL);
      diskAxes.add(Coords.Z_SLICE);
      OMEStore.Layout layout = new OMEStore.Layout();
      layout.axes = new ArrayList<>(diskAxes);
      // Stage positions change the structure of the dataset (a separate image per position),
      // so the position axis is left out when it is known that there is only one position.
      boolean singlePosition = intended != null
            && intended.getIndex(Coords.STAGE_POSITION) <= 1
            && firstCoords.getIndex(Coords.STAGE_POSITION) == 0;
      if (!singlePosition) {
         diskAxes.add(Coords.STAGE_POSITION);
      }
      checkSupported(diskAxes, firstImage);

      List<String> channelNames = summary_.getChannelNameList();
      if (channelNames != null && !channelNames.isEmpty()) {
         layout.channelNames = new ArrayList<>(channelNames);
      }
      Double pixelSizeUm = firstImage.getMetadata().getPixelSizeUm();
      if (pixelSizeUm != null && pixelSizeUm > 0.0) {
         layout.pixelSizeUm = pixelSizeUm;
      }
      Double zStepUm = summary_.getZStepUm();
      if (zStepUm != null && zStepUm != 0.0) {
         layout.zStepUm = Math.abs(zStepUm);
      }
      Double intervalMs = summary_.getWaitInterval();
      if (intervalMs != null && intervalMs > 0.0) {
         layout.intervalMs = intervalMs;
      }

      String summaryJson = NonPropertyMapJSONFormats.summaryMetadata().toJSON(
            ((DefaultSummaryMetadata) summary_).toPropertyMap());
      OMEStore omeStore;
      try {
         omeStore = createStore(dir_, new File(dir_).getName(), summaryJson, layout);
         // Stored together with the rest of the dataset description, once the first image
         // has been handed to the library.
         omeStore.setCustomMetadata(DATASTORE_MARKER_KEY, "{\"version\": 1}");
      } catch (RuntimeException e) {
         throw new IOException("Failed to create " + getFormatName() + " dataset in "
               + dir_, e);
      }
      omeStore_ = omeStore;
      diskAxes_ = diskAxes;
      addAxes(new ArrayList<>(candidates));
      addAxes(diskAxes);
      setFormat(firstImage.getWidth(), firstImage.getHeight(),
            firstImage.getBytesPerPixel(), firstImage.getNumComponents());
   }

   private void checkForWritingException() throws IOException {
      try {
         omeStore_.checkForWritingException();
      } catch (Exception e) {
         throw new IOException("Failed to write image data to " + dir_, e);
      }
   }

   @Override
   public synchronized void putImage(Image image) throws IOException {
      if (!writable_ || frozen_) {
         throw new IOException("The dataset at " + dir_ + " can not be written to.");
      }
      if (omeStore_ == null) {
         createDataset(image);
      }
      // Images are written asynchronously; report a failure at the first opportunity.
      checkForWritingException();
      if (image.getWidth() != width_ || image.getHeight() != height_
            || image.getBytesPerPixel() != bytesPerPixel_
            || image.getNumComponents() != numComponents_) {
         throw new IOException(String.format(
               "%s requires all images of a dataset to have the same size and pixel type. "
                     + "The image at %s is %d x %d with %d byte(s) per pixel, but the dataset "
                     + "has %d x %d images with %d byte(s) per pixel.",
               getFormatName(), image.getCoords(), image.getWidth(), image.getHeight(),
               image.getBytesPerPixel(), width_, height_, bytesPerPixel_));
      }
      Coords coords = image.getCoords();
      String unstorableAxis = findUnstorableAxis(coords);
      if (unstorableAxis != null) {
         throw new IOException("The image at " + coords + " has a position along the axis \""
               + unstorableAxis + "\", which was not present when the " + getFormatName()
               + " dataset was created (axes: " + diskAxes_ + ").");
      }

      boolean rgb = image.getNumComponents() > 1;
      // Bits used within each stored value. Fall back on the size of the stored value when
      // the metadata do not provide a value that is consistent with it.
      int bytesPerComponent = rgb ? 1 : image.getBytesPerPixel();
      int bitDepth = bytesPerComponent * 8;
      Integer usedBits = image.getMetadata().getBitDepth();
      if (!rgb && bytesPerComponent < 4 && usedBits != null
            && usedBits > (bytesPerComponent - 1) * 8 && usedBits <= bytesPerComponent * 8) {
         bitDepth = usedBits;
      }
      String metadataJson = NonPropertyMapJSONFormats.metadata().toJSON(
            ((DefaultMetadata) image.getMetadata()).toPropertyMap());
      try {
         omeStore_.putImage(image.getRawPixels(), metadataJson, toAxesMap(coords), rgb,
               bitDepth, image.getHeight(), image.getWidth());
      } catch (RuntimeException e) {
         throw new IOException("Failed to store the image at " + coords + " in " + dir_, e);
      }
      addToIndex(toCoords(toAxesMap(coords)));
   }

   @Override
   public void freeze() throws IOException {
      OMEStore omeStore;
      synchronized (this) {
         if (frozen_) {
            return;
         }
         frozen_ = true;
         omeStore = omeStore_;
      }
      try {
         if (writable_ && omeStore != null) {
            try {
               // Blocks until all images have been written.
               omeStore.finishedWriting();
               omeStore.checkForWritingException();
            } catch (Exception e) {
               throw new IOException("Failed to finish writing the " + getFormatName()
                     + " dataset at " + dir_, e);
            }
         }
      } finally {
         store_.unregisterForEvents(this);
      }
   }

   @Override
   public void close() throws IOException {
      OMEStore omeStore;
      synchronized (this) {
         omeStore = omeStore_;
      }
      if (omeStore != null) {
         try {
            omeStore.close();
         } catch (RuntimeException e) {
            throw new IOException("Failed to close the " + getFormatName() + " dataset at "
                  + dir_, e);
         }
      }
   }

   // ---------------------------------------------------------------------------------------
   // Reading
   // ---------------------------------------------------------------------------------------

   @Override
   public Image getImage(Coords coords) throws IOException {
      final OMEStore omeStore;
      final Coords normalized;
      final Map<String, Object> axes;
      final int width;
      final int height;
      final int bytesPerPixel;
      final int numComponents;
      synchronized (this) {
         if (omeStore_ == null || coords == null) {
            return null;
         }
         normalized = normalize(coords);
         if (normalized == null || !coords_.contains(normalized)) {
            return null;
         }
         omeStore = omeStore_;
         axes = toAxesMap(coords);
         width = width_;
         height = height_;
         bytesPerPixel = bytesPerPixel_;
         numComponents = numComponents_;
      }
      // Read outside of the lock, so that a slow disk does not hold up the acquisition.
      OMEStore.StoredImage stored;
      try {
         stored = omeStore.getImage(axes);
      } catch (RuntimeException e) {
         throw new IOException("Failed to read the image at " + coords + " from " + dir_, e);
      }
      if (stored == null || stored.pixels == null) {
         return null;
      }
      Object pixels = stored.pixels;
      if (numComponents > 1 && pixels instanceof byte[]
            && ((byte[]) pixels).length == width * height * 3) {
         pixels = rgbToBgra((byte[]) pixels);
      }
      Metadata metadata = null;
      if (stored.metadataJson != null) {
         try {
            metadata = DefaultMetadata.fromPropertyMap(
                  NonPropertyMapJSONFormats.metadata().fromJSON(stored.metadataJson));
         } catch (IOException | RuntimeException e) {
            ReportingUtils.logError(e, "Failed to read metadata of the image at " + coords);
         }
      }
      return new DefaultImage(pixels, width, height, bytesPerPixel, numComponents,
            normalized, metadata);
   }

   /**
    * Converts interleaved RGB samples, as stored in the file, to the 4 bytes per pixel (blue,
    * green, red, unused) that Micro-Manager uses.
    */
   private static byte[] rgbToBgra(byte[] rgb) {
      int numPixels = rgb.length / 3;
      byte[] bgra = new byte[numPixels * 4];
      for (int i = 0; i < numPixels; i++) {
         bgra[4 * i] = rgb[3 * i + 2];
         bgra[4 * i + 1] = rgb[3 * i + 1];
         bgra[4 * i + 2] = rgb[3 * i];
      }
      return bgra;
   }

   @Override
   public synchronized boolean hasImage(Coords coords) {
      if (coords == null) {
         return false;
      }
      Coords normalized = normalize(coords);
      return normalized != null && coords_.contains(normalized);
   }

   @Override
   public Image getAnyImage() {
      Coords first;
      synchronized (this) {
         first = firstCoords_;
      }
      if (first == null) {
         return null;
      }
      try {
         return getImage(first);
      } catch (IOException e) {
         ReportingUtils.logError(e, "Failed to read an image from " + dir_);
         return null;
      }
   }

   @Override
   public synchronized Iterable<Coords> getUnorderedImageCoords() {
      return new ArrayList<>(coords_);
   }

   @Override
   public List<Image> getImagesMatching(Coords coords) throws IOException {
      List<Coords> matches = new ArrayList<>();
      synchronized (this) {
         for (Coords candidate : coords_) {
            boolean isMatch = true;
            for (String axis : coords.getAxes()) {
               if (candidate.getIndex(axis) != coords.getIndex(axis)) {
                  isMatch = false;
                  break;
               }
            }
            if (isMatch) {
               matches.add(candidate);
            }
         }
      }
      return getImages(matches);
   }

   @Override
   public List<Image> getImagesIgnoringAxes(Coords coords, String... ignoreTheseAxes)
         throws IOException {
      List<Coords> matches = new ArrayList<>();
      synchronized (this) {
         Coords normalized = normalize(coords.copyRemovingAxes(ignoreTheseAxes));
         if (normalized == null) {
            return new ArrayList<>();
         }
         Coords target = normalized.copyRemovingAxes(ignoreTheseAxes);
         if (ignoreTheseAxes.length == 1 && Coords.CHANNEL.equals(ignoreTheseAxes[0])) {
            // By far the most common request (it is made for every display update), so it
            // is served from an index.
            List<Coords> sameButChannel = coordsByNonChannel_.get(target);
            if (sameButChannel != null) {
               matches.addAll(sameButChannel);
            }
         } else {
            for (Coords candidate : coords_) {
               if (candidate.copyRemovingAxes(ignoreTheseAxes).equals(target)) {
                  matches.add(candidate);
               }
            }
         }
      }
      return getImages(matches);
   }

   private List<Image> getImages(List<Coords> coordsList) throws IOException {
      List<Image> result = new ArrayList<>(coordsList.size());
      for (Coords coords : coordsList) {
         Image image = getImage(coords);
         if (image != null) {
            result.add(image);
         }
      }
      return result;
   }

   @Override
   public synchronized int getMaxIndex(String axis) {
      Integer max = maxIndices_.get(axis);
      return max == null ? -1 : max;
   }

   @Override
   public synchronized List<String> getAxes() {
      return new ArrayList<>(mmAxes_);
   }

   @Override
   public synchronized Coords getMaxIndices() {
      Coords.Builder builder = Coordinates.builder();
      for (String axis : mmAxes_) {
         Integer max = maxIndices_.get(axis);
         builder.index(axis, max == null ? -1 : max);
      }
      return builder.build();
   }

   @Override
   public synchronized SummaryMetadata getSummaryMetadata() {
      return summary_;
   }

   @Override
   public synchronized int getNumImages() {
      return coords_.size();
   }

   // ---------------------------------------------------------------------------------------
   // Helpers for the format specific subclasses
   // ---------------------------------------------------------------------------------------

   /**
    * Returns whether the given file contains the text, without interpreting the file.
    */
   static boolean fileContains(File file, String text) {
      try {
         return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)
               .contains(text);
      } catch (IOException e) {
         return false;
      }
   }

   /**
    * Returns the axes in {@code axes} that are not one of the four standard Micro-Manager axes.
    */
   static Set<String> nonStandardAxes(List<String> axes) {
      Set<String> result = new HashSet<>(axes);
      result.removeAll(Arrays.asList(Coords.TIME_POINT, Coords.CHANNEL, Coords.Z_SLICE,
            Coords.STAGE_POSITION));
      return result;
   }
}
