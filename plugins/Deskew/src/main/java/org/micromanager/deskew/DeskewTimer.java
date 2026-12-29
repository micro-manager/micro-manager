package org.micromanager.deskew;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Keeps track of the time spent in the various steps of processing a stack, for the
 * (debug) log.
 *
 * <p>Time is attributed to a step by calling {@link #lap(String)} at the end of that step:
 * everything since the previous call to lap(), {@link #skip()} or the creation of the timer
 * counts towards it.  A step can be finished more than once, its times are added up.
 * Not thread safe.
 */
final class DeskewTimer {
   private static final long NS_PER_MS = 1000000L;

   private final Map<String, Long> ns_ = new LinkedHashMap<>();
   private final long startNs_;
   private long lapNs_;

   /**
    * Starts the timer.
    *
    * @param steps names of the steps, in the order in which {@link #summary()} should list
    *              them.  Steps that are not named here are listed after these.
    */
   DeskewTimer(String... steps) {
      for (String step : steps) {
         ns_.put(step, 0L);
      }
      startNs_ = System.nanoTime();
      lapNs_ = startNs_;
   }

   /**
    * Attributes the time since the previous lap to the given step.
    */
   void lap(String step) {
      final long now = System.nanoTime();
      add(step, now - lapNs_);
      lapNs_ = now;
   }

   /**
    * Starts a new lap without attributing the time since the previous one to a step.
    */
   void skip() {
      lapNs_ = System.nanoTime();
   }

   /**
    * Adds time that was measured elsewhere to a step.
    */
   void add(String step, long ns) {
      ns_.merge(step, ns, Long::sum);
   }

   /**
    * Time attributed to the given step so far, in milliseconds.
    */
   long ms(String step) {
      final Long ns = ns_.get(step);
      return ns == null ? 0 : ns / NS_PER_MS;
   }

   /**
    * Time since the timer was created, in milliseconds.
    */
   long totalMs() {
      return (System.nanoTime() - startNs_) / NS_PER_MS;
   }

   /**
    * All steps with their times, followed by the total time since the timer was created,
    * for instance "transform 20 ms, storing 71 ms, total 95 ms".
    */
   String summary() {
      final StringBuilder sb = new StringBuilder();
      for (Map.Entry<String, Long> entry : ns_.entrySet()) {
         sb.append(entry.getKey()).append(' ').append(entry.getValue() / NS_PER_MS)
                  .append(" ms, ");
      }
      return sb.append("total ").append(totalMs()).append(" ms").toString();
   }
}
