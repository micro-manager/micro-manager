///////////////////////////////////////////////////////////////////////////////
//PROJECT:       Micro-Manager
//SUBSYSTEM:     Multipage TIFF
//-----------------------------------------------------------------------------
//
// COPYRIGHT:    University of California, San Francisco, 2012-2015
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
//

package org.micromanager.data.internal.multipagetiff;

import com.google.common.eventbus.Subscribe;
import ij.ImageJ;
import java.awt.Component;
import java.awt.GraphicsEnvironment;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import org.micromanager.data.Coords;
import org.micromanager.data.DataProvider;
import org.micromanager.data.DataProviderHasNewSummaryMetadataEvent;
import org.micromanager.data.Datastore;
import org.micromanager.data.Image;
import org.micromanager.data.Storage;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.data.internal.DefaultCoords;
import org.micromanager.data.internal.DefaultDatastore;
import org.micromanager.data.internal.DefaultImage;
import org.micromanager.data.internal.DefaultSummaryMetadata;
import org.micromanager.data.internal.ImageSizeChecker;
import org.micromanager.display.DataViewer;
import org.micromanager.display.DisplaySettings;
import org.micromanager.internal.MMStudio;
import org.micromanager.internal.propertymap.NonPropertyMapJSONFormats;
import org.micromanager.internal.utils.MMException;
import org.micromanager.internal.utils.ProgressBar;
import org.micromanager.internal.utils.ReportingUtils;
import org.micromanager.internal.utils.ThreadFactoryFactory;


/**
 * This class provides image storage in the form of a single TIFF file that
 * contains all image data in the dataset.
 * Adapted from the TaggedImageStorageMultipageTiff module.
 * TODO: The org.micromanager.data package should not depend on internal code
 * (or any code outside of the package) so that it can be re-used elsewhere.
 */
public final class StorageMultipageTiff implements Storage {
   private static final String SHOULD_GENERATE_METADATA_FILE =
         "generate a metadata file when saving datasets as multipage TIFF files";
   private static final String SHOULD_USE_SEPARATE_FILES_FOR_POSITIONS =
         "generate a separate multipage TIFF file for each stage position";
   private static final HashSet<String> ALLOWED_AXES = new HashSet<>(
         Arrays.asList(Coords.CHANNEL, Coords.T, Coords.Z,
               Coords.STAGE_POSITION));

   private final DefaultDatastore store_;
   private final Component parent_;
   private DefaultSummaryMetadata summaryMetadata_ = (new DefaultSummaryMetadata.Builder()).build();
   private String summaryMetadataString_ = NonPropertyMapJSONFormats
         .summaryMetadata().toJSON(summaryMetadata_.toPropertyMap());
   private boolean amInWriteMode_;
   private int lastFrameOpenedDataSet_ = -1;
   private final String directory_;
   private final boolean separateMetadataFile_;
   private boolean splitByXYPosition_ = true;
   private volatile boolean finished_ = false;
   private OMEMetadata omeMetadata_;
   private int lastFrame_ = 0;
   private int lastAcquiredPosition_ = 0;
   private ThreadPoolExecutor writingExecutor_;
   private Image firstImage_;

   // Images that are currently being written. We keep them around until
   // writing completes, so that calls to getImage() mid-write can access
   // complete data rather than risking a call to
   // MultipageTiffReader.readImage().
   private final ConcurrentHashMap<Coords, Image> coordsToPendingImage_ =
         new ConcurrentHashMap<>();

   // Map of position indices to objects associated with each
   private HashMap<Integer, FileSet> positionToFileSet_;

   // Map of image Coords to files
   private Map<Coords, MultipageTiffReader> coordsToReader_;
   private MultipageTiffReader lastReader_;
   private Map<Coords, List<Coords>> coordsIndexedMissingC_;
   // Cache the axes that are in use
   private final Set<String> axesInUse_;
   // Keeps track of our maximum extent along each axis.
   private Coords maxIndices_;


   public StorageMultipageTiff(Component parent, Datastore store, String dir,
                               Boolean amInWriteMode)
         throws IOException {
      this(parent, store, dir, amInWriteMode, getShouldGenerateMetadataFile(),
            getShouldSplitPositions());
   }

   /**
    * Constructor that doesn't make reference to MMStudio so it can be used
    * independently of MM GUI.
    *
    * @param parent                    GUI element on top of which a ProgressBar
    *                                  (or other things) can be displayed
    * @param store                     Datastore to be saved
    * @param dir                       Directory in which to store the data
    * @param amInWriteMode             whether or not we are also writing data
    * @param separateMDFile            Whether or not to write a separate file with the MM metadata
    * @param separateFilesForPositions If true, will store positions in separate files,
    *                                  otherwise all data will go into a single file
    * @throws java.io.IOException can happen
    */
   public StorageMultipageTiff(Component parent, Datastore store, String dir,
                               boolean amInWriteMode, boolean separateMDFile,
                               boolean separateFilesForPositions) throws IOException {
      store_ = (DefaultDatastore) store;
      parent_ = parent;
      // We must be notified of changes in the Datastore before everyone else,
      // so that others can read those changes out of the Datastore later.
      store_.registerForEvents(this, 0);
      separateMetadataFile_ = separateMDFile;
      splitByXYPosition_ = separateFilesForPositions;

      amInWriteMode_ = amInWriteMode;
      directory_ = dir;
      store_.setSavePath(directory_);
      store_.setName(new File(directory_).getName());
      coordsToReader_ = new HashMap<>();
      axesInUse_ = new TreeSet<>();

      if (amInWriteMode_) {
         positionToFileSet_ = new HashMap<>();
         // Create the directory now, even though we have nothing to write to
         // it, so we can detect e.g. permissions errors that would cause
         // problems later.
         File dirFile = new File(directory_);
         if (dirFile.exists()) {
            // No overwriting existing datastores.
            throw new IOException("Data at " + dirFile + " already exists");
         }
         dirFile.mkdirs();
         if (!dirFile.canWrite()) {
            throw new IOException("Insufficient permission to write to " + dirFile);
         }
      } else {
         openExistingDataSet();
      }
   }

   /**
    * Signals the arrival of new Summary Metadata.
    *
    * @param event contains a link to the new summary Metadata
    */
   @Subscribe
   public void onNewSummaryMetadata(DataProviderHasNewSummaryMetadataEvent event) {
      try {
         setSummaryMetadata(event.getSummaryMetadata());
      } catch (Exception e) {
         ReportingUtils.logError(e, "Error setting new summary metadata");
      }
   }

   public ThreadPoolExecutor getWritingExecutor() {
      return writingExecutor_;
   }

   /**
    * Indicator of Acquisition order.  This function is difficult to name.
    * "First" means that the axis comes before another axis in the ordered axes
    * list.  Note, however, that the list of ordered axes is exactly the inverse
    * of the Acquisition Order as presented to the user.
    *
    * @return true if slices come before channels in the list of ordered axis
    */
   boolean slicesFirst() {
      List<String> orderList = summaryMetadata_.getOrderedAxes();
      if (orderList == null) {
         // HACK: default to true.
         return true;
      }
      int sliceIndex = orderList.indexOf(Coords.Z);
      int channelIndex = orderList.indexOf(Coords.CHANNEL);
      return (sliceIndex < channelIndex);
   }

   /**
    * Indicator of Acquisition order.  This function is difficult to name.
    * "First" means that the axis comes before another axis in the ordered axes
    * list.  Note, however, that the list of ordered axes is exactly the inverse
    * of the Acquisition Order as presented to the user.
    *
    * @return true if time comes before positions in the list of ordered axis
    */
   boolean timeFirst() {
      List<String> orderList = summaryMetadata_.getOrderedAxes();
      if (orderList == null) {
         // HACK: default to false.
         return false;
      }
      int timeIndex = orderList.indexOf(Coords.T);
      int positionIndex = orderList.indexOf(Coords.STAGE_POSITION);
      return (timeIndex < positionIndex);
   }

   private void openExistingDataSet() {
      //Need to throw error if file not found
      MultipageTiffReader reader = null;
      File dir = new File(directory_);

      // Allow operation in headless mode.
      File[] listFiles = dir.listFiles();
      ProgressBar progressBar = null;
      if (!GraphicsEnvironment.isHeadless() && listFiles != null) {
         progressBar = new ProgressBar(parent_, "Reading " + directory_, 0,
               listFiles.length);
      }
      int numRead = 0;
      if (progressBar != null) {
         progressBar.setProgress(0);
      }
      if (listFiles != null) {
         for (File f : listFiles) {
            // Heuristics to only read tiff files, and not files created by the
            // OS (starting with "._")
            String fileName = f.getName();
            if (fileName.endsWith(".tif") || fileName.endsWith(".TIF")) {
               if (!fileName.startsWith("._")) {
                  reader = loadFile(f);
               }
            }
            numRead++;
            final int nr = numRead;
            if (progressBar != null) {
               progressBar.setProgress(nr);
            }
         }
      }
      if (progressBar != null) {
         final ProgressBar tmpBar = progressBar;
         SwingUtilities.invokeLater(() -> {
            tmpBar.setVisible(false);
         });
      }

      if (reader != null) {
         // TODO: coercing to DefaultSummaryMetadata here to match method
         // signature; see our setSummaryMetadata methods for more info.
         setSummaryMetadata((DefaultSummaryMetadata) reader.getSummaryMetadata(), true);
      }

   }

   private MultipageTiffReader loadFile(File f) {
      MultipageTiffReader reader = null;
      try {
         try {
            reader = new MultipageTiffReader(this, f);
         } catch (InvalidIndexMapException e) {
            // Prompt to repair it.
            int choice = JOptionPane.showConfirmDialog(null,
                  "This file cannot be opened because it appears to have \n"
                        + "been improperly saved. Would you like Micro-Manger to attempt "
                        + "to fix it?",
                  "Micro-Manager", JOptionPane.YES_NO_OPTION);
            if (choice != JOptionPane.YES_OPTION) {
               return null;
            }
            // Attempt to repair it. This constructor automatically invokes
            // the fixIndexMap method (and is the only constructor that
            // opens files in read/write mode).
            reader = new MultipageTiffReader(f);
            reader.close();
            // Open the file normally.
            reader = new MultipageTiffReader(this, f);
         }
         Set<Coords> readerCoords = reader.getIndexKeys();
         if (readerCoords != null) {
            coordsIndexedMissingC_ = new HashMap<>();
            for (Coords coords : readerCoords) {
               coordsToReader_.put(coords, reader);
               axesInUse_.addAll(coords.getAxes());
               final Coords coordsNoC = coords.copyRemovingAxes(Coords.C);
               if (!coordsIndexedMissingC_.containsKey(coordsNoC)) {
                  coordsIndexedMissingC_.put(coordsNoC, new ArrayList<>(ALLOWED_AXES.size()));
               }
               coordsIndexedMissingC_.get(coordsNoC).add(coords);
               lastFrameOpenedDataSet_ = Math.max(coords.getT(),
                     lastFrameOpenedDataSet_);
               if (firstImage_ == null) {
                  firstImage_ = reader.readImage(coords);
               }
            }
         }
      } catch (IOException ex) {
         ReportingUtils.showError(ex, "There was an error reading the file: " + f.toString());
      }
      return reader;
   }

   @Override
   public void putImage(Image newImage) {
      DefaultImage image = (DefaultImage) newImage;
      // Require images to only have time/channel/z/position axes.
      for (String axis : image.getCoords().getAxes()) {
         axesInUse_.add(axis);
         if (!ALLOWED_AXES.contains(axis)) {
            ReportingUtils.showError(
                  "Multipage TIFF storage cannot handle images with axis \""
                        + axis + "\". Allowed axes are " + ALLOWED_AXES);
            return;
         }
      }
      if (firstImage_ == null) {
         firstImage_ = image;
         ImageSizeChecker.checkImageSizeInSummary(summaryMetadata_, image);
      } else {
         ImageSizeChecker.checkImageSizes(firstImage_, image);
      }

      try {
         writeImage(image, false);
      } catch (MMException | InterruptedException | ExecutionException | IOException e) {
         ReportingUtils.showError(e, "Failed to write image at " + image.getCoords());
      }
      // index the coords
      Coords coordsNoC = image.getCoords().copyRemovingAxes(Coords.C);
      if (!coordsIndexedMissingC_.containsKey(coordsNoC)) {
         coordsIndexedMissingC_.put(coordsNoC, new ArrayList<>(ALLOWED_AXES.size()));
      }
      coordsIndexedMissingC_.get(coordsNoC).add(image.getCoords());
   }

   @Override
   public void freeze() {
      finished();
   }

   private void writeImage(DefaultImage image, boolean waitForWritingToFinish)
         throws MMException, InterruptedException, ExecutionException, IOException {
      writeImage(image);
      if (waitForWritingToFinish) {
         Future<?> f = writingExecutor_.submit(() -> {
         });
         f.get();
      }
   }

   /**
    * This method is a wrapper around startWritingTask, that primarily concerns
    * itself with ensuring that coordsToPendingImage_ is kept up-to-date. That
    * structure, in turn, ensures that we do not have to rely on
    * MultipageTiffReader.readImage() returning a coherent (i.e.
    * finished-writing) image if our getImage() method is called before writing
    * is completed.
    */
   private void writeImage(DefaultImage image) throws MMException, IOException {
      if (!amInWriteMode_) {
         ReportingUtils.showError("Tried to write image to a finished data set");
         throw new MMException("This ImageFileManager is read-only.");
      }

      final Coords coords = image.getCoords();
      synchronized (coordsToPendingImage_) {
         coordsToPendingImage_.put(coords, image);
      }

      startWritingTask(image);

      writingExecutor_.submit(() -> {
         synchronized (coordsToPendingImage_) {
            coordsToPendingImage_.remove(coords);
         }
      });
   }

   /**
    * This method handles starting the process of writing images (which means
    * that it ultimately submits a task to writingExecutor_).
    */
   private void startWritingTask(DefaultImage image) throws MMException, IOException {
      // Update maxIndices_
      if (maxIndices_ == null) {
         maxIndices_ = image.getCoords().copyBuilder().build();
      } else {
         for (String axis : image.getCoords().getAxes()) {
            int pos = image.getCoords().getIndex(axis);
            if (pos > maxIndices_.getIndex(axis)) {
               maxIndices_ = maxIndices_.copyBuilder().index(axis, pos).build();
            }
         }
      }

      // initialize writing executor
      if (writingExecutor_ == null) {
         writingExecutor_ = new ThreadPoolExecutor(1, 1, 0,
               TimeUnit.NANOSECONDS,
               new LinkedBlockingQueue<>(),
               ThreadFactoryFactory.createThreadFactory("StorageMultiPageTiff"));
      }
      int fileSetIndex = 0;
      if (splitByXYPosition_) {
         fileSetIndex = image.getCoords().getStagePosition();
         if (fileSetIndex == -1) {
            // No position axis, so just default to 0.
            fileSetIndex = 0;
         }
      }

      if (omeMetadata_ == null) {
         omeMetadata_ = new OMEMetadata(this);
      }

      if (!positionToFileSet_.containsKey(fileSetIndex)) {
         positionToFileSet_.put(fileSetIndex,
               new FileSet(image, this, omeMetadata_,
                     splitByXYPosition_, separateMetadataFile_));
      }
      FileSet set = positionToFileSet_.get(fileSetIndex);

      try {
         set.writeImage(image);
         Coords coords = image.getCoords();
         coordsToReader_.put(coords, set.getCurrentReader());
      } catch (IOException ex) {
         ReportingUtils.showError(ex, "Failed to write image to file.");
      }

      int frame = image.getCoords().getTimePoint();
      lastFrameOpenedDataSet_ = Math.max(frame, lastFrameOpenedDataSet_);

   }

   public Set<Coords> imageKeys() {
      return coordsToReader_.keySet();
   }

   /**
    * Call this function when no more images are expected
    * Finishes writing the metadata file and closes it.
    * After calling this function, the imagestorage is read-only
    */
   public synchronized void finished() {
      if (finished_) {
         return;
      }
      amInWriteMode_ = false;
      if (positionToFileSet_ == null) {
         // Nothing to be done.
         finished_ = true;
         return;
      }
      if (omeMetadata_ == null) {
         // No image was ever written (for instance, because a pipeline
         // processor consumed all images without passing them on), so there
         // are no files to finish. Remove the directory we created in the
         // constructor. File.delete() only succeeds if it is still empty.
         boolean removed = new File(directory_).delete();
         ReportingUtils.logMessage("No images were written to " + directory_
               + (removed ? "; removed the empty directory." : "; nothing to finish."));
         store_.unregisterForEvents(this);
         finished_ = true;
         return;
      }
      ProgressBar progressBar = null;
      if (!GraphicsEnvironment.isHeadless()) {
         progressBar = new ProgressBar(parent_,
                 "Important: do not close Micro-Manager until files are finished writing.",
                 0, positionToFileSet_.size());
      }
      try {
         int count = 0;
         if (progressBar != null) {
            progressBar.setProgress(count);
         }
         for (FileSet p : positionToFileSet_.values()) {
            p.finishAbortedAcqIfNeeded();
         }

         try {
            //fill in missing tiffdata tags for OME meteadata--needed for
            //acquisitions in which z and t arent the same for every channel
            for (int p = 0; p <= lastAcquiredPosition_; p++) {
               //set sizeT in case of aborted acq
               int currentFrame = positionToFileSet_.get(
                     splitByXYPosition_ ? p : 0).getCurrentFrame();
               omeMetadata_.setNumFrames(p, currentFrame + 1);
               omeMetadata_.fillInMissingTiffDatas(lastAcquiredFrame(), p);
            }
         } catch (Exception e) {
            //don't want errors in this code to trip up correct file finishing
            ReportingUtils.logError("Couldn't fill in missing frames in OME");
         }

         //figure out where the full string of OME metadata can be stored 
         String fullOMEXMLMetadata = omeMetadata_.toString();
         int length = fullOMEXMLMetadata.length();
         String uuid = null;
         String filename = null;
         FileSet master = null;
         String ijDescription = getIJDescriptionString();
         for (FileSet p : positionToFileSet_.values()) {
            if (p.hasSpaceForFullOMEXML(length)) {
               uuid = p.getCurrentUUID();
               filename = p.getCurrentFilename();
               p.finished(fullOMEXMLMetadata, ijDescription);
               master = p;
               break;
            }
         }

         if (uuid == null) {
            //in the rare case that no files have extra space to fit the full
            //block of OME XML, generate a file specifically for holding it
            //that all other files can point to simplest way to do this is to
            //make a .ome text file
            filename = "OMEXMLMetadata.ome";
            uuid = "urn:uuid:" + UUID.randomUUID();
            PrintWriter pw = new PrintWriter(directory_ + File.separator + filename);
            pw.print(fullOMEXMLMetadata);
            pw.close();
         }

         String partialOME = OMEMetadata.getOMEStringPointerToMasterFile(filename, uuid);

         for (FileSet p : positionToFileSet_.values()) {
            if (p == master) {
               continue;
            }
            p.finished(partialOME, ijDescription);
            count++;
            if (progressBar != null) {
               progressBar.setProgress(count);
            }
         }
         // shut down writing executor--pause here until all tasks have finished
         // writing so that no attempt is made to close the dataset (and thus
         // the FileChannel) before everything has finished writing make sure
         // all images have finished writing if they are on separate thread
         if (writingExecutor_ != null && !writingExecutor_.isShutdown()) {
            writingExecutor_.shutdown();
            try {
               // Wait for tasks to finish.
               int i = 0;
               while (!writingExecutor_.awaitTermination(4, TimeUnit.SECONDS)) {
                  ReportingUtils.logMessage(
                        "Waiting for image stack to finish writing (" + i + ")...");
                  i++;
               }
            } catch (InterruptedException e) {
               ReportingUtils.logError("File finishing thread interrupted");
               Thread.interrupted();
            }
         }
      } catch (IOException ex) {
         ReportingUtils.logError(ex);
      } finally {
         if (progressBar != null) {
            final ProgressBar pb = progressBar;
            SwingUtilities.invokeLater(() -> pb.setVisible(false));
         }
         // release resources
         omeMetadata_ = null;
         store_.unregisterForEvents(this);
      }
      finished_ = true;
   }

   public boolean isFinished() {
      return !amInWriteMode_;
   }

   public void setSummaryMetadata(SummaryMetadata summary) {
      setSummaryMetadata((DefaultSummaryMetadata) summary, false);
   }

   private void setSummaryMetadata(DefaultSummaryMetadata summary,
                                   boolean showProgress) {
      summaryMetadata_ = summary;
      summaryMetadataString_ = NonPropertyMapJSONFormats.summaryMetadata()
            .toJSON(summary.toPropertyMap());

      // setSummaryMetadata must be called before adding images to the store, so use this moment
      // to smartly initialize several HashMaps
      Coords dims = summaryMetadata_.getIntendedDimensions();
      int nrImagesNoC = 1;
      for (String axis : dims.getAxes()) {
         if (!axis.equals(Coords.CHANNEL)) {
            nrImagesNoC *= dims.getIndex(axis);
         }
      }
      coordsIndexedMissingC_ = new HashMap<>(nrImagesNoC);

      // TODO: under what circumstances can coordsToReader_ already contain data?
      Map<Coords, MultipageTiffReader> oldImageMap = coordsToReader_;
      coordsToReader_ = new HashMap<>();
      if (showProgress && !GraphicsEnvironment.isHeadless()) {
         ProgressBar progressBar = new ProgressBar(parent_,
               "Building image location map", 0, oldImageMap.keySet().size());
         progressBar.setProgress(0);
         progressBar.setVisible(true);
         int i = 1;
         for (Coords coords : oldImageMap.keySet()) {
            coordsToReader_.put(coords, oldImageMap.get(coords));
            progressBar.setProgress(i);
            i++;
         }
         SwingUtilities.invokeLater(() -> {
            progressBar.setVisible(false);
         });
      } else {
         coordsToReader_.putAll(oldImageMap);
      }
   }

   /**
    * This function provides the ImageJ "Properties" information when opening
    * in ImageJ/Fiji.
    * It also defines the image order when creating Hyperstacks from sequences
    * of images.
    *
    * @return ImageJ Properties information.
    */
   private String getIJDescriptionString() {
      StringBuilder sb = new StringBuilder();
      sb.append("ImageJ=" + ImageJ.VERSION + "\n");
      // ImageJ opens each 16-bit RGB image as three 16-bit channels
      boolean rgb48 = firstImage_ != null && firstImage_.getNumComponents() == 3
            && firstImage_.getBytesPerComponent() == 2;
      int numChannels = getIntendedSize(Coords.CHANNEL) * (rgb48 ? 3 : 1);
      int numFrames = getIntendedSize(Coords.TIME_POINT);
      int numSlices = getIntendedSize(Coords.Z_SLICE);
      if (numChannels > 1) {
         sb.append("channels=").append(numChannels).append("\n");
      }
      if (numSlices > 1) {
         sb.append("slices=").append(numSlices).append("\n");
      }
      if (numFrames > 1) {
         sb.append("frames=").append(numFrames).append("\n");
      }
      if (numFrames > 1 || numSlices > 1 || numChannels > 1) {
         sb.append("hyperstack=true\n");

         // ImageJ currently defaults to XYCZT order, and there is support for
         // indicating XYZCT instead if the description has "order=zct".
         // ImageJ ignores all other "order= " variants.

         if (!rgb48 && numChannels > 1 && numSlices > 1 && slicesFirst()) {
            sb.append("order=zct\n");
         }
      }

      //cm so calibration unit is consistent with units used in Tiff tags
      sb.append("unit=um\n");
      if (numSlices > 1) {
         double zStepUm = 0.0;
         if (getSummaryMetadata().getZStepUm() != null) {
            zStepUm = getSummaryMetadata().getZStepUm();
         }
         sb.append("spacing=").append(zStepUm).append("\n");
      }
      // write single channel contrast settings or display mode if multi channel
      // it would be nice to have the display settings of the current viewer,
      // but we don't, and do not want to couple Display Settings to Data storage,
      // so come up with reasonable defaults
      // DisplaySettings settings = DefaultDisplaySettings.builder().build();
      DisplaySettings settings = getDisplaySettings();

      if (rgb48) {
         sb.append("mode=composite\n");
      } else if (numChannels == 1) {
         sb.append("mode=gray\n");
         if (settings != null) {
            sb.append("min=").append(settings.getSafeContrastMin(0, 0, 0)).append("\n");
            sb.append("max=").append(settings.getSafeContrastMax(0, 0, 0)).append("\n");
         }
      } else {
         // multiple channels?  go for composite display
         if (settings != null) {
            DisplaySettings.ColorMode mode = settings.getChannelColorMode();
            if (null != mode) {
               switch (mode) {
                  case COMPOSITE:
                     sb.append("mode=composite\n");
                     break;
                  case COLOR:
                     sb.append("mode=color\n");
                     break;
                  case GRAYSCALE:
                     sb.append("mode=gray\n");
                     break;
                  default:
                     break;
               }
            }
         } else {
            sb.append("mode=composite\n");
         }
      }


      sb.append((char) 0);
      return new String(sb);
   }

   /**
    * Since we do no longer want to pass through DisplaySettings to the saving code,
    * but still need access to the, to enable saving metadata used by 3rdparty
    * applications (such as ImageJ/Fiji) to display the data the same way we
    * did in MM, we need some ugly heuristics to figure out what DisplaySettings
    * were used.
    *
    * @return DisplaySettings of a DataViewer that used this store for data, or
    *         null when no such DataViewer was found.
    */
   DisplaySettings getDisplaySettings() {
      MMStudio studio = MMStudio.getInstance();
      if (studio == null) {
         return null;
      }
      DataViewer activeDataViewer = studio.displays().getActiveDataViewer();
      try {
         if (activeDataViewer != null && isViewingOurStore(activeDataViewer)) {

            return activeDataViewer.getDisplaySettings();
         } else {
            List<DataViewer> allDataViewers = studio.displays().getAllDataViewers();
            for (DataViewer dv : allDataViewers) {
               if (dv != null && isViewingOurStore(dv)) {
                  return dv.getDisplaySettings();
               }
            }
         }
      } catch (IOException ioe) {
         // TODO, handle nicely
      }
      return null;
   }

   /**
    * We can not simply test if the viewer's store is the same as ours,
    * since we may be saving a "copy" (i.e., saving a RAMM data set on disk)
    * This is bad, but seems to work alright for now.
    */
   private boolean isViewingOurStore(DataViewer dv) throws IOException {
      DataProvider dp = dv.getDataProvider();
      if (dp != null) {
         Image dpImg = dp.getAnyImage();
         Image ourImg = store_.getAnyImage();
         if (dpImg == null || ourImg == null) {
            return false;
         }
         if (dpImg.getWidth() != ourImg.getWidth()
               || dpImg.getHeight() != ourImg.getHeight()
               || dpImg.getBytesPerPixel() != ourImg.getBytesPerPixel()) {
            return false;
         }
         if (dp.getAxes().size() != store_.getAxes().size()) {
            return false;
         }
         for (String axis : dp.getAxes()) {
            if (store_.getNextIndex(axis) != dp.getNextIndex(axis)) {
               return false;
            }
         }
         return true;

      }
      return false;
   }

   @Override
   public SummaryMetadata getSummaryMetadata() {
      return summaryMetadata_;
   }

   public String getSummaryMetadataString() {
      return summaryMetadataString_;
   }

   public boolean getSplitByStagePosition() {
      return splitByXYPosition_;
   }

   public String getDiskLocation() {
      return directory_;
   }

   /**
    * Provides index of the last acquired frame.
    *
    * @return Index of last acquired frame.
    */
   public int lastAcquiredFrame() {
      if (amInWriteMode_) {
         return lastFrame_;
      } else {
         return lastFrameOpenedDataSet_;
      }
   }

   public void updateLastFrame(int frame) {
      lastFrame_ = Math.max(frame, lastFrame_);
   }

   public void updateLastPosition(int pos) {
      lastAcquiredPosition_ = Math.max(pos, lastAcquiredPosition_);
   }

   /**
    * Provides size of the dataset in bytes.
    *
    * @return Size of the dataset in bytes.
    */
   public long getDataSetSize() {
      File dir = new File(directory_);
      List<File> list = new LinkedList<>();
      for (File f : dir.listFiles()) {
         if (f.isDirectory()) {
            for (File fi : f.listFiles()) {
               list.add(f);
            }
         } else {
            list.add(f);
         }
      }
      long size = 0;
      for (File f : list) {
         size += f.length();
      }
      return size;
   }

   @Override
   public int getNumImages() {
      return coordsToReader_.keySet().size();
   }

   @Override
   public Coords getMaxIndices() {
      // TODO: this method is pretty poorly-implemented at current.
      if (maxIndices_ == null) {
         // Calculate max indices by examining all registered Readers.
         HashMap<String, Integer> maxIndices = new HashMap<>();
         for (Coords coords : coordsToReader_.keySet()) {
            for (String axis : coords.getAxes()) {
               if (!maxIndices.containsKey(axis)
                     || coords.getIndex(axis) > maxIndices.get(axis)) {
                  maxIndices.put(axis, coords.getIndex(axis));
               }
            }
         }
         DefaultCoords.Builder builder = new DefaultCoords.Builder();
         for (String axis : maxIndices.keySet()) {
            builder.index(axis, maxIndices.get(axis));
         }
         maxIndices_ = builder.build();
      }
      return maxIndices_;
   }

   /**
    * TODO: Check that summaryMetadata is a reliable source for this information.
    */
   @Override
   public List<String> getAxes() {
      return summaryMetadata_.getOrderedAxes();
   }

   @Override
   public int getMaxIndex(String axis) {
      if (!getAxes().contains(axis)) {
         return -1;
      }

      int maxIndex = 0;
      for (Coords coords : coordsToReader_.keySet()) {
         if (coords.getIndex(axis) > maxIndex) {
            maxIndex = coords.getIndex(axis);
         }
      }
      return maxIndex;
   }

   // Convenience function.
   public int getAxisLength(String axis) {
      return getMaxIndex(axis) + 1;
   }

   /**
    * Provides the expected highest index minus one for a given axis.
    *
    * @param axis Axis for which we like to know the expected size
    * @return Expected highest index minus one for the given axis.
    */
   public Integer getIntendedSize(String axis) {
      if (summaryMetadata_.getIntendedDimensions() == null) {
         // Return the current size instead.
         return getAxisLength(axis);
      }
      // The SummaryMetadata will return -1 for axes that are not present, but
      // all of our uses of this method require a minimum size of 1.
      return Math.max(summaryMetadata_.getIntendedDimensions().getIndex(axis),
            1);
   }

   public Datastore getDatastore() {
      return store_;
   }

   @Override
   public List<Image> getImagesMatching(Coords coords) {
      List<String> ignoredAxes = new ArrayList<>();
      for (String axis : axesInUse_) {
         if (!coords.getAxes().contains(axis)) {
            ignoredAxes.add(axis);
         }
      }
      try {
         return getImagesIgnoringAxes(coords, ignoredAxes.toArray(new String[0]));
      } catch (IOException ex) {
         ReportingUtils.logError(ex, "Failed to read image at " + coords);
         return null;
      }
   }

   // NOTE: getImagesIgnoringAxes() calls readImage() directly on each reader, bypassing
   // getImage() and therefore never calling pause(). This means the display (which uses
   // this method to fetch all channels at once) never triggers the write-mode reader
   // NullPointerException described in getImage() above.
   @Override
   public List<Image> getImagesIgnoringAxes(Coords coords, String... ignoreTheseAxes)
         throws IOException {
      // Keyed by Coords: an image that is still being written is present both
      // in coordsToPendingImage_ and in coordsToReader_.  Those are different
      // Image objects, so without this the same image would be returned twice.
      Map<Coords, Image> result = new HashMap<>();
      synchronized (coordsToPendingImage_) {
         for (Coords imageCoords : coordsToPendingImage_.keySet()) {
            if (coords.equals(imageCoords.copyRemovingAxes(ignoreTheseAxes))) {
               result.put(imageCoords, coordsToPendingImage_.get(imageCoords));
            }
         }
      }
      // Optimization: traversing large HashMaps is costly, so avoid that when there is no need
      // without this, there is noticeable slowdown for one axis data > ~10,000 images.
      // An alternative optimization approach is to keep collections of coords
      // for all possible ignoredAxes.  There is more upfront work involved but may be
      // needed for fast multi-camera imaging.
      boolean haveIgnoredAxes = false;
      for (String axis : ignoreTheseAxes) {
         if (axesInUse_.contains(axis)) {
            haveIgnoredAxes = true;
            break;
         }
      }
      if (!haveIgnoredAxes) {
         if (!result.containsKey(coords)) {
            result.put(coords, coordsToReader_.get(coords).readImage(coords));
         }
      } else {
         // special case: if the ignored axis is C, use a special index to find the Coords
         // otherwise, the search will be very expensive (which will  be the case for other
         // axes) and result in noticaeble slowodwns with large datasetsz
         if (ignoreTheseAxes[0].equals(Coords.CHANNEL)
               && coordsIndexedMissingC_.containsKey(coords)) {
            for (Coords tmpCoords : coordsIndexedMissingC_.get(coords)) {
               if (!result.containsKey(tmpCoords)) {
                  result.put(tmpCoords,
                        coordsToReader_.get(tmpCoords).readImage(tmpCoords));
               }
            }
         } else {
            // Brute force it.  This will be slow with large data sets
            // Note that coordsToReader_ can be modified at the same time,
            // catch ConcurrentModificationException rather than incur the cost
            // of a lock that could slow down insertions
            try {
               for (Coords imageCoords : coordsToReader_.keySet()) {
                  if (!result.containsKey(imageCoords)
                        && coords.equals(imageCoords.copyRemovingAxes(ignoreTheseAxes))) {
                     try {
                        result.put(imageCoords,
                              coordsToReader_.get(imageCoords).readImage(imageCoords));
                     } catch (IOException ex) {
                        ReportingUtils.logError("Failed to read image at " + imageCoords);
                     }
                  }
               }
            } catch (ConcurrentModificationException cme) {
               ReportingUtils.logError(cme, "coordsToReader_ was modified while iterating");
            }
         }
      }
      return new ArrayList<>(result.values());
   }


   @Override
   public Image getImage(Coords coords) {
      synchronized (coordsToPendingImage_) {
         if (coordsToPendingImage_.containsKey(coords)) {
            return coordsToPendingImage_.get(coords);
         }
      }
      if (!coordsToReader_.containsKey(coords)) {
         ReportingUtils.logError("Asked for image at " + coords + " that doesn't exist");
         return null;
      }
      try {
         MultipageTiffReader mptReader = coordsToReader_.get(coords);
         if (!amInWriteMode_ && lastReader_ != null && mptReader != lastReader_) {
            // this could be optional.  Not doing it can result in large memory leaks.
            // After freeze() (amInWriteMode_ == false), write-mode readers have file_ set
            // and can reopen their channel via createFileChannel() after pause(), so it is
            // safe to pause them here just like read-mode readers.
            lastReader_.pause();
         }
         lastReader_ = mptReader;
         return mptReader.readImage(coords);
      } catch (IOException ex) {
         ReportingUtils.logError(ex, "Failed to read image at " + coords);
         return null;
      }
   }

   @Override
   public Image getAnyImage() {
      return firstImage_;
   }

   @Override
   public Iterable<Coords> getUnorderedImageCoords() {
      return coordsToReader_.keySet();
   }

   @Override
   public boolean hasImage(Coords coords) {
      return coordsToPendingImage_.containsKey(coords)
            || coordsToReader_.containsKey(coords);
   }

   /**
    * Remove open file descriptors.
    */
   @Override
   public void close() {
      // For files we wrote ourselves.
      if (positionToFileSet_ != null) {
         for (FileSet fileset : positionToFileSet_.values()) {
            fileset.closeFileDescriptors();
         }
      }
      // For files we read from disk.
      int errorCounter = 0;
      for (MultipageTiffReader reader : coordsToReader_.values()) {
         try {
            reader.close();
         } catch (IOException e) {
            errorCounter++;
            ReportingUtils.logError(e, "Error cleaning up open file descriptor");
            if (errorCounter > 10) {
               ReportingUtils.logError("Too many errors closing file descriptors");
               return;
            }
         }
      }
   }

   public static boolean getShouldGenerateMetadataFile() {
      if (MMStudio.getInstance() != null) {
         return MMStudio.getInstance().profile().getSettings(StorageMultipageTiff.class)
                  .getBoolean(SHOULD_GENERATE_METADATA_FILE, true);
      }
      return true;
   }

   public static void setShouldGenerateMetadataFile(boolean shouldGen) {
      MMStudio.getInstance().profile().getSettings(StorageMultipageTiff.class)
            .putBoolean(SHOULD_GENERATE_METADATA_FILE, shouldGen);
   }

   public static boolean getShouldSplitPositions() {
      if (MMStudio.getInstance() != null) {
         return MMStudio.getInstance().profile().getSettings(StorageMultipageTiff.class)
                  .getBoolean(SHOULD_USE_SEPARATE_FILES_FOR_POSITIONS, true);
      }
      return true;
   }

   public static void setShouldSplitPositions(boolean shouldSplit) {
      MMStudio.getInstance().profile().getSettings(StorageMultipageTiff.class)
            .putBoolean(SHOULD_USE_SEPARATE_FILES_FOR_POSITIONS, shouldSplit);
   }
}
