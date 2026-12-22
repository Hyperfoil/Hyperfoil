package io.hyperfoil.http.connection;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.session.SequenceInstance;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.http.api.HttpConnection;
import io.hyperfoil.http.api.HttpRequest;
import io.hyperfoil.http.api.HttpResponseHandlers;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.util.concurrent.EventExecutor;

/**
 * Tests the guard of {@code BaseResponseHandler#onRawData}: the session's executor can
 * complete the request (nulling its handlers) while the connection's event loop parses the
 * response, so the guard must read the handlers once, tolerate a null, and deliver the bytes
 * only when the handlers require raw responses. The dispatch contract behind the guard is
 * covered by the HttpRequestOn*Test classes.
 */
public class BaseResponseHandlerTest {
   private final EventExecutor executor = mock(EventExecutor.class);
   private final Session session = mock(Session.class);
   private final HttpConnection connection = mock(HttpConnection.class);
   private final List<Runnable> queuedTasks = new ArrayList<>();
   private final RecordingHandlers handlers = new RecordingHandlers();
   private CountingRequest request;
   private BaseResponseHandler handler;

   // The buffer the tests parse: the raw range is [2, 12) "0123456789".
   private static ByteBuf newData() {
      ByteBuf data = Unpooled.buffer(16);
      data.writeCharSequence("--0123456789", StandardCharsets.UTF_8);
      data.readerIndex(2);
      return data;
   }

   @BeforeEach
   public void init() {
      when(session.executor()).thenReturn(executor);
      doAnswer(invocation -> queuedTasks.add(invocation.getArgument(0))).when(executor).execute(any(Runnable.class));
      // the test thread plays both the connection's event loop and the session's executor
      when(executor.inEventLoop()).thenReturn(true);
      handler = new BaseResponseHandler(connection) {
         @Override
         protected boolean isRequestStream(int streamId) {
            return true;
         }
      };
      request = new CountingRequest(session);
      request.handlers = handlers;
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
   }

   @Test
   public void testRawDataDispatchedToRawHandlers() {
      handlers.rawRequired = true;
      ByteBuf data = newData();
      handler.onRawData(request, data, true);
      assertEquals(1, handlers.rawCount, "The raw bytes must reach the handlers");
      assertEquals(2, handlers.lastOffset, "The dispatch reports the buffer's readerIndex as the offset");
      assertEquals(10, handlers.lastLength);
      assertEquals("0123456789", handlers.lastContent, "The handler must see the bytes readable at parse time");
      verify(session).proceed();
      assertEquals(0, queuedTasks.size(), "Nothing must be queued: the parse runs on the session's executor");
      data.release();
   }

   @Test
   public void testRequestWithoutRawHandlersOnlyProceeds() {
      ByteBuf data = newData();
      handler.onRawData(request, data, true);
      assertEquals(0, handlers.rawCount, "Without raw handlers the bytes must not be dispatched");
      verify(session).proceed();
      assertEquals(0, queuedTasks.size(), "Nothing must be queued: the parse runs on the session's executor");
      data.release();
   }

   @Test
   public void testConcurrentlyNulledHandlersDoNotBreakParsing() {
      // The state the race leaves for the connection's event loop: its isCompleted check
      // still sees the request running while the concurrent completion already nulled the
      // handlers.
      request.handlers = null;
      ByteBuf data = newData();
      assertDoesNotThrow(() -> handler.onRawData(request, data, true),
            "A request completed concurrently must not break the connection's parse");
      verify(session, never()).proceed();
      assertEquals(0, queuedTasks.size(), "A request completed concurrently must not schedule a continuation");
      assertEquals(0, request.releaseCount, "The parse must not release the request");
      data.release();
   }

   @Test
   public void testCompletedRequestIsSkipped() {
      request.setCompleted();
      ByteBuf data = newData();
      handler.onRawData(request, data, true);
      assertEquals(0, handlers.rawCount, "A completed request must not receive raw data");
      verify(session, never()).proceed();
      assertEquals(0, queuedTasks.size(), "Nothing must be queued for a completed request");
      data.release();
   }

   // Records what the guard dispatched; rawRequired drives requiresHandlingRawResponse.
   private class RecordingHandlers implements HttpResponseHandlers {
      boolean rawRequired;
      int rawCount;
      int lastOffset;
      int lastLength;
      String lastContent;

      @Override
      public boolean requiresHandlingRawResponse(HttpRequest request) {
         return rawRequired;
      }

      @Override
      public void handleRawResponse(HttpRequest request, ByteBuf data, int offset, int length, boolean isLastPart) {
         ++rawCount;
         lastOffset = offset;
         lastLength = length;
         lastContent = data.getCharSequence(offset, length, StandardCharsets.UTF_8).toString();
      }

      @Override
      public void handleStatus(HttpRequest request, int status, String reason) {
      }

      @Override
      public void handleThrowable(HttpRequest request, Throwable throwable) {
      }

      @Override
      public void handleEnd(HttpRequest request, boolean executed, long responseTimestampNanos) {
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
   }

   // release() counts instead of returning the request to a pool: the test owns the lifecycle.
   private static class CountingRequest extends HttpRequest {
      int releaseCount;

      CountingRequest(Session session) {
         super(session, false);
      }

      @Override
      public void release() {
         ++releaseCount;
      }
   }
}
