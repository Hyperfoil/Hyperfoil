package io.hyperfoil.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.session.SequenceInstance;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.session.SessionStopException;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.http.api.HttpConnection;
import io.hyperfoil.http.api.HttpRequest;
import io.hyperfoil.http.api.HttpResponseHandlers;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.util.concurrent.EventExecutor;

/**
 * Tests the dispatch contract of {@code HttpRequest#onHeader}: the handlers run inline when the
 * caller is on the session's executor, queued on it otherwise - and the queued event is dropped
 * when the request completes or the executor rejects it before the event runs.
 */
public class HttpRequestOnHeaderTest {
   private static final CharSequence HEADER_NAME = "content-type";
   private static final CharSequence HEADER_VALUE = "text/plain";

   private final EventExecutor executor = mock(EventExecutor.class);
   private final Session session = mock(Session.class);
   private final HttpConnection connection = mock(HttpConnection.class);
   private final List<Runnable> queuedTasks = new ArrayList<>();
   private final RecordingHandlers handlers = new RecordingHandlers();
   private CountingRequest request;

   @BeforeEach
   public void init() {
      when(session.executor()).thenReturn(executor);
      doAnswer(invocation -> queuedTasks.add(invocation.getArgument(0))).when(executor).execute(any(Runnable.class));
      request = new CountingRequest(session);
      request.handlers = handlers;
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
   }

   // Runs the queued events the way the session's event loop would: the executor reports
   // inEventLoop() while they run.
   private void drainQueuedTasks() {
      when(executor.inEventLoop()).thenReturn(true);
      while (!queuedTasks.isEmpty()) {
         queuedTasks.remove(0).run();
      }
   }

   @Test
   public void testHeaderRunsInlineOnSessionExecutor() {
      when(executor.inEventLoop()).thenReturn(true);
      request.onHeader(HEADER_NAME, HEADER_VALUE);
      assertEquals(1, handlers.headerCount, "The header must reach the handlers synchronously");
      assertSame(HEADER_NAME, handlers.lastHeader);
      assertSame(HEADER_VALUE, handlers.lastValue);
      verify(session).proceed();
      assertEquals(0, request.releaseCount, "Dispatching the header must not release the request");
      assertEquals(0, queuedTasks.size(), "Nothing must be queued on the session executor");
   }

   @Test
   public void testRawHeaderRunsInlineOnSessionExecutor() {
      when(executor.inEventLoop()).thenReturn(true);
      byte[] name = "content-type".getBytes(StandardCharsets.US_ASCII);
      byte[] value = "text/plain".getBytes(StandardCharsets.US_ASCII);
      ByteBuf buf = Unpooled.buffer();
      try {
         buf.writeBytes(name);
         buf.writeByte(':');
         int startOfValue = buf.writerIndex();
         buf.writeBytes(value);
         request.onHeader(buf, 0, name.length, startOfValue, startOfValue + value.length);
         assertEquals(1, handlers.headerCount, "The header must reach the handlers synchronously");
         assertEquals("content-type", handlers.lastHeader.toString());
         assertEquals("text/plain", handlers.lastValue.toString());
         verify(session).proceed();
         assertEquals(0, queuedTasks.size(), "Nothing must be queued on the session executor");
      } finally {
         buf.release();
      }
   }

   @Test
   public void testRawHeaderWithNonAsciiValueRunsInlineOnSessionExecutor() {
      when(executor.inEventLoop()).thenReturn(true);
      byte[] name = "x-note".getBytes(StandardCharsets.US_ASCII);
      byte[] value = "caf\u00e9".getBytes(StandardCharsets.UTF_8);
      ByteBuf buf = Unpooled.buffer();
      try {
         buf.writeBytes(name);
         buf.writeByte(':');
         int startOfValue = buf.writerIndex();
         buf.writeBytes(value);
         request.onHeader(buf, 0, name.length, startOfValue, startOfValue + value.length);
         assertEquals(1, handlers.headerCount, "The header must reach the handlers synchronously");
         assertEquals("x-note", handlers.lastHeader.toString());
         assertEquals("caf\u00e9", handlers.lastValue.toString());
         verify(session).proceed();
         assertEquals(0, queuedTasks.size(), "Nothing must be queued on the session executor");
      } finally {
         buf.release();
      }
   }

   @Test
   public void testHeaderQueuedOffSessionExecutor() {
      // the mock executor reports inEventLoop() == false by default
      request.onHeader(HEADER_NAME, HEADER_VALUE);
      assertEquals(0, handlers.headerCount, "Off the session executor the handlers must not run inline");
      assertEquals(1, queuedTasks.size(), "The event must be queued on the session executor");
      drainQueuedTasks();
      assertEquals(1, handlers.headerCount, "The queued event must reach the handlers");
      assertSame(HEADER_NAME, handlers.lastHeader);
      assertSame(HEADER_VALUE, handlers.lastValue);
      verify(session).proceed();
   }

   @Test
   public void testRawHeaderQueuedOffSessionExecutorIsCopied() {
      byte[] name = "content-type".getBytes(StandardCharsets.US_ASCII);
      byte[] value = "text/plain".getBytes(StandardCharsets.US_ASCII);
      ByteBuf buf = Unpooled.buffer();
      try {
         buf.writeBytes(name);
         buf.writeByte(':');
         int startOfValue = buf.writerIndex();
         buf.writeBytes(value);
         request.onHeader(buf, 0, name.length, startOfValue, startOfValue + value.length);
         assertEquals(1, queuedTasks.size(), "The event must be queued on the session executor");
         for (int i = 0; i < buf.writerIndex(); i++) {
            buf.setByte(i, 'x');
         }
      } finally {
         buf.release();
      }
      drainQueuedTasks();
      assertEquals(1, handlers.headerCount, "The queued event must reach the handlers");
      assertEquals("content-type", handlers.lastHeader.toString());
      assertEquals("text/plain", handlers.lastValue.toString());
      verify(session).proceed();
   }

   @Test
   public void testRawHeaderWithNonAsciiValueQueuedOffSessionExecutorIsCopied() {
      byte[] name = "x-note".getBytes(StandardCharsets.US_ASCII);
      byte[] value = "caf\u00e9".getBytes(StandardCharsets.UTF_8);
      ByteBuf buf = Unpooled.buffer();
      try {
         buf.writeBytes(name);
         buf.writeByte(':');
         int startOfValue = buf.writerIndex();
         buf.writeBytes(value);
         request.onHeader(buf, 0, name.length, startOfValue, startOfValue + value.length);
         assertEquals(1, queuedTasks.size(), "The event must be queued on the session executor");
         for (int i = 0; i < buf.writerIndex(); i++) {
            buf.setByte(i, 'x');
         }
      } finally {
         buf.release();
      }
      drainQueuedTasks();
      assertEquals(1, handlers.headerCount, "The queued event must reach the handlers");
      assertEquals("x-note", handlers.lastHeader.toString());
      assertEquals("caf\u00e9", handlers.lastValue.toString());
      verify(session).proceed();
   }

   @Test
   public void testQueuedHeaderDroppedAfterRequestCompleted() {
      request.onHeader(HEADER_NAME, HEADER_VALUE);
      // e.g. the request timed out between dispatching the event and running it
      request.setCompleted();
      drainQueuedTasks();
      assertEquals(0, handlers.headerCount, "A stale event must not reach the handlers");
      assertEquals(0, request.releaseCount, "A stale event must not release the request");
      verify(session, never()).proceed();
   }

   @Test
   public void testQueuedHeaderDroppedWhenExecutorRejects() {
      when(executor.isShuttingDown()).thenReturn(true);
      doThrow(new RejectedExecutionException()).when(executor).execute(any(Runnable.class));
      request.onHeader(HEADER_NAME, HEADER_VALUE);
      assertEquals(0, handlers.headerCount, "A rejected event must not reach the handlers");
      assertEquals(0, request.releaseCount, "A rejected event must not release the request");
      verify(session, never()).proceed();
   }

   @Test
   public void testFailingHandlerOnQueuedHeaderCancelsRequest() {
      request.attach(connection);
      handlers.failWith = new RuntimeException("boom");
      request.onHeader(HEADER_NAME, HEADER_VALUE);
      drainQueuedTasks();
      assertEquals(1, handlers.headerCount);
      assertEquals(1, handlers.throwableCount, "The failure must be reported through handleThrowable");
      verify(connection).closeIfInFlight(request);
      assertEquals(1, request.releaseCount, "The cancelled request must be released");
      verify(session).proceed();
   }

   @Test
   public void testRawSessionStopExceptionOnQueuedHeaderCancelsRequest() {
      request.attach(connection);
      handlers.failWith = SessionStopException.INSTANCE;
      request.onHeader(HEADER_NAME, HEADER_VALUE);
      drainQueuedTasks();
      assertEquals(1, handlers.headerCount);
      assertEquals(1, handlers.throwableCount, "The request must be cancelled with the original cause");
      assertSame(SessionStopException.INSTANCE, handlers.lastThrowable);
      verify(connection).closeIfInFlight(request);
      assertEquals(1, request.releaseCount, "The cancelled request must be released");
      verify(session).proceed();
   }

   @Test
   public void testSessionStopDuringQueuedHeaderDoesNotCancelAgain() {
      request.attach(connection);
      handlers.stopSession = true;
      // session.stop() resets the session: like HttpRequestPool.onSessionReset, the reset completes
      // and releases the in-flight request and queues the close decision before the
      // SessionStopException propagates out of the handler
      doAnswer(invocation -> {
         request.setCompleting();
         request.connection().closeIfInFlight(request);
         request.setCompleted();
         request.release();
         throw SessionStopException.INSTANCE;
      }).when(session).stop();
      request.onHeader(HEADER_NAME, HEADER_VALUE);
      drainQueuedTasks();
      // the session reset already settled the request: the dispatch catch must not cancel it again
      verify(connection).closeIfInFlight(request);
      assertEquals(0, handlers.throwableCount, "A request settled by the session reset must not be cancelled again");
      assertEquals(1, request.releaseCount, "Only the session reset may release the request");
      assertFalse(request.isRunning(), "The request must stay completed after the session reset");
      verify(session, never()).proceed();
   }

   @Test
   public void testHeaderOnCompletedRequestIgnoredInline() {
      when(executor.inEventLoop()).thenReturn(true);
      request.setCompleted();
      request.onHeader(HEADER_NAME, HEADER_VALUE);
      assertEquals(0, handlers.headerCount, "A completed request must not receive the header inline");
      verify(session, never()).proceed();
   }

   @Test
   public void testSessionStopFromCancellationIsAbsorbed() {
      request.attach(connection);
      handlers.failWith = new RuntimeException("header handler failed");
      // cancel() absorbs a SessionStopException thrown by handleThrowable; the queued event
      // must not let it escape into the executor
      handlers.throwableFailsWith = SessionStopException.INSTANCE;
      request.onHeader(HEADER_NAME, HEADER_VALUE);
      drainQueuedTasks();
      verify(connection).closeIfInFlight(request);
      assertEquals(1, handlers.throwableCount, "The request must be cancelled with the original cause");
      assertEquals(1, request.releaseCount, "The cancelled request must be released despite the stop");
      verify(session).proceed(); // cancel proceeds after absorbing the SessionStopException
   }

   // Records what the dispatch delivered; can fail or stop the session the way a handler would.
   private class RecordingHandlers implements HttpResponseHandlers {
      int headerCount;
      CharSequence lastHeader;
      CharSequence lastValue;
      int throwableCount;
      Throwable lastThrowable;
      RuntimeException failWith;
      RuntimeException throwableFailsWith;
      boolean stopSession;

      @Override
      public void handleStatus(HttpRequest request, int status, String reason) {
      }

      @Override
      public void handleThrowable(HttpRequest request, Throwable throwable) {
         ++throwableCount;
         lastThrowable = throwable;
         if (throwableFailsWith != null) {
            throw throwableFailsWith;
         }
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
         ++headerCount;
         lastHeader = header;
         lastValue = value;
         if (stopSession) {
            session.stop();
         } else if (failWith != null) {
            throw failWith;
         }
      }

      @Override
      public void handleBodyPart(HttpRequest request, ByteBuf data, int offset, int length, boolean isLastPart) {
      }

      @Override
      public void handleRawRequest(HttpRequest request, ByteBuf data, int offset, int length) {
      }

      @Override
      public void handleRawResponse(HttpRequest request, ByteBuf data, int offset, int length, boolean isLastPart) {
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
