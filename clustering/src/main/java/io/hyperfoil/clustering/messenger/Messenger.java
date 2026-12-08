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
 * Callbacks and returned futures align with the caller's threading: invoked on a Vert.x context, a
 * method's future settles on that context, and so do the handlers registered with {@link #onMessage}
 * and the node-left callbacks (a context is created if none is current), so a caller on a verticle
 * context may touch verticle state directly inside every callback. Invoked on a plain thread, a
 * callback firing on the spot - {@code onFailure} for a message that cannot be put on the wire -
 * runs synchronously on that thread. The shared teardown completions, {@link #close()} and
 * {@link Subscription#unregister()}, are the exception: they guarantee no particular thread or
 * context. An empty or already-settled completion - and any caller joining one - invokes its handler
 * synchronously on that caller's own thread, a completion combining several unregistrations follows
 * whichever of them finishes last, and a synchronous failure settles on the failing caller's thread.
 * Handlers chained onto these completions must not touch state that is bound to one thread; hop to
 * the caller's own context first.
 */
public interface Messenger {
   /**
    * Sends a message without waiting for a reply.
    *
    * @param onFailure invoked when the message cannot be put on the wire, for example because
    *        serialization fails or the messenger is {@linkplain #close() closed}. Runs synchronously
    *        on the calling thread when the failure happens on the spot. The caller should abort the
    *        run so results are not missing data. Once the message is on the wire there is no failure
    *        report: one-way delivery cannot fail later.
    * @throws NullPointerException if {@code address} or {@code onFailure} is null.
    */
   void send(String address, Object message, Consumer<Throwable> onFailure);

   /**
    * Sends a message to all handlers registered on the address.
    *
    * @param onFailure same as {@link #send}.
    */
   void publish(String address, Object message, Consumer<Throwable> onFailure);

   /**
    * Sends a message and waits for one reply using the default timeout. All failures, including a
    * message that could not be put on the wire, are reported through the returned future.
    */
   default <T> Future<T> request(String address, Object message) {
      return request(address, message, 0, e -> {
      });
   }

   /**
    * Sends a message and waits for one reply using the default timeout.
    *
    * @param onFailure same as {@link #request(String, Object, long, Consumer)}.
    */
   default <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
      return request(address, message, 0, onFailure);
   }

   /**
    * Sends a message and waits for one reply. All failures, including a message that could not be put
    * on the wire, are reported through the returned future.
    */
   default <T> Future<T> request(String address, Object message, long timeoutMs) {
      return request(address, message, timeoutMs, e -> {
      });
   }

   /**
    * Sends a message and waits for one reply.
    *
    * @param timeoutMs reply timeout in milliseconds; zero or less uses the default timeout.
    * @param onFailure same as {@link #send}: invoked only when the message cannot be put on the
    *        wire (for example, serialization fails or the messenger is {@linkplain #close() closed}).
    *        It runs synchronously on the calling thread when the failure happens on the spot, before
    *        the returned future reports the failure, so a caller that must not lose data can tell a
    *        lost message from a failed exchange. It is not invoked for reply failures - a reply
    *        timeout, no handler on the address, or the remote handler rejecting the message. A
    *        transmission failure fails the returned future as well.
    * @throws NullPointerException if {@code address} or {@code onFailure} is null.
    */
   <T> Future<T> request(String address, Object message, long timeoutMs, Consumer<Throwable> onFailure);

   /**
    * Registers a handler for messages sent to the address.
    *
    * @return a subscription to unregister the handler later. Unregistering twice, or after
    *         {@link #close}, does nothing.
    */
   Subscription onMessage(String address, Consumer<IncomingMessage> handler);

   /**
    * Stops delivering messages to every handler registered with {@link #onMessage} on this messenger
    * and releases the transport resources it holds. Called when the verticle using the messenger stops,
    * so teardown does not depend on the transport cleaning up after the verticle by itself (an
    * event-bus consumer is unregistered with its verticle; a socket-based transport would keep its
    * sockets open).
    * <p>
    * The returned future completes when the handlers can receive no more messages anywhere. On a
    * clustered transport the unregistration is asynchronous and bounded: its future completes once the
    * removal has been published to the cluster's registration registry, without waiting for a
    * synchronous acknowledgment from every remote node. Chain the rest of the verticle teardown onto
    * it so the verticle's stop future cannot complete while messages still arrive.
    * <p>
    * Nothing can be registered on a closed messenger, and nothing can be sent either: send, publish and
    * request report an {@link IllegalStateException} exactly like any other message that cannot be put
    * on the wire - through {@code onFailure}, and for request also through the failed future. Repeated
    * close calls return the same completion. Handlers registered through another instance, or directly
    * on the transport, are not affected.
    *
    * @return completion of the teardown: waits until every unregistration settled, and fails if any
    *         of them failed.
    */
   Future<Void> close();

   /**
    * Registers a callback for when a node leaves the cluster. Does nothing in local mode.
    * <p>
    * The callback runs on the Vert.x context that performs the registration - the same rule as
    * {@link #onMessage}, and a context is created if none is current - never on the transport's own
    * notification thread, so verticle state can be touched directly.
    * <p>
    * The transport keeps a single such listener: a later registration, here or directly on the
    * transport, replaces an earlier one without warning.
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
