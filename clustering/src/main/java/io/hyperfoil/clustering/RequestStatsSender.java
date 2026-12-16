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
         requireConfirmation(
               requestStats(new RequestStatsMessage(address, runId, phase.id(), stepId, metric, copy)),
               "statistics for " + phase.name() + "/" + stepId + "/" + metric, countDown);
      }
   }

   /**
    * Sends the statistics terminator and the stats-complete notice for the phase, or for every
    * phase when {@code phase} is null. The terminator takes an entry on {@code countDown}; the
    * notice does not, because no caller waits for it. A notice that is not confirmed still
    * aborts the run.
    */
   public void sendPhaseComplete(Phase phase, CountDown countDown) {
      for (int phaseAndStepId : aggregated.keySet()) {
         if (phase != null && phase != phases[phaseAndStepId >> 16]) {
            continue;
         }

         requireConfirmation(
               requestStats(new RequestStatsMessage(address, runId, phaseAndStepId >> 16, -1, null, null)),
               "the statistics terminator for phase " + phases[phaseAndStepId >> 16].name(), countDown);
      }
      if (phase == null) {
         // TODO: it would be better to not send this for those phases that are already complete
         for (Phase p : phases) {
            requireConfirmation(requestStats(new PhaseStatsCompleteMessage(address, runId, p.name())),
                  "the stats-complete notice for phase " + p.name());
         }
      } else {
         requireConfirmation(requestStats(new PhaseStatsCompleteMessage(address, runId, phase.name())),
               "the stats-complete notice for phase " + phase.name());
      }
   }

   /**
    * Requires the controller to confirm a stats exchange. Any failure - the message could not be
    * put on the wire, the reply timed out, nobody listens on the address, or the controller
    * rejected it - aborts the run: the controller would wait forever for a phase whose stats are
    * already collected.
    */
   private void requireConfirmation(Future<?> reply, String what) {
      reply.onFailure(cause -> abort.accept(what, cause));
   }

   /**
    * Requires confirmation as above, and counts the exchange on the caller's count: the entry is
    * taken here and released when the reply settles, whether the abort ran or threw, so the caller
    * is never left waiting.
    */
   private void requireConfirmation(Future<?> reply, String what, CountDown countDown) {
      countDown.increment();
      reply.onComplete(ar -> {
         try {
            if (ar.failed()) {
               abort.accept(what, ar.cause());
            }
         } finally {
            countDown.countDown();
         }
      });
   }

   /**
    * Sends a request on the statistics feed. A transport that throws instead of returning a failed
    * future fails the returned future here, so the run aborts like any other lost exchange.
    */
   private Future<?> requestStats(Object message) {
      try {
         return messenger.request(Feeds.STATS, message);
      } catch (RuntimeException e) {
         return Future.failedFuture(e);
      }
   }
}
