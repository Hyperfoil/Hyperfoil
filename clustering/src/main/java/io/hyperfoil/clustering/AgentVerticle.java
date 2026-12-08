package io.hyperfoil.clustering;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.hyperfoil.Hyperfoil;
import io.hyperfoil.api.BenchmarkExecutionException;
import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.session.ControllerListener;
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
import io.vertx.core.Promise;
import io.vertx.core.Vertx;

public class AgentVerticle extends AbstractVerticle {
   private static Logger log = LogManager.getLogger(AgentVerticle.class);

   private String name;
   private String deploymentId;
   private String nodeId = "in-vm";
   private String runId;
   private Messenger messenger;

   private SimulationRunner runner;
   private Subscription controlFeedConsumer;
   // Volatile like stopped below: stop() may run off the verticle context (see the tick comments
   // in stop()) and reads and resets both IDs there, so the values set on the context must be
   // visible to it.
   private volatile long statsTimerId = -1;
   private volatile long helloTimerId = -1;
   private RequestStatsSender requestStatsSender;
   private CountDown statisticsCountDown;
   private SessionStatsSender sessionStatsSender;
   private ConnectionStatsSender connectionStatsSender;
   // Volatile: read by callbacks that do not run on the verticle context - the open-connections
   // completion (worker pool), the run-error listener (watchdog threads) and the phase listener
   // (Netty session threads) - and re-read after the hop onto the context.
   private volatile boolean stopped;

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
      messenger = createMessenger(vertx);
      nodeId = messenger.nodeId();
      // Vert.x 4.5.26+ deployment IDs are local to a JVM in this setup; agent control addresses must be cluster-wide unique.
      deploymentId = agentControlAddress(vertxDeploymentId);
      log.info("Agent {} for run {} uses control address {} (Vert.x deployment ID {}, node ID {})", name, runId,
            deploymentId, vertxDeploymentId, nodeId);

      messenger.onMessage(deploymentId, message -> {
         try {
            AgentControlMessage controlMessage = (AgentControlMessage) message.body();
            if (controlMessage == null) {
               log.error("{} Failed to decode message body", deploymentId);
               message.fail("Could not decode message body. Does this Agent have the same version as the Controller?");
               return;
            }
            handleAgentControlMessage(message, controlMessage);
         } catch (Throwable t) {
            log.error("Processing of message failed", t);
            message.fail(Util.explainCauses(t));
         }
      });

      helloTimerId = vertx.setPeriodic(1000, timerId -> {
         if (stopped) {
            // A tick that slipped past the cancellation in stop() - it may be called from another
            // thread, so a tick can be in flight while it runs - or was already queued when it ran.
            // The verticle is stopping, nobody should hear from it anymore.
            return;
         }
         if (log.isDebugEnabled()) {
            log.debug("Sending AgentHello with deploymentId={}, name={}, nodeId={}", deploymentId, name, nodeId);
         }
         // No abortRun here: before registration the controller has no agent to attach an ErrorMessage to, so
         // the run is failed by the deployment timeout instead. Log it so the retry loop is not silent.
         // The failure to put the hello on the wire is reported to the wire handler below and again in
         // the reply completion; the flag keeps the reply completion from logging the same cause twice.
         boolean[] notOnTheWire = new boolean[1];
         messenger.request(Feeds.DISCOVERY, new AgentHello(name, nodeId, deploymentId, runId),
               e -> {
                  if (stopped) {
                     // stop() ran between the tick's entry check above and this send - it can be called
                     // from another thread - and closed the messenger under it, so the send reports the
                     // closed messenger right here. Nobody should hear from a stopping agent: not this
                     // error log, and nothing the reply completion would add below.
                     return;
                  }
                  log.error("{} Cannot send AgentHello; this agent will never register and the controller "
                        + "will fail the run when deployment times out.", deploymentId, e);
                  notOnTheWire[0] = true;
               })
               .onComplete(reply -> {
                  if (stopped) {
                     // The reply - or its timeout - can arrive after stop(); nothing is left to register.
                     return;
                  }
                  log.trace("{} Pinging controller", deploymentId);
                  if (reply.succeeded()) {
                     log.info("{} Got reply from controller.", deploymentId);
                     vertx.cancelTimer(timerId);
                     helloTimerId = -1;
                  } else if (notOnTheWire[0]) {
                     // The hello never left this node; the wire handler above already logged this
                     // failure at ERROR, and this completion must not log the same cause a second
                     // time.
                     return;
                  } else if (reply.cause() instanceof RemoteFailureException remoteFailure) {
                     // The controller rejected us; it says why. This is retryable - it happens while
                     // the controller cannot route back to this node yet - so keep saying hello.
                     log.info("{} Controller refused the registration: {}", deploymentId, remoteFailure.getMessage());
                  } else {
                     log.info("{} Failed to register: {}", deploymentId, reply.cause());
                  }
               });
      });
   }

   /**
    * Fails the run because a message could not be put on the wire, or could not be applied. Continuing would mean
    * reporting numbers that silently omit whatever was dropped, so the run has to end instead.
    *
    * @param what the message that failed, e.g. "connection statistics"
    */
   void abortRun(String what, Throwable cause) {
      if (stopped) {
         ignoreAfterStop(what, cause);
         return;
      }
      BenchmarkExecutionException error = new BenchmarkExecutionException(
            "Failure handling " + what + "; the run cannot produce valid results.", cause);
      log.error("{} Aborting the run", deploymentId, error);
      messenger.send(Feeds.RESPONSE, new ErrorMessage(deploymentId, runId, error, true), e -> {
         if (stopped) {
            // Lost the race with stop(), which ran on the event loop between the entry check above and
            // this send: it set the flag and closed the messenger under the send, so the send reports
            // the closed messenger on the spot. stop() sets the flag before it closes, and this read
            // is ordered after seeing the close, so the re-check cannot miss it.
            ignoreAfterStop(what, e);
            return;
         }
         if (vertx.isClustered()) {
            // The abort notification cannot be encoded either, so nothing we put on the wire reaches
            // the controller. Leaving the cluster is the signal that is left: ControllerVerticle.nodeLeft
            // marks the agent failed and stops the run.
            log.error("{} Cannot report the failure over the wire; leaving the cluster instead", deploymentId, e);
            Hyperfoil.shutdownVertx(vertx);
         } else {
            // No cluster to leave here: in local (in-VM) mode this Vert.x instance is shared with the
            // controller, and closing it would end the controller too. Undeploy - the same local
            // teardown the STOP command uses - so at least the agent stops producing results that
            // cannot be trusted.
            log.error("{} Cannot report the failure over the wire; undeploying the agent instead", deploymentId, e);
            vertx.undeploy(deploymentID());
         }
      });
   }

   /**
    * A failure report that arrives once the agent is stopping. Either the report is late - from something
    * the shutdown did not cancel, like the open-connections callback on the worker pool or a session error
    * from a connection pool still draining - or stop() raced the report on the event loop and set the flag
    * while the message was being sent. The verticle is stopped or stopping, there is nothing left to
    * abort, and above all the shared in-VM Vert.x instance must not be taken down: that would end the
    * controller too.
    */
   private void ignoreAfterStop(String what, Throwable cause) {
      log.info("{} Ignoring the failure to send {} after the agent stopped: {}", deploymentId, what,
            cause.getMessage());
   }

   private String agentControlAddress(String vertxDeploymentId) {
      return "__hyperfoil.agent." + runId + "." + name + "." + nodeId + "." + vertxDeploymentId;
   }

   /**
    * The messenger this verticle talks to the controller over. Overridable so a test can wrap the real
    * transport and interleave a verticle stop into a single send - the exact race {@link #abortRun} must
    * survive between its {@code stopped} check and the send.
    */
   Messenger createMessenger(Vertx vertx) {
      return new EventBusMessenger(vertx);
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

   /**
    * Starts listening on the run's control feed. Package-private so a test can register the feed and
    * drive its handler the way the controller's messages arrive.
    */
   Subscription listenOnControl() {
      return messenger.onMessage(Feeds.control(runId), message -> {
         PhaseControlMessage controlMessage = (PhaseControlMessage) message.body();
         if (controlMessage == null) {
            // The body could not be decoded (e.g. a Hyperfoil version mismatch). The controller
            // publishes phase control, so there is no reply to fail - fail() would be a no-op - and
            // without this report the controller would wait forever for a phase that never changes
            // status; an unhandled NullPointerException here would leave the run in exactly that lull.
            log.error("{} Failed to decode a phase control message", deploymentId);
            abortRun("an undecodable phase control message",
                  new IllegalStateException("Does this Agent have the same version as the Controller?"));
            return;
         }
         if (log.isDebugEnabled()) {
            log.debug("Received command: {}", controlMessage.command());
         }
         try {
            applyControl(controlMessage);
         } catch (Throwable t) {
            // The exception would not reach anyone: there is no reply to fail and Vert.x does not hand it to the
            // exception handler either. The controller would wait forever for a phase that never changes status.
            abortRun("the " + controlMessage.command() + " control message for phase " + controlMessage.phase(), t);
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

   /**
    * Reports a non-fatal run error to the controller, e.g. from the jitter or CPU watchdog threads that
    * {@link SimulationRunner#shutdown()} sets down without joining them. Package-private so a test can
    * drive it the way those threads do.
    */
   Consumer<Throwable> runErrorListener() {
      return error -> {
         if (stopped) {
            // stop() set the flag before it started to shut the runner down, but the watchdog threads
            // are not joined by the shutdown: a check in flight slips into the window before the
            // messenger closes and would put a spurious error report on the still-open wire.
            ignoreAfterStop("a run error report", error);
            return;
         }
         messenger.send(Feeds.RESPONSE, new ErrorMessage(deploymentId, runId, error, false),
               e -> abortRun("a run error report", e));
      };
   }

   /**
    * Reports phase changes to the controller. Package-private so a test can drive it the way the runner
    * does.
    */
   ControllerListener controllerListener() {
      return (phase, status, sessionLimitExceeded, error, globalData) -> {
         if (stopped) {
            // The change fires once the agent is stopping - a watchdog check in flight during the
            // shutdown, or a Netty callback from a connection pool still draining. The report would go
            // out over the closed messenger or trip over the fields the STOP command tore down; a
            // stopped agent must stay silent instead.
            return Util.COMPLETED_VOID_FUTURE;
         }
         log.debug("{} changed phase {} to {}", deploymentId, phase, status);
         log.debug("New global data is {}", globalData);
         // The STOP command tears the runner down before anything detaches this listener: a change in
         // flight then has no runner to read the CPU usage from, and must not fail because of that.
         String cpuUsage = runner != null ? runner.getCpuUsage(phase.name()) : null;
         CompletableFuture<Void> future = new CompletableFuture<>();
         // All event bus operations to run sequentially on the event loop thread to avoid race conditions.
         context.runOnContext(nil -> {
            if (stopped) {
               // Queued while the agent was running, executing now that stop() has closed the
               // messenger: nobody can act on a phase change from a stopping agent, so the report is
               // dropped. The future is completed rather than left open: nothing joins it today, but
               // anything that ever does must not hang on a report nobody will send.
               future.complete(null);
               return;
            }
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
            messenger.request(Feeds.RESPONSE, new PhaseChangeMessage(deploymentId, runId, phase.name(), status,
                  sessionLimitExceeded, cpuUsage, error, globalData)).onComplete(ar -> {
                     if (ar.succeeded()) {
                        future.complete(null);
                     } else {
                        future.completeExceptionally(ar.cause());
                     }
                  });
         });
         return future;
      };
   }

   @Override
   public void stop(Promise<Void> stopPromise) {
      // Before anything else, so callbacks still in flight (open-connections on the worker pool, session
      // errors from connections) learn that the agent is done as soon as they run.
      stopped = true;
      // Both periodics send through the messenger this stop is about to close, and the statistics tick
      // would also visit the statistics of the runner shutting down below. A tick due in the stop's
      // window therefore reports failures nobody can act on anymore - the hello as "this agent will
      // never register", the statistics as a report abortRun must then drop. Both callbacks re-check
      // the flag for a tick in flight while this cancellation runs, and the resets keep a repeated
      // stop() from cancelling the same (idempotent, never reused) timer IDs again.
      if (helloTimerId >= 0) {
         vertx.cancelTimer(helloTimerId);
         helloTimerId = -1;
      }
      if (statsTimerId >= 0) {
         vertx.cancelTimer(statsTimerId);
         statsTimerId = -1;
      }
      if (runner != null) {
         runner.shutdown();
      }
      if (messenger == null) {
         // start() never got that far; there is nothing to tear down.
         stopPromise.complete();
         return;
      }
      // Wait for the unregistrations to settle: unregistering is asynchronous on a clustered transport
      // and bounded - the removal is published to the cluster's registration registry, without a
      // synchronous acknowledgment from every remote node - so chaining the stop on the completion
      // keeps the verticle from finishing while messages still arrive, without waiting on the whole
      // cluster. The second call after a first close simply returns the same in-flight completion.
      messenger.close().onComplete(closeResult -> {
         if (closeResult.failed()) {
            log.error("Cannot unregister the agent message handlers", closeResult.cause());
         }
         stopPromise.complete();
      });
   }

   private void initBenchmark(Benchmark benchmark, int agentId) {
      log.info("initBenchmark called for {}, current runner status: {}", agentId, runner != null ? "NOT NULL" : "NULL");
      if (runner != null) {
         throw new IllegalStateException("Another simulation is running!");
      }

      log.info("Creating SimulationRunner for {}", agentId);
      runner = new SimulationRunner(benchmark, runId, agentId, runErrorListener());
      controlFeedConsumer = listenOnControl();
      requestStatsSender = new RequestStatsSender(benchmark, messenger, deploymentId, runId, this::abortRun);
      statisticsCountDown = new CountDown(1);
      sessionStatsSender = new SessionStatsSender(messenger, deploymentId, runId, this::abortRun);
      connectionStatsSender = new ConnectionStatsSender(messenger, deploymentId, runId, this::abortRun);

      runner.setControllerListener(controllerListener());
      runner.init();

      assert context.isEventLoopContext();
      statsTimerId = vertx.setPeriodic(benchmark.statisticsCollectionPeriod(), timerId -> {
         if (stopped) {
            // Parity with the agent-hello callback: stop() cancels this timer on this context, but it
            // can also be invoked from another thread - a tick in flight then interleaves with it, and
            // nobody is left to report to, while the runner is shutting down under the same stop().
            return;
         }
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
         if (stopped) {
            // openConnections runs on the worker pool and is not cancelled by the shutdown; the verticle
            // is already stopped, so there is nobody left to report to.
            return;
         }
         if (result.succeeded()) {
            messenger.send(Feeds.RESPONSE, new AgentReadyMessage(deploymentId, runId),
                  e -> abortRun("the agent-ready notification", e));
         } else {
            messenger.send(Feeds.RESPONSE, new ErrorMessage(deploymentId, runId, result.cause(), true),
                  e -> abortRun("the connection-failure report", e));
         }
      });
   }
}
