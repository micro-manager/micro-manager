package org.micromanager.deskew;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Unit tests for {@link DeskewTimer}.
 */
public class DeskewTimerTest {

   /** Steps are listed in the order given to the constructor, followed by the total. */
   @Test
   public void summaryListsStepsInOrder() {
      DeskewTimer timer = new DeskewTimer("first", "second");
      timer.add("second", 5000000L);
      timer.add("first", 2000000L);
      timer.add("extra", 1000000L);
      assertTrue(timer.summary(),
               timer.summary().startsWith("first 2 ms, second 5 ms, extra 1 ms, total "));
   }

   /** Times of a step that is finished more than once are added up. */
   @Test
   public void timesAreAddedUp() {
      DeskewTimer timer = new DeskewTimer("step");
      timer.add("step", 3000000L);
      timer.add("step", 4000000L);
      assertEquals(7, timer.ms("step"));
      assertEquals(0, timer.ms("unknown"));
   }

   /** lap() attributes the time since the previous lap, skip() discards it. */
   @Test
   public void lapMeasuresTimeSincePreviousLap() throws InterruptedException {
      DeskewTimer timer = new DeskewTimer("slept", "skipped", "nothing");
      Thread.sleep(60);
      timer.lap("slept");
      Thread.sleep(60);
      timer.skip();
      timer.lap("nothing");
      assertTrue("slept: " + timer.ms("slept"), timer.ms("slept") >= 40);
      assertTrue("nothing: " + timer.ms("nothing"), timer.ms("nothing") < 40);
      assertEquals(0, timer.ms("skipped"));
      assertTrue("total: " + timer.totalMs(), timer.totalMs() >= 80);
   }
}
