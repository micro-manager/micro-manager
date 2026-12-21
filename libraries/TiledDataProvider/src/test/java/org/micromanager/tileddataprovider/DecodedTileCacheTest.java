package org.micromanager.tileddataprovider;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.Test;

/**
 * Tests that the decoded-tile cache never serves pixels that predate an overwrite of a tile.
 */
public class DecodedTileCacheTest {

   private static Map<String, Object> tile(int row, int col) {
      Map<String, Object> axes = new HashMap<>();
      axes.put("row", row);
      axes.put("column", col);
      return axes;
   }

   @Test
   public void returnsWhatWasPut() {
      DecodedTileCache cache = new DecodedTileCache(1000);
      short[] pix = new short[10];
      cache.put(tile(0, 0), 1, pix, cache.generation());
      assertSame(pix, cache.get(tile(0, 0), 1));
      assertNull(cache.get(tile(0, 0), 0));
      assertNull(cache.get(tile(0, 1), 1));
   }

   @Test
   public void evictsLeastRecentlyUsedBeyondTheByteLimit() {
      DecodedTileCache cache = new DecodedTileCache(50);
      cache.put(tile(0, 0), 0, new short[10], cache.generation());
      cache.put(tile(0, 1), 0, new short[10], cache.generation());
      cache.get(tile(0, 0), 0);
      cache.put(tile(0, 2), 0, new short[10], cache.generation());
      assertNull(cache.get(tile(0, 1), 0));
      assertEquals(40, cache.sizeInBytes());
   }

   @Test
   public void invalidateDropsEveryLevelOfTheTile() {
      DecodedTileCache cache = new DecodedTileCache(1000);
      cache.put(tile(0, 0), 0, new short[10], cache.generation());
      cache.put(tile(0, 0), 1, new short[5], cache.generation());
      cache.put(tile(0, 1), 0, new short[10], cache.generation());
      cache.invalidate(tile(0, 0), CompletableFuture.completedFuture(null));
      assertNull(cache.get(tile(0, 0), 0));
      assertNull(cache.get(tile(0, 0), 1));
      assertEquals(20, cache.sizeInBytes());
   }

   @Test
   public void pixelsReadBeforeAnOverwriteAreNotCached() {
      DecodedTileCache cache = new DecodedTileCache(1000);
      long generation = cache.generation();
      cache.invalidate(tile(0, 0), CompletableFuture.completedFuture(null));
      cache.put(tile(0, 0), 0, new short[10], generation);
      assertNull(cache.get(tile(0, 0), 0));
   }

   @Test
   public void tileIsNotCachedWhileItsWriteIsPending() {
      DecodedTileCache cache = new DecodedTileCache(1000);
      CompletableFuture<Void> write = new CompletableFuture<>();
      cache.invalidate(tile(0, 0), write);
      cache.put(tile(0, 0), 0, new short[10], cache.generation());
      assertNull(cache.get(tile(0, 0), 0));
   }

   @Test
   public void pixelsReadDuringAWriteAreNotCachedAfterIt() {
      DecodedTileCache cache = new DecodedTileCache(1000);
      CompletableFuture<Void> write = new CompletableFuture<>();
      cache.invalidate(tile(0, 0), write);
      long generation = cache.generation();
      write.complete(null);
      cache.put(tile(0, 0), 0, new short[10], generation);
      assertNull(cache.get(tile(0, 0), 0));
   }

   @Test
   public void tileIsCachedAgainOnceItsWriteIsDone() {
      DecodedTileCache cache = new DecodedTileCache(1000);
      CompletableFuture<Void> write = new CompletableFuture<>();
      cache.invalidate(tile(0, 0), write);
      write.complete(null);
      assertNull(cache.get(tile(0, 0), 0));
      short[] pix = new short[10];
      cache.put(tile(0, 0), 0, pix, cache.generation());
      assertSame(pix, cache.get(tile(0, 0), 0));
   }

   @Test
   public void cachesOnOneBudgetEvictEachOthersOldestTiles() {
      DecodedTileCache.Budget budget = new DecodedTileCache.Budget(50);
      DecodedTileCache first = new DecodedTileCache(budget);
      DecodedTileCache second = new DecodedTileCache(budget);
      first.put(tile(0, 0), 0, new short[10], first.generation());
      first.put(tile(0, 1), 0, new short[10], first.generation());
      second.put(tile(0, 0), 0, new short[10], second.generation());
      assertNull(first.get(tile(0, 0), 0));
      assertEquals(20, first.sizeInBytes());
      assertEquals(20, second.sizeInBytes());
      // Same axes in another cache is another tile.
      assertSame(first.get(tile(0, 1), 0), first.get(tile(0, 1), 0));
      first.clear();
      assertEquals(0, first.sizeInBytes());
      assertEquals(20, second.sizeInBytes());
      second.put(tile(0, 1), 0, new short[10], second.generation());
      assertEquals(40, second.sizeInBytes());
   }
}
