package io.hyperfoil.e2e;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.ContainerNetwork;

import io.hyperfoil.client.RestClient;
import io.hyperfoil.clustering.AgentInfo;
import io.hyperfoil.controller.Client;
import io.hyperfoil.controller.model.Agent;
import io.hyperfoil.controller.model.Phase;
import io.hyperfoil.controller.model.Run;
import io.hyperfoil.deploy.ssh.SshDeployedAgent;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;

/**
 * The controller, its agents and the HTTP server used by the end-to-end tests. The controller uses
 * the production SSH deployer; this class only provides the containers and the network.
 */
final class TestCluster implements AutoCloseable {
   static final int CONTROLLER_PORT = 8090;
   static final int HTTP_PORT = 8080;
   private static final String CONTROLLER_HOST = "controller";
   private static final long TIMEOUT_MS = 120_000;

   private final Network network;
   private final GenericContainer<?> controller;
   private final Map<String, AgentNode> agents = new LinkedHashMap<>();
   private final List<String> controllerLogs;
   private final Vertx vertx;
   private final RestClient client;
   private GenericContainer<?> httpServer;

   private TestCluster(Network network, GenericContainer<?> controller, List<String> controllerLogs) {
      this.network = network;
      this.controller = controller;
      this.controllerLogs = controllerLogs;
      this.vertx = Vertx.vertx();
      this.client = new RestClient(vertx, controller.getHost(), controller.getMappedPort(CONTROLLER_PORT),
            false, false, null);
   }

   static TestCluster start(String clusterName, long deployTimeoutMs) throws IOException {
      assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
      Path target = moduleTarget();
      String classpath = classpath(target);
      Network network = Network.newNetwork();
      List<String> controllerLogs = new CopyOnWriteArrayList<>();
      GenericContainer<?> controller = new GenericContainer<>(SshImage.get())
            .withNetwork(network)
            .withNetworkAliases(CONTROLLER_HOST)
            .withExposedPorts(CONTROLLER_PORT)
            .withFileSystemBind(target.resolve("dependency").toString(), "/app/libs", BindMode.READ_ONLY)
            .withCreateContainerCmdModifier(cmd -> {
               cmd.withUser("root");
               cmd.withEntrypoint("java");
            })
            .withCommand(controllerCommand(classpath, clusterName, deployTimeoutMs))
            .waitingFor(Wait.forHttp("/benchmark").forPort(CONTROLLER_PORT).forStatusCode(200)
                  .withStartupTimeout(Duration.ofSeconds(90)))
            .withLogConsumer(frame -> {
               String line = frame.getUtf8String();
               controllerLogs.add(line);
               System.out.print("[controller] " + line);
            });
      try {
         controller.start();
         return new TestCluster(network, controller, controllerLogs);
      } catch (RuntimeException e) {
         controller.stop();
         network.close();
         throw e;
      }
   }

   private static String classpath(Path target) throws IOException {
      try (Stream<Path> paths = Files.list(target.resolve("dependency"))) {
         return paths.filter(path -> path.toString().endsWith(".jar"))
               .sorted()
               .map(path -> "/app/libs/" + path.getFileName())
               .collect(Collectors.joining(":"));
      }
   }

   private static String[] controllerCommand(String classpath, String clusterName, long deployTimeoutMs) {
      List<String> command = new ArrayList<>();
      command.add("-cp");
      command.add(classpath);
      command.add("-Dio.hyperfoil.controller.host=0.0.0.0");
      command.add("-Dio.hyperfoil.controller.port=" + CONTROLLER_PORT);
      command.add("-Dio.hyperfoil.controller.cluster.ip=" + CONTROLLER_HOST);
      command.add("-Dio.hyperfoil.controller.cluster.port=7800");
      command.add("-Dio.hyperfoil.deploy.timeout=" + deployTimeoutMs);
      command.add("-Dio.hyperfoil.cluster.name=" + clusterName);
      command.add("-Dio.hyperfoil.rootdir=/tmp/hyperfoil");
      command.add("-Djgroups.bind.address=" + CONTROLLER_HOST);
      command.add("io.hyperfoil.Hyperfoil$Controller");
      return command.toArray(new String[0]);
   }

   void startAgent(String name, String... additionalAliases) {
      startAgent(name, SshDeployedAgent.Shell.BASH, additionalAliases);
   }

   void startAgent(String name, SshDeployedAgent.Shell shell, String... additionalAliases) {
      String[] aliases = new String[additionalAliases.length + 1];
      aliases[0] = name;
      System.arraycopy(additionalAliases, 0, aliases, 1, additionalAliases.length);
      GenericContainer<?> agent = new GenericContainer<>(SshImage.get())
            .withNetwork(network)
            .withNetworkAliases(aliases)
            .withCreateContainerCmdModifier(cmd -> {
               cmd.withUser("root");
               cmd.withEntrypoint("sh");
            })
            .withCommand("-c", "/usr/sbin/usermod -s " + shell.path() + " root && exec /usr/sbin/sshd -D -e")
            // sshd logs this after it binds the port, so the agent is ready for the SSH deployer.
            .waitingFor(Wait.forLogMessage(".*Server listening on.*\\n", 1)
                  .withStartupTimeout(Duration.ofSeconds(60)))
            .withLogConsumer(frame -> System.out.print("[" + name + "] " + frame.getUtf8String()));
      agent.start();
      agents.put(name, new AgentNode(agent, List.of(aliases)));
   }

   void startHttpServer(String mainClass) {
      if (httpServer != null) {
         return;
      }
      Path target = moduleTarget();
      httpServer = new GenericContainer<>(SshImage.get())
            .withNetwork(network)
            .withNetworkAliases("http-server")
            .withFileSystemBind(target.resolve("test-classes").toString(), "/app/test-classes",
                  BindMode.READ_ONLY)
            .withFileSystemBind(target.resolve("dependency").toString(), "/app/libs", BindMode.READ_ONLY)
            .withCreateContainerCmdModifier(cmd -> {
               cmd.withUser("root");
               cmd.withEntrypoint("java");
            })
            .withCommand("-cp", "/app/test-classes:/app/libs/*", mainClass,
                  String.valueOf(HTTP_PORT))
            .waitingFor(Wait.forLogMessage(".*HTTP server listening.*\\n", 1)
                  .withStartupTimeout(Duration.ofSeconds(60)));
      httpServer.start();
   }

   void stopAgent(String name) {
      AgentNode agent = agents.remove(name);
      if (agent != null) {
         agent.container.stop();
      }
   }

   void disconnectAgent(String name) {
      AgentNode agent = agents.get(name);
      if (agent == null) {
         fail("no agent " + name);
      }
      docker().disconnectFromNetworkCmd()
            .withNetworkId(network.getId())
            .withContainerId(agent.container.getContainerId())
            .exec();
   }

   void reconnectAgent(String name) {
      AgentNode agent = agents.get(name);
      if (agent == null) {
         fail("no agent " + name);
      }
      docker().connectToNetworkCmd()
            .withNetworkId(network.getId())
            .withContainerId(agent.container.getContainerId())
            .withContainerNetwork(new ContainerNetwork().withAliases(agent.aliases))
            .exec();
   }

   List<String> controllerLogs() {
      return controllerLogs;
   }

   String startRun(BenchmarkTemplate benchmark) {
      Client.BenchmarkRef ref = client.register(benchmark.yaml(), Map.of(), null, null);
      return ref.start(null, benchmark.params()).id();
   }

   Run getRun(String runId) {
      return client.run(runId).get();
   }

   JsonObject getStatsAll(String runId) {
      return new JsonObject(new String(client.run(runId).statsAll("application/json"), StandardCharsets.UTF_8));
   }

   Run awaitRun(String runId) throws Exception {
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
      while (System.nanoTime() < deadline) {
         Run run = getRun(runId);
         if (run.completed && run.persisted) {
            return run;
         }
         Thread.sleep(200);
      }
      return fail("run " + runId + " did not complete: " + getRun(runId));
   }

   void awaitAgentStatus(String runId, String agent, AgentInfo.Status status) throws Exception {
      await("agent " + agent + " to become " + status, () -> status == agentStatus(getRun(runId), agent));
   }

   void awaitPhaseStatus(String runId, String phase, String status) throws Exception {
      await("phase " + phase + " to become " + status, () -> status.equals(phaseStatus(getRun(runId), phase)));
   }

   void killRun(String runId) {
      client.run(runId).kill();
   }

   void awaitAgentLog(String name, String text) throws Exception {
      AgentNode agent = agents.get(name);
      if (agent == null) {
         fail("no agent " + name);
      }
      await("agent " + name + " to log '" + text + "'", () -> {
         var result = agent.container.execInContainer("sh", "-c",
               "grep -q '" + text + "' /tmp/hyperfoil-agent-" + name + "/agent." + name
                     + ".log 2>/dev/null");
         return result.getExitCode() == 0;
      });
   }

   static String agentAddress(Run run, String name) {
      return agent(run, name).address;
   }

   static AgentInfo.Status agentStatus(Run run, String name) {
      return AgentInfo.Status.valueOf(agent(run, name).status);
   }

   private static Agent agent(Run run, String name) {
      if (run.agents != null) {
         for (Agent agent : run.agents) {
            if (name.equals(agent.name)) {
               return agent;
            }
         }
      }
      return fail("no agent " + name + " in " + run.agents);
   }

   static String phaseStatus(Run run, String name) {
      if (run.phases != null) {
         for (Phase phase : run.phases) {
            if (name.equals(phase.name)) {
               return phase.status;
            }
         }
      }
      return fail("no phase " + name + " in " + run.phases);
   }

   static List<String> errors(Run run) {
      return run.errors == null ? List.of() : run.errors;
   }

   static void assertCompletedWithoutErrors(Run run) {
      assertTrue(run.completed, () -> "run " + run.id + " must complete");
      assertTrue(errors(run).isEmpty(), () -> "run " + run.id + " must have no errors: " + errors(run));
      assertTrue(run.persisted, () -> "run " + run.id + " must be persisted");
   }

   static void await(String what, Condition condition) throws Exception {
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
      while (System.nanoTime() < deadline) {
         if (condition.isMet()) {
            return;
         }
         Thread.sleep(200);
      }
      fail("timed out waiting for " + what);
   }

   private static DockerClient docker() {
      return DockerClientFactory.instance().client();
   }

   private static Path moduleTarget() {
      try {
         return Path.of(TestCluster.class.getProtectionDomain().getCodeSource().getLocation().toURI())
               .getParent();
      } catch (Exception e) {
         throw new AssertionError("Cannot locate the module's build output", e);
      }
   }

   @Override
   public void close() {
      client.close();
      vertx.close();
      for (AgentNode agent : agents.values()) {
         agent.container.stop();
      }
      if (httpServer != null) {
         httpServer.stop();
      }
      controller.stop();
      network.close();
   }

   interface Condition {
      boolean isMet() throws Exception;
   }

   private record AgentNode(GenericContainer<?> container, List<String> aliases) {
   }
}
