package io.hyperfoil.clustering.messenger;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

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
import io.vertx.core.internal.VertxInternal;
import io.vertx.core.spi.cluster.ClusterManager;
import io.vertx.core.spi.cluster.NodeListener;

/**
 * {@link Messenger} over the Vert.x event bus, clustered or local. The message classes keep their
 * {@link io.hyperfoil.clustering.messages.ObjectCodec codecs}, and the addresses are the event-bus addresses
 * (see {@link io.hyperfoil.clustering.Feeds}).
 * <p>
 * Every send is wrapped in a try/catch: a message that cannot be serialized makes the codec throw on the
 * caller's own stack, where Vert.x never sees it and never fails a promise. The failure must be caught here
 * and handed to the caller instead of escaping: in a benchmarking tool, losing a message (like statistics)
 * makes the final results invalid.
 * <p>
 * This class is not on the benchmark hot path; it only carries control messages (per phase change, per
 * statistics period) between the controller and the agents.
 */
public class EventBusMessenger implements Messenger {
   private final Vertx vertx;
   private final EventBus eb;
   private final Set<Registration> consumers = ConcurrentHashMap.newKeySet();
   // Set by the first close() and never cleared: "the messenger is closed" is exactly "this future exists".
   private final AtomicReference<Future<Void>> closeFuture = new AtomicReference<>();
   // The node-left callback handed to the cluster manager. Cleared by close(): the manager keeps its
   // single listener installed until it is replaced or shut down, and the callback (the context and the
   // verticle's handler) must not pin the stopped verticle for that whole time.
   private final AtomicReference<NodeLeftTarget> nodeLeftTarget = new AtomicReference<>();
   // Serializes the close's state flip - publishing the close future, clearing the node-left callback and
   // snapshotting the registrations - against the registration steps of onMessage and onNodeLeft. Only
   // short, synchronous work happens under it: the bus registration and the cluster-manager listener call
   // are synchronous, the cluster-manager and context lookups happen before it, and every asynchronous
   // unregistration happens after it, so the lock is never held across I/O.
   private final Object lifecycleLock = new Object();

   public EventBusMessenger(Vertx vertx) {
      this.vertx = vertx;
      this.eb = vertx.eventBus();
   }

   private boolean isClosed() {
      return closeFuture.get() != null;
   }

   @Override
   public void send(String address, Object message, Consumer<Throwable> onFailure) {
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(onFailure, "onFailure");
      if (isClosed()) {
         // Report like any other message that cannot be put on the wire: callers already know how to
         // react (abort the run), instead of a new exception path escaping from every send site.
         onFailure.accept(new IllegalStateException("This messenger is closed."));
         return;
      }
      try {
         eb.send(address, message);
      } catch (RuntimeException e) {
         onFailure.accept(e);
      }
   }

   @Override
   public void publish(String address, Object message, Consumer<Throwable> onFailure) {
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(onFailure, "onFailure");
      if (isClosed()) {
         onFailure.accept(new IllegalStateException("This messenger is closed."));
         return;
      }
      try {
         eb.publish(address, message);
      } catch (RuntimeException e) {
         onFailure.accept(e);
      }
   }

   @Override
   public <T> Future<T> request(String address, Object message, long timeoutMs, Consumer<Throwable> onFailure) {
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(onFailure, "onFailure");
      if (isClosed()) {
         IllegalStateException failure = new IllegalStateException("This messenger is closed.");
         onFailure.accept(failure);
         return Future.failedFuture(failure);
      }
      try {
         Future<Message<T>> reply;
         if (timeoutMs > 0) {
            reply = eb.request(address, message, new DeliveryOptions().setSendTimeout(timeoutMs));
         } else {
            reply = eb.request(address, message);
         }
         return normalize(reply);
      } catch (RuntimeException e) {
         onFailure.accept(e);
         return Future.failedFuture(e);
      }
   }

   /**
    * The event bus reports a handler that failed the message ({@code message.fail(...)}) as a failed future
    * with a {@link ReplyException}; some paths deliver the exception as the reply body instead. A
    * {@link ReplyException} body therefore fails the future (this is also how Vert.x's own reply handling
    * treats it), and the recover step classifies both paths the same way: a
    * {@link ReplyFailure#RECIPIENT_FAILURE} is a remote rejection and becomes {@link RemoteFailureException},
    * anything else is a failure on this node and keeps its cause.
    */
   @SuppressWarnings("unchecked")
   private static <T> Future<T> normalize(Future<Message<T>> reply) {
      return (Future<T>) reply
            .map(message -> {
               Object body = message.body();
               if (body instanceof ReplyException replyException) {
                  // Not classified here: the recover below decides remote rejection vs. local failure.
                  throw replyException;
               }
               return body;
            })
            .recover(cause -> Future.failedFuture(cause instanceof ReplyException re
                  && re.failureType() == ReplyFailure.RECIPIENT_FAILURE
                        ? new RemoteFailureException(cause.getMessage())
                        : cause));
   }

   @Override
   public Subscription onMessage(String address, Consumer<IncomingMessage> handler) {
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(handler, "handler");
      if (isClosed()) {
         throw new IllegalStateException("This messenger is closed.");
      }
      // The bus call and the registry add happen as one step against the close's flip below: either
      // this registration reaches the registry before the close snapshots it - and the close then
      // waits for its unregistration and reports its failure - or the close flipped first and the
      // check inside the lock rejects before the consumer is ever handed to the bus. No registration
      // can slip past a close that already completed, only to be torn down fire-and-forget where
      // nobody awaits the outcome.
      synchronized (lifecycleLock) {
         if (isClosed()) {
            throw new IllegalStateException("This messenger is closed.");
         }
         MessageConsumer<Object> consumer = eb.consumer(address, message -> handler.accept(new IncomingMessage() {
            @Override
            public Object body() {
               return message.body();
            }

            @Override
            public void reply(Object value) {
               // Vert.x ignores this when the message has no reply address, i.e. when the sender used one-way
               // delivery; see IncomingMessage#reply.
               message.reply(value);
            }

            @Override
            public void fail(String reason) {
               // fail() delegates to reply(), so it is ignored for one-way messages as well.
               message.fail(1, reason);
            }
         }));
         Registration registration = new Registration(consumer, consumers);
         consumers.add(registration);
         return registration;
      }
   }

   @Override
   public Future<Void> close() {
      Future<Void> inFlight = closeFuture.get();
      if (inFlight != null) {
         return inFlight;
      }
      Promise<Void> completion = Promise.promise();
      List<Registration> snapshot;
      // The flip of the closed state and the snapshot of the registrations happen as one step, under
      // the same lock a registration must hold while it adds itself: from the moment closeFuture is
      // visible the snapshot is complete, so a racing registration either made it into the list - its
      // unregistration is awaited below - or it is rejected without ever having touched the bus.
      synchronized (lifecycleLock) {
         inFlight = closeFuture.get();
         if (inFlight != null) {
            // Another thread closed while this one was entering the lock.
            return inFlight;
         }
         // Publish the closed state first: from now on nothing is sent and nothing registers, while
         // below the unregistrations are still propagating.
         closeFuture.set(completion.future());
         // Release the node-left callback: nothing may be delivered through it anymore, and the references
         // it holds (the handler and its verticle) must not survive the stop.
         nodeLeftTarget.set(null);
         // Copied under the lock: each unregister removes its own entry from the live set when it
         // settles, so copying keeps the iteration below independent of those removals.
         snapshot = new ArrayList<>(consumers);
      }
      // Unregistering is asynchronous on a clustered transport. Join, not all: all would fail the close
      // on the first failed unregistration while others are still propagating, letting the caller act on
      // a half-torn-down messenger. Join waits for every unregistration and fails if any of them failed.
      List<Future<Void>> unregistrations = new ArrayList<>();
      for (Registration registration : snapshot) {
         unregistrations.add(registration.unregister());
      }
      Future.join(unregistrations).<Void> mapEmpty().onComplete(completion);
      return completion.future();
   }

   /**
    * One consumer registration. The first unregister settles a single future; every later caller - a
    * repeated unregister, or a close racing it - receives that same future, so all of them learn when the
    * unregistration has propagated through the cluster instead of an instant stand-in completion. The
    * registry entry is dropped only when the unregistration succeeds: a failed one stays, so a close
    * that runs later still awaits the same failed future and reports the failure instead of completing
    * while the consumer may still be registered somewhere.
    */
   private static final class Registration implements Subscription {
      private final MessageConsumer<Object> consumer;
      private final Set<Registration> registry;
      private final AtomicReference<Future<Void>> unregistered = new AtomicReference<>();

      Registration(MessageConsumer<Object> consumer, Set<Registration> registry) {
         this.consumer = consumer;
         this.registry = registry;
      }

      @Override
      public Future<Void> unregister() {
         Future<Void> inFlight = unregistered.get();
         if (inFlight != null) {
            return inFlight;
         }
         Promise<Void> completion = Promise.promise();
         if (unregistered.compareAndSet(null, completion.future())) {
            try {
               consumer.unregister().onComplete(ar -> {
                  if (ar.succeeded()) {
                     // Removed only on success: a failed unregistration must stay visible, so a close()
                     // that snapshots the registry later still awaits this same failed future and reports
                     // the failure instead of completing while the consumer may still be registered
                     // somewhere.
                     registry.remove(this);
                  }
                  completion.handle(ar);
               });
            } catch (Throwable t) {
               // A synchronous throw would leave the promise open forever, and a close waiting on it.
               // The registration stays in the registry for the same reason as a failed unregistration
               // above: a later close() must await this failed future, not complete without it.
               completion.tryFail(t);
            }
            return completion.future();
         }
         return unregistered.get();
      }
   }

   /**
    * @return the cluster manager, or null when this node is not clustered or the Vert.x instance does not
    *         expose one (e.g. a partial or mocked instance).
    */
   private ClusterManager clusterManager() {
      if (vertx.isClustered() && vertx instanceof VertxInternal internal) {
         return internal.clusterManager();
      }
      return null;
   }

   /**
    * The cluster manager keeps a single node listener (see {@link ClusterManager#nodeListener}): this call
    * replaces whatever listener was set on it before, and anything that sets one later replaces ours.
    */
   @Override
   public void onNodeLeft(Consumer<String> handler) {
      Objects.requireNonNull(handler, "handler");
      if (isClosed()) {
         throw new IllegalStateException("This messenger is closed.");
      }
      // Looked up before the lock, so no external lookup is held under it - these lookups are
      // substitutable in tests precisely for that reason: a test hooks the cluster-manager lookup to
      // run a close exactly inside the entry's race window, and that close then acquires the lock this
      // registration takes further below.
      ClusterManager clusterManager = clusterManager();
      if (clusterManager == null) {
         return;
      }
      // Same threading rule as onMessage: the callback is delivered on the context that registers it
      // (created if none is current), never on the cluster manager's notification thread.
      NodeLeftTarget target = new NodeLeftTarget(vertx.getOrCreateContext(), handler);
      // Storing the callback and installing the listener happen as one step against the close's flip:
      // once this messenger is closed, a racing registration must reject right here, without having
      // stored the callback and without having touched the cluster manager's single, shared listener
      // slot - that could clobber a listener a freshly started verticle has installed by then.
      synchronized (lifecycleLock) {
         if (isClosed()) {
            throw new IllegalStateException("This messenger is closed.");
         }
         nodeLeftTarget.set(target);
         clusterManager.nodeListener(new NodeLeftListener(closeFuture, nodeLeftTarget));
      }
   }

   /**
    * Static so the cluster manager - which keeps its single listener until it is replaced or shut down -
    * retains nothing but the two references below, both part of the close protocol: {@code closeFuture}
    * suppresses the delivery, and close() clears {@code nodeLeftTarget} to release the handler and its
    * verticle.
    */
   private static final class NodeLeftListener implements NodeListener {
      private final AtomicReference<Future<Void>> closeFuture;
      private final AtomicReference<NodeLeftTarget> nodeLeftTarget;

      NodeLeftListener(AtomicReference<Future<Void>> closeFuture, AtomicReference<NodeLeftTarget> nodeLeftTarget) {
         this.closeFuture = closeFuture;
         this.nodeLeftTarget = nodeLeftTarget;
      }

      @Override
      public void nodeAdded(String nodeID) {
      }

      @Override
      public void nodeLeft(String nodeID) {
         if (closeFuture.get() != null) {
            // The messenger - and with it its verticle - is closed; do not deliver to it anymore.
            return;
         }
         NodeLeftTarget target = nodeLeftTarget.get();
         if (target == null) {
            return;
         }
         // Called on the cluster manager's notification thread; hop to the registering context.
         target.context().runOnContext(nil -> {
            // Checked again here: this notification may have been queued a moment before close() ran -
            // or before a later registration replaced this target - and runOnContext queues rather than
            // inlining, so this now runs after both. It must not deliver in either case, and the
            // comparison is an identity comparison for that reason: a replacement registration's
            // handler must not be dispatched on this, older registration's context.
            NodeLeftTarget onContext = nodeLeftTarget.get();
            if (closeFuture.get() == null && onContext == target) {
               target.handler().accept(nodeID);
            }
         });
      }
   }

   /**
    * The pair the node-left listener dispatches to, held by reference so {@link #close()} can drop it and
    * release the handler (and the verticle behind it) while the cluster manager keeps the listener.
    */
   private record NodeLeftTarget(Context context, Consumer<String> handler) {
   }

   @Override
   public String nodeId() {
      ClusterManager clusterManager = clusterManager();
      return clusterManager != null ? clusterManager.getNodeId() : "in-vm";
   }

   @Override
   public boolean canReach(String nodeId) {
      if (nodeId == null) {
         // Some cluster managers hand out an unmodifiable node list whose contains(null) throws; a
         // null node is simply not a member of any cluster.
         return false;
      }
      ClusterManager clusterManager = clusterManager();
      return clusterManager == null || clusterManager.getNodes().contains(nodeId);
   }
}
