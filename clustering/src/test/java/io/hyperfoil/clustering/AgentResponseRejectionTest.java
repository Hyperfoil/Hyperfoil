package io.hyperfoil.clustering;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.hyperfoil.api.BenchmarkExecutionException;
import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.clustering.messages.AgentControlMessage;
import io.hyperfoil.clustering.messages.AgentReadyMessage;
import io.hyperfoil.clustering.messages.ErrorMessage;
import io.hyperfoil.clustering.messages.PhaseChangeMessage;
import io.hyperfoil.clustering.messages.PhaseControlMessage;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.json.JsonObject;

/**
 * A message on the response feed that the controller cannot process - most plausibly one it cannot decode,
 * e.g. an error carrying a class only the agent knows - must not leave the run waiting forever: the deploy
 * timeout is already cancelled, and no other timer on the controller covers these messages. The controller
 * fails the reply; the agent must notice, abort the run and report a fatal error the controller can decode.
 * When even that report is rejected, the agent must tear itself down so the controller stops the run when
 * the node leaves the cluster.
 */
public class AgentResponseRejectionTest extends AgentVerticleTestBase {
   private static final String DECODE_FAILURE = "Could not decode AgentStatusMessage. "
         + "Does this Agent have the same version as the Controller?";

   @Test
   public void aRejectedReadyNoticeMustAbortTheRun() throws Exception {
      List<ErrorMessage> errors = new CopyOnWriteArrayList<>();
      AtomicInteger pings = new AtomicInteger();
      // Plays the controller's response-feed handler: it rejects the ready notice the way it does when
      // the body does not decode, and accepts the abort report. Discovery pings are counted, not
      // answered, so the agent keeps sending them: one arriving after the abort proves the agent stays up.
      vertx.eventBus().consumer(Feeds.RESPONSE, msg -> {
         if (msg.body() instanceof AgentReadyMessage) {
            msg.fail(1, DECODE_FAILURE);
         } else if (msg.body() instanceof ErrorMessage) {
            errors.add((ErrorMessage) msg.body());
            msg.reply("OK");
         } else {
            msg.reply("OK");
         }
      });
      vertx.eventBus().consumer(Feeds.DISCOVERY, msg -> pings.incrementAndGet());

      String agentId = deployAgent();

      ErrorMessage abort = awaitError(errors, "the agent-ready notification");
      assertTrue(abort.isFatal(), "the abort must be fatal");
      // The abort report was accepted, so the agent must stay up. The reply reaches the agent moments
      // after the abort, but the first ping counted here may already have been in flight before the
      // agent processed that reply; a second ping is a full ping period later, past the point where
      // a wrongly torn-down agent would have gone.
      int pingsAtAbort = pings.get();
      awaitUntil("two discovery pings after the abort", () -> pings.get() - pingsAtAbort >= 2);
      assertTrue(vertx.deploymentIDs().contains(agentId), "the agent must stay up after an accepted abort");
   }

   @Test
   public void aFailureAfterAConfirmedAbortIsSuppressed() throws Exception {
      List<ErrorMessage> errors = new CopyOnWriteArrayList<>();
      List<Object> phaseChanges = new CopyOnWriteArrayList<>();
      AtomicInteger pings = new AtomicInteger();
      vertx.eventBus().consumer(Feeds.RESPONSE, msg -> {
         if (msg.body() instanceof AgentReadyMessage || msg.body() instanceof PhaseChangeMessage) {
            if (msg.body() instanceof PhaseChangeMessage) {
               phaseChanges.add(msg.body());
            }
            msg.fail(1, DECODE_FAILURE);
         } else if (msg.body() instanceof ErrorMessage) {
            errors.add((ErrorMessage) msg.body());
            msg.reply("OK");
         } else {
            msg.reply("OK");
         }
      });
      vertx.eventBus().consumer(Feeds.DISCOVERY, msg -> pings.incrementAndGet());

      AgentVerticle agent = new AgentVerticle();
      String agentId = deployAgent(agent, benchmark("agent-response-rejection"));

      // The ready notice is rejected, the abort report is accepted: the run is aborted with one
      // fatal report, and the agent stays up.
      awaitError(errors, "the agent-ready notification");

      // The controller starts a phase anyway, and its notice is rejected too. The abort already
      // reported the failure, so the agent must not send a second fatal report or tear itself down.
      vertx.eventBus().publish(Feeds.control(RUN_ID),
            new PhaseControlMessage(PhaseControlMessage.Command.RUN, "main", null));
      awaitUntil("the rejected phase-change notice to arrive", () -> !phaseChanges.isEmpty());

      // On a busy machine a watchdog reports errors through the same path after the abort. Injecting
      // one makes that noise deterministic; it must not count as a second report of the failure.
      agent.reportRunError(new BenchmarkExecutionException("a watchdog error"));
      awaitUntil("the watchdog error to arrive",
            () -> errors.stream().anyMatch(e -> names(e, "a watchdog error")));

      // A second report would be sent moments after the rejection; two pings are a full period
      // later, past that point.
      int pingsAtRejection = pings.get();
      awaitUntil("two discovery pings after the rejection", () -> pings.get() - pingsAtRejection >= 2);
      List<ErrorMessage> fatalErrors = errors.stream().filter(ErrorMessage::isFatal).toList();
      assertEquals(1, fatalErrors.size(), () -> "the failure must be reported once: " + errors);
      assertTrue(vertx.deploymentIDs().contains(agentId), "the agent must stay up");
   }

   @Test
   public void aRejectedPhaseChangeMustAbortTheRun() throws Exception {
      List<ErrorMessage> errors = new CopyOnWriteArrayList<>();
      List<Object> readyNotices = new CopyOnWriteArrayList<>();
      vertx.eventBus().consumer(Feeds.RESPONSE, msg -> {
         if (msg.body() instanceof PhaseChangeMessage) {
            msg.fail(1, DECODE_FAILURE);
         } else if (msg.body() instanceof ErrorMessage) {
            errors.add((ErrorMessage) msg.body());
            msg.reply("OK");
         } else {
            if (msg.body() instanceof AgentReadyMessage) {
               readyNotices.add(msg.body());
            }
            msg.reply("OK");
         }
      });

      deployAgent();

      // The controller starts a phase only after the agent reported readiness; wait for that too, so
      // the phase does not race the connection initialization.
      awaitUntil("the agent to report readiness", () -> !readyNotices.isEmpty());

      vertx.eventBus().publish(Feeds.control(RUN_ID),
            new PhaseControlMessage(PhaseControlMessage.Command.RUN, "main", null));

      ErrorMessage abort = awaitError(errors, "the phase-change notice for phase main");
      assertTrue(abort.isFatal(), "the abort must be fatal");
   }

   @Test
   public void aRejectedRunErrorReportAbortsTheRun() throws Exception {
      List<ErrorMessage> errors = new CopyOnWriteArrayList<>();
      List<Object> readyNotices = new CopyOnWriteArrayList<>();
      vertx.eventBus().consumer(Feeds.RESPONSE, msg -> {
         if (msg.body() instanceof ErrorMessage errorMessage && !errorMessage.isFatal()) {
            errors.add(errorMessage);
            msg.fail(1, DECODE_FAILURE);
         } else {
            if (msg.body() instanceof ErrorMessage) {
               errors.add((ErrorMessage) msg.body());
            } else if (msg.body() instanceof AgentReadyMessage) {
               readyNotices.add(msg.body());
            }
            msg.reply("OK");
         }
      });

      AgentVerticle agent = new AgentVerticle();
      deployAgent(agent, benchmark("agent-response-rejection"));
      awaitUntil("the agent to report readiness", () -> !readyNotices.isEmpty());

      // The runner reports a watchdog complaint without ending the run; the controller rejects it,
      // so the run is aborted with a fatal report the controller can decode.
      agent.reportRunError(new BenchmarkExecutionException("a watchdog error"));

      ErrorMessage abort = awaitError(errors, "a run error report");
      assertTrue(abort.isFatal(), "the abort must be fatal");
   }

   @Test
   public void anAcceptedConnectionFailureReportIsNotFollowedByAnAbort() throws Exception {
      List<ErrorMessage> errors = new CopyOnWriteArrayList<>();
      AtomicInteger pings = new AtomicInteger();
      vertx.eventBus().consumer(Feeds.RESPONSE, msg -> {
         if (msg.body() instanceof ErrorMessage errorMessage) {
            errors.add(errorMessage);
            if (!errorMessage.isFatal()) {
               // The controller cannot decode the watchdog error.
               msg.fail(1, DECODE_FAILURE);
               return;
            }
         }
         msg.reply("OK");
      });
      vertx.eventBus().consumer(Feeds.DISCOVERY, msg -> pings.incrementAndGet());

      AgentVerticle agent = new AgentVerticle();
      String agentId = deployAgent(agent, benchmarkWithFailingConnections("agent-connection-failure-accepted"));

      // openConnections fails, so the agent reports the connection failure instead of readiness.
      ErrorMessage failure = awaitError(errors, FailingConnectionsPlugin.CANNOT_CONNECT);
      assertTrue(failure.isFatal(), "the connection-failure report must be fatal");

      // The guard is set when the report's reply reaches the agent's event loop, which can happen after
      // this test sees the report. Two pings come from that same event loop, so they prove the reply was
      // processed; the watchdog error below must not be rejected before that.
      int pingsAtFailure = pings.get();
      awaitUntil("two discovery pings after the failure report", () -> pings.get() - pingsAtFailure >= 2);

      // A watchdog error follows; its own report is rejected. The run was already torn down by the
      // accepted connection-failure report, so the guard must suppress the second fatal report.
      agent.reportRunError(new BenchmarkExecutionException("a watchdog error"));
      awaitUntil("the watchdog error to arrive",
            () -> errors.stream().anyMatch(e -> names(e, "a watchdog error")));

      // The suppressed abort would be sent moments after the rejection; two pings are a full period
      // later, past that point. The agent stays up either way: the fatal report was accepted.
      int pingsAtReport = pings.get();
      awaitUntil("two discovery pings after the report", () -> pings.get() - pingsAtReport >= 2);
      List<ErrorMessage> fatalErrors = errors.stream().filter(ErrorMessage::isFatal).toList();
      assertEquals(1, fatalErrors.size(), () -> "the failure must be reported once: " + errors);
      assertTrue(vertx.deploymentIDs().contains(agentId), "the agent must stay up");
   }

   @Test
   public void aRejectedConnectionFailureReportAbortsTheRun() throws Exception {
      List<ErrorMessage> errors = new CopyOnWriteArrayList<>();
      vertx.eventBus().consumer(Feeds.RESPONSE, msg -> {
         if (msg.body() instanceof ErrorMessage errorMessage) {
            errors.add(errorMessage);
            if (names(errorMessage, FailingConnectionsPlugin.CANNOT_CONNECT)) {
               // The controller cannot decode the connection error.
               msg.fail(1, DECODE_FAILURE);
               return;
            }
         }
         msg.reply("OK");
      });

      deployAgent(new AgentVerticle(), benchmarkWithFailingConnections("agent-connection-failure-rejected"));

      // The rejected connection-failure report falls back to an abort the controller can decode.
      ErrorMessage fallback = awaitError(errors, "the connection-failure report");
      assertTrue(fallback.isFatal(), "the abort must be fatal");
   }

   @Test
   public void aRejectedAbortMustTearTheAgentDown() throws Exception {
      List<Object> sentMessages = new CopyOnWriteArrayList<>();
      vertx.eventBus().consumer(Feeds.RESPONSE, msg -> {
         sentMessages.add(msg.body());
         msg.fail(1, DECODE_FAILURE);
      });

      String agentId = deployAgent();

      awaitAgentGone(agentId);

      // The agent reported readiness first, then the fatal abort.
      assertFatalAbortFollowsReady(sentMessages);
   }

   @Test
   public void aFailureAfterTheAgentStoppedIsSuppressed() throws Exception {
      List<Object> readyNotices = new CopyOnWriteArrayList<>();
      List<ErrorMessage> errors = new CopyOnWriteArrayList<>();
      AtomicBoolean stopped = new AtomicBoolean();
      vertx.eventBus().consumer(Feeds.RESPONSE, msg -> {
         // Before the stop every report is accepted; afterwards the watchdog error below is rejected
         // the way the controller rejects a body it cannot decode.
         if (stopped.get() && msg.body() instanceof ErrorMessage errorMessage && !errorMessage.isFatal()) {
            errors.add(errorMessage);
            msg.fail(1, DECODE_FAILURE);
         } else {
            if (msg.body() instanceof ErrorMessage) {
               errors.add((ErrorMessage) msg.body());
            } else if (msg.body() instanceof AgentReadyMessage) {
               readyNotices.add(msg.body());
            }
            msg.reply("OK");
         }
      });

      AgentVerticle agent = new AgentVerticle();
      String agentId = deployAgent(agent, benchmark("agent-response-rejection"));
      awaitUntil("the agent to report readiness", () -> !readyNotices.isEmpty());

      String agentAddress = "__hyperfoil.agent." + RUN_ID + ".test-agent.in-vm." + agentId;
      await(vertx.eventBus().request(agentAddress,
            new AgentControlMessage(AgentControlMessage.Command.STOP, 0, null)));
      awaitAgentGone(agentId);
      stopped.set(true);

      // A clustered agent stays deployed for a moment after the stop, and a failure surfacing in that
      // window would mark a finished run failed. The local agent is already undeployed here, so the
      // same report is driven from this thread; the guard the stop set must suppress its abort.
      agent.reportRunError(new BenchmarkExecutionException("a watchdog error"));
      awaitUntil("the watchdog error to arrive",
            () -> errors.stream().anyMatch(e -> names(e, "a watchdog error")));
      awaitPause(500);
      List<ErrorMessage> fatalErrors = errors.stream().filter(ErrorMessage::isFatal).toList();
      assertTrue(fatalErrors.isEmpty(), () -> "the stopped agent must not report a fatal failure: " + errors);
   }

   private String deployAgent() throws Exception {
      return deployAgent(new AgentVerticle(), benchmark("agent-response-rejection"));
   }

   private String deployAgent(AgentVerticle agent, Benchmark benchmark) throws Exception {
      JsonObject config = new JsonObject().put("name", "test-agent").put("runId", RUN_ID);
      String agentId = await(vertx.deployVerticle(agent, new DeploymentOptions().setConfig(config)));
      String agentAddress = "__hyperfoil.agent." + RUN_ID + ".test-agent.in-vm." + agentId;
      await(vertx.eventBus().request(agentAddress,
            new AgentControlMessage(AgentControlMessage.Command.INITIALIZE, 0, benchmark)));
      return agentId;
   }

   /**
    * Waits for the abort report naming the rejected message. The watchdogs can report other errors on a
    * busy machine, so this looks for ours instead of taking the first one.
    */
   private ErrorMessage awaitError(List<ErrorMessage> errors, String what) throws InterruptedException {
      awaitUntil("the abort to be reported: " + what, () -> errors.stream().anyMatch(e -> names(e, what)));
      return errors.stream().filter(e -> names(e, what)).findFirst().orElseThrow();
   }

   /** A report matches when its message names the exchange; a null error or message never matches. */
   private static boolean names(ErrorMessage error, String what) {
      return error.error() != null && error.error().getMessage() != null
            && error.error().getMessage().contains(what);
   }
}
