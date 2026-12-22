package io.hyperfoil.clustering;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import io.hyperfoil.clustering.messages.PhaseStatsCompleteMessage;
import io.hyperfoil.clustering.messages.RequestStatsMessage;
import io.hyperfoil.clustering.messenger.AbstractMessenger;
import io.hyperfoil.clustering.messenger.IncomingMessage;
import io.hyperfoil.clustering.messenger.Messenger;
import io.hyperfoil.clustering.messenger.RemoteFailureException;
import io.hyperfoil.clustering.messenger.Subscription;
import io.hyperfoil.core.builders.StepCatalog;
import io.hyperfoil.core.util.CountDown;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * The controller must confirm every statistics exchange: the periodic statistics, the terminator
 * and the stats-complete notice. Any failure - the transport throws, the message never reaches
 * the wire, the reply never comes, the controller rejects it - aborts the run, because
 * statistics that were not recorded invalidate the results. A confirmed exchange must not abort,
 * and every counted reply must release the caller's count even when the abort throws.
 */
public class RequestStatsSenderTest {
   private static final long START_TIME = 1710774000000L;

   @Test
   public void aFailedStatsReplyMustAbortTheRun() {
      List<Aborted> aborted = new ArrayList<>();
      ReplyMessenger messenger = new ReplyMessenger();
      Benchmark benchmark = benchmark("main");
      RequestStatsSender sender = sender(benchmark, messenger, aborted);
      recordOneRequest(sender, phase(benchmark, "main"));

      AtomicBoolean completed = new AtomicBoolean();
      CountDown countDown = new CountDown(ar -> completed.set(true), 1);
      sender.send(countDown);
      sender.sendPhaseComplete(phase(benchmark, "main"), countDown);

      assertEquals(3, messenger.pending.size(),
            "the periodic statistics, the terminator and the stats-complete notice");
      assertTargetsStatsFeed(messenger);
      assertSnapshot(messenger.pending.get(0).message(), phase(benchmark, "main"), 0, "requests");
      assertTerminator(messenger.pending.get(1).message(), phase(benchmark, "main"));
      assertStatsComplete(messenger.pending.get(2).message(), "main");
      assertTrue(aborted.isEmpty(), "an exchange must not abort before its reply settles");

      // Only the periodic statistics and the terminator are counted; the stats-complete notice is not.
      // The countdown below releases the test's initial hold while both replies are still in flight,
      // so the count must stay open until every counted reply has decremented it.
      countDown.countDown();
      assertFalse(completed.get(), "the count must stay open while counted replies are in flight");

      RemoteFailureException rejection = new RemoteFailureException("statistics rejected");
      // The periodic statistics is the first counted reply to settle; the terminator keeps the count open.
      messenger.fail(0, rejection);
      assertEquals(List.of(new Aborted("statistics for main/0/requests", rejection)), aborted);
      assertFalse(completed.get(), "the terminator still holds the count open");

      // The stats-complete notice is not counted; settling it while the terminator is still in
      // flight must not close the count.
      messenger.fail(2, rejection);
      assertEquals(List.of(
            new Aborted("statistics for main/0/requests", rejection),
            new Aborted("the stats-complete notice for phase main", rejection)), aborted);
      assertFalse(completed.get(), "an uncounted reply must not close the count");

      // The terminator is the last counted reply; settling it closes the count.
      messenger.fail(1, rejection);
      assertEquals(List.of(
            new Aborted("statistics for main/0/requests", rejection),
            new Aborted("the stats-complete notice for phase main", rejection),
            new Aborted("the statistics terminator for phase main", rejection)), aborted);
      assertTrue(completed.get(), "settling every counted reply must close the count");
   }

   @Test
   public void aConfirmedStatsExchangeMustNotAbortTheRun() {
      List<Aborted> aborted = new ArrayList<>();
      ReplyMessenger messenger = new ReplyMessenger();
      Benchmark benchmark = benchmark("main");
      RequestStatsSender sender = sender(benchmark, messenger, aborted);
      recordOneRequest(sender, phase(benchmark, "main"));

      AtomicBoolean completed = new AtomicBoolean();
      CountDown countDown = new CountDown(ar -> completed.set(true), 1);
      sender.send(countDown);
      sender.sendPhaseComplete(phase(benchmark, "main"), countDown);

      assertEquals(3, messenger.pending.size());
      countDown.countDown();
      assertFalse(completed.get(), "the count must stay open while counted replies are in flight");

      messenger.complete(0, "OK");
      assertTrue(aborted.isEmpty(), "a confirmed exchange must not abort the run");
      assertFalse(completed.get(), "the terminator still holds the count open");

      messenger.complete(2, "OK");
      assertTrue(aborted.isEmpty(), "a confirmed exchange must not abort the run");
      assertFalse(completed.get(), "an uncounted reply must not close the count");

      messenger.complete(1, "OK");
      assertTrue(aborted.isEmpty(), "a confirmed exchange must not abort the run");
      assertTrue(completed.get(), "settling every counted reply must close the count");
   }

   @Test
   public void aFailedStatsCompleteForEveryPhaseMustAbortTheRun() {
      List<Aborted> aborted = new ArrayList<>();
      ReplyMessenger messenger = new ReplyMessenger();
      Benchmark benchmark = benchmark("main", "second");
      RequestStatsSender sender = sender(benchmark, messenger, aborted);
      // Only main has recorded statistics, so only main gets a terminator. The stats-complete notice
      // goes to every phase.
      recordOneRequest(sender, phase(benchmark, "main"));

      AtomicBoolean completed = new AtomicBoolean();
      CountDown countDown = new CountDown(ar -> completed.set(true), 1);
      sender.sendPhaseComplete(null, countDown);

      assertEquals(3, messenger.pending.size(), "the terminator for main and the notice for both phases");
      assertTargetsStatsFeed(messenger);
      assertTerminator(messenger.pending.get(0).message(), phase(benchmark, "main"));
      assertStatsComplete(messenger.pending.get(1).message(), "main");
      assertStatsComplete(messenger.pending.get(2).message(), "second");

      countDown.countDown();
      assertFalse(completed.get(), "the count must stay open while the terminator is in flight");

      RemoteFailureException rejection = new RemoteFailureException("statistics rejected");
      // The notice for main is not counted; settling it must not close the count.
      messenger.fail(1, rejection);
      assertEquals(List.of(new Aborted("the stats-complete notice for phase main", rejection)), aborted);
      assertFalse(completed.get(), "an uncounted reply must not close the count");

      // The terminator is the only counted reply; settling it must close the count even though the
      // notice for second is still in flight - that notice is not counted either.
      messenger.fail(0, rejection);
      assertEquals(List.of(
            new Aborted("the stats-complete notice for phase main", rejection),
            new Aborted("the statistics terminator for phase main", rejection)), aborted);
      assertTrue(completed.get(), "settling every counted reply must close the count");

      messenger.fail(2, rejection);
      assertEquals(List.of(
            new Aborted("the stats-complete notice for phase main", rejection),
            new Aborted("the statistics terminator for phase main", rejection),
            new Aborted("the stats-complete notice for phase second", rejection)),
            aborted);
   }

   @Test
   public void aPhaseCompletionMustOnlySendItsOwnTerminatorAndNotice() {
      List<Aborted> aborted = new ArrayList<>();
      ReplyMessenger messenger = new ReplyMessenger();
      Benchmark benchmark = benchmark("main", "second");
      RequestStatsSender sender = sender(benchmark, messenger, aborted);
      recordOneRequest(sender, phase(benchmark, "main"));
      recordOneRequest(sender, phase(benchmark, "second"));

      AtomicBoolean completed = new AtomicBoolean();
      CountDown countDown = new CountDown(ar -> completed.set(true), 1);
      sender.sendPhaseComplete(phase(benchmark, "main"), countDown);

      assertEquals(2, messenger.pending.size(), "only the completed phase gets a terminator and a notice");
      assertTargetsStatsFeed(messenger);
      assertTerminator(messenger.pending.get(0).message(), phase(benchmark, "main"));
      assertStatsComplete(messenger.pending.get(1).message(), "main");

      countDown.countDown();
      assertFalse(completed.get(), "the count must stay open while the terminator is in flight");

      RemoteFailureException rejection = new RemoteFailureException("statistics rejected");
      // The terminator is the only counted reply; settling it must close the count even though the
      // notice is still in flight - the notice is not counted.
      messenger.fail(0, rejection);
      assertEquals(List.of(new Aborted("the statistics terminator for phase main", rejection)), aborted);
      assertTrue(completed.get(), "settling every counted reply must close the count");

      messenger.fail(1, rejection);
      assertEquals(List.of(
            new Aborted("the statistics terminator for phase main", rejection),
            new Aborted("the stats-complete notice for phase main", rejection)), aborted);
   }

   @Test
   public void aWireFailureMustAbortTheRun() {
      List<Aborted> aborted = new ArrayList<>();
      IllegalStateException encodeFailure = new IllegalStateException("cannot encode the message");
      ReplyMessenger messenger = new ReplyMessenger(encodeFailure);
      Benchmark benchmark = benchmark("main");
      RequestStatsSender sender = sender(benchmark, messenger, aborted);
      recordOneRequest(sender, phase(benchmark, "main"));

      AtomicBoolean completed = new AtomicBoolean();
      CountDown countDown = new CountDown(ar -> completed.set(true), 1);
      sender.send(countDown);
      sender.sendPhaseComplete(phase(benchmark, "main"), countDown);

      // The futures fail on the spot, so every abort is already recorded when the calls return.
      assertEquals(List.of(
            new Aborted("statistics for main/0/requests", encodeFailure),
            new Aborted("the statistics terminator for phase main", encodeFailure),
            new Aborted("the stats-complete notice for phase main", encodeFailure)),
            aborted);
      assertFalse(completed.get(), "the count must stay open while the test's own hold is in place");
      countDown.countDown();
      assertTrue(completed.get(), "a reply that failed on the spot must release the count");
   }

   @Test
   public void aRequestThatCannotBeMadeMustAbortTheRun() {
      List<Aborted> aborted = new ArrayList<>();
      IllegalStateException encodeFailure = new IllegalStateException("cannot encode the message");
      // The transport throws on the caller's stack before any future exists.
      ReplyMessenger messenger = new ReplyMessenger(encodeFailure, true);
      Benchmark benchmark = benchmark("main");
      RequestStatsSender sender = sender(benchmark, messenger, aborted);
      recordOneRequest(sender, phase(benchmark, "main"));

      AtomicBoolean completed = new AtomicBoolean();
      CountDown countDown = new CountDown(ar -> completed.set(true), 1);
      sender.send(countDown);
      sender.sendPhaseComplete(phase(benchmark, "main"), countDown);

      // The sender turns the throw into a failed reply, so every abort is already recorded when
      // the calls return.
      assertEquals(List.of(
            new Aborted("statistics for main/0/requests", encodeFailure),
            new Aborted("the statistics terminator for phase main", encodeFailure),
            new Aborted("the stats-complete notice for phase main", encodeFailure)),
            aborted);
      assertFalse(completed.get(), "the count must stay open while the test's own hold is in place");
      countDown.countDown();
      assertTrue(completed.get(), "a reply that failed on the spot must release the count");
   }

   @Test
   public void aThrowingAbortMustStillReleaseTheCount() {
      List<String> aborted = new ArrayList<>();
      ReplyMessenger messenger = new ReplyMessenger();
      Benchmark benchmark = benchmark("main");
      AtomicBoolean completed = new AtomicBoolean();
      CountDown countDown = new CountDown(ar -> completed.set(true), 1);
      RequestStatsSender sender = new RequestStatsSender(benchmark, messenger, "agent-0", "0000",
            (what, cause) -> {
               aborted.add(what);
               throw new IllegalStateException("cannot abort " + what);
            });
      recordOneRequest(sender, phase(benchmark, "main"));

      sender.send(countDown);
      sender.sendPhaseComplete(phase(benchmark, "main"), countDown);
      countDown.countDown();
      assertFalse(completed.get(), "the count must stay open while counted replies are in flight");

      RemoteFailureException rejection = new RemoteFailureException("statistics rejected");
      // The abort runs and throws; the exception stops inside the future, but the reply must still
      // release the count - a caller waiting on the count must not hang forever.
      messenger.fail(0, rejection);
      assertEquals(List.of("statistics for main/0/requests"), aborted);
      assertFalse(completed.get(), "the terminator still holds the count open");

      messenger.fail(1, rejection);
      assertEquals(List.of(
            "statistics for main/0/requests",
            "the statistics terminator for phase main"), aborted);
      assertTrue(completed.get(), "the count must be released even when the abort throws");

      // The uncounted notice settles too; its abort throws without touching the count.
      messenger.fail(2, rejection);
      assertEquals(List.of(
            "statistics for main/0/requests",
            "the statistics terminator for phase main",
            "the stats-complete notice for phase main"), aborted);
   }

   /** An abort as the sender reports it: the exchange that failed and the cause from the failed reply. */
   private record Aborted(String what, Throwable cause) {
   }

   /** A benchmark with the given phases, each running one user for a short time. */
   private static Benchmark benchmark(String... phaseNames) {
      BenchmarkBuilder builder = BenchmarkBuilder.builder().name("request-stats-sender");
      for (String phaseName : phaseNames) {
         builder.addPhase(phaseName).always(1).duration(1000)
               .scenario()
               .initialSequence("sequence")
               .step(StepCatalog.SC).thinkTime(1, TimeUnit.MILLISECONDS)
               .endStep()
               .endSequence();
      }
      return builder.build();
   }

   private static Phase phase(Benchmark benchmark, String name) {
      return benchmark.phases().stream().filter(p -> p.name().equals(name)).findFirst().orElseThrow();
   }

   private static RequestStatsSender sender(Benchmark benchmark, Messenger messenger, List<Aborted> aborted) {
      return new RequestStatsSender(benchmark, messenger, "agent-0", "0000",
            (what, cause) -> aborted.add(new Aborted(what, cause)));
   }

   /** Records one request so the senders below have statistics to carry. */
   private static void recordOneRequest(RequestStatsSender sender, Phase phase) {
      SessionStatistics sessionStats = new SessionStatistics();
      Statistics statistics = sessionStats.getOrCreate(phase, 0, "requests", START_TIME);
      statistics.incrementRequests(FIXED_START_TIME, null);
      statistics.end(START_TIME);
      sender.accept(sessionStats);
   }

   private static void assertTargetsStatsFeed(ReplyMessenger messenger) {
      messenger.pending.forEach(reply -> assertEquals(Feeds.STATS, reply.address()));
   }

   /** The periodic statistics message carries the snapshot for one phase, step and metric. */
   private static void assertSnapshot(Object message, Phase phase, int stepId, String metric) {
      RequestStatsMessage snapshot = assertInstanceOf(RequestStatsMessage.class, message);
      assertEquals(phase.id(), snapshot.phaseId);
      assertEquals(stepId, snapshot.stepId);
      assertEquals(metric, snapshot.metric);
      assertNotNull(snapshot.statistics, "the periodic statistics must carry the snapshot");
   }

   /** The terminator tells the controller that no more statistics follow for the phase. */
   private static void assertTerminator(Object message, Phase phase) {
      RequestStatsMessage terminator = assertInstanceOf(RequestStatsMessage.class, message);
      assertEquals(phase.id(), terminator.phaseId);
      assertEquals(-1, terminator.stepId);
      assertNull(terminator.metric);
      assertNull(terminator.statistics, "the terminator must not carry statistics");
   }

   private static void assertStatsComplete(Object message, String phaseName) {
      PhaseStatsCompleteMessage notice = assertInstanceOf(PhaseStatsCompleteMessage.class, message);
      assertEquals(phaseName, notice.phase);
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

   /**
    * Hands out one promise per request and settles nothing on its own, so the sender attaches its
    * handlers to futures that are still pending, like a reply that fails later. Every request is
    * recorded with its address and message; the test settles the replies. Built with a failure,
    * requests fail at once, like a message that never reaches the wire. Built to throw, the
    * primitive request methods throw on the caller's stack, and the derived overloads turn the
    * throw into a failed reply.
    */
   private static final class ReplyMessenger extends AbstractMessenger {
      /** One recorded request: the address it went to, the message it carried, the promise for its reply. */
      private record Reply(String address, Object message, Promise<String> promise) {
      }

      private final List<Reply> pending = new ArrayList<>();
      private final RuntimeException failureOnTheSpot;
      private final boolean failByThrowing;

      ReplyMessenger() {
         this(null, false);
      }

      ReplyMessenger(RuntimeException failureOnTheSpot) {
         this(failureOnTheSpot, false);
      }

      ReplyMessenger(RuntimeException failureOnTheSpot, boolean failByThrowing) {
         this.failureOnTheSpot = failureOnTheSpot;
         this.failByThrowing = failByThrowing;
      }

      void fail(int index, Throwable cause) {
         pending.get(index).promise().fail(cause);
      }

      void complete(int index, String reply) {
         pending.get(index).promise().complete(reply);
      }

      @Override
      public void send(String address, Object message, Consumer<Throwable> onFailure) {
         throw new UnsupportedOperationException();
      }

      @Override
      public void publish(String address, Object message, Consumer<Throwable> onFailure) {
         throw new UnsupportedOperationException();
      }

      @Override
      @SuppressWarnings("unchecked")
      public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
         if (failureOnTheSpot != null) {
            if (failByThrowing) {
               throw failureOnTheSpot;
            }
            return Future.failedFuture(failureOnTheSpot);
         }
         Promise<String> promise = Promise.promise();
         pending.add(new Reply(address, message, promise));
         return (Future<T>) promise.future();
      }

      @Override
      public <T> Future<T> request(String address, Object message, long timeoutMs, Consumer<Throwable> onFailure) {
         return request(address, message, onFailure);
      }

      @Override
      public Subscription onMessage(String address, Consumer<IncomingMessage> handler) {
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
