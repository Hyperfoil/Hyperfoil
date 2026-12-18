package io.hyperfoil.http.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.Deque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.session.SequenceInstance;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.core.impl.EventLoopFactory;
import io.hyperfoil.core.session.SessionFactory;
import io.hyperfoil.http.HttpRequestPool;
import io.hyperfoil.http.HttpRunData;
import io.hyperfoil.http.api.HttpMethod;
import io.hyperfoil.http.api.HttpRequest;
import io.hyperfoil.http.config.Http;
import io.hyperfoil.http.config.HttpBuilder;
import io.hyperfoil.http.config.Protocol;
import io.hyperfoil.http.steps.HttpResponseHandlersImpl;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;

/**
 * Checks the condition of {@code HttpConnection#closeIfInFlight}: the connection must be closed
 * while the given request is still in flight on it, and stay open once it is not. The session
 * reset must uphold this even when the connection's event loop is already shut down.
 */
public class CloseIfInFlightTest {
   private EventLoopGroup group;
   private EventLoop connectionLoop;
   private HttpClientPoolImpl clientPool;

   @BeforeEach
   public void setUp() throws SSLException {
      group = EventLoopFactory.INSTANCE.create(1);
      connectionLoop = group.next();
      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop }, Benchmark.forTesting(), 0);
   }

   @AfterEach
   public void shutdownEventLoop() throws Exception {
      if (group != null) {
         group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
      }
   }

   @Test
   public void testClosesOnlyWhileRequestInFlight() throws Exception {
      // a bare connection without a channel is enough: this tests only the close decision.
      AtomicInteger closes = new AtomicInteger();
      Http1xConnection connection = newConnection(closes::incrementAndGet);
      Session session = newSession();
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

   /**
    * Benchmark teardown may race the session reset so that the connection's event loop is
    * already shut down. The reset must still complete the requests attached to the connection:
    * it closes the connection for the request that is in flight on it, and completes the
    * request that is not in flight on it without closing the connection.
    */
   @Test
   public void testSessionResetWithConnectionLoopShutDown() throws Exception {
      AtomicInteger closes = new AtomicInteger();
      Http1xConnection connection = newConnection(closes::incrementAndGet);
      registerConnection(connection);
      Session session = newSession();

      // the first request is in flight on the connection; the second is attached but not sent
      HttpRequest[] requests = new HttpRequest[2];
      for (int i = 0; i < requests.length; ++i) {
         requests[i] = HttpRequestPool.get(session).acquire();
         requests[i].method = HttpMethod.GET;
         requests[i].path = "/";
         requests[i].start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
         requests[i].handlers = HttpResponseHandlersImpl.Builder.forTesting().build();
         requests[i].attach(connection);
      }
      inFlights(connection).add(requests[0]);

      // the connection's event loop terminates before the session reset runs
      group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
      assertNotNull(connection.context(), "The connection must still hold its context");
      assertTrue(connection.context().executor().isShutdown(), "The connection's event loop must be shut down");
      for (HttpRequest request : requests) {
         assertFalse(request.isCompleted(), "The requests must still be in progress before the session reset");
      }

      ((HttpRequestPool) HttpRequestPool.get(session)).onSessionReset(session);
      for (HttpRequest request : requests) {
         assertTrue(request.isCompleted(), "The session reset must complete all requests");
      }
      assertEquals(1, closes.get(), "The session reset must close the connection only for the request in flight on it");
   }

   private static Session newSession() {
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      return session;
   }

   // close() is overridden so the tests can count the close decision; the real teardown
   // would need a connected channel.
   private Http1xConnection newConnection(Runnable closeOverride) {
      return new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public void close() {
            closeOverride.run();
         }
      };
   }

   // A real channel registered on the connection's event loop: adding the handler before the
   // registration invokes handlerAdded (which sets the connection's context) on that event
   // loop; the channel does not need to connect.
   private void registerConnection(Http1xConnection connection) throws Exception {
      SocketChannel channel = EventLoopFactory.INSTANCE.socketChannel().getDeclaredConstructor().newInstance();
      channel.pipeline().addLast(connection);
      connectionLoop.register(channel).sync();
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
