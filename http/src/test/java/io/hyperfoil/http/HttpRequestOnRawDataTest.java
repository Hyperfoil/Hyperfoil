package io.hyperfoil.http;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import java.util.concurrent.atomic.AtomicReference;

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
import io.netty.buffer.WrappedByteBuf;
import io.netty.util.concurrent.EventExecutor;

/**
 * Tests the dispatch contract of {@code HttpRequest#onRawData}: the handlers run inline when
 * the caller is on the session's executor, queued on it otherwise - and the queued event is
 * dropped when the request completes or the executor rejects it before the event runs. The
 * queued event owns a private copy of the dispatched bytes; every path - delivered, dropped,
 * rejected, failed - must release that copy. The copy's contents against a buffer the
 * connection keeps reusing are covered by {@link HttpRequestDispatchTest} on a real executor.
 */
public class HttpRequestOnRawDataTest {
   private final EventExecutor executor = mock(EventExecutor.class);
   private final Session session = mock(Session.class);
   private final HttpConnection connection = mock(HttpConnection.class);
   private final List<Runnable> queuedTasks = new ArrayList<>();
   private final RecordingHandlers handlers = new RecordingHandlers();
   private CountingRequest request;

   // The buffer the tests dispatch: the raw range is [2, 12) "0123456789", with the
   // readerIndex at 2 like Http2RawResponseHandler handing out a slice of a reused buffer.
   private static ByteBuf newData() {
      ByteBuf data = Unpooled.buffer(16);
      data.writeCharSequence("--0123456789", StandardCharsets.UTF_8);
      data.readerIndex(2);
      return data;
   }

   // onRawData copies the dispatched range; the wrapper records the copy so the tests can
   // check that the event releases it.
   private static ByteBuf newCopyRecordingBuffer(AtomicReference<ByteBuf> lastCopy) {
      return new WrappedByteBuf(newData()) {
         @Override
         public ByteBuf copy(int index, int length) {
            ByteBuf copy = super.copy(index, length);
            lastCopy.set(copy);
            return copy;
         }
      };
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
   public void testRawDataRunsInlineOnSessionExecutor() {
      when(executor.inEventLoop()).thenReturn(true);
      ByteBuf data = newData();
      request.onRawData(data, false);
      assertEquals(1, handlers.rawCount, "The raw data must reach the handlers synchronously");
      assertSame(data, handlers.lastData, "The inline path passes the original buffer, not a copy");
      assertEquals(2, handlers.lastOffset, "The inline path reports the buffer's readerIndex as the offset");
      assertEquals(10, handlers.lastLength);
      assertFalse(handlers.lastIsLastPart);
      assertEquals("0123456789", handlers.lastContent, "The handler must see the bytes readable at dispatch");
      verify(session).proceed();
      assertEquals(0, request.releaseCount, "Dispatching the raw data must not release the request");
      assertEquals(0, queuedTasks.size(), "Nothing must be queued on the session executor");
      assertEquals(1, data.refCnt(), "The inline dispatch must not touch the buffer's refcount");
      data.release();
   }

   @Test
   public void testRawDataQueuedOffSessionExecutor() {
      // the mock executor reports inEventLoop() == false by default
      AtomicReference<ByteBuf> copyRef = new AtomicReference<>();
      ByteBuf data = newCopyRecordingBuffer(copyRef);
      request.onRawData(data, true);
      assertEquals(0, handlers.rawCount, "Off the session executor the handlers must not run inline");
      assertEquals(1, queuedTasks.size(), "The event must be queued on the session executor");
      assertEquals(1, data.refCnt(), "The queued event copies the bytes, so it must not pin the caller's buffer");
      drainQueuedTasks();
      assertEquals(1, handlers.rawCount, "The queued event must reach the handlers");
      assertNotSame(data, handlers.lastData, "The queued event delivers a copy, not the original buffer");
      assertEquals(0, handlers.lastOffset, "The copy owns the range: the handler sees offset 0");
      assertEquals(0, handlers.lastReaderIndex, "The copy starts with its own readerIndex at 0");
      assertEquals(10, handlers.lastReadableBytes, "The copy exposes exactly the dispatched length");
      assertEquals("0123456789", handlers.lastContent, "The copy must hold the bytes as they were at dispatch");
      assertTrue(handlers.lastIsLastPart);
      verify(session).proceed();
      assertEquals(0, copyRef.get().refCnt(), "The event must release the copy after the handler completes");
      assertEquals(1, data.refCnt(), "The caller's buffer must stay untouched");
      data.release();
   }

   @Test
   public void testZeroLengthRawDataQueuedUsesEmptyBuffer() {
      ByteBuf data = newData();
      data.readerIndex(data.writerIndex());
      request.onRawData(data, true);
      assertEquals(1, queuedTasks.size(), "The event must be queued on the session executor");
      assertEquals(1, data.refCnt(), "A zero-length dispatch must not copy or pin the caller's buffer");
      drainQueuedTasks();
      assertEquals(1, handlers.rawCount, "The queued event must reach the handlers");
      assertSame(Unpooled.EMPTY_BUFFER, handlers.lastData,
            "A zero-length raw data is delivered as the shared empty buffer");
      assertEquals(0, handlers.lastLength);
      assertTrue(handlers.lastIsLastPart);
      verify(session).proceed();
      assertEquals(1, data.refCnt(), "The caller's buffer must stay untouched");
      data.release();
   }

   @Test
   public void testQueuedRawDataDroppedAfterRequestCompleted() {
      AtomicReference<ByteBuf> copyRef = new AtomicReference<>();
      ByteBuf data = newCopyRecordingBuffer(copyRef);
      request.onRawData(data, true);
      // e.g. the request timed out between dispatching the event and running it
      request.setCompleted();
      drainQueuedTasks();
      assertEquals(0, handlers.rawCount, "A stale event must not reach the handlers");
      assertEquals(0, request.releaseCount, "A stale event must not release the request");
      verify(session, never()).proceed();
      assertEquals(0, copyRef.get().refCnt(), "The dropped event must still release the copy it pinned");
      assertEquals(1, data.refCnt(), "The caller's buffer must stay untouched");
      data.release();
   }

   @Test
   public void testQueuedRawDataDroppedWhenExecutorRejects() {
      when(executor.isShuttingDown()).thenReturn(true);
      doThrow(new RejectedExecutionException()).when(executor).execute(any(Runnable.class));
      AtomicReference<ByteBuf> copyRef = new AtomicReference<>();
      ByteBuf data = newCopyRecordingBuffer(copyRef);
      assertDoesNotThrow(() -> request.onRawData(data, false),
            "A rejected dispatch must not propagate to the connection's event loop");
      assertEquals(0, handlers.rawCount, "A rejected event must not reach the handlers");
      assertEquals(0, request.releaseCount, "A rejected event must not release the request");
      verify(session, never()).proceed();
      assertEquals(0, copyRef.get().refCnt(), "onDrop must release the copy the event pinned");
      assertEquals(1, data.refCnt(), "The caller's buffer must stay untouched");
      data.release();
   }

   @Test
   public void testContractViolationOnQueuedRawDataCancelsRequest() {
      request.attach(connection);
      handlers.advanceReaderIndex = true;
      AtomicReference<ByteBuf> copyRef = new AtomicReference<>();
      ByteBuf data = newCopyRecordingBuffer(copyRef);
      request.onRawData(data, false);
      drainQueuedTasks();
      assertEquals(1, handlers.rawCount);
      verify(connection).closeIfInFlight(request);
      assertEquals(1, request.releaseCount, "The cancelled request must be released");
      // the session continues once, from cancel: the contract check must fail the dispatch
      // before its own continuation
      verify(session).proceed();
      assertEquals(0, copyRef.get().refCnt(), "The event must release the copy even when the handler failed");
      assertEquals(1, data.refCnt(), "The caller's buffer must stay untouched");
      data.release();
   }

   @Test
   public void testInlineContractViolationFailsBeforeProceed() {
      when(executor.inEventLoop()).thenReturn(true);
      handlers.advanceReaderIndex = true;
      ByteBuf data = newData();
      assertThrows(IllegalStateException.class, () -> request.onRawData(data, false));
      // the violation must fail the dispatch before it continues the session: the pipeline
      // teardown cancels the request and continues the session from there
      verify(session, never()).proceed();
      assertEquals(1, data.refCnt(), "The inline dispatch must not touch the buffer's refcount");
      data.release();
   }

   @Test
   public void testRawDataOnCompletedRequestIgnoredInline() {
      when(executor.inEventLoop()).thenReturn(true);
      request.setCompleted();
      ByteBuf data = newData();
      request.onRawData(data, true);
      assertEquals(0, handlers.rawCount, "A completed request must not receive the raw data inline");
      verify(session, never()).proceed();
      assertEquals(1, data.refCnt(), "The inline dispatch must not touch the buffer's refcount");
      data.release();
   }

   // Records what the dispatch delivered; can break the invocation contract the way a
   // misbehaving handler would.
   private class RecordingHandlers implements HttpResponseHandlers {
      int rawCount;
      ByteBuf lastData;
      int lastOffset;
      int lastLength;
      boolean lastIsLastPart;
      int lastReaderIndex;
      int lastReadableBytes;
      String lastContent;
      boolean advanceReaderIndex;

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

      @Override
      public void handleRawResponse(HttpRequest request, ByteBuf data, int offset, int length, boolean isLastPart) {
         ++rawCount;
         lastData = data;
         lastOffset = offset;
         lastLength = length;
         lastIsLastPart = isLastPart;
         lastReaderIndex = data.readerIndex();
         lastReadableBytes = data.readableBytes();
         lastContent = data.getCharSequence(offset, length, StandardCharsets.UTF_8).toString();
         if (advanceReaderIndex) {
            // a handler must not touch the buffer indices: break the invocation contract
            data.readerIndex(data.readerIndex() + 1);
         }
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
