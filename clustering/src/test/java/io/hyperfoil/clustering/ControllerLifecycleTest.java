package io.hyperfoil.clustering;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.hyperfoil.api.BenchmarkExecutionException;
import io.hyperfoil.api.config.Agent;
import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.config.BenchmarkBuilder;
import io.hyperfoil.api.deployment.DeployedAgent;
import io.hyperfoil.api.deployment.Deployer;
import io.hyperfoil.clustering.messages.AgentHello;
import io.hyperfoil.clustering.messages.ConnectionStatsMessage;
import io.hyperfoil.clustering.messages.ErrorMessage;
import io.hyperfoil.clustering.messenger.EventBusMessenger;
import io.hyperfoil.clustering.messenger.IncomingMessage;
import io.hyperfoil.clustering.messenger.Messenger;
import io.hyperfoil.clustering.messenger.RemoteFailureException;
import io.hyperfoil.clustering.messenger.Subscription;
import io.hyperfoil.controller.StatisticsStore;
import io.hyperfoil.core.builders.StepCatalog;
import io.hyperfoil.internal.Properties;
import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/**
 * Regression tests for the run-completion and agent-teardown paths in {@link ControllerVerticle}.
 */
public class ControllerLifecycleTest {
   private static final long TIMEOUT_MS = 10_000;
   private static final Agent AGENT = new Agent("agent-0", null, Map.of());

   private Vertx vertx;
   private CountingController controller;

   @BeforeEach
   public void before() {
      vertx = Vertx.vertx();
      // The startup paths that register the codecs in production (Hyperfoil, LocalController) are not part
      // of this test; register them here so every message runs over the production codecs.
      Codecs.register(vertx);
      controller = new CountingController();
   }

   @AfterEach
   public void after() throws Exception {
      vertx.close().toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
   }

   /**
    * Because {@code completeRunIfAllAgentsStoppedOrFailed} is called both on every STOP reply and after the loop that sends
    * them,
    * multiple invocations can concurrently observe that all agents have terminated. Without an idempotency guard,
    * this triggers the persistence logic twice, causing duplicate post-hook executions and data races when writing
    * to {@code stats/*.csv}, {@code info.json}, and {@code all.json}.
    */
   @Test
   public void shouldPersistTheRunOnlyOnce(@TempDir Path dir) {
      controller.init(vertx, vertx.getOrCreateContext());
      Run run = runWithAgents(dir, AgentInfo.Status.STOPPED);

      controller.completeRunIfAllAgentsStoppedOrFailed(run);
      controller.completeRunIfAllAgentsStoppedOrFailed(run);

      assertEquals(1, controller.persisted.get(), "the run must be persisted exactly once");
   }

   /**
    * A premature call to {@code completeRunIfAllAgentsStoppedOrFailed} must leave the completion guard open,
    * allowing the run to be persisted once the final agent actually stops.
    */
   @Test
   public void shouldStillPersistOnceTheLastAgentStops(@TempDir Path dir) {
      controller.init(vertx, vertx.getOrCreateContext());
      Run run = runWithAgents(dir, AgentInfo.Status.STOPPING);

      controller.completeRunIfAllAgentsStoppedOrFailed(run);
      assertEquals(0, controller.persisted.get(), "not every agent is terminal yet");

      run.agents.get(0).status = AgentInfo.Status.STOPPED;
      controller.completeRunIfAllAgentsStoppedOrFailed(run);
      assertEquals(1, controller.persisted.get());
   }

   /**
    * When a run starts, a timer is set to fail the run if agents take too long to connect.
    * If a run is aborted early, this timer used to be left running, eventually throwing a
    * "Deployment timed out" error for a run that was already dead.
    *
    * This test ensures that aborting a run cleanly cancels this deployment timer.
    */
   @Test
   public void shouldCancelTheDeployTimeoutWhenTheRunIsAborted(@TempDir Path dir) throws Exception {
      controller.init(vertx, vertx.getOrCreateContext());
      Run run = new Run("0000000000000000", dir, Benchmark.forTesting());
      run.statsSupplier = () -> new StatisticsStore(run.benchmark, f -> {
      });

      AtomicBoolean timerStillExisted = new AtomicBoolean(true);
      CountDownLatch done = new CountDownLatch(1);

      vertx.runOnContext(nil -> {
         // 1. Set a 10-second timer. It will definitely not fire during this fast test.
         run.deployTimerId = vertx.setTimer(10000, id -> {
         });

         // 2. Abort the run. This is the method we are testing; it should cancel the timer.
         controller.stopSimulation(run);

         // 3. Try to cancel it again ourselves. If stopSimulation did its job,
         // this will return 'false' because the timer was already removed.
         boolean canceledByUs = vertx.cancelTimer(run.deployTimerId);
         timerStillExisted.set(canceledByUs);

         done.countDown();
      });

      assertTrue(done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
      assertFalse(timerStillExisted.get(), "The deploy timer should have already been canceled by stopSimulation");
   }

   /**
    * Verifies that if the controller tries to shut down an agent and the agent doesn't respond,
    * that failure is formally recorded in the run's final report ({@code run.errors}), rather than
    * just silently printing to the server log and being forgotten.
    * <p>
    * In practice, this happens when multiple agents crash simultaneously: the first crash aborts the
    * run and marks the others as STOPPING, causing their own crash callbacks to be ignored. A failed
    * STOP message becomes the only remaining trace that the agent actually died.
    */
   @Test
   public void shouldRecordAnErrorWhenAnAgentFailsToStop(@TempDir Path dir) throws Exception {
      controller.init(vertx, vertx.getOrCreateContext());
      Run run = runWithAgents(dir, AgentInfo.Status.REGISTERED);
      // Nothing is listening, so the STOP fails with NO_HANDLERS - delivered inline, before request() returns
      run.agents.get(0).deploymentId = "no-such-agent";

      runOnContextAndWait(() -> controller.stopSimulation(run));
      awaitOnEventLoop("an error to be recorded", () -> !run.errors.isEmpty());

      assertEquals(1, run.errors.size());
      assertEquals("Agent failed to stop", run.errors.get(0).error.getMessage());
      assertEquals("agent-0", run.errors.get(0).agent.name);
   }

   /**
    * A rejection by the agent must be recorded as the agent's failure, with its reason as the message:
    * through the messenger a rejection arrives as a
    * {@link io.hyperfoil.clustering.messenger.RemoteFailureException}, and recording it as a failure on
    * this node would blame the controller for what the agent refused.
    */
   @Test
   public void shouldRecordAnAgentRejectionAsAFailureFromTheAgentNode(@TempDir Path dir) throws Exception {
      vertx.eventBus().consumer("init-rejecting-agent", msg -> msg.fail(1, "cannot allocate sessions"));
      Run run = startRunThroughHello(dir, "init-rejecting-agent");

      RunFailure failure = awaitRunFailure(run);
      assertInstanceOf(BenchmarkExecutionException.class, failure.error().error,
            "an agent rejection must be recorded as the agent's failure");
      assertEquals("cannot allocate sessions", failure.error().error.getMessage());
      assertEquals(AgentInfo.Status.FAILED, failure.status(), "the agent must be marked failed");
   }

   /**
    * A failure on this node - here, nothing listens on the deployment address, so the INITIALIZE request
    * fails with NO_HANDLERS - must keep its raw transport cause: wrapping it as a rejection would blame
    * the agent for a message that never left the controller.
    */
   @Test
   public void shouldRecordALocalFailureAsAFailureFromTheControllerNode(@TempDir Path dir) throws Exception {
      Run run = startRunThroughHello(dir, "init-unreachable-agent");

      RunFailure failure = awaitRunFailure(run);
      assertInstanceOf(ReplyException.class, failure.error().error, "a local failure must keep its raw cause");
      assertEquals(ReplyFailure.NO_HANDLERS, ((ReplyException) failure.error().error).failureType());
      assertEquals(AgentInfo.Status.FAILED, failure.status(), "the agent must be marked failed");
   }

   /**
    * A STOP the agent rejects is classified like a rejected INITIALIZE: the agent's reason is wrapped in
    * the recorded error instead of leaking the transport exception, and the agent is marked FAILED.
    */
   @Test
   public void shouldRecordAnErrorWhenAnAgentRejectsTheStop(@TempDir Path dir) throws Exception {
      controller.init(vertx, vertx.getOrCreateContext());
      Run run = runWithAgents(dir, AgentInfo.Status.REGISTERED);
      run.agents.get(0).deploymentId = "stop-rejecting-agent";
      controller.runs.put(run.id, run);
      vertx.eventBus().consumer("stop-rejecting-agent", msg -> msg.fail(1, "cannot stop right now"));

      runOnContextAndWait(controller.context(), () -> controller.stopSimulation(run));

      RunFailure failure = awaitRunFailure(run);
      assertEquals("Agent failed to stop", failure.error().error.getMessage());
      assertInstanceOf(BenchmarkExecutionException.class, failure.error().error.getCause(),
            "the agent's rejection must be wrapped, not leaked as the transport exception");
      assertEquals("cannot stop right now", failure.error().error.getCause().getMessage());
      assertEquals(AgentInfo.Status.FAILED, failure.status(), "the agent must be marked failed");
   }

   /**
    * info.json keeps only the error message, and a run reloaded from it rebuilds the error from that
    * message alone: the persisted message must carry the whole reason, not just the top-level message.
    */
   @Test
   public void shouldKeepTheFailureReasonWhenPersistingErrors(@TempDir Path dir) throws Exception {
      // The shared counting controller does not write anything; this test needs the real persistence.
      Context context = vertx.getOrCreateContext();
      ControllerVerticle controller = new ControllerVerticle();
      controller.init(vertx, context);
      Run run = runWithAgents(dir, AgentInfo.Status.REGISTERED);
      run.agents.get(0).deploymentId = "stop-rejecting-agent";
      vertx.eventBus().consumer("stop-rejecting-agent", msg -> msg.fail(1, "cannot stop right now"));

      runOnContextAndWait(context, () -> {
         controller.runs.put(run.id, run);
         controller.stopSimulation(run);
      });

      // persistRun writes info.json on a worker thread; this completes only after the write.
      run.persistenceComplete.future().toCompletionStage().toCompletableFuture()
            .get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

      JsonArray errors = new JsonObject(Files.readString(dir.resolve("info.json"))).getJsonArray("errors");
      assertEquals(1, errors.size());
      assertEquals("agent-0", errors.getJsonObject(0).getString("agent"));
      assertEquals("Agent failed to stop: cannot stop right now", errors.getJsonObject(0).getString("msg"));
   }

   /**
    * When several agents fail the same command, the completion handler must run once with the failure,
    * not once per failure, and no per-agent data may be reported from a failed command.
    */
   @Test
   public void shouldCompleteTheCommandOnlyOnceWhenSeveralAgentsFail(@TempDir Path dir) throws Exception {
      controller.init(vertx, vertx.getOrCreateContext());
      Run run = runWithAgents(dir, AgentInfo.Status.REGISTERED);
      run.agents.get(0).deploymentId = "list-fail-a";
      AgentInfo second = new AgentInfo("agent-1", 1);
      second.status = AgentInfo.Status.REGISTERED;
      second.deploymentId = "list-fail-b";
      run.agents.add(second);

      AtomicInteger completions = new AtomicInteger();
      AtomicInteger sessionCallbacks = new AtomicInteger();
      AtomicReference<AsyncResult<Void>> outcome = new AtomicReference<>();
      CountDownLatch consumersRan = new CountDownLatch(2);
      CountDownLatch failuresHandled = new CountDownLatch(1);
      runOnContextAndWait(controller.context(), () -> {
         vertx.eventBus().consumer("list-fail-a", msg -> {
            msg.fail(1, "no sessions for you");
            consumersRan.countDown();
         });
         vertx.eventBus().consumer("list-fail-b", msg -> {
            msg.fail(1, "no sessions for you");
            consumersRan.countDown();
         });
         controller.listSessions(run, false, (agent, state) -> sessionCallbacks.incrementAndGet(), ar -> {
            completions.incrementAndGet();
            outcome.set(ar);
         });
      });
      assertTrue(consumersRan.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "both agents were asked");
      // The failed replies are already queued on the controller's context; this task runs behind them,
      // so the captured completion cannot change afterwards.
      controller.context().runOnContext(nil -> failuresHandled.countDown());
      assertTrue(failuresHandled.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
      assertEquals(1, completions.get(), "the command must complete exactly once");
      assertTrue(outcome.get().failed(), "the command must fail when every agent rejects it");
      assertInstanceOf(RemoteFailureException.class, outcome.get().cause(), "the failure must be the agent's rejection");
      assertEquals("no sessions for you", outcome.get().cause().getMessage());
      assertEquals(0, sessionCallbacks.get(), "a failed command must not report session data");
   }

   /**
    * Ensures we do not leave "zombie" agents running forever.
    * <p>
    * Sometimes an agent error aborts the run *before* the agent process is fully created.
    * When the agent process finally appears a moment later, the run is already over.
    * This test verifies that the controller catches this late agent and stops it immediately.
    */
   @Test
   public void shouldStopAnAgentThatFinishedDeployingAfterTheRunEnded(@TempDir Path dir) throws Exception {
      AtomicBoolean stopped = new AtomicBoolean();
      Run run = runWithAgents(dir, AgentInfo.Status.STARTING);
      controller.init(vertx, vertx.getOrCreateContext());
      controller.setDeployer(new FakeDeployer((agent, exceptionHandler) -> () -> stopped.set(true)));

      // The run is already over - stopSimulation walked run.agents while deployedAgent was still null and
      // found nothing to tear down - and only now does the deployer hand back a live agent.
      runOnContextAndWait(() -> controller.stopSimulation(run));
      runOnContextAndWait(() -> controller.deployAgent(run, run.agents.get(0), AGENT));

      awaitOnEventLoop("the late agent to be stopped", stopped::get);
   }

   /**
    * Deployments happen on background worker threads, but controller state (like 'run.errors')
    * must only be modified on the controller's own pinned context to avoid race conditions.
    *
    * A foreign thread calling {@code vertx.runOnContext(...)} would get a context picked from that
    * thread's identity, which can land on a different event loop than the controller's. So it is not
    * enough to check that the failure is applied on "an" event loop: we record the exact
    * {@link Context} the failure is applied on and compare it against {@code controller.context()}.
    */
   @Test
   public void shouldApplyADeployerFailureOnTheEventLoop(@TempDir Path dir) throws Exception {
      AtomicReference<Consumer<Throwable>> captured = new AtomicReference<>();
      CountDownLatch handlerReady = new CountDownLatch(1);
      Deployer deployer = new FakeDeployer((agent, exceptionHandler) -> {
         captured.set(exceptionHandler);
         handlerReady.countDown();
         return () -> {
         };
      });
      AtomicReference<Context> stoppedOnContext = new AtomicReference<>();
      controller = new CountingController() {
         @Override
         void stopSimulation(Run run) {
            stoppedOnContext.set(Vertx.currentContext());
            super.stopSimulation(run);
         }
      };
      controller.init(vertx, vertx.getOrCreateContext());
      controller.setDeployer(deployer);
      Run run = runWithAgents(dir, AgentInfo.Status.STARTING);

      runOnContextAndWait(() -> controller.deployAgent(run, run.agents.get(0), AGENT));
      assertTrue(handlerReady.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "deployer was never called");

      // Call it from a thread that is not the event loop, which is what a deployer does.
      Thread caller = new Thread(() -> captured.get().accept(new RuntimeException("agent process died")));
      caller.start();
      caller.join(TIMEOUT_MS);

      awaitOnEventLoop("the failure to be applied", () -> !run.errors.isEmpty());
      assertEquals("Failed to deploy agent", run.errors.get(0).error.getMessage());
      assertSame(controller.context(), stoppedOnContext.get(),
            "the failure must be applied on the controller's own pinned context, not an arbitrary event loop");
   }

   /**
    * The cluster manager reports a node leaving from its own notification thread, not from the event loop.
    * The handler changes {@code agent.status} and {@code run.errors} and calls {@code stopSimulation}, which are
    * all event-loop-only state, so it must hop onto the controller's own pinned context before doing so.
    *
    * {@code Context.isOnEventLoopThread()} alone would not catch a handler landing on the wrong event loop
    * (any loop makes it true), so we compare the exact {@link Context} against {@code recording.context()}.
    */
   @Test
   public void shouldHandleNodeLeftOnTheEventLoop(@TempDir Path dir) throws Exception {
      AtomicReference<Context> stoppedOnContext = new AtomicReference<>();
      CountDownLatch stopped = new CountDownLatch(1);
      CountingController recording = new CountingController() {
         @Override
         void stopSimulation(Run run) {
            stoppedOnContext.set(Vertx.currentContext());
            stopped.countDown();
            super.stopSimulation(run);
         }
      };
      recording.init(vertx, vertx.getOrCreateContext());
      Run run = runWithAgents(dir, AgentInfo.Status.READY);
      run.agents.get(0).nodeId = "dead-node";
      recording.runs.put(run.id, run);

      Thread clusterThread = new Thread(() -> recording.nodeLeft("dead-node"), "cluster-listener");
      clusterThread.start();
      clusterThread.join(TIMEOUT_MS);

      assertTrue(stopped.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "the run was never stopped");
      assertSame(recording.context(), stoppedOnContext.get(),
            "nodeLeft must stop the run on the controller's own pinned context, not an arbitrary event loop");
      awaitOnEventLoop("the error to be recorded", () -> !run.errors.isEmpty());
      assertEquals("Agent unexpectedly left the cluster.", run.errors.get(0).error.getMessage());
   }

   /**
    * A real agent and the real controller run a whole benchmark against each other: registration,
    * initialization, readiness, the phase lifecycle, the statistics exchange and the shutdown are
    * all request-reply. The recording messenger fails the test when any controller branch forgets
    * the reply - even for a message the run does not wait behind, like the ready notice or the
    * stats-complete notice: the agent would abort the run within the reply timeout, and the run
    * would record an error instead of finishing.
    */
   @Test
   public void shouldFinishARealAgentRunWithoutErrors(@TempDir Path dir) throws Exception {
      JsonObject config = new JsonObject()
            .put(Properties.CONTROLLER_HOST, "127.0.0.1")
            .put(Properties.CONTROLLER_PORT, 0);
      vertx.deployVerticle(controller, new DeploymentOptions().setConfig(config))
            .toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

      Run run = new Run("0000000000000000", dir, shortBenchmark());
      run.statsSupplier = () -> new StatisticsStore(run.benchmark, f -> {
      });
      AgentInfo agentInfo = new AgentInfo("test-agent", 0);
      agentInfo.status = AgentInfo.Status.STARTING;
      run.agents.add(agentInfo);
      runOnContextAndWait(controller.context(), () -> controller.runs.put(run.id, run));

      // The real agent registers itself through the discovery pings, and the run flows end to end.
      JsonObject agentConfig = new JsonObject().put("name", "test-agent").put("runId", run.id);
      vertx.deployVerticle(new AgentVerticle(), new DeploymentOptions().setConfig(agentConfig))
            .toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

      awaitOnContext(controller.context(), "the run to finish and the agent to stop", () -> run.terminateTime
            .future().isComplete() && agentInfo.status.ordinal() >= AgentInfo.Status.STOPPED.ordinal());
      runOnContextAndWait(controller.context(), () -> {
         assertTrue(run.errors.isEmpty(), () -> "the run must finish without errors: " + run.errors);
         assertSame(AgentInfo.Status.STOPPED, agentInfo.status, "the agent must stop normally");
      });
      assertEveryRequestWasReplied(controller);
   }

   /**
    * The agent aborts the run when it receives a control message it cannot apply, and reports a
    * fatal error. The controller must confirm that report, too: it stops the run, but the reply
    * comes first. Without the reply the agent tears itself down as if the abort had never arrived,
    * the node would leave the cluster for no reason, and the run would record a deployment failure
    * on top of the abort.
    */
   @Test
   public void shouldConfirmTheFatalErrorReportAndLeaveTheAgentUp(@TempDir Path dir) throws Exception {
      JsonObject config = new JsonObject()
            .put(Properties.CONTROLLER_HOST, "127.0.0.1")
            .put(Properties.CONTROLLER_PORT, 0);
      vertx.deployVerticle(controller, new DeploymentOptions().setConfig(config))
            .toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

      Run run = new Run("0000000000000000", dir, delayedBenchmark());
      run.statsSupplier = () -> new StatisticsStore(run.benchmark, f -> {
      });
      AgentInfo agentInfo = new AgentInfo("test-agent", 0);
      agentInfo.status = AgentInfo.Status.STARTING;
      run.agents.add(agentInfo);
      runOnContextAndWait(controller.context(), () -> controller.runs.put(run.id, run));

      JsonObject agentConfig = new JsonObject().put("name", "test-agent").put("runId", run.id);
      String agentDeploymentId = vertx.deployVerticle(new AgentVerticle(), new DeploymentOptions().setConfig(agentConfig))
            .toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

      // The agent registers and reports readiness; the phase starts in an hour, so nothing runs.
      awaitOnContext(controller.context(), "the agent to report readiness",
            () -> agentInfo.status == AgentInfo.Status.READY);

      // A control message the agent cannot apply makes it abort the run with a fatal error report.
      vertx.eventBus().publish(Feeds.control(run.id), "not a control message");

      awaitOnContext(controller.context(), "the abort to fail the run",
            () -> run.terminateTime.future().isComplete() && agentInfo.status == AgentInfo.Status.FAILED);

      // The abort reply reaches the agent moments after the run failed; a rejected report would
      // undeploy the agent only after that. The agent sends connection statistics every second, so
      // waiting for two more of them puts the deployment check past the point where a wrongly
      // torn-down agent would be gone.
      int statsAtAbort = connectionStatsCount(controller);
      awaitOnContext(controller.context(), "the agent to keep running after the abort",
            () -> connectionStatsCount(controller) >= statsAtAbort + 2);
      assertTrue(vertx.deploymentIDs().contains(agentDeploymentId),
            "the agent must stay up when the abort is confirmed");

      // A wrongly torn-down agent would record a deployment failure during the wait above, so the
      // errors are read after it, on the context that writes them.
      runOnContextAndWait(controller.context(), () -> {
         assertEquals(1, run.errors.size(), () -> "the run must record only the abort: " + run.errors);
         Throwable error = run.errors.get(0).error;
         assertInstanceOf(BenchmarkExecutionException.class, error);
         assertTrue(error.getMessage().contains("unexpected control message"),
               () -> "the error must name the rejected control message: " + error.getMessage());
      });
      assertEveryRequestWasReplied(controller);
   }

   /**
    * A non-fatal error report must be confirmed as well, and must not stop the run: an
    * unconfirmed report would make the agent abort the run within the reply timeout, so a run
    * that should have continued would fail instead.
    */
   @Test
   public void shouldConfirmNonFatalErrorReports(@TempDir Path dir) throws Exception {
      JsonObject config = new JsonObject()
            .put(Properties.CONTROLLER_HOST, "127.0.0.1")
            .put(Properties.CONTROLLER_PORT, 0);
      vertx.deployVerticle(controller, new DeploymentOptions().setConfig(config))
            .toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

      Run run = runWithAgents(dir, AgentInfo.Status.READY);
      run.agents.get(0).deploymentId = "test-deployment";
      runOnContextAndWait(controller.context(), () -> controller.runs.put(run.id, run));

      // The report is confirmed when the request completes instead of timing out.
      vertx.eventBus().request(Feeds.RESPONSE,
            new ErrorMessage("test-deployment", run.id, new BenchmarkExecutionException("a recoverable error"), false))
            .toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

      // The report was recorded, and the run was not stopped by it.
      runOnContextAndWait(controller.context(), () -> {
         assertEquals(1, run.errors.size(), () -> "the report must be recorded: " + run.errors);
         assertEquals("a recoverable error", run.errors.get(0).error.getMessage());
         assertFalse(run.terminateTime.future().isComplete(), "a non-fatal error must not stop the run");
         assertSame(AgentInfo.Status.READY, run.agents.get(0).status, "the agent must keep running");
      });
      assertEveryRequestWasReplied(controller);
   }

   /** Counts the connection-statistics messages the agent sent; one arrives per statistics period. */
   private static int connectionStatsCount(CountingController controller) {
      return (int) controller.received.stream()
            .filter(recorded -> recorded.body instanceof ConnectionStatsMessage).count();
   }

   /** A benchmark with one short phase that starts as soon as the run starts. */
   private static Benchmark shortBenchmark() {
      BenchmarkBuilder builder = BenchmarkBuilder.builder().name("real-agent-run");
      builder.addPhase("main").always(1).duration(500)
            .scenario()
            .initialSequence("sequence")
            .step(StepCatalog.SC).thinkTime(1, TimeUnit.MILLISECONDS)
            .endStep()
            .endSequence();
      return builder.build();
   }

   /** A benchmark whose only phase starts in an hour, so nothing runs unless the test starts it. */
   private static Benchmark delayedBenchmark() {
      BenchmarkBuilder builder = BenchmarkBuilder.builder().name("fatal-agent-abort");
      builder.addPhase("main").always(1).startTime(TimeUnit.HOURS.toMillis(1)).duration(1000)
            .scenario()
            .initialSequence("sequence")
            .step(StepCatalog.SC).thinkTime(1, TimeUnit.MILLISECONDS)
            .endStep()
            .endSequence();
      return builder.build();
   }

   private Run runWithAgents(Path dir, AgentInfo.Status status) {
      Run run = new Run("0000000000000000", dir, Benchmark.forTesting());
      run.statsSupplier = () -> new StatisticsStore(run.benchmark, f -> {
      });
      AgentInfo agent = new AgentInfo("agent-0", 0);
      agent.status = status;
      run.agents.add(agent);
      return run;
   }

   private void runOnContextAndWait(Runnable action) throws Exception {
      runOnContextAndWait(vertx.getOrCreateContext(), action);
   }

   private void runOnContextAndWait(Context context, Runnable action) throws Exception {
      CompletableFuture<Void> done = new CompletableFuture<>();
      context.runOnContext(nil -> {
         try {
            action.run();
            done.complete(null);
         } catch (Throwable t) {
            done.completeExceptionally(t);
         }
      });
      done.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
   }

   /** Polls on a context picked from the test thread. */
   private void awaitOnEventLoop(String what, java.util.function.BooleanSupplier condition) throws Exception {
      awaitOnContext(vertx.getOrCreateContext(), what, condition);
   }

   /**
    * Polls on the given context, the thread that mutates the state the condition reads - a plain read
    * from the test thread shares no happens-before edge with those writes. A poll that outlives a failed
    * wait is torn down with the vertx instance in the test's teardown.
    */
   private void awaitOnContext(Context context, String what, java.util.function.BooleanSupplier condition)
         throws Exception {
      CountDownLatch satisfied = new CountDownLatch(1);
      context.runOnContext(nil -> {
         vertx.setPeriodic(20, id -> {
            if (condition.getAsBoolean()) {
               vertx.cancelTimer(id);
               satisfied.countDown();
            }
         });
      });
      if (!satisfied.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
         throw new AssertionError("Timed out after " + TIMEOUT_MS + "ms waiting for " + what);
      }
   }

   /**
    * Deploys the controller and starts the run through the real registration flow: the agent says hello
    * claiming the given deployment address, and the controller registers it and sends INITIALIZE to it.
    */
   private Run startRunThroughHello(Path dir, String deploymentId) throws Exception {
      JsonObject config = new JsonObject()
            .put(Properties.CONTROLLER_HOST, "127.0.0.1")
            .put(Properties.CONTROLLER_PORT, 0);
      vertx.deployVerticle(controller, new DeploymentOptions().setConfig(config))
            .toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

      Run run = runWithAgents(dir, AgentInfo.Status.STARTING);
      CompletableFuture<Void> runAdded = new CompletableFuture<>();
      controller.context().runOnContext(nil -> {
         controller.runs.put(run.id, run);
         runAdded.complete(null);
      });
      runAdded.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

      vertx.eventBus()
            .request(Feeds.DISCOVERY, new AgentHello("agent-0", "node", deploymentId, run.id))
            .toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
      return run;
   }

   /** What the test asserts on, captured on the controller's context. */
   private record RunFailure(Run.Error error, AgentInfo.Status status) {
   }

   /**
    * Waits for the run's first error, reading the run on the controller's context: stopSimulation keeps
    * running there after the error is recorded, and the test thread shares no happens-before edge with it.
    */
   private RunFailure awaitRunFailure(Run run) throws Exception {
      AtomicReference<RunFailure> failure = new AtomicReference<>();
      awaitOnContext(controller.context(), "the failure to be recorded", () -> {
         if (run.errors.isEmpty()) {
            return false;
         }
         failure.set(new RunFailure(run.errors.get(0), run.agents.get(0).status));
         return true;
      });
      return failure.get();
   }

   /** Counts how often the run was handed over to be written, without writing anything. */
   private static class CountingController extends ControllerVerticle {
      final AtomicInteger persisted = new AtomicInteger();
      final List<RecordedMessage> received = new CopyOnWriteArrayList<>();

      @Override
      Messenger createMessenger() {
         return new RecordingMessenger(vertx, received);
      }

      @Override
      void persistRun(Run run) {
         persisted.incrementAndGet();
         run.persisted = true;
      }

      /** The verticle's own pinned context, the one every foreign-thread callback hops onto. */
      Context context() {
         return context;
      }
   }

   /**
    * Fails when the controller left any received request unanswered, or answered it with a
    * failure: a failed reply makes the agent abort the run as surely as no reply at all. Reads
    * on the controller's own context: a request is recorded before its handler runs, and only
    * that context orders the two.
    */
   private void assertEveryRequestWasReplied(CountingController controller) throws Exception {
      runOnContextAndWait(controller.context(), () -> {
         assertFalse(controller.received.isEmpty(),
               "no request was recorded; the recording messenger is not intercepting messages");
         List<RecordedMessage> notReplied = controller.received.stream()
               .filter(recorded -> !recorded.replied.get() || recorded.failed.get()).toList();
         assertTrue(notReplied.isEmpty(), () -> "the controller never confirmed " + notReplied);
      });
   }

   /**
    * Records every request the controller receives and how it was answered, so a test can fail
    * when a controller branch forgets the reply or fails it: the agent would wait for the whole
    * reply timeout and then abort a run that should have continued.
    */
   private static final class RecordingMessenger extends EventBusMessenger {
      private final List<RecordedMessage> received;

      RecordingMessenger(Vertx vertx, List<RecordedMessage> received) {
         super(vertx);
         this.received = received;
      }

      @Override
      public Subscription onMessage(String address, Consumer<IncomingMessage> handler) {
         return super.onMessage(address, message -> {
            RecordedMessage recorded = new RecordedMessage(address, message.body());
            received.add(recorded);
            handler.accept(new IncomingMessage() {
               @Override
               public Object body() {
                  return message.body();
               }

               @Override
               public void reply(Object value) {
                  recorded.replied.set(true);
                  message.reply(value);
               }

               @Override
               public void fail(String reason) {
                  recorded.failureReason.set(reason);
                  recorded.failed.set(true);
                  message.fail(reason);
               }
            });
         });
      }
   }

   /** One request the controller received, and whether it was answered with a reply or a failure. */
   private static final class RecordedMessage {
      final String address;
      final Object body;
      final AtomicBoolean replied = new AtomicBoolean();
      final AtomicBoolean failed = new AtomicBoolean();
      final AtomicReference<String> failureReason = new AtomicReference<>();

      RecordedMessage(String address, Object body) {
         this.address = address;
         this.body = body;
      }

      @Override
      public String toString() {
         String what = body == null ? "an undecodable body" : body.getClass().getSimpleName();
         String how = failed.get() ? " (failed: " + failureReason.get() + ")"
               : replied.get() ? "" : " (never answered)";
         return what + " on " + address + how;
      }
   }

   private interface StartAgent {
      DeployedAgent start(Agent agent, Consumer<Throwable> exceptionHandler);
   }

   private static class FakeDeployer implements Deployer {
      private final StartAgent onStart;

      FakeDeployer(StartAgent onStart) {
         this.onStart = onStart;
      }

      @Override
      public DeployedAgent start(Agent agent, String runId, Benchmark benchmark, Consumer<Throwable> exceptionHandler) {
         return onStart.start(agent, exceptionHandler);
      }

      @Override
      public boolean hasControllerLog() {
         return false;
      }

      @Override
      public void downloadControllerLog(long offset, long maxLength, String destinationFile,
            Handler<AsyncResult<Void>> handler) {
         throw new UnsupportedOperationException();
      }

      @Override
      public void downloadAgentLog(DeployedAgent deployedAgent, long offset, long maxLength, String destinationFile,
            Handler<AsyncResult<Void>> handler) {
         throw new UnsupportedOperationException();
      }

      @Override
      public void close() {
      }
   }
}
