package io.hyperfoil.clustering;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import io.hyperfoil.clustering.messages.ConnectionStatsMessage;
import io.hyperfoil.clustering.messages.SessionStatsMessage;
import io.hyperfoil.clustering.messenger.AbstractMessenger;
import io.hyperfoil.clustering.messenger.IncomingMessage;
import io.hyperfoil.clustering.messenger.Subscription;
import io.hyperfoil.core.util.LowHigh;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * Session and connection statistics must use confirmed exchanges: a one-way send only confirms the
 * transport write, and the controller would wait for statistics that it never recorded.
 */
public class StatsSendersTest {

   @Test
   public void sessionStatisticsMustBeConfirmed() {
      ReplyMessenger messenger = new ReplyMessenger();
      List<String> aborted = new ArrayList<>();
      SessionStatsSender sender = new SessionStatsSender(messenger, "agent-0", "run-1",
            (what, cause) -> aborted.add(what + ": " + cause.getMessage()));

      sender.accept("main", 1, 2);
      sender.send();

      assertEquals(1, messenger.pending.size(), "the statistics must be sent as a request");
      Reply reply = messenger.pending.get(0);
      assertEquals(Feeds.STATS, reply.address());
      SessionStatsMessage message = assertInstanceOf(SessionStatsMessage.class, reply.message());
      assertEquals("agent-0", message.address);
      assertEquals("run-1", message.runId);
      assertEquals(1, message.sessionStats.size());
      assertLowHigh(new LowHigh(1, 2), message.sessionStats.get("main"));
      assertTrue(aborted.isEmpty(), "a pending reply must not abort the run");

      reply.promise().complete("OK");
      assertTrue(aborted.isEmpty(), "a confirmed exchange must not abort the run");

      sender.accept("main", 3, 4);
      sender.send();
      messenger.pending.get(1).promise().fail(new RuntimeException("lost"));
      assertEquals(List.of("session statistics: lost"), aborted);
   }

   @Test
   public void sessionStatisticsWithoutDataMustNotBeSent() {
      ReplyMessenger messenger = new ReplyMessenger();
      SessionStatsSender sender = new SessionStatsSender(messenger, "agent-0", "run-1",
            (what, cause) -> {
            });

      sender.send();

      assertTrue(messenger.pending.isEmpty());
   }

   @Test
   public void connectionStatisticsMustBeConfirmed() {
      ReplyMessenger messenger = new ReplyMessenger();
      List<String> aborted = new ArrayList<>();
      ConnectionStatsSender sender = new ConnectionStatsSender(messenger, "agent-0", "run-1",
            (what, cause) -> aborted.add(what + ": " + cause.getMessage()));

      sender.accept("example.com:8080", "tag", 1, 2);
      sender.send();

      assertEquals(1, messenger.pending.size(), "the statistics must be sent as a request");
      Reply reply = messenger.pending.get(0);
      assertEquals(Feeds.STATS, reply.address());
      ConnectionStatsMessage message = assertInstanceOf(ConnectionStatsMessage.class, reply.message());
      assertEquals("agent-0", message.address);
      assertEquals("run-1", message.runId);
      assertEquals(1, message.stats.size());
      assertLowHigh(new LowHigh(1, 2), message.stats.get("example.com:8080").get("tag"));
      assertTrue(aborted.isEmpty(), "a pending reply must not abort the run");

      reply.promise().complete("OK");
      assertTrue(aborted.isEmpty(), "a confirmed exchange must not abort the run");

      sender.accept("example.com:8080", "tag", 3, 4);
      sender.send();
      messenger.pending.get(1).promise().fail(new RuntimeException("lost"));
      assertEquals(List.of("connection statistics: lost"), aborted);
   }

   @Test
   public void connectionStatisticsMustNotReuseTheSentMap() {
      ReplyMessenger messenger = new ReplyMessenger();
      ConnectionStatsSender sender = new ConnectionStatsSender(messenger, "agent-0", "run-1",
            (what, cause) -> {
            });

      sender.accept("example.com:8080", "tag", 1, 2);
      sender.send();
      sender.accept("example.com:8080", "tag", 4, 8);
      sender.send();

      ConnectionStatsMessage first = assertInstanceOf(ConnectionStatsMessage.class, messenger.pending.get(0).message());
      ConnectionStatsMessage second = assertInstanceOf(ConnectionStatsMessage.class, messenger.pending.get(1).message());
      assertLowHigh(new LowHigh(1, 2), first.stats.get("example.com:8080").get("tag"));
      assertLowHigh(new LowHigh(4, 8), second.stats.get("example.com:8080").get("tag"));
   }

   private static void assertLowHigh(LowHigh expected, LowHigh actual) {
      assertEquals(expected.low, actual.low);
      assertEquals(expected.high, actual.high);
   }

   private record Reply(String address, Object message, Promise<Object> promise) {
   }

   /**
    * Fails the test if a sender uses one-way delivery, and hands out one pending reply per request so the
    * test decides whether the exchange was confirmed.
    */
   private static final class ReplyMessenger extends AbstractMessenger {
      private final List<Reply> pending = new ArrayList<>();

      @Override
      public void send(String address, Object message, Consumer<Throwable> onFailure) {
         throw new AssertionError("statistics must not use one-way send");
      }

      @Override
      public void publish(String address, Object message, Consumer<Throwable> onFailure) {
         throw new AssertionError("statistics must not use one-way publish");
      }

      @Override
      @SuppressWarnings("unchecked")
      public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
         Reply reply = new Reply(address, message, Promise.promise());
         pending.add(reply);
         return (Future<T>) reply.promise().future();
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
         return true;
      }
   }
}