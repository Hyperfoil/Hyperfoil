package io.hyperfoil.http.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.util.Deque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.core.impl.EventLoopFactory;
import io.hyperfoil.core.session.SessionFactory;
import io.hyperfoil.http.HttpRequestPool;
import io.hyperfoil.http.HttpRunData;
import io.hyperfoil.http.api.HttpRequest;
import io.hyperfoil.http.config.Http;
import io.hyperfoil.http.config.HttpBuilder;
import io.hyperfoil.http.config.Protocol;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;

/**
 * Checks the condition of {@code HttpConnection#closeIfInFlight}: the connection must be closed
 * while the given request is still in flight on it, and stay open once it is not.
 */
public class CloseIfInFlightTest {
   private EventLoopGroup group;

   @AfterEach
   public void shutdownEventLoop() {
      if (group != null) {
         group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
      }
   }

   @Test
   public void testClosesOnlyWhileRequestInFlight() throws Exception {
      // a bare connection without a channel is enough: this tests only the close decision.
      // close() is overridden and counted, as the actual teardown needs a live channel.
      group = EventLoopFactory.INSTANCE.create(1);
      EventLoop connectionLoop = group.next();
      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      AtomicInteger closes = new AtomicInteger();
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public void close() {
            closes.incrementAndGet();
         }
      };
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      HttpRequest otherRequest = HttpRequestPool.get(session).acquire();
      Deque<HttpRequest> inflights = inFlights(connection);

      // the request is not in flight: the connection must stay open
      connection.closeIfInFlight(request);
      assertEquals(0, closes.get(), "Must not close while the request is not in flight");

      // the request is in flight: the connection must be closed
      inflights.add(request);
      connection.closeIfInFlight(request);
      assertEquals(1, closes.get(), "Must close while the request is in flight");

      // the request completed and was removed: no further close
      inflights.remove(request);
      connection.closeIfInFlight(request);
      assertEquals(1, closes.get(), "Must not close again once the request is not in flight");

      // a different request reuses the connection: closing must check that this request is
      // in flight, not that the connection is busy
      inflights.add(otherRequest);
      connection.closeIfInFlight(request);
      assertEquals(1, closes.get(), "Must not close when only a different request is in flight");
   }

   @SuppressWarnings("unchecked")
   private static Deque<HttpRequest> inFlights(Http1xConnection connection) throws Exception {
      // the in-flight queue is normally filled through the write path, which needs a live channel;
      // the decision under test reads the queue alone
      Field field = Http1xConnection.class.getDeclaredField("inflights");
      field.setAccessible(true);
      return (Deque<HttpRequest>) field.get(connection);
   }
}
