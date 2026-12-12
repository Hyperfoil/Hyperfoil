package io.hyperfoil.clustering.messenger;

/**
 * A message received by a handler registered with {@link Messenger#onMessage}.
 */
public interface IncomingMessage {
   /**
    * @return the decoded message body, or {@code null} if it could not be decoded
    *         (for example, due to a Hyperfoil version mismatch).
    */
   Object body();

   /**
    * Sends a reply back to the sender.
    * <p>
    * Does nothing if the message was sent one-way (for example, with {@link Messenger#send}),
    * since handlers may not know whether a reply is expected.
    */
   void reply(Object value);

   /**
    * Rejects the message and fails the sender's request with the given reason.
    * Use this instead of throwing an exception, which leaves the sender waiting until timeout.
    * <p>
    * Does nothing if the message was sent one-way.
    */
   void fail(String reason);
}
