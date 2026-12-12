package io.hyperfoil.clustering.messenger;

/**
 * Thrown when a request reaches the remote node and its handler rejects it with
 * {@link IncomingMessage#fail(String)}.
 * <p>
 * The exception message is the error text from the remote node. Check the remote
 * node's log for full details.
 * <p>
 * This exception has no stack trace. The transport only sends the error text, not
 * the remote stack trace. A local stack trace would only point to the sender's
 * code, not the real error.
 * <p>
 * Other failures (encoding errors, no handler on the address, or timeouts) happen
 * on the sending node and keep their original exception instead.
 */
public class RemoteFailureException extends RuntimeException {
   public RemoteFailureException(String reason) {
      super(reason, null, false, false);
   }
}
