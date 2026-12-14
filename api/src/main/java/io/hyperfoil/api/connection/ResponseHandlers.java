package io.hyperfoil.api.connection;

public interface ResponseHandlers<R extends Request> {
   void handleThrowable(R request, Throwable throwable);

   /**
    * @param request Request.
    * @param executed True if the request was sent to the server, false if it was intercepted and cancelled.
    * @param responseTimestampNanos {@link System#nanoTime()} captured where the response was fully
    *        received and parsed, after the status, header and body handlers ran and before the
    *        completion handlers run. Not used when {@code executed} is false.
    */
   void handleEnd(R request, boolean executed, long responseTimestampNanos);
}
