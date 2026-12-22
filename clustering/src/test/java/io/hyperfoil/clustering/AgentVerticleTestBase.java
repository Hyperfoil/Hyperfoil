package io.hyperfoil.clustering;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.config.BenchmarkBuilder;
import io.hyperfoil.clustering.messages.AgentReadyMessage;
import io.hyperfoil.clustering.messages.ErrorMessage;
import io.hyperfoil.core.builders.StepCatalog;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Future;
import io.vertx.core.Vertx;

/**
 * Shared scaffolding for the tests that run a real {@link AgentVerticle}: a local Vert.x with the
 * production codecs, a consumer that acknowledges the statistics feed, a benchmark whose phase
 * starts far in the future, and bounded, event-driven waits.
 */
abstract class AgentVerticleTestBase {
   protected static final long TIMEOUT_MS = 20_000;
   protected static final String RUN_ID = "0000000000000000";

   protected Vertx vertx;
   private FakeController controller;

   @BeforeEach
   public void before() throws Exception {
      vertx = Vertx.vertx();
      Codecs.register(vertx);
      // The agent flushes statistics periodically; acknowledging them keeps their replies out of the tests.
      vertx.eventBus().consumer(Feeds.STATS, msg -> msg.reply("OK"));
      controller = new FakeController();
      await(vertx.deployVerticle(controller));
   }

   @AfterEach
   public void after() throws Exception {
      await(vertx.close());
   }

   /** A benchmark whose phase starts in an hour, so nothing runs unless the test starts it. */
   protected static Benchmark benchmark(String name) {
      BenchmarkBuilder builder = BenchmarkBuilder.builder().name(name);
      addDelayedPhase(builder);
      return builder.build();
   }

   /**
    * A benchmark whose connections can never be opened, so openConnections fails: the agent reports the
    * connection failure instead of readiness.
    */
   protected static Benchmark benchmarkWithFailingConnections(String name) {
      BenchmarkBuilder builder = BenchmarkBuilder.builder().name(name);
      builder.addPlugin(FailingConnectionsPlugin.Builder::new);
      addDelayedPhase(builder);
      return builder.build();
   }

   private static void addDelayedPhase(BenchmarkBuilder builder) {
      builder.addPhase("main").always(1).startTime(TimeUnit.HOURS.toMillis(1)).duration(1000)
            .scenario()
            .initialSequence("sequence")
            .step(StepCatalog.SC).thinkTime(1, TimeUnit.MILLISECONDS)
            .endStep()
            .endSequence();
   }

   protected static <T> T await(Future<T> future) throws Exception {
      return future.toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
   }

   /** Polls every 20 ms until the condition holds, or fails after {@link #TIMEOUT_MS} ms. */
   protected void awaitUntil(String what, BooleanSupplier condition) throws InterruptedException {
      CountDownLatch satisfied = new CountDownLatch(1);
      AtomicReference<Throwable> thrown = new AtomicReference<>();
      long timerId = vertx.setPeriodic(20, id -> {
         try {
            if (condition.getAsBoolean()) {
               satisfied.countDown();
            }
         } catch (Throwable t) {
            // Count down too, or the failure waits for the whole timeout.
            thrown.compareAndSet(null, t);
            satisfied.countDown();
         }
      });
      try {
         if (!satisfied.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw new AssertionError("Timed out after " + TIMEOUT_MS + "ms waiting for " + what);
         }
         Throwable t = thrown.get();
         if (t != null) {
            throw new AssertionError("The condition threw while waiting for " + what, t);
         }
      } finally {
         vertx.cancelTimer(timerId);
      }
   }

   /**
    * Waits until the agent undeploys itself. The wait also ends when Vert.x is closed instead: the
    * timer dies with Vert.x, and the controller's stop() ends the wait. Each call waits on its own
    * latch, so a test can await more than one agent.
    */
   protected void awaitAgentGone(String agentId) throws InterruptedException {
      // Checked up front: with Vert.x already closed there is no timer to poll with.
      assertFalse(controller.stopped, "Vert.x was closed, so the controller stopped");
      CountDownLatch settled = controller.beginWait();
      long timerId = vertx.setPeriodic(20, nil -> {
         if (!vertx.deploymentIDs().contains(agentId)) {
            settled.countDown();
         }
      });
      try {
         if (!settled.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw new AssertionError("The agent did not undeploy");
         }
      } finally {
         vertx.cancelTimer(timerId);
         controller.endWait(settled);
      }
      assertFalse(controller.stopped, "Vert.x was closed, so the controller stopped");
      assertFalse(vertx.deploymentIDs().contains(agentId), "The agent is still deployed");
   }

   /**
    * Waits on a Vert.x timer. There is nothing left to poll after the agent undeployed, so a negative assertion
    * uses this window instead: what the test rules out would arrive on the in-VM bus within moments.
    */
   protected void awaitPause(long ms) throws InterruptedException {
      CountDownLatch done = new CountDownLatch(1);
      vertx.setTimer(ms, id -> done.countDown());
      assertTrue(done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "The pause timer did not run");
   }

   /**
    * Asserts the agent reported readiness first, then the fatal abort. A non-fatal error, e.g. from a watchdog,
    * must not pass for the abort.
    */
   protected static void assertFatalAbortFollowsReady(List<Object> sentMessages) {
      int readyAt = -1;
      int fatalAt = -1;
      for (int i = 0; i < sentMessages.size(); i++) {
         Object message = sentMessages.get(i);
         if (message instanceof AgentReadyMessage) {
            if (readyAt < 0) {
               readyAt = i;
            }
         } else if (message instanceof ErrorMessage errorMessage && errorMessage.isFatal()) {
            fatalAt = i;
         }
      }
      assertTrue(readyAt >= 0, "the agent must report readiness");
      assertTrue(fatalAt > readyAt, "the fatal abort must follow the ready notice");
   }

   /** Plays the controller. If Vert.x is closed, stop() is called and reports it. */
   protected static final class FakeController extends AbstractVerticle {
      private volatile boolean stopped;
      private final List<CountDownLatch> waits = new CopyOnWriteArrayList<>();

      /** A latch that counts down when this verticle stops, or right away if it already did. */
      CountDownLatch beginWait() {
         CountDownLatch settled = new CountDownLatch(1);
         waits.add(settled);
         if (stopped) {
            settled.countDown();
         }
         return settled;
      }

      void endWait(CountDownLatch settled) {
         waits.remove(settled);
      }

      @Override
      public void stop() {
         stopped = true;
         // When Vert.x is closed the timers die with it; this ends the waits instead.
         for (CountDownLatch wait : waits) {
            wait.countDown();
         }
         waits.clear();
      }
   }
}
