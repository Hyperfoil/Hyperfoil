package io.hyperfoil.http;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.hyperfoil.api.collection.LimitedPool;
import io.hyperfoil.api.config.Scenario;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.core.data.LimitedPoolResource;
import io.hyperfoil.http.api.HttpConnection;
import io.hyperfoil.http.api.HttpRequest;

public class HttpRequestPool extends LimitedPoolResource<HttpRequest> {
   private static final Logger log = LogManager.getLogger(HttpRequestPool.class);
   private static final boolean trace = log.isTraceEnabled();
   public static final Session.ResourceKey<LimitedPoolResource<HttpRequest>> KEY = new Key<>();

   public HttpRequestPool(Scenario scenario, Session session, boolean httpCacheEnabled) {
      super(scenario.maxRequests(), HttpRequest.class, () -> new HttpRequest(session, httpCacheEnabled));
   }

   public static LimitedPool<HttpRequest> get(Session session) {
      return session.getResource(KEY);
   }

   @Override
   public void onSessionReset(Session session) {
      if (!isFull()) {
         // We can't guarantee that requests will be back in session's requestPool when it terminates
         // because if the requests did timeout (calling handlers and eventually letting the session terminate)
         // it might still be held in the connection.
         for (HttpRequest request : (HttpRequest[]) originalObjects) {
            // We won't issue the warning for invalid requests because these are likely not in flight anymore
            // and we are stopping the session exactly due to the invalid request.
            if (!request.isCompleted() && request.isValid()) {
               session.phase().notifyRequestsInFlight();
               break;
            }
         }
         cancelRequests();
      }
      super.onSessionReset(session);
   }

   private void cancelRequests() {
      // We need to close all connections used to ongoing requests, despite these might
      // carry requests from independent phases/sessions
      for (HttpRequest request : (HttpRequest[]) originalObjects) {
         if (!request.isCompleted()) {
            // When one of the handlers calls Session.stop() it may terminate the phase completely,
            // sending stats before recording the invalid request in HttpResponseHandlersImpl.handleEnd().
            // That's why we record it here instead and mark the request as completed (to recording the stats twice)
            if (!request.isValid()) {
               request.statistics().addInvalid(request, request.session);
            }
            if (trace) {
               log.trace("Canceling request {} to {}", request, request.connection());
            }
            request.setCompleting();
            // Close the connection only if this request is still in flight on it. Once the connection's
            // event loop finishes the request and returns the connection to the pool, another session
            // may reuse it. Let the connection decide on its own event loop so the check and close are
            // serialized with completion cleanup. See HttpRequest#onEnd.
            // Read the field once so the null check and method call use the same reference.
            HttpConnection connection = request.connection();
            if (connection != null) {
               connection.closeIfInFlight(request);
            }
            if (!request.isCompleted()) {
               // Connection.close() cancels everything in flight but if this is called
               // from handleEnd() the request is not in flight anymore
               log.trace("#{} Connection close did not complete the request.",
                     request.session != null ? request.session.uniqueId() : 0);
               request.setCompleted();
               request.release();
            }
         }
      }
   }
}
