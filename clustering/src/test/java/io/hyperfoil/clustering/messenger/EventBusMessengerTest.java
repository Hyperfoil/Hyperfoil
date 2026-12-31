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
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.NotSerializableException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.EventBus;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.MessageCodec;
import io.vertx.core.eventbus.MessageProducer;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.core.eventbus.impl.EventBusImpl;
import io.vertx.core.eventbus.impl.MessageImpl;
import io.vertx.core.internal.VertxInternal;
import io.vertx.core.spi.cluster.ClusterManager;
import io.vertx.core.spi.cluster.NodeListener;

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
   public void aClusteredMessengerMustExposeTheClusterManagerView() {
      VertxInternal vertx = mock(VertxInternal.class);
      doReturn(true).when(vertx).isClustered();
      ClusterManager clusterManager = mock(ClusterManager.class);
      doReturn("node-1").when(clusterManager).getNodeId();
      doReturn(List.of("node-1", "node-2")).when(clusterManager).getNodes();
      doReturn(clusterManager).when(vertx).clusterManager();

      EventBusMessenger messenger = new EventBusMessenger(vertx);

      assertEquals("node-1", messenger.nodeId());
      assertTrue(messenger.canReach("node-2"), "a node in the cluster view must be reachable");
      assertFalse(messenger.canReach("node-3"), "a node outside the cluster view must not be reachable");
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
   public void aNonPositiveTimeoutMustBeRejected() {
      EventBusMessenger messenger = messenger(mock(EventBus.class));
      AtomicReference<Throwable> onFailure = new AtomicReference<>();

      IllegalArgumentException zero = assertThrows(IllegalArgumentException.class,
            () -> messenger.request(ADDRESS, BODY, 0, onFailure::set));
      assertEquals("Timeout must be positive: 0", zero.getMessage());
      IllegalArgumentException negative = assertThrows(IllegalArgumentException.class,
            () -> messenger.request(ADDRESS, BODY, -1, onFailure::set));
      assertEquals("Timeout must be positive: -1", negative.getMessage());
      assertNull(onFailure.get(), "a programming error must not reach onFailure");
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
   public void requestShouldNotTreatANonRecipientReplyExceptionBodyAsARemoteRejection() {
      // The two normalize branches must classify alike: a recipient failure delivered as the body is a
      // remote rejection, any other ReplyException body is a local failure with its cause kept.
      EventBus eb = mock(EventBus.class);
      Message<Object> message = mock(Message.class);
      doReturn(new ReplyException(ReplyFailure.TIMEOUT, -1, "timeout-as-body")).when(message).body();
      doReturn(Future.succeededFuture(message)).when(eb).request(ADDRESS, BODY);

      Future<Object> result = messenger(eb).request(ADDRESS, BODY);

      assertTrue(result.failed(), "a ReplyException body is a failure, not a reply value");
      assertInstanceOf(ReplyException.class, result.cause());
      assertEquals(ReplyFailure.TIMEOUT, ((ReplyException) result.cause()).failureType(),
            "only a recipient failure is a remote rejection");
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
   public void requestShouldReportAnAsynchronousLocalFailureToTheHandler() {
      EventBus eb = mock(EventBus.class);
      UncheckedIOException failure = encodeFailure();
      doReturn(Future.failedFuture(failure)).when(eb).request(ADDRESS, BODY);
      AtomicReference<Throwable> reported = new AtomicReference<>();

      Future<Object> result = messenger(eb).request(ADDRESS, BODY, reported::set);

      assertTrue(result.failed());
      assertSame(failure, result.cause());
      assertSame(failure, reported.get(), "a local failure that is not a reply failure means the message was lost");
   }

   @Test
   public void requestShouldNotInvokeOnFailureTwiceWhenItThrows() {
      EventBus eb = mock(EventBus.class);
      UncheckedIOException failure = encodeFailure();
      doReturn(Future.failedFuture(failure)).when(eb).request(ADDRESS, BODY);
      AtomicInteger calls = new AtomicInteger();
      RuntimeException abort = new RuntimeException("abort");

      Future<Object> result = messenger(eb).request(ADDRESS, BODY, cause -> {
         calls.incrementAndGet();
         throw abort;
      });

      assertEquals(1, calls.get(), "the callback must not be invoked again by the request catch block");
      assertSame(failure, result.cause(), "the callback's exception must not replace the send failure");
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
      MessageProducer<Object> producer = mock(MessageProducer.class);
      doReturn(producer).when(eb).sender(ADDRESS);
      UncheckedIOException failure = encodeFailure();
      AtomicReference<Throwable> reported = new AtomicReference<>();
      doThrow(failure).when(producer).write(BODY);

      messenger(eb).send(ADDRESS, BODY, reported::set);

      assertSame(failure, reported.get());
   }

   @Test
   public void sendShouldReportAnAsynchronousWriteFailureToTheHandler() {
      EventBus eb = mock(EventBus.class);
      MessageProducer<Object> producer = mock(MessageProducer.class);
      doReturn(producer).when(eb).sender(ADDRESS);
      UncheckedIOException failure = encodeFailure();
      doReturn(Future.failedFuture(failure)).when(producer).write(BODY);
      AtomicReference<Throwable> reported = new AtomicReference<>();

      messenger(eb).send(ADDRESS, BODY, reported::set);

      assertSame(failure, reported.get(), "clustered encoding can fail after the send call returns");
   }

   @Test
   public void sendShouldNotCatchExceptionsFromOnFailure() {
      EventBus eb = mock(EventBus.class);
      MessageProducer<Object> producer = mock(MessageProducer.class);
      doReturn(producer).when(eb).sender(ADDRESS);
      doReturn(Future.failedFuture(encodeFailure())).when(producer).write(BODY);
      AtomicInteger calls = new AtomicInteger();
      RuntimeException abort = new RuntimeException("abort");

      RuntimeException thrown = assertThrows(RuntimeException.class,
            () -> messenger(eb).send(ADDRESS, BODY, failure -> {
               calls.incrementAndGet();
               throw abort;
            }));

      assertSame(abort, thrown);
      assertEquals(1, calls.get(), "the callback must not be invoked again by the send catch block");
   }

   @Test
   public void sendShouldNotReportNoHandlersAsAWriteFailure() {
      EventBus eb = mock(EventBus.class);
      MessageProducer<Object> producer = mock(MessageProducer.class);
      doReturn(producer).when(eb).sender(ADDRESS);
      doReturn(Future.failedFuture(new ReplyException(ReplyFailure.NO_HANDLERS, "no listener")))
            .when(producer).write(BODY);
      AtomicReference<Throwable> reported = new AtomicReference<>();

      messenger(eb).send(ADDRESS, BODY, reported::set);

      assertNull(reported.get(), "a one-way send without a listener keeps its fire-and-forget semantics");
   }

   @Test
   public void publishShouldNotReportNoHandlersAsAWriteFailure() {
      EventBus eb = mock(EventBus.class);
      MessageProducer<Object> producer = mock(MessageProducer.class);
      doReturn(producer).when(eb).publisher(ADDRESS);
      doReturn(Future.failedFuture(new ReplyException(ReplyFailure.NO_HANDLERS, "no listener")))
            .when(producer).write(BODY);
      AtomicReference<Throwable> reported = new AtomicReference<>();

      messenger(eb).publish(ADDRESS, BODY, reported::set);

      assertNull(reported.get(), "a publish without listeners is not a lost message");
   }

   @Test
   public void sendShouldRunTheClusteredCodecOnTheCallerStack() {
      VertxInternal vertx = mock(VertxInternal.class);
      EventBusImpl eb = mock(EventBusImpl.class);
      doReturn(true).when(vertx).isClustered();
      doReturn(eb).when(vertx).eventBus();
      MessageCodec<Object, Object> codec = mock(MessageCodec.class);
      UncheckedIOException failure = encodeFailure();
      doThrow(failure).when(codec).encodeToWire(any(), eq(BODY));
      MessageImpl<Object, Object> message = new MessageImpl<>(ADDRESS, null, BODY, codec, true, eb);
      doReturn(message).when(eb).createMessage(eq(true), eq(false), eq(ADDRESS), any(), eq(BODY), any());
      AtomicReference<Throwable> reported = new AtomicReference<>();

      new EventBusMessenger(vertx).send(ADDRESS, BODY, reported::set);

      assertSame(failure, reported.get(), "clustered encoding must be attempted before the send call returns");
      verify(codec).encodeToWire(any(), eq(BODY));
   }

   @Test
   public void sendShouldReachTheBusAndLeaveTheHandlerAloneWhenEncodingSucceeds() {
      EventBus eb = mock(EventBus.class);
      MessageProducer<Object> producer = mock(MessageProducer.class);
      doReturn(producer).when(eb).sender(ADDRESS);
      doReturn(Future.succeededFuture()).when(producer).write(BODY);
      AtomicReference<Throwable> reported = new AtomicReference<>();

      messenger(eb).send(ADDRESS, BODY, reported::set);

      verify(producer).write(BODY);
      assertNull(reported.get(), "a healthy send must not look like a lost message");
   }

   @Test
   public void publishShouldReportAnEncodingFailureToTheHandler() {
      EventBus eb = mock(EventBus.class);
      MessageProducer<Object> producer = mock(MessageProducer.class);
      doReturn(producer).when(eb).publisher(ADDRESS);
      UncheckedIOException failure = encodeFailure();
      AtomicReference<Throwable> reported = new AtomicReference<>();
      doThrow(failure).when(producer).write(BODY);

      messenger(eb).publish(ADDRESS, BODY, reported::set);

      assertSame(failure, reported.get());
   }

   @Test
   public void publishShouldReportAnAsynchronousWriteFailureToTheHandler() {
      EventBus eb = mock(EventBus.class);
      MessageProducer<Object> producer = mock(MessageProducer.class);
      doReturn(producer).when(eb).publisher(ADDRESS);
      UncheckedIOException failure = encodeFailure();
      doReturn(Future.failedFuture(failure)).when(producer).write(BODY);
      AtomicReference<Throwable> reported = new AtomicReference<>();

      messenger(eb).publish(ADDRESS, BODY, reported::set);

      assertSame(failure, reported.get(), "clustered encoding can fail after the publish call returns");
   }

   @Test
   public void publishShouldReachTheBusAndLeaveTheHandlerAloneWhenEncodingSucceeds() {
      EventBus eb = mock(EventBus.class);
      MessageProducer<Object> producer = mock(MessageProducer.class);
      doReturn(producer).when(eb).publisher(ADDRESS);
      doReturn(Future.succeededFuture()).when(producer).write(BODY);
      AtomicReference<Throwable> reported = new AtomicReference<>();

      messenger(eb).publish(ADDRESS, BODY, reported::set);

      verify(producer).write(BODY);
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
      MessageProducer<Object> producer = mock(MessageProducer.class);
      doReturn(producer).when(eb).sender(ADDRESS);
      AtomicReference<Throwable> reported = new AtomicReference<>();
      doThrow(new StackOverflowError()).when(producer).write(BODY);

      assertThrows(StackOverflowError.class, () -> messenger(eb).send(ADDRESS, BODY, reported::set));
      assertNull(reported.get(), "an Error is not a lost message");
   }

   @Test
   public void oneWayMessagesWithoutListenersMustNotReportFailuresOnARealEventBus() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         EventBusMessenger messenger = new EventBusMessenger(vertx);
         AtomicReference<Throwable> reported = new AtomicReference<>();
         CountDownLatch checked = new CountDownLatch(1);
         vertx.runOnContext(ignored -> {
            messenger.send(ADDRESS, BODY, reported::set);
            messenger.publish(ADDRESS + ".publish", BODY, reported::set);
            // The local event bus completes both write futures on this context.
            vertx.runOnContext(ignored2 -> checked.countDown());
         });

         assertTrue(checked.await(5, TimeUnit.SECONDS), "the event loop did not run the check");
         assertNull(reported.get(), "no listener is a delivery outcome, not a write failure");
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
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
   public void shouldFailWithARemoteFailureWhenTheHandlerThrows() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         EventBusMessenger messenger = new EventBusMessenger(vertx);
         messenger.onMessage(ADDRESS, message -> {
            throw new IllegalStateException("handler exploded");
         });

         ExecutionException failure = assertThrows(ExecutionException.class, () -> messenger.request(ADDRESS, BODY)
               .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));

         assertInstanceOf(RemoteFailureException.class, failure.getCause(),
               "an exception in the handler must fail the request instead of leaving it to time out");
         assertTrue(failure.getCause().getMessage().contains("handler exploded"));
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }

   @Test
   public void shouldFailTheRequestWhenAnAsyncReplyCannotBeEncoded() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         EventBusMessenger messenger = new EventBusMessenger(vertx);
         messenger.onMessage(ADDRESS, message -> vertx.runOnContext(ignored -> {
            // java.lang.Object has no codec, so preflight fails after the handler has returned.
            message.reply(new Object());
         }));

         ExecutionException failure = assertThrows(ExecutionException.class,
               () -> messenger.request(ADDRESS, BODY, 1000).toCompletionStage().toCompletableFuture()
                     .get(5, TimeUnit.SECONDS));

         assertInstanceOf(RemoteFailureException.class, failure.getCause(),
               "the async reply failure must reach the caller instead of waiting for the timeout");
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

         assertNull(subscription.unregister().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS),
               "the unregister future must complete before the delivery is guaranteed to have stopped");

         // Unregistering twice must do nothing: no error and no second removal.
         assertNull(subscription.unregister().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS),
               "unregistering an already-unregistered subscription must complete without error");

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
   public void nullArgumentsMustBeRejected() {
      EventBusMessenger messenger = messenger(mock(EventBus.class));

      // Checked at entry: failing inside the catch would mask the real send failure with an NPE.
      assertThrows(NullPointerException.class, () -> messenger.send(ADDRESS, BODY, null));
      assertThrows(NullPointerException.class, () -> messenger.publish(ADDRESS, BODY, null));
      assertThrows(NullPointerException.class, () -> messenger.request(ADDRESS, BODY, null));
      assertThrows(NullPointerException.class, () -> messenger.request(ADDRESS, BODY, 1, null));
      // A null address is a programming error, not a message that cannot be put on the wire: it must
      // fail fast at the entry like these, instead of being reported to onFailure as if the wire
      // dropped a real message - or, for request, returned as a failed future.
      AtomicReference<Throwable> onFailure = new AtomicReference<>();
      assertThrows(NullPointerException.class, () -> messenger.send(null, BODY, onFailure::set));
      assertThrows(NullPointerException.class, () -> messenger.publish(null, BODY, onFailure::set));
      assertThrows(NullPointerException.class, () -> messenger.request(null, BODY, onFailure::set));
      assertThrows(NullPointerException.class, () -> messenger.request(null, BODY, 1, onFailure::set));
      assertNull(onFailure.get(), "a programming error must not reach onFailure");
      // Null handlers must not sit silently until a message or a node departure arrives.
      assertThrows(NullPointerException.class, () -> messenger.onMessage(ADDRESS, null));
      assertThrows(NullPointerException.class, () -> messenger.onMessage(null, message -> {
      }));
      assertThrows(NullPointerException.class, () -> messenger.onNodeLeft(null));
      assertThrows(NullPointerException.class, () -> messenger.canReach(null));
   }

   @Test
   public void nodeLeftMustRunTheCallbackOnTheRegisteringContext() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         // A clustered Vert.x stub: real context, mocked cluster manager whose listener we invoke by
         // hand, as the cluster manager would from its own notification thread.
         VertxInternal clustered = mock(VertxInternal.class);
         doReturn(true).when(clustered).isClustered();
         Context context = vertx.getOrCreateContext();
         doReturn(context).when(clustered).getOrCreateContext();
         ClusterManager clusterManager = mock(ClusterManager.class);
         doReturn(clusterManager).when(clustered).clusterManager();

         EventBusMessenger messenger = new EventBusMessenger(clustered);
         CountDownLatch delivered = new CountDownLatch(1);
         AtomicBoolean onEventLoop = new AtomicBoolean();
         AtomicReference<String> node = new AtomicReference<>();
         messenger.onNodeLeft(nodeId -> {
            node.set(nodeId);
            onEventLoop.set(Context.isOnEventLoopThread());
            delivered.countDown();
         });

         ArgumentCaptor<NodeListener> listener = ArgumentCaptor.forClass(NodeListener.class);
         verify(clusterManager).nodeListener(listener.capture());
         Thread clusterThread = new Thread(() -> listener.getValue().nodeLeft("gone-node"), "cluster-listener");
         clusterThread.start();
         clusterThread.join(5000);

         assertTrue(delivered.await(5, TimeUnit.SECONDS), "the callback was never invoked");
         assertEquals("gone-node", node.get());
         assertTrue(onEventLoop.get(), "the callback must run on the registering context, not the notifier thread");
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }

   @Test
   public void registrationsFromAPlainThreadMustShareOneContext() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         // A plain thread has no current context, and every Vertx.getOrCreateContext() call creates a new
         // event-loop context. The messenger must cache one fallback for both registration methods.
         VertxInternal clustered = mock(VertxInternal.class);
         doReturn(true).when(clustered).isClustered();
         doReturn(vertx.eventBus()).when(clustered).eventBus();
         doAnswer(invocation -> vertx.getOrCreateContext()).when(clustered).getOrCreateContext();
         ClusterManager clusterManager = mock(ClusterManager.class);
         doReturn(clusterManager).when(clustered).clusterManager();

         EventBusMessenger messenger = new EventBusMessenger(clustered);
         CountDownLatch messageDelivered = new CountDownLatch(1);
         CountDownLatch nodeLeftDelivered = new CountDownLatch(1);
         AtomicReference<Thread> messageThread = new AtomicReference<>();
         AtomicReference<Thread> nodeLeftThread = new AtomicReference<>();
         messenger.onMessage(ADDRESS, message -> {
            messageThread.set(Thread.currentThread());
            messageDelivered.countDown();
         });
         messenger.onNodeLeft(nodeId -> {
            nodeLeftThread.set(Thread.currentThread());
            nodeLeftDelivered.countDown();
         });
         verify(clustered, times(1)).getOrCreateContext();

         vertx.eventBus().send(ADDRESS, BODY);
         ArgumentCaptor<NodeListener> listener = ArgumentCaptor.forClass(NodeListener.class);
         verify(clusterManager).nodeListener(listener.capture());
         listener.getValue().nodeLeft("gone-node");

         assertTrue(messageDelivered.await(5, TimeUnit.SECONDS), "the message was never delivered");
         assertTrue(nodeLeftDelivered.await(5, TimeUnit.SECONDS), "the node-left callback was never invoked");
         assertSame(messageThread.get(), nodeLeftThread.get(),
               "callbacks registered from a plain thread must not run on different event loops");
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }

   @Test
   public void registrationsFromAnotherVertxThreadMustShareOneContext() throws Exception {
      Vertx vertxA = Vertx.vertx();
      Vertx vertxB = Vertx.builder().with(new VertxOptions().setEventLoopPoolSize(2)).build();
      try {
         // B sees A's context as current. It must not use that context nor create a fresh B context for
         // each registration call.
         VertxInternal clusteredB = mock(VertxInternal.class);
         doReturn(true).when(clusteredB).isClustered();
         doReturn(vertxB.eventBus()).when(clusteredB).eventBus();
         doAnswer(invocation -> vertxB.getOrCreateContext()).when(clusteredB).getOrCreateContext();
         ClusterManager clusterManager = mock(ClusterManager.class);
         doReturn(clusterManager).when(clusteredB).clusterManager();

         EventBusMessenger messenger = new EventBusMessenger(clusteredB);
         CountDownLatch registered = new CountDownLatch(1);
         CountDownLatch messageDelivered = new CountDownLatch(1);
         CountDownLatch nodeLeftDelivered = new CountDownLatch(1);
         AtomicReference<Thread> messageThread = new AtomicReference<>();
         AtomicReference<Thread> nodeLeftThread = new AtomicReference<>();
         vertxA.runOnContext(ignored -> {
            messenger.onMessage(ADDRESS, message -> {
               messageThread.set(Thread.currentThread());
               messageDelivered.countDown();
            });
            messenger.onNodeLeft(nodeId -> {
               nodeLeftThread.set(Thread.currentThread());
               nodeLeftDelivered.countDown();
            });
            registered.countDown();
         });
         assertTrue(registered.await(5, TimeUnit.SECONDS), "registrations did not run");
         verify(clusteredB, times(1)).getOrCreateContext();

         vertxB.eventBus().send(ADDRESS, BODY);
         ArgumentCaptor<NodeListener> listener = ArgumentCaptor.forClass(NodeListener.class);
         verify(clusterManager).nodeListener(listener.capture());
         listener.getValue().nodeLeft("gone-node");

         assertTrue(messageDelivered.await(5, TimeUnit.SECONDS), "the message was never delivered");
         assertTrue(nodeLeftDelivered.await(5, TimeUnit.SECONDS), "the node-left callback was never invoked");
         assertSame(messageThread.get(), nodeLeftThread.get(),
               "registrations made from another Vert.x instance's thread must share one fallback context");
      } finally {
         vertxB.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
         vertxA.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }
}
