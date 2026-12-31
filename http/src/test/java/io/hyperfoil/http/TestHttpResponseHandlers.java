package io.hyperfoil.http;

import io.hyperfoil.http.api.HttpRequest;
import io.hyperfoil.http.api.HttpResponseHandlers;
import io.netty.buffer.ByteBuf;

public class TestHttpResponseHandlers implements HttpResponseHandlers {
   @Override
   public void handleThrowable(HttpRequest request, Throwable throwable) {
   }

   @Override
   public void handleEnd(HttpRequest request, boolean executed, long responseTimestampNanos) {
   }

   @Override
   public void handleStatus(HttpRequest request, int status, String reason) {
   }

   @Override
   public boolean requiresHandlingHeaders(HttpRequest request) {
      return false;
   }

   @Override
   public void handleHeader(HttpRequest request, CharSequence header, CharSequence value) {
   }

   @Override
   public void handleBodyPart(HttpRequest request, ByteBuf data, int offset, int length, boolean isLastPart) {
   }

   @Override
   public void handleRawRequest(HttpRequest request, ByteBuf data, int offset, int length) {
   }

   @Override
   public void handleRawResponse(HttpRequest request, ByteBuf data, int offset, int length, boolean isLastPart) {
   }
}