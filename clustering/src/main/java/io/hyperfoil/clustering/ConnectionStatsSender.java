package io.hyperfoil.clustering;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BiConsumer;

import io.hyperfoil.api.connection.ConnectionStatsConsumer;
import io.hyperfoil.clustering.messages.ConnectionStatsMessage;
import io.hyperfoil.clustering.messenger.Messenger;
import io.hyperfoil.core.util.LowHigh;

public class ConnectionStatsSender implements ConnectionStatsConsumer {
   private final Messenger messenger;
   private final String address;
   private final String runId;
   private final BiConsumer<String, Throwable> abort;
   private Map<String, Map<String, LowHigh>> stats = new HashMap<>();

   public ConnectionStatsSender(Messenger messenger, String address, String runId, BiConsumer<String, Throwable> abort) {
      this.messenger = messenger;
      this.address = address;
      this.runId = runId;
      this.abort = abort;
   }

   public void send() {
      // A one-way send does not confirm that the controller recorded the statistics. The controller
      // replies to every stats message, so use a confirmed exchange and abort when it fails.
      messenger.request(Feeds.STATS, new ConnectionStatsMessage(address, runId, System.currentTimeMillis(), stats),
            "connection statistics", abort);
      // the eventBus may process this asynchronously so we can't reuse the map
      stats = new HashMap<>();
   }

   @Override
   public void accept(String authority, String tag, int min, int max) {
      Map<String, LowHigh> byTag = stats.computeIfAbsent(authority, a -> new HashMap<>());
      LowHigh lowHigh = byTag.computeIfAbsent(tag, t -> new LowHigh());
      lowHigh.low += min;
      lowHigh.high += max;
   }
}
