package io.hyperfoil.http.connection;

import java.util.concurrent.TimeUnit;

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

/**
 * Tests that a request is released back to the pool (and only once) when response completion
 * stops the session.
 * <p>
 * {@code handleEnd} marks the request as completed in its {@code finally} block, but it does not
 * return the request to the pool. When {@code SessionStopException} is thrown, the completion
 * {@code catch} block must handle both ways a session can stop:
 * 1) {@code session.stop()} already released the request during session reset, so releasing it
 * again must be a safe no-op;
 * 2) a raw {@code SessionStopException} was thrown without {@code session.stop()}, so the
 * {@code catch} block must release the request itself.
 */
public class DeferredCompletionOrderingTest {
   private EventLoopGroup connectionGroup;

   @AfterEach
   public void shutdown() {
      if (connectionGroup != null) {
         connectionGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
      }
   }

   @Test
   public void testEndReleaseInlineWhenCompletionThrowsSessionStop() throws Exception {
      // Throwing SessionStopException directly skips the normal release at the end of
      // onCompletion. The catch block must release the request before rethrowing the exception.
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
      request.attach(connection);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      Assertions.assertThrows(SessionStopException.class, () -> handler.onCompletion(request),
            "The raw SessionStopException must propagate on the inline path");
      Assertions.assertEquals(Request.Status.IDLE, request.status(),
            "The inline completion catch must release the request before rethrowing");
      Assertions.assertTrue(HttpRequestPool.get(session).isFull(),
            "The request must be returned to the session's pool");
   }

   @Test
   public void testEndReleaseExactlyOnceWhenCompletionStopsSessionInline() throws Exception {
      // Calling session.stop() resets the session and releases the request while it is still
      // COMPLETING (before handleEnd's finally block marks it completed). The release() call
      // in onCompletion's catch block must therefore be a no-op, or the same request would be
      // returned to the pool twice. Drain the pool and count by reference to verify the request
      // is present only once.
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop connectionLoop = connectionGroup.next();
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .onCompletion(s -> s.stop()).build();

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
         public void close() {
            // the reset cancels the in-flight request by closing its connection; this bare test
            // connection has no channel behind it and nothing to close
         }

         @Override
         void releasePoolAndPulse() {
            // no pool attached in this test
         }
      };
      request.attach(connection);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      Assertions.assertThrows(SessionStopException.class, () -> handler.onCompletion(request),
            "session.stop() from the completion handler must propagate on the inline path");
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
            "The request must be in the pool exactly once: the completion catch's release must "
                  + "not duplicate the reset's release");
   }
}
