package io.hyperfoil.clustering.messenger;

import java.util.Objects;
import java.util.function.Consumer;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.EventBus;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.MessageCodec;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.eventbus.MessageConsumerOptions;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.core.eventbus.impl.EventBusImpl;
import io.vertx.core.eventbus.impl.MessageImpl;
import io.vertx.core.internal.VertxInternal;
import io.vertx.core.spi.cluster.ClusterManager;
import io.vertx.core.spi.cluster.NodeListener;

/**
 * {@link Messenger} over the Vert.x event bus, clustered or local. The message classes keep their
 * {@link io.hyperfoil.clustering.messages.ObjectCodec codecs}, and the addresses are the event-bus addresses
 * (see {@link io.hyperfoil.clustering.Feeds}).
 * <p>
 * Every message is first passed through its codec on the caller's stack: in a cluster, Vert.x normally
 * encodes when the connection writes, which can be after the send method returned. A serialization failure
 * must be caught here and handed to the caller instead of escaping: in a benchmarking tool, losing a
 * message (like statistics) makes the final results invalid. Sends and publishes also observe the write
 * future, so a failure the transport reports asynchronously reaches the caller too.
 * <p>
 * This class is not on the benchmark hot path; it only carries control messages (per phase change, per
 * statistics period) between the controller and the agents.
 */
public class EventBusMessenger extends AbstractMessenger {
   private final Vertx vertx;
   private final EventBus eb;
   private volatile Context fallbackContext;

   public EventBusMessenger(Vertx vertx) {
      this.vertx = vertx;
      this.eb = vertx.eventBus();
   }

   @Override
   public void send(String address, Object message, Consumer<Throwable> onFailure) {
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(onFailure, "onFailure");
      Future<Void> write;
      try {
         preflight(address, message);
         // The write future also reports failures that happen after this method returns, such as an
         // encoding error on a clustered connection that is still being established.
         write = Objects.requireNonNull(eb.sender(address).write(message), "write returned null");
      } catch (RuntimeException e) {
         reportLocalFailure(e, onFailure);
         return;
      }
      // A contextless failed future runs this on the caller's stack. Keep it outside the catch, so a
      // throw from onFailure is not mistaken for a send failure and reported a second time.
      observeLocalFailures(write, onFailure);
   }

   @Override
   public void publish(String address, Object message, Consumer<Throwable> onFailure) {
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(onFailure, "onFailure");
      Future<Void> write;
      try {
         preflight(address, message);
         write = Objects.requireNonNull(eb.publisher(address).write(message), "write returned null");
      } catch (RuntimeException e) {
         reportLocalFailure(e, onFailure);
         return;
      }
      observeLocalFailures(write, onFailure);
   }

   @Override
   public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(onFailure, "onFailure");
      Future<T> result;
      try {
         preflight(address, message);
         Future<Message<T>> reply = Objects.requireNonNull(eb.request(address, message), "request returned null");
         result = normalize(reply);
      } catch (RuntimeException e) {
         reportLocalFailure(e, onFailure);
         return Future.failedFuture(e);
      }
      return observeLocalFailures(result, onFailure);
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
      Future<T> result;
      try {
         preflight(address, message);
         Future<Message<T>> reply = Objects.requireNonNull(
               eb.request(address, message, new DeliveryOptions().setSendTimeout(timeoutMs)), "request returned null");
         result = normalize(reply);
      } catch (RuntimeException e) {
         reportLocalFailure(e, onFailure);
         return Future.failedFuture(e);
      }
      return observeLocalFailures(result, onFailure);
   }

   /**
    * Reports failures that are not replies from the recipient. A {@link ReplyException} is how the event bus
    * reports protocol outcomes such as no handler, a timeout, or a remote failure; these are not local write
    * failures. A one-way send with no listener therefore stays a fire-and-forget send, as it was with
    * {@code EventBus.send}/{@code publish}.
    */
   private static <T> Future<T> observeLocalFailures(Future<T> future, Consumer<Throwable> onFailure) {
      future.onFailure(cause -> reportLocalFailure(cause, onFailure));
      return future;
   }

   private static void reportLocalFailure(Throwable cause, Consumer<Throwable> onFailure) {
      if (!(cause instanceof ReplyException) && !(cause instanceof RemoteFailureException)) {
         onFailure.accept(cause);
      }
   }

   /**
    * Runs the codec on the caller's stack before the event bus can hand the message to another thread.
    * Clustered encoding happens when the connection writes, which can be after the send method returned.
    * In local mode only {@code transform} runs, so that is the operation to check.
    */
   @SuppressWarnings("unchecked")
   private void preflight(String address, Object message) {
      if (eb instanceof EventBusImpl impl) {
         boolean local = !vertx.isClustered();
         MessageImpl<?, ?> msg = impl.createMessage(true, local, address, null, message, null);
         MessageCodec<Object, Object> codec = (MessageCodec<Object, Object>) msg.codec();
         if (local) {
            codec.transform(message);
         } else {
            codec.encodeToWire(Buffer.buffer(), message);
         }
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
      MessageConsumer<Object> consumer;
      if (eb instanceof EventBusImpl impl) {
         // EventBus.consumer(address, handler) creates a fresh context on every call from a plain thread.
         // Pin the registration to the same fallback context as onNodeLeft so the two cannot run
         // concurrently against the caller's state.
         consumer = impl.consumer(registrationContext(), new MessageConsumerOptions().setAddress(address));
         consumer.handler(message -> dispatch(message, handler));
      } else {
         // Partial or mocked event buses do not expose the context-aware overload.
         consumer = eb.consumer(address, message -> dispatch(message, handler));
      }
      return new BusSubscription(consumer);
   }

   private void dispatch(Message<Object> message, Consumer<IncomingMessage> handler) {
      BusIncomingMessage incoming = new BusIncomingMessage(message);
      try {
         handler.accept(incoming);
      } catch (RuntimeException | Error e) {
         // Vert.x does not turn an exception from a message handler into a failed reply. Without this,
         // a request caller waits for the reply timeout instead of learning that the handler failed.
         try {
            incoming.failIfUnanswered(e);
         } catch (RuntimeException | Error failure) {
            e.addSuppressed(failure);
         }
         throw e;
      }
   }

   /**
    * Returns the current context when it belongs to this Vert.x instance, or one context shared by all
    * registrations made without one. Using {@code Vertx.getOrCreateContext()} directly would give each
    * registration a different {@link Context} object and, across different threads, potentially a
    * different event loop.
    */
   private Context registrationContext() {
      Context current = Vertx.currentContext();
      if (current != null && current.owner() == vertx) {
         return current;
      }
      // A context owned by another Vert.x instance must not be used for this messenger.
      Context context = fallbackContext;
      if (context == null) {
         synchronized (this) {
            context = fallbackContext;
            if (context == null) {
               context = vertx.getOrCreateContext();
               fallbackContext = context;
            }
         }
      }
      return context;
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
      clusterManager.nodeListener(new BusNodeLeftListener(registrationContext(), handler));
   }

   @Override
   public String nodeId() {
      ClusterManager clusterManager = clusterManager();
      return clusterManager != null ? clusterManager.getNodeId() : "in-vm";
   }

   @Override
   public boolean canReach(String nodeId) {
      Objects.requireNonNull(nodeId, "nodeId");
      ClusterManager clusterManager = clusterManager();
      return clusterManager == null || clusterManager.getNodes().contains(nodeId);
   }

   /** One received event-bus message, exposed to the {@link Messenger} handler. */
   private final class BusIncomingMessage implements IncomingMessage {
      private final Message<Object> message;
      private final Object answerLock = new Object();
      private boolean answered;

      private BusIncomingMessage(Message<Object> message) {
         this.message = message;
      }

      @Override
      public Object body() {
         return message.body();
      }

      @Override
      public void reply(Object value) {
         try {
            synchronized (answerLock) {
               if (answered) {
                  return;
               }
            }
            // Vert.x ignores this when the message has no reply address, i.e. when the sender used
            // one-way delivery; see IncomingMessage#reply.
            if (message.replyAddress() != null) {
               preflight(message.replyAddress(), value);
            }
            synchronized (answerLock) {
               if (answered) {
                  return;
               }
               message.reply(value);
               answered = true;
            }
         } catch (RuntimeException | Error e) {
            // The reply may run after the handler returned, so dispatch() cannot catch this.
            try {
               failIfUnanswered(e);
            } catch (RuntimeException | Error failure) {
               e.addSuppressed(failure);
            }
            throw e;
         }
      }

      @Override
      public void fail(String reason) {
         synchronized (answerLock) {
            if (answered) {
               return;
            }
            // fail() delegates to reply(), so it is ignored for one-way messages as well.
            message.fail(1, reason);
            answered = true;
         }
      }

      void failIfUnanswered(Throwable failure) {
         synchronized (answerLock) {
            if (answered) {
               return;
            }
            answered = true;
            message.fail(1, failure.toString());
         }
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
