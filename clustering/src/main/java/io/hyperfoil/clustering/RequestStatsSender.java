package io.hyperfoil.clustering;

import java.util.function.BiConsumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.config.Phase;
import io.hyperfoil.api.statistics.StatisticsSnapshot;
import io.hyperfoil.clustering.messages.PhaseStatsCompleteMessage;
import io.hyperfoil.clustering.messages.RequestStatsMessage;
import io.hyperfoil.clustering.messenger.Messenger;
import io.hyperfoil.core.impl.statistics.StatisticsCollector;
import io.hyperfoil.core.util.CountDown;
import io.vertx.core.Future;

public class RequestStatsSender extends StatisticsCollector {
   private static final Logger log = LogManager.getLogger(RequestStatsSender.class);

   private final String address;
   private final String runId;
   private final Messenger messenger;
   private final BiConsumer<String, Throwable> abort;
   private final StatisticsConsumer sendStats = this::sendStats;

   public RequestStatsSender(Benchmark benchmark, Messenger messenger, String address, String runId,
         BiConsumer<String, Throwable> abort) {
      super(benchmark);
      this.messenger = messenger;
      this.address = address;
      this.runId = runId;
      this.abort = abort;
   }

   public void send(CountDown completion) {
      visitStatistics(sendStats, completion);
   }

   private void sendStats(Phase phase, int stepId, String metric, StatisticsSnapshot statistics, CountDown countDown) {
      if (statistics.histogram.getEndTimeStamp() >= statistics.histogram.getStartTimeStamp()) {
         log.debug("Sending stats for {} {}/{}, id {}: {} requests, {} responses", phase.name(), stepId, metric,
               statistics.sequenceId, statistics.requestCount, statistics.responseCount);
         // On clustered eventbus, ObjectCodec is not called synchronously so we *must* do a copy here.
         // (on a local eventbus we'd have to do a copy in transform() anyway)
         StatisticsSnapshot copy = statistics.clone();
         countDown.increment();
         // The returned future reports every failure - a message that cannot be put on the wire, a reply
         // timeout, nobody listening on the address, or the controller rejecting the message. Either way
         // these statistics were not recorded, and results that silently omit them are invalid, so the
         // run is aborted; no separate wire-failure handler is needed.
         messenger.request(Feeds.STATS, new RequestStatsMessage(address, runId, phase.id(), stepId, metric, copy))
               .onComplete(reply -> {
                  if (reply.failed()) {
                     abort.accept("statistics for " + phase.name() + "/" + stepId + "/" + metric, reply.cause());
                  }
                  countDown.countDown();
               });
      }
   }

   public void sendPhaseComplete(Phase phase, CountDown countDown) {
      for (int phaseAndStepId : aggregated.keySet()) {
         if (phase != null && phase != phases[phaseAndStepId >> 16]) {
            continue;
         }

         countDown.increment();
         // Same contract as sendStats: an unconfirmed exchange means unrecorded statistics.
         messenger.request(Feeds.STATS, new RequestStatsMessage(address, runId, phaseAndStepId >> 16, -1, null, null))
               .onComplete(reply -> {
                  if (reply.failed()) {
                     abort.accept("the statistics terminator for phase " + phases[phaseAndStepId >> 16].name(),
                           reply.cause());
                  }
                  countDown.countDown();
               });
      }
      if (phase == null) {
         // TODO: it would be better to not send this for those phases that are already complete
         for (Phase p : phases) {
            abortOnFailedReply(messenger.request(Feeds.STATS, new PhaseStatsCompleteMessage(address, runId, p.name())),
                  "the stats-complete notice for phase " + p.name());
         }
      } else {
         abortOnFailedReply(messenger.request(Feeds.STATS, new PhaseStatsCompleteMessage(address, runId, phase.name())),
               "the stats-complete notice for phase " + phase.name());
      }
   }

   /**
    * Aborts the run when a stats-complete notice was not confirmed - the message could not be put on the
    * wire, the reply timed out, nobody listens on the address, or the controller rejected it. A lost
    * notice would leave the controller waiting forever for a phase whose stats are already collected.
    */
   private void abortOnFailedReply(Future<?> reply, String what) {
      reply.onComplete(ar -> {
         if (ar.failed()) {
            abort.accept(what, ar.cause());
         }
      });
   }
}
