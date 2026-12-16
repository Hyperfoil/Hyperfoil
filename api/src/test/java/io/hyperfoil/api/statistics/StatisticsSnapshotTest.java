package io.hyperfoil.api.statistics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.OutputStream;
import java.io.PrintStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

public class StatisticsSnapshotTest {
   private static final double[] PERCENTILES = { 50, 90, 99 };
   private static final int ROUNDS = 2000;

   @Test
   public void testSummaryMatchesHistogram() {
      StatisticsSnapshot snapshot = snapshotWithValues();
      StatisticsSummary summary = snapshot.summary(PERCENTILES);
      assertEquals((long) snapshot.histogram.getMean(), summary.meanResponseTime);
      assertEquals((long) snapshot.histogram.getStdDeviation(), summary.stdDevResponseTime);
   }

   @Test
   public void testSummaryOfEmptySnapshot() {
      StatisticsSummary summary = new StatisticsSnapshot().summary(PERCENTILES);
      assertEquals(0, summary.meanResponseTime);
      assertEquals(0, summary.stdDevResponseTime);
   }

   /**
    * The controller can write the run statistics to disk on a worker thread while it answers a
    * REST request for the same statistics on the event loop. Both read the same snapshot.
    */
   @Test
   public void testConcurrentSummaries() throws Exception {
      StatisticsSnapshot snapshot = snapshotWithValues();
      Runnable summary = checkSummary(snapshot);
      runConcurrently(summary, summary);
   }

   /**
    * In the non-CSV format, outputPercentileDistribution() calls Histogram.getMean() and
    * getStdDeviation(). summary() must give correct results while another thread does this.
    * The CSV format does not call them.
    */
   @Test
   public void testSummaryWithPercentileDistribution() throws Exception {
      StatisticsSnapshot snapshot = snapshotWithValues();
      try (PrintStream nullStream = new PrintStream(OutputStream.nullOutputStream())) {
         // the slow output runs in the background, the fast summary checks run ROUNDS times
         runConcurrently(
               () -> snapshot.histogram.outputPercentileDistribution(nullStream, 5, 1_000_000.0, false),
               checkSummary(snapshot));
      }
   }

   private static Runnable checkSummary(StatisticsSnapshot snapshot) {
      // compute the expected values before any thread runs
      long expectedMean = (long) snapshot.histogram.getMean();
      long expectedStdDev = (long) snapshot.histogram.getStdDeviation();
      return () -> {
         StatisticsSummary summary = snapshot.summary(PERCENTILES);
         assertEquals(expectedMean, summary.meanResponseTime);
         assertEquals(expectedStdDev, summary.stdDevResponseTime);
      };
   }

   // Runs the foreground task ROUNDS times on the test thread. A new thread runs the background
   // task again and again until the foreground task is done, so the two tasks always overlap.
   private static void runConcurrently(Runnable background, Runnable foreground) throws Exception {
      AtomicBoolean done = new AtomicBoolean();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      CountDownLatch started = new CountDownLatch(1);
      Thread other = new Thread(() -> {
         started.countDown();
         try {
            while (!done.get() && failure.get() == null) {
               background.run();
            }
         } catch (Throwable t) {
            failure.compareAndSet(null, t);
         }
      }, "other-reader");
      other.start();
      started.await();
      try {
         for (int i = 0; i < ROUNDS && failure.get() == null; ++i) {
            foreground.run();
         }
      } catch (Throwable t) {
         failure.compareAndSet(null, t);
      } finally {
         done.set(true);
      }
      other.join();
      if (failure.get() != null) {
         fail("Concurrent read failed", failure.get());
      }
   }

   private static StatisticsSnapshot snapshotWithValues() {
      StatisticsSnapshot snapshot = new StatisticsSnapshot();
      // many distinct values make the iteration long
      for (long i = 1; i <= 100_000; ++i) {
         snapshot.histogram.recordValue(i * 1000);
      }
      return snapshot;
   }
}
