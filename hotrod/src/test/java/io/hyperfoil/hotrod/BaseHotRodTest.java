package io.hyperfoil.hotrod;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

import org.assertj.core.util.Files;
import org.infinispan.client.hotrod.test.HotRodClientTestingUtil;
import org.infinispan.commons.test.TestResourceTracker;
import org.infinispan.configuration.global.GlobalConfigurationBuilder;
import org.infinispan.manager.DefaultCacheManager;
import org.infinispan.manager.EmbeddedCacheManager;
import org.infinispan.server.core.admin.embeddedserver.EmbeddedServerAdminOperationHandler;
import org.infinispan.server.hotrod.HotRodServer;
import org.infinispan.server.hotrod.configuration.HotRodServerConfigurationBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.statistics.StatisticsSnapshot;
import io.hyperfoil.core.parser.BenchmarkParser;
import io.hyperfoil.core.parser.ParserException;
import io.hyperfoil.core.session.BaseScenarioTest;
import io.hyperfoil.core.test.TestUtil;

public abstract class BaseHotRodTest extends BaseScenarioTest {

   protected HotRodServer[] hotrodServers;
   private int numberServers = 1;

   @BeforeEach
   public void before() {
      super.before();
      TestResourceTracker.setThreadTestName("hyperfoil-HotRodTest");
      hotrodServers = new HotRodServer[numberServers];
      for (int i = 0; i < numberServers; i++) {

         GlobalConfigurationBuilder globalBuilder = new GlobalConfigurationBuilder();
         globalBuilder.globalState().persistentLocation(Files.temporaryFolder().getPath());
         globalBuilder.globalState().enabled(true);
         globalBuilder.security().authorization().disable();

         HotRodServerConfigurationBuilder serverBuilder = new HotRodServerConfigurationBuilder();
         serverBuilder.adminOperationsHandler(new EmbeddedServerAdminOperationHandler());

         EmbeddedCacheManager em = new DefaultCacheManager(globalBuilder.build());
         createCache(em);

         hotrodServers[i] = HotRodClientTestingUtil.startHotRodServer(em, serverBuilder);
      }
   }

   protected abstract void createCache(EmbeddedCacheManager em);

   @AfterEach
   public void after() {
      if (hotrodServers != null) {
         for (HotRodServer hotRodServer : hotrodServers) {
            hotRodServer.stop();
         }
      }
   }

   @Override
   protected Benchmark loadBenchmark(InputStream config) throws IOException, ParserException {
      return BenchmarkParser.instance().buildBenchmark(config, TestUtil.benchmarkData(), serverParams());
   }

   /**
    * The embedded server binds a single address, so the client must use that very address. Resolving a name such as
    * <code>localhost</code> may yield the IPv6 loopback on a dual-stack host and the connection would be refused.
    */
   protected Map<String, String> serverParams() {
      return Map.of("HOST", hotrodServers[0].getHost(), "PORT", String.valueOf(hotrodServers[0].getPort()));
   }

   /**
    * Returns the statistics of the given metric. Fails with a clear message when there are none, for example
    * when the phase ended before any session sent a request.
    */
   protected static StatisticsSnapshot metricStats(Map<String, StatisticsSnapshot> stats, String metric) {
      StatisticsSnapshot snapshot = stats.get(metric);
      assertNotNull(snapshot,
            () -> "No statistics for metric '" + metric + "': no session sent a request. Metrics found: " + stats.keySet());
      return snapshot;
   }
}
