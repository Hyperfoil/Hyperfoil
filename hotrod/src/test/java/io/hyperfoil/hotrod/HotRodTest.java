package io.hyperfoil.hotrod;

import static org.infinispan.commons.test.Exceptions.assertException;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

import org.infinispan.configuration.cache.ConfigurationBuilder;
import org.infinispan.manager.EmbeddedCacheManager;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.statistics.StatisticsSnapshot;

public class HotRodTest extends BaseHotRodTest {

   @Test
   public void testHotRodPut() {
      Benchmark benchmark = loadScenario("scenarios/HotRodPutTest.hf.yaml");
      StatisticsSnapshot stats = metricStats(runScenario(benchmark), "example");
      assertTrue(stats.requestCount > 0);
      assertEquals(0, stats.connectionErrors);
   }

   @Test
   public void testHotRodGet() {
      Benchmark benchmark = loadScenario("scenarios/HotRodTestGet.hf.yaml");
      StatisticsSnapshot stats = metricStats(runScenario(benchmark), "example");
      assertTrue(stats.requestCount > 0);
      assertEquals(0, stats.connectionErrors);
   }

   @Test
   public void testUndefinedCache() throws Exception {
      try (InputStream is = getClass().getClassLoader().getResourceAsStream("scenarios/HotRodPutTest.hf.yaml")) {
         String cacheName = "something-else-undefined";
         Map<String, String> params = new HashMap<>(serverParams());
         params.put("CACHE", cacheName);
         Benchmark benchmark = loadBenchmark(is, params);

         RuntimeException e = assertThrows(RuntimeException.class, () -> runScenario(benchmark));
         assertException(RuntimeException.class, IllegalArgumentException.class,
               String.format("Cache '%s' is not a defined cache", cacheName), e);
      }
   }

   @Override
   protected void createCache(EmbeddedCacheManager em) {
      ConfigurationBuilder cacheBuilder = new ConfigurationBuilder();
      em.createCache("my-cache", cacheBuilder.build());
   }
}
