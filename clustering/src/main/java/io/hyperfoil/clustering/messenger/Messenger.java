package io.hyperfoil.clustering.messenger;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

import io.hyperfoil.core.util.CountDown;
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
 * runs synchronously on that thread. The unregistration completion, {@link Subscription#unregister()},
 * is the exception: it guarantees no particular thread or context, so handlers chained onto it must
 * not touch state that is bound to one thread; hop to the caller's own context first.
 * <p>
 * Implementations extend {@link AbstractMessenger}, which implements the derived request overloads.
 */
public interface Messenger {
   /**
    * Sends a message without waiting for a reply.
    *
    * @param onFailure invoked when the message cannot be put on the wire, for example because
    *        serialization fails or the transport cannot write it. Runs synchronously on the calling
    *        thread when the failure happens on the spot; a failure the transport reports asynchronously
    *        runs on the transport's context. The caller should abort the run so results are not missing
    *        data. Once the message is on the wire there is no delivery report: one-way delivery cannot
    *        confirm that a peer received it.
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
    * Sends a message and waits for one reply using the transport's default timeout. Every failure,
    * including a message that could not be sent, is reported through the returned future. If the
    * transport throws or returns null, the returned future fails instead.
    *
    * @throws NullPointerException if {@code address} is null.
    */
   <T> Future<T> request(String address, Object message);

   /**
    * Sends a message and waits for one reply using the transport's default timeout.
    *
    * @param onFailure same as {@link #send}: invoked only when the message cannot be put on the
    *        wire (for example, serialization or a write failure). It runs synchronously on the calling
    *        thread when the failure happens on the spot, before the returned future reports the
    *        failure; a failure the transport reports asynchronously runs on the transport's context.
    *        A caller that must not lose data can thus tell a lost message from a failed exchange. It
    *        is not invoked for reply failures - a reply timeout, no handler on the address, or the
    *        remote handler rejecting the message. A transmission failure fails the returned future
    *        as well.
    * @throws NullPointerException if {@code address} or {@code onFailure} is null.
    */
   <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure);

   /**
    * Sends a message and waits for one reply. If the transport throws or returns null, the
    * returned future fails instead.
    *
    * @param timeoutMs reply timeout in milliseconds; must be positive.
    * @throws IllegalArgumentException if {@code timeoutMs} is not positive.
    * @throws NullPointerException if {@code address} is null.
    */
   <T> Future<T> request(String address, Object message, long timeoutMs);

   /**
    * Sends a message and waits for one reply.
    *
    * @param timeoutMs reply timeout in milliseconds; must be positive, and replaces the transport's
    *        default timeout.
    * @param onFailure same as {@link #request(String, Object, Consumer)}.
    * @throws IllegalArgumentException if {@code timeoutMs} is not positive.
    * @throws NullPointerException if {@code address} or {@code onFailure} is null.
    */
   <T> Future<T> request(String address, Object message, long timeoutMs, Consumer<Throwable> onFailure);

   /**
    * Sends a message the recipient must confirm and runs {@code abort} when it does not: the
    * message could not be sent, the reply timed out, nobody listens on the address, or the
    * recipient rejected the body. Without the abort the peer would wait forever for data that
    * never comes. Uses the transport's default reply timeout.
    * <p>
    * A throw from the abort is logged and never reaches the caller; the returned future keeps the
    * reply's own failure. A RuntimeException is swallowed. An Error goes to the reply future's
    * dispatch: with a Vert.x context it reaches the context's exception handler, without one it is
    * dropped. A failure that settles on the spot, from a transport that throws or returns null,
    * runs the abort before this method returns, and an Error the abort throws is dropped.
    *
    * @param what names the exchange in the abort, e.g. "the agent-ready notification".
    * @param abort runs with {@code what} and the failure cause; it usually fails the run.
    * @return the reply, for the caller that needs it.
    * @throws NullPointerException if {@code address}, {@code what} or {@code abort} is null.
    */
   <T> Future<T> request(String address, Object message, String what, BiConsumer<String, Throwable> abort);

   /**
    * Same as {@link #request(String, Object, String, BiConsumer)}, and counts the exchange on
    * {@code countDown}: the entry is taken here and released when the reply settles, even if the
    * abort throws.
    * <p>
    * The count completes when every exchange settled, not when every reply was processed: the
    * entry is released when the reply settles, before any handler the caller attaches to the
    * returned future runs.
    * <p>
    * The caller must hold an entry of its own while sending: an exchange that settles on the spot
    * releases its entry before this method returns, so without the caller's entry the count could
    * complete while the caller is still sending.
    *
    * @param what same as {@link #request(String, Object, String, BiConsumer)}.
    * @param countDown counts the exchange: the entry is taken here and released when the reply
    *        settles, on the caller's context when there is one. Not thread-safe: on a plain
    *        thread, the reply must settle on the calling thread.
    * @param abort same as {@link #request(String, Object, String, BiConsumer)}.
    * @return the reply, for the caller that needs it.
    * @throws NullPointerException if {@code address}, {@code what}, {@code countDown} or
    *         {@code abort} is null.
    * @throws IllegalStateException if {@code countDown} has already fired.
    */
   <T> Future<T> request(String address, Object message, String what, CountDown countDown,
         BiConsumer<String, Throwable> abort);

   /**
    * Registers a handler for messages sent to the address.
    *
    * @return a subscription to unregister the handler later. Unregistering twice does nothing.
    * @throws NullPointerException if {@code address} or {@code handler} is null.
    */
   Subscription onMessage(String address, Consumer<IncomingMessage> handler);

   /**
    * Registers a callback for when a node leaves the cluster. Does nothing in local mode.
    * <p>
    * The callback runs on the Vert.x context that performs the registration - the same rule as
    * {@link #onMessage}, and a context is created if none is current - never on the transport's own
    * notification thread, so verticle state can be touched directly.
    * <p>
    * The transport keeps a single such listener: a later registration, here or directly on the
    * transport, replaces an earlier one without warning.
    *
    * @throws NullPointerException if {@code handler} is null.
    */
   void onNodeLeft(Consumer<String> handler);

   /**
    * @return this node's cluster ID, sent in the agent hello message.
    */
   String nodeId();

   /**
    * @return {@code true} if this transport can currently send messages to the node.
    * @throws NullPointerException if {@code nodeId} is null.
    */
   boolean canReach(String nodeId);
}
