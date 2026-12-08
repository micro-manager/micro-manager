package org.micromanager.tileddataviewer;

import java.util.HashMap;
import java.util.List;
import mmcorej.org.json.JSONObject;
import org.micromanager.data.Image;
import org.micromanager.display.DataViewer;
import org.micromanager.display.overlay.Overlay;

/**
 * Public interface for the TiledDataViewer data viewer.
 *
 * <p>Extends {@link DataViewer} (which already provides {@code setDisplaySettings}).
 * Use {@link TiledDataViewerFactory#createDataViewer} to obtain an instance.</p>
 */
public interface TiledDataViewerDataViewerAPI extends DataViewer {

   /**
    * Enable or disable accumulation of histogram stats across tiles.
    * When enabled, newImageArrived() stats are merged into a running total.
    *
    * @param enabled true to enable accumulation, false to disable
    */
   void setAccumulateStats(boolean enabled);

   /**
    * Get the underlying TiledDataViewer instance for direct TiledDataViewer API access.
    *
    * @return the TiledDataViewerAPI instance
    */
   TiledDataViewerAPI getTiledDataViewer();

   /**
    * Close the viewer and release all resources.
    */
   void close();

   /**
    * Shut down MM2-specific resources without touching TiledDataViewer.
    * Use this when TiledDataViewer itself initiated the close (e.g. user clicked X)
    * to avoid calling tiledDataViewer_.close() a second time.
    */
   void closeWithoutTiledDataViewer();

   /**
    * Add an MM Inspector overlay to this viewer.
    * The overlay will be rendered on the TiledDataViewer canvas on top of the image.
    *
    * @param overlay the overlay to add
    */
   void addOverlay(Overlay overlay);

   /**
    * Remove an MM Inspector overlay from this viewer.
    *
    * @param overlay the overlay to remove
    */
   void removeOverlay(Overlay overlay);

   /**
    * Return the list of MM Inspector overlays currently attached to this viewer.
    *
    * @return list of overlays
    */
   List<Overlay> getOverlays();

   /**
    * Set an external overlayer plugin (e.g. for tile grid display).
    * The plugin will be chained after the MM overlays.
    *
    * @param plugin the external overlayer plugin, or null to clear
    */
   void setOverlayerPlugin(TiledDataViewerOverlayerPlugin plugin);

   /**
    * Return the current external overlayer plugin, or null if none is set.
    */
   TiledDataViewerOverlayerPlugin getOverlayerPlugin();

   /**
    * Return the TiledDataViewer channel names as they are keyed in storage and in
    * the display-settings JSON. Use these as the channel name list for ExportTiles
    * instead of the MM SummaryMetadata channel names, which may be null/empty.
    * Returns a list containing null if no channel axis exists.
    */
   List<String> getExportChannelNames();

   /**
    * Build a display-settings JSON object suitable for passing to ExportTiles.
    * Reads directly from the current MM DisplaySettings so that autostretch
    * contrast values are always up to date.
    * Format: { TiledDataViewerChannelName: { "Min": x, "Max": y, "Color": rgb, ... } }
    *
    * @return JSON keyed by TiledDataViewer channel name, or null if not available
    */
   JSONObject buildExportDisplaySettingsJSON();

   /**
    * Notify this viewer that new tiles have arrived with images for all channels.
    * All images are submitted as a single stats request so the Inspector
    * receives one result with all channel histograms in one callback.
    *
    * <p>Images and axes lists must correspond 1-to-1.</p>
    *
    * @param images    list of images (one per channel)
    * @param axesList  list of TiledDataViewer axes maps (one per image, same order)
    */
   void newTileArrived(List<Image> images, List<HashMap<String, Object>> axesList);

   /**
    * Return the live-explore acquisition controls for this viewer, if the underlying
    * data source supports them.
    *
    * @return the explore controls, or null if the data source does not support
    *     interrupting an acquisition (e.g. a read-only viewer).
    */
   TiledDataViewerExploreControls getExploreControls();

   /**
    * Make the Inspector's per-image panels (Plane Metadata, Comments) show this tile. Without
    * a selection, or when the tile has no image, they show the most recently arrived tile.
    *
    * @param row    tile row
    * @param column tile column
    */
   default void selectTile(int row, int column) {
   }

   /**
    * Undo {@link #selectTile(int, int)}.
    */
   default void clearSelectedTile() {
   }
}
