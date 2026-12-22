package io.hyperfoil.clustering.messenger;

import java.util.Objects;
import java.util.function.Consumer;

import io.vertx.core.Context;
import io.vertx.core.Future;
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
public class EventBusMessenger extends AbstractMessenger {
   private final Vertx vertx;
   private final EventBus eb;

   public EventBusMessenger(Vertx vertx) {
      this.vertx = vertx;
      this.eb = vertx.eventBus();
   }

   @Override
   public void send(String address, Object message, Consumer<Throwable> onFailure) {
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(onFailure, "onFailure");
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
      try {
         eb.publish(address, message);
      } catch (RuntimeException e) {
         onFailure.accept(e);
      }
   }

   @Override
   public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(onFailure, "onFailure");
      try {
         Future<Message<T>> reply = eb.request(address, message);
         return normalize(reply);
      } catch (RuntimeException e) {
         onFailure.accept(e);
         return Future.failedFuture(e);
      }
   }

   @Override
   public <T> Future<T> request(String address, Object message, long timeoutMs, Consumer<Throwable> onFailure) {
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(onFailure, "onFailure");
      if (timeoutMs < 1) {
         // The transport has no "no timeout"; a non-positive value is a configuration error, and the
         // default timeout would silently hide it.
         throw new IllegalArgumentException("Timeout must be positive: " + timeoutMs);
      }
      try {
         Future<Message<T>> reply = eb.request(address, message, new DeliveryOptions().setSendTimeout(timeoutMs));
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
      MessageConsumer<Object> consumer = eb.consumer(address,
            message -> handler.accept(new BusIncomingMessage(message)));
      return new BusSubscription(consumer);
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

   @Override
   public void onNodeLeft(Consumer<String> handler) {
      Objects.requireNonNull(handler, "handler");
      ClusterManager clusterManager = clusterManager();
      if (clusterManager == null) {
         return;
      }
      // Same threading rule as onMessage: the callback is delivered on the context that registers it
      // (created if none is current), never on the cluster manager's notification thread.
      clusterManager.nodeListener(new BusNodeLeftListener(vertx.getOrCreateContext(), handler));
   }

   @Override
   public String nodeId() {
      ClusterManager clusterManager = clusterManager();
      return clusterManager != null ? clusterManager.getNodeId() : "in-vm";
   }

   @Override
   public boolean canReach(String nodeId) {
      ClusterManager clusterManager = clusterManager();
      return clusterManager == null || clusterManager.getNodes().contains(nodeId);
   }

   /** One received event-bus message, exposed to the {@link Messenger} handler. */
   private record BusIncomingMessage(Message<Object> message) implements IncomingMessage {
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
   }

   private record BusSubscription(MessageConsumer<Object> consumer) implements Subscription {
      @Override
      public Future<Void> unregister() {
         return consumer.unregister();
      }
   }

   /** Hops the node-left notification from the cluster manager's thread onto the registering context. */
   private record BusNodeLeftListener(Context context, Consumer<String> handler) implements NodeListener {
      @Override
      public void nodeAdded(String nodeID) {
      }

      @Override
      public void nodeLeft(String nodeID) {
         // Called on the cluster manager's notification thread; hop to the registering context.
         context.runOnContext(nil -> handler.accept(nodeID));
      }
   }
}
