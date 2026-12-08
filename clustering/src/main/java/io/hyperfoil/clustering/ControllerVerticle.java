package io.hyperfoil.clustering;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.hyperfoil.api.BenchmarkExecutionException;
import io.hyperfoil.api.config.Agent;
import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.config.BenchmarkSource;
import io.hyperfoil.api.config.Model;
import io.hyperfoil.api.config.Phase;
import io.hyperfoil.api.config.RunHook;
import io.hyperfoil.api.config.SessionLimitPolicy;
import io.hyperfoil.api.deployment.DeployedAgent;
import io.hyperfoil.api.deployment.Deployer;
import io.hyperfoil.api.session.GlobalData;
import io.hyperfoil.api.session.PhaseInstance;
import io.hyperfoil.clustering.messages.AgentControlMessage;
import io.hyperfoil.clustering.messages.AgentHello;
import io.hyperfoil.clustering.messages.AgentReadyMessage;
import io.hyperfoil.clustering.messages.AgentStatusMessage;
import io.hyperfoil.clustering.messages.ConnectionStatsMessage;
import io.hyperfoil.clustering.messages.DelayStatsCompletionMessage;
import io.hyperfoil.clustering.messages.ErrorMessage;
import io.hyperfoil.clustering.messages.PhaseChangeMessage;
import io.hyperfoil.clustering.messages.PhaseControlMessage;
import io.hyperfoil.clustering.messages.PhaseStatsCompleteMessage;
import io.hyperfoil.clustering.messages.RequestStatsMessage;
import io.hyperfoil.clustering.messages.SessionStatsMessage;
import io.hyperfoil.clustering.messages.StatsMessage;
import io.hyperfoil.clustering.messenger.EventBusMessenger;
import io.hyperfoil.clustering.messenger.IncomingMessage;
import io.hyperfoil.clustering.messenger.Messenger;
import io.hyperfoil.clustering.messenger.RemoteFailureException;
import io.hyperfoil.clustering.util.PersistenceUtil;
import io.hyperfoil.controller.CsvWriter;
import io.hyperfoil.controller.JsonLoader;
import io.hyperfoil.controller.JsonWriter;
import io.hyperfoil.controller.StatisticsStore;
import io.hyperfoil.core.hooks.ExecRunHook;
import io.hyperfoil.core.parser.BenchmarkParser;
import io.hyperfoil.core.parser.ParserException;
import io.hyperfoil.core.util.CountDown;
import io.hyperfoil.core.util.LowHigh;
import io.hyperfoil.impl.Util;
import io.hyperfoil.internal.Controller;
import io.hyperfoil.internal.Properties;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

public class ControllerVerticle extends AbstractVerticle {
   private static final Logger log = LogManager.getLogger(ControllerVerticle.class);
   private static final int MAX_IN_MEMORY_RUNS = Properties.getInt(Properties.MAX_IN_MEMORY_RUNS, 20);
   static final String DEFAULT_STATS_JSON = "all.json";

   private Messenger messenger;
   private ControllerServer server;
   private Deployer deployer;
   // Volatile: set first in stop() and read by the feed handlers and request completions that may still
   // be in flight while the stop tears the messenger down, so no run control or error recording blames
   // the deliberate shutdown. Most readers run on the verticle context, but the flag is the invariant
   // that must survive a callback racing the stop from any thread.
   private volatile boolean stopped;
   private final AtomicInteger runIds = new AtomicInteger();
   private final Map<String, Benchmark> benchmarks = new HashMap<>();
   private final Map<String, BenchmarkSource> templates = new HashMap<>();
   // Package-private: a lifecycle test arms it and asserts that stop() cancels it.
   long timerId = -1;

   Map<String, Run> runs = new HashMap<>();

   @Override
   public void init(Vertx vertx, Context context) {
      super.init(vertx, context);
      messenger = new EventBusMessenger(vertx);
   }

   @Override
   public void start(Promise<Void> future) {
      log.info("Starting in directory {}...", Controller.ROOT_DIR);
      CountDown startCountDown = new CountDown(ar -> {
         if (ar.succeeded()) {
            future.complete();
         } else {
            future.fail(ar.cause());
         }
      }, 2);
      server = new ControllerServer(this, startCountDown);
      vertx.exceptionHandler(throwable -> log.error("Uncaught error: ", throwable));
      if (Files.exists(Controller.RUN_DIR)) {
         try {
            Files.list(Controller.RUN_DIR).forEach(this::updateRuns);
         } catch (IOException e) {
            log.error("Could not list run dir contents", e);
         } catch (Exception e) {
            log.error("Cannot load previous runs from {}", Controller.RUN_DIR, e);
         }
      }
      //noinspection ResultOfMethodCallIgnored
      Controller.HOOKS_DIR.resolve("pre").toFile().mkdirs();
      //noinspection ResultOfMethodCallIgnored
      Controller.HOOKS_DIR.resolve("post").toFile().mkdirs();

      messenger.onMessage(Feeds.DISCOVERY, this::handleDiscovery);

      messenger.onMessage(Feeds.RESPONSE, this::handleResponse);

      messenger.onMessage(Feeds.STATS, this::handleStats);

      if (vertx.isClustered()) {
         for (Deployer.Factory deployerFactory : ServiceLoader.load(Deployer.Factory.class)) {
            log.debug("Found deployer {}", deployerFactory.name());
            if (Controller.DEPLOYER.equals(deployerFactory.name())) {
               deployer = deployerFactory.create();
               break;
            }
         }
         if (deployer == null) {
            throw new IllegalStateException(
                  "Hyperfoil is running in clustered mode but it couldn't load deployer '" + Controller.DEPLOYER + "'");
         }
      }
      // Deliberately outside the clustered check: the messenger makes this a no-op in local mode, and a
      // transport that runs multi-node without a Vert.x cluster manager still reports node departures.
      messenger.onNodeLeft(this::nodeLeft);

      if (!Controller.BENCHMARK_DIR.toFile().exists() && !Controller.BENCHMARK_DIR.toFile().mkdirs()) {
         log.error("Failed to create benchmark directory: {}", Controller.BENCHMARK_DIR);
      }
      startCountDown.increment();
      loadBenchmarks(startCountDown);
      startCountDown.countDown();
   }

   /**
    * Handles an agent's hello on the discovery feed. Package-private so a test can drive it the way an
    * agent's hello arrives.
    */
   void handleDiscovery(IncomingMessage message) {
      // Whoever sends a hello waits for the reply; an exception here would only leave it to time out, with
      // nothing in the log. Failing the reply gets the reason to the agent, which logs it and says hello again.
      if (stopped) {
         log.info("Ignoring a discovery message: the controller is stopping");
         message.fail("The controller is stopping");
         return;
      }
      try {
         Object body = message.body();
         if (body instanceof AgentHello hello) {
            handleAgentHello(message, hello);
         } else if (body == null) {
            // The body could not be decoded (e.g. a Hyperfoil version mismatch); the comment above is
            // exactly about this case, and without the failed reply the agent only ever times out.
            log.error("Failed to decode the agent hello");
            message.fail("Could not decode the hello message. Does this Agent have the same version as the Controller?");
         } else {
            log.error("Unknown message on discovery feed! {}", body);
            message.fail("Unexpected message on the discovery feed");
         }
      } catch (Throwable e) {
         log.error("Failed to process discovery message {}", message.body(), e);
         message.fail(Util.explainCauses(e));
      }
   }

   /**
    * Handles an agent's status report on the response feed. Package-private so a test can drive it the
    * way an agent's report arrives.
    */
   void handleResponse(IncomingMessage message) {
      // The agent sends these with request() and waits for the reply
      if (stopped) {
         log.info("Ignoring an agent status message: the controller is stopping");
         message.fail("The controller is stopping");
         return;
      }
      try {
         AgentStatusMessage msg = (AgentStatusMessage) message.body();
         if (msg == null) {
            // The body could not be decoded (e.g. a Hyperfoil version mismatch). Failing the reply gets
            // the reason to the agent instead of a reply that never comes.
            log.error("Failed to decode the agent status message");
            message.fail("Could not decode the status message. Does this Agent have the same version as the Controller?");
            return;
         }
         Run run = runs.get(msg.runId());
         if (run == null) {
            log.error("No run {}", msg.runId());
            message.reply("OK");
            return;
         }
         AgentInfo agent = run.agents.stream()
               .filter(a -> a.deploymentId != null && a.deploymentId.equals(msg.senderId())).findAny().orElse(null);
         if (agent == null) {
            log.error("No agent {} in run {}", msg.senderId(), run.id);
            message.reply("OK");
            return;
         }
         if (msg instanceof PhaseChangeMessage) {
            handlePhaseChange(run, agent, (PhaseChangeMessage) msg);
         } else if (msg instanceof ErrorMessage) {
            ErrorMessage errorMessage = (ErrorMessage) msg;
            run.errors.add(new Run.Error(agent, errorMessage.error()));
            if (errorMessage.isFatal()) {
               agent.status = AgentInfo.Status.FAILED;
               stopSimulation(run);
            }
         } else if (msg instanceof AgentReadyMessage) {
            agent.status = AgentInfo.Status.READY;
            if (run.agents.stream().allMatch(a -> a.status == AgentInfo.Status.READY)) {
               startSimulation(run);
            }
         } else {
            log.error("Unexpected type of message: {}", msg);
         }
         message.reply("OK");
      } catch (Throwable e) {
         log.error("Failed to process agent status message {}", message.body(), e);
         message.fail(Util.explainCauses(e));
      }
   }

   /**
    * Handles an agent's statistics on the stats feed. Package-private so a test can drive it the way an
    * agent's statistics arrive.
    */
   void handleStats(IncomingMessage message) {
      // The agent sends these with request() and counts the replies down before it acknowledges STOP,
      // so every path must answer - otherwise the agent hangs until the event bus reply timeout expires.
      // A failed reply is an answer too: it tells the agent the statistics were not recorded.
      if (stopped) {
         log.info("Ignoring a stats message: the controller is stopping");
         message.fail("The controller is stopping");
         return;
      }
      try {
         if (!(message.body() instanceof StatsMessage)) {
            // Not replying "OK" here: an undecodable or unknown message was not recorded, and
            // acknowledging it would hide the loss. Failing the reply tells the agent why.
            log.error("Unknown message type: {}", message.body());
            message.fail(message.body() == null
                  ? "Could not decode the stats message. Does this Agent have the same version as the Controller?"
                  : "Unexpected message type");
            return;
         }
         StatsMessage statsMessage = (StatsMessage) message.body();
         Run run = runs.get(statsMessage.runId);
         if (run != null) {
            String agentName = run.agents.stream()
                  .filter(ai -> ai.deploymentId != null && ai.deploymentId.equals(statsMessage.address))
                  .map(ai -> ai.name).findFirst().orElse("<unknown>");
            if (statsMessage instanceof RequestStatsMessage) {
               RequestStatsMessage rsm = (RequestStatsMessage) statsMessage;
               String phase = run.phase(rsm.phaseId);
               if (rsm.statistics != null) {
                  boolean added = run.statisticsStore().record(agentName, rsm.phaseId, rsm.stepId, rsm.metric,
                        rsm.statistics);
                  if (log.isDebugEnabled()) {
                     log.debug("Run {}: Received stats from {}({}): {}/{}/{}:{} ({} requests) - added:{}",
                           rsm.runId, agentName, rsm.address, phase, rsm.stepId, rsm.metric,
                           rsm.statistics.sequenceId, rsm.statistics.requestCount, added);
                  }
                  if (!added) {
                     // warning already logged
                     String errorMessage = String.format(
                           "Received statistics for %s/%d/%s:%d with %d requests but the statistics are already completed; these statistics won't be reported.",
                           phase, rsm.stepId, rsm.metric, rsm.statistics.sequenceId, rsm.statistics.requestCount);
                     log.error(errorMessage);
                     run.errors.add(new Run.Error(null, new BenchmarkExecutionException(errorMessage)));
                  }
               }
            } else if (statsMessage instanceof PhaseStatsCompleteMessage) {
               PhaseStatsCompleteMessage pscm = (PhaseStatsCompleteMessage) statsMessage;
               log.debug("Run {}: Received stats completion for phase {} from {}", run.id, pscm.phase, pscm.address);
               AgentInfo agent = run.agents.stream()
                     .filter(a -> a.deploymentId != null && a.deploymentId.equals(pscm.address)).findFirst().orElse(null);
               if (agent == null) {
                  log.error("Run {}: Cannot find agent {}", run.id, pscm.address);
               } else {
                  PhaseInstance.Status prevStatus = agent.phases.put(pscm.phase, PhaseInstance.Status.STATS_COMPLETE);
                  if (prevStatus == PhaseInstance.Status.STATS_COMPLETE) {
                     // TODO: the stats might be completed both regularly and when the agent receives STOP
                     log.info("Run {}: stats for phase {} are already completed, ignoring.", run.id, pscm.phase);
                  } else if (run.agents.stream().map(a -> a.phases.get(pscm.phase))
                        .allMatch(s -> s == PhaseInstance.Status.STATS_COMPLETE)) {
                     ControllerPhase controllerPhase = run.phases.get(pscm.phase);
                     if (controllerPhase != null) {
                        tryCompletePhase(run, pscm.phase, controllerPhase);
                     } else {
                        log.error("Run {}: Cannot find phase {}!", run.id, pscm.phase);
                     }
                  }
               }
            } else if (statsMessage instanceof SessionStatsMessage) {
               SessionStatsMessage sessionStatsMessage = (SessionStatsMessage) statsMessage;
               log.trace("Run {}: Received session pool stats from {}", sessionStatsMessage.runId,
                     sessionStatsMessage.address);
               for (Map.Entry<String, LowHigh> entry : sessionStatsMessage.sessionStats.entrySet()) {
                  run.statisticsStore().recordSessionStats(agentName, sessionStatsMessage.timestamp,
                        entry.getKey(), entry.getValue().low, entry.getValue().high);
               }
            } else if (statsMessage instanceof ConnectionStatsMessage) {
               ConnectionStatsMessage connectionStatsMessage = (ConnectionStatsMessage) statsMessage;
               log.trace("Run {}: Received connection stats from {}", connectionStatsMessage.runId,
                     connectionStatsMessage.address);
               run.statisticsStore().recordConnectionStats(agentName, connectionStatsMessage.timestamp,
                     connectionStatsMessage.stats);
            } else if (statsMessage instanceof DelayStatsCompletionMessage) {
               DelayStatsCompletionMessage delayStatsCompletionMessage = (DelayStatsCompletionMessage) statsMessage;
               String phase = run.phase(delayStatsCompletionMessage.phaseId);
               log.trace("Run {}: Received request for extension from {} for phase {} by {} ms",
                     delayStatsCompletionMessage.runId, delayStatsCompletionMessage.address,
                     phase, delayStatsCompletionMessage.delay);
               ControllerPhase controllerPhase = run.phases.get(phase);
               if (controllerPhase != null) {
                  controllerPhase.delayStatsCompletionUntil(
                        System.currentTimeMillis() + delayStatsCompletionMessage.delay);
               } else {
                  log.error("Run {}: Cannot find phase {}!", run.id, phase);
               }
            }
         } else {
            log.error("Unknown run {}", statsMessage.runId);
         }
         message.reply("OK");
      } catch (Throwable e) {
         log.error("Failed to process stats message {}", message.body(), e);
         message.fail(Util.explainCauses(e));
      }
   }

   private void tryCompletePhase(Run run, String phase, ControllerPhase controllerPhase) {
      long delay = controllerPhase.delayStatsCompletionUntil() == null ? -1
            : controllerPhase.delayStatsCompletionUntil() - System.currentTimeMillis();
      if (delay <= 0) {
         log.info("Run {}: completing stats for phase {}", run.id, phase);
         run.statisticsStore().completePhase(phase);
         if (!run.statisticsStore().validateSlas()) {
            log.info("SLA validation failed for {}", phase);
            controllerPhase.setFailed();
            if (run.benchmark.failurePolicy() == Benchmark.FailurePolicy.CANCEL) {
               failNotStartedPhases(run, controllerPhase);
            }
         }
      } else {
         log.info("Run {}: all agents completed stats for phase {} but delaying for {} ms", run.id, phase, delay);
         vertx.setTimer(delay, ignored -> tryCompletePhase(run, phase, controllerPhase));
      }
   }

   private void handleAgentHello(IncomingMessage message, AgentHello hello) {
      log.info("Received AgentHello from {} (nodeId={}, deploymentId={}, runId={})", hello.name(), hello.nodeId(),
            hello.deploymentId(), hello.runId());
      String runId = hello.runId();
      Run run = runs.get(runId);
      if (run == null) {
         log.error("Unknown run ID {}", runId);
         message.fail("Unknown run ID");
         return;
      }
      AgentInfo agentInfo = run.agents.stream().filter(a -> a.name.equals(hello.name())).findAny().orElse(null);
      if (agentInfo == null) {
         log.error("Unknown agent {} ({}/{})", hello.name(), hello.nodeId(), hello.deploymentId());
         message.fail("Unknown agent");
         return;
      }
      log.info("Agent {} status before: {}, runId={}", hello.name(), agentInfo.status, runId);
      if (agentInfo.status != AgentInfo.Status.STARTING) {
         log.info("Ignoring message, {} is not starting (status={})", agentInfo.name, agentInfo.status);
         message.reply("Ignoring");
         return;
      }
      if (!messenger.canReach(hello.nodeId())) {
         // The hello proves the agent can reach us, but not that we can reach the agent: right after a
         // cluster merge our cluster manager may not list the agent's node yet, and sending to its control
         // address would fail with NO_HANDLERS. Reject the registration; the agent re-sends hello every
         // second, and the deployment timeout still fails the run if the node never shows up.
         log.info("Agent {} is not reachable yet (node {} is not in our cluster view), waiting for it to say hello again",
               hello.name(), hello.nodeId());
         message.fail("Agent node is not in the controller's cluster view yet");
         return;
      }
      log.debug("Registering agent {} ({}/{})", hello.name(), hello.nodeId(), hello.deploymentId());
      agentInfo.nodeId = hello.nodeId();
      agentInfo.deploymentId = hello.deploymentId();
      agentInfo.status = AgentInfo.Status.REGISTERED;
      message.reply("Registered");

      if (run.agents.stream().allMatch(a -> a.status != AgentInfo.Status.STARTING)) {
         log.info("All agents registered, calling handleAgentsStarted");
         handleAgentsStarted(run);
      } else {
         log.debug("Waiting for registration from agents {}",
               run.agents.stream().filter(a -> a.status == AgentInfo.Status.STARTING).collect(Collectors.toList()));
      }
   }

   private void handlePhaseChange(Run run, AgentInfo agent, PhaseChangeMessage phaseChange) {
      String phase = phaseChange.phase();
      log.debug("{} Received phase change from {}: {} is {} (session limit exceeded={}, CPU usage={} errors={})", run.id,
            phaseChange.senderId(), phase, phaseChange.status(), phaseChange.sessionLimitExceeded(),
            phaseChange.cpuUsage(), phaseChange.getError());
      agent.phases.put(phase, phaseChange.status());
      ControllerPhase controllerPhase = run.phases.get(phase);
      if (phaseChange.cpuUsage() != null) {
         run.statisticsStore().recordCpuUsage(phaseChange.phase(), agent.name, phaseChange.cpuUsage());
      }
      if (phaseChange.sessionLimitExceeded()) {
         Phase def = controllerPhase.definition();
         SessionLimitPolicy sessionLimitPolicy = def.model instanceof Model.OpenModel
               ? ((Model.OpenModel) def.model).sessionLimitPolicy
               : null;
         if (sessionLimitPolicy == SessionLimitPolicy.CONTINUE) {
            log.warn("{} Phase {} session limit exceeded, continuing due to policy {}", run.id, def.name, sessionLimitPolicy);
            // We must not record this as a failure as StatisticsStore.validateSlas() would cancel the benchmark
         } else {
            run.statisticsStore().addFailure(def.name, null, controllerPhase.absoluteStartTime(), System.currentTimeMillis(),
                  "Exceeded session limit");
            log.info("{} Failing phase due to exceeded session limit.", run.id);
            controllerPhase.setFailed();
         }
      }
      if (phaseChange.getError() != null) {
         log.error("{} Failing phase {} as agent {} reports error: {}", run.id,
               controllerPhase.definition().name, agent.name, phaseChange.getError().getMessage());
         controllerPhase.setFailed();
         run.errors.add(new Run.Error(agent, phaseChange.getError()));
      }
      controllerPhase.addGlobalData(phaseChange.globalData());
      tryProgressStatus(run, phase);
      runSimulation(run);
   }

   /**
    * Called by the messenger when a node leaves the cluster; the messenger delivers this on the context
    * that registered it. Runs, agents and errors are event-loop-only state, and the hop below keeps the
    * method safe even when it is invoked from another thread - a misbehaving transport, or the direct
    * calls from the tests.
    */
   void nodeLeft(String nodeID) {
      context.runOnContext(nil -> {
         for (Run run : runs.values()) {
            if (run.terminateTime.future().isComplete()) {
               continue;
            }
            for (AgentInfo agent : run.agents) {
               if (Objects.equals(agent.nodeId, nodeID)) {
                  agent.status = AgentInfo.Status.FAILED;
                  run.errors
                        .add(new Run.Error(agent, new BenchmarkExecutionException("Agent unexpectedly left the cluster.")));
                  kill(run, result -> {
                     /* used version of checkstyle does not implement allowEmptyLambdas */
                  });
                  stopSimulation(run);
                  break;
               }
            }
         }
      });
   }

   void updateRuns(Path runDir) {
      File file = runDir.toFile();
      if (!file.getName().matches("[0-9A-F][0-9A-F][0-9A-F][0-9A-F]")) {
         return;
      }
      String runId = file.getName();
      int id = Integer.parseInt(runId, 16);
      if (id >= runIds.get()) {
         runIds.set(id + 1);
      }
      Path infoFile = runDir.resolve("info.json");
      JsonObject info = new JsonObject();
      if (infoFile.toFile().exists() && infoFile.toFile().isFile()) {
         try {
            info = new JsonObject(Files.readString(infoFile));
         } catch (Exception e) {
            log.error("Cannot read info for run {}", runId);
            return;
         }
      }
      String name = info.getString("benchmark", "<unknown>");
      JsonObject paramsObject = info.getJsonObject("params");
      Map<String, String> templateParams = paramsObject == null ? Collections.emptyMap()
            : paramsObject.getMap().entrySet().stream()
                  .collect(Collectors.toMap(Map.Entry::getKey, entry -> String.valueOf(entry.getValue())));
      Benchmark benchmark = Benchmark.empty(name, templateParams);
      Run run = new Run(runId, runDir, benchmark);
      run.statsSupplier = () -> loadStats(runDir.resolve(DEFAULT_STATS_JSON), benchmark);
      run.completed = true;
      run.startTime = info.getLong("startTime", 0L);
      run.terminateTime.complete(info.getLong("terminateTime", 0L));
      // Historical runs already have all.json on disk - nothing to wait for
      run.persisted = true;
      run.persistenceComplete.complete();
      run.description = info.getString("description");
      JsonArray errors = info.getJsonArray("errors");
      if (errors != null) {
         run.errors.addAll(errors.stream()
               .map(JsonObject.class::cast)
               .map(e -> new Run.Error(new AgentInfo(e.getString("agent"), -1), new Throwable(e.getString("msg"))))
               .collect(Collectors.toList()));
      }
      run.cancelled = info.getBoolean("cancelled", Boolean.FALSE);
      runs.put(runId, run);
   }

   private StatisticsStore loadStats(Path jsonPath, Benchmark benchmark) {
      File statsJson = jsonPath.toFile();
      if (!statsJson.exists() || !statsJson.isFile() || !statsJson.canRead()) {
         log.error("Cannot load stats from {}", jsonPath);
         return null;
      }
      log.info("Loading stats from {}", jsonPath);
      StatisticsStore store = new StatisticsStore(benchmark, f -> {
      });
      try {
         JsonLoader.read(Files.readString(jsonPath, StandardCharsets.UTF_8), store);
      } catch (Exception e) {
         log.error("Cannot load stats from {}", jsonPath, e);
         return null;
      }
      return store;
   }

   @Override
   public void stop(Promise<Void> stopFuture) throws Exception {
      // Before anything else, like AgentVerticle.stop(): whatever is still in flight - a request
      // completion, a message queued on the context, a callback hopping onto it - must learn that the
      // controller is done as soon as it runs, or it would act on a run over the messenger this stop is
      // about to close and blame the deliberate shutdown for the failure.
      stopped = true;
      if (deployer != null) {
         deployer.close();
      }
      // Refuse work from the outside in, so nothing new runs over the closed messenger: stop the HTTP
      // server, then cancel the timers, and only then close the messenger. close() rejects every
      // further send on the spot, so a request or a tick that lands between the server stop and the
      // close would abort a live run with "this messenger is closed" and write spurious errors into
      // the report the abort persists. A server that was never created - start() failed before it got
      // that far, and Vert.x still runs stop after a failed start - is handled below without a throw:
      // an exception inside these continuations vanishes into the future's exception handling and the
      // stop promise would never settle, hanging the undeploy.
      // The server stop's and the close's completions guarantee no particular thread; runs are
      // event-loop-only state, so the timer cancellations hop onto the context first, and the last
      // continuation only logs and settles the stop future.
      Future<Void> serverStop = server != null ? server.stop() : Future.succeededFuture();
      serverStop.onComplete(serverResult -> context.runOnContext(nil -> {
         if (timerId >= 0) {
            vertx.cancelTimer(timerId);
            timerId = -1;
         }
         for (Run run : runs.values()) {
            // A run the deploy timeout still guards would fire it over the closed messenger below;
            // a finished run's timer was cancelled already and its ID is stale.
            if (!run.terminateTime.future().isComplete() && run.deployTimerId >= 0) {
               vertx.cancelTimer(run.deployTimerId);
               // Reset like timerId above: a cancelled timer's ID must not look live again.
               run.deployTimerId = -1;
            }
         }
         // Unregistering is asynchronous on a clustered transport - asynchronous and bounded: the removal
         // is published to the cluster's registration registry, without a synchronous acknowledgment
         // from every remote node - so the stop future settles only once the close completes: it cannot
         // be done while messages still arrive. The event bus would unregister these consumers together
         // with the verticle anyway; closing here gives a transport without that cleanup rule the same
         // teardown.
         messenger.close().onComplete(closeResult -> {
            if (closeResult.failed()) {
               // Continue stopping either way: the Vert.x close after the undeploy cleans up the rest.
               log.error("Failed to unregister the controller message handlers", closeResult.cause());
            }
            if (serverResult.failed()) {
               stopFuture.fail(serverResult.cause());
            } else {
               stopFuture.complete();
            }
         });
      }));
   }

   private void tryProgressStatus(Run run, String phase) {
      PhaseInstance.Status minStatus = PhaseInstance.Status.TERMINATED;
      for (AgentInfo a : run.agents) {
         PhaseInstance.Status status = a.phases.get(phase);
         if (status == null) {
            // The status is not defined on one of the nodes, so we can't progress it.
            return;
         } else if (status.ordinal() < minStatus.ordinal()) {
            minStatus = status;
         }
      }
      ControllerPhase controllerPhase = run.phases.get(phase);
      if (controllerPhase == null) {
         log.error("Cannot find phase {} in run {}", phase, run.id);
         return;
      }
      switch (minStatus) {
         case RUNNING:
            controllerPhase.status(run.id, ControllerPhase.Status.RUNNING);
            break;
         case FINISHED:
            controllerPhase.status(run.id, ControllerPhase.Status.FINISHED);
            break;
         case TERMINATED:
         case STATS_COMPLETE: // not sure if this can happen
            controllerPhase.status(run.id, ControllerPhase.Status.TERMINATED);
            controllerPhase.absoluteCompletionTime(System.currentTimeMillis());
            run.newGlobalData.putAll(run.phases.get(phase).completeGlobalData());
            break;
      }
      if (controllerPhase.isFailed() && run.benchmark.failurePolicy() == Benchmark.FailurePolicy.CANCEL) {
         failNotStartedPhases(run, controllerPhase);
      }
   }

   private void failNotStartedPhases(Run run, ControllerPhase controllerPhase) {
      log.info("Phase {} failed, cancelling other phases...", controllerPhase.definition().name());
      for (ControllerPhase p : run.phases.values()) {
         if (p.status() == ControllerPhase.Status.NOT_STARTED) {
            p.status(run.id, ControllerPhase.Status.CANCELLED);
         }
      }
   }

   Run createRun(Benchmark benchmark, String description) {
      ensureMaxInMemoryRuns();
      String runId = String.format("%04X", runIds.getAndIncrement());
      Path runDir = Controller.RUN_DIR.resolve(runId);
      //noinspection ResultOfMethodCallIgnored
      runDir.toFile().mkdirs();
      Run run = new Run(runId, runDir, benchmark);
      run.initStore(new StatisticsStore(benchmark, failure -> log.warn("Failed verify SLA(s) for {}/{}: {}",
            failure.phase(), failure.metric(), failure.message())));
      run.description = description;
      runs.put(run.id, run);
      if (run.benchmark.source() != null) {
         PersistenceUtil.store(run.benchmark.source(), run.dir);
      }
      return run;
   }

   private void ensureMaxInMemoryRuns() {
      List<Run> loadedRuns = runs.values().stream().filter(Run::isLoaded)
            .sorted(Comparator.comparing(r -> r.id)).collect(Collectors.toList());
      if (loadedRuns.size() + 1 > MAX_IN_MEMORY_RUNS) {
         loadedRuns.stream().limit(loadedRuns.size() + 1 - MAX_IN_MEMORY_RUNS).forEach(r -> {
            log.info("Unloading run {}", r.id);
            r.unload();
            r.statsSupplier = () -> {
               Path statsPath = Controller.RUN_DIR.resolve(r.id).resolve(DEFAULT_STATS_JSON);
               return loadStats(statsPath, r.benchmark);
            };
         });
      }
   }

   @SuppressWarnings("deprecation") // Uses a deprecated executeBlocking call that should be addressed later. This is tracked in https://github.com/Hyperfoil/Hyperfoil/issues/493
   String startBenchmark(Run run) {
      Set<String> activeAgents = new HashSet<>();
      for (Run r : runs.values()) {
         if (!r.terminateTime.future().isComplete()) {
            for (AgentInfo agent : r.agents) {
               activeAgents.add(agent.name);
            }
         }
      }
      for (Agent agent : run.benchmark.agents()) {
         if (activeAgents.contains(agent.name)) {
            long currentTime = System.currentTimeMillis();
            run.startTime = currentTime;
            run.terminateTime.complete(currentTime);
            run.completed = true;
            String reason = "Agent " + agent + " is already used; try starting the benchmark later";
            run.persistenceComplete.fail("Run terminated before persistence: " + reason);
            return reason;
         }
      }

      if (run.benchmark.agents().length == 0) {
         if (vertx.isClustered()) {
            long currentTime = System.currentTimeMillis();
            run.startTime = currentTime;
            run.terminateTime.complete(currentTime);
            run.completed = true;
            String reason = "Server is started in clustered mode; benchmarks must define agents.";
            run.persistenceComplete.fail("Run terminated before persistence: " + reason);
            return reason;
         } else {
            run.agents.add(new AgentInfo("in-vm", 0));
            JsonObject config = new JsonObject().put("runId", run.id).put("name", "in-vm");
            vertx.deployVerticle(AgentVerticle.class, new DeploymentOptions().setConfig(config));
         }
      } else {
         if (!vertx.isClustered()) {
            return "Server is not started as clustered and does not accept benchmarks with agents defined.";
         }
         log.info("Starting agents for run {}", run.id);
         int agentCounter = 0;
         for (Agent agent : run.benchmark.agents()) {
            AgentInfo agentInfo = new AgentInfo(agent.name, agentCounter++);
            run.agents.add(agentInfo);
            log.debug("Starting agent {}", agent.name);
            deployAgent(run, agentInfo, agent);
         }
      }

      run.deployTimerId = vertx.setTimer(Controller.DEPLOY_TIMEOUT, id -> {
         log.error("{} Deployment timed out.", run.id);
         run.errors.add(new Run.Error(null, new BenchmarkExecutionException("Deployment timed out.")));
         stopSimulation(run);
      });

      return null;
   }

   /** Sends INITIALIZE to every registered agent; called once all of them said hello. */
   void handleAgentsStarted(Run run) {
      vertx.cancelTimer(run.deployTimerId);

      if (run.description != null && !run.description.isEmpty()) {
         log.info("Starting benchmark {} - run {} (description: {})", run.benchmark.name(), run.id, run.description);
      } else {
         log.info("Starting benchmark {} - run {}", run.benchmark.name(), run.id);
      }
      Map<String, String> params = run.benchmark.params();
      if (!params.isEmpty()) {
         log.info("Run {} benchmark parameters: {}", run.id, params.entrySet().stream()
               .map(e -> e.getKey() + "=" + e.getValue())
               .collect(java.util.stream.Collectors.joining(", ")));
      }

      for (AgentInfo agent : run.agents) {
         if (agent.status != AgentInfo.Status.REGISTERED) {
            log.error("{} Agent {}({}) already initializing, status is {}!", run.id, agent.name, agent.deploymentId,
                  agent.status);
         } else {
            // Session allocation and the initialization GC can exceed the transport's default timeout.
            messenger.request(agent.deploymentId,
                  new AgentControlMessage(AgentControlMessage.Command.INITIALIZE, agent.id, run.benchmark),
                  Controller.AGENT_INIT_TIMEOUT)
                  .onComplete(reply -> {
                     if (reply.succeeded()) {
                        log.debug("{} Agent {}({}) was initialized.", run.id, agent.name, agent.deploymentId);
                        return;
                     }
                     agent.status = AgentInfo.Status.FAILED;
                     if (stopped) {
                        // Checked before the ERROR logs below, like stopSimulation: the failure is most
                        // likely the closed messenger, an error blaming the deliberate shutdown would be
                        // spurious, and the status still counts the agent as terminal so the run is
                        // completed and persisted.
                        log.info("{} Agent {}({}) could not be initialized: the controller is stopping", run.id,
                              agent.name, agent.deploymentId);
                     } else {
                        Throwable cause;
                        if (reply.cause() instanceof RemoteFailureException remoteFailure) {
                           cause = new BenchmarkExecutionException(remoteFailure.getMessage());
                           log.error("{} Agent {}({}) failed to initialize", run.id, agent.name, agent.deploymentId);
                           log.error("Failure thrown on the agent node (see agent log for details): {}",
                                 remoteFailure.getMessage());
                        } else {
                           // The reason goes into the message like the remote branch above: info.json and the CLI
                           // serialize only the message, so nesting the raw cause would lose it - explainCauses
                           // keeps which nested class failed, e.g. in the serialization of the benchmark.
                           cause = new BenchmarkExecutionException(
                                 "Agent failed to initialize: " + Util.explainCauses(reply.cause()), reply.cause());
                           log.error("{} Agent {}({}) failed to initialize", run.id, agent.name, agent.deploymentId);
                           log.error("Failure thrown on the controller (this node): ", reply.cause());
                        }
                        run.errors.add(new Run.Error(agent, cause));
                     }
                     stopSimulation(run);
                  });
         }
      }
   }

   @SuppressWarnings("deprecation") // Uses a deprecated executeBlocking call that should be addressed later. This is tracked in https://github.com/Hyperfoil/Hyperfoil/issues/493
   private void startSimulation(Run run) {
      vertx.<Void> executeBlocking(() -> {
         // combine shared and benchmark-private hooks
         List<RunHook> hooks = loadHooks("pre");
         hooks.addAll(run.benchmark.preHooks());
         Collections.sort(hooks);

         for (RunHook hook : hooks) {
            StringBuilder sb = new StringBuilder();
            boolean success = hook.run(getRunProperties(run), sb::append);
            run.hookResults.add(new Run.RunHookOutput(hook.name(), sb.toString()));
            if (!success) {
               run.errors.add(
                     new Run.Error(null, new BenchmarkExecutionException("Execution of run hook " + hook.name() + " failed.")));
               throw new RuntimeException("Execution of pre-hook " + hook.name() + " failed.");
            }
         }
         return null;
      }).onComplete(result -> {
         if (result.succeeded()) {
            vertx.runOnContext(nil -> {
               assert run.startTime == Long.MIN_VALUE;
               run.startTime = System.currentTimeMillis();
               for (Phase phase : run.benchmark.phases()) {
                  run.phases.put(phase.name(), new ControllerPhase(phase));
               }
               runSimulation(run);
            });
         } else {
            log.error("{} Failed to start the simulation", run.id, result.cause());
            stopSimulation(run);
         }
      });
   }

   private void runSimulation(Run run) {
      if (timerId >= 0) {
         vertx.cancelTimer(timerId);
         timerId = -1;
      }
      long now = System.currentTimeMillis();
      for (ControllerPhase phase : run.phases.values()) {
         if (phase.status() == ControllerPhase.Status.RUNNING
               && phase.absoluteStartTime() + phase.definition().duration() <= now) {
            messenger.publish(Feeds.control(run.id),
                  new PhaseControlMessage(PhaseControlMessage.Command.FINISH, phase.definition().name, null),
                  e -> abortRun(run, "FINISH for phase " + phase.definition().name, e));
            phase.status(run.id, ControllerPhase.Status.FINISHING);
         }
         if (phase.status() == ControllerPhase.Status.FINISHED) {
            if (phase.definition().maxDuration() >= 0 && phase.absoluteStartTime() + phase.definition().maxDuration() <= now) {
               messenger.publish(Feeds.control(run.id),
                     new PhaseControlMessage(PhaseControlMessage.Command.TERMINATE, phase.definition().name, null),
                     e -> abortRun(run, "TERMINATE for phase " + phase.definition().name, e));
               phase.status(run.id, ControllerPhase.Status.TERMINATING);
            } else if (phase.definition().terminateAfterStrict().stream().map(run.phases::get)
                  .allMatch(p -> p.status().isTerminated())) {
               messenger.publish(Feeds.control(run.id),
                     new PhaseControlMessage(PhaseControlMessage.Command.TRY_TERMINATE, phase.definition().name, null),
                     e -> abortRun(run, "TRY_TERMINATE for phase " + phase.definition().name, e));
            }
         }
      }
      ControllerPhase[] availablePhases = run.getAvailablePhases();
      for (ControllerPhase phase : availablePhases) {
         Map<String, GlobalData.Element> newGlobalData = run.newGlobalData;
         if (!newGlobalData.isEmpty()) {
            run.newGlobalData = new HashMap<>();
         }
         messenger.publish(Feeds.control(run.id),
               new PhaseControlMessage(PhaseControlMessage.Command.RUN, phase.definition().name, newGlobalData),
               e -> abortRun(run, "RUN for phase " + phase.definition().name, e));
         phase.absoluteStartTime(now);
         phase.status(run.id, ControllerPhase.Status.STARTING);
      }

      if (run.phases.values().stream().allMatch(phase -> phase.status().isTerminated())) {
         log.info("{} All phases are terminated.", run.id);
         stopSimulation(run);
         return;
      }

      long nextTimestamp = run.nextTimestamp();
      long delay = nextTimestamp - System.currentTimeMillis();

      delay = Math.min(delay, 1000);
      log.debug("Wait {} ms", delay);
      if (delay > 0) {
         if (timerId >= 0) {
            vertx.cancelTimer(timerId);
         }
         timerId = vertx.setTimer(delay, timerId -> runSimulation(run));
      } else {
         vertx.runOnContext(nil -> runSimulation(run));
      }
   }

   /**
    * Fails the run because a message could not be put on the wire. A phase control message that never leaves
    * the controller leaves the agents running something other than what the results will claim was run, so
    * the run is stopped rather than allowed to report numbers nobody can trust. Package-private so a
    * lifecycle test can drive it the way the publishes above do.
    */
   void abortRun(Run run, String what, Throwable cause) {
      if (stopped) {
         // The send failed because the controller is stopping and closed the messenger underneath it: an
         // error blaming the deliberate shutdown would be spurious, and the run is being torn down with
         // the controller anyway.
         log.info("{} Cannot send {}; the controller is stopping", run.id, what, cause);
         return;
      }
      log.error("{} Cannot send {}; aborting the run", run.id, what, cause);
      run.errors.add(new Run.Error(null,
            new BenchmarkExecutionException("Cannot send " + what + "; the run cannot produce valid results.", cause)));
      stopSimulation(run);
   }

   void stopSimulation(Run run) {
      if (log.isDebugEnabled()) {
         log.debug("Stopping simulation");
      }
      if (run.terminateTime.future().isComplete()) {
         log.warn("Run {} already completed.", run.id);
         return;
      }
      run.terminateTime.complete(System.currentTimeMillis());
      run.completed = true;
      // Also cancel here: a run that aborts before all agents register never reaches handleAgentsStarted,
      // and the timer would then add "Deployment timed out." to a run that is already finished.
      vertx.cancelTimer(run.deployTimerId);
      for (AgentInfo agent : run.agents) {
         if (agent.status == AgentInfo.Status.FAILED) {
            stopDeployedAgent(agent);
            continue;
         }
         if (agent.deploymentId == null) {
            // Never registered
            assert agent.status == AgentInfo.Status.STARTING;
            log.warn("Run {}: agent {} never registered, marking it as failed", run.id, agent.name);
            agent.status = AgentInfo.Status.FAILED;
            stopDeployedAgent(agent);
            continue;
         }
         agent.status = AgentInfo.Status.STOPPING;
         messenger.request(agent.deploymentId, new AgentControlMessage(AgentControlMessage.Command.STOP, agent.id, null))
               .onComplete(reply -> {
                  if (reply.succeeded()) {
                     agent.status = AgentInfo.Status.STOPPED;
                     log.info("Agent {}/{} stopped successfully.", agent.name, agent.deploymentId);
                  } else {
                     agent.status = AgentInfo.Status.FAILED;
                     if (stopped) {
                        // The STOP never left the closed messenger, so the failure is the controller's own
                        // shutdown, not the run's. The status still counts the agent as terminal so the
                        // run is completed and persisted below.
                        log.info("Agent {}/{} could not be stopped: the controller is stopping", agent.name,
                              agent.deploymentId);
                     } else {
                        log.error("Agent {}/{} failed to stop", agent.name, agent.deploymentId);
                        Throwable cause = reply.cause();
                        if (cause instanceof RemoteFailureException remoteFailure) {
                           log.error("Failure thrown on the agent node (see agent log for details): {}",
                                 remoteFailure.getMessage());
                           // Record the agent's reason in the message like INITIALIZE does: info.json and the
                           // CLI serialize only the message, so nesting the reason as a cause would lose it.
                           run.errors.add(new Run.Error(agent,
                                 new BenchmarkExecutionException("Agent failed to stop: " + remoteFailure.getMessage())));
                        } else {
                           log.error("Failure thrown on the controller (this node): ", cause);
                           // The reason goes into the message like the remote branch above: info.json and the
                           // CLI serialize only the message, so nesting the reason as a cause would lose it.
                           run.errors.add(new Run.Error(agent,
                                 new BenchmarkExecutionException("Agent failed to stop: " + Util.explainCauses(cause), cause)));
                        }
                     }
                  }
                  // Either branch above is terminal. Check if all are stopped
                  completeRunIfAllAgentsStoppedOrFailed(run);
                  if (agent.deployedAgent != null) {
                     // Give agents 3 seconds to leave the cluster
                     log.info("Scheduling deployed agent stop for {}/{} in 3 seconds to allow cluster leave", agent.name,
                           agent.deploymentId);
                     vertx.setTimer(3000, timerId -> {
                        log.info("Stopping deployed agent {}/{} after cluster leave delay", agent.name, agent.deploymentId);
                        agent.deployedAgent.stop();
                     });
                  }
               });
      }
      completeRunIfAllAgentsStoppedOrFailed(run);
   }

   void setDeployer(Deployer deployer) {
      this.deployer = deployer;
   }

   /** Starts one agent and handles the outcome. */
   void deployAgent(Run run, AgentInfo agentInfo, Agent agent) {
      // Vert.x assigns a worker thread from its background pool to run the lambda
      vertx.executeBlocking(() -> {
         // The deployer calls back from its own thread; run.errors and agent statuses are event-loop only.
         agentInfo.deployedAgent = deployer.start(agent, run.id, run.benchmark,
               exception -> vertx.runOnContext(nil -> {
                  if (agentInfo.status.ordinal() < AgentInfo.Status.STOPPING.ordinal()) {
                     run.errors.add(new Run.Error(agentInfo,
                           new BenchmarkExecutionException("Failed to deploy agent", exception)));
                     log.error("Failed to deploy agent {}", agent.name, exception);
                     // Mark failed before stopSimulation to avoid race conditions
                     agentInfo.status = AgentInfo.Status.FAILED;
                     stopSimulation(run);
                  }
               }));
         return null;
      }, false)
            .onComplete(result -> {
               if (result.failed()) {
                  run.errors.add(new Run.Error(agentInfo,
                        new BenchmarkExecutionException("Failed to start agent", result.cause())));
                  log.error("Failed to start agent {}", agent.name, result.cause());
                  agentInfo.status = AgentInfo.Status.FAILED;
                  vertx.runOnContext(nil -> stopSimulation(run));
               } else if (run.terminateTime.future().isComplete()) {
                  // The run ended while this agent was still deploying, so stopSimulation did not see it.
                  // Nothing revisits a finished run, so stop it here or it stays up forever.
                  log.info("{} Agent {} finished deploying after the run had already ended; stopping it",
                        run.id, agent.name);
                  stopDeployedAgent(agentInfo);
               }
            });
   }

   /** Stops the deployed process at once, with no grace period for leaving the cluster. */
   private static void stopDeployedAgent(AgentInfo agent) {
      if (agent.deployedAgent != null) {
         agent.deployedAgent.stop();
      }
   }

   /**
    * Persists the run once every agent is in a terminal state. Called once per STOP reply and once after the
    * loop that sends them, and those calls can overlap - hence the guard.
    */
   void completeRunIfAllAgentsStoppedOrFailed(Run run) {
      if (!run.completionStarted
            && run.agents.stream().allMatch(a -> a.status.ordinal() >= AgentInfo.Status.STOPPED.ordinal())) {
         run.completionStarted = true;
         for (var phase : run.phases.values()) {
            run.statisticsStore().adjustPhaseTimestamps(phase.definition().name(), phase.absoluteStartTime(),
                  phase.absoluteCompletionTime());
         }
         run.statisticsStore().completeAll(error -> {
            log.warn("Run {}: {}", run.id, error);
            run.errors.add(new Run.Error(null, new BenchmarkExecutionException(error)));
         });
         persistRun(run);
         log.info("Run {} completed", run.id);
      }
   }

   @SuppressWarnings("deprecation") // Uses a deprecated executeBlocking call that should be addressed later. This is tracked in https://github.com/Hyperfoil/Hyperfoil/issues/493
   void persistRun(Run run) {
      vertx.<Void> executeBlocking(() -> {

         boolean hasError = false;

         try {
            CsvWriter.writeCsv(run.dir.resolve("stats"), run.statisticsStore());
         } catch (IOException e) {
            log.error("Failed to persist statistics", e);
            hasError = true;
         }

         JsonObject info = new JsonObject()
               .put("id", run.id)
               .put("benchmark", run.benchmark.name())
               .put("params", new JsonObject(run.benchmark.params().entrySet().stream()
                     .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue))))
               .put("startTime", run.startTime)
               .put("terminateTime", run.terminateTime.future().result())
               .put("cancelled", run.cancelled)
               .put("description", run.description)
               .put("errors", new JsonArray(run.errors.stream()
                     .map(e -> {
                        JsonObject json = new JsonObject();
                        if (e.agent != null) {
                           json.put("agent", e.agent.name);
                        }
                        return json.put("msg", e.error.getMessage());
                     })
                     .collect(Collectors.toList())));

         try {
            Files.writeString(run.dir.resolve("info.json"), info.encodePrettily());
         } catch (IOException e) {
            log.error("Cannot write info file", e);
            hasError = true;
         }
         Path statsPath = run.dir.resolve(DEFAULT_STATS_JSON);
         log.debug("Starting to write stats file: {}", statsPath);
         try (FileOutputStream stream = new FileOutputStream(statsPath.toFile())) {
            JsonFactory jfactory = new JsonFactory();
            jfactory.setCodec(new ObjectMapper());
            JsonGenerator jGenerator = jfactory.createGenerator(stream, JsonEncoding.UTF8);
            jGenerator.setCodec(new ObjectMapper());
            JsonWriter.writeArrayJsons(run.statisticsStore(), jGenerator, info);
            jGenerator.flush();
            jGenerator.close();
            log.debug("Finished writing stats file: {} (exists={})", statsPath, Files.exists(statsPath));
         } catch (IOException e) {
            log.error("Cannot write to {}", DEFAULT_STATS_JSON, e);
            hasError = true;
         }
         // combine shared and benchmark-private hooks
         List<RunHook> hooks = loadHooks("post");
         hooks.addAll(run.benchmark.postHooks());
         Collections.sort(hooks);

         for (RunHook hook : hooks) {
            StringBuilder sb = new StringBuilder();
            boolean success = hook.run(getRunProperties(run), sb::append);
            run.hookResults.add(new Run.RunHookOutput(hook.name(), sb.toString()));
            if (!success) {
               log.error("Execution of post-hook {} failed.", hook.name());
               // stop executing further hooks but persist info
               break;
            }
         }

         JsonArray hookResults = new JsonArray(run.hookResults.stream()
               .map(r -> new JsonObject().put("name", r.name).put("output", r.output))
               .collect(Collectors.toList()));
         try {
            Files.writeString(run.dir.resolve("hooks.json"), hookResults.encodePrettily());
         } catch (IOException e) {
            log.error("Cannot write hook results", e);
            hasError = true;
         }

         if (hasError) {
            throw new RuntimeException("One or more errors occurred while persisting the run.");
         }

         return null;
      }).onComplete(result -> {
         run.completed = true;
         run.persisted = true;
         if (result.failed()) {
            log.error("Failed to persist run {}", run.id, result.cause());
            run.persistenceComplete.fail(result.cause());
         } else {
            log.info("Successfully persisted run {}", run.id);
            run.persistenceComplete.complete();
         }
      });
   }

   private Map<String, String> getRunProperties(Run run) {
      Map<String, String> properties = new HashMap<>();
      properties.put("RUN_ID", run.id);
      properties.put("RUN_DIR", Controller.RUN_DIR.resolve(run.id).toAbsolutePath().toString());
      if (run.description != null) {
         properties.put("RUN_DESCRIPTION", run.description);
      }
      properties.put("BENCHMARK", run.benchmark.name());
      File benchmarkFile = Controller.BENCHMARK_DIR.resolve(run.benchmark.name() + ".yaml").toFile();
      if (benchmarkFile.exists()) {
         properties.put("BENCHMARK_PATH", benchmarkFile.getAbsolutePath());
      }
      return properties;
   }

   public Run run(String runId) {
      return runs.get(runId);
   }

   public Collection<Run> runs() {
      return runs.values();
   }

   public void kill(Run run, Handler<AsyncResult<Void>> handler) {
      log.info("{} Killing run", run.id);
      try {
         run.cancelled = true;
         for (Map.Entry<String, ControllerPhase> entry : run.phases.entrySet()) {
            ControllerPhase.Status status = entry.getValue().status();
            if (!status.isTerminated()) {
               if (status == ControllerPhase.Status.NOT_STARTED) {
                  entry.getValue().status(run.id, ControllerPhase.Status.CANCELLED);
               } else {
                  entry.getValue().status(run.id, ControllerPhase.Status.TERMINATING);
                  messenger.publish(Feeds.control(run.id),
                        new PhaseControlMessage(PhaseControlMessage.Command.TERMINATE, entry.getKey(), null),
                        e -> abortRun(run, "TERMINATE for phase " + entry.getKey(), e));
               }
            }
         }
         run.terminateTime.future().onComplete(result -> handler.handle(result.mapEmpty()));
      } catch (Throwable e) {
         handler.handle(Future.failedFuture(e));
      }
   }

   @SuppressWarnings("deprecation") // Uses a deprecated executeBlocking call that should be addressed later. This is tracked in https://github.com/Hyperfoil/Hyperfoil/issues/493
   public Future<Void> addBenchmark(Benchmark benchmark, String prevVersion) {
      if (prevVersion != null) {
         Benchmark prev = benchmarks.get(benchmark.name());
         String currentVersion;
         if (prev == null) {
            BenchmarkSource template = templates.get(benchmark.name());
            currentVersion = template != null ? template.version : null;
         } else {
            currentVersion = prev.version();
         }
         if (!prevVersion.equals(currentVersion)) {
            log.info("Updating benchmark {}, version {} but current version is {}",
                  benchmark.name(), prevVersion, currentVersion != null ? currentVersion : "<non-existent>");
            return Future.failedFuture(new VersionConflictException());
         }
      }
      benchmarks.put(benchmark.name(), benchmark);
      templates.remove(benchmark.name());
      return vertx.executeBlocking(() -> {
         if (benchmark.source() != null) {
            PersistenceUtil.store(benchmark.source(), Controller.BENCHMARK_DIR);
         }
         return null;
      });
   }

   @SuppressWarnings("deprecation") // Uses a deprecated executeBlocking call that should be addressed later. This is tracked in https://github.com/Hyperfoil/Hyperfoil/issues/493
   public Future<Void> addTemplate(BenchmarkSource template, String prevVersion) {
      if (prevVersion != null) {
         BenchmarkSource prev = templates.get(template.name);
         String currentVersion;
         if (prev == null) {
            Benchmark benchmark = benchmarks.get(template.name);
            currentVersion = benchmark != null ? benchmark.version() : null;
         } else {
            currentVersion = prev.version;
         }
         if (!prevVersion.equals(currentVersion)) {
            log.info("Updating template {}, version {} but current version is {}",
                  template.name, prevVersion, currentVersion != null ? currentVersion : "<non-existent>");
            return Future.failedFuture(new VersionConflictException());
         }
      }
      templates.put(template.name, template);
      benchmarks.remove(template.name);
      return vertx.executeBlocking(() -> {
         PersistenceUtil.store(template, Controller.BENCHMARK_DIR);
         return null;
      });
   }

   public Collection<String> getBenchmarks() {
      return benchmarks.keySet();
   }

   public Collection<String> getTemplates() {
      return templates.keySet();
   }

   public Benchmark getBenchmark(String name) {
      return benchmarks.get(name);
   }

   public BenchmarkSource getTemplate(String name) {
      return templates.get(name);
   }

   @SuppressWarnings("deprecation") // Uses a deprecated executeBlocking call that should be addressed later. This is tracked in https://github.com/Hyperfoil/Hyperfoil/issues/493
   private void loadBenchmarks(Handler<AsyncResult<Void>> handler) {
      vertx.<Void> executeBlocking(() -> {
         try {
            Files.list(Controller.BENCHMARK_DIR).forEach(file -> {
               try {
                  BenchmarkSource source = PersistenceUtil.load(file);
                  if (source != null) {
                     if (source.isTemplate()) {
                        templates.put(source.name, source);
                     } else {
                        Benchmark benchmark = BenchmarkParser.instance().buildBenchmark(source, Collections.emptyMap());
                        benchmarks.put(benchmark.name(), benchmark);
                     }
                  }
               } catch (Exception e) {
                  log.error("Failed to load a benchmark from {}", file, e);
               }
            });
         } catch (IOException e) {
            log.error("Failed to list benchmark dir {}", Controller.BENCHMARK_DIR, e);
            throw new RuntimeException(e);
         }
         return null;
      }).onComplete(handler);
   }

   private List<RunHook> loadHooks(String subdir) {
      try {
         File hookDir = Controller.HOOKS_DIR.resolve(subdir).toFile();
         if (hookDir.exists() && hookDir.isDirectory()) {
            return Files.list(hookDir.toPath())
                  .map(Path::toFile)
                  .filter(file -> !file.isDirectory() && !file.isHidden())
                  .map(file -> new ExecRunHook(file.getName(), file.getAbsolutePath()))
                  .collect(Collectors.toList());
         }
      } catch (IOException e) {
         log.error("Failed to list hooks.", e);
      }
      return Collections.emptyList();
   }

   public void listSessions(Run run, boolean includeInactive, BiConsumer<AgentInfo, String> sessionStateHandler,
         Handler<AsyncResult<Void>> completionHandler) {
      // The handler only sees agents that answered; failures end the whole operation in invokeOnAgents.
      invokeOnAgents(run, AgentControlMessage.Command.LIST_SESSIONS, includeInactive, completionHandler, (agent, sessions) -> {
         @SuppressWarnings("unchecked")
         List<String> sessionStates = (List<String>) sessions;
         for (String state : sessionStates) {
            sessionStateHandler.accept(agent, state);
         }
      });
   }

   public void listConnections(Run run, BiConsumer<AgentInfo, String> connectionHandler,
         Handler<AsyncResult<Void>> completionHandler) {
      // The handler only sees agents that answered; failures end the whole operation in invokeOnAgents.
      invokeOnAgents(run, AgentControlMessage.Command.LIST_CONNECTIONS, null, completionHandler, (agent, connections) -> {
         @SuppressWarnings("unchecked")
         List<String> connectionStates = (List<String>) connections;
         for (String state : connectionStates) {
            connectionHandler.accept(agent, state);
         }
      });
   }

   private void invokeOnAgents(Run run, AgentControlMessage.Command command, Object param,
         Handler<AsyncResult<Void>> completionHandler, BiConsumer<AgentInfo, Object> handler) {
      AtomicInteger agentCounter = new AtomicInteger(1);
      for (AgentInfo agent : run.agents) {
         if (agent.status.ordinal() >= AgentInfo.Status.STOPPED.ordinal()) {
            log.debug("Cannot invoke command on {}, status: {}", agent.name, agent.status);
            continue;
         }
         agentCounter.incrementAndGet();
         messenger.request(agent.deploymentId, new AgentControlMessage(command, agent.id, param)).onComplete(result -> {
            if (result.failed()) {
               log.error("Failed to connect to agent {}", agent.name, result.cause());
               completionHandler.handle(Future.failedFuture(result.cause()));
            } else {
               handler.accept(agent, result.result());
               if (agentCounter.decrementAndGet() == 0) {
                  completionHandler.handle(Future.succeededFuture());
               }
            }
         });
      }
      if (agentCounter.decrementAndGet() == 0) {
         completionHandler.handle(Future.succeededFuture());
      }
   }

   public boolean hasControllerLog() {
      return deployer != null && deployer.hasControllerLog();
   }

   @SuppressWarnings("deprecation") // Uses a deprecated executeBlocking call that should be addressed later. This is tracked in https://github.com/Hyperfoil/Hyperfoil/issues/493
   public void downloadControllerLog(long offset, long maxLength, File tempFile, Handler<AsyncResult<Void>> handler) {
      vertx.<Void> executeBlocking(() -> {
         deployer.downloadControllerLog(offset, maxLength, tempFile.toString(), handler);
         return null; // Return null to satisfy Callable<Void>
      }).onComplete(result -> {
         if (result.failed()) {
            handler.handle(Future.failedFuture(result.cause()));
         }
      });
   }

   @SuppressWarnings("deprecation") // Uses a deprecated executeBlocking call that should be addressed later. This is tracked in https://github.com/Hyperfoil/Hyperfoil/issues/493
   public void downloadAgentLog(DeployedAgent deployedAgent, long offset, long maxLength, File tempFile,
         Handler<AsyncResult<Void>> handler) {
      vertx.<Void> executeBlocking(() -> {
         deployer.downloadAgentLog(deployedAgent, offset, maxLength, tempFile.toString(), handler);
         return null;
      }).onComplete(result -> {
         if (result.failed()) {
            handler.handle(Future.failedFuture(result.cause()));
         }
      });
   }

   public Benchmark ensureBenchmark(Run run) throws ParserException {
      if (run.benchmark.source() == null) {
         File yamlSource = Controller.RUN_DIR.resolve(run.id).resolve(run.benchmark.name() + ".yaml").toFile();
         if (yamlSource.exists() && yamlSource.isFile()) {
            BenchmarkSource source = PersistenceUtil.load(yamlSource.toPath());
            if (source != null) {
               run.benchmark = BenchmarkParser.instance().buildBenchmark(source, run.benchmark.params());
               return run.benchmark;
            }
         }
         log.warn("Cannot find benchmark source for run {}, benchmark {}", run.id, run.benchmark.name());
      }
      return run.benchmark;
   }

   public void shutdown() {
      // Closing Vert.x calls ClusterManager.leave(), which shuts the JGroups channel down.
      vertx.close();
   }

   public int actualPort() {
      return server.httpServer.actualPort();
   }

   public Path getRunDir(Run run) {
      return Controller.RUN_DIR.resolve(run.id);
   }

   public JsonObject getConfig() {
      return context.config();
   }

   public boolean deleteBenchmark(String name) {
      Benchmark oldBenchmark = benchmarks.remove(name);
      BenchmarkSource oldTemplate = templates.remove(name);
      if (oldBenchmark != null || oldTemplate != null) {
         if (!PersistenceUtil.delete(name, Controller.BENCHMARK_DIR)) {
            throw new RuntimeException("Cannot delete benchmark " + name);
         }
         return true;
      }
      return false;
   }
}
