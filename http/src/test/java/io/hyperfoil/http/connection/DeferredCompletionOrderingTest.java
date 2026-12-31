package io.hyperfoil.http.connection;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.connection.Request;
import io.hyperfoil.api.session.SequenceInstance;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.session.SessionStopException;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.core.impl.EventLoopFactory;
import io.hyperfoil.core.session.SessionFactory;
import io.hyperfoil.http.BaseMockConnection;
import io.hyperfoil.http.HttpRequestPool;
import io.hyperfoil.http.HttpRunData;
import io.hyperfoil.http.TestHttpResponseHandlers;
import io.hyperfoil.http.api.HttpConnection;
import io.hyperfoil.http.api.HttpConnectionPool;
import io.hyperfoil.http.api.HttpMethod;
import io.hyperfoil.http.api.HttpRequest;
import io.hyperfoil.http.api.HttpResponseHandlers;
import io.hyperfoil.http.config.Http;
import io.hyperfoil.http.config.HttpBuilder;
import io.hyperfoil.http.config.Protocol;
import io.hyperfoil.http.steps.HttpResponseHandlersImpl;
import io.netty.buffer.Unpooled;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;

/**
 * Tests that END dispatch runs after the request leaves the connection's in-flight state.
 * The completion task releases the request, so it must not run while the connection still
 * tracks it. This also applies when the request was completed before the response finished.
 */
public class DeferredCompletionOrderingTest {
   private EventLoopGroup sessionGroup;
   private EventLoopGroup connectionGroup;

   @AfterEach
   public void shutdown() {
      if (sessionGroup != null) {
         sessionGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
      }
      if (connectionGroup != null) {
         connectionGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
      }
   }

   @Test
   public void testClosingConnectionIsNotReleasedAsAvailable() throws Exception {
      // A completion handler can close the connection. The close future may complete later,
      // so the connection is CLOSING (not CLOSED) when the completion callback returns it to
      // the pool. It must not be reported as available while it is closing.
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop connectionLoop = connectionGroup.next();
      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      });
      AtomicBoolean becameAvailable = new AtomicBoolean();
      HttpConnectionPool pool = mock(HttpConnectionPool.class);
      doAnswer(invocation -> {
         becameAvailable.set(invocation.getArgument(1));
         return null;
      }).when(pool).release(any(), anyBoolean(), anyBoolean());
      connection.attach(pool);
      Field status = Http1xConnection.class.getDeclaredField("status");
      status.setAccessible(true);
      status.set(connection, HttpConnection.Status.CLOSING);

      connection.releasePoolAndPulse();

      Assertions.assertFalse(becameAvailable.get(),
            "A connection closed by a completion handler must not return to the available pool");
   }

   @Test
   public void testEndQueuedAfterConnectionBookkeeping() throws Exception {
      sessionGroup = EventLoopFactory.INSTANCE.create(1);
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop sessionExecutor = sessionGroup.next();
      EventLoop connectionLoop = connectionGroup.next();

      Session session = SessionFactory.forTesting(sessionExecutor);
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      CountDownLatch endDelivered = new CountDownLatch(1);
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .onCompletion(s -> endDelivered.countDown()).build();

      // The connection bookkeeping blocks until released: while it is held back, the END task must
      // not even be queued to the (idle) session executor. The in-flight removal is fully decided
      // by this override; the pool release is a no-op as the connection has no pool attached.
      CountDownLatch bookkeepingEntered = new CountDownLatch(1);
      CountDownLatch releaseBookkeeping = new CountDownLatch(1);
      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public boolean removeRequest(int streamId, HttpRequest req) {
            bookkeepingEntered.countDown();
            try {
               releaseBookkeeping.await();
            } catch (InterruptedException e) {
               Thread.currentThread().interrupt();
            }
            return true;
         }

         @Override
         void releasePoolAndPulse() {
            // no pool attached in this test
         }
      };
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      connection.addInflight(request);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      // the completion is processed on the connection's event loop; the session runs elsewhere
      connectionLoop.execute(() -> handler.onCompletion(request));
      try {
         Assertions.assertTrue(bookkeepingEntered.await(5, TimeUnit.SECONDS),
               "The connection bookkeeping did not run");
         // While the bookkeeping is held back the END task is not queued yet. The probe runs on
         // the session executor after any task that was queued prematurely.
         CountDownLatch probed = new CountDownLatch(1);
         sessionExecutor.execute(probed::countDown);
         Assertions.assertTrue(probed.await(5, TimeUnit.SECONDS), "The probe did not run");
         Assertions.assertEquals(1, endDelivered.getCount(),
               "The END task must not run before the connection bookkeeping completes");
      } finally {
         // Release the blocked bookkeeping even when an assertion fails: otherwise the connection's
         // event loop stays stuck in removeRequest and the @AfterEach shutdown never completes.
         releaseBookkeeping.countDown();
      }
      Assertions.assertTrue(endDelivered.await(5, TimeUnit.SECONDS), "The END task was not delivered");
      // setCompleted() (and the request release and session continuation) run after the completion
      // handlers inside handleEnd: wait for the whole END task to finish before asserting
      CountDownLatch endTaskDone = new CountDownLatch(1);
      sessionExecutor.execute(endTaskDone::countDown);
      Assertions.assertTrue(endTaskDone.await(5, TimeUnit.SECONDS), "The END task did not finish");
      Assertions.assertTrue(request.isCompleted(), "The deferred END must complete the request");
   }

   @Test
   public void testEndDispatchedWhenBookkeepingThrows() throws Exception {
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop connectionLoop = connectionGroup.next();
      // Inline session executor: the completion and the release run inside onCompletion, so
      // the pool failure propagates to the caller.
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      AtomicBoolean endDelivered = new AtomicBoolean();
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .onCompletion(s -> endDelivered.set(true)).build();

      // The pool release throws, e.g. because user code run by pool.pulse() (handing this
      // connection to a waiting request) threw: the completion handlers run before the release,
      // so the request still completes, and the failure propagates out of onCompletion.
      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public boolean removeRequest(int streamId, HttpRequest req) {
            return true;
         }

         @Override
         void releasePoolAndPulse() {
            throw new RuntimeException("pool pulse failed");
         }
      };
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      connection.addInflight(request);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      RuntimeException failure = Assertions.assertThrows(RuntimeException.class,
            () -> handler.onCompletion(request));
      Assertions.assertEquals("pool pulse failed", failure.getMessage());
      Assertions.assertTrue(endDelivered.get(),
            "The completion handlers must run even when the pool release throws");
      Assertions.assertTrue(request.isCompleted(),
            "The request must complete even when the pool release throws");
   }

   @Test
   public void testAlreadyCompletedReleaseQueuedAfterConnectionBookkeeping() throws Exception {
      sessionGroup = EventLoopFactory.INSTANCE.create(1);
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop sessionExecutor = sessionGroup.next();
      EventLoop connectionLoop = connectionGroup.next();

      Session session = SessionFactory.forTesting(sessionExecutor);
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting().build();
      // The defensive state: the request was completed (e.g. timed out or cancelled on the session
      // executor) before the connection finished parsing the buffered response data, while it is
      // still registered as in flight on the connection.
      request.setCompleted();

      // The connection bookkeeping blocks until released: while it is held back, the END task must
      // not be queued to the (idle) session executor - it returns the request to the session's
      // pool, where the session executor can re-acquire and re-arm it for a new cycle while this
      // connection still has it registered as in flight. The in-flight removal is fully decided by
      // this override; the pool release is a no-op as the connection has no pool attached.
      CountDownLatch bookkeepingEntered = new CountDownLatch(1);
      CountDownLatch releaseBookkeeping = new CountDownLatch(1);
      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public boolean removeRequest(int streamId, HttpRequest req) {
            bookkeepingEntered.countDown();
            try {
               releaseBookkeeping.await();
            } catch (InterruptedException e) {
               Thread.currentThread().interrupt();
            }
            return true;
         }

         @Override
         void releasePoolAndPulse() {
            // no pool attached in this test
         }
      };
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      connection.addInflight(request);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      // the completion is processed on the connection's event loop; the session runs elsewhere
      CountDownLatch onCompletionDone = new CountDownLatch(1);
      AtomicReference<Throwable> onCompletionFailure = new AtomicReference<>();
      connectionLoop.execute(() -> {
         try {
            handler.onCompletion(request);
         } catch (Throwable t) {
            // failures inside executor tasks are only logged there; propagate to the test thread
            onCompletionFailure.set(t);
         } finally {
            // countdown even when onCompletion throws, so the test fails on the captured
            // exception instead of timing out on this latch
            onCompletionDone.countDown();
         }
      });
      try {
         Assertions.assertTrue(bookkeepingEntered.await(5, TimeUnit.SECONDS),
               "The connection bookkeeping did not run");
         // While the bookkeeping is held back the request must not be released: the probe runs
         // on the session executor after any prematurely queued END task would have run there.
         CountDownLatch probed = new CountDownLatch(1);
         AtomicBoolean requestReleased = new AtomicBoolean();
         sessionExecutor.execute(() -> {
            requestReleased.set(request.status() == Request.Status.IDLE);
            probed.countDown();
         });
         Assertions.assertTrue(probed.await(5, TimeUnit.SECONDS), "The probe did not run");
         Assertions.assertFalse(requestReleased.get(),
               "The request must not be released on the session executor before the connection bookkeeping completes");
      } finally {
         // Release the blocked bookkeeping even when an assertion fails: otherwise the connection's
         // event loop stays stuck in removeRequest and the @AfterEach shutdown never completes.
         releaseBookkeeping.countDown();
      }
      // Wait for onCompletion to return on the connection's event loop: only then is the
      // END event queued to the session executor, so the verification task below can never
      // run ahead of it (the two executors are independent).
      Assertions.assertTrue(onCompletionDone.await(5, TimeUnit.SECONDS), "onCompletion did not finish");
      Assertions.assertNull(onCompletionFailure.get(), "onCompletion threw an exception");
      // after the bookkeeping, the END task runs on the session executor, returning the
      // completed request to the session's pool
      CountDownLatch releaseTaskDone = new CountDownLatch(1);
      AtomicBoolean poolFull = new AtomicBoolean();
      sessionExecutor.execute(() -> {
         poolFull.set(HttpRequestPool.get(session).isFull());
         releaseTaskDone.countDown();
      });
      Assertions.assertTrue(releaseTaskDone.await(5, TimeUnit.SECONDS), "The END task did not run");
      Assertions.assertTrue(poolFull.get(), "The request must be returned to the session's request pool");
   }

   @Test
   public void testEndRunsAfterConnectionBookkeepingInline() throws Exception {
      // The request leaves the connection's in-flight state before the completion handlers run.
      // The connection returns to the pool after them: a handler can close it (e.g. the
      // closeConnection processor), and it must not be handed to another session before that.
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop connectionLoop = connectionGroup.next();
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      List<String> order = new ArrayList<>();
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .onCompletion(s -> order.add("end")).build();

      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public boolean removeRequest(int streamId, HttpRequest req) {
            order.add("remove");
            return true;
         }

         @Override
         void releasePoolAndPulse() {
            // no pool attached in this test
            order.add("release");
         }
      };
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      connection.addInflight(request);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      handler.onCompletion(request);
      Assertions.assertEquals(List.of("remove", "end", "release"), order,
            "The connection must return to the pool after the completion handlers");
      Assertions.assertTrue(request.isCompleted(), "The inline completion must complete the request");
   }

   @Test
   public void testEndReleaseDeferredWhenCompletionThrowsSessionStop() throws Exception {
      // A completion handler stopping the session with a raw SessionStopException (without
      // session.stop(), whose reset would release the request through the in-flight
      // cancellation): handleEnd unwinds after its finally only marked the request completed,
      // and the deferred END task must still return it to the pool - nothing else would, as the
      // session-reset cancellation skips completed requests.
      sessionGroup = EventLoopFactory.INSTANCE.create(1);
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop sessionExecutor = sessionGroup.next();
      EventLoop connectionLoop = connectionGroup.next();

      Session session = SessionFactory.forTesting(sessionExecutor);
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .onCompletion(s -> {
               throw SessionStopException.INSTANCE;
            }).build();

      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public boolean removeRequest(int streamId, HttpRequest req) {
            return true;
         }

         @Override
         void releasePoolAndPulse() {
            // no pool attached in this test
         }
      };
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      connection.addInflight(request);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      // the completion bookkeeping runs here; the END task is queued to the session executor
      handler.onCompletion(request);
      // a probe queued behind the END task observes the request state after it finished
      CountDownLatch endTaskDone = new CountDownLatch(1);
      AtomicBoolean requestReleased = new AtomicBoolean();
      AtomicBoolean poolFull = new AtomicBoolean();
      sessionExecutor.execute(() -> {
         requestReleased.set(request.status() == Request.Status.IDLE);
         poolFull.set(HttpRequestPool.get(session).isFull());
         endTaskDone.countDown();
      });
      Assertions.assertTrue(endTaskDone.await(5, TimeUnit.SECONDS), "The END task did not run");
      Assertions.assertTrue(requestReleased.get(),
            "The END task must release the request when handleEnd unwinds with SessionStopException");
      Assertions.assertTrue(poolFull.get(), "The request must be returned to the session's pool");
   }

   @Test
   public void testEndReleaseInlineWhenCompletionThrowsSessionStop() throws Exception {
      // Inline mirror of testEndReleaseDeferredWhenCompletionThrowsSessionStop: the
      // session-executor (ImmediateEventExecutor) runs the dispatch inline, and the completion
      // must not tear the connection down from the raw SessionStopException (the bookkeeping
      // already returned it to the pool): end0 swallows the exception and still returns the
      // request to the pool - nothing else would, as the session-reset
      // cancellation skips completed requests.
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop connectionLoop = connectionGroup.next();
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .onCompletion(s -> {
               throw SessionStopException.INSTANCE;
            }).build();

      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public boolean removeRequest(int streamId, HttpRequest req) {
            return true;
         }

         @Override
         void releasePoolAndPulse() {
            // no pool attached in this test
         }
      };
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      connection.addInflight(request);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      Assertions.assertDoesNotThrow(() -> handler.onCompletion(request),
            "The raw SessionStopException must not escape the completion in either mode");
      Assertions.assertEquals(Request.Status.IDLE, request.status(),
            "The inline completion must release the request when handleEnd unwinds "
                  + "with a raw SessionStopException");
      Assertions.assertTrue(HttpRequestPool.get(session).isFull(),
            "The request must be returned to the session's pool");
   }

   @Test
   public void testEndReleaseExactlyOnceWhenCompletionStopsSession() throws Exception {
      // The common completion stop: session.stop() releases the still-COMPLETING request
      // through the reset's in-flight cancellation before handleEnd's finally marks it
      // completed. The END task's release (which covers the raw-SessionStopException case)
      // must be an idempotent no-op - releasing again would return the same request object
      // to the pool twice. The pool is drained and the acquired objects counted by identity
      // to prove exactly-once release.
      sessionGroup = EventLoopFactory.INSTANCE.create(1);
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop sessionExecutor = sessionGroup.next();
      EventLoop connectionLoop = connectionGroup.next();

      Session session = SessionFactory.forTesting(sessionExecutor);
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      AtomicBoolean resetReleased = new AtomicBoolean();
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .onCompletion(s -> {
               // The test session has not been started, so stop() would only throw without
               // resetting. Invoke the resource reset directly to exercise the stop path.
               s.reset();
               resetReleased.set(request.status() == Request.Status.IDLE);
               throw SessionStopException.INSTANCE;
            }).build();

      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public boolean removeRequest(int streamId, HttpRequest req) {
            return true;
         }

         @Override
         public void closeIfInFlight(HttpRequest req) {
            // the END bookkeeping removed the request from this connection before the
            // completion handlers ran
         }

         @Override
         void releasePoolAndPulse() {
            // no pool attached in this test
         }
      };
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      connection.addInflight(request);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      // the END task is queued to the session executor; the reset releases the request there
      handler.onCompletion(request);
      CountDownLatch endTaskDone = new CountDownLatch(1);
      AtomicBoolean requestIdle = new AtomicBoolean();
      AtomicInteger ownReleaseCount = new AtomicInteger();
      sessionExecutor.execute(() -> {
         requestIdle.set(request.status() == Request.Status.IDLE);
         int ownCount = 0;
         HttpRequest acquired;
         while ((acquired = HttpRequestPool.get(session).acquire()) != null) {
            if (acquired == request) {
               ownCount++;
            }
         }
         ownReleaseCount.set(ownCount);
         endTaskDone.countDown();
      });
      Assertions.assertTrue(endTaskDone.await(5, TimeUnit.SECONDS), "The END task did not run");
      Assertions.assertTrue(resetReleased.get(),
            "The reset must release the request before the completion unwinds");
      Assertions.assertTrue(requestIdle.get(), "The request must be released back to the pool");
      Assertions.assertEquals(1, ownReleaseCount.get(),
            "The request must be in the pool exactly once: the END task's release "
                  + "must not duplicate the reset's release");
   }

   @Test
   public void testEndReleaseExactlyOnceWhenCompletionStopsSessionInline() throws Exception {
      // Inline mirror of testEndReleaseExactlyOnceWhenCompletionStopsSession: the session stop
      // releases the still-COMPLETING request through the reset, and the exception must not
      // escape the completion (the bookkeeping already returned the connection to the pool);
      // the END task's release must be an idempotent no-op - releasing again would return the
      // same request object to the pool twice.
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop connectionLoop = connectionGroup.next();
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      AtomicBoolean resetReleased = new AtomicBoolean();
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .onCompletion(s -> {
               // The test session has not been started, so stop() would only throw without
               // resetting. Invoke the resource reset directly to exercise the stop path.
               s.reset();
               resetReleased.set(request.status() == Request.Status.IDLE);
               throw SessionStopException.INSTANCE;
            }).build();

      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public boolean removeRequest(int streamId, HttpRequest req) {
            return true;
         }

         @Override
         public void closeIfInFlight(HttpRequest req) {
            // the END bookkeeping removed the request from this connection before the
            // completion handlers ran
         }

         @Override
         void releasePoolAndPulse() {
            // no pool attached in this test
         }
      };
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      connection.addInflight(request);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      Assertions.assertDoesNotThrow(() -> handler.onCompletion(request),
            "The session reset from the completion handler must not escape the completion in either mode");
      Assertions.assertTrue(resetReleased.get(),
            "The reset must release the request before the completion unwinds");
      Assertions.assertEquals(Request.Status.IDLE, request.status(),
            "The request must be released back to the pool");
      int ownCount = 0;
      HttpRequest acquired;
      while ((acquired = HttpRequestPool.get(session).acquire()) != null) {
         if (acquired == request) {
            ownCount++;
         }
      }
      Assertions.assertEquals(1, ownCount,
            "The request must be in the pool exactly once: the completion's release must "
                  + "not duplicate the reset's release");
   }

   @Test
   public void testInFlightBodyEventCancelsRequestWhenHandlerThrowsSessionStop() throws Exception {
      // A raw SessionStopException thrown by a body handler while the request is still in
      // flight - no session.stop() ran, so neither the reset's in-flight cancellation nor
      // closeIfInFlight is coming: the deferred event catch must cancel the request through the
      // regular cancellation path, as the inline path would through exceptionCaught.
      sessionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop sessionExecutor = sessionGroup.next();
      Session session = SessionFactory.forTesting(sessionExecutor);
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .body(fragmented -> (sess, data, offset, length, isLastPart) -> {
               throw SessionStopException.INSTANCE;
            }).build();

      // produced from the calling (connection) thread: a deferred body event
      request.onBodyPart(Unpooled.EMPTY_BUFFER, 0, 0, true);

      CountDownLatch eventDone = new CountDownLatch(1);
      AtomicBoolean requestIdle = new AtomicBoolean();
      AtomicInteger ownReleaseCount = new AtomicInteger();
      sessionExecutor.execute(() -> {
         requestIdle.set(request.status() == Request.Status.IDLE);
         int ownCount = 0;
         HttpRequest acquired;
         while ((acquired = HttpRequestPool.get(session).acquire()) != null) {
            if (acquired == request) {
               ownCount++;
            }
         }
         ownReleaseCount.set(ownCount);
         eventDone.countDown();
      });
      Assertions.assertTrue(eventDone.await(5, TimeUnit.SECONDS), "The body event did not run");
      Assertions.assertTrue(requestIdle.get(),
            "An in-flight request whose handler throws a raw SessionStopException must be "
                  + "cancelled and released by the deferred event catch");
      Assertions.assertEquals(1, ownReleaseCount.get(),
            "The request must be in the pool exactly once");
   }

   @Test
   public void testStaleEndDoesNotTouchReacquiredRequest() throws Exception {
      // A completion site can dispatch END while the request is still in its old use, and the
      // session executor can then run a timeout/reset that releases the request and starts it
      // again before the queued END runs. The END must be dropped instead of completing, releasing
      // or continuing the new use.
      sessionGroup = EventLoopFactory.INSTANCE.create(1);
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop sessionExecutor = sessionGroup.next();
      EventLoop connectionLoop = connectionGroup.next();
      Session session = SessionFactory.forTesting(sessionExecutor);
      HttpRunData.initForTesting(session);
      // Drain the pool so that the release and re-acquisition below deterministically return the
      // same request object.
      for (int i = 0; i < 15; ++i) {
         HttpRequestPool.get(session).acquire();
      }
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      AtomicInteger oldCompletions = new AtomicInteger();
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .onCompletion(s -> oldCompletions.incrementAndGet()).build();
      AtomicInteger newCompletions = new AtomicInteger();
      HttpResponseHandlersImpl newHandlers = HttpResponseHandlersImpl.Builder.forTesting()
            .onCompletion(s -> newCompletions.incrementAndGet()).build();

      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      });
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      AtomicReference<Throwable> registrationFailure = new AtomicReference<>();
      AtomicLong oldInflightId = new AtomicLong(-1);
      CountDownLatch registered = new CountDownLatch(1);
      connectionLoop.execute(() -> {
         try {
            connection.addInflight(request);
            oldInflightId.set(connection.headInflightId());
         } catch (Throwable t) {
            registrationFailure.set(t);
         } finally {
            registered.countDown();
         }
      });
      Assertions.assertTrue(registered.await(5, TimeUnit.SECONDS), "The request was not registered");
      Assertions.assertNull(registrationFailure.get(), "The registration failed");
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      // This task is queued ahead of the END. It waits until the completion site has dispatched,
      // then releases and re-acquires the request and registers the new use. The END runs after it.
      CountDownLatch allowReacquire = new CountDownLatch(1);
      CountDownLatch reacquired = new CountDownLatch(1);
      AtomicReference<HttpRequest> reacquiredRef = new AtomicReference<>();
      AtomicLong newInflightId = new AtomicLong(-1);
      AtomicReference<Throwable> reacquireFailure = new AtomicReference<>();
      sessionExecutor.execute(() -> {
         try {
            if (!allowReacquire.await(5, TimeUnit.SECONDS)) {
               reacquireFailure.set(new AssertionError("Timed out waiting for the completion dispatch"));
               return;
            }
            request.release();
            HttpRequest reacquiredRequest = HttpRequestPool.get(session).acquire();
            reacquiredRef.set(reacquiredRequest);
            reacquiredRequest.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
            reacquiredRequest.handlers = newHandlers;
            CountDownLatch registeredAgain = new CountDownLatch(1);
            connectionLoop.execute(() -> {
               try {
                  connection.addInflight(reacquiredRequest);
                  // The completion site removed the old use, so the new use is at the head.
                  newInflightId.set(connection.headInflightId());
               } catch (Throwable t) {
                  reacquireFailure.set(t);
               } finally {
                  registeredAgain.countDown();
               }
            });
            if (!registeredAgain.await(5, TimeUnit.SECONDS)) {
               reacquireFailure.set(new AssertionError("Timed out waiting for the new registration"));
            }
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            reacquireFailure.set(e);
         } catch (Throwable t) {
            reacquireFailure.set(t);
         } finally {
            reacquired.countDown();
         }
      });

      CountDownLatch completionSiteDone = new CountDownLatch(1);
      AtomicReference<Throwable> completionSiteFailure = new AtomicReference<>();
      connectionLoop.execute(() -> {
         try {
            handler.onCompletion(request);
         } catch (Throwable t) {
            completionSiteFailure.set(t);
         } finally {
            completionSiteDone.countDown();
         }
      });
      try {
         Assertions.assertTrue(completionSiteDone.await(5, TimeUnit.SECONDS),
               "The completion site did not dispatch");
         Assertions.assertNull(completionSiteFailure.get(), "The completion site failed");
      } finally {
         // Release the re-acquisition task even when an assertion fails: otherwise the session
         // executor stays blocked in await and the @AfterEach shutdown never completes.
         allowReacquire.countDown();
      }
      Assertions.assertTrue(reacquired.await(5, TimeUnit.SECONDS), "The request was not re-acquired");
      Assertions.assertNull(reacquireFailure.get(), "The re-acquisition failed");

      CountDownLatch endDone = new CountDownLatch(1);
      sessionExecutor.execute(endDone::countDown);
      Assertions.assertTrue(endDone.await(5, TimeUnit.SECONDS), "The stale END did not run");

      Assertions.assertSame(request, reacquiredRef.get(), "Re-acquisition must return the same request");
      Assertions.assertNotEquals(-1, newInflightId.get(), "The new use must be registered");
      Assertions.assertNotEquals(oldInflightId.get(), newInflightId.get(),
            "The new use must have a new in-flight id");
      Assertions.assertEquals(0, oldCompletions.get(), "The stale END must not run the old handlers");
      Assertions.assertEquals(0, newCompletions.get(), "The stale END must not run the new handlers");
      Assertions.assertEquals(Request.Status.RUNNING, request.status(),
            "The stale END must not complete or release the re-acquired request");
      Assertions.assertTrue(HttpRequestPool.get(session).isDepleted(),
            "The stale END must not return the re-acquired request to the pool");
   }

   @Test
   public void testCompletionFailureCancelsBeforeRelease() throws Exception {
      // A failure that escapes handleEnd before it marks the request completed must cancel the
      // request while it is still running. Releasing first would make the cancellation a no-op.
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop connectionLoop = connectionGroup.next();
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      AtomicReference<Throwable> failure = new AtomicReference<>();
      AtomicReference<Throwable> cancelled = new AtomicReference<>();
      request.handlers = new TestHttpResponseHandlers() {
         @Override
         public void handleThrowable(HttpRequest request, Throwable throwable) {
            cancelled.set(throwable);
         }

         @Override
         public void handleEnd(HttpRequest request, boolean executed, long responseTimestampNanos) {
            IllegalStateException thrown = new IllegalStateException("completion failed");
            failure.set(thrown);
            throw thrown;
         }
      };

      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      });
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      connection.addInflight(request);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      handler.onCompletion(request);

      Assertions.assertSame(failure.get(), cancelled.get(),
            "The completion failure must cancel the request before release");
      Assertions.assertEquals(Request.Status.IDLE, request.status(),
            "The cancelled request must be released");
      Assertions.assertNull(request.connection(),
            "The cancelled request must clear its connection before returning to the pool");
      Assertions.assertNull(request.method,
            "The cancelled request must clear its method before returning to the pool");
      Assertions.assertTrue(HttpRequestPool.get(session).isFull(),
            "The cancelled request must be returned to the pool");
   }

   @Test
   public void testCompletionFailureAfterCompletedStillContinuesSession() {
      // A custom completion handler can mark the request completed before throwing. The failure
      // must not skip the session continuation, and it must not invoke the throwable handler for
      // a request that is already completed.
      Session session = spy(SessionFactory.forTesting());
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      AtomicBoolean throwableHandlerCalled = new AtomicBoolean();
      request.handlers = new TestHttpResponseHandlers() {
         @Override
         public void handleThrowable(HttpRequest request, Throwable throwable) {
            throwableHandlerCalled.set(true);
         }

         @Override
         public void handleEnd(HttpRequest request, boolean executed, long responseTimestampNanos) {
            request.setCompleted();
            throw new IllegalStateException("completion failed");
         }
      };
      AtomicBoolean proceeded = new AtomicBoolean();
      doAnswer(invocation -> {
         proceeded.set(true);
         return null;
      }).when(session).proceed();

      request.setInflightId(1);
      request.onEnd(1, System.nanoTime());

      Assertions.assertTrue(proceeded.get(), "The completion failure must still continue the session");
      Assertions.assertFalse(throwableHandlerCalled.get(),
            "An already completed request must not invoke the throwable handler");
      Assertions.assertEquals(Request.Status.IDLE, request.status(),
            "The completed request must be released");
      Assertions.assertTrue(HttpRequestPool.get(session).isFull(),
            "The completed request must be returned to the pool");
   }

   @Test
   public void testSessionStopExceptionSkipsThrowableHandlerAndContinuation() {
      // A raw SessionStopException can be thrown without session.stop(). The completion must
      // still finish and release the request, but must not invoke the throwable handler or
      // continue the session.
      Session session = spy(SessionFactory.forTesting());
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      AtomicBoolean throwableHandlerCalled = new AtomicBoolean();
      request.handlers = new TestHttpResponseHandlers() {
         @Override
         public void handleThrowable(HttpRequest request, Throwable throwable) {
            throwableHandlerCalled.set(true);
         }

         @Override
         public void handleEnd(HttpRequest request, boolean executed, long responseTimestampNanos) {
            throw SessionStopException.INSTANCE;
         }
      };
      AtomicBoolean proceeded = new AtomicBoolean();
      doAnswer(invocation -> {
         proceeded.set(true);
         return null;
      }).when(session).proceed();

      request.setInflightId(1);
      request.onEnd(1, System.nanoTime());

      Assertions.assertFalse(throwableHandlerCalled.get(),
            "SessionStopException must not be delivered to the throwable handler");
      Assertions.assertFalse(proceeded.get(), "SessionStopException must not continue the session");
      Assertions.assertEquals(Request.Status.IDLE, request.status(),
            "The request must be completed and released");
      Assertions.assertTrue(HttpRequestPool.get(session).isFull(),
            "The request must be returned to the pool");
   }

   @Test
   public void testInflightIdsAreUniqueAcrossConnections() {
      // The local ids restart on every connection, so the connection prefix must keep a stale
      // completion from matching a registration on another connection.
      InflightQueue first = new InflightQueue(1);
      InflightQueue second = new InflightQueue(1);
      first.add(mock(HttpRequest.class));
      second.add(mock(HttpRequest.class));
      Assertions.assertNotEquals(first.headId(), second.headId(),
            "The same connection-local id must not identify registrations on different connections");
   }

   @Test
   public void testCompletionFailureDoesNotReleaseReacquiredRequest() throws Exception {
      // cancel() releases the request before continuing the session. The continuation can
      // re-acquire the same pooled object, so the completion failure path must not release it
      // again after cancel() returns.
      Session session = spy(SessionFactory.forTesting());
      HttpRunData.initForTesting(session);
      for (int i = 0; i < 15; ++i) {
         HttpRequestPool.get(session).acquire();
      }
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = new TestHttpResponseHandlers() {
         @Override
         public void handleEnd(HttpRequest request, boolean executed, long responseTimestampNanos) {
            throw new IllegalStateException("completion failed");
         }
      };

      AtomicReference<HttpRequest> reacquiredRef = new AtomicReference<>();
      doAnswer(invocation -> {
         HttpRequest reacquired = HttpRequestPool.get(session).acquire();
         reacquiredRef.set(reacquired);
         reacquired.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
         reacquired.handlers = HttpResponseHandlersImpl.Builder.forTesting().build();
         return null;
      }).when(session).proceed();

      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http,
            new EventLoop[] { connectionGroup.next() }, Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public void closeIfInFlight(HttpRequest request) {
         }
      };
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      connection.addInflight(request);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      handler.onCompletion(request);

      Assertions.assertSame(request, reacquiredRef.get(), "The continuation must re-acquire the same request");
      Assertions.assertEquals(Request.Status.RUNNING, request.status(),
            "The completion failure path must not release the re-acquired request");
      Assertions.assertTrue(HttpRequestPool.get(session).isDepleted(),
            "The re-acquired request must stay out of the pool");
   }

   @Test
   public void testDirectEndAfterReleaseAndReacquireIsDropped() throws Exception {
      // release() clears the in-flight id. An event queued for the old use must not complete a
      // request that was released and started again before the event runs.
      sessionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop sessionExecutor = sessionGroup.next();
      Session session = SessionFactory.forTesting(sessionExecutor);
      HttpRunData.initForTesting(session);
      for (int i = 0; i < 15; ++i) {
         HttpRequestPool.get(session).acquire();
      }
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      AtomicInteger oldCompletions = new AtomicInteger();
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .onCompletion(s -> oldCompletions.incrementAndGet()).build();
      AtomicInteger newCompletions = new AtomicInteger();
      HttpResponseHandlersImpl newHandlers = HttpResponseHandlersImpl.Builder.forTesting()
            .onCompletion(s -> newCompletions.incrementAndGet()).build();

      // The re-acquisition task is queued first and blocks, so the END queued below runs after it.
      CountDownLatch allowReacquire = new CountDownLatch(1);
      CountDownLatch reacquired = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      request.setInflightId(1);
      sessionExecutor.execute(() -> {
         try {
            if (!allowReacquire.await(5, TimeUnit.SECONDS)) {
               failure.set(new AssertionError("Timed out waiting for the completion dispatch"));
               return;
            }
            request.release();
            HttpRequest reacquiredRequest = HttpRequestPool.get(session).acquire();
            Assertions.assertSame(request, reacquiredRequest);
            reacquiredRequest.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
            reacquiredRequest.handlers = newHandlers;
         } catch (Throwable t) {
            failure.set(t);
         } finally {
            reacquired.countDown();
         }
      });

      try {
         // Called off the session executor: the END is queued behind the re-acquisition task.
         request.onEnd(1, System.nanoTime());
      } finally {
         // Release the re-acquisition task even when the dispatch fails: otherwise the session
         // executor stays blocked in await and the @AfterEach shutdown never completes.
         allowReacquire.countDown();
      }
      Assertions.assertTrue(reacquired.await(5, TimeUnit.SECONDS), "The request was not re-acquired");
      Assertions.assertNull(failure.get(), "The re-acquisition failed");

      CountDownLatch endDone = new CountDownLatch(1);
      sessionExecutor.execute(endDone::countDown);
      Assertions.assertTrue(endDone.await(5, TimeUnit.SECONDS), "The stale END did not run");

      Assertions.assertEquals(0, oldCompletions.get(), "The stale END must not run the old handlers");
      Assertions.assertEquals(0, newCompletions.get(), "The stale END must not run the new handlers");
      Assertions.assertEquals(Request.Status.RUNNING, request.status(),
            "The stale END must not complete or release the re-acquired request");
      Assertions.assertTrue(HttpRequestPool.get(session).isDepleted(),
            "The stale END must not return the re-acquired request to the pool");
   }

   @Test
   public void testNormalCompletionContinuesWhenHandlerReleasedRequest() {
      // Releasing the request from a completion handler must not skip the session continuation.
      Session session = spy(SessionFactory.forTesting());
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = new TestHttpResponseHandlers() {
         @Override
         public void handleEnd(HttpRequest request, boolean executed, long responseTimestampNanos) {
            request.release();
         }
      };
      AtomicBoolean proceeded = new AtomicBoolean();
      doAnswer(invocation -> {
         proceeded.set(true);
         return null;
      }).when(session).proceed();

      request.setInflightId(1);
      request.onEnd(1, System.nanoTime());

      Assertions.assertTrue(proceeded.get(), "The completion must still continue the session");
      Assertions.assertEquals(Request.Status.IDLE, request.status(),
            "The released request must stay in the pool");
   }

   @Test
   public void testNormalCompletionFinishesCustomHandlerState() {
      // A custom completion handler can return without marking the request completed. The normal
      // completion path must finish that bookkeeping before returning the request to the pool.
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = mock(HttpResponseHandlers.class);
      request.attach(new BaseMockConnection());

      request.setInflightId(1);
      request.onEnd(1, System.nanoTime());

      Assertions.assertEquals(Request.Status.IDLE, request.status(),
            "The custom completion must release the request");
      Assertions.assertNull(request.connection(),
            "The normal completion path must clear the request state before release");
      Assertions.assertNull(request.method, "The normal completion path must complete the request");
      Assertions.assertTrue(HttpRequestPool.get(session).isFull(),
            "The request must be returned to the pool");
   }

   @Test
   public void testCompletionFailureContainsThrowableHandlerError() throws Exception {
      // A failure escaping handleEnd must not reach the connection's pipeline, even when the
      // throwable handler fails with an Error.
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = new TestHttpResponseHandlers() {
         @Override
         public void handleThrowable(HttpRequest request, Throwable throwable) {
            throw new TestError("throwable handler failed");
         }

         @Override
         public void handleEnd(HttpRequest request, boolean executed, long responseTimestampNanos) {
            throw new IllegalStateException("completion failed");
         }
      };

      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http,
            new EventLoop[] { connectionGroup.next() }, Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      });
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      request.setInflightId(1);

      Assertions.assertDoesNotThrow(() -> request.onEnd(1, System.nanoTime()),
            "The throwable handler failure must not reach the connection's pipeline");
      Assertions.assertEquals(Request.Status.IDLE, request.status(),
            "The cancelled request must be released");
      Assertions.assertNull(request.connection(),
            "The cancelled request must clear its connection before returning to the pool");
      Assertions.assertNull(request.method,
            "The cancelled request must clear its method before returning to the pool");
      Assertions.assertTrue(HttpRequestPool.get(session).isFull(),
            "The cancelled request must be returned to the pool");
   }

   private static final class TestError extends Error {
      TestError(String message) {
         super(message);
      }
   }
}
