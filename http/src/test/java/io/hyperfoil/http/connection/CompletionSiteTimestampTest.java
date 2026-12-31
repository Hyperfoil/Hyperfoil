package io.hyperfoil.http.connection;

import java.lang.reflect.Field;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.session.SequenceInstance;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.core.impl.EventLoopFactory;
import io.hyperfoil.core.session.SessionFactory;
import io.hyperfoil.http.HttpRunData;
import io.hyperfoil.http.api.HttpMethod;
import io.hyperfoil.http.api.HttpRequest;
import io.hyperfoil.http.config.Http;
import io.hyperfoil.http.config.HttpBuilder;
import io.hyperfoil.http.config.Protocol;
import io.hyperfoil.http.steps.HttpResponseHandlersImpl;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2Connection;
import io.netty.handler.codec.http2.DefaultHttp2ConnectionDecoder;
import io.netty.handler.codec.http2.DefaultHttp2ConnectionEncoder;
import io.netty.handler.codec.http2.DefaultHttp2FrameReader;
import io.netty.handler.codec.http2.DefaultHttp2FrameWriter;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2ConnectionDecoder;
import io.netty.handler.codec.http2.Http2ConnectionEncoder;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.util.collection.IntObjectMap;

/**
 * Tests the completion sites of both HTTP versions: the site captures the response timestamp
 * when it completes the request, so the recorded time falls between the clock readings taken
 * before and after the completion call. The handlers' side of the contract - recording exactly
 * the timestamp they receive - is covered by {@code ResponseTimestampTest}.
 */
public class CompletionSiteTimestampTest {
   private EventLoopGroup connectionGroup;

   @AfterEach
   public void shutdown() {
      if (connectionGroup != null) {
         connectionGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
      }
   }

   @Test
   public void testHttp1xCompletionSiteCapturesFreshTimestamp() throws Exception {
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop connectionLoop = connectionGroup.next();
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      RecordingRequest request = newRecordingRequest(session);

      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      Http1xConnection connection = new Http1xConnection(clientPool, (c, t) -> {
      }) {
         @Override
         public boolean removeRequest(int streamId, HttpRequest req) {
            return true;
         }

         @Override
         void releasePoolAndPulse() {
            // no pool attached in this test
         }
      };
      Http1xConnectionTestSupport.useInlineExecutor(connection);
      request.attach(connection);
      connection.addInflight(request);
      Http1xResponseHandler handler = new Http1xResponseHandler(connection);

      long beforeCompletionNanos = System.nanoTime();
      handler.onCompletion(request);
      long afterCompletionNanos = System.nanoTime();

      assertFreshTimestampRecorded(request, beforeCompletionNanos, afterCompletionNanos);
   }

   @Test
   public void testHttp2CompletionSiteCapturesFreshTimestamp() throws Exception {
      connectionGroup = EventLoopFactory.INSTANCE.create(1);
      EventLoop connectionLoop = connectionGroup.next();
      Session session = SessionFactory.forTesting();
      HttpRunData.initForTesting(session);
      RecordingRequest request = newRecordingRequest(session);

      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP).host("localhost").port(0).build(true);
      HttpClientPoolImpl clientPool = new HttpClientPoolImpl(http, new EventLoop[] { connectionLoop },
            Benchmark.forTesting(), 0);
      io.netty.handler.codec.http2.Http2Connection nettyConnection = new DefaultHttp2Connection(false);
      Http2ConnectionEncoder encoder = new DefaultHttp2ConnectionEncoder(nettyConnection,
            new DefaultHttp2FrameWriter());
      Http2ConnectionDecoder decoder = new DefaultHttp2ConnectionDecoder(nettyConnection, encoder,
            new DefaultHttp2FrameReader());
      ChannelHandler contextBearer = new ChannelInboundHandlerAdapter();
      SocketChannel channel = EventLoopFactory.INSTANCE.socketChannel().getDeclaredConstructor().newInstance();
      channel.pipeline().addLast(contextBearer);
      connectionLoop.register(channel).sync();
      ChannelHandlerContext context = channel.pipeline().context(contextBearer);
      Http2Connection connection = new Http2Connection(context, nettyConnection, encoder, decoder, clientPool);
      request.attach(connection);
      // the stream table is normally filled when a request is written, which needs a live
      // connection; the completion under test reads the table alone
      streams(connection).put(1, request);

      Http2Headers headers = new DefaultHttp2Headers().status("200");
      long beforeCompletionNanos = System.nanoTime();
      // headers with END_STREAM end the response: the funnel under test is the one the
      // codec invokes for headers-only responses
      decoder.frameListener().onHeadersRead(context, 1, headers, 0, (short) 0, false, 0, true);
      long afterCompletionNanos = System.nanoTime();

      assertFreshTimestampRecorded(request, beforeCompletionNanos, afterCompletionNanos);
   }

   // The completion site captures the timestamp inside the completion call, which runs between
   // the test's two clock readings. The recorded timestamp can equal a reading when the clock
   // is coarse, but must never fall outside that bracket. Subtraction keeps the comparison
   // correct when the clock reads negative or wraps around.
   private static void assertFreshTimestampRecorded(RecordingRequest request,
         long beforeCompletionNanos, long afterCompletionNanos) {
      Assertions.assertEquals(1, request.recordCount, "Exactly one response time must be recorded");
      Assertions.assertTrue(request.recordedTimestampNanos - beforeCompletionNanos >= 0,
            "The recorded timestamp must not precede the completion call");
      Assertions.assertTrue(afterCompletionNanos - request.recordedTimestampNanos >= 0,
            "The recorded timestamp must not be newer than the completion call");
   }

   private static RecordingRequest newRecordingRequest(Session session) {
      RecordingRequest request = new RecordingRequest(session);
      request.method = HttpMethod.GET;
      request.path = "/";
      request.handlers = HttpResponseHandlersImpl.Builder.forTesting().build();
      request.start(new SequenceInstance(), new Statistics(System.currentTimeMillis()));
      return request;
   }

   // Catches the timestamp passed to the recording, instead of reading it back from the
   // statistics histogram.
   private static class RecordingRequest extends HttpRequest {
      long recordedTimestampNanos;
      int recordCount;

      RecordingRequest(Session session) {
         super(session, false);
      }

      @Override
      public void recordResponse(long endTimestampNanos) {
         this.recordedTimestampNanos = endTimestampNanos;
         ++this.recordCount;
      }

      @Override
      public void release() {
         // the request is not pooled in this test
      }
   }

   @SuppressWarnings("unchecked")
   private static IntObjectMap<HttpRequest> streams(Http2Connection connection) throws Exception {
      Field field = Http2Connection.class.getDeclaredField("streams");
      field.setAccessible(true);
      return (IntObjectMap<HttpRequest>) field.get(connection);
   }
}
