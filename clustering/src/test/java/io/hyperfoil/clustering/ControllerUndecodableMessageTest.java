package io.hyperfoil.clustering;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.hyperfoil.internal.Properties;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.core.json.JsonObject;

/**
 * A message the controller cannot decode arrives as a null body (e.g. because of a Hyperfoil version
 * mismatch). The controller must answer it with a failed reply instead of acknowledging or ignoring it:
 * the agent learns the reason at once, instead of timing out on a reply that never comes or counting
 * unrecorded statistics as delivered.
 */
public class ControllerUndecodableMessageTest {
   private static final long TIMEOUT_MS = 20_000;

   private Vertx vertx;

   @BeforeEach
   public void before() throws Exception {
      vertx = Vertx.vertx();
      Codecs.register(vertx);
      JsonObject config = new JsonObject()
            .put(Properties.CONTROLLER_HOST, "127.0.0.1")
            .put(Properties.CONTROLLER_PORT, 0);
      vertx.deployVerticle(new ControllerVerticle(), new DeploymentOptions().setConfig(config))
            .toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
   }

   @AfterEach
   public void after() throws Exception {
      vertx.close().toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
   }

   @Test
   public void shouldTellAnAgentWhoseHelloItCannotDecode() throws Exception {
      Throwable failure = request(Feeds.DISCOVERY);

      assertInstanceOf(ReplyException.class, failure, "the undecodable hello must be answered with a failure");
      ReplyException reply = (ReplyException) failure;
      assertEquals(ReplyFailure.RECIPIENT_FAILURE, reply.failureType(), "no reply was sent: " + reply.getMessage());
      assertTrue(reply.getMessage().contains("same version"),
            "the reason must point at the version mismatch, was: " + reply.getMessage());
   }

   @Test
   public void shouldTellAnAgentWhoseStatusReportItCannotDecode() throws Exception {
      Throwable failure = request(Feeds.RESPONSE);

      assertInstanceOf(ReplyException.class, failure,
            "the undecodable status report must be answered with a failure");
      ReplyException reply = (ReplyException) failure;
      assertEquals(ReplyFailure.RECIPIENT_FAILURE, reply.failureType(), "no reply was sent: " + reply.getMessage());
      assertTrue(reply.getMessage().contains("same version"),
            "the reason must point at the version mismatch, was: " + reply.getMessage());
   }

   @Test
   public void mustNotAcknowledgeStatsItCannotDecode() throws Exception {
      Throwable failure = request(Feeds.STATS);

      assertInstanceOf(ReplyException.class, failure, "the undecodable stats must be answered with a failure");
      ReplyException reply = (ReplyException) failure;
      assertEquals(ReplyFailure.RECIPIENT_FAILURE, reply.failureType(), "no reply was sent: " + reply.getMessage());
      assertTrue(reply.getMessage().contains("same version"),
            "the reason must point at the version mismatch, was: " + reply.getMessage());
   }

   /**
    * @return the reply failure, or null when the request succeeded - with a short send timeout, because
    *         without the failed reply the request only ever ends with a timeout.
    */
   private Throwable request(String address) throws Exception {
      DeliveryOptions options = new DeliveryOptions().setSendTimeout(5_000);
      return vertx.eventBus().request(address, null, options)
            .transform(result -> Future.succeededFuture(result.cause()))
            .toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
   }
}
