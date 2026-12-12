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
 *
 * <p>The caches of all datasets draw on one budget by default, so that opening several
 * datasets does not multiply the memory used; the least recently used tile of any of them is
 * evicted first.
 */
final class DecodedTileCache {

   private static final long MIN_BYTES = 64L << 20;
   private static final long MAX_BYTES = 512L << 20;

   /** Memory limit and tile store shared by a group of caches; also their common lock. */
   static final class Budget {
      private final long maxBytes_;
      private final LinkedHashMap<Key, Object> tiles_ = new LinkedHashMap<>(64, 0.75f, true);
      private long bytes_ = 0;

      Budget(long maxBytes) {
         maxBytes_ = maxBytes;
      }
   }

   // An eighth of the heap, between 64 and 512 MB, for all datasets together.
   private static final Budget SHARED = new Budget(
         Math.max(MIN_BYTES, Math.min(MAX_BYTES, Runtime.getRuntime().maxMemory() / 8)));

   private final Budget budget_;
   // The fields below are guarded by budget_.
   private final Map<Map<String, Object>, Future<?>> pendingWrites_ = new HashMap<>();
   private long bytes_ = 0;
   private long generation_ = 0;
   private int maxLevel_ = 0;

   /** Creates a cache that draws on the budget shared by all datasets. */
   DecodedTileCache() {
      this(SHARED);
   }

   /** Creates a cache with a budget of its own. */
   DecodedTileCache(long maxBytes) {
      this(new Budget(maxBytes));
   }

   DecodedTileCache(Budget budget) {
      budget_ = budget;
   }

   /**
    * Returns the cached pixels of a tile, or null when it is not cached or is being rewritten.
    */
   Object get(Map<String, Object> axes, int level) {
      synchronized (budget_) {
         if (writePending(axes)) {
            return null;
         }
         return budget_.tiles_.get(new Key(this, axes, level));
      }
   }

   /**
    * Returns a token to pass to {@link #put}; read it before reading the tile from storage.
    */
   long generation() {
      synchronized (budget_) {
         return generation_;
      }
   }

   /**
    * Caches the pixels of a tile, unless a write was pending or a tile was invalidated since
    * {@code generation} was read (the pixels may then predate an overwrite).
    */
   void put(Map<String, Object> axes, int level, Object pix, long generation) {
      long size = sizeOf(pix);
      synchronized (budget_) {
         // writePending first: it advances the generation when it sees a write has completed
         if (writePending(axes) || generation != generation_ || size > budget_.maxBytes_) {
            return;
         }
         remove(new Key(this, axes, level));
         budget_.tiles_.put(new Key(this, axes, level), pix);
         bytes_ += size;
         budget_.bytes_ += size;
         maxLevel_ = Math.max(maxLevel_, level);
         Iterator<Map.Entry<Key, Object>> eldest = budget_.tiles_.entrySet().iterator();
         while (budget_.bytes_ > budget_.maxBytes_ && eldest.hasNext()) {
            Map.Entry<Key, Object> e = eldest.next();
            long evicted = sizeOf(e.getValue());
            e.getKey().owner_.bytes_ -= evicted;
            budget_.bytes_ -= evicted;
            eldest.remove();
         }
      }
   }

   /**
    * Drops every level of a tile and keeps it out of the cache until {@code write} is done, as
    * storage may keep returning the old pixels until then. Call when the tile is (re)written.
    */
   void invalidate(Map<String, Object> axes, Future<?> write) {
      synchronized (budget_) {
         generation_++;
         for (int level = 0; level <= maxLevel_; level++) {
            remove(new Key(this, axes, level));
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
   }

   /** Drops this cache's tiles; those of other caches on the same budget stay. */
   void clear() {
      synchronized (budget_) {
         generation_++;
         Iterator<Map.Entry<Key, Object>> it = budget_.tiles_.entrySet().iterator();
         while (it.hasNext()) {
            Map.Entry<Key, Object> e = it.next();
            if (e.getKey().owner_ == this) {
               budget_.bytes_ -= sizeOf(e.getValue());
               it.remove();
            }
         }
         pendingWrites_.clear();
         bytes_ = 0;
      }
   }

   private void remove(Key key) {
      Object previous = budget_.tiles_.remove(key);
      if (previous != null) {
         long size = sizeOf(previous);
         bytes_ -= size;
         budget_.bytes_ -= size;
      }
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

   /** Returns the bytes held by this cache alone. */
   long sizeInBytes() {
      synchronized (budget_) {
         return bytes_;
      }
   }

   private static long sizeOf(Object pix) {
      long bytesPerElement = pix instanceof short[] ? 2 : 1;
      return Array.getLength(pix) * bytesPerElement;
   }

   private static final class Key {
      private final DecodedTileCache owner_;
      private final Map<String, Object> axes_;
      private final int level_;

      Key(DecodedTileCache owner, Map<String, Object> axes, int level) {
         owner_ = owner;
         axes_ = axes;
         level_ = level;
      }

      @Override
      public boolean equals(Object o) {
         if (!(o instanceof Key)) {
            return false;
         }
         Key other = (Key) o;
         return owner_ == other.owner_ && level_ == other.level_ && axes_.equals(other.axes_);
      }

      @Override
      public int hashCode() {
         return 31 * (31 * System.identityHashCode(owner_) + axes_.hashCode()) + level_;
      }
   }
}
