package io.hyperfoil.clustering.messenger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.NotSerializableException;
import java.io.UncheckedIOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.EventBus;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.core.internal.VertxInternal;

/**
 * Pins the {@link EventBusMessenger} contract: a message that cannot be put on the wire must be handed to the
 * caller instead of escaping, and the three request outcomes must stay distinguishable - the reply value, a
 * remote rejection ({@link RemoteFailureException}) and anything else (a failure on this node).
 */
public class EventBusMessengerTest {
   private static final String ADDRESS = "test.address";
   private static final Object BODY = "body";

   /** The failure the codec raises for an unserializable body. */
   private static UncheckedIOException encodeFailure() {
      return new UncheckedIOException("Cannot serialize", new NotSerializableException("java.lang.Object"));
   }

   private static EventBusMessenger messenger(EventBus eb) {
      Vertx vertx = mock(Vertx.class);
      doReturn(eb).when(vertx).eventBus();
      return new EventBusMessenger(vertx);
   }

   @Test
   public void aClusteredVertxWithoutAClusterManagerMustBehaveLikeALocalOne() {
      // A partial or mocked clustered instance may claim to be clustered without exposing a cluster
      // manager; all cluster queries must fall back to local semantics instead of throwing.
      VertxInternal vertx = mock(VertxInternal.class);
      doReturn(true).when(vertx).isClustered();

      EventBusMessenger messenger = new EventBusMessenger(vertx);

      assertEquals("in-vm", messenger.nodeId());
      assertTrue(messenger.canReach("any-node"), "without a manager there is no cluster to be out of");
      messenger.onNodeLeft(nodeId -> {
         // must be a no-op, not a registration on a missing manager
      });
   }

   @Test
   public void requestShouldReportAnEncodingFailureAsAFailedFutureAndToTheHandler() {
      EventBus eb = mock(EventBus.class);
      UncheckedIOException failure = encodeFailure();
      doThrow(failure).when(eb).request(ADDRESS, BODY);

      AtomicReference<Throwable> reported = new AtomicReference<>();
      Future<Object> result = messenger(eb).request(ADDRESS, BODY, reported::set);

      assertTrue(result.failed(), "an encoding failure must arrive as a failed future, not as a throw");
      assertSame(failure, result.cause());
      assertSame(failure, reported.get(), "the caller must be told which message was lost");
   }

   @Test
   public void requestShouldLeaveTheHandlerAloneWhenEncodingSucceeds() {
      EventBus eb = mock(EventBus.class);
      Message<Object> message = mock(Message.class);
      doReturn("ok").when(message).body();
      doReturn(Future.succeededFuture(message)).when(eb).request(ADDRESS, BODY);
      AtomicReference<Throwable> reported = new AtomicReference<>();

      Future<Object> result = messenger(eb).request(ADDRESS, BODY, reported::set);

      assertTrue(result.succeeded());
      assertNull(reported.get(), "a healthy send must not look like a lost message");
   }

   @Test
   public void requestWithTimeoutShouldForwardTheOptionsAndStillCatchAnEncodingFailure() {
      EventBus eb = mock(EventBus.class);
      UncheckedIOException failure = encodeFailure();
      doThrow(failure).when(eb).request(anyString(), any(), any(DeliveryOptions.class));

      Future<Object> result = messenger(eb).request(ADDRESS, BODY, 1234);

      assertTrue(result.failed());
      assertSame(failure, result.cause());
      ArgumentCaptor<DeliveryOptions> options = ArgumentCaptor.forClass(DeliveryOptions.class);
      verify(eb).request(eq(ADDRESS), eq(BODY), options.capture());
      assertEquals(1234L, options.getValue().getSendTimeout(), "the timeout must reach the transport");
   }

   @Test
   public void requestWithoutTimeoutShouldUseTheDefaultTwoArgumentSend() {
      EventBus eb = mock(EventBus.class);
      Message<Object> message = mock(Message.class);
      doReturn("ok").when(message).body();
      doReturn(Future.succeededFuture(message)).when(eb).request(ADDRESS, BODY);

      Future<Object> result = messenger(eb).request(ADDRESS, BODY);

      assertTrue(result.succeeded());
      verify(eb).request(ADDRESS, BODY);
      verify(eb, never()).request(anyString(), any(), any(DeliveryOptions.class));
   }

   @Test
   public void requestShouldDeliverTheReplyValue() {
      EventBus eb = mock(EventBus.class);
      Message<Object> message = mock(Message.class);
      doReturn("ok").when(message).body();
      doReturn(Future.succeededFuture(message)).when(eb).request(ADDRESS, BODY);

      Future<Object> result = messenger(eb).request(ADDRESS, BODY);

      assertTrue(result.succeeded());
      assertEquals("ok", result.result());
   }

   @Test
   public void requestShouldTurnARejectionReplyIntoARemoteFailure() {
      EventBus eb = mock(EventBus.class);
      doReturn(Future.failedFuture(new ReplyException(ReplyFailure.RECIPIENT_FAILURE, 1, "rejected")))
            .when(eb).request(ADDRESS, BODY);
      AtomicReference<Throwable> reported = new AtomicReference<>();

      Future<Object> result = messenger(eb).request(ADDRESS, BODY, reported::set);

      assertTrue(result.failed());
      assertInstanceOf(RemoteFailureException.class, result.cause());
      assertEquals("rejected", result.cause().getMessage());
      assertNull(reported.get(), "an async rejection is not an encoding failure");
   }

   @Test
   public void requestShouldTurnARejectionDeliveredAsTheReplyBodyIntoARemoteFailure() {
      EventBus eb = mock(EventBus.class);
      Message<Object> message = mock(Message.class);
      doReturn(new ReplyException(ReplyFailure.RECIPIENT_FAILURE, 1, "rejected-as-body")).when(message).body();
      doReturn(Future.succeededFuture(message)).when(eb).request(ADDRESS, BODY);

      Future<Object> result = messenger(eb).request(ADDRESS, BODY);

      assertTrue(result.failed());
      assertInstanceOf(RemoteFailureException.class, result.cause());
      assertEquals("rejected-as-body", result.cause().getMessage());
   }

   @Test
   public void requestShouldKeepATimeoutALocalFailure() {
      EventBus eb = mock(EventBus.class);
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "timed out");
      doReturn(Future.failedFuture(timeout)).when(eb).request(ADDRESS, BODY);

      Future<Object> result = messenger(eb).request(ADDRESS, BODY);

      assertTrue(result.failed());
      assertSame(timeout, result.cause(), "a timeout is a failure on this node and must keep its cause");
   }

   @Test
   public void requestShouldNotTreatAFailedReplyAsAnEncodingFailure() {
      EventBus eb = mock(EventBus.class);
      ReplyException timeout = new ReplyException(ReplyFailure.TIMEOUT, -1, "reply timed out");
      doReturn(Future.failedFuture(timeout)).when(eb).request(ADDRESS, BODY);
      AtomicReference<Throwable> reported = new AtomicReference<>();

      Future<Object> result = messenger(eb).request(ADDRESS, BODY, reported::set);

      assertTrue(result.failed());
      assertSame(timeout, result.cause(), "the reply failure must pass through unchanged");
      assertNull(reported.get(), "only the synchronous encoding failure belongs to the handler");
   }

   @Test
   public void remoteFailureShouldNotCarryALocalStackTrace() {
      // The exception is synthesized on this node from the remote rejection reason, so a local stack trace
      // would point at transport plumbing, not at the remote error. Logged under an "agent node" heading it
      // would be outright misleading.
      assertEquals(0, new RemoteFailureException("reason").getStackTrace().length);
   }

   @Test
   public void sendShouldReportAnEncodingFailureToTheHandler() {
      EventBus eb = mock(EventBus.class);
      UncheckedIOException failure = encodeFailure();
      AtomicReference<Throwable> reported = new AtomicReference<>();
      doThrow(failure).when(eb).send(ADDRESS, BODY);

      messenger(eb).send(ADDRESS, BODY, reported::set);

      assertSame(failure, reported.get());
   }

   @Test
   public void sendShouldReachTheBusAndLeaveTheHandlerAloneWhenEncodingSucceeds() {
      EventBus eb = mock(EventBus.class);
      AtomicReference<Throwable> reported = new AtomicReference<>();

      messenger(eb).send(ADDRESS, BODY, reported::set);

      verify(eb).send(ADDRESS, BODY);
      assertNull(reported.get(), "a healthy send must not look like a lost message");
   }

   @Test
   public void publishShouldReportAnEncodingFailureToTheHandler() {
      EventBus eb = mock(EventBus.class);
      UncheckedIOException failure = encodeFailure();
      AtomicReference<Throwable> reported = new AtomicReference<>();
      doThrow(failure).when(eb).publish(ADDRESS, BODY);

      messenger(eb).publish(ADDRESS, BODY, reported::set);

      assertSame(failure, reported.get());
   }

   @Test
   public void publishShouldReachTheBusAndLeaveTheHandlerAloneWhenEncodingSucceeds() {
      EventBus eb = mock(EventBus.class);
      AtomicReference<Throwable> reported = new AtomicReference<>();

      messenger(eb).publish(ADDRESS, BODY, reported::set);

      verify(eb).publish(ADDRESS, BODY);
      assertNull(reported.get(), "a healthy publish must not look like a lost message");
   }

   @Test
   public void requestShouldLetAnErrorEscape() {
      EventBus eb = mock(EventBus.class);
      OutOfMemoryError oom = new OutOfMemoryError("heap");
      doThrow(oom).when(eb).request(ADDRESS, BODY);

      assertSame(oom, assertThrows(OutOfMemoryError.class, () -> messenger(eb).request(ADDRESS, BODY)));
   }

   @Test
   public void sendShouldLetAnErrorEscapeRatherThanCallTheHandler() {
      EventBus eb = mock(EventBus.class);
      AtomicReference<Throwable> reported = new AtomicReference<>();
      doThrow(new StackOverflowError()).when(eb).send(ADDRESS, BODY);

      assertThrows(StackOverflowError.class, () -> messenger(eb).send(ADDRESS, BODY, reported::set));
      assertNull(reported.get(), "an Error is not a lost message");
   }

   @Test
   public void shouldDeliverTheReplyValueOnALocalBus() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         EventBusMessenger messenger = new EventBusMessenger(vertx);
         messenger.onMessage(ADDRESS, message -> message.reply("ok"));

         Object reply = messenger.request(ADDRESS, BODY).toCompletionStage().toCompletableFuture()
               .get(5, TimeUnit.SECONDS);

         assertEquals("ok", reply);
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }

   @Test
   public void shouldFailWithARemoteFailureWhenTheHandlerRejectsTheMessage() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         EventBusMessenger messenger = new EventBusMessenger(vertx);
         messenger.onMessage(ADDRESS, message -> message.fail("not like this"));

         ExecutionException failure = assertThrows(ExecutionException.class, () -> messenger.request(ADDRESS, BODY)
               .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));

         assertInstanceOf(RemoteFailureException.class, failure.getCause());
         assertEquals("not like this", failure.getCause().getMessage());
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }

   @Test
   public void shouldFailWithALocalFailureWhenNobodyListens() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         EventBusMessenger messenger = new EventBusMessenger(vertx);

         ExecutionException failure = assertThrows(ExecutionException.class, () -> messenger.request(ADDRESS, BODY)
               .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));

         assertFalse(failure.getCause() instanceof RemoteFailureException,
               "a missing listener is a failure on this node, not a remote rejection");
         assertInstanceOf(ReplyException.class, failure.getCause());
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }

   @Test
   public void replyingToAOneWayMessageMustBeANoOp() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         EventBusMessenger messenger = new EventBusMessenger(vertx);
         CountDownLatch handled = new CountDownLatch(1);
         AtomicReference<Throwable> failure = new AtomicReference<>();
         // The controller's handlers reply unconditionally, also to messages the agent sent one-way; a
         // transport must treat the missing reply correlation as a no-op, not as a failure.
         messenger.onMessage(ADDRESS, message -> {
            try {
               message.reply("ok");
               message.fail("not listening anyway");
            } catch (Throwable t) {
               failure.compareAndSet(null, t);
            }
            handled.countDown();
         });

         messenger.send(ADDRESS, BODY, e -> failure.compareAndSet(null, e));

         assertTrue(handled.await(5, TimeUnit.SECONDS), "the handler was never invoked");
         assertNull(failure.get(), "replying to a one-way message must be a no-op, not a failure");
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }

   @Test
   public void shouldStopDeliveringAfterUnregister() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         EventBusMessenger messenger = new EventBusMessenger(vertx);
         Subscription subscription = messenger.onMessage(ADDRESS, message -> message.reply("ok"));

         // The handler must answer first, so the later failure is really caused by the unregister.
         assertEquals("ok", messenger.request(ADDRESS, BODY).toCompletionStage().toCompletableFuture()
               .get(5, TimeUnit.SECONDS));

         subscription.unregister();

         ExecutionException failure = assertThrows(ExecutionException.class, () -> messenger.request(ADDRESS, BODY)
               .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));

         assertFalse(failure.getCause() instanceof RemoteFailureException,
               "a missing listener is a failure on this node, not a remote rejection");
         assertInstanceOf(ReplyException.class, failure.getCause());
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }
}
