package io.hyperfoil.e2e;

import static io.hyperfoil.e2e.TestCluster.agentAddress;
import static io.hyperfoil.e2e.TestCluster.agentStatus;
import static io.hyperfoil.e2e.TestCluster.assertCompletedWithoutErrors;
import static io.hyperfoil.e2e.TestCluster.errors;
import static io.hyperfoil.e2e.TestCluster.phaseStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.hyperfoil.clustering.AgentInfo;
import io.hyperfoil.controller.model.Run;
import io.hyperfoil.deploy.ssh.SshDeployedAgent;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/**
 * End-to-end tests that use only the controller's public REST API. The controller and every agent
 * run in their own JVM and their own Docker container. The controller uses the production SSH
 * deployer, and the test code does not use Hyperfoil internal classes. The same tests can run
 * against a different cluster manager implementation.
 * <p>
 * These tests need Docker and are excluded from the default build. Run them with
 * {@code mvn verify -pl test-suite -am -P benchmark}.
 */
@Tag("io.hyperfoil.test.Container")
public class ClusteredContainerTest {

   @Test
   public void shouldCompleteARun() throws Exception {
      String clusterName = "e2e-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(clusterName, 60_000)) {
         String runId = cluster.startRun(benchmark(agents(cluster, "agent-a"), 500, null));
         Run run = cluster.awaitRun(runId);

         assertCompletedWithoutErrors(run);
         assertEquals(AgentInfo.Status.STOPPED, agentStatus(run, "agent-a"));
      }
   }

   @Test
   public void shouldRunTwoAgents() throws Exception {
      String clusterName = "e2e-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(clusterName, 60_000)) {
         String agents = agents(cluster, "agent-a", "agent-b");
         String runId = cluster.startRun(benchmark(agents, 500, null));
         Run run = cluster.awaitRun(runId);

         assertCompletedWithoutErrors(run);
         assertEquals(AgentInfo.Status.STOPPED, agentStatus(run, "agent-a"));
         assertEquals(AgentInfo.Status.STOPPED, agentStatus(run, "agent-b"));
         assertNotEquals(agentAddress(run, "agent-a"), agentAddress(run, "agent-b"));
      }
   }

   @Test
   public void shouldDeployAgentsWithDifferentShells() throws Exception {
      String clusterName = "e2e-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(clusterName, 60_000)) {
         List<String> agents = new ArrayList<>();
         for (SshDeployedAgent.Shell shell : SshDeployedAgent.Shell.values()) {
            String name = "agent-" + shell.executable();
            cluster.startAgent(name, shell);
            agents.add(name);
         }
         String runId = cluster.startRun(benchmark(String.join(",", agents), 500, null));
         Run run = cluster.awaitRun(runId);

         assertCompletedWithoutErrors(run);
         for (String agent : agents) {
            assertEquals(AgentInfo.Status.STOPPED, agentStatus(run, agent));
         }
      }
   }

   @Test
   public void shouldReportStatisticsFromAllAgents() throws Exception {
      String clusterName = "e2e-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(clusterName, 60_000)) {
         cluster.startHttpServer(TestHttpServer.class.getName());
         String agents = agents(cluster, "agent-a", "agent-b");
         String runId = cluster.startRun(httpBenchmark("main", agents, 1_000));
         Run run = cluster.awaitRun(runId);

         assertCompletedWithoutErrors(run);
         JsonObject stats = cluster.getStatsAll(runId);
         assertTrue(agentRequestCount(stats, "agent-a") > 0,
               () -> "agent-a must report requests: " + stats);
         assertTrue(agentRequestCount(stats, "agent-b") > 0,
               () -> "agent-b must report requests: " + stats);
      }
   }

   @Test
   public void shouldNotStartAPhaseOfAnotherRun() throws Exception {
      String clusterName = "e2e-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(clusterName, 60_000)) {
         String runB = cluster.startRun(benchmark(agents(cluster, "agent-b"), 1_000, "1h"));
         cluster.awaitAgentStatus(runB, "agent-b", AgentInfo.Status.READY);

         String runA = cluster.startRun(benchmark(agents(cluster, "agent-a"), 500, null));
         assertCompletedWithoutErrors(cluster.awaitRun(runA));

         Run run = cluster.getRun(runB);
         assertEquals(AgentInfo.Status.READY, agentStatus(run, "agent-b"));
         assertEquals("NOT_STARTED", phaseStatus(run, "main"));
      }
   }

   @Test
   public void shouldNotMixStatisticsBetweenConcurrentRuns() throws Exception {
      String clusterName = "e2e-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(clusterName, 60_000)) {
         cluster.startHttpServer(TestHttpServer.class.getName());
         String runB = cluster.startRun(httpLoopBenchmark("phase-b", agents(cluster, "agent-b"), 2_000, 5));
         cluster.awaitAgentStatus(runB, "agent-b", AgentInfo.Status.READY);

         String runA = cluster.startRun(httpLoopBenchmark("phase-a", agents(cluster, "agent-a"), 100, 1));
         assertCompletedWithoutErrors(cluster.awaitRun(runA));
         assertCompletedWithoutErrors(cluster.awaitRun(runB));

         assertStatsPhases(cluster.getStatsAll(runA), "phase-a");
         assertStatsPhases(cluster.getStatsAll(runB), "phase-b");
      }
   }

   @Test
   public void shouldFailTheRunWhenAnAgentLeaves() throws Exception {
      String clusterName = "e2e-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(clusterName, 60_000)) {
         String runId = cluster.startRun(benchmark(agents(cluster, "agent-a"), 60_000, null));
         cluster.awaitAgentStatus(runId, "agent-a", AgentInfo.Status.READY);
         cluster.awaitPhaseStatus(runId, "main", "RUNNING");

         cluster.stopAgent("agent-a");
         Run run = cluster.awaitRun(runId);

         assertEquals(AgentInfo.Status.FAILED, agentStatus(run, "agent-a"));
         assertTrue(errors(run).stream().anyMatch(error -> error.endsWith("Agent unexpectedly left the cluster.")),
               () -> "the run must record the departure: " + errors(run));
      }
   }

   @Test
   public void shouldStartANewRunAfterAnAgentFailure() throws Exception {
      String clusterName = "e2e-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(clusterName, 60_000)) {
         String failedRun = cluster.startRun(benchmark(agents(cluster, "agent-a"), 60_000, null));
         cluster.awaitAgentStatus(failedRun, "agent-a", AgentInfo.Status.READY);
         cluster.awaitPhaseStatus(failedRun, "main", "RUNNING");
         cluster.stopAgent("agent-a");
         assertEquals(AgentInfo.Status.FAILED, agentStatus(cluster.awaitRun(failedRun), "agent-a"));

         String nextRun = cluster.startRun(benchmark(agents(cluster, "agent-b"), 500, null));
         assertCompletedWithoutErrors(cluster.awaitRun(nextRun));
         assertEquals(AgentInfo.Status.STOPPED, agentStatus(cluster.getRun(nextRun), "agent-b"));
      }
   }

   @Test
   public void shouldReuseAnAgentNameInALaterRun() throws Exception {
      String clusterName = "e2e-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(clusterName, 60_000)) {
         String agents = agents(cluster, "agent-a");
         String firstRun = cluster.startRun(benchmark(agents, 500, null));
         assertCompletedWithoutErrors(cluster.awaitRun(firstRun));

         String secondRun = cluster.startRun(benchmark(agents, 500, null));
         assertCompletedWithoutErrors(cluster.awaitRun(secondRun));
         assertEquals(AgentInfo.Status.STOPPED, agentStatus(cluster.getRun(secondRun), "agent-a"));
      }
   }

   @Test
   public void shouldStopTheRunAndAgentsWhenKilled() throws Exception {
      String clusterName = "e2e-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(clusterName, 60_000)) {
         String runId = cluster.startRun(benchmark(agents(cluster, "agent-a"), 60_000, null));
         cluster.awaitAgentStatus(runId, "agent-a", AgentInfo.Status.READY);
         cluster.awaitPhaseStatus(runId, "main", "RUNNING");

         cluster.killRun(runId);
         Run run = cluster.awaitRun(runId);

         assertTrue(run.cancelled, () -> "the run must be cancelled: " + run);
         assertEquals(AgentInfo.Status.STOPPED, agentStatus(run, "agent-a"));
      }
   }

   @Test
   public void shouldRunALargeBenchmark() throws Exception {
      String clusterName = "e2e-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(clusterName, 60_000)) {
         String agents = agents(cluster, "agent-a");
         String runId = cluster.startRun(largeBenchmark(agents));
         Run run = cluster.awaitRun(runId);

         assertCompletedWithoutErrors(run);
         assertEquals(AgentInfo.Status.STOPPED, agentStatus(run, "agent-a"));
      }
   }

   private static String agents(TestCluster cluster, String... names) {
      for (String name : names) {
         cluster.startAgent(name);
      }
      return String.join(",", names);
   }

   private static BenchmarkTemplate benchmark(String agents, long durationMs, String startTime) {
      return benchmark("main", agents, durationMs, startTime);
   }

   private static BenchmarkTemplate benchmark(String phase, String agents, long durationMs, String startTime) {
      BenchmarkTemplate benchmark = BenchmarkTemplate.load("benchmark.yaml")
            .param("AGENTS", agents)
            .param("PHASE", phase)
            .param("DURATION", durationMs + "ms");
      if (startTime != null) {
         benchmark.param("START_TIME", startTime);
      }
      return benchmark;
   }

   private static BenchmarkTemplate httpBenchmark(String phase, String agents, long durationMs) {
      return BenchmarkTemplate.load("http-benchmark.yaml")
            .param("AGENTS", agents)
            .param("PHASE", phase)
            .param("DURATION", durationMs + "ms")
            .param("HTTP_PORT", TestCluster.HTTP_PORT);
   }

   private static BenchmarkTemplate httpLoopBenchmark(String phase, String agents, int repeats, int pauseMs) {
      return BenchmarkTemplate.load("http-loop-benchmark.yaml")
            .param("AGENTS", agents)
            .param("PHASE", phase)
            .param("REPEATS", repeats)
            .param("PAUSE", pauseMs + "ms")
            .param("HTTP_PORT", TestCluster.HTTP_PORT);
   }

   private static BenchmarkTemplate largeBenchmark(String agents) {
      return BenchmarkTemplate.load("large-benchmark.yaml")
            .replace("${padding}", "x".repeat(70_000))
            .param("AGENTS", agents);
   }

   private static long agentRequestCount(JsonObject stats, String agentName) {
      JsonArray agents = stats.getJsonArray("agents", new JsonArray());
      for (int i = 0; i < agents.size(); i++) {
         JsonObject agent = agents.getJsonObject(i);
         if (!agentName.equals(agent.getString("name"))) {
            continue;
         }
         long count = 0;
         JsonArray agentStats = agent.getJsonArray("stats", new JsonArray());
         for (int j = 0; j < agentStats.size(); j++) {
            JsonObject total = agentStats.getJsonObject(j).getJsonObject("total");
            JsonObject summary = total == null ? null : total.getJsonObject("summary");
            if (summary != null) {
               count += summary.getLong("requestCount", 0L);
            }
         }
         return count;
      }
      return fail("no statistics for agent " + agentName + " in " + stats);
   }

   private static void assertStatsPhases(JsonObject stats, String phase) {
      JsonArray entries = stats.getJsonArray("stats", new JsonArray());
      assertTrue(entries.size() > 0, () -> "the run must report statistics: " + stats);
      for (int i = 0; i < entries.size(); i++) {
         assertEquals(phase, entries.getJsonObject(i).getString("phase"));
      }
   }
}