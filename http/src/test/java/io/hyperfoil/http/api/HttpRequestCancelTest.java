package io.hyperfoil.http.api;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import io.hyperfoil.api.connection.Request;
import io.hyperfoil.api.session.SequenceInstance;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.core.session.SessionFactory;
import io.hyperfoil.http.HttpRequestPool;
import io.hyperfoil.http.HttpRunData;
import io.netty.buffer.ByteBuf;

/**
 * Tests the cancellation path shared by response events: the request must be completed and
 * released even when the throwable handler does not do it.
 */
public class HttpRequestCancelTest {
   @Test
   public void testCancelCompletesAndReleasesRequest() {
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = new NoopHandlers();

      request.cancel(new RuntimeException("boom"));

      assertEquals(Request.Status.IDLE, request.status());
      assertNull(request.method, "Cancellation must complete the request before releasing it");
      assertTrue(HttpRequestPool.get(session).isFull(), "The request must return to the pool");
   }

   @Test
   public void testCancelContainsThrowableHandlerError() {
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = new NoopHandlers() {
         @Override
         public void handleThrowable(HttpRequest request, Throwable throwable) {
            throw new TestError("throwable handler failed");
         }
      };

      assertDoesNotThrow(() -> request.cancel(new RuntimeException("boom")),
            "A throwable handler failure must not escape cancellation");
      assertEquals(Request.Status.IDLE, request.status());
      assertTrue(HttpRequestPool.get(session).isFull(),
            "The request must return to the pool after a throwable handler failure");
   }

   private static class NoopHandlers implements HttpResponseHandlers {
      @Override
      public void handleThrowable(HttpRequest request, Throwable throwable) {
      }

      @Override
      public void handleEnd(HttpRequest request, boolean executed, long responseTimestampNanos) {
      }

      @Override
      public void handleStatus(HttpRequest request, int status, String reason) {
      }

      @Override
      public boolean requiresHandlingHeaders(HttpRequest request) {
         return false;
      }

      @Override
      public void handleHeader(HttpRequest request, CharSequence header, CharSequence value) {
      }

      @Override
      public void handleBodyPart(HttpRequest request, ByteBuf data, int offset, int length, boolean isLastPart) {
      }

      @Override
      public void handleRawRequest(HttpRequest request, ByteBuf data, int offset, int length) {
      }

      @Override
      public void handleRawResponse(HttpRequest request, ByteBuf data, int offset, int length,
            boolean isLastPart) {
      }
   }

   private static final class TestError extends Error {
      TestError(String message) {
         super(message);
      }
   }
}