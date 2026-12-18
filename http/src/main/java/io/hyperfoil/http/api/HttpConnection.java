package io.hyperfoil.http.api;

import java.util.function.BiConsumer;
import java.util.function.BiFunction;

import io.hyperfoil.api.connection.Connection;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.http.config.Http;
import io.netty.buffer.ByteBuf;

/**
 * @author <a href="mailto:julien@julienviet.com">Julien Viet</a>
 */
public interface HttpConnection extends Connection {

   void attach(HttpConnectionPool pool);

   void request(HttpRequest request,
         BiConsumer<Session, HttpRequestWriter>[] headerAppenders,
         boolean injectHostHeader,
         BiFunction<Session, Connection, ByteBuf> bodyGenerator);

   HttpRequest dispatchedRequest();

   HttpRequest peekRequest(int streamId);

   boolean removeRequest(int streamId, HttpRequest request);

   /**
    * Closes this connection only if the given request is still in flight on it. Used when
    * resetting a session with active requests: the connection may have already finished the
    * request and returned to the pool, where another session can reuse it. Both the check and
    * the close run on this connection's event loop, so they cannot race with the completion
    * that removes the request and releases the connection.
    */
   void closeIfInFlight(HttpRequest request);

   boolean isSecure();

   HttpVersion version();

   Http config();

   HttpConnectionPool pool();

   /**
    * @return Timestamp form System.nanotime()
    */
   long lastUsed();

   enum Status {
      OPEN,
      CLOSING,
      CLOSED,
   }
}
