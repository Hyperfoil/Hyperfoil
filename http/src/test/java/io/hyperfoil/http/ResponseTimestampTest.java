package io.hyperfoil.http;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.session.SequenceInstance;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.core.session.SessionFactory;
import io.hyperfoil.http.api.HttpMethod;
import io.hyperfoil.http.api.HttpRequest;
import io.hyperfoil.http.api.HttpResponseHandlers;
import io.hyperfoil.http.steps.HttpResponseHandlersImpl;

/**
 * Tests the response-timestamp contract of {@code HttpResponseHandlers#handleEnd}: the handlers
 * record the timestamp captured by the caller where the response was received, not the time the
 * completion handlers run.
 */
public class ResponseTimestampTest {

   @Test
   public void testHandleEndRecordsCapturedTimestamp() {
      RecordingRequest request = newRequest();
      HttpResponseHandlers handlers = request.handlers();
      long capturedTimestampNanos = 12345L;
      // production callers wrap the call in enter/exit
      request.enter();
      try {
         handlers.handleEnd(request, true, capturedTimestampNanos);
      } finally {
         request.exit();
      }
      Assertions.assertEquals(1, request.recordCount, "Exactly one response time must be recorded");
      Assertions.assertEquals(capturedTimestampNanos, request.recordedTimestampNanos,
            "handleEnd must record the timestamp captured by the caller");
      Assertions.assertTrue(request.isCompleted(), "The request must be completed");

      // a second completion must be ignored
      handlers.handleEnd(request, true, 99999L);
      Assertions.assertEquals(1, request.recordCount, "A completed request must not record again");
      Assertions.assertEquals(capturedTimestampNanos, request.recordedTimestampNanos,
            "A second completion must not overwrite the recorded timestamp");
   }

   @Test
   public void testHandleEndWithoutExecutionRecordsNothing() {
      RecordingRequest request = newRequest();
      HttpResponseHandlers handlers = request.handlers();
      request.enter();
      try {
         handlers.handleEnd(request, false, 12345L);
      } finally {
         request.exit();
      }
      Assertions.assertEquals(0, request.recordCount,
            "No response time must be recorded when the request was not executed");
      Assertions.assertTrue(request.isCompleted(), "The request must be completed");
   }

   @Test
   public void testHandleCachedRecordsNoResponseTime() {
      RecordingRequest request = newRequest();
      request.handleCached();
      Assertions.assertEquals(0, request.recordCount, "A cache hit must not record a response time");
      Assertions.assertTrue(request.isCompleted(), "The request must be completed");
   }

   private static RecordingRequest newRequest() {
      Session session = SessionFactory.forTesting();
      RecordingRequest request = new RecordingRequest(session);
      request.method = HttpMethod.GET;
      request.path = "/";
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting().build();
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      return request;
   }

   // Catches the timestamp that handleEnd passes to the recording, instead of reading it
   // back from the statistics histogram.
   private static class RecordingRequest extends HttpRequest {
      long recordedTimestampNanos;
      int recordCount;

      RecordingRequest(Session session) {
         super(session, false);
      }

      @Override
      public void recordResponse(long endTimestampNanos) {
         this.recordedTimestampNanos = endTimestampNanos;
         ++this.recordCount;
      }

      @Override
      public void release() {
         // the request is not pooled in this test
      }
   }
}
