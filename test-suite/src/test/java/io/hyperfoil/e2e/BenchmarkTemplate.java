package io.hyperfoil.e2e;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** A benchmark YAML template and the parameters used to instantiate it. */
record BenchmarkTemplate(String yaml, Map<String, String> params) {
   static BenchmarkTemplate load(String resource) {
      String path = "/e2e/" + resource;
      try (InputStream stream = BenchmarkTemplate.class.getResourceAsStream(path)) {
         if (stream == null) {
            throw new AssertionError("Cannot find benchmark template " + path);
         }
         String yaml = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
         BenchmarkTemplate benchmark = new BenchmarkTemplate(yaml, new LinkedHashMap<>());
         // The controller reports the !foreach variable as a mandatory parameter when the template is uploaded.
         benchmark.param("ITEM", "agent");
         return benchmark;
      } catch (IOException e) {
         throw new AssertionError("Cannot read benchmark template " + path, e);
      }
   }

   BenchmarkTemplate param(String name, Object value) {
      params.put(name, String.valueOf(value));
      return this;
   }

   BenchmarkTemplate replace(String placeholder, String value) {
      return new BenchmarkTemplate(yaml.replace(placeholder, value), new LinkedHashMap<>(params));
   }
}