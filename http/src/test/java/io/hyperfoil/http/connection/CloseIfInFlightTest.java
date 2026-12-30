package io.hyperfoil.http.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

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
import io.hyperfoil.http.api.HttpConnectionPool;
import io.hyperfoil.http.api.HttpMethod;
import io.hyperfoil.http.api.HttpRequest;
import io.hyperfoil.http.config.Http;
import io.hyperfoil.http.config.HttpBuilder;
import io.hyperfoil.http.config.Protocol;
import io.hyperfoil.http.steps.HttpResponseHandlersImpl;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2Connection;
import io.netty.handler.codec.http2.DefaultHttp2ConnectionDecoder;
import io.netty.handler.codec.http2.DefaultHttp2ConnectionEncoder;
import io.netty.handler.codec.http2.DefaultHttp2FrameReader;
import io.netty.handler.codec.http2.DefaultHttp2FrameWriter;
import io.netty.handler.codec.http2.Http2ConnectionDecoder;
import io.netty.handler.codec.http2.Http2ConnectionEncoder;
import io.netty.util.collection.IntObjectMap;

/**
 * Tests the session-reset close decision of {@code HttpConnection#closeIfInFlight}: close only
 * while the given request is still in flight on the connection, make the decision on the
 * connection's event loop, and skip the decision when that event loop cannot run it anymore.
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
      AtomicInteger closes = new AtomicInteger();
      AtomicReference<Thread> closedOn = new AtomicReference<>();
      Http1xConnection connection = newHttp1xConnection(c -> {
         closedOn.set(Thread.currentThread());
         closes.incrementAndGet();
      });
      Session session = newSession();
      HttpRequest request = HttpRequestPool.get(session).acquire();
      HttpRequest otherRequest = HttpRequestPool.get(session).acquire();

      // the request is not in flight: the connection must stay open
      connection.closeIfInFlight(request);
      awaitDecisions();
      assertEquals(0, closes.get(), "Must not close while the request is not in flight");

      // the request is in flight: the connection must be closed on its event loop
      runOnConnectionLoop(() -> connection.addInflight(request));
      connection.closeIfInFlight(request);
      awaitDecisions();
      assertEquals(1, closes.get(), "Must close while the request is in flight");
      assertTrue(connectionLoop.inEventLoop(closedOn.get()), "close() must run on the connection's event loop");

      // the request completed and was removed: no further close
      runOnConnectionLoop(() -> connection.removeInflight());
      connection.closeIfInFlight(request);
      awaitDecisions();
      assertEquals(1, closes.get(), "Must not close again once the request is not in flight");

      // a different request reuses the connection: closing must check that this request is
      // in flight, not that the connection is busy
      runOnConnectionLoop(() -> connection.addInflight(otherRequest));
      connection.closeIfInFlight(request);
      awaitDecisions();
      assertEquals(1, closes.get(), "Must not close when only a different request is in flight");
   }

   /**
    * A close() called from another thread must run on the connection's event loop: the
    * in-flight queue and the pool are confined to that loop. The request must be released
    * there before the channel is closed.
    */
   @Test
   public void testCloseFromOtherThreadRunsOnConnectionEventLoop() throws Exception {
      Http1xConnection connection = newHttp1xConnection();
      Session session = newSession();
      HttpRequest request = HttpRequestPool.get(session).acquire();
      runOnConnectionLoop(() -> connection.addInflight(request));

      CountDownLatch released = new CountDownLatch(1);
      CountDownLatch closed = new CountDownLatch(1);
      AtomicReference<Thread> releaseThread = new AtomicReference<>();
      AtomicReference<Boolean> becameAvailable = new AtomicReference<>();
      AtomicReference<Boolean> afterRequest = new AtomicReference<>();
      HttpConnectionPool pool = mock(HttpConnectionPool.class);
      doAnswer(invocation -> {
         releaseThread.set(Thread.currentThread());
         becameAvailable.set(invocation.getArgument(1));
         afterRequest.set(invocation.getArgument(2));
         released.countDown();
         return null;
      }).when(pool).release(any(), anyBoolean(), anyBoolean());
      connection.attach(pool);
      connection.context().channel().closeFuture().addListener(future -> closed.countDown());

      // The test thread is not the connection's event loop.
      connection.close();

      assertTrue(released.await(5, TimeUnit.SECONDS), "The close must release the in-flight request");
      assertTrue(connectionLoop.inEventLoop(releaseThread.get()),
            "The in-flight request must be released on the connection's event loop");
      assertFalse(becameAvailable.get(), "A closing connection must not become available");
      assertTrue(afterRequest.get(), "The release must be recorded as after the request");
      assertTrue(closed.await(5, TimeUnit.SECONDS), "The channel must be closed");
   }

   /**
    * When the connection's event loop is already terminated (benchmark teardown racing the
    * close), the close must be dropped on that loop instead of letting the rejection escape.
    */
   @Test
   public void testCloseFromOtherThreadAfterConnectionLoopShutdownIsDropped() throws Exception {
      Http1xConnection connection = newHttp1xConnection();
      group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
      assertTrue(group.isShutdown(), "The connection's event loop must be shut down");

      connection.close();

      assertTrue(connection.isOpen(), "The close must be dropped with its event loop");
   }

   /**
    * The close decision must run on the connection's event loop, behind completion cleanup
    * already queued there. A synchronous check from the session's thread would race with that
    * cleanup and close a connection that has just served the request and returned to the pool.
    */
   @Test
   public void testDecisionRunsBehindCompletionCleanup() throws Exception {
      AtomicInteger closes = new AtomicInteger();
      Http1xConnection connection = newHttp1xConnection(c -> closes.incrementAndGet());
      Session session = newSession();
      HttpRequest request = HttpRequestPool.get(session).acquire();
      runOnConnectionLoop(() -> connection.addInflight(request));

      // pause the connection's event loop so the queued cleanup cannot run yet
      CountDownLatch loopPaused = new CountDownLatch(1);
      CountDownLatch resumeLoop = new CountDownLatch(1);
      connectionLoop.execute(() -> {
         loopPaused.countDown();
         try {
            // bounded so the event loop recovers even if the test fails before releasing it
            resumeLoop.await(5, TimeUnit.SECONDS);
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
         }
      });
      assertTrue(loopPaused.await(5, TimeUnit.SECONDS), "Event loop did not pause in time");
      try {
         // the completion cleanup that removes the request from the in-flight queue...
         connectionLoop.execute(() -> connection.removeInflight());
         // ...and the close decision made from another thread while the request is still in the
         // queue: the decision must not see the request because the cleanup runs first
         connection.closeIfInFlight(request);
      } finally {
         resumeLoop.countDown();
      }
      awaitDecisions();
      assertEquals(0, closes.get(), "The close decision must observe the completion cleanup queued before it");
   }

   @Test
   public void testHttp2ClosesOnlyWhileRequestInFlight() throws Exception {
      AtomicInteger closes = new AtomicInteger();
      AtomicReference<Thread> closedOn = new AtomicReference<>();
      Http2Connection connection = newHttp2Connection(c -> {
         closedOn.set(Thread.currentThread());
         closes.incrementAndGet();
      });
      Session session = newSession();
      HttpRequest request = HttpRequestPool.get(session).acquire();
      HttpRequest otherRequest = HttpRequestPool.get(session).acquire();
      IntObjectMap<HttpRequest> streams = streams(connection);

      // the request is not in flight: the connection must stay open
      connection.closeIfInFlight(request);
      awaitDecisions();
      assertEquals(0, closes.get(), "Must not close while the request is not in flight");

      // the request is in flight: the connection must be closed on its event loop
      runOnConnectionLoop(() -> streams.put(1, request));
      connection.closeIfInFlight(request);
      awaitDecisions();
      assertEquals(1, closes.get(), "Must close while the request is in flight");
      assertTrue(connectionLoop.inEventLoop(closedOn.get()), "close() must run on the connection's event loop");

      // the request completed and was removed: no further close
      runOnConnectionLoop(() -> streams.remove(1));
      connection.closeIfInFlight(request);
      awaitDecisions();
      assertEquals(1, closes.get(), "Must not close again once the request is not in flight");

      // a different request reuses the connection: closing must check that this request is
      // in flight, not that the connection is busy
      runOnConnectionLoop(() -> streams.put(3, otherRequest));
      connection.closeIfInFlight(request);
      awaitDecisions();
      assertEquals(1, closes.get(), "Must not close when only a different request is in flight");
   }

   /**
    * A session reset with two streams in flight on one HTTP/2 connection must close the
    * connection once: after the first close takes the connection out of OPEN, the second
    * decision must skip instead of closing again.
    */
   @Test
   public void testHttp2TwoInFlightStreamsCloseOnlyOnce() throws Exception {
      AtomicInteger closes = new AtomicInteger();
      // The override takes the status out of OPEN like the real close() does, but it does not
      // drain the streams: the second decision is then skipped only by the status check.
      // super.close() is not usable here: cancelRequests would release through a pool that
      // this bare connection does not have.
      Http2Connection connection = newHttp2Connection(c -> {
         c.setClosed();
         closes.incrementAndGet();
      });
      Session session = newSession();
      HttpRequest request = HttpRequestPool.get(session).acquire();
      HttpRequest otherRequest = HttpRequestPool.get(session).acquire();
      IntObjectMap<HttpRequest> streams = streams(connection);
      runOnConnectionLoop(() -> streams.put(1, request));
      runOnConnectionLoop(() -> streams.put(3, otherRequest));

      // the session reset decides once per outstanding request
      connection.closeIfInFlight(request);
      connection.closeIfInFlight(otherRequest);
      awaitDecisions();
      assertEquals(1, closes.get(), "The second decision must not close: the connection is no longer open");
   }

   /**
    * When the connection's event loop is already terminated (benchmark teardown racing the
    * session reset), the rejection must not escape Http2Connection's close decision. The
    * helper's drop contract is covered by EventLoopsTest; this covers the Http2Connection
    * dispatch line itself.
    */
   @Test
   public void testHttp2SkipsDecisionWhenConnectionLoopShutDown() throws Exception {
      AtomicInteger closes = new AtomicInteger();
      Http2Connection connection = newHttp2Connection(c -> closes.incrementAndGet());
      Session session = newSession();
      HttpRequest request = HttpRequestPool.get(session).acquire();
      IntObjectMap<HttpRequest> streams = streams(connection);
      runOnConnectionLoop(() -> streams.put(1, request));

      // the connection's event loop terminates; the in-flight request cannot be closed anymore
      // and the rejection must not escape the close decision
      group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
      assertTrue(group.isShutdown(), "The connection's event loop must be shut down");
      connection.closeIfInFlight(request);
      assertEquals(0, closes.get(), "Must skip the close decision when the connection's event loop is shut down");
   }

   /**
    * When the connection's event loop is already shut down (benchmark teardown racing the session
    * reset), {@code HttpConnection#closeIfInFlight} must skip the close decision instead of letting
    * the {@link java.util.concurrent.RejectedExecutionException} thrown by the terminated executor
    * abort the session-reset cancellation - which would leave the remaining requests uncompleted and
    * skip the request-pool reset.
    */
   @Test
   public void testSessionResetWithConnectionLoopShutDown() throws Exception {
      Http1xConnection connection = newHttp1xConnection();
      Session session = newSession();

      // two requests outstanding on the connection when the session is reset: the cancellation
      // must not be aborted by the first one (the rejection happens before the in-flight check)
      HttpRequest[] requests = new HttpRequest[2];
      for (int i = 0; i < requests.length; ++i) {
         requests[i] = HttpRequestPool.get(session).acquire();
         requests[i].method = HttpMethod.GET;
         requests[i].path = "/";
         requests[i].start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
         requests[i].handlers = HttpResponseHandlersImpl.Builder.forTesting().build();
         requests[i].attach(connection);
      }

      // the connection's event loop terminates before the session reset runs
      group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
      assertTrue(group.isShutdown(), "The connection's event loop must be shut down");
      assertNotNull(connection.context(), "The connection must still hold its context");
      assertTrue(connection.context().executor().isShutdown(), "The connection's event loop must be shut down");
      for (HttpRequest request : requests) {
         assertFalse(request.isCompleted(), "The requests must still be in progress before the session reset");
      }

      ((HttpRequestPool) HttpRequestPool.get(session)).onSessionReset(session);
      for (HttpRequest request : requests) {
         assertTrue(request.isCompleted(), "The session reset must complete all requests");
      }
   }

   private static Session newSession() {
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      return session;
   }

   // A real channel registered on the connection's event loop: adding the handler before the
   // registration invokes handlerAdded (which sets the connection's context and executor) on
   // that event loop; the channel does not need to connect.
   private Http1xConnection newHttp1xConnection() throws Exception {
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      });
      registerConnection(connection);
      return connection;
   }

   // close() is overridden so the tests can count the close decision; the actual teardown
   // needs a live connection.
   private Http1xConnection newHttp1xConnection(Consumer<Http1xConnection> closeOverride) throws Exception {
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public void close() {
            closeOverride.accept(this);
         }
      };
      registerConnection(connection);
      return connection;
   }

   private void registerConnection(Http1xConnection connection) throws Exception {
      SocketChannel channel = EventLoopFactory.INSTANCE.socketChannel().getDeclaredConstructor().newInstance();
      channel.pipeline().addLast(connection);
      connectionLoop.register(channel).sync();
   }

   // The close decision needs only the connection's Netty context and its stream table, so the
   // HTTP/2 codec is assembled standalone; the channel does not need to connect.
   private Http2Connection newHttp2Connection(Consumer<Http2Connection> closeOverride) throws Exception {
      io.netty.handler.codec.http2.Http2Connection nettyConnection = new DefaultHttp2Connection(false);
      Http2ConnectionEncoder encoder = new DefaultHttp2ConnectionEncoder(nettyConnection, new DefaultHttp2FrameWriter());
      Http2ConnectionDecoder decoder = new DefaultHttp2ConnectionDecoder(nettyConnection, encoder,
            new DefaultHttp2FrameReader());
      ChannelHandler contextBearer = new ChannelInboundHandlerAdapter();
      SocketChannel channel = EventLoopFactory.INSTANCE.socketChannel().getDeclaredConstructor().newInstance();
      channel.pipeline().addLast(contextBearer);
      connectionLoop.register(channel).sync();
      ChannelHandlerContext context = channel.pipeline().context(contextBearer);
      return new Http2Connection(context, nettyConnection, encoder, decoder, clientPool) {
         @Override
         public void close() {
            closeOverride.accept(this);
         }
      };
   }

   // let any pending task on the connection's event loop run before asserting
   private void awaitDecisions() throws InterruptedException {
      connectionLoop.submit(() -> {
      }).sync();
   }

   // the in-flight queue and the stream table belong to the connection's event loop: mutate them there
   private void runOnConnectionLoop(Runnable task) throws Exception {
      connectionLoop.submit(task).sync();
   }

   @SuppressWarnings("unchecked")
   private static IntObjectMap<HttpRequest> streams(Http2Connection connection) throws Exception {
      // the stream table is normally filled when a request is written, which needs a live
      // connection; the decision under test reads the table alone
      Field field = Http2Connection.class.getDeclaredField("streams");
      field.setAccessible(true);
      return (IntObjectMap<HttpRequest>) field.get(connection);
   }
}
