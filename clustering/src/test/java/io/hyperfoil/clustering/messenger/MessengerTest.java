package io.hyperfoil.clustering.messenger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;

import io.hyperfoil.core.util.CountDown;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.core.impl.future.FutureBase;
import io.vertx.core.internal.ContextInternal;

/**
 * Tests the confirmed-exchange request overloads every {@link Messenger} implementation inherits
 * from {@link AbstractMessenger}: the abort runs only when the exchange is not confirmed, a throw
 * from the abort is logged and never reaches the caller, and a counted exchange always releases
 * its entry. Also tests the plain {@code request(address, message)} and
 * {@code request(address, message, timeoutMs)} overloads.
 */
public class MessengerTest {
   private static final String ADDRESS = "test.address";
   private static final Object BODY = "body";

   /** One abort that ran: the exchange name and the failure cause. */
   private record Abort(String what, Throwable cause) {
   }

   @Test
   public void aConfirmedExchangeMustNotRunTheAbort() {
      List<Abort> aborts = new ArrayList<>();

      Future<Object> result = messenger(Future.succeededFuture("ok"))
            .request(ADDRESS, BODY, "the exchange", (what, cause) -> aborts.add(new Abort(what, cause)));

      assertTrue(result.succeeded(), "the caller keeps the reply");
      assertEquals("ok", result.result());
      assertTrue(aborts.isEmpty(), "a confirmed exchange must not abort");
   }

   @Test
   public void anUnconfirmedExchangeMustRunTheAbortWithTheNameAndCause() {
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
      List<Abort> aborts = new ArrayList<>();

      Future<Object> result = messenger(Future.failedFuture(timeout))
            .request(ADDRESS, BODY, "the exchange", (what, cause) -> aborts.add(new Abort(what, cause)));

      assertTrue(result.failed());
      assertSame(timeout, result.cause(), "the caller keeps the reply's own failure");
      assertEquals(List.of(new Abort("the exchange", timeout)), aborts);
   }

   @Test
   public void aDeferredFailureMustRunTheAbortWhenItSettles() {
      Promise<Object> reply = Promise.promise();
      List<Abort> aborts = new ArrayList<>();

      Future<Object> result = messenger(reply.future())
            .request(ADDRESS, BODY, "the exchange", (what, cause) -> aborts.add(new Abort(what, cause)));

      assertTrue(aborts.isEmpty(), "the abort must not run before the reply settles");
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
      reply.fail(timeout);

      assertTrue(result.failed());
      assertSame(timeout, result.cause(), "the caller keeps the reply's own failure");
      assertEquals(List.of(new Abort("the exchange", timeout)), aborts);
   }

   @Test
   public void aThrowingAbortMustNotEscapeOrChangeTheReplyFailure() {
      RuntimeException thrown = new IllegalStateException("the abort threw");
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");

      Future<Object> result = messenger(Future.failedFuture(timeout))
            .request(ADDRESS, BODY, "the exchange", (what, cause) -> {
               throw thrown;
            });

      // The throw is logged; the caller keeps the reply's own failure.
      assertTrue(result.failed());
      assertSame(timeout, result.cause());
   }

   @Test
   public void aThrowingAbortMustBeLoggedWithTheCauseAndItsOwnException() {
      RuntimeException thrown = new IllegalStateException("the abort threw");
      Error fatal = new Error("the abort died");
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
      // Other tests log to this same logger; this exchange name and the filter below keep their
      // entries out of the capture.
      String what = "the logged exchange";
      List<LogEvent> logged = new CopyOnWriteArrayList<>();

      // The entry must show the cause in the message and the abort's exception as the stack
      // trace, for both the RuntimeException that is swallowed and the Error that is rethrown.
      Logger logger = (Logger) LogManager.getLogger(AbstractMessenger.class);
      AbstractAppender appender = new AbstractAppender("messenger-test", null, null, true, Property.EMPTY_ARRAY) {
         @Override
         public void append(LogEvent event) {
            if (event.getMessage().getFormattedMessage().contains(what)) {
               logged.add(event.toImmutable());
            }
         }
      };
      appender.start();
      logger.addAppender(appender);
      try {
         messenger(Future.failedFuture(timeout))
               .request(ADDRESS, BODY, what, (w, cause) -> {
                  throw thrown;
               });
         // Without a context the rethrown Error is dropped; the log entry is all that remains.
         messenger(Future.failedFuture(timeout))
               .request(ADDRESS, BODY, what, (w, cause) -> {
                  throw fatal;
               });
      } finally {
         logger.removeAppender(appender);
         appender.stop();
      }

      assertEquals(2, logged.size(), "each throwing abort must be logged");
      for (LogEvent event : logged) {
         assertEquals(Level.ERROR, event.getLevel());
         String message = event.getMessage().getFormattedMessage();
         assertTrue(message.contains(what), "the entry must name the exchange: " + message);
         assertTrue(message.contains(timeout.toString()), "the entry must render the cause as text: " + message);
      }
      assertSame(thrown, logged.get(0).getThrown(), "the entry must attach the abort's own exception");
      assertSame(fatal, logged.get(1).getThrown(), "the entry must attach the abort's own exception");
   }

   @Test
   public void aTransportThatThrowsInsteadOfFailingTheFutureMustStillRunTheAbort() {
      // The transport's primitive throws instead of failing a future; the derived overloads must
      // still work.
      RuntimeException thrown = new IllegalStateException("no wire");
      List<Abort> aborts = new ArrayList<>();

      Future<Object> result = throwingTransport(thrown)
            .request(ADDRESS, BODY, "the exchange", (what, cause) -> aborts.add(new Abort(what, cause)));

      assertTrue(result.failed());
      assertSame(thrown, result.cause());
      assertEquals(List.of(new Abort("the exchange", thrown)), aborts,
            "the abort must still run for a message that never left");
   }

   @Test
   public void theTwoArgRequestMustCatchAThrowingTransport() {
      RuntimeException thrown = new IllegalStateException("no wire");

      // Only the three-argument request throws; the two-argument request must fail the future
      // instead of letting the throw escape.
      Future<Object> result = throwingTransport(thrown).request(ADDRESS, BODY);

      assertTrue(result.failed());
      assertSame(thrown, result.cause());
   }

   @Test
   public void aTransportReturningNullMustFailTheExchangeAndNotLeakTheEntry() {
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);
      List<Abort> aborts = new ArrayList<>();

      Future<Object> result = nullReturningTransport()
            .request(ADDRESS, BODY, "the exchange", count, (what, cause) -> aborts.add(new Abort(what, cause)));

      assertTrue(result.failed());
      assertInstanceOf(NullPointerException.class, result.cause());
      assertEquals(List.of(new Abort("the exchange", result.cause())), aborts,
            "the abort must still run for a message that never left");
      count.countDown();
      assertEquals(1, completions.get(), "the exchange must release its entry");
   }

   @Test
   public void aSpentCountMustRejectTheExchangeBeforeSending() {
      List<String> sent = new ArrayList<>();
      StubMessenger transport = new StubMessenger() {
         @Override
         public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
            sent.add("sent");
            return Future.succeededFuture();
         }
      };
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);
      count.countDown();
      assertEquals(1, completions.get(), "the count must have fired once");

      assertThrows(IllegalStateException.class,
            () -> transport.<Object> request(ADDRESS, BODY, "the exchange", count, (what, cause) -> {
            }));
      assertTrue(sent.isEmpty(), "nothing must be sent on a spent count");
   }

   @Test
   public void pendingExchangesMustKeepTheCountOpen() {
      List<Promise<Object>> replies = new ArrayList<>();
      List<Abort> aborts = new ArrayList<>();
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);
      StubMessenger transport = new StubMessenger() {
         @Override
         @SuppressWarnings("unchecked")
         public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
            Promise<Object> reply = Promise.promise();
            replies.add(reply);
            return (Future<T>) reply.future();
         }
      };

      transport.<Object> request(ADDRESS, BODY, "first", count,
            (what, cause) -> aborts.add(new Abort(what, cause)));
      transport.<Object> request(ADDRESS, BODY, "second", count,
            (what, cause) -> aborts.add(new Abort(what, cause)));

      count.countDown();
      assertEquals(0, completions.get(), "the count must stay open while exchanges are pending");

      replies.get(0).complete("ok");
      assertTrue(aborts.isEmpty(), "a confirmed exchange must not abort");
      assertEquals(0, completions.get(), "a pending exchange must hold the count open");

      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
      replies.get(1).fail(timeout);
      assertEquals(List.of(new Abort("second", timeout)), aborts);
      assertEquals(1, completions.get(), "the count completes when the last exchange settles");
   }

   @Test
   public void anErrorFromTheTransportMustNotLeakAnEntry() {
      Error thrown = new Error("no wire");
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);

      // The exchange rolls its entry back and the Error escapes; the caller's own release still
      // completes the count.
      assertSame(thrown, assertThrows(Error.class,
            () -> throwingTransport(thrown).request(ADDRESS, BODY, "the exchange", count, (what, cause) -> {
            })));
      count.countDown();
      assertEquals(1, completions.get(), "the exchange must not leak an entry");
   }

   @Test
   public void aConfirmedCountedExchangeMustNotRunTheAbortAndMustReleaseTheEntry() {
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);
      List<Abort> aborts = new ArrayList<>();

      Future<Object> result = messenger(Future.succeededFuture("ok"))
            .request(ADDRESS, BODY, "the exchange", count, (what, cause) -> aborts.add(new Abort(what, cause)));

      assertTrue(result.succeeded());
      assertTrue(aborts.isEmpty(), "a confirmed exchange must not abort");
      // The caller releases its own entry; the count completes only if the exchange released its
      // entry as well.
      count.countDown();
      assertEquals(1, completions.get(), "the exchange must release its entry");
   }

   @Test
   public void aThrowingAbortMustReleaseTheEntryAndNotEscape() {
      RuntimeException thrown = new IllegalStateException("the abort threw");
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);

      Future<Object> result = messenger(Future.failedFuture(timeout))
            .request(ADDRESS, BODY, "the exchange", count, (what, cause) -> {
               throw thrown;
            });

      // The throw is logged; the future keeps the reply's own failure and the entry is released.
      assertTrue(result.failed());
      assertSame(timeout, result.cause());
      count.countDown();
      assertEquals(1, completions.get(), "the exchange must release its entry");
   }

   @Test
   public void aThrowingAbortOnADeferredFailureMustReleaseTheEntryAndNotEscape() {
      Promise<Object> reply = Promise.promise();
      RuntimeException thrown = new IllegalStateException("the abort threw");
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);

      Future<Object> result = messenger(reply.future())
            .request(ADDRESS, BODY, "the exchange", count, (what, cause) -> {
               throw thrown;
            });

      assertFalse(result.isComplete(), "the exchange is still pending before the reply settles");
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
      reply.fail(timeout);

      // The throw is logged; the future keeps the reply's own failure and the entry is released.
      assertTrue(result.failed());
      assertSame(timeout, result.cause());
      count.countDown();
      assertEquals(1, completions.get(), "the exchange must release its entry");
   }

   @Test
   public void anErrorFromTheAbortIsRethrownAndReleasesTheEntry() {
      Error thrown = new Error("the abort threw");
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);
      List<Throwable> dropped = new ArrayList<>();

      // Without a context the rethrown Error goes to the thread's future exception handler;
      // registering one shows the Error was rethrown, not just logged.
      FutureBase.exceptionHandler(Thread.currentThread(), dropped::add);
      try {
         Future<Object> result = messenger(Future.failedFuture(timeout))
               .request(ADDRESS, BODY, "the exchange", count, (what, cause) -> {
                  throw thrown;
               });

         assertEquals(List.of(thrown), dropped, "the rethrown Error must reach the future's dispatch");
         assertTrue(result.failed());
         assertSame(timeout, result.cause());
         count.countDown();
         assertEquals(1, completions.get(), "the exchange must release its entry");
      } finally {
         FutureBase.exceptionHandler(Thread.currentThread(), null);
      }
   }

   @Test
   public void anErrorFromTheAbortOnADeferredContextlessFailureMustReleaseTheEntry() {
      Promise<Object> reply = Promise.promise();
      Error thrown = new Error("the abort threw");
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);
      List<Throwable> dropped = new ArrayList<>();

      FutureBase.exceptionHandler(Thread.currentThread(), dropped::add);
      try {
         Future<Object> result = messenger(reply.future())
               .request(ADDRESS, BODY, "the exchange", count, (what, cause) -> {
                  throw thrown;
               });

         assertFalse(result.isComplete(), "the exchange is still pending before the reply settles");
         reply.fail(timeout);

         // Same dispatch as an already-failed future, but reached while settling: the Error is
         // rethrown, not just logged, and the entry is released first.
         assertEquals(List.of(thrown), dropped, "the rethrown Error must reach the future's dispatch");
         assertTrue(result.failed());
         assertSame(timeout, result.cause());
         count.countDown();
         assertEquals(1, completions.get(), "the exchange must release its entry");
      } finally {
         FutureBase.exceptionHandler(Thread.currentThread(), null);
      }
   }

   @Test
   public void anErrorFromTheAbortOnTheUncountedExchangeMustNotEscape() {
      Error thrown = new Error("the abort threw");
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
      List<Throwable> dropped = new ArrayList<>();

      FutureBase.exceptionHandler(Thread.currentThread(), dropped::add);
      try {
         // A contextless failed future runs an onFailure handler on the caller's stack; onComplete
         // routes the rethrown Error to the future's dispatch instead of this caller.
         Future<Object> result = messenger(Future.failedFuture(timeout))
               .request(ADDRESS, BODY, "the exchange", (what, cause) -> {
                  throw thrown;
               });

         assertEquals(List.of(thrown), dropped, "the rethrown Error must reach the future's dispatch");
         assertTrue(result.failed());
         assertSame(timeout, result.cause(), "the caller keeps the reply's own failure");
      } finally {
         FutureBase.exceptionHandler(Thread.currentThread(), null);
      }
   }

   @Test
   public void anErrorFromTheAbortOnAContextfulExchangeMustReachTheContextHandler() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         // A promise on a context, like the reply futures the event bus creates in production.
         // The whole exchange runs on the context, as a verticle would: the Error the abort throws
         // must reach the context's exception handler, not be dropped like on a plain thread.
         ContextInternal context = (ContextInternal) vertx.getOrCreateContext();
         Promise<Object> reply = context.promise();
         Error thrown = new Error("the abort threw");
         ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
         AtomicInteger completions = new AtomicInteger();
         List<Throwable> reported = new ArrayList<>();
         List<Throwable> failures = new ArrayList<>();
         CountDownLatch done = new CountDownLatch(1);
         context.exceptionHandler(reported::add);

         context.runOnContext(v -> {
            CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);
            try {
               Future<Object> result = messenger(reply.future())
                     .request(ADDRESS, BODY, "the exchange", count, (what, cause) -> {
                        throw thrown;
                     });

               assertFalse(result.isComplete(), "the exchange is still pending before the reply settles");
               reply.fail(timeout);

               assertTrue(result.failed());
               assertSame(timeout, result.cause());
               count.countDown();
               assertEquals(1, completions.get(), "the exchange must release its entry");
            } catch (Throwable t) {
               failures.add(t);
            } finally {
               done.countDown();
            }
         });

         assertTrue(done.await(5, TimeUnit.SECONDS), "the exchange never ran on the context");
         if (!failures.isEmpty()) {
            fail("the exchange failed on the context", failures.get(0));
         }
         assertEquals(List.of(thrown), reported, "the rethrown Error must reach the context's handler");
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }

   @Test
   public void aTransportThatThrowsMustReleaseTheEntryAndRunTheAbort() {
      RuntimeException thrown = new IllegalStateException("no wire");
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);
      List<Abort> aborts = new ArrayList<>();

      Future<Object> result = throwingTransport(thrown)
            .request(ADDRESS, BODY, "the exchange", count, (what, cause) -> aborts.add(new Abort(what, cause)));

      assertTrue(result.failed());
      assertSame(thrown, result.cause());
      assertEquals(List.of(new Abort("the exchange", thrown)), aborts,
            "the abort must still run for a message that never left");
      count.countDown();
      assertEquals(1, completions.get(), "the exchange must release its entry");
   }

   @Test
   public void aFailureThatArrivesLaterMustRunTheAbortAndReleaseTheEntry() {
      Promise<Object> reply = Promise.promise();
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);
      List<Abort> aborts = new ArrayList<>();

      Future<Object> result = messenger(reply.future())
            .request(ADDRESS, BODY, "the exchange", count, (what, cause) -> aborts.add(new Abort(what, cause)));

      assertFalse(result.isComplete(), "the exchange is still pending before the reply settles");
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
      reply.fail(timeout);

      assertTrue(result.failed());
      assertSame(timeout, result.cause());
      assertEquals(List.of(new Abort("the exchange", timeout)), aborts);
      count.countDown();
      assertEquals(1, completions.get(), "the exchange must release its entry");
   }

   @Test
   public void theAbortMustRunBeforeTheCountCompletes() {
      Promise<Object> reply = Promise.promise();
      List<String> order = new ArrayList<>();
      List<Abort> aborts = new ArrayList<>();
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> {
         order.add("completed");
         completions.incrementAndGet();
      }, 1);

      Future<Object> result = messenger(reply.future())
            .request(ADDRESS, BODY, "the exchange", count, (what, cause) -> {
               order.add("aborted");
               aborts.add(new Abort(what, cause));
            });

      // The caller's hold is released before the reply settles, so the count can only complete
      // after the abort ran.
      count.countDown();
      assertEquals(0, completions.get(), "the count must stay open while the reply is pending");
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
      reply.fail(timeout);

      assertTrue(result.failed());
      assertSame(timeout, result.cause());
      assertEquals(List.of(new Abort("the exchange", timeout)), aborts);
      assertEquals(1, completions.get());
      assertEquals(List.of("aborted", "completed"), order,
            "the abort must run before the count completes");
   }

   @Test
   public void aDeferredSuccessMustReleaseTheEntryWhenItSettles() {
      Promise<Object> reply = Promise.promise();
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);

      Future<Object> result = messenger(reply.future())
            .request(ADDRESS, BODY, "the exchange", count, (what, cause) -> {
            });

      assertFalse(result.isComplete(), "the exchange is still pending before the reply settles");
      // The caller releases its own entry; the exchange holds its entry while the reply is pending.
      count.countDown();
      assertEquals(0, completions.get(), "the exchange must hold its entry while the reply is pending");
      reply.complete("ok");
      assertTrue(result.succeeded());
      assertEquals(1, completions.get(), "the exchange must release its entry when the reply settles");
   }

   @Test
   public void aNullWhatAbortOrCountMustFailBeforeSending() {
      List<String> sent = new ArrayList<>();
      StubMessenger transport = new StubMessenger() {
         @Override
         public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
            sent.add("sent");
            return Future.succeededFuture();
         }
      };
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);

      assertThrows(NullPointerException.class,
            () -> transport.<Object> request(ADDRESS, BODY, null, (what, cause) -> {
            }));
      assertThrows(NullPointerException.class,
            () -> transport.<Object> request(ADDRESS, BODY, "the exchange", (BiConsumer<String, Throwable>) null));
      assertThrows(NullPointerException.class,
            () -> transport.<Object> request(ADDRESS, BODY, null, count, (what, cause) -> {
            }));
      assertThrows(NullPointerException.class,
            () -> transport.<Object> request(ADDRESS, BODY, "the exchange", null, (what, cause) -> {
            }));
      assertThrows(NullPointerException.class,
            () -> transport.<Object> request(ADDRESS, BODY, "the exchange", count, null));

      assertTrue(sent.isEmpty(), "nothing must be sent when the what, the abort or the count is null");
      // A rejected exchange takes no entry: the caller's own release completes the count.
      count.countDown();
      assertEquals(1, completions.get());
   }

   @Test
   public void aNullAddressMustFailFastOnEveryOverload() {
      List<String> sent = new ArrayList<>();
      StubMessenger transport = new StubMessenger() {
         @Override
         public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
            sent.add("sent");
            return Future.succeededFuture();
         }
      };
      AtomicInteger completions = new AtomicInteger();
      CountDown count = new CountDown(nil -> completions.incrementAndGet(), 1);

      // A null address is a programming error: every overload must throw before the transport is
      // touched, not fail the returned future.
      assertThrows(NullPointerException.class, () -> transport.<Object> request(null, BODY));
      assertThrows(NullPointerException.class, () -> transport.<Object> request(null, BODY, 1234));
      assertThrows(NullPointerException.class,
            () -> transport.<Object> request(null, BODY, "the exchange", (what, cause) -> {
            }));
      assertThrows(NullPointerException.class,
            () -> transport.<Object> request(null, BODY, "the exchange", count, (what, cause) -> {
            }));

      assertTrue(sent.isEmpty(), "nothing must be sent to a null address");
      count.countDown();
      assertEquals(1, completions.get(), "a rejected exchange must not take an entry");
   }

   @Test
   public void aTransportReturningNullMustFailTheTwoArgRequest() {
      Future<Object> result = nullReturningTransport().request(ADDRESS, BODY);

      assertTrue(result.failed());
      assertInstanceOf(NullPointerException.class, result.cause());
   }

   @Test
   public void theTimeoutRequestMustDelegateTheTimeout() {
      List<Long> timeouts = new ArrayList<>();

      Future<Object> result = new StubMessenger() {
         @Override
         public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
            throw new UnsupportedOperationException("the timeout request must be used");
         }

         @Override
         @SuppressWarnings("unchecked")
         public <T> Future<T> request(String address, Object message, long timeoutMs,
               Consumer<Throwable> onFailure) {
            timeouts.add(timeoutMs);
            return (Future<T>) Future.succeededFuture("ok");
         }
      }.request(ADDRESS, BODY, 1234);

      assertTrue(result.succeeded());
      assertEquals("ok", result.result());
      assertEquals(List.of(1234L), timeouts, "the timeout must reach the transport");
   }

   @Test
   public void aNonPositiveTimeoutMustBeRejectedBeforeSending() {
      List<String> sent = new ArrayList<>();
      StubMessenger transport = new StubMessenger() {
         @Override
         public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
            throw new UnsupportedOperationException("the timeout request must be used");
         }

         @Override
         public <T> Future<T> request(String address, Object message, long timeoutMs,
               Consumer<Throwable> onFailure) {
            sent.add("sent");
            return Future.succeededFuture();
         }
      };

      IllegalArgumentException zero = assertThrows(IllegalArgumentException.class,
            () -> transport.<Object> request(ADDRESS, BODY, 0));
      assertEquals("Timeout must be positive: 0", zero.getMessage());
      IllegalArgumentException negative = assertThrows(IllegalArgumentException.class,
            () -> transport.<Object> request(ADDRESS, BODY, -1));
      assertEquals("Timeout must be positive: -1", negative.getMessage());
      assertTrue(sent.isEmpty(), "nothing must be sent for a non-positive timeout");
   }

   @Test
   public void theTimeoutRequestMustCatchAThrowingTransport() {
      RuntimeException thrown = new IllegalStateException("no wire");

      Future<Object> result = timeoutThrowing(thrown).request(ADDRESS, BODY, 1234);

      assertTrue(result.failed());
      assertSame(thrown, result.cause());
   }

   @Test
   public void anErrorFromTheTransportMustEscapeTheTimeoutRequest() {
      Error thrown = new Error("no wire");

      // Same rule as the plain request overloads: an Error is not wrapped into a failed future.
      assertSame(thrown, assertThrows(Error.class,
            () -> timeoutThrowing(thrown).<Object> request(ADDRESS, BODY, 1234)));
   }

   @Test
   public void aNullReplyFromTheTimeoutRequestMustFail() {
      Future<Object> result = timeoutNullReturning().request(ADDRESS, BODY, 1234);

      assertTrue(result.failed());
      assertInstanceOf(NullPointerException.class, result.cause());
      assertEquals("request returned null", result.cause().getMessage());
   }

   /** A transport where only the request methods matter; the rest does nothing. */
   private abstract static class StubMessenger extends AbstractMessenger {
      @Override
      public void send(String address, Object message, Consumer<Throwable> onFailure) {
      }

      @Override
      public void publish(String address, Object message, Consumer<Throwable> onFailure) {
      }

      @Override
      public <T> Future<T> request(String address, Object message, long timeoutMs,
            Consumer<Throwable> onFailure) {
         return request(address, message, onFailure);
      }

      @Override
      public Subscription onMessage(String address, Consumer<IncomingMessage> handler) {
         throw new UnsupportedOperationException();
      }

      @Override
      public void onNodeLeft(Consumer<String> handler) {
      }

      @Override
      public String nodeId() {
         return "test";
      }

      @Override
      public boolean canReach(String nodeId) {
         return true;
      }
   }

   /** Every request settles as the given future. */
   @SuppressWarnings("unchecked")
   private static Messenger messenger(Future<Object> reply) {
      return new StubMessenger() {
         @Override
         public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
            return (Future<T>) reply;
         }
      };
   }

   /** The request primitive throws instead of failing a future. */
   private static Messenger throwingTransport(Throwable thrown) {
      return new StubMessenger() {
         @Override
         public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
            throwAsUnchecked(thrown);
            return null;
         }
      };
   }

   /** The three-argument request returns null. */
   private static Messenger nullReturningTransport() {
      return new StubMessenger() {
         @Override
         public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
            return null;
         }
      };
   }

   /** The timeout request throws instead of failing a future. */
   private static Messenger timeoutThrowing(Throwable thrown) {
      return new StubMessenger() {
         @Override
         public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
            throw new UnsupportedOperationException("the timeout request must be used");
         }

         @Override
         public <T> Future<T> request(String address, Object message, long timeoutMs,
               Consumer<Throwable> onFailure) {
            throwAsUnchecked(thrown);
            return null;
         }
      };
   }

   /** The timeout request returns null. */
   private static Messenger timeoutNullReturning() {
      return new StubMessenger() {
         @Override
         public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
            throw new UnsupportedOperationException("the timeout request must be used");
         }

         @Override
         public <T> Future<T> request(String address, Object message, long timeoutMs,
               Consumer<Throwable> onFailure) {
            return null;
         }
      };
   }

   /** Throws the given Throwable without declaring it. */
   private static void throwAsUnchecked(Throwable thrown) {
      if (thrown instanceof RuntimeException runtimeException) {
         throw runtimeException;
      }
      throw (Error) thrown;
   }
}
