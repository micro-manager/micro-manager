package org.micromanager.tileddataviewer.internal;

import com.google.common.eventbus.EventBus;
import com.google.common.eventbus.SubscriberExceptionContext;
import com.google.common.eventbus.SubscriberExceptionHandler;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import mmcorej.TaggedImage;
import mmcorej.org.json.JSONArray;
import mmcorej.org.json.JSONException;
import mmcorej.org.json.JSONObject;
import org.micromanager.data.Coordinates;
import org.micromanager.data.Coords;
import org.micromanager.data.DataManager;
import org.micromanager.data.DataProvider;
import org.micromanager.data.DataProviderHasNewImageEvent;
import org.micromanager.data.Image;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.tileddataprovider.TiledDataProviderAPI;
import org.micromanager.tileddataviewer.TiledDataViewerDataProviderAPI;

/**
 * Wraps NDTiffStorage (MultiresNDTiffAPI) as an MM DataProvider.
 *
 * <p>This allows the MM Inspector and other DataProvider consumers to
 * interact with NDTiff datasets that are being displayed through TiledDataViewer.</p>
 */
public final class TiledDataViewerDataProvider implements TiledDataViewerDataProviderAPI {

   private final TiledDataProviderAPI storage_;
   private final DataManager dataManager_;
   private final AxesBridge axesBridge_;
   private static final SubscriberExceptionHandler EVENT_BUS_EXCEPTION_HANDLER =
         (Throwable ex, SubscriberExceptionContext ctx) ->
               System.err.println("TiledDataViewerDataProvider EventBus subscriber threw: "
                     + ex + " [event=" + ctx.getEvent()
                     + ", subscriber=" + ctx.getSubscriber() + "]");

   private final EventBus eventBus_ = new EventBus(EVENT_BUS_EXCEPTION_HANDLER);
   private final String name_;
   private final SummaryMetadata summaryMetadata_;
   // {row, column} of the most recently arrived tile, or null.
   private volatile int[] latestTile_;
   // Image keys per tile, so a tile lookup need not copy and scan the whole key set. Built
   // from the key set on first use, then kept current by newImageArrived(axes).
   private final Map<Long, Set<HashMap<String, Object>>> keysByTile_ = new ConcurrentHashMap<>();
   private volatile boolean tileIndexBuilt_ = false;

   /**
    * Construct a data provider wrapping the given NDTiff storage.
    *
    * @param dataManager the MM DataManager for creating Image and SummaryMetadata objects
    * @param storage     the NDTiff storage backend
    * @param name        display name for this data provider
    */
   public TiledDataViewerDataProvider(DataManager dataManager,
                                      TiledDataProviderAPI storage,
                                      String name) {
      this(dataManager, storage, name, null);
   }

   public TiledDataViewerDataProvider(DataManager dataManager,
                                      TiledDataProviderAPI storage,
                                      String name,
                                      SummaryMetadata summaryMetadata) {
      dataManager_ = dataManager;
      storage_ = storage;
      axesBridge_ = new AxesBridge();
      name_ = name;
      summaryMetadata_ = summaryMetadata;
      // Seed channel order from SummaryMetadata ChNames so the axesBridge
      // index→name mapping matches the stored channel order, not the arbitrary
      // iteration order of getAxesSet() (which is a Set with no guarantees).
      SummaryMetadata sm = getSummaryMetadata();
      List<String> chNames = sm.getChannelNameList();
      for (String ch : chNames) {
         axesBridge_.registerChannel(ch);
      }
      // Discover any remaining channels not listed in SummaryMetadata
      axesBridge_.discoverChannels(storage_.getAxesSet());
   }

   /**
    * Return the shared axes bridge used by this provider.
    * Package-private: only TiledDataViewerDataViewer should need this.
    *
    * @return the axes bridge
    */
   AxesBridge getAxesBridge() {
      return axesBridge_;
   }

   @Override
   public Image getImage(Coords coords) throws IOException {
      HashMap<String, Object> axes = axesBridge_.coordsToTiledDataViewer(coords);
      TaggedImage ti = storage_.getImage(axes);
      if (ti == null || ti.pix == null) {
         return null;
      }
      return convertOrNull(ti, coords);
   }

   /**
    * Convert a TaggedImage to an Image, returning {@code null} (rather than throwing) when the
    * tags are malformed or missing required image-format fields. A storage backend can hand back
    * an orphan pixel array with empty tags (e.g. OME-Zarr resolving a partial-axes query to plane
    * (0,0) with no per-image metadata under that key); that makes {@code DefaultImage} throw
    * {@code IllegalArgumentException}. Callers such as the overlay bridge's {@code primaryImage}
    * fetch must not be aborted by that — a null lets them fall through to their next lookup
    * (e.g. {@link #getAnyImage()}). A genuine JSON parse failure is still surfaced as IOException.
    */
   private Image convertOrNull(TaggedImage ti, Coords coords) throws IOException {
      try {
         return dataManager_.convertTaggedImage(ti, coords, null);
      } catch (JSONException e) {
         throw new IOException("Failed to convert TaggedImage", e);
      } catch (IllegalArgumentException e) {
         System.err.println(
               "TiledDataViewerDataProvider: skipping image with unusable tags: " + e);
         return null;
      }
   }

   /**
    * Fetch an image directly using TiledDataViewer axes, bypassing Coords round-trip.
    * This avoids the problem where Coords drops axes with value 0.

    * @param axes the TiledDataViewer axes map
    * @return the image, or null if not found
    */
   public Image getImageByAxes(HashMap<String, Object> axes) throws IOException {
      TaggedImage ti = storage_.getImage(axes);
      if (ti == null || ti.pix == null) {
         return null;
      }
      Coords coords = axesBridge_.tiledDataViewerToCoords(axes);
      return convertOrNull(ti, coords);
   }

   /**
    * Full-resolution image of the channel/z/time/... selected by {@code position}. Display
    * positions carry no row/column, so {@link #getImage(Coords)} cannot find tiled images;
    * pyramid levels lack the per-image metadata tags. The tile is, in order of preference:
    * {@code preferredTile}, the most recently arrived tile, any tile.
    *
    * @param position      display position; an absent axis means index 0 (Coords drops zeros)
    * @param preferredTile {row, column} to look in first, or null
    * @return the matching stored image, or null if there is none
    */
   public Image getFullResImageAtPosition(Coords position, int[] preferredTile)
         throws IOException {
      Image image = preferredTile == null ? null : findImage(position, preferredTile);
      final int[] latest = latestTile_;
      if (image == null && latest != null) {
         image = findImage(position, latest);
      }
      return image != null ? image : findImage(position, null);
   }

   private Image findImage(Coords position, int[] tile) throws IOException {
      Iterable<HashMap<String, Object>> keys;
      if (tile == null) {
         keys = storage_.getAxesSet();
      } else {
         buildTileIndexOnce();
         keys = keysByTile_.get(tileId(tile[0], tile[1]));
         if (keys == null) {
            return null;
         }
      }
      Object channel = axesBridge_.getChannelValue(position.getChannel());
      for (HashMap<String, Object> key : keys) {
         boolean matches = true;
         for (Map.Entry<String, Object> e : key.entrySet()) {
            String axis = e.getKey();
            Object value = e.getValue();
            if (TiledDataProviderAPI.ROW_AXIS.equals(axis)) {
               matches = tile == null
                     || (value instanceof Number && ((Number) value).intValue() == tile[0]);
            } else if (TiledDataProviderAPI.COL_AXIS.equals(axis)) {
               matches = tile == null
                     || (value instanceof Number && ((Number) value).intValue() == tile[1]);
            } else if (TiledDataViewer.CHANNEL_AXIS.equals(axis)) {
               matches = channel == null || channel.equals(value);
            } else if (value instanceof Number) {
               matches = ((Number) value).intValue() == position.getIndex(axis);
            }
            if (!matches) {
               break;
            }
         }
         if (matches) {
            TaggedImage ti = storage_.getImage(key);
            if (ti != null && ti.pix != null) {
               return convertOrNull(ti, axesBridge_.tiledDataViewerToCoords(key));
            }
         }
      }
      return null;
   }

   private static long tileId(int row, int column) {
      return ((long) row << 32) | (column & 0xFFFFFFFFL);
   }

   private void buildTileIndexOnce() {
      if (tileIndexBuilt_) {
         return;
      }
      synchronized (keysByTile_) {
         if (!tileIndexBuilt_) {
            for (HashMap<String, Object> key : storage_.getAxesSet()) {
               indexKey(key);
            }
            tileIndexBuilt_ = true;
         }
      }
   }

   private void indexKey(HashMap<String, Object> axes) {
      Object row = axes.get(TiledDataProviderAPI.ROW_AXIS);
      Object col = axes.get(TiledDataProviderAPI.COL_AXIS);
      if (row instanceof Number && col instanceof Number) {
         keysByTile_.computeIfAbsent(
               tileId(((Number) row).intValue(), ((Number) col).intValue()),
               k -> ConcurrentHashMap.newKeySet()).add(new HashMap<>(axes));
      }
   }

   private void recordLatestTile(HashMap<String, Object> axes) {
      Object row = axes.get(TiledDataProviderAPI.ROW_AXIS);
      Object col = axes.get(TiledDataProviderAPI.COL_AXIS);
      if (row instanceof Number && col instanceof Number) {
         indexKey(axes);
         latestTile_ = new int[] {((Number) row).intValue(), ((Number) col).intValue()};
      }
   }

   @Override
   public Image getAnyImage() throws IOException {
      Set<HashMap<String, Object>> keys = storage_.getAxesSet();
      if (keys.isEmpty()) {
         return null;
      }
      HashMap<String, Object> firstKey = keys.iterator().next();
      TaggedImage ti = storage_.getImage(firstKey);
      if (ti == null || ti.pix == null) {
         return null;
      }
      Coords coords = axesBridge_.tiledDataViewerToCoords(firstKey);
      return convertOrNull(ti, coords);
   }

   @Override
   public List<String> getAxes() {
      List<String> axes = new ArrayList<>();
      Set<HashMap<String, Object>> keys = storage_.getAxesSet();
      if (keys.isEmpty()) {
         return axes;
      }
      // Collect all axis names from the keys set
      for (HashMap<String, Object> key : keys) {
         for (String axis : key.keySet()) {
            String mmAxis = axis;
            // TiledDataViewer "channel" axis maps to Coords.CHANNEL
            if (TiledDataViewer.CHANNEL_AXIS.equals(axis)) {
               mmAxis = Coords.CHANNEL;
            }
            if (!axes.contains(mmAxis)) {
               axes.add(mmAxis);
            }
         }
      }
      return axes;
   }

   @Override
   public int getNextIndex(String axis) {
      if (Coords.CHANNEL.equals(axis)) {
         // A dataset with no channel axis (grayscale or RGB) still has one implicit channel to
         // display. Report at least 1 whenever any image exists, so the Intensity Inspector —
         // which sizes its histogram panels to getNextIndex(CHANNEL) — creates one panel instead
         // of none (otherwise a channel-less dataset shows NO histogram at all). Multi-channel
         // datasets are unaffected (their channel count is already >= 1).
         int n = axesBridge_.getChannelNames().size();
         if (n == 0 && !storage_.getAxesSet().isEmpty()) {
            return 1;
         }
         return n;
      }
      Set<HashMap<String, Object>> keys = storage_.getAxesSet();
      int max = -1;
      for (HashMap<String, Object> key : keys) {
         Object val = key.get(axis);
         if (val instanceof Number) {
            max = Math.max(max, ((Number) val).intValue());
         }
      }
      return max + 1;
   }

   @Override
   @Deprecated
   public int getAxisLength(String axis) {
      return getNextIndex(axis);
   }

   @Override
   public int getChannelIndex(String channelName) {
      return axesBridge_.getChannelIndex(channelName);
   }

   @Override
   public SummaryMetadata getSummaryMetadata() {
      if (summaryMetadata_ != null) {
         return summaryMetadata_;
      }
      // Fallback: parse channel names from NDTiff storage summary metadata
      // (for callers that use createDataProvider without passing a SummaryMetadata)
      SummaryMetadata.Builder builder = dataManager_.summaryMetadataBuilder();
      try {
         JSONObject json = storage_.getSummaryMetadata();
         if (json.has("ChNames")) {
            JSONArray chNames = json.getJSONArray("ChNames");
            List<String> channelNames = new ArrayList<>();
            for (int i = 0; i < chNames.length(); i++) {
               channelNames.add(chNames.getString(i));
            }
            builder.channelNames(channelNames.toArray(new String[0]));
         }
      } catch (Exception ignore) {
         // If parsing fails, return minimal metadata (no channel names)
      }
      return builder.build();
   }

   @Override
   public boolean isFrozen() {
      return storage_.isFinished();
   }

   @Override
   public int getNumImages() {
      return storage_.getAxesSet().size();
   }

   @Override
   public Iterable<Coords> getUnorderedImageCoords() {
      List<Coords> coordsList = new ArrayList<>();
      for (HashMap<String, Object> axes : storage_.getAxesSet()) {
         coordsList.add(axesBridge_.tiledDataViewerToCoords(axes));
      }
      return coordsList;
   }

   @Override
   public boolean hasImage(Coords coords) {
      HashMap<String, Object> axes = axesBridge_.coordsToTiledDataViewer(coords);
      return storage_.hasImage(axes);
   }

   @Deprecated
   @Override
   public List<Image> getImagesMatching(Coords coords) throws IOException {
      return getImagesIgnoringAxes(coords);
   }

   @Override
   public List<Image> getImagesIgnoringAxes(Coords coords,
                                             String... ignoreTheseAxes)
         throws IOException {
      List<Image> result = new ArrayList<>();
      Coords stripped = coords.copyRemovingAxes(ignoreTheseAxes);
      for (HashMap<String, Object> axes : storage_.getAxesSet()) {
         Coords candidate = axesBridge_.tiledDataViewerToCoords(axes);
         Coords candidateStripped = candidate.copyRemovingAxes(ignoreTheseAxes);
         if (candidateStripped.equals(stripped)) {
            Image img = getImage(candidate);
            if (img != null) {
               result.add(img);
            }
         }
      }
      return result;
   }

   @Override
   @Deprecated
   public Coords getMaxIndices() {
      Coords.Builder b = Coordinates.builder();
      for (String axis : getAxes()) {
         int nextIdx = getNextIndex(axis);
         if (nextIdx > 0) {
            b.index(axis, nextIdx - 1);
         }
      }
      return b.build();
   }

   @Override
   public String getName() {
      return name_;
   }

   @Override
   public void registerForEvents(Object obj) {
      eventBus_.register(obj);
   }

   @Override
   public void unregisterForEvents(Object obj) {
      eventBus_.unregister(obj);
   }

   @Override
   public void close() throws IOException {
      // Do not close the storage here — the adapter owns its lifecycle
   }

   /**
    * Fetch a downsampled version of the image for histogram computation.
    * Uses the coarsest available pyramid level. Falls back to full-res
    * if the storage is not multi-resolution or has only one level.
    *
    * @param coords the image coordinates
    * @return downsampled image, or full-res image as fallback, or null
    */
   public Image getDownsampledImage(Coords coords) throws IOException {
      int numLevels = storage_.getNumResLevels();
      if (numLevels <= 1) {
         return getImage(coords);
      }
      HashMap<String, Object> axes = axesBridge_.coordsToTiledDataViewer(coords);
      int resLevel = numLevels - 1;
      TaggedImage ti = storage_.getImage(axes, resLevel);
      if (ti == null || ti.pix == null) {
         return getImage(coords);
      }
      return convertOrNull(ti, coords);
   }

   /**
    * Fetch a downsampled version of the image by TiledDataViewer axes.
    * Uses the coarsest available pyramid level. Falls back to full-res
    * if the storage has only one level or the pyramid level is missing.
    *
    * @param axes the TiledDataViewer axes map
    * @return downsampled image, or null if not found
    */
   public Image getDownsampledImageByAxes(HashMap<String, Object> axes)
         throws IOException {
      // Always fetch from full resolution (level 0).
      // Lower pyramid levels use different row/col indices (floorDiv by 2^N)
      // so passing full-res axes directly to a higher level would return null.
      TaggedImage ti = storage_.getImage(axes);
      if (ti == null || ti.pix == null) {
         return null;
      }
      Coords coords = axesBridge_.tiledDataViewerToCoords(axes);
      return convertOrNull(ti, coords);
   }

   /**
    * Notify this data provider that a new image has arrived at the given axes.
    * Called by NDTiffAndViewerAdapter when putImage() is invoked.
    *
    * @param axes the TileDataViewer axes of the new image
    */
   public void newImageArrived(HashMap<String, Object> axes) {
      recordLatestTile(axes);
      // Register any new channel
      Object ch = axes.get(TiledDataViewer.CHANNEL_AXIS);
      if (ch != null) {
         axesBridge_.registerChannel(ch);
      }
      try {
         // Use direct axes lookup to avoid the Coords round-trip
         // (Coords drops axes with value 0, losing e.g. row=0, column=0)
         Image image = getImageByAxes(axes);
         if (image != null) {
            eventBus_.post(newImageEvent(image));
         }
      } catch (IOException e) {
         // Image may not be written yet; ignore
      }
   }

   /**
    * Notify this data provider that a new image has arrived.
    * Uses the provided Image directly instead of reading from storage,
    * which avoids issues with storage indexing delays.
    *
    * @param image the image that arrived
    * @param axes  the TiledDataViewer axes of the new image
    */
   @Override
   public void newImageArrived(Image image, HashMap<String, Object> axes) {
      recordLatestTile(axes);
      Object ch = axes.get(TiledDataViewer.CHANNEL_AXIS);
      if (ch != null) {
         axesBridge_.registerChannel(ch);
      }
      if (image != null) {
         eventBus_.post(newImageEvent(image));
      }
   }

   @Override
   public TiledDataProviderAPI getStorage() {
      return storage_;
   }

   private DataProviderHasNewImageEvent newImageEvent(final Image image) {
      final DataProvider self = this;
      return new DataProviderHasNewImageEvent() {
         @Override
         public Image getImage() {
            return image;
         }

         @Override
         public Coords getCoords() {
            return image.getCoords();
         }

         @Override
         public DataProvider getDataProvider() {
            return self;
         }

      };
   }

}
