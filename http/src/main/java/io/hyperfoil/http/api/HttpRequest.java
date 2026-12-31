package io.hyperfoil.http.api;

import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.message.FormattedMessage;

import io.hyperfoil.api.connection.Connection;
import io.hyperfoil.api.connection.Request;
import io.hyperfoil.api.session.SequenceInstance;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.session.SessionStopException;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.core.impl.EventLoops;
import io.hyperfoil.http.HttpRequestPool;
import io.hyperfoil.http.statistics.HttpStats;
import io.hyperfoil.impl.Util;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.util.AsciiString;
import io.netty.util.CharsetUtil;
import io.netty.util.concurrent.EventExecutor;

/**
 * A single HTTP request with its response handlers.
 * <p>
 * The connection parses the response and calls the dispatch methods, such as {@link #onStatus}.
 * The handlers run on the session's executor: inline when the caller is already on that
 * executor, queued on it otherwise. Sessions share the event loop with their connections, so
 * the inline path is the common case. The executor runs the queued events in order, so the
 * handlers see the events in the order the connection parsed them.
 * <p>
 * Byte buffers referenced by queued events are pinned when the event is created (on the
 * connection's event loop) and released once the handler completes, or when the session executor
 * rejects the event because it is already shut down (benchmark teardown); see
 * {@link EventLoops.Droppable#onDrop}. The rejection does not propagate to the connection's
 * event loop, so the cancellation loops there keep running. Body parts are delivered as a
 * retained slice of the explicit [offset, offset + length) range: the bytes are shared with the
 * original buffer, but the slice owns its indices. The handler machinery and the processors read
 * and reset those indices on the session executor, while the connection's parse may keep
 * advancing the parent's indices after the dispatch. Raw data is copied into a buffer owned by
 * the event, because the connection may keep consuming or rewriting the original buffer after
 * the event is created.
 */
public class HttpRequest extends Request {
   public static final Logger log = LogManager.getLogger(HttpRequest.class);
   // EventLoops.run passes the request at invocation time, so one constant serves all requests.
   private static final Consumer<HttpRequest> PROCEED_FN = HttpRequest::proceed0;
   // Connections give non-negative ids, so this value never matches a completion event.
   private static final long NOT_IN_FLIGHT = -1;

   public HttpResponseHandlers handlers;
   public HttpMethod method;
   public String authority;
   public String path;
   public final CacheControl cacheControl;
   private HttpConnectionPool pool;
   // Identifies this use of the pooled request on its connection. The connection sets it when
   // it sends the request, and release() clears it on the session's executor. A completion event
   // carries the id, so an event for an older use does not match.
   private volatile long inflightId = NOT_IN_FLIGHT;

   public HttpRequest(Session session, boolean httpCacheEnabled) {
      super(session);
      this.cacheControl = httpCacheEnabled ? new CacheControl() : null;
   }

   public static HttpRequest ensure(Request request) {
      if (request instanceof HttpRequest) {
         return (HttpRequest) request;
      } else {
         log.error("#{}: Expected HttpRequest, got {}", request.session.uniqueId(), request);
         return null;
      }
   }

   public void start(HttpConnectionPool pool, HttpResponseHandlers handlers, SequenceInstance sequence, Statistics statistics,
         boolean useSessionStartTime) {
      this.handlers = handlers;
      this.pool = pool;
      start(sequence, statistics, useSessionStartTime);
   }

   public void start(HttpConnectionPool pool, HttpResponseHandlers handlers, SequenceInstance sequence, Statistics statistics) {
      start(pool, handlers, sequence, statistics, false);
   }

   /**
    * Called by the connection on its event loop when it sends the request. The id must be
    * non-negative and unique for this use of the request: no other connection and no later use
    * on the same connection may give the same id. The connection passes the same id to
    * {@link #onEnd}.
    */
   public void setInflightId(long inflightId) {
      assert inflightId >= 0;
      this.inflightId = inflightId;
   }

   public void send(HttpConnection connection,
         BiConsumer<Session, HttpRequestWriter>[] headerAppenders,
         boolean injectHostHeader,
         BiFunction<Session, Connection, ByteBuf> bodyGenerator) {
      if (session.currentRequest() != null) {
         // Refuse to fire request from other request's handler as the other handlers
         // would have messed up current request in session.
         // Handlers must not block anyway, so this is illegal way to run request
         // and happens only with programmatic configuration in testsuite.
         throw new IllegalStateException(String.format(
               "#%d Invoking request directly from a request handler; current: %s, requested %s",
               session.uniqueId(), session.currentRequest(), this));
      }

      attach(connection);
      connection.attach(pool);
      connection.request(this, headerAppenders, injectHostHeader, bodyGenerator);
   }

   @Override
   public HttpConnection connection() {
      return (HttpConnection) super.connection();
   }

   @Override
   public void setCompleted() {
      super.setCompleted();
      this.handlers = null;
      this.method = null;
      this.authority = null;
      this.path = null;
      this.pool = null;
      if (this.cacheControl != null) {
         this.cacheControl.reset();
      }
   }

   public HttpResponseHandlers handlers() {
      return handlers;
   }

   @Override
   public String toString() {
      return super.toString() + " " + method + " " + authority + path;
   }

   @Override
   public void release() {
      if (status() != Status.IDLE) {
         HttpRequestPool.get(session).release(this);
         setIdle();
         // A completion event that is still queued for this use must not match the next use.
         inflightId = NOT_IN_FLIGHT;
      }
   }

   public void handleCached() {
      HttpStats.addCacheHit(statistics(), this, this.session);
      enter();
      try {
         // The response comes from the cache, not from the network; the handlers do not use the timestamp.
         handlers.handleEnd(this, false, 0L);
      } catch (SessionStopException e) {
         // ignore, other exceptions would propagate
      } finally {
         exit();
         release();
      }
      session.proceed();
   }

   public void cancel(Throwable cause) {
      if (isRunning()) {
         cancel0(cause);
         session.proceed();
      }
   }

   private void cancel0(Throwable cause) {
      enter();
      try {
         handlers.handleThrowable(this, cause);
      } catch (SessionStopException e) {
         // ignore - the cancelled request decided to stop its session, too
      } catch (Throwable t) {
         log.error(new FormattedMessage("{} {} threw an exception when cancelling", session.uniqueId(), this), t);
      } finally {
         exit();
         completeAndRelease();
      }
   }

   /**
    * Completes the request if a handler did not, and returns it to the pool. Does nothing if
    * the request is already released, e.g. by a session reset.
    */
   private void completeAndRelease() {
      if (!isCompleted()) {
         setCompleted();
      }
      release();
   }

   /**
    * Checks if the cache control is set.
    * Worth to note that, if this is true the tool guarantees that HttpCache.get(request.session) is not null.
    *
    * @return {@code true} if {@code cacheControl} is not {@code null},
    *         indicating that HTTP cache is enabled; {@code false} otherwise.
    */
   public boolean hasCacheControl() {
      return this.cacheControl != null;
   }

   @Override
   public long getStartTimestampMillis(Session session) {
      return this.startTimestampMillis();
   }

   @Override
   public long getStartTimestampNanos(Session session) {
      return this.startTimestampNanos();
   }

   @Override
   public long getFiredTimestampMillis(Session session) {
      return this.firedTimestampMillis();
   }

   /**
    * Passes the response status to the handlers. The handlers run inline when the caller is
    * on the session's executor, and are queued on it otherwise. A completed request ignores
    * the status.
    */
   public void onStatus(int status, String reason) {
      EventExecutor executor = session.executor();
      if (executor.inEventLoop()) {
         status0(status, reason);
      } else {
         EventLoops.runQueued(executor, new ResponseEvent(this).setStatus(status, reason));
      }
   }

   private void status0(int status, String reason) {
      if (isCompleted()) {
         // The request completed before this status arrived, e.g. it timed out. The code
         // that completed the request also releases it.
         return;
      }
      enter();
      try {
         handlers().handleStatus(this, status, reason);
      } finally {
         exit();
      }
      session.proceed();
   }

   /**
    * Delivers a response header to the handlers on the session's executor: inline when the
    * caller (the connection's event loop) already runs on it, queued there otherwise.
    */
   public void onHeader(CharSequence header, CharSequence value) {
      EventExecutor executor = session.executor();
      if (executor.inEventLoop()) {
         header0(header, value);
      } else {
         EventLoops.runQueued(executor, new ResponseEvent(this).setHeader(header, value));
      }
   }

   /**
    * Delivers an HTTP/1.x response header to the handlers on the session's executor. On the
    * inline path the header is created inside the method that invokes the handlers, so the
    * short-lived name and value can stay within the same compiled code. On the queued path the
    * header is copied on the connection's event loop before the event is queued; the receive
    * buffer may be reused as soon as this method returns.
    */
   public void onHeader(ByteBuf buf, int startOfName, int endOfName, int startOfValue, int endOfValue) {
      EventExecutor executor = session.executor();
      if (executor.inEventLoop()) {
         if (isCompleted()) {
            // The request completed before this header arrived, e.g. it timed out. The code
            // that completed the request also releases it.
            return;
         }
         // Do not move these allocations above the executor check. The queued path would then use
         // the same objects, and the JIT might have to allocate them on this path too.
         AsciiString name = Util.toAsciiString(buf, startOfName, endOfName - startOfName);
         final int valueLen = endOfValue - startOfValue;
         // HTTP 1.1 RFC admit just latin header values, but still; better be safe and check it
         final CharSequence value;
         // Java Compact strings already perform this check, why doing it again?
         // AsciiString allocate the backed byte[] just once, saving to create/cache
         // a tmp one just to read buf content, if it won't be backed by a byte[] as well.
         if (Util.isAscii(buf, startOfValue, valueLen)) {
            value = Util.toAsciiString(buf, startOfValue, valueLen);
         } else {
            // the built-in method has the advantage vs Util.toString that the backing byte[] is cached, if ever happen
            value = buf.toString(startOfValue, valueLen, CharsetUtil.UTF_8);
         }
         enter();
         try {
            handlers().handleHeader(this, name, value);
         } finally {
            exit();
         }
         session.proceed();
      } else {
         AsciiString name = Util.toAsciiString(buf, startOfName, endOfName - startOfName);
         final int valueLen = endOfValue - startOfValue;
         final CharSequence value;
         if (Util.isAscii(buf, startOfValue, valueLen)) {
            value = Util.toAsciiString(buf, startOfValue, valueLen);
         } else {
            value = buf.toString(startOfValue, valueLen, CharsetUtil.UTF_8);
         }
         EventLoops.runQueued(executor, new ResponseEvent(this).setHeader(name, value));
      }
   }

   private void header0(CharSequence header, CharSequence value) {
      assert session.executor().inEventLoop();
      if (isCompleted()) {
         // The request completed before this header arrived, e.g. it timed out. The code
         // that completed the request also releases it.
         return;
      }
      enter();
      try {
         handlers().handleHeader(this, header, value);
      } finally {
         exit();
      }
      session.proceed();
   }

   /**
    * Delivers a body part to the handlers on the session's executor: inline when the caller
    * (the connection's event loop) already runs on it, queued there otherwise.
    */
   public void onBodyPart(ByteBuf data, int offset, int length, boolean isLastPart) {
      EventExecutor executor = session.executor();
      if (executor.inEventLoop()) {
         bodyPart0(data, offset, length, isLastPart);
      } else {
         ResponseEvent event = new ResponseEvent(this);
         if (length > 0) {
            // A retained slice of the explicit [offset, offset + length) range: the bytes are
            // shared with the original buffer (which the connection releases after the parse;
            // the slice holds the reference until the handler completes) but the indices are
            // the slice's own. The buffer's indices are not safe to share across the threads:
            // the connection's parse may advance them after this dispatch, while the handler
            // machinery and the processors read and reset the readerIndex on the session
            // executor.
            event.setBodyPart(data.retainedSlice(offset, length), length, isLastPart);
         } else {
            // no bytes to deliver: pass the shared empty buffer instead of touching its refcount
            event.setBodyPart(Unpooled.EMPTY_BUFFER, 0, isLastPart);
         }
         EventLoops.runQueued(executor, event);
      }
   }

   private void bodyPart0(ByteBuf data, int offset, int length, boolean isLastPart) {
      assert session.executor().inEventLoop();
      if (isCompleted()) {
         // The request completed before this body part arrived, e.g. it timed out. The code
         // that completed the request also releases it; the event releases the buffer.
         return;
      }
      enter();
      try {
         handlers().handleBodyPart(this, data, offset, length, isLastPart);
      } finally {
         exit();
      }
      session.proceed();
   }

   /**
    * Delivers the raw response bytes to the handlers on the session's executor: inline when the
    * caller (the connection's event loop) already runs on it, queued there otherwise.
    */
   public void onRawData(ByteBuf data, boolean isLastPart) {
      // Capture the range on the connection's event loop: after this call the connection keeps using
      // the buffer (e.g. the HTTP/2 decoder consumes the re-fired bytes and advances the readerIndex)
      // and the handlers must observe the data as it was at parse time.
      int offset = data.readerIndex();
      int length = data.readableBytes();
      EventExecutor executor = session.executor();
      if (executor.inEventLoop()) {
         rawData0(data, offset, length, isLastPart);
      } else if (length == 0) {
         EventLoops.runQueued(executor, new ResponseEvent(this).setRawData(Unpooled.EMPTY_BUFFER, 0, isLastPart));
      } else {
         // The buffer is not exclusively owned by the event: the connection releases it and further
         // handlers may advance its indices or (for buffers wrapping reusable arrays) overwrite the
         // bytes. Copy the range into a buffer owned by the event.
         EventLoops.runQueued(executor,
               new ResponseEvent(this).setRawData(data.copy(offset, length), length, isLastPart));
      }
   }

   private void rawData0(ByteBuf data, int offset, int length, boolean isLastPart) {
      assert session.executor().inEventLoop();
      if (isCompleted()) {
         // The request completed before this raw data arrived, e.g. it timed out. The code
         // that completed the request also releases it; the event releases the buffer.
         return;
      }
      int readerIndex = data.readerIndex();
      enter();
      try {
         handlers().handleRawResponse(this, data, offset, length, isLastPart);
      } finally {
         exit();
      }
      if (data.readerIndex() != readerIndex) {
         // TODO: maybe we could just reset the reader index?
         throw new IllegalStateException("Handler has changed readerIndex on the buffer!");
      }
      session.proceed();
   }

   /**
    * Continues the session on its executor without invoking any handler. The connection calls
    * this after it parsed a raw-data event that no raw-bytes handler consumes, so the session
    * still gets a chance to continue. The continuation runs inline when the connection's
    * event loop is the session's executor, and is queued on it otherwise. If the request is
    * already completed when the continuation runs (e.g. it timed out), the continuation is
    * ignored.
    */
   public void onProceed() {
      EventLoops.run(session.executor(), this, PROCEED_FN);
   }

   private void proceed0() {
      if (isCompleted()) {
         // The request is completed (e.g. it timed out). The code that completed the request
         // also releases it, and the continuation it would schedule is obsolete.
         return;
      }
      session.proceed();
   }

   /**
    * Completes the request: runs the completion handlers, releases the request and continues
    * the session. This runs on the session's executor: inline when the caller is already on it,
    * queued there otherwise.
    * <p>
    * Before the call, the connection must remove the request from its in-flight state.
    * <p>
    * The session may release the request and start it again before a queued event runs. So the
    * event runs only if the request still has the given in-flight id; otherwise it is dropped.
    *
    * @param inflightId the id that the connection passed to {@link #setInflightId}.
    * @param responseTimestampNanos when the connection finished parsing the response.
    */
   public void onEnd(long inflightId, long responseTimestampNanos) {
      EventExecutor executor = session.executor();
      if (executor.inEventLoop()) {
         end0(inflightId, responseTimestampNanos);
      } else {
         EventLoops.runQueued(executor, new ResponseEvent(this).setEnd(inflightId, responseTimestampNanos));
      }
   }

   private void end0(long inflightId, long responseTimestampNanos) {
      assert session.executor().inEventLoop();
      if (this.inflightId != inflightId) {
         // The request was released after the response was parsed. It may already serve a new
         // use, which this response must not touch.
         return;
      }
      if (isCompleted()) {
         // The request was completed after the response was parsed, e.g. it timed out.
         release();
         return;
      }
      // This method catches all handler failures. On the inline path a failure would reach the
      // connection's pipeline, which closes the connection and cancels the other requests on it.
      // The connection is not at fault: the response was parsed completely.
      try {
         enter();
         try {
            handlers.handleEnd(this, true, responseTimestampNanos);
         } finally {
            exit();
         }
      } catch (SessionStopException e) {
         // If the handler called session.stop(), the session reset already released the request.
         // A handler can also throw this exception without stopping the session. In both cases
         // the session must not continue.
         if (log.isDebugEnabled()) {
            log.debug("#{} Session stopped while completing request", session.uniqueId());
         }
         completeAndRelease();
         return;
      } catch (Throwable t) {
         log.error(new FormattedMessage("#{} Failed to complete request", session.uniqueId()), t);
         if (isRunning()) {
            cancel0(t);
         }
      }
      completeAndRelease();
      session.proceed();
   }

   /**
    * Cancels the request after a handler failed. When the handlers run inline, the failure
    * reaches the connection pipeline, and the pipeline closes the connection and cancels the
    * in-flight requests. When the event is queued, this method does the same work.
    * <p>
    * The connection is read before {@link #cancel(Throwable)} because cancel clears it. The
    * close check runs on the connection's event loop, inside {@code closeIfInFlight}.
    * <p>
    * When the session was stopped, the reset inside {@code session.stop()} already completed
    * and released this request, so this method does nothing. The request is not reused in
    * between: after the release, {@code session.proceed()} only schedules the session task,
    * and that task runs later.
    */
   private void cancelIfStillRunning(Throwable cause) {
      if (isRunning()) {
         HttpConnection connection = connection();
         if (connection != null) {
            connection.closeIfInFlight(this);
         }
         cancel(cause);
      }
   }

   /**
    * Created only on the queued path. The inline path does not create events. Batching
    * several events per dispatch and pooling the events is a future optimization for when
    * the queued path becomes the default. In particular the continuations queued by
    * onProceed() (one per raw chunk without raw handlers) could coalesce into one task per
    * channelRead batch: session.proceed() already coalesces them into a single session
    * continuation, so only the queued no-op tasks would be saved.
    */
   private static final class ResponseEvent implements EventLoops.Droppable {
      private static final int STATUS = 0;
      private static final int HEADER = 1;
      private static final int BODY = 2;
      private static final int RAW = 3;
      private static final int END = 4;

      final HttpRequest request;
      int type;
      int status;
      String reason;
      CharSequence header;
      CharSequence value;
      ByteBuf data;
      int length;
      boolean isLastPart;
      long inflightId;
      long responseTimestampNanos;

      ResponseEvent(HttpRequest request) {
         this.request = request;
      }

      ResponseEvent setStatus(int status, String reason) {
         this.type = STATUS;
         this.status = status;
         this.reason = reason;
         return this;
      }

      ResponseEvent setHeader(CharSequence header, CharSequence value) {
         this.type = HEADER;
         this.header = header;
         this.value = value;
         return this;
      }

      ResponseEvent setBodyPart(ByteBuf data, int length, boolean isLastPart) {
         this.type = BODY;
         this.data = data;
         this.length = length;
         this.isLastPart = isLastPart;
         return this;
      }

      ResponseEvent setRawData(ByteBuf data, int length, boolean isLastPart) {
         this.type = RAW;
         this.data = data;
         this.length = length;
         this.isLastPart = isLastPart;
         return this;
      }

      ResponseEvent setEnd(long inflightId, long responseTimestampNanos) {
         this.type = END;
         this.inflightId = inflightId;
         this.responseTimestampNanos = responseTimestampNanos;
         return this;
      }

      @Override
      public void run() {
         try {
            switch (type) {
               case STATUS:
                  request.status0(status, reason);
                  break;
               case HEADER:
                  request.header0(header, value);
                  break;
               case BODY:
                  // The slice owns the range and starts at 0.
                  request.bodyPart0(data, 0, length, isLastPart);
                  break;
               case RAW:
                  // The copy owns the range and starts at 0.
                  request.rawData0(data, 0, length, isLastPart);
                  break;
               case END:
                  request.end0(inflightId, responseTimestampNanos);
                  break;
               default:
                  throw new IllegalStateException("Unknown event type " + type);
            }
         } catch (SessionStopException e) {
            // session.stop() throws this exception. The reset inside stop() already completed
            // and released this request, so cancelIfStillRunning does nothing. A handler can
            // also throw this exception without stopping the session; then the request is
            // still in flight, and cancelIfStillRunning cancels it.
            log.debug("#{} Session stopped while dispatching response event", request.session.uniqueId());
            request.cancelIfStillRunning(e);
         } catch (Throwable t) {
            log.error(new FormattedMessage("#{} Failed to dispatch response event", request.session.uniqueId()), t);
            // A handler failed. cancelIfStillRunning closes the connection if the request is
            // in flight, and cancels the request. It does nothing if the request is already
            // completed, e.g. when a finally block threw after session.stop().
            request.cancelIfStillRunning(t);
         } finally {
            if (type == BODY || type == RAW) {
               data.release();
            }
         }
      }

      @Override
      public void onDrop() {
         // The status and header events hold nothing that must be released. The session
         // executor will never run this event; release the buffer it pinned instead of
         // leaking it. EventLoops logged the rejection.
         if (type == BODY || type == RAW) {
            data.release();
         }
      }

      @Override
      public String toString() {
         return "ResponseEvent{type=" + type + ", request=" + request + "}";
      }
   }
}
