package io.hyperfoil.core.impl;

import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.util.concurrent.EventExecutor;

/**
 * Runs tasks on a Netty event loop: inline when the caller is already on that loop,
 * queued on it otherwise.
 */
public final class EventLoops {
   private static final Logger log = LogManager.getLogger(EventLoops.class);

   private EventLoops() {
   }

   /**
    * Runs the task on the executor's event loop: inline when the caller is already on that
    * loop, queued on it otherwise. The argument is passed to the task at invocation time, so
    * the task can be allocated once and cached by the caller; only the queued path builds a
    * per-call lambda. The task may be dropped: a shutting-down executor (benchmark teardown)
    * rejects it, and any other rejection is logged as a warning. The task must therefore be
    * safe to drop without cleanup.
    */
   public static <T> void run(EventExecutor executor, T arg, Consumer<T> task) {
      if (executor.inEventLoop()) {
         task.accept(arg);
      } else {
         try {
            executor.execute(() -> task.accept(arg));
         } catch (RejectedExecutionException e) {
            rejected(executor, e);
         }
      }
   }

   /**
    * Queues the task on the executor's event loop. Unlike {@link #run}, this method does not
    * run the task inline: the caller checks the calling thread itself, and creates the task
    * only when it must be queued. The executor may reject the task, e.g. when it shuts down
    * during benchmark teardown. A rejection is logged as a warning, or only at trace level
    * during shutdown. Then {@link Droppable#onDrop} runs on the calling thread and releases
    * what the task holds.
    */
   public static void runQueued(EventExecutor executor, Droppable task) {
      try {
         executor.execute(task);
      } catch (RejectedExecutionException e) {
         rejected(executor, e);
         task.onDrop();
      }
   }

   private static void rejected(EventExecutor executor, RejectedExecutionException e) {
      if (executor.isShuttingDown()) {
         if (log.isTraceEnabled()) {
            log.trace("Skipping task on the shutting down event loop {}", executor);
         }
      } else {
         log.warn("Failed to schedule task on event loop {}", executor, e);
      }
   }

   /**
    * A task for {@link #runQueued}. It carries the data it needs to run later, so queuing it
    * does not create a new lambda.
    */
   public interface Droppable extends Runnable {
      /**
       * Releases what the task holds. Runs on the thread that called {@link #runQueued},
       * when the executor rejected the task and the task will never run.
       */
      void onDrop();
   }
}
