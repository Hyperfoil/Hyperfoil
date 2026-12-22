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
import io.netty.util.concurrent.EventExecutor;

/**
 * Tests the dispatch contract of {@code HttpRequest#onStatus}: the handlers run inline when the
 * caller is on the session's executor, queued on it otherwise - and the queued event is dropped
 * when the request completes or the executor rejects it before the event runs.
 */
public class HttpRequestOnStatusTest {
   private static final int STATUS = 200;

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

   @Test
   public void testStatusRunsInlineOnSessionExecutor() {
      when(executor.inEventLoop()).thenReturn(true);
      request.onStatus(STATUS, "OK");
      assertEquals(1, handlers.statusCount, "The status must reach the handlers synchronously");
      assertEquals(STATUS, handlers.lastStatus);
      assertEquals("OK", handlers.lastReason);
      verify(session).proceed();
      assertEquals(0, request.releaseCount, "Dispatching the status must not release the request");
      assertEquals(0, queuedTasks.size(), "Nothing must be queued on the session executor");
   }

   @Test
   public void testStatusQueuedOffSessionExecutor() {
      // the mock executor reports inEventLoop() == false by default
      request.onStatus(STATUS, "OK");
      assertEquals(0, handlers.statusCount, "Off the session executor the handlers must not run inline");
      assertEquals(1, queuedTasks.size(), "The event must be queued on the session executor");
      queuedTasks.get(0).run();
      assertEquals(1, handlers.statusCount, "The queued event must reach the handlers");
      assertEquals(STATUS, handlers.lastStatus);
      assertEquals("OK", handlers.lastReason, "The queued event must preserve the status reason");
      verify(session).proceed();
   }

   @Test
   public void testQueuedStatusDroppedAfterRequestCompleted() {
      request.onStatus(STATUS, null);
      // e.g. the request timed out between dispatching the event and running it
      request.setCompleted();
      queuedTasks.get(0).run();
      assertEquals(0, handlers.statusCount, "A stale event must not reach the handlers");
      assertEquals(0, request.releaseCount, "A stale event must not release the request");
      verify(session, never()).proceed();
   }

   @Test
   public void testQueuedStatusDroppedWhenExecutorRejects() {
      when(executor.isShuttingDown()).thenReturn(true);
      doThrow(new RejectedExecutionException()).when(executor).execute(any(Runnable.class));
      request.onStatus(STATUS, null);
      assertEquals(0, handlers.statusCount, "A rejected event must not reach the handlers");
      assertEquals(0, request.releaseCount, "A rejected event must not release the request");
      verify(session, never()).proceed();
   }

   @Test
   public void testFailingHandlerOnQueuedStatusCancelsRequest() {
      request.attach(connection);
      handlers.failWith = new RuntimeException("boom");
      request.onStatus(STATUS, null);
      queuedTasks.get(0).run();
      assertEquals(1, handlers.statusCount);
      assertEquals(1, handlers.throwableCount, "The failure must be reported through handleThrowable");
      verify(connection).closeIfInFlight(request);
      assertEquals(1, request.releaseCount, "The cancelled request must be released");
      verify(session).proceed();
   }

   @Test
   public void testRawSessionStopExceptionOnQueuedStatusCancelsRequest() {
      request.attach(connection);
      handlers.failWith = SessionStopException.INSTANCE;
      request.onStatus(STATUS, null);
      queuedTasks.get(0).run();
      assertEquals(1, handlers.statusCount);
      assertEquals(1, handlers.throwableCount, "The request must be cancelled with the original cause");
      assertSame(SessionStopException.INSTANCE, handlers.lastThrowable);
      verify(connection).closeIfInFlight(request);
      assertEquals(1, request.releaseCount, "The cancelled request must be released");
      verify(session).proceed();
   }

   @Test
   public void testSessionStopDuringQueuedStatusDoesNotCancelAgain() {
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
      request.onStatus(STATUS, null);
      queuedTasks.get(0).run();
      // the session reset already settled the request: the dispatch catch must not cancel it again
      verify(connection).closeIfInFlight(request);
      assertEquals(0, handlers.throwableCount, "A request settled by the session reset must not be cancelled again");
      assertEquals(1, request.releaseCount, "Only the session reset may release the request");
      assertFalse(request.isRunning(), "The request must stay completed after the session reset");
      verify(session, never()).proceed();
   }

   @Test
   public void testStatusOnCompletedRequestIgnoredInline() {
      when(executor.inEventLoop()).thenReturn(true);
      request.setCompleted();
      request.onStatus(STATUS, null);
      assertEquals(0, handlers.statusCount, "A completed request must not receive the status inline");
      verify(session, never()).proceed();
   }

   @Test
   public void testSessionStopFromCancellationIsAbsorbed() {
      request.attach(connection);
      handlers.failWith = new RuntimeException("status handler failed");
      // cancel() absorbs a SessionStopException thrown by handleThrowable; the queued event
      // must not let it escape into the executor
      handlers.throwableFailsWith = SessionStopException.INSTANCE;
      request.onStatus(STATUS, null);
      queuedTasks.get(0).run();
      verify(connection).closeIfInFlight(request);
      assertEquals(1, handlers.throwableCount, "The request must be cancelled with the original cause");
      assertEquals(1, request.releaseCount, "The cancelled request must be released despite the stop");
      verify(session).proceed(); // cancel proceeds after absorbing the SessionStopException
   }

   // Records what the dispatch delivered; can fail or stop the session the way a handler would.
   private class RecordingHandlers implements HttpResponseHandlers {
      int statusCount;
      int lastStatus;
      String lastReason;
      int throwableCount;
      Throwable lastThrowable;
      RuntimeException failWith;
      RuntimeException throwableFailsWith;
      boolean stopSession;

      @Override
      public void handleStatus(HttpRequest request, int status, String reason) {
         ++statusCount;
         lastStatus = status;
         lastReason = reason;
         if (stopSession) {
            session.stop();
         } else if (failWith != null) {
            throw failWith;
         }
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
