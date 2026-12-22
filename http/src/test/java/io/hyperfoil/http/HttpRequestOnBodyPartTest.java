package io.hyperfoil.http;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
 * Tests the dispatch contract of {@code HttpRequest#onBodyPart}: the handlers run inline when
 * the caller is on the session's executor, queued on it otherwise - and the queued event is
 * dropped when the request completes or the executor rejects it before the event runs. The
 * queued event pins the buffer in a retained slice; every path - delivered, dropped, rejected,
 * failed - must release that reference. The slice's indices against a draining parse are
 * covered by {@link HttpRequestDispatchTest} on a real executor.
 */
public class HttpRequestOnBodyPartTest {
   private final EventExecutor executor = mock(EventExecutor.class);
   private final Session session = mock(Session.class);
   private final HttpConnection connection = mock(HttpConnection.class);
   private final List<Runnable> queuedTasks = new ArrayList<>();
   private final RecordingHandlers handlers = new RecordingHandlers();
   private CountingRequest request;

   // The body buffer the tests dispatch: the part is the [2, 12) range "0123456789".
   private static ByteBuf newBody() {
      ByteBuf body = Unpooled.buffer(16);
      body.writeCharSequence("--0123456789", StandardCharsets.UTF_8);
      return body;
   }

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
   public void testBodyPartRunsInlineOnSessionExecutor() {
      when(executor.inEventLoop()).thenReturn(true);
      ByteBuf body = newBody();
      request.onBodyPart(body, 2, 10, false);
      assertEquals(1, handlers.bodyCount, "The body part must reach the handlers synchronously");
      assertSame(body, handlers.lastData, "The inline path passes the original buffer, not a slice");
      assertEquals(2, handlers.lastOffset);
      assertEquals(10, handlers.lastLength);
      assertFalse(handlers.lastIsLastPart);
      assertEquals("0123456789", handlers.lastContent, "The handler must see the [offset, offset + length) bytes");
      verify(session).proceed();
      assertEquals(0, request.releaseCount, "Dispatching the body part must not release the request");
      assertEquals(0, queuedTasks.size(), "Nothing must be queued on the session executor");
      assertEquals(1, body.refCnt(), "The inline dispatch must not touch the buffer's refcount");
      body.release();
   }

   @Test
   public void testBodyPartQueuedOffSessionExecutor() {
      // the mock executor reports inEventLoop() == false by default
      ByteBuf body = newBody();
      request.onBodyPart(body, 2, 10, true);
      assertEquals(0, handlers.bodyCount, "Off the session executor the handlers must not run inline");
      assertEquals(1, queuedTasks.size(), "The event must be queued on the session executor");
      assertEquals(2, body.refCnt(), "The queued event pins the buffer in a retained slice");
      drainQueuedTasks();
      assertEquals(1, handlers.bodyCount, "The queued event must reach the handlers");
      assertNotSame(body, handlers.lastData, "The queued event delivers a slice, not the original buffer");
      assertEquals(0, handlers.lastOffset, "The slice owns the range: the handler sees offset 0");
      assertEquals(0, handlers.lastReaderIndex, "The slice starts with its own readerIndex at 0");
      assertEquals(10, handlers.lastReadableBytes, "The slice exposes exactly the part's length");
      assertEquals("0123456789", handlers.lastContent, "The handler must see the [offset, offset + length) bytes");
      assertTrue(handlers.lastIsLastPart);
      verify(session).proceed();
      assertEquals(1, body.refCnt(), "The event must release the slice after the handler completes");
      body.release();
   }

   @Test
   public void testZeroLengthBodyPartQueuedUsesEmptyBuffer() {
      ByteBuf body = newBody();
      request.onBodyPart(body, 2, 0, true);
      assertEquals(1, queuedTasks.size(), "The event must be queued on the session executor");
      assertEquals(1, body.refCnt(), "A zero-length part must not pin the caller's buffer");
      drainQueuedTasks();
      assertEquals(1, handlers.bodyCount, "The queued event must reach the handlers");
      assertSame(Unpooled.EMPTY_BUFFER, handlers.lastData,
            "A zero-length part is delivered as the shared empty buffer");
      assertEquals(0, handlers.lastLength);
      assertTrue(handlers.lastIsLastPart);
      verify(session).proceed();
      assertEquals(1, body.refCnt(), "The caller's buffer must stay untouched");
      body.release();
   }

   @Test
   public void testQueuedBodyPartDroppedAfterRequestCompleted() {
      ByteBuf body = newBody();
      request.onBodyPart(body, 2, 10, true);
      assertEquals(2, body.refCnt(), "The queued event pins the buffer");
      // e.g. the request timed out between dispatching the event and running it
      request.setCompleted();
      drainQueuedTasks();
      assertEquals(0, handlers.bodyCount, "A stale event must not reach the handlers");
      assertEquals(0, request.releaseCount, "A stale event must not release the request");
      verify(session, never()).proceed();
      assertEquals(1, body.refCnt(), "The dropped event must still release the pinned buffer");
      body.release();
   }

   @Test
   public void testQueuedBodyPartDroppedWhenExecutorRejects() {
      when(executor.isShuttingDown()).thenReturn(true);
      doThrow(new RejectedExecutionException()).when(executor).execute(any(Runnable.class));
      ByteBuf body = newBody();
      request.onBodyPart(body, 2, 10, false);
      assertEquals(0, handlers.bodyCount, "A rejected event must not reach the handlers");
      assertEquals(0, request.releaseCount, "A rejected event must not release the request");
      verify(session, never()).proceed();
      assertEquals(1, body.refCnt(), "onDrop must release the pinned buffer");
      // zero-length part: the event carries the shared empty buffer, whose release is a no-op
      assertDoesNotThrow(() -> request.onBodyPart(body, 2, 0, true));
      assertEquals(1, body.refCnt(), "The caller's buffer must not be touched");
      body.release();
   }

   @Test
   public void testFailingHandlerOnQueuedBodyPartCancelsRequest() {
      request.attach(connection);
      handlers.failWith = new RuntimeException("boom");
      ByteBuf body = newBody();
      request.onBodyPart(body, 2, 10, false);
      drainQueuedTasks();
      assertEquals(1, handlers.bodyCount);
      assertEquals(1, handlers.throwableCount, "The failure must be reported through handleThrowable");
      verify(connection).closeIfInFlight(request);
      assertEquals(1, request.releaseCount, "The cancelled request must be released");
      verify(session).proceed();
      assertEquals(1, body.refCnt(), "The event must release the buffer even when the handler failed");
      body.release();
   }

   @Test
   public void testRawSessionStopExceptionOnQueuedBodyPartCancelsRequest() {
      request.attach(connection);
      handlers.failWith = SessionStopException.INSTANCE;
      ByteBuf body = newBody();
      request.onBodyPart(body, 2, 10, false);
      drainQueuedTasks();
      assertEquals(1, handlers.bodyCount);
      assertEquals(1, handlers.throwableCount, "The request must be cancelled with the original cause");
      assertSame(SessionStopException.INSTANCE, handlers.lastThrowable);
      verify(connection).closeIfInFlight(request);
      assertEquals(1, request.releaseCount, "The cancelled request must be released");
      verify(session).proceed();
      assertEquals(1, body.refCnt(), "The event must release the buffer even when the handler threw");
      body.release();
   }

   @Test
   public void testSessionStopDuringQueuedBodyPartDoesNotCancelAgain() {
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
      ByteBuf body = newBody();
      request.onBodyPart(body, 2, 10, false);
      drainQueuedTasks();
      // the session reset already settled the request: the dispatch catch must not cancel it again
      verify(connection).closeIfInFlight(request);
      assertEquals(0, handlers.throwableCount, "A request settled by the session reset must not be cancelled again");
      assertEquals(1, request.releaseCount, "Only the session reset may release the request");
      assertFalse(request.isRunning(), "The request must stay completed after the session reset");
      verify(session, never()).proceed();
      assertEquals(1, body.refCnt(), "The event must release the buffer even when the session stopped");
      body.release();
   }

   @Test
   public void testBodyPartOnCompletedRequestIgnoredInline() {
      when(executor.inEventLoop()).thenReturn(true);
      request.setCompleted();
      ByteBuf body = newBody();
      request.onBodyPart(body, 2, 10, true);
      assertEquals(0, handlers.bodyCount, "A completed request must not receive the body part inline");
      verify(session, never()).proceed();
      assertEquals(1, body.refCnt(), "The inline dispatch must not touch the buffer's refcount");
      body.release();
   }

   @Test
   public void testSessionStopFromCancellationIsAbsorbed() {
      request.attach(connection);
      handlers.failWith = new RuntimeException("body handler failed");
      // cancel() absorbs a SessionStopException thrown by handleThrowable; the queued event
      // must not let it escape into the executor
      handlers.throwableFailsWith = SessionStopException.INSTANCE;
      ByteBuf body = newBody();
      request.onBodyPart(body, 2, 10, false);
      drainQueuedTasks();
      verify(connection).closeIfInFlight(request);
      assertEquals(1, handlers.throwableCount, "The request must be cancelled with the original cause");
      assertEquals(1, request.releaseCount, "The cancelled request must be released despite the stop");
      verify(session).proceed(); // cancel proceeds after absorbing the SessionStopException
      assertEquals(1, body.refCnt(), "The event must release the buffer despite the stop");
      body.release();
   }

   // Records what the dispatch delivered; can fail or stop the session the way a handler would.
   private class RecordingHandlers implements HttpResponseHandlers {
      int bodyCount;
      ByteBuf lastData;
      int lastOffset;
      int lastLength;
      boolean lastIsLastPart;
      int lastReaderIndex;
      int lastReadableBytes;
      String lastContent;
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
      }

      @Override
      public void handleBodyPart(HttpRequest request, ByteBuf data, int offset, int length, boolean isLastPart) {
         ++bodyCount;
         lastData = data;
         lastOffset = offset;
         lastLength = length;
         lastIsLastPart = isLastPart;
         lastReaderIndex = data.readerIndex();
         lastReadableBytes = data.readableBytes();
         lastContent = data.getCharSequence(offset, length, StandardCharsets.UTF_8).toString();
         if (stopSession) {
            session.stop();
         } else if (failWith != null) {
            throw failWith;
         }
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
