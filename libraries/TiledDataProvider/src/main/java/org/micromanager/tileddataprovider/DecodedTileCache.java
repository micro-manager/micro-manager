package org.micromanager.tileddataprovider;

import java.lang.reflect.Array;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Future;

/**
 * Byte-bounded, least-recently-used cache of decoded tile pixels, keyed by axes and pyramid
 * level. Cached arrays are shared, so callers must treat them as read-only.
 */
final class DecodedTileCache {

   private static final long MIN_BYTES = 64L << 20;
   private static final long MAX_BYTES = 512L << 20;

   private final long maxBytes_;
   private final LinkedHashMap<Key, Object> tiles_ = new LinkedHashMap<>(64, 0.75f, true);
   private final Map<Map<String, Object>, Future<?>> pendingWrites_ = new HashMap<>();
   private long bytes_ = 0;
   private long generation_ = 0;

   /** Creates a cache sized to an eighth of the heap, between 64 and 512 MB. */
   DecodedTileCache() {
      this(Math.max(MIN_BYTES, Math.min(MAX_BYTES, Runtime.getRuntime().maxMemory() / 8)));
   }

   DecodedTileCache(long maxBytes) {
      maxBytes_ = maxBytes;
   }

   /**
    * Returns the cached pixels of a tile, or null when it is not cached or is being rewritten.
    */
   synchronized Object get(Map<String, Object> axes, int level) {
      if (writePending(axes)) {
         return null;
      }
      return tiles_.get(new Key(axes, level));
   }

   /**
    * Returns a token to pass to {@link #put}; read it before reading the tile from storage.
    */
   synchronized long generation() {
      return generation_;
   }

   /**
    * Caches the pixels of a tile, unless a write was pending or a tile was invalidated since
    * {@code generation} was read (the pixels may then predate an overwrite).
    */
   synchronized void put(Map<String, Object> axes, int level, Object pix, long generation) {
      long size = sizeOf(pix);
      // writePending first: it advances the generation when it sees a write has completed
      if (writePending(axes) || generation != generation_ || size > maxBytes_) {
         return;
      }
      Object previous = tiles_.put(new Key(axes, level), pix);
      if (previous != null) {
         bytes_ -= sizeOf(previous);
      }
      bytes_ += size;
      Iterator<Map.Entry<Key, Object>> eldest = tiles_.entrySet().iterator();
      while (bytes_ > maxBytes_ && eldest.hasNext()) {
         bytes_ -= sizeOf(eldest.next().getValue());
         eldest.remove();
      }
   }

   /**
    * Drops every level of a tile and keeps it out of the cache until {@code write} is done, as
    * storage may keep returning the old pixels until then. Call when the tile is (re)written.
    */
   synchronized void invalidate(Map<String, Object> axes, Future<?> write) {
      generation_++;
      Iterator<Map.Entry<Key, Object>> it = tiles_.entrySet().iterator();
      while (it.hasNext()) {
         Map.Entry<Key, Object> e = it.next();
         if (e.getKey().axes_.equals(axes)) {
            bytes_ -= sizeOf(e.getValue());
            it.remove();
         }
      }
      // Tiles that are never rendered again would otherwise keep their finished write here.
      Iterator<Future<?>> writes = pendingWrites_.values().iterator();
      while (writes.hasNext()) {
         if (writes.next().isDone()) {
            writes.remove();
         }
      }
      pendingWrites_.put(axes, write);
   }

   synchronized void clear() {
      generation_++;
      tiles_.clear();
      pendingWrites_.clear();
      bytes_ = 0;
   }

   /**
    * Returns whether a write of the tile is still in progress. A write seen to have completed
    * advances the generation, so pixels read while it was pending are not cached.
    */
   private boolean writePending(Map<String, Object> axes) {
      Future<?> write = pendingWrites_.get(axes);
      if (write == null) {
         return false;
      }
      if (!write.isDone()) {
         return true;
      }
      pendingWrites_.remove(axes);
      generation_++;
      return false;
   }

   synchronized long sizeInBytes() {
      return bytes_;
   }

   private static long sizeOf(Object pix) {
      long bytesPerElement = pix instanceof short[] ? 2 : 1;
      return Array.getLength(pix) * bytesPerElement;
   }

   private static final class Key {
      private final Map<String, Object> axes_;
      private final int level_;

      Key(Map<String, Object> axes, int level) {
         axes_ = axes;
         level_ = level;
      }

      @Override
      public boolean equals(Object o) {
         if (!(o instanceof Key)) {
            return false;
         }
         Key other = (Key) o;
         return level_ == other.level_ && axes_.equals(other.axes_);
      }

      @Override
      public int hashCode() {
         return 31 * axes_.hashCode() + level_;
      }
   }
}
