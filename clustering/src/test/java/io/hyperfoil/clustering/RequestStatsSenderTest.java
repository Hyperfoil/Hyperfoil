package io.hyperfoil.clustering;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.config.BenchmarkBuilder;
import io.hyperfoil.api.config.Phase;
import io.hyperfoil.api.config.StartTimeSource;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.statistics.SessionStatistics;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.clustering.messenger.IncomingMessage;
import io.hyperfoil.clustering.messenger.Messenger;
import io.hyperfoil.clustering.messenger.RemoteFailureException;
import io.hyperfoil.clustering.messenger.Subscription;
import io.hyperfoil.core.builders.StepCatalog;
import io.hyperfoil.core.util.CountDown;
import io.vertx.core.Future;

/**
 * A statistics exchange that fails only asynchronously - a reply timeout, nobody listening on the
 * address, or the controller rejecting the message - is reported solely through the returned future;
 * the wire-failure handler is never invoked. The run must be aborted all the same: statistics that were
 * not recorded invalidate the results. Every request site must abort: the periodic statistics, the
 * statistics terminator and the stats-complete notice.
 */
public class RequestStatsSenderTest {
   private static final long START_TIME = 1710774000000L;

   @Test
   public void aFailedStatsReplyMustAbortTheRun() {
      List<String> aborted = new ArrayList<>();
      Messenger messenger = new FailingReplyMessenger();
      Benchmark benchmark = benchmark();
      RequestStatsSender sender = new RequestStatsSender(benchmark, messenger, "agent-0", "0000",
            (what, cause) -> aborted.add(what));

      // One recorded request, so the send and the terminator below have something to carry.
      Phase phase = benchmark.phases().iterator().next();
      SessionStatistics sessionStats = new SessionStatistics();
      Statistics statistics = sessionStats.getOrCreate(phase, 0, "requests", START_TIME);
      statistics.incrementRequests(FIXED_START_TIME, null);
      statistics.end(START_TIME);
      sender.accept(sessionStats);

      AtomicBoolean completed = new AtomicBoolean();
      CountDown countDown = new CountDown(ar -> completed.set(true), 1);
      sender.send(countDown);
      sender.sendPhaseComplete(phase, countDown);

      assertTrue(aborted.contains("statistics for main/0/requests"),
            "the failed periodic statistics must abort the run, aborted: " + aborted);
      assertTrue(aborted.contains("the statistics terminator for phase main"),
            "the failed statistics terminator must abort the run, aborted: " + aborted);
      assertTrue(aborted.contains("the stats-complete notice for phase main"),
            "the failed stats-complete notice must abort the run, aborted: " + aborted);
      // Every request incremented the count and its failed reply decremented it again: the count is
      // back at its start, so the one countdown below closes it. A missing decrement would leave it
      // open, an early one would have completed it before this line.
      assertFalse(completed.get(), "the count must not reach zero before all replies settled");
      countDown.countDown();
      assertTrue(completed.get(), "every request must have counted its reply down");
   }

   /** A benchmark whose single phase feeds the sender with a real {@link Phase}. */
   private static Benchmark benchmark() {
      BenchmarkBuilder builder = BenchmarkBuilder.builder().name("request-stats-sender");
      builder.addPhase("main").always(1).duration(1000)
            .scenario()
            .initialSequence("sequence")
            .step(StepCatalog.SC).thinkTime(1, TimeUnit.MILLISECONDS)
            .endStep()
            .endSequence();
      return builder.build();
   }

   private static final StartTimeSource FIXED_START_TIME = new StartTimeSource() {
      @Override
      public long getStartTimestampMillis(Session session) {
         return START_TIME;
      }

      @Override
      public long getStartTimestampNanos(Session session) {
         return 0;
      }

      @Override
      public long getFiredTimestampMillis(Session session) {
         return START_TIME;
      }

      @Override
      public void setFiredTimestampMillis(Session session) {
      }
   };

   /** Fails every request through the returned future only, without invoking the wire-failure handler. */
   private static final class FailingReplyMessenger implements Messenger {
      @Override
      public void send(String address, Object message, Consumer<Throwable> onFailure) {
         throw new UnsupportedOperationException();
      }

      @Override
      public void publish(String address, Object message, Consumer<Throwable> onFailure) {
         throw new UnsupportedOperationException();
      }

      @Override
      public <T> Future<T> request(String address, Object message, long timeoutMs, Consumer<Throwable> onFailure) {
         return Future.failedFuture(new RemoteFailureException("statistics rejected"));
      }

      @Override
      public Subscription onMessage(String address, Consumer<IncomingMessage> handler) {
         throw new UnsupportedOperationException();
      }

      @Override
      public Future<Void> close() {
         throw new UnsupportedOperationException();
      }

      @Override
      public void onNodeLeft(Consumer<String> handler) {
         throw new UnsupportedOperationException();
      }

      @Override
      public String nodeId() {
         return "test";
      }

      @Override
      public boolean canReach(String nodeId) {
         return false;
      }
   }
}
