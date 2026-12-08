package io.hyperfoil.clustering.messenger;

import java.util.function.Consumer;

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
public class EventBusMessenger implements Messenger {
   private final Vertx vertx;
   private final EventBus eb;

   public EventBusMessenger(Vertx vertx) {
      this.vertx = vertx;
      this.eb = vertx.eventBus();
   }

   @Override
   public void send(String address, Object message, Consumer<Throwable> onFailure) {
      try {
         eb.send(address, message);
      } catch (RuntimeException e) {
         onFailure.accept(e);
      }
   }

   @Override
   public void publish(String address, Object message, Consumer<Throwable> onFailure) {
      try {
         eb.publish(address, message);
      } catch (RuntimeException e) {
         onFailure.accept(e);
      }
   }

   @Override
   public <T> Future<T> request(String address, Object message, long timeoutMs, Consumer<Throwable> onFailure) {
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
    * The event bus reports a handler that failed the message ({@code message.fail(...)}) as a failed future with
    * a {@link ReplyException} of type {@link ReplyFailure#RECIPIENT_FAILURE}; some paths deliver the exception
    * as the reply body instead. Both mean the remote node rejected the message, so both are normalized to
    * {@link RemoteFailureException}: whatever the delivery path, callers see one failure kind.
    */
   @SuppressWarnings("unchecked")
   private static <T> Future<T> normalize(Future<Message<T>> reply) {
      return (Future<T>) reply
            .map(message -> {
               Object body = message.body();
               if (body instanceof ReplyException) {
                  throw new RemoteFailureException(((ReplyException) body).getMessage());
               }
               return body;
            })
            .recover(cause -> Future.failedFuture(
                  cause instanceof ReplyException && ((ReplyException) cause).failureType() == ReplyFailure.RECIPIENT_FAILURE
                        ? new RemoteFailureException(cause.getMessage())
                        : cause));
   }

   @Override
   public Subscription onMessage(String address, Consumer<IncomingMessage> handler) {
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
      return consumer::unregister;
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
      ClusterManager clusterManager = clusterManager();
      if (clusterManager == null) {
         return;
      }
      clusterManager.nodeListener(new NodeListener() {
         @Override
         public void nodeAdded(String nodeID) {
         }

         @Override
         public void nodeLeft(String nodeID) {
            // Invoked on the cluster manager's notification thread, not on the event loop; see Messenger#onNodeLeft.
            handler.accept(nodeID);
         }
      });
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
}
