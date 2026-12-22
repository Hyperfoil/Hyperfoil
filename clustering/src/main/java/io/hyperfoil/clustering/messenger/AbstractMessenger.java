package io.hyperfoil.clustering.messenger;

import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.hyperfoil.core.util.CountDown;
import io.vertx.core.Future;

/**
 * Request overloads shared by every {@link Messenger} implementation, built only on the primitive
 * request methods. The confirmed exchanges run the abort when the recipient does not confirm the
 * message. If the transport throws or returns null, the returned future fails instead. A throw
 * from the abort is logged with the failure that caused it and never reaches the caller.
 */
public abstract class AbstractMessenger implements Messenger {
   private static final Logger log = LogManager.getLogger(AbstractMessenger.class);
   private static final Consumer<Throwable> NO_OP = e -> {
   };

   @Override
   public final <T> Future<T> request(String address, Object message) {
      Objects.requireNonNull(address, "address");
      try {
         return Objects.requireNonNull(request(address, message, NO_OP), "request returned null");
      } catch (RuntimeException e) {
         return Future.failedFuture(e);
      }
   }

   @Override
   public final <T> Future<T> request(String address, Object message, long timeoutMs) {
      Objects.requireNonNull(address, "address");
      if (timeoutMs < 1) {
         // Checked before the try block: this exception must not become a failed future.
         throw new IllegalArgumentException("Timeout must be positive: " + timeoutMs);
      }
      try {
         return Objects.requireNonNull(request(address, message, timeoutMs, NO_OP), "request returned null");
      } catch (RuntimeException e) {
         return Future.failedFuture(e);
      }
   }

   @Override
   public final <T> Future<T> request(String address, Object message, String what, BiConsumer<String, Throwable> abort) {
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(what, "what");
      Objects.requireNonNull(abort, "abort");
      Future<T> reply = request(address, message);
      // onComplete, not onFailure: without a context, a failed future runs onFailure handlers on
      // the caller's stack, and an Error thrown by the abort would escape to the caller.
      reply.onComplete(ar -> {
         if (ar.failed()) {
            runAbort(what, ar.cause(), abort);
         }
      });
      return reply;
   }

   @Override
   public final <T> Future<T> request(String address, Object message, String what, CountDown countDown,
         BiConsumer<String, Throwable> abort) {
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(what, "what");
      Objects.requireNonNull(countDown, "countDown");
      Objects.requireNonNull(abort, "abort");
      // The entry is taken before the request, so a spent count rejects the exchange before
      // sending. The catch rolls the entry back when the request throws.
      countDown.increment();
      Future<T> reply;
      try {
         reply = request(address, message);
      } catch (Throwable t) {
         // Nothing was sent; give the entry back.
         countDown.countDown();
         throw t;
      }
      reply.onComplete(ar -> {
         try {
            if (ar.failed()) {
               runAbort(what, ar.cause(), abort);
            }
         } finally {
            countDown.countDown();
         }
      });
      return reply;
   }

   /**
    * Runs the abort. A throw from the abort is logged with the failure that caused it: the log
    * message names the cause, the stack trace is the abort's own exception. The caller keeps the
    * cause on the returned future. A RuntimeException is swallowed; an Error is rethrown after
    * logging, so the future's dispatch can report it.
    */
   private void runAbort(String what, Throwable cause, BiConsumer<String, Throwable> abort) {
      try {
         abort.accept(what, cause);
      } catch (RuntimeException e) {
         log.error("The abort for {} threw while handling: {}", what, cause, e);
      } catch (Error e) {
         log.error("The abort for {} threw while handling: {}", what, cause, e);
         throw e;
      }
   }
}
