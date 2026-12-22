package io.hyperfoil.http;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.connection.Request;
import io.hyperfoil.api.processor.RawBytesHandler;
import io.hyperfoil.api.session.SequenceInstance;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.core.impl.EventLoopFactory;
import io.hyperfoil.core.session.SessionFactory;
import io.hyperfoil.http.api.HttpMethod;
import io.hyperfoil.http.api.HttpRequest;
import io.hyperfoil.http.steps.HttpResponseHandlersImpl;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.WrappedByteBuf;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;

/**
 * Tests the queued dispatch of response events on a real session executor: the deferred body
 * event must deliver the exact [offset, offset + length) bytes even after the connection drains
 * and releases the original buffer, and a dispatch rejected by the executor (benchmark teardown)
 * must release the pinned buffers without propagating to the caller. The dispatch contract -
 * inline, queued, dropped and rejected events - is covered by the HttpRequestOn*Test classes.
 */
public class HttpRequestDispatchTest extends BaseClientTest {
   @Test
   public void testRawDataSnapshotSurvivesBufferReuse() throws Exception {
      // Directly verifies the dispatcher's snapshot contract for deferred raw data: the buffer
      // passed to onRawData is not exclusively owned by the event - after the event is created the
      // connection may drain its readerIndex (HTTP/2 decoder cumulator) or rewrite the bytes
      // (buffers wrapping the raw tap's scratch array) - but the handler must observe the data as
      // it was at parse time.
      EventLoopGroup group = EventLoopFactory.INSTANCE.create(1);
      cleanup.add(() -> group.shutdownGracefully(0, 1, TimeUnit.SECONDS));
      EventLoop sessionExecutor = group.next();
      Session session = SessionFactory.forTesting(sessionExecutor);
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      CountDownLatch delivered = new CountDownLatch(1);
      AtomicReference<String> received = new AtomicReference<>();
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .rawBytes(new RawBytesHandler() {
               @Override
               public void onRequest(Request r, ByteBuf buf, int offset, int length) {
               }

               @Override
               public void onResponse(Request r, ByteBuf buf, int offset, int length, boolean isLastPart) {
                  received.set(buf.getCharSequence(offset, length, StandardCharsets.UTF_8).toString());
                  delivered.countDown();
               }
            }).build();
      // pin the session executor so the deferred event cannot run before the buffer is reused
      CountDownLatch releaseSessionExecutor = new CountDownLatch(1);
      sessionExecutor.execute(() -> {
         try {
            releaseSessionExecutor.await();
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
         }
      });
      // simulates Http2RawResponseHandler handing out a buffer wrapping its reusable scratch array,
      // with a non-zero readerIndex
      byte[] scratch = "--0123456789".getBytes(StandardCharsets.UTF_8);
      ByteBuf data = Unpooled.wrappedBuffer(scratch);
      data.readerIndex(2);
      try {
         // produced outside of the session executor: the event is deferred (queued behind the barrier)
         request.onRawData(data, false);
         // the connection keeps using the buffer after the event is created: the HTTP/2 decoder
         // cumulator drains its readerIndex and releases it, and the raw tap may rewrite the
         // wrapped scratch array
         data.readerIndex(data.writerIndex());
         data.release();
         Assertions.assertEquals(0, data.refCnt(), "The event must not hold a reference to the caller's buffer");
         Arrays.fill(scratch, (byte) 'X');
      } finally {
         releaseSessionExecutor.countDown();
      }
      Assertions.assertTrue(delivered.await(5, TimeUnit.SECONDS), "Raw data was not delivered");
      Assertions.assertEquals("0123456789", received.get(),
            "Raw data must be delivered as seen at parse time, unaffected by later buffer reuse");
   }

   @Test
   public void testRawContractViolationCancelsRequestAndDecidesOnConnection() throws Exception {
      // A raw-bytes handler breaking its invocation contract (advancing the readerIndex) makes
      // the deferred event catch do what the inline pipeline teardown would: cancel the
      // in-flight request with the original cause - and, because the request is still
      // registered on the connection when the catch fires, queue the close decision to it
      // (closeIfInFlight) rather than leaving a connection streaming a dead response.
      EventLoopGroup group = EventLoopFactory.INSTANCE.create(1);
      cleanup.add(() -> group.shutdownGracefully(0, 1, TimeUnit.SECONDS));
      EventLoop sessionExecutor = group.next();
      Session session = SessionFactory.forTesting(sessionExecutor);
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      AtomicBoolean closeIfInFlightCalled = new AtomicBoolean();
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting().rawBytes(new RawBytesHandler() {
         @Override
         public void onRequest(Request r, ByteBuf buf, int offset, int length) {
         }

         @Override
         public void onResponse(Request r, ByteBuf buf, int offset, int length, boolean isLastPart) {
            // the handler must not touch the buffer indices: break the contract
            buf.readerIndex(buf.readerIndex() + 1);
         }
      }).build();
      RecordingCloseConnection connection = new RecordingCloseConnection(closeIfInFlightCalled);
      request.attach(connection);

      // produced from the calling (connection) thread: a deferred raw event
      ByteBuf data = Unpooled.wrappedBuffer("0123456789".getBytes(StandardCharsets.UTF_8));
      request.onRawData(data, false);
      data.release();

      CountDownLatch eventDone = new CountDownLatch(1);
      AtomicBoolean requestIdle = new AtomicBoolean();
      AtomicInteger ownReleaseCount = new AtomicInteger();
      sessionExecutor.execute(() -> {
         requestIdle.set(request.status() == Request.Status.IDLE);
         int ownCount = 0;
         HttpRequest acquired;
         while ((acquired = HttpRequestPool.get(session).acquire()) != null) {
            if (acquired == request) {
               ownCount++;
            }
         }
         ownReleaseCount.set(ownCount);
         eventDone.countDown();
      });
      Assertions.assertTrue(eventDone.await(5, TimeUnit.SECONDS), "The raw event did not run");
      Assertions.assertTrue(closeIfInFlightCalled.get(),
            "The deferred event catch must queue the close decision to the connection while "
                  + "the request is still in flight on it");
      Assertions.assertTrue(requestIdle.get(),
            "The request must be cancelled and released by the deferred event catch");
      Assertions.assertEquals(1, ownReleaseCount.get(), "The request must be in the pool exactly once");
   }

   @Test
   public void testBodyPartDeliveredAgainstDrainedBufferIndices() throws Exception {
      // The deferred body event delivers the explicit [offset, offset + length) range as a slice
      // with its own indices: the connection's parse may drain (advance the readerIndex to the
      // writerIndex) and release the original buffer after the dispatch and before the handler
      // runs. A buffer whose readerIndex already reached the writerIndex at the dispatch must
      // still deliver the bytes of the explicit range.
      EventLoopGroup group = EventLoopFactory.INSTANCE.create(1);
      cleanup.add(() -> group.shutdownGracefully(0, 1, TimeUnit.SECONDS));
      EventLoop sessionExecutor = group.next();
      Session session = SessionFactory.forTesting(sessionExecutor);
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      CountDownLatch delivered = new CountDownLatch(2);
      List<String> received = new ArrayList<>();
      List<String> indices = new ArrayList<>();
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting()
            .body(fragmented -> (sess, data, offset, length, isLastPart) -> {
               indices.add(offset + ":" + data.readerIndex() + ":" + data.readableBytes() + ":"
                     + sessionExecutor.inEventLoop());
               received.add(data.getCharSequence(offset, length, StandardCharsets.UTF_8) + ":" + length
                     + ":" + isLastPart);
               delivered.countDown();
            }).build();
      ByteBuf drainedAfterDispatch = Unpooled.buffer(16);
      drainedAfterDispatch.writeCharSequence("--0123456789", StandardCharsets.UTF_8);
      ByteBuf drainedBeforeDispatch = Unpooled.buffer(16);
      drainedBeforeDispatch.writeCharSequence("--0123456789", StandardCharsets.UTF_8);
      // pin the session executor so the deferred events cannot run before the buffers are drained
      CountDownLatch releaseSessionExecutor = new CountDownLatch(1);
      sessionExecutor.execute(() -> {
         try {
            releaseSessionExecutor.await();
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
         }
      });
      try {
         // dispatched first, then the connection drains and releases the buffer
         request.onBodyPart(drainedAfterDispatch, 2, 10, false);
         drainedAfterDispatch.readerIndex(drainedAfterDispatch.writerIndex());
         drainedAfterDispatch.release();
         // already fully drained when dispatched (length > 0 while readableBytes() == 0)
         drainedBeforeDispatch.readerIndex(drainedBeforeDispatch.writerIndex());
         request.onBodyPart(drainedBeforeDispatch, 2, 10, true);
         drainedBeforeDispatch.release();
      } finally {
         releaseSessionExecutor.countDown();
      }
      Assertions.assertTrue(delivered.await(5, TimeUnit.SECONDS), "The body parts were not delivered");
      Assertions.assertEquals(
            List.of("0123456789:10:false", "0123456789:10:true"), received,
            "Both events must deliver the exact [offset, offset + length) bytes regardless of "
                  + "the original buffer's indices");
      Assertions.assertEquals(List.of("0:0:10:true", "0:0:10:true"), indices,
            "The deferred event must deliver a slice that owns the range: offset 0, readerIndex 0 "
                  + "and readableBytes == length on the session executor - a plain retain would "
                  + "expose the drained parent buffer's indices (readableBytes == 0)");
      // the events' finally blocks return the slices' references to the parent buffers; a
      // sentinel queued behind the events proves they finished
      CountDownLatch eventsDone = new CountDownLatch(1);
      sessionExecutor.execute(eventsDone::countDown);
      Assertions.assertTrue(eventsDone.await(5, TimeUnit.SECONDS), "The events did not finish");
      Assertions.assertEquals(0, drainedAfterDispatch.refCnt(),
            "Releasing the drained-after-dispatch slice must return its parent reference");
      Assertions.assertEquals(0, drainedBeforeDispatch.refCnt(),
            "Releasing the drained-before-dispatch slice must return its parent reference");
   }

   @Test
   public void testRejectedDispatchReleasesBuffersAndDoesNotPropagate() throws Exception {
      // The session executor is shut down (benchmark teardown racing the response delivery) and rejects
      // the deferred events. The buffers the events pinned (the retained body part, the raw-data
      // snapshot) must be released instead of leaking, and the rejection must not propagate to the
      // caller.
      EventLoopGroup group = EventLoopFactory.INSTANCE.create(1);
      cleanup.add(() -> group.shutdownGracefully(0, 1, TimeUnit.SECONDS));
      EventLoop sessionExecutor = group.next();
      Session session = SessionFactory.forTesting(sessionExecutor);
      HttpRunData.initForTesting(session);
      HttpRequest request = HttpRequestPool.get(session).acquire();
      request.method = HttpMethod.GET;
      request.path = "/";
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting().build();
      // terminate the session executor: it rejects every task from now on
      group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();

      // body part: the event retains the caller's buffer, which must be released on rejection
      ByteBuf body = Unpooled.buffer(16);
      body.writeCharSequence("0123456789", StandardCharsets.UTF_8);
      try {
         Assertions.assertDoesNotThrow(() -> request.onBodyPart(body, 0, body.readableBytes(), false),
               "A rejected dispatch must not propagate to the connection's event loop");
         Assertions.assertEquals(1, body.refCnt(),
               "The body buffer retained by the rejected event must be released");
         // zero-length body part: the event carries the shared empty buffer; releasing it must be harmless
         Assertions.assertDoesNotThrow(() -> request.onBodyPart(body, 0, 0, true));
         Assertions.assertEquals(1, body.refCnt(), "The caller's buffer must not be touched");
      } finally {
         body.release();
      }

      // raw data: the event owns a snapshot of the range; the snapshot must be released on rejection
      AtomicReference<ByteBuf> snapshotRef = new AtomicReference<>();
      ByteBuf raw = new WrappedByteBuf(Unpooled.buffer(16)) {
         @Override
         public ByteBuf copy(int index, int length) {
            ByteBuf snapshot = super.copy(index, length);
            snapshotRef.set(snapshot);
            return snapshot;
         }
      };
      raw.writeCharSequence("0123456789", StandardCharsets.UTF_8);
      try {
         Assertions.assertDoesNotThrow(() -> request.onRawData(raw, false),
               "A rejected dispatch must not propagate to the connection's event loop");
         ByteBuf snapshot = snapshotRef.get();
         Assertions.assertNotNull(snapshot, "The raw-data event must snapshot the range at parse time");
         Assertions.assertEquals(0, snapshot.refCnt(),
               "The raw-data snapshot owned by the rejected event must be released");
      } finally {
         raw.release();
      }

      // events without buffers must not propagate either
      Assertions.assertDoesNotThrow(() -> request.onStatus(200, "OK"));
      Assertions.assertDoesNotThrow(() -> request.onHeader("header", "value"));
      Assertions.assertDoesNotThrow(() -> request.onProceed());
   }

   /**
    * A mock connection recording the cross-thread close decision without a real connection
    * behind it.
    */
   private static final class RecordingCloseConnection extends BaseMockConnection {
      final AtomicBoolean closeIfInFlightCalled;

      RecordingCloseConnection(AtomicBoolean closeIfInFlightCalled) {
         this.closeIfInFlightCalled = closeIfInFlightCalled;
      }

      @Override
      public void closeIfInFlight(HttpRequest request) {
         closeIfInFlightCalled.set(true);
      }
   }
}
