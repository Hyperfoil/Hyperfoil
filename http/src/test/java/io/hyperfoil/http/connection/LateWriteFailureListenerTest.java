package io.hyperfoil.http.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.connection.ConnectionStatsConsumer;
import io.hyperfoil.api.session.SequenceInstance;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.core.impl.EventLoopFactory;
import io.hyperfoil.core.session.SessionFactory;
import io.hyperfoil.http.HttpRequestPool;
import io.hyperfoil.http.HttpRunData;
import io.hyperfoil.http.api.ConnectionConsumer;
import io.hyperfoil.http.api.HttpClientPool;
import io.hyperfoil.http.api.HttpConnection;
import io.hyperfoil.http.api.HttpConnectionPool;
import io.hyperfoil.http.api.HttpMethod;
import io.hyperfoil.http.api.HttpRequest;
import io.hyperfoil.http.config.Http;
import io.hyperfoil.http.config.HttpBuilder;
import io.hyperfoil.http.config.Protocol;
import io.hyperfoil.http.steps.HttpResponseHandlersImpl;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import io.vertx.core.AsyncResult;
import io.vertx.core.Handler;

/**
 * Tests the guard in {@code Request#operationComplete}: a write failure must close a connection
 * only while the request is still in flight on it.
 * <p>
 * Requests are pooled and reused. A write can fail after the request was completed and reused on
 * another connection. The late failure must not close that other connection.
 */
public class LateWriteFailureListenerTest {
   private EventLoopGroup group;
   private HttpClientPoolImpl clientPool;
   private final List<EmbeddedChannel> channels = new ArrayList<>();

   @AfterEach
   public void shutdown() {
      for (EmbeddedChannel channel : channels) {
         if (channel.isOpen()) {
            channel.finishAndReleaseAll();
         }
      }
      channels.clear();
      if (group != null) {
         group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
      }
   }

   @Test
   public void testLateWriteFailureDoesNotCloseRecycledRequestConnection() throws Exception {
      // The write on connection A fails, but the failure is delivered later: the request already
      // completed, went back to the pool and was reused on connection B.
      init();
      Session session = createSession();
      CountingConnection connectionA = createConnection();
      CountingConnection connectionB = createConnection();
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.attach(connectionA);
      Promise<Void> failedWrite = send(request);

      // The request completes (timeout, session reset, ...) and is returned to the pool.
      request.setCompleted();
      request.release();

      // The same object is acquired for the next cycle and attached to connection B.
      HttpRequest recycled = HttpRequestPool.get(session).acquire();
      assertSame(request, recycled, "The pool must return the recycled request object");
      recycled.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      recycled.attach(connectionB);
      Promise<Void> secondWrite = send(recycled);

      // The delayed failure of the first write is delivered only now.
      failedWrite.setFailure(new ClosedChannelException());

      assertEquals(0, connectionB.closes.get(),
            "Must not close the connection the recycled request is attached to");
      assertEquals(0, connectionA.closes.get(),
            "Must not close connection A either: its request is not in flight anymore");

      // The ignored failure must not break the failure handling of the new write.
      secondWrite.setFailure(new ClosedChannelException());
      assertEquals(1, connectionB.closes.get(),
            "A failure of the new write must still close connection B");
      assertEquals(0, connectionA.closes.get(), "Must still not close connection A");
   }

   @Test
   public void testLateWriteFailureAfterReattachBeforeSendDoesNotClose() throws Exception {
      // The request was reused on connection B, but was not sent yet (no promise recorded).
      // A late failure of the old write must not close connection B.
      init();
      Session session = createSession();
      CountingConnection connectionA = createConnection();
      CountingConnection connectionB = createConnection();
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.attach(connectionA);
      Promise<Void> failedWrite = send(request);

      request.setCompleted();
      request.release();

      HttpRequest recycled = HttpRequestPool.get(session).acquire();
      assertSame(request, recycled, "The pool must return the recycled request object");
      recycled.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      // attached to connection B, but not sent yet
      recycled.attach(connectionB);

      failedWrite.setFailure(new ClosedChannelException());

      assertEquals(0, connectionB.closes.get(),
            "Must not close the connection the request is attached to now");
      assertEquals(0, connectionA.closes.get(),
            "Must not close connection A either: its request is not in flight anymore");
   }

   @Test
   public void testWriteFailureClosesOwningConnectionWhileInFlight() throws Exception {
      init();
      Session session = createSession();
      CountingConnection connectionA = createConnection();
      CountingConnection connectionB = createConnection();
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.attach(connectionA);
      Promise<Void> write = send(request);

      // The write fails while this request is still in flight on connection A.
      write.setFailure(new ClosedChannelException());

      assertEquals(1, connectionA.closes.get(),
            "Must close the connection that owned the failed write while the request is in flight");
      assertEquals(0, connectionB.closes.get(), "Must not touch the other connection");
   }

   @Test
   public void testWriteFailureAfterCompletionDoesNotClose() throws Exception {
      init();
      Session session = createSession();
      CountingConnection connectionA = createConnection();
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.attach(connectionA);
      Promise<Void> write = send(request);

      // The request completes before the write failure is delivered. It is not in flight
      // anymore, so nothing must be closed.
      request.setCompleted();
      write.setFailure(new ClosedChannelException());

      assertEquals(0, connectionA.closes.get(),
            "Must not close a connection once the request is not in flight anymore");
   }

   @Test
   public void testSuccessfulWriteDoesNotCloseConnection() throws Exception {
      init();
      Session session = createSession();
      CountingConnection connectionA = createConnection();
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.attach(connectionA);
      Promise<Void> write = send(request);

      write.setSuccess(null);

      assertEquals(0, connectionA.closes.get(), "A successful write must not close the connection");
   }

   @Test
   public void testHttp1xRequestWriteFailureClosesOwningConnectionWhileInFlight() throws Exception {
      // Uses the real Http1xConnection#request write path, not the manual send helper below.
      init();
      Session session = createSession();
      AtomicReference<ChannelPromise> capturedWrite = new AtomicReference<>();
      CountingConnection connectionA = mountOnChannel(capturedWrite);
      HttpRequest request = prepareRequest(session, connectionA);

      sendViaChannel(connectionA, request);
      ChannelPromise write = capturedWrite.get();
      assertNotNull(write, "The write promise must be captured by the outbound interceptor");

      // The write fails while this request is still in flight on connection A.
      write.setFailure(new ClosedChannelException());

      assertEquals(1, connectionA.closes.get(),
            "Must close the connection that owned the failed write while the request is in flight");

      // complete the request so closing the channel in cleanup does not run the cancel handlers
      request.setCompleted();
      request.release();
   }

   @Test
   public void testHttp1xRequestLateWriteFailureDoesNotCloseRecycledConnection() throws Exception {
      init();
      Session session = createSession();
      AtomicReference<ChannelPromise> capturedWriteA = new AtomicReference<>();
      AtomicReference<ChannelPromise> capturedWriteB = new AtomicReference<>();
      CountingConnection connectionA = mountOnChannel(capturedWriteA);
      CountingConnection connectionB = mountOnChannel(capturedWriteB);
      HttpRequest request = prepareRequest(session, connectionA);
      sendViaChannel(connectionA, request);
      ChannelPromise failedWrite = capturedWriteA.get();
      assertNotNull(failedWrite, "The write promise must be captured by the outbound interceptor");

      request.setCompleted();
      request.release();

      HttpRequest recycled = prepareRequest(session, connectionB);
      assertSame(request, recycled, "The pool must return the recycled request object");
      sendViaChannel(connectionB, recycled);
      ChannelPromise secondWrite = capturedWriteB.get();
      assertNotNull(secondWrite, "The write promise must be captured by the outbound interceptor");

      failedWrite.setFailure(new ClosedChannelException());
      assertEquals(0, connectionB.closes.get(),
            "Must not close the connection the recycled request is attached to");
      assertEquals(0, connectionA.closes.get(),
            "Must not close connection A either: its request is not in flight anymore");

      secondWrite.setFailure(new ClosedChannelException());
      assertEquals(1, connectionB.closes.get(),
            "A failure of the new write must still close connection B");
      assertEquals(0, connectionA.closes.get(), "Must still not close connection A");

      // complete the request so closing the channel in cleanup does not run the cancel handlers
      recycled.setCompleted();
      recycled.release();
   }

   private void init() throws Exception {
      group = EventLoopFactory.INSTANCE.create(1);
      EventLoop connectionLoop = group.next();
      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop }, Benchmark.forTesting(), 0);
   }

   private static Session createSession() {
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      return session;
   }

   /**
    * Does the same as {@code Http1xConnection#request}: records the promise with markSent() and
    * adds the request as a listener. The promise is not completed yet, so the failure comes later.
    */
   private static Promise<Void> send(HttpRequest request) {
      Promise<Void> writePromise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
      request.markSent(writePromise);
      writePromise.addListener(request);
      return writePromise;
   }

   /**
    * Puts a {@link CountingConnection} on an {@link EmbeddedChannel}, so the connection has a
    * working pipeline. An outbound interceptor in front of the connection swallows the write,
    * releases the buffer and captures the write promise without completing it.
    */
   private CountingConnection mountOnChannel(AtomicReference<ChannelPromise> capturedWrite) {
      ChannelOutboundHandlerAdapter interceptor = new ChannelOutboundHandlerAdapter() {
         @Override
         public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            ReferenceCountUtil.release(msg);
            if (!promise.isVoid()) {
               capturedWrite.set(promise);
            }
         }
      };
      CountingConnection connection = new CountingConnection(clientPool);
      channels.add(new EmbeddedChannel(interceptor, connection));
      connection.attach(new NoopPool());
      return connection;
   }

   private static HttpRequest prepareRequest(Session session, HttpConnection connection) {
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting().build();
      request.attach(connection);
      return request;
   }

   /**
    * Sends the request through the real {@code Http1xConnection#request} write path (not the manual
    * {@link #send} helper), capturing the write promise in the channel's interceptor.
    */
   private static void sendViaChannel(CountingConnection connection, HttpRequest request) {
      connection.onAcquire();
      connection.request(request, null, false, null);
   }

   private CountingConnection createConnection() {
      return new CountingConnection(clientPool);
   }

   private static class CountingConnection extends Http1xConnection {
      final AtomicInteger closes = new AtomicInteger();

      CountingConnection(HttpClientPoolImpl clientPool) {
         super(clientPool, (c, t) -> {
         });
      }

      @Override
      public void close() {
         closes.incrementAndGet();
      }
   }

   /**
    * Minimal pool for the write-path tests: it implements only what
    * {@code Http1xConnection#request} and the channel close use. Everything else throws.
    */
   private static class NoopPool implements HttpConnectionPool {
      @Override
      public HttpClientPool clientPool() {
         throw new UnsupportedOperationException();
      }

      @Override
      public void acquire(boolean exclusiveConnection, ConnectionConsumer consumer) {
         throw new UnsupportedOperationException();
      }

      @Override
      public void afterRequestSent(HttpConnection connection) {
      }

      @Override
      public int waitingSessions() {
         return 0;
      }

      @Override
      public EventLoop executor() {
         return null;
      }

      @Override
      public void pulse() {
      }

      @Override
      public Collection<? extends HttpConnection> connections() {
         throw new UnsupportedOperationException();
      }

      @Override
      public void release(HttpConnection connection, boolean becameAvailable, boolean afterRequest) {
      }

      @Override
      public void onSessionReset() {
      }

      @Override
      public void incrementInFlight() {
      }

      @Override
      public void decrementInFlight() {
      }

      @Override
      public void visitConnectionStats(ConnectionStatsConsumer consumer) {
         throw new UnsupportedOperationException();
      }

      @Override
      public void start(Handler<AsyncResult<Void>> handler) {
         throw new UnsupportedOperationException();
      }

      @Override
      public void shutdown() {
         throw new UnsupportedOperationException();
      }
   }
}
