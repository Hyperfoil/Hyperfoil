package io.hyperfoil.e2e;

import static io.hyperfoil.e2e.TestCluster.agentStatus;
import static io.hyperfoil.e2e.TestCluster.errors;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.hyperfoil.clustering.AgentInfo;
import io.hyperfoil.controller.model.Run;

/** An agent configured for a different cluster must not register with the controller. */
@Tag("io.hyperfoil.test.Container")
public class ClusterNameIsolationTest {

   @Test
   public void shouldNotRegisterAnAgentFromAnotherCluster() throws Exception {
      String controllerCluster = "controller-" + UUID.randomUUID();
      String agentCluster = "agent-" + UUID.randomUUID();
      try (TestCluster cluster = TestCluster.start(controllerCluster, 15_000)) {
         cluster.startAgent("agent-a");
         String runId = cluster.startRun(BenchmarkTemplate.load("benchmark.yaml")
               .param("AGENTS", "agent-a")
               .param("PHASE", "main")
               .param("DURATION", "500ms")
               .param("EXTRA_EXTRAS", " -Dio.hyperfoil.cluster.name=" + agentCluster));
         cluster.awaitAgentLog("agent-a", "Joined cluster");
         Run run = cluster.awaitRun(runId);

         assertEquals(AgentInfo.Status.FAILED, agentStatus(run, "agent-a"));
         assertTrue(errors(run).contains("Deployment timed out."),
               () -> "the run must time out when the agent cannot join: " + errors(run));
      }
   }
}