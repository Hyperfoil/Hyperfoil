package io.hyperfoil.core.api;

import java.util.ServiceLoader;
import java.util.concurrent.ScheduledExecutorService;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.config.BenchmarkBuilder;
import io.hyperfoil.api.config.PluginConfig;
import io.hyperfoil.core.parser.ErgonomicsParser;
import io.hyperfoil.core.parser.Parser;

public interface Plugin {
   static Plugin lookup(PluginConfig config) {
      return ServiceLoader.load(Plugin.class).stream()
            .map(ServiceLoader.Provider::get)
            .filter(p -> p.configClass() == config.getClass())
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("Missing plugin for config " + config.getClass().getName()));
   }

   Class<? extends PluginConfig> configClass();

   String name();

   Parser<BenchmarkBuilder> parser();

   void enhanceErgonomics(ErgonomicsParser ergonomicsParser);

   /**
    * Creates the run-time data for this plugin.
    *
    * @param benchmark Benchmark that is about to be executed.
    * @param executors One executor per benchmark thread. Currently these are Netty {@code io.netty.channel.EventLoop}
    *        instances: plugins that rely on Netty cast the elements for now. This is a temporary arrangement; a
    *        Hyperfoil-owned scheduler abstraction replacing it is deferred to a later step.
    * @param agentId Id of the agent that will execute this benchmark (0 when running locally).
    * @return The plugin run data.
    */
   PluginRunData createRunData(Benchmark benchmark, ScheduledExecutorService[] executors, int agentId);
}
