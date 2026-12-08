package io.hyperfoil.clustering.messenger;

import java.util.function.Consumer;

import io.vertx.core.Future;

/**
 * Sends and receives messages between the controller and agents, hiding the underlying transport.
 * <p>
 * A request has three possible outcomes:
 * <ul>
 * <li>Succeeds with the reply value.</li>
 * <li>Fails with {@link RemoteFailureException}: the remote handler rejected it with
 * {@link IncomingMessage#fail(String)}. Details are in the remote node's log.</li>
 * <li>Fails with another exception: the message never reached a handler (encoding error,
 * no handler, or timeout). This is a local failure on the sender.</li>
 * </ul>
 * <p>
 * Handlers registered with {@link #onMessage} run on the context that registered them.
 */
public interface Messenger {
   /**
    * Sends a message without waiting for a reply.
    *
    * @param onFailure called if the message cannot be sent at all (for example, serialization fails).
    *        The caller should abort the run so results are not missing data.
    */
   void send(String address, Object message, Consumer<Throwable> onFailure);

   /**
    * Sends a message to all handlers registered on the address.
    *
    * @param onFailure same as {@link #send}.
    */
   void publish(String address, Object message, Consumer<Throwable> onFailure);

   /**
    * Sends a message and waits for one reply using the default timeout.
    * Send failures are reported only through the returned future.
    */
   default <T> Future<T> request(String address, Object message) {
      return request(address, message, 0, e -> {
      });
   }

   /**
    * Sends a message and waits for one reply using the default timeout.
    *
    * @param onFailure same as {@link #send}.
    */
   default <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
      return request(address, message, 0, onFailure);
   }

   /**
    * Sends a message and waits for one reply. Send failures are reported only through the returned future.
    *
    * @param timeoutMs reply timeout in milliseconds; zero or less uses the default timeout.
    */
   default <T> Future<T> request(String address, Object message, long timeoutMs) {
      return request(address, message, timeoutMs, e -> {
      });
   }

   /**
    * Sends a message and waits for one reply.
    *
    * @param timeoutMs reply timeout in milliseconds; zero or less uses the default timeout.
    * @param onFailure same as {@link #send}.
    */
   <T> Future<T> request(String address, Object message, long timeoutMs, Consumer<Throwable> onFailure);

   /**
    * Registers a handler for messages sent to the address.
    *
    * @return a subscription to unregister the handler later.
    */
   Subscription onMessage(String address, Consumer<IncomingMessage> handler);

   /**
    * Registers a callback for when a node leaves the cluster. Does nothing in local mode.
    * <p>
    * Runs on the transport's notification thread, not the event loop. Switch to the verticle context
    * (for example, {@code context.runOnContext}) before changing verticle state.
    */
   void onNodeLeft(Consumer<String> handler);

   /**
    * @return this node's cluster ID, sent in the agent hello message.
    */
   String nodeId();

   /**
    * @return {@code true} if this transport can currently send messages to the node.
    */
   boolean canReach(String nodeId);
}
