package io.hyperfoil.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.http.api.HttpRequest;
import io.netty.util.concurrent.EventExecutor;

/**
 * Tests the dispatch contract of {@code HttpRequest#onProceed}: the continuation runs inline
 * when the caller is on the session's executor, queued on it otherwise - and the queued
 * continuation is dropped when the request completes before it runs. The dropped continuation
 * must not release the request: the code that completed the request releases it.
 */
public class HttpRequestOnProceedTest {
   private final EventExecutor executor = mock(EventExecutor.class);
   private final Session session = mock(Session.class);
   private final List<Runnable> queuedTasks = new ArrayList<>();
   private CountingRequest request;

   @BeforeEach
   public void init() {
      when(session.executor()).thenReturn(executor);
      doAnswer(invocation -> queuedTasks.add(invocation.getArgument(0))).when(executor).execute(any(Runnable.class));
      request = new CountingRequest(session);
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
   }

   @Test
   public void testProceedRunsInlineOnSessionExecutor() {
      when(executor.inEventLoop()).thenReturn(true);
      request.onProceed();
      verify(session).proceed();
      assertEquals(0, queuedTasks.size(), "Nothing must be queued on the session executor");
      assertEquals(0, request.releaseCount, "Dispatching the continuation must not release the request");
   }

   @Test
   public void testProceedQueuedOffSessionExecutor() {
      // the mock executor reports inEventLoop() == false by default: the calling thread
      // plays the connection's event loop, distinct from the session's executor
      request.onProceed();
      verify(session, never()).proceed();
      assertEquals(1, queuedTasks.size(), "The continuation must be queued on the session executor");
      queuedTasks.get(0).run();
      verify(session).proceed();
      assertEquals(0, request.releaseCount, "The continuation must not release the request");
   }

   @Test
   public void testQueuedProceedDroppedAfterRequestCompleted() {
      request.onProceed();
      // e.g. the request timed out between dispatching the continuation and running it
      request.setCompleted();
      queuedTasks.get(0).run();
      verify(session, never()).proceed();
      assertEquals(0, request.releaseCount,
            "A stale continuation must not release the request: the code that completed the request releases it");
   }

   @Test
   public void testQueuedProceedDroppedAfterTimeoutCompletedAndReleasedRequest() {
      // The timeout path (Request.call -> connection.close -> request.cancel) completes and
      // releases the request on the session executor before the queued continuation runs.
      request.onProceed();
      request.setCompleted();
      request.release();
      queuedTasks.get(0).run();
      verify(session, never()).proceed();
      assertEquals(1, request.releaseCount, "Only the timeout path may release the request");
   }

   @Test
   public void testQueuedProceedDroppedWhenExecutorRejects() {
      when(executor.isShuttingDown()).thenReturn(true);
      doThrow(new RejectedExecutionException()).when(executor).execute(any(Runnable.class));
      request.onProceed();
      verify(session, never()).proceed();
      assertEquals(0, request.releaseCount, "A rejected continuation must not release the request");
   }

   @Test
   public void testProceedOnCompletedRequestIgnoredInline() {
      when(executor.inEventLoop()).thenReturn(true);
      request.setCompleted();
      request.onProceed();
      verify(session, never()).proceed();
      assertEquals(0, request.releaseCount, "A completed request must not be released by the continuation");
   }

   // release() counts instead of returning the request to a pool: the test owns the lifecycle.
   // It still sets the request idle, as the real release does through the pool.
   private static class CountingRequest extends HttpRequest {
      int releaseCount;

      CountingRequest(Session session) {
         super(session, false);
      }

      @Override
      public void release() {
         ++releaseCount;
         setIdle();
      }
   }
}
