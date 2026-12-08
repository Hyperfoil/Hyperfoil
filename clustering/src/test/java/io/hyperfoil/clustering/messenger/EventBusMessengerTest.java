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
import static org.mockito.Mockito.verify;

import java.io.NotSerializableException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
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
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.EventBus;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.core.internal.ContextInternal;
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
   public void aNullNodeMustBeUnreachableWithoutConsultingTheNodeList() {
      // Local mode: no cluster manager, so nothing constrains reachability - except a null node, which
      // is a member of no cluster at all.
      Vertx local = mock(Vertx.class);
      assertFalse(new EventBusMessenger(local).canReach(null), "a null node is not a member of any cluster");

      // Clustered: some managers hand out an unmodifiable node list whose contains(null) throws, so the
      // null answer must come before the list is ever consulted - while a listed node still consults it.
      VertxInternal clustered = mock(VertxInternal.class);
      doReturn(true).when(clustered).isClustered();
      ClusterManager clusterManager = mock(ClusterManager.class);
      doReturn(List.of("node-a")).when(clusterManager).getNodes();
      doReturn(clusterManager).when(clustered).clusterManager();
      EventBusMessenger messenger = new EventBusMessenger(clustered);

      assertFalse(messenger.canReach(null), "a null node must not be looked up in the node list");
      assertTrue(messenger.canReach("node-a"), "a listed node must stay reachable");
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

         assertNull(subscription.unregister().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS),
               "the unregister future must complete before the delivery is guaranteed to have stopped");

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
   public void closeShouldStopDeliveringMessages() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         EventBusMessenger messenger = new EventBusMessenger(vertx);
         messenger.onMessage(ADDRESS, message -> message.reply("ok"));
         messenger.onMessage("other.address", message -> message.reply("ok"));

         assertEquals("ok", messenger.request(ADDRESS, BODY).toCompletionStage().toCompletableFuture()
               .get(5, TimeUnit.SECONDS));

         assertNull(messenger.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS),
               "the close future must settle before the delivery guarantee is checked");

         // Probe the raw bus, not the messenger: the messenger itself refuses to carry anything once
         // closed (pinned by sendingOnAClosedMessengerMustReportTheFailure), and this must prove the
         // handlers were really unregistered. Every registration must be gone, including the one that
         // was never queried before the close.
         for (String address : new String[] { ADDRESS, "other.address" }) {
            ExecutionException failure = assertThrows(ExecutionException.class,
                  () -> vertx.eventBus().request(address, BODY).toCompletionStage().toCompletableFuture()
                        .get(5, TimeUnit.SECONDS));
            assertInstanceOf(ReplyException.class, failure.getCause());
            assertEquals(ReplyFailure.NO_HANDLERS, ((ReplyException) failure.getCause()).failureType(),
                  "the handler on " + address + " must be unregistered");
         }
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }

   @Test
   public void unregisteringAfterCloseMustDoNothing() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         EventBusMessenger messenger = new EventBusMessenger(vertx);
         Subscription first = messenger.onMessage(ADDRESS, message -> message.reply("first"));
         Subscription second = messenger.onMessage(ADDRESS, message -> message.reply("second"));

         assertNull(messenger.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS),
               "the close completes, with no result to report");

         // The close already unregistered everything; tearing the same registrations down again must be
         // a no-op, and each call must still hand out a future that completes (the in-flight one).
         assertNull(first.unregister().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
         assertNull(second.unregister().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
         assertNull(messenger.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS),
               "a second close must also be harmless");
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
      assertThrows(NullPointerException.class, () -> messenger.request(ADDRESS, BODY, 1, null));
      // A null address is a programming error, not a message that cannot be put on the wire: it must
      // fail fast at the entry like these, instead of being reported to onFailure as if the wire
      // dropped a real message - or, for request, returned as a failed future.
      AtomicReference<Throwable> onFailure = new AtomicReference<>();
      assertThrows(NullPointerException.class, () -> messenger.send(null, BODY, onFailure::set));
      assertThrows(NullPointerException.class, () -> messenger.publish(null, BODY, onFailure::set));
      assertThrows(NullPointerException.class, () -> messenger.request(null, BODY, onFailure::set));
      assertNull(onFailure.get(), "a programming error must not reach onFailure");
      // Null handlers must not sit silently until a message or a node departure arrives.
      assertThrows(NullPointerException.class, () -> messenger.onMessage(ADDRESS, null));
      assertThrows(NullPointerException.class, () -> messenger.onMessage(null, message -> {
      }));
      assertThrows(NullPointerException.class, () -> messenger.onNodeLeft(null));
   }

   @Test
   public void aCloseMustCoverARegistrationThatIsStillMidFlight() throws Exception {
      // The registration parks between handing its consumer to the bus and joining the registry - the
      // window the old handling leaked through: a close winning it snapshotted a registry without the
      // newcomer and completed while the consumer was already live on the bus, tearing it down
      // fire-and-forget where nobody awaited the outcome. The lifecycle lock makes the registry add
      // atomic against the close's flip; the latches below serialize the same race causally, so both
      // outcomes are ordered by handshakes, not by timing.
      EventBus eb = mock(EventBus.class);
      MessageConsumer<Object> consumer = mock(MessageConsumer.class);
      AtomicInteger unregisterCalls = new AtomicInteger();
      Promise<Void> unregistration = Promise.promise();
      doAnswer(invocation -> {
         unregisterCalls.incrementAndGet();
         return unregistration.future();
      }).when(consumer).unregister();
      CountDownLatch inBusCall = new CountDownLatch(1);
      CountDownLatch closerStarted = new CountDownLatch(1);
      CountDownLatch letRegistrationFinish = new CountDownLatch(1);
      doAnswer(invocation -> {
         inBusCall.countDown();
         // Park mid-registration: the consumer is on the bus, the registry does not have it yet.
         closerStarted.await(5, TimeUnit.SECONDS);
         letRegistrationFinish.await(5, TimeUnit.SECONDS);
         return consumer;
      }).when(eb).consumer(eq(ADDRESS), any());

      EventBusMessenger messenger = messenger(eb);
      CompletableFuture<Object> registrationOutcome = CompletableFuture.supplyAsync(() -> {
         try {
            return messenger.onMessage(ADDRESS, message -> {
            });
         } catch (Throwable t) {
            return t;
         }
      });
      assertTrue(inBusCall.await(5, TimeUnit.SECONDS), "the registration never reached the bus");

      AtomicReference<Future<Void>> closed = new AtomicReference<>();
      AtomicInteger unregistersWhenCloseReturned = new AtomicInteger(-1);
      CountDownLatch closerDone = new CountDownLatch(1);
      Thread closer = new Thread(() -> {
         closerStarted.countDown();
         closed.set(messenger.close());
         unregistersWhenCloseReturned.set(unregisterCalls.get());
         closerDone.countDown();
      }, "close-racing-a-registration");
      closer.start();

      // Wait until the close either slipped past the parked registration - no lock: it runs to
      // completion - or is provably stopped by the lifecycle lock the registration holds. Polling for
      // the closer's thread state lets each outcome end the wait the moment it causally happens, in
      // either world, instead of burning a fixed grace on every passing run.
      long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (closerDone.getCount() > 0 && closer.getState() != Thread.State.BLOCKED) {
         assertTrue(System.nanoTime() < waitDeadline,
               "the closing thread neither completed nor blocked on the lifecycle lock");
         Thread.sleep(1);
      }

      letRegistrationFinish.countDown();
      assertTrue(closerDone.await(5, TimeUnit.SECONDS), "the close never finished");
      assertEquals(1, unregistersWhenCloseReturned.get(),
            "when close() returns it must have covered the racing registration: by then its snapshot has initiated the unregistration");

      // Covering the registration also means awaiting it: the close result stays open while the
      // unregistration I am holding is unsettled, and settles when it settles.
      Future<Void> closeResult = closed.get();
      assertFalse(closeResult.isComplete(),
            "the close result must await the racing registration's unregistration");
      unregistration.complete();
      assertNull(closeResult.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));

      Object outcome = registrationOutcome.get(5, TimeUnit.SECONDS);
      assertFalse(outcome instanceof Throwable,
            "the racing registration wins its ordering against the close; the close covers it instead of rejecting it");
   }

   @Test
   public void registeringOnAClosedMessengerMustFail() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         EventBusMessenger messenger = new EventBusMessenger(vertx);
         messenger.onMessage(ADDRESS, message -> message.reply("ok"));
         assertNull(messenger.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));

         // Silent acceptance would leak a handler nobody tears down anymore.
         assertThrows(IllegalStateException.class, () -> messenger.onMessage("another.address", message -> {
         }));
         assertThrows(IllegalStateException.class, () -> messenger.onNodeLeft(nodeId -> {
         }));
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }

   @Test
   public void anOnNodeLeftRegistrationRacingTheCloseMustBeRejected() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         VertxInternal clustered = mock(VertxInternal.class);
         doReturn(true).when(clustered).isClustered();
         doReturn(vertx.getOrCreateContext()).when(clustered).getOrCreateContext();
         ClusterManager clusterManager = mock(ClusterManager.class);
         EventBusMessenger messenger = new EventBusMessenger(clustered);

         // The close sneaks into the exact race window - after the closed check at onNodeLeft's entry,
         // before the callback is installed - by hooking the cluster-manager lookup inside the call.
         doAnswer(invocation -> {
            assertNull(messenger.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
            return clusterManager;
         }).when(clustered).clusterManager();

         // The racing registration must be rejected without having touched anything that a close undoes
         // or a stopped verticle abandons: no stored callback is re-pinned on the stopped verticle, and -
         // the cluster manager keeping a single shared listener slot - no listener is installed that
         // could clobber one from a freshly started verticle.
         assertThrows(IllegalStateException.class, () -> messenger.onNodeLeft(nodeId -> {
         }));
         verify(clusterManager, never()).nodeListener(any());
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }

   @Test
   public void aQueuedNodeLeftNotificationMustFollowItsOwnRegistrationOnly() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         VertxInternal clustered = mock(VertxInternal.class);
         doReturn(true).when(clustered).isClustered();
         Context firstContext = vertx.getOrCreateContext();
         Context secondContext = vertx.getOrCreateContext();
         // Two consecutive registrations: the first runs on the first context, the second on the second.
         doReturn(firstContext, secondContext).when(clustered).getOrCreateContext();
         ClusterManager clusterManager = mock(ClusterManager.class);
         doReturn(clusterManager).when(clustered).clusterManager();

         EventBusMessenger messenger = new EventBusMessenger(clustered);
         AtomicInteger firstHandlerCalls = new AtomicInteger();
         messenger.onNodeLeft(nodeId -> firstHandlerCalls.incrementAndGet());
         ArgumentCaptor<NodeListener> listener = ArgumentCaptor.forClass(NodeListener.class);
         verify(clusterManager).nodeListener(listener.capture());
         NodeListener installed = listener.getValue();
         AtomicInteger secondHandlerCalls = new AtomicInteger();
         AtomicReference<Context> contextOfSecondDelivery = new AtomicReference<>();
         CountDownLatch secondDelivered = new CountDownLatch(1);

         // On the first registration's context: queue a notification dispatch behind this task, then
         // replace the registration before this context runs its queue. The queued dispatch was for the
         // first registration; delivering it to the second would run the new handler on the old context.
         CountDownLatch choreographed = new CountDownLatch(1);
         firstContext.runOnContext(nil -> {
            installed.nodeLeft("superseded-node");
            messenger.onNodeLeft(nodeId -> {
               secondHandlerCalls.incrementAndGet();
               contextOfSecondDelivery.set(ContextInternal.current());
               secondDelivered.countDown();
            });
            choreographed.countDown();
         });
         assertTrue(choreographed.await(5, TimeUnit.SECONDS), "the choreography never ran");

         // Queued behind the superseded dispatch: once this marker ran, the dispatch has run too, and it
         // must have dropped the notification instead of following the replacement registration.
         CountDownLatch drained = new CountDownLatch(1);
         firstContext.runOnContext(nil -> drained.countDown());
         assertTrue(drained.await(5, TimeUnit.SECONDS), "the superseded dispatch never ran");
         assertEquals(0, firstHandlerCalls.get(), "the superseded registration must not be invoked");
         assertEquals(0, secondHandlerCalls.get(),
               "the replacement's handler must not be dispatched on the old registration's context");

         // The replacement itself is alive and notified - on its own registering context.
         installed.nodeLeft("live-node");
         assertTrue(secondDelivered.await(5, TimeUnit.SECONDS), "the replacement was never notified");
         assertSame(secondContext, contextOfSecondDelivery.get(),
               "the replacement must be notified on its own context");
         assertEquals(0, firstHandlerCalls.get(), "the superseded registration must stay silent");
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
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
   public void nodeLeftMustNotBeDeliveredOnceTheMessengerCloses() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         VertxInternal clustered = mock(VertxInternal.class);
         doReturn(true).when(clustered).isClustered();
         Context context = vertx.getOrCreateContext();
         doReturn(context).when(clustered).getOrCreateContext();
         ClusterManager clusterManager = mock(ClusterManager.class);
         doReturn(clusterManager).when(clustered).clusterManager();

         EventBusMessenger messenger = new EventBusMessenger(clustered);
         AtomicInteger deliveries = new AtomicInteger();
         messenger.onNodeLeft(nodeId -> deliveries.incrementAndGet());
         ArgumentCaptor<NodeListener> listener = ArgumentCaptor.forClass(NodeListener.class);
         verify(clusterManager).nodeListener(listener.capture());

         // The cluster manager keeps its listener installed after the close, so it may still notify -
         // including with a notification that gets queued on the context a moment before the close runs.
         // runOnContext queues instead of running inline, so doing both on the registering context
         // reproduces that race deterministically: the dispatch is queued, then the close, then the
         // queued dispatch runs and must check the closed flag itself.
         CountDownLatch closedOnContext = new CountDownLatch(1);
         context.runOnContext(nil -> {
            listener.getValue().nodeLeft("gone-node");
            // Nothing is registered for messages, so this close settles synchronously; what matters is
            // that the closed flag is now set before the queued dispatch runs.
            assertTrue(messenger.close().isComplete());
            closedOnContext.countDown();
         });
         assertTrue(closedOnContext.await(5, TimeUnit.SECONDS), "the close never ran on the context");

         // Queued behind anything the notification dispatched: if the handler was invoked, it happened
         // before this marker.
         CountDownLatch marker = new CountDownLatch(1);
         context.runOnContext(nil -> marker.countDown());
         assertTrue(marker.await(5, TimeUnit.SECONDS));
         assertEquals(0, deliveries.get(), "a notification queued before the close must not reach the handler");

         // And a notification that arrives only after the close must not be delivered either.
         listener.getValue().nodeLeft("late-node");
         CountDownLatch lateMarker = new CountDownLatch(1);
         context.runOnContext(nil -> lateMarker.countDown());
         assertTrue(lateMarker.await(5, TimeUnit.SECONDS));
         assertEquals(0, deliveries.get(), "a notification after the close must not reach the handler");
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }

   @Test
   public void closeMustWaitForEveryUnregistrationToSettle() {
      // all() would complete the close on the first failed unregistration while others are still in
      // flight; the caller would then act on a half-torn-down messenger. join() waits for every one.
      EventBus eb = mock(EventBus.class);
      MessageConsumer<Object> failing = mock(MessageConsumer.class);
      MessageConsumer<Object> slow = mock(MessageConsumer.class);
      doReturn(failing).when(eb).consumer(eq("failing.address"), any());
      doReturn(slow).when(eb).consumer(eq("slow.address"), any());
      doReturn(Future.failedFuture(new RuntimeException("unregistration failed"))).when(failing).unregister();
      Promise<Void> slowUnregistration = Promise.promise();
      doReturn(slowUnregistration.future()).when(slow).unregister();

      EventBusMessenger messenger = messenger(eb);
      messenger.onMessage("failing.address", message -> {
      });
      messenger.onMessage("slow.address", message -> {
      });

      Future<Void> closeResult = messenger.close();

      assertFalse(closeResult.isComplete(), "one unregistration is still in flight, so the close must not be done");
      slowUnregistration.complete();
      assertTrue(closeResult.failed(), "once all settled, the close fails because one unregistration failed");
   }

   /** A messenger with one registered consumer, plus that consumer's subscription. */
   private static final class WiredMessenger {
      final EventBusMessenger messenger;
      final Subscription subscription;

      WiredMessenger(EventBus eb, MessageConsumer<Object> consumer) {
         doReturn(consumer).when(eb).consumer(eq(ADDRESS), any());
         this.messenger = messenger(eb);
         this.subscription = messenger.onMessage(ADDRESS, message -> {
         });
      }
   }

   @Test
   public void aCloseInFlightMustHandEveryLaterCloseTheSameCompletion() {
      EventBus eb = mock(EventBus.class);
      MessageConsumer<Object> consumer = mock(MessageConsumer.class);
      Promise<Void> unregistration = Promise.promise();
      doReturn(unregistration.future()).when(consumer).unregister();
      WiredMessenger wired = new WiredMessenger(eb, consumer);

      Future<Void> first = wired.messenger.close();
      Future<Void> second = wired.messenger.close();

      assertFalse(first.isComplete(), "the unregistration is still in flight");
      assertSame(first, second, "a close during a close must observe the same completion, not an instant one");

      RuntimeException failure = new RuntimeException("unregistration failed");
      unregistration.tryFail(failure);
      assertSame(failure, first.cause(), "the close fails with the unregistration's failure");
      assertSame(failure, second.cause());
   }

   @Test
   public void closeMustWaitForAnUnregisterThatIsStillInFlight() {
      EventBus eb = mock(EventBus.class);
      MessageConsumer<Object> consumer = mock(MessageConsumer.class);
      Promise<Void> unregistration = Promise.promise();
      doReturn(unregistration.future()).when(consumer).unregister();
      WiredMessenger wired = new WiredMessenger(eb, consumer);

      // Fire-and-forget, exactly like AgentVerticle's STOP handling of the control feed consumer.
      wired.subscription.unregister();

      Future<Void> closeResult = wired.messenger.close();
      assertFalse(closeResult.isComplete(),
            "the individual unregistration is still in flight; the close must wait for it");

      unregistration.complete();
      assertTrue(closeResult.succeeded());
   }

   @Test
   public void anInFlightUnregisterIsStartedOnceAndSharedByEveryCaller() {
      EventBus eb = mock(EventBus.class);
      MessageConsumer<Object> consumer = mock(MessageConsumer.class);
      Promise<Void> unregistration = Promise.promise();
      doReturn(unregistration.future()).when(consumer).unregister();
      WiredMessenger wired = new WiredMessenger(eb, consumer);

      Future<Void> first = wired.subscription.unregister();
      Future<Void> second = wired.subscription.unregister();

      assertSame(first, second, "a second unregister must return the in-flight future, not start a new one");
      verify(consumer).unregister();
      unregistration.complete();
      assertTrue(first.succeeded() && second.succeeded());
   }

   @Test
   public void aThrowingConsumerUnregisterMustFailTheFuture() {
      EventBus eb = mock(EventBus.class);
      MessageConsumer<Object> consumer = mock(MessageConsumer.class);
      RuntimeException boom = new RuntimeException("cannot unregister");
      doThrow(boom).when(consumer).unregister();
      WiredMessenger wired = new WiredMessenger(eb, consumer);

      Future<Void> result = wired.subscription.unregister();

      assertTrue(result.failed(), "a synchronous throw must fail the future instead of leaving it pending");
      assertSame(boom, result.cause());
      // The failed unregistration stays visible: a close must not complete as if the consumer was torn
      // down - it awaits the same failed future and reports the failure.
      Future<Void> closeResult = wired.messenger.close();
      assertTrue(closeResult.isComplete(), "the close settles on the already-failed unregistration");
      assertSame(boom, closeResult.cause(), "the close must report the failed unregistration");
   }

   @Test
   public void aFailedUnregistrationMustStayVisibleToTheClose() {
      EventBus eb = mock(EventBus.class);
      MessageConsumer<Object> consumer = mock(MessageConsumer.class);
      Promise<Void> unregistration = Promise.promise();
      doReturn(unregistration.future()).when(consumer).unregister();
      WiredMessenger wired = new WiredMessenger(eb, consumer);

      // Fire-and-forget, exactly like AgentVerticle's STOP handling of the control feed consumer:
      // nobody observes the failure but a close that runs afterwards.
      wired.subscription.unregister();
      unregistration.tryFail(new RuntimeException("unregistration failed"));

      Future<Void> closeResult = wired.messenger.close();
      assertTrue(closeResult.isComplete(), "the close settles on the already-failed unregistration");
      assertTrue(closeResult.failed(), "the close must report the failed unregistration");
   }

   @Test
   public void sendingOnAClosedMessengerMustReportTheFailure() throws Exception {
      Vertx vertx = Vertx.vertx();
      try {
         EventBusMessenger messenger = new EventBusMessenger(vertx);
         AtomicReference<Throwable> reported = new AtomicReference<>();
         messenger.onMessage(ADDRESS, message -> message.reply("ok"));
         assertNull(messenger.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));

         messenger.send(ADDRESS, BODY, reported::set);
         assertInstanceOf(IllegalStateException.class, reported.get(),
               "a one-way send on a closed messenger must report through onFailure");

         reported.set(null);
         messenger.publish(ADDRESS, BODY, reported::set);
         assertInstanceOf(IllegalStateException.class, reported.get(),
               "a publish on a closed messenger must report through onFailure");

         Future<Object> reply = messenger.request(ADDRESS, BODY, 1, reported::set);
         assertTrue(reply.failed());
         assertInstanceOf(IllegalStateException.class, reply.cause(),
               "a request on a closed messenger must fail the returned future");
         assertSame(reply.cause(), reported.get(),
               "onFailure and the failed future must carry the same failure");
      } finally {
         vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      }
   }
}
