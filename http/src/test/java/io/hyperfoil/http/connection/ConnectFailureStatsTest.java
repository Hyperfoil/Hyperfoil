package io.hyperfoil.http.connection;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.BenchmarkBuilder;
import io.hyperfoil.api.connection.ConnectionStatsConsumer;
import io.hyperfoil.core.impl.LocalSimulationRunner;
import io.hyperfoil.core.util.LowHigh;
import io.hyperfoil.http.api.HttpMethod;
import io.hyperfoil.http.config.ConnectionStrategy;
import io.hyperfoil.http.config.HttpBuilder;
import io.hyperfoil.http.config.HttpPluginBuilder;
import io.hyperfoil.http.config.Protocol;
import io.hyperfoil.http.steps.HttpStepCatalog;

public class ConnectFailureStatsTest {

   @Test
   public void connectFailuresAreReportedForSharedPool() throws Exception {
      assertConnectFailuresAreReported(ConnectionStrategy.SHARED_POOL);
   }

   @Test
   public void connectFailuresAreReportedForAlwaysNewConnections() throws Exception {
      assertConnectFailuresAreReported(ConnectionStrategy.ALWAYS_NEW);
   }

   @Test
   public void connectFailuresAreReportedForOpenOnRequestConnections() throws Exception {
      assertConnectFailuresAreReported(ConnectionStrategy.OPEN_ON_REQUEST);
   }

   private void assertConnectFailuresAreReported(ConnectionStrategy connectionStrategy) throws Exception {
      int port = findClosedPort();

      BenchmarkBuilder benchmarkBuilder = BenchmarkBuilder.builder();
      benchmarkBuilder.threads(1);
      benchmarkBuilder.addPlugin(HttpPluginBuilder::new);

      HttpBuilder http = benchmarkBuilder.plugin(HttpPluginBuilder.class).http();
      http.protocol(Protocol.HTTP)
            .host("localhost")
            .port(port)
            .connectionStrategy(connectionStrategy)
            .sharedConnections(2);

      benchmarkBuilder.addPhase("test").atOnce(1).duration(500).scenario()
            .initialSequence("test")
            .step(HttpStepCatalog.SC).httpRequest(HttpMethod.GET).path("/").endStep();

      TestConnectionStats connectionStats = new TestConnectionStats();
      LocalSimulationRunner runner = new LocalSimulationRunner(benchmarkBuilder.build(), null, null, connectionStats);
      runner.run();

      LowHigh connectFailures = connectionStats.stats.get("connect failures");
      assertThat(connectFailures)
            .as("TCP connection-creation failures must be reported in connection stats")
            .isNotNull();
      assertThat(connectFailures.low)
            .as("connect failure count must be > 0")
            .isGreaterThan(0);
      assertThat(connectFailures.high).isGreaterThanOrEqualTo(connectFailures.low);
   }

   @Test
   public void connectFailuresAreResetAfterEachVisit() {
      ConnectionPoolStats stats = new ConnectionPoolStats("test");
      stats.incrementConnectFailures();
      stats.incrementConnectFailures();

      TestConnectionStats first = new TestConnectionStats();
      stats.visitConnectionStats(first);
      assertThat(first.stats.get("connect failures").low).isEqualTo(2);
      assertThat(first.stats.get("connect failures").high).isEqualTo(2);

      TestConnectionStats second = new TestConnectionStats();
      stats.visitConnectionStats(second);
      LowHigh connectFailures = second.stats.get("connect failures");
      assertThat(connectFailures).isNotNull();
      assertThat(connectFailures.low).isZero();
      assertThat(connectFailures.high).isZero();
   }

   private static int findClosedPort() throws Exception {
      try (ServerSocket socket = new ServerSocket(0)) {
         return socket.getLocalPort();
      }
   }

   private static class TestConnectionStats implements ConnectionStatsConsumer {
      final Map<String, LowHigh> stats = new HashMap<>();

      @Override
      public void accept(String authority, String tag, int min, int max) {
         stats.merge(tag, new LowHigh(min, max),
               (a, b) -> new LowHigh(a.low + b.low, a.high + b.high));
      }
   }
}