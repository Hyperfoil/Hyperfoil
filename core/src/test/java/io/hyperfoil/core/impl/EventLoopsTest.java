package io.hyperfoil.core.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.netty.util.concurrent.EventExecutor;

/**
 * Tests the dispatch contract of {@code EventLoops#run}: inline execution on the event loop,
 * queued execution off it, and dropping the task (without throwing) when the executor
 * rejects it.
 */
public class EventLoopsTest {

   @Test
   public void testRunsTaskInlineOnEventLoop() {
      EventExecutor executor = mock(EventExecutor.class);
      when(executor.inEventLoop()).thenReturn(true);
      AtomicInteger runs = new AtomicInteger();
      EventLoops.run(executor, "arg", arg -> runs.incrementAndGet());
      assertEquals(1, runs.get(), "The task must run synchronously on the event loop");
   }

   @Test
   public void testQueuesTaskOffEventLoop() {
      EventExecutor executor = mock(EventExecutor.class);
      List<Runnable> queued = new ArrayList<>();
      doAnswer(invocation -> queued.add(invocation.getArgument(0))).when(executor).execute(any(Runnable.class));
      AtomicInteger runs = new AtomicInteger();
      EventLoops.run(executor, "arg", arg -> {
         assertEquals("arg", arg, "The task must receive the argument at invocation time");
         runs.incrementAndGet();
      });
      assertEquals(0, runs.get(), "Off the event loop the task must not run inline");
      assertEquals(1, queued.size(), "The task must be queued on the executor");
      queued.get(0).run();
      assertEquals(1, runs.get(), "The queued task must run with the argument");
   }

   /**
    * A rejection while the executor is still running is not something Netty's unbounded
    * task queues produce, so a mock stands in. The branch must log a warning and swallow
    * the rejection: the task is dropped and nothing escapes the call.
    */
   @Test
   public void testWarnsAndDropsTaskWhenLiveExecutorRejects() {
      EventExecutor executor = mock(EventExecutor.class);
      when(executor.isShuttingDown()).thenReturn(false);
      doThrow(new RejectedExecutionException()).when(executor).execute(any(Runnable.class));
      AtomicInteger runs = new AtomicInteger();
      EventLoops.run(executor, "arg", arg -> runs.incrementAndGet());
      assertEquals(0, runs.get(), "The rejected task must be dropped, not run");
      verify(executor).isShuttingDown();
   }

   @Test
   public void testDropsTaskWhenExecutorShutsDown() {
      EventExecutor executor = mock(EventExecutor.class);
      when(executor.isShuttingDown()).thenReturn(true);
      doThrow(new RejectedExecutionException()).when(executor).execute(any(Runnable.class));
      AtomicInteger runs = new AtomicInteger();
      EventLoops.run(executor, "arg", arg -> runs.incrementAndGet());
      assertEquals(0, runs.get(), "The task must be dropped, not run");
      verify(executor).isShuttingDown();
   }
}
