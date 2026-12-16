package io.hyperfoil.clustering.messenger;

import io.vertx.core.Future;

/**
 * A handler registration from {@link Messenger#onMessage}; unregister to stop the delivery of messages.
 * <p>
 * On a clustered transport the unregistration is asynchronous and bounded: the future completes once
 * the removal has been published to the cluster's registration registry, without waiting for a
 * synchronous acknowledgment from every remote node - not merely when the local handler stopped
 * receiving.
 * <p>
 * Unregistering more than once does nothing and does not start another removal.
 */
public interface Subscription {
   Future<Void> unregister();
}
