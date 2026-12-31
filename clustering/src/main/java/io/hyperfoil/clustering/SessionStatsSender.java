package io.hyperfoil.clustering;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BiConsumer;

import io.hyperfoil.clustering.messages.SessionStatsMessage;
import io.hyperfoil.clustering.messenger.Messenger;
import io.hyperfoil.core.impl.SessionStatsConsumer;
import io.hyperfoil.core.util.LowHigh;

public class SessionStatsSender implements SessionStatsConsumer {
   private final String address;
   private final String runId;
   private final Messenger messenger;
   private final BiConsumer<String, Throwable> abort;
   private Map<String, LowHigh> sessionStats;

   public SessionStatsSender(Messenger messenger, String address, String runId, BiConsumer<String, Throwable> abort) {
      this.address = address;
      this.runId = runId;
      this.messenger = messenger;
      this.abort = abort;
   }

   public void send() {
      if (sessionStats != null) {
         // A one-way send does not confirm that the controller recorded the statistics. The controller
         // replies to every stats message, so use a confirmed exchange and abort when it fails.
         messenger.request(Feeds.STATS, new SessionStatsMessage(address, runId, System.currentTimeMillis(), sessionStats),
               "session statistics", abort);
         sessionStats = null;
      }
   }

   @Override
   public void accept(String phase, int minSessions, int maxSessions) {
      if (sessionStats == null) {
         sessionStats = new HashMap<>();
      }
      sessionStats.put(phase, new LowHigh(minSessions, maxSessions));
   }
}
