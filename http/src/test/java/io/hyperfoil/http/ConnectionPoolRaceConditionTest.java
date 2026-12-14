package io.hyperfoil.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.session.SequenceInstance;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.core.VertxBaseTest;
import io.hyperfoil.core.session.SessionFactory;
import io.hyperfoil.http.api.HttpClientPool;
import io.hyperfoil.http.api.HttpConnection;
import io.hyperfoil.http.api.HttpMethod;
import io.hyperfoil.http.api.HttpRequest;
import io.hyperfoil.http.api.HttpResponseHandlers;
import io.hyperfoil.http.api.HttpVersion;
import io.hyperfoil.http.config.Http;
import io.hyperfoil.http.config.HttpBuilder;
import io.hyperfoil.http.config.Protocol;
import io.hyperfoil.http.connection.HttpClientPoolImpl;
import io.hyperfoil.http.connection.SharedConnectionPool;
import io.hyperfoil.http.steps.HttpResponseHandlersImpl;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.junit5.Timeout;
import io.vertx.junit5.VertxTestContext;

public class ConnectionPoolRaceConditionTest extends VertxBaseTest {

   /** Holds the first server-side request so the test can delay and then release it. */
   private final CompletableFuture<HttpServerRequest> pendingRequest = new CompletableFuture<>();
   private HttpServer httpServer;

   @BeforeEach
   public void before(VertxTestContext ctx) {
      httpServer = vertx.createHttpServer().requestHandler(req -> {
         // Park the first request; the test will unblock it after the race is set up.
         if (!pendingRequest.isDone()) {
            pendingRequest.complete(req);
         } else {
            req.response().setStatusCode(200).end("OK");
         }
      });
      httpServer.listen(0, "localhost").onComplete(ctx.succeedingThenComplete());
      cleanup.add(httpServer::close);
   }

   /**
    * Scenario: duplicate-available-entry bug.
    *
    * A connection is on the wire (real HTTP request sent) when onSessionTryTerminate fires.
    * The !shouldPulse drain must add the connection to pendingDrainConnections rather than
    * immediately calling release(), because releasePoolAndPulse() will call release() once the
    * response arrives. Before the fix, the drain called release() unconditionally, causing the
    * connection to appear twice in the available deque.
    */
   @Test
   public void testInFlightNotLeakedAfterSessionTerminatePulse(VertxTestContext ctx) {
      var checkpoint = ctx.checkpoint();

      getClientPool(ctx).onComplete(result -> {
         if (result.failed())
            return;
         HttpClientPool client = result.result();

         SharedConnectionPool pool = (SharedConnectionPool) client.next();
         pool.executor().execute(() -> {
            Session session = SessionFactory.forTesting();
            HttpRunData.initForTesting(session);
            HttpRequest request = HttpRequestPool.get(session).acquire();
            request.method = HttpMethod.GET;
            request.path = "/";

            HttpResponseHandlers handlers = HttpResponseHandlersImpl.Builder.forTesting()
                  .onCompletion(s -> {
                     pool.executor().execute(() -> ctx.verify(() -> {
                        assertThat(pool.availableCount())
                              .as("available deque should have exactly 1 entry; " +
                                    "a count of 2 means the !shouldPulse path created a duplicate")
                              .isEqualTo(1);
                        assertThat(pool.inFlightCount())
                              .as("pool-level inFlight counter must be 0 after response completes")
                              .isEqualTo(0);

                        checkpoint.flag();
                     }));
                  }).build();

            request.start(pool, handlers, new SequenceInstance(), new Statistics(System.currentTimeMillis()));
            pool.acquire(false, c -> {
               request.send(c, null, true, null);

               // Once the request is on the wire, simulate session termination, then let the
               // server respond. The response triggers releasePoolAndPulse() which must find
               // shouldPulse still false (deferred via pendingDrainConnections) and restore it.
               pendingRequest.thenAccept(req -> {
                  pool.executor().execute(() -> {
                     pool.onSessionTryTerminate();
                     pool.pulse();
                     req.response().setStatusCode(200).end("OK");
                  });
               });
            });
         });
      });
   }

   /**
    * Scenario: orphaned-acquisition drain path.
    *
    * A connection is acquired (onAcquire called, aboutToSend == 1) but the session is reset
    * before request() is ever called — so no HTTP bytes go on the wire. When onSessionTryTerminate
    * fires, the drain must detect this via pendingRequestCount() == 0 && inFlight() > 0, cancel
    * the orphaned slot with cancelAcquire(), and return the connection as available. Pool-level
    * inFlight and usedConnections counters must both reach 0.
    */
   @Test
   public void testOrphanedAcquisitionDrainedWithoutCounterCorruption(VertxTestContext ctx) {
      var checkpoint = ctx.checkpoint();

      getClientPool(ctx).onComplete(result -> {
         if (result.failed())
            return;
         HttpClientPool client = result.result();

         SharedConnectionPool pool = (SharedConnectionPool) client.next();
         pool.executor().execute(() -> {
            // Acquire the connection but never call request.send() — this leaves aboutToSend == 1
            // with no bytes on the wire, exactly the orphaned-acquisition state.
            pool.acquire(false, (HttpConnection conn) -> {
               // Verify the connection is indeed in the orphaned state before the drain.
               assertThat(conn.pendingRequestCount())
                     .as("no HTTP request sent yet, pendingRequestCount must be 0")
                     .isEqualTo(0);
               assertThat(conn.inFlight())
                     .as("onAcquire incremented aboutToSend, so inFlight must be 1")
                     .isEqualTo(1);

               // Simulate session termination while the acquisition slot is still open.
               pool.onSessionTryTerminate();
               pool.pulse();

               ctx.verify(() -> {
                  assertThat(pool.availableCount())
                        .as("connection must be returned to the available deque after orphaned drain")
                        .isEqualTo(1);
                  assertThat(pool.inFlightCount())
                        .as("pool inFlight counter must be 0 — cancelAcquire undoes the acquireNow increment")
                        .isEqualTo(0);
                  assertThat(conn.inFlight())
                        .as("connection-level inFlight must be 0 after cancelAcquire")
                        .isEqualTo(0);
               });

               checkpoint.flag();
            });
         });
      });
   }

   /**
    * Scenario: deferred-drain lifecycle — shouldPulse stays false until the last in-flight
    * connection responds, then restores to true so waiting consumers can proceed.
    *
    * One connection sends a real request (parked at the server). While the request is on the
    * wire, onSessionTryTerminate fires: shouldPulse goes false and the connection is added to
    * pendingDrainConnections. A second acquire() call joins the waiting queue. Once the server
    * responds, release() removes the connection from pendingDrainConnections, restores
    * shouldPulse, and calls pulse() to serve the waiting consumer — without creating duplicate
    * entries in the available deque.
    */
   @Test
   public void testDeferredDrainRestoresShouldPulseAndServesWaitingConsumer(VertxTestContext ctx) {
      // Two checkpoints: one for the in-flight response, one for the waiting consumer.
      var inFlightCheckpoint = ctx.checkpoint();
      var waitingCheckpoint = ctx.checkpoint();

      getClientPool(ctx).onComplete(result -> {
         if (result.failed())
            return;
         HttpClientPool client = result.result();

         SharedConnectionPool pool = (SharedConnectionPool) client.next();
         pool.executor().execute(() -> {
            Session session = SessionFactory.forTesting();
            HttpRunData.initForTesting(session);
            HttpRequest request = HttpRequestPool.get(session).acquire();
            request.method = HttpMethod.GET;
            request.path = "/";

            HttpResponseHandlers handlers = HttpResponseHandlersImpl.Builder.forTesting()
                  .onCompletion(s -> {
                     // The response has arrived and releasePoolAndPulse() has fired, which:
                     //   1. called release() → shouldPulse restored to true
                     //   2. called pulse()   → waiting consumer served, connection re-acquired
                     // By the time onCompletion runs the waiting consumer already holds the
                     // connection, so inFlight == 1 and available == 0. We only flag here to
                     // confirm the response path completed; counter correctness is covered by
                     // testInFlightNotLeakedAfterSessionTerminatePulse.
                     pool.executor().execute(() -> inFlightCheckpoint.flag());
                  }).build();

            request.start(pool, handlers, new SequenceInstance(), new Statistics(System.currentTimeMillis()));
            pool.acquire(false, c -> {
               request.send(c, null, true, null);

               pendingRequest.thenAccept(req -> {
                  pool.executor().execute(() -> {
                     // Session terminates while the request is on the wire.
                     pool.onSessionTryTerminate();
                     pool.pulse();

                     // A second consumer joins the waiting queue while shouldPulse == false.
                     // It must be served once the in-flight response arrives and release()
                     // restores shouldPulse.
                     pool.acquire(false, waiting -> ctx.verify(() -> {
                        assertThat(waiting)
                              .as("waiting consumer must receive a connection after shouldPulse is restored")
                              .isNotNull();
                        // Return it so the pool stays consistent.
                        pool.release(waiting, true, false);
                        waitingCheckpoint.flag();
                     }));

                     // Unblock the server — triggers releasePoolAndPulse() which restores shouldPulse.
                     req.response().setStatusCode(200).end("OK");
                  });
               });
            });
         });
      });
   }

   @Test
   public void testAcceptNullRequestLeaksPoolInFlight(VertxTestContext ctx) {
      var checkpoint = ctx.checkpoint();

      getClientPool(ctx).onComplete(result -> {
         if (result.failed())
            return;
         HttpClientPool client = result.result();

         SharedConnectionPool pool = (SharedConnectionPool) client.next();
         pool.executor().execute(() -> {
            Session session = SessionFactory.forTesting();
            HttpRunData.initForTesting(session);

            // Acquire the only connection so the pool is exhausted
            pool.acquire(false, (HttpConnection firstConn) -> {

               // Mimic real-world initialization where the connection has been attached to a pool
               firstConn.attach(pool);

               // Put a consumer in the waiting queue that mimics
               // HttpRequestContext.accept() when request==null
               pool.acquire(false, (HttpConnection conn) -> {
                  if (conn != null && conn.pool() != null) {
                     conn.pool().cancelAcquire(conn);
                  }

                  ctx.verify(() -> {
                     assertThat(pool.inFlightCount())
                           .as("pool inFlight should be 0 — cancelAcquire undoes conn-level but not pool-level")
                           .isEqualTo(0);
                  });
                  checkpoint.flag();
               });

               // Release firstConn to trigger pulse() which pops the waiting consumer
               firstConn.cancelAcquire();
               pool.release(firstConn, true, true);
               pool.pulse();
            });
         });
      });
   }

   @Test
   @Timeout(value = 2, timeUnit = TimeUnit.MINUTES)
   public void testClosedConnectionNotReleasedTwiceByDrain(VertxTestContext ctx) {
      var checkpoint = ctx.checkpoint();
      // Without it the test could pass vacuously
      AtomicInteger pendingStages = new AtomicInteger(2);
      Promise<Void> drained = Promise.promise();

      // Two connections so that closing one does not trigger the connections list cleanup
      // (which kicks in once the number of closed connections reaches the pool maximum).
      getClientPool(ctx, 2).onComplete(result -> {
         if (result.failed())
            return;
         HttpClientPool client = result.result();

         SharedConnectionPool pool = (SharedConnectionPool) client.next();
         pool.executor().execute(() -> {
            Session session = SessionFactory.forTesting();
            HttpRunData.initForTesting(session);
            HttpRequest request = HttpRequestPool.get(session).acquire();
            request.method = HttpMethod.GET;
            request.path = "/";

            HttpResponseHandlers handlers = HttpResponseHandlersImpl.Builder.forTesting().build();
            request.start(pool, handlers, new SequenceInstance(), new Statistics(System.currentTimeMillis()));

            // Step 1: Session gets C (acquireNow)
            pool.acquire(false, (HttpConnection conn) -> {

               // Step 2: Request is sent, C is busy
               request.send(conn, null, true, null);

               // The pool registered its own close listener when the connection was created, so ours
               // runs after it and sees the connection already marked as closed.
               conn.context().channel().closeFuture().addListener(v -> pool.executor().execute(() -> {
                  ctx.verify(() -> {
                     assertThat(conn.isClosed()).as("connection must be marked closed").isTrue();
                     assertThat(conn.inFlight()).as("cancelRequests() must have cleared the in-flight request")
                           .isEqualTo(0);
                     assertThat(conn.pendingRequestCount()).as("no request may be left on the wire").isEqualTo(0);
                     assertThat(pool.connections()).as("the drain only sees connections tracked by the pool")
                           .contains(conn);
                     assertThat(pool.availableCount())
                           .as("only the untouched sibling connection may be queued, so conn is not in the deque")
                           .isEqualTo(1);

                     // Step 3 (Verification): cancelRequests() already called release(C). usedConnections is now 0.
                     assertThat(pool.usedConnectionsCount())
                           .as("cancelRequests() already returned the closed connection accounting to 0")
                           .isEqualTo(0);
                     pendingStages.decrementAndGet();
                  });

                  int availableBefore = pool.availableCount();
                  try {
                     // Step 4: Phase ends -> drain sees C is not in available queue.
                     // Without the fix, this calls release(C) again and crashes on assert used >= 0 (Watermarks.decrementUsed).
                     pool.onSessionTryTerminate();
                     pool.pulse();
                  } catch (Throwable t) {
                     // With assertions enabled the double release trips Watermarks.decrementUsed
                     ctx.failNow(t);
                     return;
                  }

                  ctx.verify(() -> {
                     assertThat(pool.usedConnectionsCount())
                           .as("drain must not release the closed connection again; " +
                                 "a negative count makes the next acquireNow() fail an assertion")
                           .isEqualTo(0);
                     assertThat(pool.availableCount())
                           .as("a closed connection must not be put back into the available deque")
                           .isEqualTo(availableBefore);
                     pendingStages.decrementAndGet();
                  });

                  drained.complete();
               }));

               // Close the connection while the request is on the wire.
               conn.close();
            });
         });
      });

      drained.future().onComplete(result -> {
         ctx.verify(() -> {
            assertThat(pendingStages.get())
                  .as("every verification stage must have run - a stage that was skipped means the "
                        + "drain never saw the closed-connection state this test is about")
                  .isZero();
            checkpoint.flag();
         });
      });
   }

   /**
    * Scenario: a response completes while the connection has a pending acquisition.
    *
    * The session does not send the request inline in acquire's consumer - the send runs in a
    * later task scheduled by session.proceed(). Until then the connection is checked out
    * (aboutToSend == 1) with fewer requests on the wire than the pipelining limit. When a
    * response on the same connection completes inside this window, releasePoolAndPulse()
    * must not report the connection as "became available": the pending send's
    * afterRequestSent() owns the re-add. Before the fix release() added the connection to
    * the available deque and afterRequestSent() added it again; the duplicate entry let
    * acquireNow() hand one connection to two consumers and made later releases trip
    * {@code assert !available.contains(connection)}.
    */
   @Test
   public void testResponseCompletionDuringPendingAcquireDoesNotDuplicateAvailable(VertxTestContext ctx) {
      var checkpoint = ctx.checkpoint();
      var reserved = new AtomicReference<HttpConnection>();

      getClientPool(ctx, 1, 2).onComplete(result -> {
         if (result.failed())
            return;
         HttpClientPool client = result.result();

         SharedConnectionPool pool = (SharedConnectionPool) client.next();
         pool.executor().execute(() -> {
            Session session1 = SessionFactory.forTesting();
            HttpRunData.initForTesting(session1);
            HttpRequest request1 = HttpRequestPool.get(session1).acquire();
            request1.method = HttpMethod.GET;
            request1.path = "/";

            Session session2 = SessionFactory.forTesting();
            HttpRunData.initForTesting(session2);
            HttpRequest request2 = HttpRequestPool.get(session2).acquire();
            request2.method = HttpMethod.GET;
            request2.path = "/";

            HttpResponseHandlers handlers1 = HttpResponseHandlersImpl.Builder.forTesting()
                  .onCompletion(s -> pool.executor().execute(() -> {
                     // By now request1's release() has run while the connection is still
                     // checked out for request2.
                     ctx.verify(() -> {
                        assertThat(pool.availableCount())
                              .as("a connection with a pending acquisition must not be added to the available deque")
                              .isZero();
                     });
                     // The deferred send: this is what the session's proceed() task would do.
                     request2.send(reserved.get(), null, true, null);
                  }))
                  .build();
            request1.start(pool, handlers1, new SequenceInstance(), new Statistics(System.currentTimeMillis()));

            HttpResponseHandlers handlers2 = HttpResponseHandlersImpl.Builder.forTesting()
                  .onCompletion(s -> pool.executor().execute(() -> ctx.verify(() -> {
                     assertThat(pool.availableCount())
                           .as("after all responses complete the connection must be in the available deque exactly once")
                           .isEqualTo(1);
                     assertThat(pool.inFlightCount())
                           .as("pool-level inFlight must be back to 0")
                           .isZero();
                     checkpoint.flag();
                  })))
                  .build();
            request2.start(pool, handlers2, new SequenceInstance(), new Statistics(System.currentTimeMillis()));

            pool.acquire(false, conn1 -> {
               request1.send(conn1, null, true, null);

               // Reserve the connection for request2 without sending it: this mimics the
               // window between HttpRequestContext.accept() and the session task that
               // performs the send.
               pool.acquire(false, conn2 -> {
                  reserved.set(conn2);
                  ctx.verify(() -> {
                     assertThat(conn2).as("there is only one connection").isSameAs(conn1);
                     assertThat(pool.availableCount())
                           .as("the reserved connection must be checked out of the available deque")
                           .isZero();
                  });
                  // Let the server respond to request1: the response is processed in a task
                  // queued after this one, i.e. inside the reservation window.
                  pendingRequest.thenAccept(
                        req -> pool.executor().execute(() -> req.response().setStatusCode(200).end("OK")));
               });
            });
         });
      });
   }

   /**
    * Same scenario as {@link #testResponseCompletionDuringPendingAcquireDoesNotDuplicateAvailable(VertxTestContext)}
    * but over cleartext HTTP/2 (h2c), where the availability boundary is maxStreams instead of
    * the HTTP/1.x pipelining limit. The server parks the request to "/park"; everything else
    * (including the h2c upgrade request) gets an immediate response.
    */
   @Test
   public void testResponseCompletionDuringPendingAcquireDoesNotDuplicateAvailableHttp2(VertxTestContext ctx) {
      var checkpoint = ctx.checkpoint();
      var reserved = new AtomicReference<HttpConnection>();
      var pendingH2Request = new CompletableFuture<HttpServerRequest>();

      HttpServer h2cServer = vertx.createHttpServer().requestHandler(req -> {
         if ("/park".equals(req.path()) && !pendingH2Request.isDone()) {
            pendingH2Request.complete(req);
         } else {
            req.response().setStatusCode(200).end("OK");
         }
      });
      cleanup.add(h2cServer::close);
      h2cServer.listen(0, "localhost").onComplete(ctx.succeeding(srv -> {
         // allowHttp1x(false) makes the client use h2c; maxHttp2Streams(2) lets one stream
         // complete while another acquisition is pending (inFlight() == maxStreams - 1).
         Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP)
               .host("localhost").port(srv.actualPort())
               .sharedConnections(1)
               .allowHttp1x(false)
               .maxHttp2Streams(2)
               .build(true);
         try {
            HttpClientPool client = HttpClientPoolImpl.forTesting(http, 1);
            client.start(result -> {
               if (result.failed()) {
                  ctx.failNow(result.cause());
                  return;
               }
               cleanup.add(client::shutdown);

               SharedConnectionPool pool = (SharedConnectionPool) client.next();
               pool.executor().execute(() -> {
                  Session session1 = SessionFactory.forTesting();
                  HttpRunData.initForTesting(session1);
                  HttpRequest request1 = HttpRequestPool.get(session1).acquire();
                  request1.method = HttpMethod.GET;
                  request1.path = "/park";

                  Session session2 = SessionFactory.forTesting();
                  HttpRunData.initForTesting(session2);
                  HttpRequest request2 = HttpRequestPool.get(session2).acquire();
                  request2.method = HttpMethod.GET;
                  request2.path = "/";

                  HttpResponseHandlers handlers1 = HttpResponseHandlersImpl.Builder.forTesting()
                        .onCompletion(s -> pool.executor().execute(() -> {
                           ctx.verify(() -> {
                              assertThat(pool.availableCount())
                                    .as("a connection with a pending acquisition must not be added"
                                          + " to the available deque")
                                    .isZero();
                           });
                           request2.send(reserved.get(), null, true, null);
                        }))
                        .build();
                  request1.start(pool, handlers1, new SequenceInstance(), new Statistics(System.currentTimeMillis()));

                  HttpResponseHandlers handlers2 = HttpResponseHandlersImpl.Builder.forTesting()
                        .onCompletion(s -> pool.executor().execute(() -> ctx.verify(() -> {
                           assertThat(pool.availableCount())
                                 .as("after all responses complete the connection must be in the"
                                       + " available deque exactly once")
                                 .isEqualTo(1);
                           assertThat(pool.inFlightCount())
                                 .as("pool-level inFlight must be back to 0")
                                 .isZero();
                           checkpoint.flag();
                        })))
                        .build();
                  request2.start(pool, handlers2, new SequenceInstance(), new Statistics(System.currentTimeMillis()));

                  pool.acquire(false, conn1 -> {
                     request1.send(conn1, null, true, null);

                     pool.acquire(false, conn2 -> {
                        reserved.set(conn2);
                        ctx.verify(() -> {
                           assertThat(conn2).as("there is only one connection").isSameAs(conn1);
                           assertThat(conn1.version())
                                 .as("the test must exercise HTTP/2, not a fallback to HTTP/1.x")
                                 .isEqualTo(HttpVersion.HTTP_2_0);
                           assertThat(pool.availableCount())
                                 .as("the reserved connection must be checked out of the available deque")
                                 .isZero();
                        });
                        pendingH2Request.thenAccept(
                              req -> pool.executor().execute(() -> req.response().setStatusCode(200).end("OK")));
                     });
                  });
               });
            });
         } catch (SSLException e) {
            ctx.failNow(e);
         }
      }));
   }

   private Future<HttpClientPool> getClientPool(VertxTestContext ctx) {
      return getClientPool(ctx, 1);
   }

   private Future<HttpClientPool> getClientPool(VertxTestContext ctx, int sharedConnections) {
      return getClientPool(ctx, sharedConnections, 1);
   }

   private Future<HttpClientPool> getClientPool(VertxTestContext ctx, int sharedConnections, int pipeliningLimit) {
      Http http = HttpBuilder.forTesting().protocol(Protocol.HTTP)
            .host("localhost").port(httpServer.actualPort())
            .sharedConnections(sharedConnections)
            .pipeliningLimit(pipeliningLimit)
            .build(true);
      try {
         HttpClientPool client = HttpClientPoolImpl.forTesting(http, 1);

         Promise<HttpClientPool> promise = Promise.promise();
         client.start(result -> {
            if (result.failed()) {
               ctx.failNow(result.cause());
               promise.fail(result.cause());
               return;
            }
            cleanup.add(client::shutdown);
            promise.complete(client);
         });
         return promise.future();
      } catch (SSLException e) {
         return Future.failedFuture(e);
      }
   }
}
