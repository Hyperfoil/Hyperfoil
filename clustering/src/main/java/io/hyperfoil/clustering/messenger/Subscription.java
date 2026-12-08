package io.hyperfoil.clustering.messenger;

/**
 * A handler registration from {@link Messenger#onMessage}; unregister to stop the delivery of messages.
 */
public interface Subscription {
   void unregister();
}
