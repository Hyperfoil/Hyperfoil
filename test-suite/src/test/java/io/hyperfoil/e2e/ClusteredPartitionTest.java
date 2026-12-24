package io.hyperfoil.e2e;

import static io.hyperfoil.e2e.TestCluster.agentStatus;
import static io.hyperfoil.e2e.TestCluster.assertCompletedWithoutErrors;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.hyperfoil.clustering.AgentInfo;
import io.hyperfoil.controller.model.Run;

/**
 * Cuts the network between the controller and an agent, then restores it. The run that loses the
 * agent must fail. Tearing down that run stops the agent process, so a later run must deploy a new
 * agent to the same container and complete after the network is restored.
 * <p>
 * These tests need Docker and are excluded from the default build. Run them with
 * {@code mvn verify -pl test-suite -am -P benchmark}.
 */
@Tag("io.hyperfoil.test.Container")
public class ClusteredPartitionTest {

   @Test
   public void shouldRecoverAfterNetworkPartition() throws Exception {
      String clusterName = "partition-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(clusterName, 60_000)) {
         cluster.startAgent("agent-a", "agent-b");

         String runId = cluster.startRun(benchmark("agent-a", 180_000));
         cluster.awaitAgentStatus(runId, "agent-a", AgentInfo.Status.READY);
         cluster.awaitPhaseStatus(runId, "main", "RUNNING");

         cluster.disconnectAgent("agent-a");

         Run failed = cluster.awaitRun(runId);
         assertEquals(AgentInfo.Status.FAILED, agentStatus(failed, "agent-a"));

         cluster.reconnectAgent("agent-a");

         String nextRun = cluster.startRun(benchmark("agent-b", 500));
         assertCompletedWithoutErrors(cluster.awaitRun(nextRun));
      }
   }

   private static BenchmarkTemplate benchmark(String agentName, long durationMs) {
      return BenchmarkTemplate.load("benchmark.yaml")
            .param("AGENTS", agentName)
            .param("DURATION", durationMs + "ms");
   }
}