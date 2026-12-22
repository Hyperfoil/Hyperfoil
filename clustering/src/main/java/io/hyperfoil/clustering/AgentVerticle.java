package io.hyperfoil.clustering;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.hyperfoil.Hyperfoil;
import io.hyperfoil.api.BenchmarkExecutionException;
import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.session.PhaseInstance;
import io.hyperfoil.clustering.messages.AgentControlMessage;
import io.hyperfoil.clustering.messages.AgentHello;
import io.hyperfoil.clustering.messages.AgentReadyMessage;
import io.hyperfoil.clustering.messages.ErrorMessage;
import io.hyperfoil.clustering.messages.PhaseChangeMessage;
import io.hyperfoil.clustering.messages.PhaseControlMessage;
import io.hyperfoil.clustering.messenger.EventBusMessenger;
import io.hyperfoil.clustering.messenger.IncomingMessage;
import io.hyperfoil.clustering.messenger.Messenger;
import io.hyperfoil.clustering.messenger.RemoteFailureException;
import io.hyperfoil.clustering.messenger.Subscription;
import io.hyperfoil.core.impl.SimulationRunner;
import io.hyperfoil.core.util.CountDown;
import io.hyperfoil.impl.Util;
import io.hyperfoil.internal.Properties;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;

public class AgentVerticle extends AbstractVerticle {
   private static Logger log = LogManager.getLogger(AgentVerticle.class);

   private String name;
   private String deploymentId;
   private String nodeId = "in-vm";
   private String runId;
   private Messenger messenger;

   private SimulationRunner runner;
   private Subscription controlFeedConsumer;
   private long statsTimerId = -1;
   private RequestStatsSender requestStatsSender;
   private CountDown statisticsCountDown;
   private SessionStatsSender sessionStatsSender;
   private ConnectionStatsSender connectionStatsSender;
   private final AtomicBoolean abortInitiated = new AtomicBoolean();

   @Override
   public void start() {
      String vertxDeploymentId = deploymentID();
      name = context.config().getString("name");
      if (name == null) {
         name = Properties.get(Properties.AGENT_NAME, null);
      }
      if (name == null) {
         try {
            name = InetAddress.getLocalHost().getHostName();
         } catch (UnknownHostException e) {
            log.debug("Cannot deduce name from host name", e);
            name = vertxDeploymentId;
         }
      }
      runId = context.config().getString("runId");
      if (runId == null) {
         runId = Properties.get(Properties.RUN_ID, null);
         if (runId == null) {
            throw new IllegalStateException("No run ID defined for this agent.");
         }
      }
      messenger = createMessenger();
      nodeId = messenger.nodeId();
      // Vert.x 4.5.26+ deployment IDs are local to a JVM in this setup; agent control addresses must be cluster-wide unique.
      deploymentId = agentControlAddress(vertxDeploymentId);
      log.info("Agent {} for run {} uses control address {} (Vert.x deployment ID {}, node ID {})", name, runId,
            deploymentId, vertxDeploymentId, nodeId);

      messenger.onMessage(deploymentId, message -> {
         try {
            Object body = message.body();
            if (body instanceof AgentControlMessage controlMessage) {
               handleAgentControlMessage(message, controlMessage);
            } else {
               log.error("{} Failed to decode message body (received: {})",
                     deploymentId, body == null ? "null" : body.getClass().getName());
               message.fail("Could not decode message body. Does this Agent have the same version as the Controller?");
            }
         } catch (Throwable t) {
            log.error("Processing of message failed", t);
            message.fail(Util.explainCauses(t));
         }
      });

      vertx.setPeriodic(1000, timerId -> {
         if (log.isDebugEnabled()) {
            log.debug("Sending AgentHello with deploymentId={}, name={}, nodeId={}", deploymentId, name, nodeId);
         }
         // No abortRun here: before registration the controller has no agent to attach an ErrorMessage to, so
         // the run is failed by the deployment timeout instead. Log it so the retry loop is not silent.
         messenger.request(Feeds.DISCOVERY, new AgentHello(name, nodeId, deploymentId, runId),
               e -> log.error("{} Cannot encode AgentHello; this agent will never register and the controller "
                     + "will fail the run when deployment times out.", deploymentId, e))
               .onComplete(reply -> {
                  log.trace("{} Pinging controller", deploymentId);
                  if (reply.succeeded()) {
                     log.info("{} Got reply from controller.", deploymentId);
                     vertx.cancelTimer(timerId);
                     return;
                  }
                  Throwable cause = reply.cause();
                  if (cause instanceof RemoteFailureException) {
                     // The controller rejected us; it says why. This is retryable - it happens while
                     // the controller cannot route back to this node yet - so keep saying hello.
                     log.info("{} Controller refused the registration: {}", deploymentId, cause.getMessage());
                  } else {
                     log.info("{} Failed to register: {}", deploymentId, cause);
                  }
               });
      });
   }

   /**
    * Fails the run because a message could not be put on the wire, could not be applied, or was not confirmed
    * by the controller. Continuing would mean reporting numbers that silently omit whatever was dropped, so
    * the run has to end instead.
    *
    * @param what the message that failed, e.g. "connection statistics"
    */
   private void abortRun(String what, Throwable cause) {
      // This can run on the verticle context or on the runner's watchdog threads. Only the first
      // failure matters; the guard must be atomic.
      if (!abortInitiated.compareAndSet(false, true)) {
         log.debug("{} Abort already initiated; ignoring failure handling {}", deploymentId, what, cause);
         return;
      }
      BenchmarkExecutionException error = new BenchmarkExecutionException(
            "Failure handling " + what + "; the run cannot produce valid results.", cause);
      log.error("{} Aborting the run", deploymentId, error);
      // The controller must confirm the abort, too. A one-way send would vanish when the controller cannot
      // decode the message, e.g. when the error carries a class it cannot load: the deploy timeout is
      // already cancelled, the controller records nothing, and the run waits forever. The confirmed
      // request also catches a transport that throws instead of returning a failed future; the plain
      // two-argument request would let the throw escape after the guard above, and the agent would
      // stay alive without ever reporting anything.
      messenger.request(Feeds.RESPONSE, new ErrorMessage(deploymentId, runId, error, true),
            "the abort report", (ignored, failure) -> cannotReportAbort(failure));
   }

   /**
    * Last resort when the abort notification cannot reach the controller either. Nothing this agent reports
    * can be trusted anymore, so it must not keep running.
    */
   private void cannotReportAbort(Throwable cause) {
      if (vertx.isClustered()) {
         // Leaving the cluster is the signal that is left: ControllerVerticle.nodeLeft
         // marks the agent failed and stops the run.
         log.error("{} Cannot report the failure over the event bus; leaving the cluster instead", deploymentId, cause);
         Hyperfoil.shutdownVertx(vertx);
      } else {
         // No cluster to leave here: in local (in-VM) mode this Vert.x instance is shared with the
         // controller, and closing it would end the controller too. Undeploy - the same local
         // teardown the STOP command uses - so at least the agent stops producing results that
         // cannot be trusted. The controller is not told; it keeps the run open until that run is
         // stopped manually.
         log.error("{} Cannot report the failure over the event bus; undeploying the agent instead", deploymentId, cause);
         vertx.undeploy(deploymentID())
               .onFailure(err -> log.error("{} Cannot undeploy the agent", deploymentId, err));
      }
   }

   /**
    * Reports an error the runner noticed without ending the run, e.g. a watchdog complaint. If the controller
    * does not confirm the report the run is aborted. Package-private so tests can invoke it directly; in
    * production only the watchdogs call it.
    */
   void reportRunError(Throwable error) {
      messenger.request(Feeds.RESPONSE, new ErrorMessage(deploymentId, runId, error, false),
            "a run error report", this::abortRun);
   }

   /**
    * The messenger this verticle talks to the controller over.
    */
   Messenger createMessenger() {
      return new EventBusMessenger(vertx);
   }

   private String agentControlAddress(String vertxDeploymentId) {
      return "__hyperfoil.agent." + runId + "." + name + "." + nodeId + "." + vertxDeploymentId;
   }

   private void handleAgentControlMessage(IncomingMessage message, AgentControlMessage controlMessage) {
      log.info("handleAgentControlMessage received command: {} for agent {}, runner is null: {}", controlMessage.command(),
            deploymentId, runner == null);
      switch (controlMessage.command()) {
         case INITIALIZE:
            log.info("Initializing agent, runner is null: {}", runner == null);
            try {
               initBenchmark(controlMessage.benchmark(), controlMessage.agentId());
               log.info("Initialization completed for {}", deploymentId);
               message.reply("OK");
            } catch (Throwable e) {
               log.error("Failed to initialize agent", e);
               message.fail(Util.explainCauses(e));
            }
            break;
         case STOP:
            // collect stats one last time before acknowledging termination
            log.info("Received agent reset, runner is null: {}", runner == null);
            try {
               if (statsTimerId >= 0) {
                  vertx.cancelTimer(statsTimerId);
               }
               CountDown completion = new CountDown(result -> {
                  // Nothing is sent from here on. Any exchange failing from now on carries a
                  // stale reply the controller already handled, and a late abort report would
                  // mark a finished run failed. Set before the acknowledgement: a watchdog
                  // thread can fire while it is written, and the acknowledgement itself never
                  // aborts - its catch block only logs.
                  abortInitiated.set(true);
                  try {
                     if (result.succeeded()) {
                        message.reply("OK");
                     } else {
                        // Must not reply with the Throwable itself: there is no codec for it, so on a
                        // clustered bus the reply would throw here and the controller would never hear back.
                        message.fail(Util.explainCauses(result.cause()));
                     }
                  } catch (Throwable e) {
                     log.error("Cannot acknowledge the agent stop", e);
                  }
                  if (vertx.isClustered()) {
                     // Give the message some time to be sent
                     vertx.setTimer(1000, id -> Hyperfoil.shutdownVertx(vertx));
                  } else {
                     vertx.undeploy(deploymentID());
                  }
               }, 1);
               if (runner != null) {
                  // TODO: why do we have to visit&send stats here?
                  if (log.isDebugEnabled()) {
                     log.debug("Sending remaining statistics");
                  }
                  runner.visitStatistics(requestStatsSender);
                  requestStatsSender.send(completion);
                  requestStatsSender.sendPhaseComplete(null, completion);
                  runner.shutdown();
               }
               if (controlFeedConsumer != null) {
                  controlFeedConsumer.unregister();
               }
               controlFeedConsumer = null;
               runner = null;
               requestStatsSender = null;
               if (statisticsCountDown != null) {
                  statisticsCountDown.setHandler(result -> completion.countDown());
                  statisticsCountDown.countDown();
               } else {
                  completion.countDown();
               }
            } catch (Throwable e) {
               log.error("Exception thrown when stopping the agent", e);
               message.fail(Util.explainCauses(e));
            }
            break;
         case LIST_SESSIONS:
            log.debug("Listing sessions...");
            try {
               ArrayList<String> sessions = new ArrayList<>();
               boolean includeInactive = controlMessage.includeInactive();
               runner.visitSessions(s -> {
                  if (s.isActive() || includeInactive) {
                     sessions.add(s.toString());
                  }
               });
               message.reply(sessions);
            } catch (Throwable e) {
               log.error("Exception thrown when listing sessions", e);
               message.fail(Util.explainCauses(e));
            }
            break;
         case LIST_CONNECTIONS:
            log.debug("Listing connections...");
            try {
               message.reply(runner.listConnections());
            } catch (Throwable e) {
               log.error("Exception thrown when listing connections", e);
               message.fail(Util.explainCauses(e));
            }
            break;
      }
   }

   private Subscription listenOnControl() {
      return messenger.onMessage(Feeds.control(runId), message -> {
         // There is no reply to fail and Vert.x does not hand an exception to the exception handler either.
         // Without the abort, the controller would wait forever for a phase that never changes status.
         Object body = message.body();
         if (body instanceof PhaseControlMessage controlMessage) {
            try {
               if (log.isDebugEnabled()) {
                  log.debug("Received command: {}", controlMessage.command());
               }
               applyControl(controlMessage);
            } catch (Throwable t) {
               abortRun("the " + controlMessage.command() + " control message for phase " + controlMessage.phase(), t);
            }
         } else {
            // The body is null when it could not be decoded
            String what = body == null
                  ? "a control message that could not be decoded (does this Agent have the same version as the Controller?)"
                  : "an unexpected control message of type " + body.getClass().getName();
            abortRun(what, null);
         }
      });
   }

   private void applyControl(PhaseControlMessage controlMessage) {
      switch (controlMessage.command()) {
         case RUN:
            if (controlMessage.globalData() != null) {
               runner.addGlobalData(controlMessage.globalData());
            }
            runner.startPhase(controlMessage.phase());
            break;
         case FINISH:
            runner.finishPhase(controlMessage.phase());
            break;
         case TRY_TERMINATE:
            runner.tryTerminatePhase(controlMessage.phase());
            break;
         case TERMINATE:
            runner.terminatePhase(controlMessage.phase());
            break;
      }
   }

   @Override
   public void stop() {
      if (runner != null) {
         runner.shutdown();
      }
   }

   private void initBenchmark(Benchmark benchmark, int agentId) {
      log.info("initBenchmark called for {}, current runner status: {}", agentId, runner != null ? "NOT NULL" : "NULL");
      if (runner != null) {
         throw new IllegalStateException("Another simulation is running!");
      }

      Context context = vertx.getOrCreateContext();

      log.info("Creating SimulationRunner for {}", agentId);
      runner = new SimulationRunner(benchmark, runId, agentId, this::reportRunError);
      controlFeedConsumer = listenOnControl();
      requestStatsSender = new RequestStatsSender(benchmark, messenger, deploymentId, runId, this::abortRun);
      statisticsCountDown = new CountDown(1);
      sessionStatsSender = new SessionStatsSender(messenger, deploymentId, runId, this::abortRun);
      connectionStatsSender = new ConnectionStatsSender(messenger, deploymentId, runId, this::abortRun);

      runner.setControllerListener((phase, status, sessionLimitExceeded, error, globalData) -> {
         log.debug("{} changed phase {} to {}", deploymentId, phase, status);
         log.debug("New global data is {}", globalData);
         String cpuUsage = runner.getCpuUsage(phase.name());
         CompletableFuture<Void> future = new CompletableFuture<>();
         // All event bus operations to run sequentially on the event loop thread to avoid race conditions.
         context.runOnContext(nil -> {
            if (status == PhaseInstance.Status.TERMINATED) {
               if (runner != null) {
                  // The method visitStatistics() is a simple loop that iterates through statistics and calls the consumer's accept() method synchronously.
                  runner.visitStatistics(phase, requestStatsSender);
               }
               log.debug("Sending remaining statistics when status={}", status);
               requestStatsSender.send(statisticsCountDown);
               requestStatsSender.sendPhaseComplete(phase, statisticsCountDown);
               log.debug("Finish sending remaining statistics when status={}", status);
            }
            if (error != null) {
               // Logged here, not only in the message: if that notice is not confirmed either, the
               // abort that follows names the notice, and the error itself would be lost otherwise.
               log.error("{} Phase {} failed", deploymentId, phase.name(), error);
            }
            messenger.request(Feeds.RESPONSE, new PhaseChangeMessage(deploymentId, runId, phase.name(), status,
                  sessionLimitExceeded, cpuUsage, error, globalData),
                  "the phase-change notice for phase " + phase.name(), this::abortRun)
                  .onComplete(ar -> {
                     if (ar.succeeded()) {
                        future.complete(null);
                     } else {
                        future.completeExceptionally(ar.cause());
                     }
                  });
         });
         return future;
      });
      runner.init();

      assert context.isEventLoopContext();
      statsTimerId = vertx.setPeriodic(benchmark.statisticsCollectionPeriod(), timerId -> {
         if (log.isDebugEnabled()) {
            log.debug("Collecting statistics");
         }
         runner.visitStatistics(requestStatsSender);
         requestStatsSender.send(statisticsCountDown);
         runner.visitSessionPoolStats(sessionStatsSender);
         sessionStatsSender.send();
         runner.visitConnectionStats(connectionStatsSender);
         connectionStatsSender.send();
         if (log.isDebugEnabled()) {
            log.debug("Finished collecting statistics");
         }
      });

      runner.openConnections(vertx::executeBlocking, result -> {
         if (result.succeeded()) {
            messenger.request(Feeds.RESPONSE, new AgentReadyMessage(deploymentId, runId),
                  "the agent-ready notification", this::abortRun);
         } else {
            // Logged here, not only in the ErrorMessage: if that report is not confirmed either,
            // the abort that follows names the report, and the connection error itself would be
            // lost otherwise.
            log.error("{} Cannot open connections", deploymentId, result.cause());
            // The guard is set only once the report is accepted: a rejected report must still fall
            // back to abortRun. Once accepted, the controller tears the run down, and a later
            // failure must not send a second fatal report for a run that is already finished.
            messenger.request(Feeds.RESPONSE, new ErrorMessage(deploymentId, runId, result.cause(), true),
                  "the connection-failure report", this::abortRun)
                  .onSuccess(ignored -> abortInitiated.set(true));
         }
      });
   }
}
