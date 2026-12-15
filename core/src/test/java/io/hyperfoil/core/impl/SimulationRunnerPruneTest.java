package io.hyperfoil.core.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.config.BenchmarkBuilder;
import io.hyperfoil.api.config.Phase;
import io.hyperfoil.api.config.StartTimeSource;
import io.hyperfoil.api.session.PhaseInstance;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.core.impl.statistics.StatisticsCollector;

/**
 * A periodic statistics visit can read a phase just before it ends (so the last bucket is held back) and then see
 * the phase queued for pruning. Pruning it in that visit removes the statistics before the final visit on
 * phase termination, and the held back bucket is lost.
 */
public class SimulationRunnerPruneTest {
   private static final StartTimeSource NOW = new StartTimeSource() {
      @Override
      public long getStartTimestampMillis(Session session) {
         return System.currentTimeMillis();
      }

      @Override
      public long getStartTimestampNanos(Session session) {
         return System.nanoTime();
      }

      @Override
      public long getFiredTimestampMillis(Session session) {
         return System.currentTimeMillis();
      }

      @Override
      public void setFiredTimestampMillis(Session session) {
      }
   };

   @Test
   public void testPhaseEndingDuringVisitKeepsLastBucket() throws Exception {
      AtomicReference<Session> blockedSession = new AtomicReference<>();
      CountDownLatch sessionBlocked = new CountDownLatch(1);
      AtomicBoolean released = new AtomicBoolean();

      BenchmarkBuilder builder = BenchmarkBuilder.builder().threads(1);
      builder.addPhase("test").atOnce(1).scenario().initialSequence("test")
            .step(session -> {
               session.statistics(0, "test").incrementRequests(NOW, session);
               return true;
            })
            .step(session -> {
               if (released.get()) {
                  return true;
               }
               blockedSession.set(session);
               sessionBlocked.countDown();
               return false;
            });
      Benchmark benchmark = builder.build();
      Phase phase = benchmark.phases().iterator().next();

      TestRunner runner = new TestRunner(benchmark);
      runner.init();
      try {
         runner.startPhase("test");
         assertTrue(sessionBlocked.await(30, TimeUnit.SECONDS));

         StatisticsCollector collector = new StatisticsCollector(benchmark);
         // Periodic visit: read the statistics, then let the phase end before the visit decides what to prune.
         runner.visitStatistics(statistics -> {
            collector.accept(statistics);
            if (released.compareAndSet(false, true)) {
               Session session = blockedSession.get();
               session.executor().execute(session::proceed);
               try {
                  assertTrue(runner.terminated.await(30, TimeUnit.SECONDS));
               } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new RuntimeException(e);
               }
            }
         });
         // Wait for any prune task the visit above scheduled on the executor.
         runner.drainExecutor();

         // Final visit on phase termination, as LocalSimulationRunner.publishStats does.
         runner.visitStatistics(phase, collector);
         long[] requests = new long[1];
         collector.visitStatistics((p, stepId, metric, snapshot, countDown) -> requests[0] += snapshot.requestCount, null);
         assertEquals(1, requests[0]);

         // The phase is still pruned, only one visit later.
         runner.visitStatistics(statistics -> {
         });
         runner.drainExecutor();
         AtomicInteger remaining = new AtomicInteger();
         runner.visitStatistics(statistics -> remaining.addAndGet(statistics.size()));
         assertEquals(0, remaining.get());
      } finally {
         runner.shutdown();
      }
   }

   private static class TestRunner extends SimulationRunner {
      final CountDownLatch terminated = new CountDownLatch(1);

      TestRunner(Benchmark benchmark) {
         super(benchmark, "test", 0, error -> {
         });
      }

      @Override
      protected Runnable onPhaseChanged(Phase phase, PhaseInstance.Status status) {
         // Runs after the phase has been queued for pruning.
         return status == PhaseInstance.Status.TERMINATED ? terminated::countDown : () -> {
         };
      }

      void drainExecutor() throws Exception {
         CompletableFuture<Void> drained = new CompletableFuture<>();
         executors[0].execute(() -> drained.complete(null));
         drained.get(30, TimeUnit.SECONDS);
      }
   }
}
