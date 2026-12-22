package io.hyperfoil.http.api;

import io.hyperfoil.api.connection.ResponseHandlers;
import io.netty.buffer.ByteBuf;

public interface HttpResponseHandlers extends ResponseHandlers<HttpRequest> {
   void handleStatus(HttpRequest request, int status, String reason);

   boolean requiresHandlingHeaders(HttpRequest request);

   void handleHeader(HttpRequest request, CharSequence header, CharSequence value);

   void handleBodyPart(HttpRequest request, ByteBuf data, int offset, int length, boolean isLastPart);

   void handleRawRequest(HttpRequest request, ByteBuf data, int offset, int length);

   void handleRawResponse(HttpRequest request, ByteBuf data, int offset, int length, boolean isLastPart);

   /**
    * @return {@code true} if the handlers process raw (unparsed) response bytes; when this returns
    *         {@code false} the raw response data does not have to be delivered to the handlers.
    *         The connection's event loop calls this while the session's executor owns the request,
    *         so the implementation must only read the handler configuration, never the request or
    *         session state.
    */
   default boolean requiresHandlingRawResponse(HttpRequest request) {
      return true;
   }
}
