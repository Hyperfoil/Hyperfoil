package io.hyperfoil.clustering;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.NotSerializableException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.config.BenchmarkBuilder;
import io.hyperfoil.api.config.Phase;
import io.hyperfoil.api.session.PhaseInstance;
import io.hyperfoil.clustering.messages.ErrorMessage;
import io.hyperfoil.clustering.messenger.EventBusMessenger;
import io.hyperfoil.clustering.messenger.Messenger;
import io.hyperfoil.core.builders.StepCatalog;
import io.vertx.core.Context;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;

/**
 * An agent that stops - cleanly, mid-report, or with a stop racing the report - must not take the
 * shared in-VM Vert.x instance down: that would end the controller with it. It must not tear itself
 * down twice either, and its periodic timers must fall silent: a tick that reports through the
 * messenger the stop is closing is noise nobody can act on anymore.
 */
public class AgentVerticleLifecycleTest {
   private static final long TIMEOUT_MS = 10_000;

   private Vertx vertx;

   @BeforeEach
   public void before() {
      vertx = Vertx.vertx();
   }

   @AfterEach
   public void after() throws Exception {
      vertx.close().toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
   }

   @Test
   public void aLateFailureReportFromAStoppedAgentMustNotShutTheSharedVertxDown() throws Exception {
      AgentVerticle agent = deploy(new AgentVerticle());

      Promise<Void> stopped = Promise.promise();
      vertx.runOnContext(nil -> agent.stop(stopped));
      stopped.future().toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

      // The late report: the run cannot say anything over the closed messenger, the send fails, and the
      // old handling concluded "nothing reaches the controller - leave the cluster", closing the shared
      // Vert.x. A stopped agent must end that chain instead.
      agent.abortRun("a late failure report", new RuntimeException("connection pool died"));

      assertSharedVertxStaysAlive("a stopped agent must not shut the shared Vert.x instance down");
   }

   @Test
   public void aStopRacingTheAbortNotificationMustNotShutTheSharedVertxDown() throws Exception {
      // The messenger stops the verticle inside abortRun's own send: abortRun has passed its entry
      // check, and the send then reports the freshly closed messenger, exactly as when the event loop
      // runs stop() between the check and the send. The old handling saw the closed messenger and
      // concluded "leave the cluster" - closing the shared Vert.x of the in-VM controller.
      StopCountingAgentVerticle agent = deploy(new StopCountingAgentVerticle() {
         @Override
         Messenger createMessenger(Vertx vertx) {
            return new StopOnSendMessenger(vertx, this);
         }
      });

      agent.abortRun("the abort notification", new RuntimeException("a session error"));

      assertSharedVertxStaysAlive(
            "a stop racing the abort notification must not shut the shared Vert.x instance down");

      // The re-check inside the onFailure callback must have dropped the notification. The local-mode
      // fallback masks a deleted re-check - undeploying would leave the shared Vert.x alive too - so
      // pin the re-check by what it prevents: a second teardown of the already stopping agent. The
      // wait above leaves the event loop ample time to run that fallback if the re-check were gone.
      assertEquals(1, agent.stopCalls.get(),
            "the abort notification must not tear the stopping agent down a second time");
   }

   @Test
   public void aStoppedAgentMustStopSayingHello() throws Exception {
      HelloCountingAgentVerticle agent = deploy(new HelloCountingAgentVerticle());

      // Stop on the verticle's own context, like the undeploy does: a stop from another thread could
      // interleave with a tick in flight on the event loop - the tick would pass the stopped check and
      // count a hello the snapshot below never sees. On one context the two are serialized.
      Promise<Void> stopped = Promise.promise();
      agent.verticleContext().runOnContext(nil -> agent.stop(stopped));
      stopped.future().toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
      int hellosAtStop = agent.helloRequests.get();

      // A window longer than the one-second hello periodic always contains a tick; if the timer
      // survived the stop, one fires in it and (through the closed messenger) is counted as well.
      CountDownLatch window = new CountDownLatch(1);
      vertx.setTimer(1200, nil -> window.countDown());
      assertTrue(window.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "the observation window must elapse");

      assertEquals(hellosAtStop, agent.helloRequests.get(),
            "stop() must cancel the agent-hello periodic; no hello may leave a stopped agent");
   }

   @Test
   public void anAbortNotificationLostInLocalModeMustNotShutTheSharedVertxDown() throws Exception {
      // In local mode the send can fail while the agent is still running (not stopped, messenger open).
      // There is no cluster to leave as a fallback signal, and the Vert.x instance belongs to the
      // controller too: the agent must tear itself down instead of closing it.
      AgentVerticleWithLostAbortNotification agent = deploy(new AgentVerticleWithLostAbortNotification());

      agent.abortRun("the abort notification", new RuntimeException("a session error"));

      assertTrue(agent.stopInitiated.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the agent must tear itself down instead of the shared Vert.x instance");
      assertSharedVertxStaysAlive(
            "an abort notification lost in local mode must not shut the shared Vert.x instance down");
   }

   @Test
   public void anUndecodableControlMessageMustAbortTheRun() throws Exception {
      AgentVerticle agent = deploy(new AgentVerticle());
      CountDownLatch aborted = new CountDownLatch(1);
      vertx.eventBus().consumer(Feeds.RESPONSE, msg -> {
         if (msg.body() instanceof ErrorMessage errorMessage && errorMessage.isFatal()) {
            aborted.countDown();
         }
      });
      // Normally INITIALIZE registers the control-feed handler, which needs a full benchmark
      // deployment; the test registers the feed directly and drives it the controller's way.
      agent.listenOnControl();

      // A body the agent cannot decode reaches the handler as null. Without the guard this explodes
      // into an unhandled NullPointerException instead of aborting, and the controller waits forever
      // for a phase that never changes status.
      vertx.eventBus().publish(Feeds.control("0000000000000000"), null);

      assertTrue(aborted.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "an undecodable phase control message must abort the run");
   }

   @Test
   public void aStopRacingTheHelloTickMustNotSayTheRegistrationFailed() throws Exception {
      StopOnHelloAgentVerticle agent = deploy(new StopOnHelloAgentVerticle());

      // One benign hello first, so the capture below starts from a quiet agent: its registration
      // failure (no controller here) is expected noise and must not color the assertion.
      assertTrue(agent.firstHelloObserved.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the agent never sent its first hello");

      Logger agentLog = (Logger) LogManager.getLogger(AgentVerticle.class);
      CapturingAppender capture = new CapturingAppender();
      // A non-started appender silently drops events; the green assertion is only meaningful if the
      // appender really sees everything the logger passes it.
      capture.start();
      Level previousLevel = agentLog.getLevel();
      agentLog.setLevel(Level.INFO);
      agentLog.addAppender(capture);
      try {
         // The next tick passes its stopped check, and the messenger then stops the verticle right
         // inside the request - the stop serialized onto the tick's own event loop, without any
         // timing. The send below it reports the freshly closed messenger on the spot; those two
         // callbacks must stay silent now that the agent is stopping: an ERROR claiming the agent
         // will never register, and a "Failed to register" about the closed messenger, would be
         // misleading noise about a deliberate shutdown.
         agent.stopOnNextHello();
         assertTrue(agent.secondHelloObserved.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
               "the hello that races the stop never happened");

         List<String> claimedFailure = capture.events()
               .stream()
               .map(event -> event.getMessage().getFormattedMessage())
               .filter(msg -> msg.contains("never register") || msg.contains("messenger is closed"))
               .collect(Collectors.toList());
         assertTrue(claimedFailure.isEmpty(),
               "a stopping agent must not claim its registration failed - it logged: " + claimedFailure);
      } finally {
         agentLog.setLevel(previousLevel);
         agentLog.removeAppender(capture);
         capture.stop();
      }
   }

   @Test
   public void aRunErrorReportFromAStoppingAgentMustNotReachTheController() throws Exception {
      // The run-error listener fires on the watchdog threads, which runner.shutdown() does not join: a
      // check in flight slips into the window between stopped = true and the messenger close, where an
      // unguarded report still goes out over the open messenger. The parking close pins the verticle in
      // exactly that window, so the test needs no timing.
      ParksInsideCloseMessenger messenger = new ParksInsideCloseMessenger(vertx);
      AgentVerticle agent = deploy(new AgentVerticle() {
         @Override
         Messenger createMessenger(Vertx vertx) {
            return messenger;
         }
      });

      Promise<Void> stopped = Promise.promise();
      vertx.runOnContext(nil -> agent.stop(stopped));
      assertTrue(messenger.closeEntered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the stop never reached the messenger close");
      // stopped is true, the messenger is still open: an unguarded report escapes right here.
      agent.runErrorListener().accept(new RuntimeException("the watchdog fired during the shutdown"));

      assertEquals(0, messenger.sends.get(), "a stopping agent must not put a run-error report on the wire");

      messenger.release();
      stopped.future().toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
   }

   @Test
   public void aPhaseChangeReportFromAStoppedAgentMustBeIgnored() throws Exception {
      AgentVerticle agent = deploy(new AgentVerticle());

      Promise<Void> stopped = Promise.promise();
      vertx.runOnContext(nil -> agent.stop(stopped));
      stopped.future().toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

      // The listener still fires after the stop - a watchdog check in flight, or a Netty callback from a
      // connection pool still draining - and the queued report would then run over the closed messenger
      // or trip over the fields the STOP command tore down. Without the guard this invocation throws on
      // the nulled runner; a stopped agent must stay silent instead.
      Phase phase = benchmarkWithPhase().phases().iterator().next();
      CompletableFuture<Void> report = agent.controllerListener().onPhaseChange(phase,
            PhaseInstance.Status.TERMINATED, false, null, null);
      // The get-with-timeout turns a report that was neither sent nor completed into a clean failure,
      // instead of hanging the suite on a join() that never returns.
      assertNull(report.get(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "a stopped agent must drop the phase-change report");
   }

   @Test
   public void aPhaseChangeQueuedBeforeTheStopMustBeDroppedQuietly() throws Exception {
      // The listener fires while the agent runs - so it passes the entry guard - and queues its report
      // on the verticle context; stop() then runs in the same event-loop turn, before the queued task.
      // The task must drop the report and complete the returned future, not run over the closed
      // messenger (or trip over the fields the STOP command tore down).
      CountingRequestsMessenger messenger = new CountingRequestsMessenger(vertx);
      ContextExposingAgentVerticle agent = deploy(new ContextExposingAgentVerticle() {
         @Override
         Messenger createMessenger(Vertx vertx) {
            return messenger;
         }
      });
      Phase phase = benchmarkWithPhase().phases().iterator().next();

      AtomicReference<CompletableFuture<Void>> report = new AtomicReference<>();
      Promise<Void> stopped = Promise.promise();
      agent.verticleContext().runOnContext(nil -> {
         report.set(agent.controllerListener().onPhaseChange(phase, PhaseInstance.Status.TERMINATED, false,
               null, null));
         agent.stop(stopped);
      });
      stopped.future().toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

      assertNull(report.get().get(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the report queued before the stop must be completed as dropped, not left open forever");
      assertEquals(0, messenger.responseRequests.get(),
            "a stopped agent must not put a phase-change report on the wire");
   }

   /** A benchmark whose single phase feeds the phase listener with a real {@link Phase}. */
   private static Benchmark benchmarkWithPhase() {
      BenchmarkBuilder builder = BenchmarkBuilder.builder().name("agent-verticle-lifecycle");
      builder.addPhase("main").always(1).duration(1000)
            .scenario()
            .initialSequence("sequence")
            .step(StepCatalog.SC).thinkTime(1, TimeUnit.MILLISECONDS)
            .endStep()
            .endSequence();
      return builder.build();
   }

   private <T extends AgentVerticle> T deploy(T agent) throws Exception {
      vertx.deployVerticle(agent, new DeploymentOptions().setConfig(new JsonObject()
            .put("name", "test-agent").put("runId", "0000000000000000")))
            .toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
      return agent;
   }

   /**
    * A closed Vert.x would never run a timer; a live one always does. The delay is generous on purpose:
    * the unfixed handling closes the Vert.x asynchronously, and the timer must not fire before that
    * close has torn the event loop down - with a short delay a closing Vert.x could still fire it.
    */
   private void assertSharedVertxStaysAlive(String because) throws Exception {
      CountDownLatch alive = new CountDownLatch(1);
      vertx.setTimer(1000, nil -> alive.countDown());
      assertTrue(alive.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), because);
   }

   /** An agent that counts its stops, to pin what abortRun's failure fallback did or did not do. */
   private static class StopCountingAgentVerticle extends AgentVerticle {
      private final AtomicInteger stopCalls = new AtomicInteger();

      @Override
      public void stop(Promise<Void> stopPromise) {
         stopCalls.incrementAndGet();
         super.stop(stopPromise);
      }
   }

   /** An agent that counts every hello it put on the wire, even the ones the closed messenger rejects. */
   private static final class HelloCountingAgentVerticle extends AgentVerticle {
      private final AtomicInteger helloRequests = new AtomicInteger();

      /** The context the hello periodic ticks on; stopping there serializes with the ticks. */
      Context verticleContext() {
         return context;
      }

      @Override
      Messenger createMessenger(Vertx vertx) {
         return new EventBusMessenger(vertx) {
            @Override
            public <T> Future<T> request(String address, Object message, long timeoutMs,
                  Consumer<Throwable> onFailure) {
               if (Feeds.DISCOVERY.equals(address)) {
                  helloRequests.incrementAndGet();
               }
               return super.request(address, message, timeoutMs, onFailure);
            }
         };
      }
   }

   /**
    * Closes the verticle inside the very send that carries the abort notification: the verticle's stop()
    * has set the stopped flag and closed the messenger before the send proceeds, so the super.send
    * reports the closed messenger on the spot. That is the event-loop race serialized onto one thread,
    * without any timing.
    */
   private static final class StopOnSendMessenger extends EventBusMessenger {
      private final AgentVerticle verticle;
      private boolean stoppedVerticle;

      StopOnSendMessenger(Vertx vertx, AgentVerticle verticle) {
         super(vertx);
         this.verticle = verticle;
      }

      @Override
      public void send(String address, Object message, Consumer<Throwable> onFailure) {
         if (!stoppedVerticle) {
            stoppedVerticle = true;
            verticle.stop(Promise.promise());
         }
         super.send(address, message, onFailure);
      }
   }

   /** An agent whose abort notification never reaches the wire, reported synchronously on the send. */
   private static final class AgentVerticleWithLostAbortNotification extends AgentVerticle {
      // The local fallback undeploys this verticle, which invokes stop(). The after() teardown invokes
      // it as well, so this asserts only that some teardown was initiated, not exactly which path.
      private final CountDownLatch stopInitiated = new CountDownLatch(1);

      @Override
      Messenger createMessenger(Vertx vertx) {
         return new EventBusMessenger(vertx) {
            @Override
            public void send(String address, Object message, Consumer<Throwable> onFailure) {
               onFailure.accept(new UncheckedIOException("Cannot serialize",
                     new NotSerializableException(message.getClass().getName())));
            }
         };
      }

      @Override
      public void stop(Promise<Void> stopPromise) {
         stopInitiated.countDown();
         super.stop(stopPromise);
      }
   }

   /**
    * An agent whose hello tick is stopped in its tracks: the hello request is the wire the tick holds
    * on to, and on demand the messenger stops the verticle right inside that request - after the tick
    * passed its stopped check - so the request below it reports a freshly closed messenger.
    */
   private static final class StopOnHelloAgentVerticle extends AgentVerticle {
      final CountDownLatch firstHelloObserved = new CountDownLatch(1);
      final CountDownLatch secondHelloObserved = new CountDownLatch(1);
      private volatile boolean stopOnNextHello;

      void stopOnNextHello() {
         stopOnNextHello = true;
      }

      @Override
      Messenger createMessenger(Vertx vertx) {
         return new EventBusMessenger(vertx) {
            @Override
            public <T> Future<T> request(String address, Object message, long timeoutMs,
                  Consumer<Throwable> onFailure) {
               if (!Feeds.DISCOVERY.equals(address)) {
                  return super.request(address, message, timeoutMs, onFailure);
               }
               if (StopOnHelloAgentVerticle.this.stopOnNextHello) {
                  stop(Promise.<Void> promise());
                  Future<T> reply = super.request(address, message, timeoutMs, onFailure);
                  secondHelloObserved.countDown();
                  return reply;
               }
               Future<T> reply = super.request(address, message, timeoutMs, onFailure);
               firstHelloObserved.countDown();
               return reply;
            }
         };
      }
   }

   /**
    * Parks the verticle stop inside the window the run-error guard must cover: {@code stopped} is already
    * true, but the messenger is not closed yet, so an unguarded send would still reach the bus. Also
    * counts every one-way send, which in this window can only be a run-error report.
    */
   private static final class ParksInsideCloseMessenger extends EventBusMessenger {
      private final CountDownLatch closeEntered = new CountDownLatch(1);
      private final Promise<Void> parkedCompletion = Promise.promise();
      private boolean parked;
      final AtomicInteger sends = new AtomicInteger();

      ParksInsideCloseMessenger(Vertx vertx) {
         super(vertx);
      }

      @Override
      public Future<Void> close() {
         if (parked) {
            return super.close();
         }
         parked = true;
         closeEntered.countDown();
         return parkedCompletion.future();
      }

      /** Ends the park: closes the real messenger and settles the stop that is waiting on it. */
      void release() {
         super.close().onComplete(parkedCompletion::handle);
      }

      @Override
      public void send(String address, Object message, Consumer<Throwable> onFailure) {
         sends.incrementAndGet();
         super.send(address, message, onFailure);
      }
   }

   /** Exposes the verticle's context so a test can queue on it, the way the runner does. */
   private static class ContextExposingAgentVerticle extends AgentVerticle {
      Context verticleContext() {
         return context;
      }
   }

   /** Counts the requests to the response feed: only the phase-change report uses it in these tests. */
   private static final class CountingRequestsMessenger extends EventBusMessenger {
      final AtomicInteger responseRequests = new AtomicInteger();

      CountingRequestsMessenger(Vertx vertx) {
         super(vertx);
      }

      @Override
      public <T> Future<T> request(String address, Object message, long timeoutMs, Consumer<Throwable> onFailure) {
         if (Feeds.RESPONSE.equals(address)) {
            responseRequests.incrementAndGet();
         }
         return super.request(address, message, timeoutMs, onFailure);
      }
   }

   /** Collects what the agent logs, so a test can assert what a stopping agent did not say. */
   private static final class CapturingAppender extends AbstractAppender {
      private final List<LogEvent> events = new CopyOnWriteArrayList<>();

      private CapturingAppender() {
         super("agent-verticle-lifecycle-capture", null, null, true, Property.EMPTY_ARRAY);
      }

      @Override
      public void append(LogEvent event) {
         events.add(event.toImmutable());
      }

      List<LogEvent> events() {
         return events;
      }
   }
}
