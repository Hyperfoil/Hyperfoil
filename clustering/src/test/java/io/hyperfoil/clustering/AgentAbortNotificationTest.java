package io.hyperfoil.clustering;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import io.hyperfoil.clustering.messages.AgentControlMessage;
import io.hyperfoil.clustering.messenger.EventBusMessenger;
import io.hyperfoil.clustering.messenger.Messenger;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;

/**
 * In local mode, the agent and the controller use the same Vert.x instance.
 * When the agent cannot send the abort message - the request fails, or the transport throws
 * instead of returning a failed future - it must undeploy itself.
 * It must not close Vert.x, because that also stops the controller.
 */
public class AgentAbortNotificationTest extends AgentVerticleTestBase {

   @Test
   public void agentUndeploysItselfAndDoesNotCloseVertx() throws Exception {
      AgentWithBrokenRequests agent = new AgentWithBrokenRequests(false);
      awaitUndeploy(agent, agent.sentMessages);
   }

   @Test
   public void aThrowingTransportStillAbortsTheRun() throws Exception {
      AgentWithBrokenRequests agent = new AgentWithBrokenRequests(true);
      awaitUndeploy(agent, agent.sentMessages);
   }

   /**
    * The ready notice cannot be sent, so the agent aborts the run; the abort report cannot be sent
    * either, so the agent must undeploy itself. Runs for both failure modes: a failed future and a
    * throw on the caller's stack.
    */
   private void awaitUndeploy(AgentVerticle agent, List<Object> sentMessages) throws Exception {
      JsonObject config = new JsonObject().put("name", "test-agent").put("runId", RUN_ID);
      String agentId = await(vertx.deployVerticle(agent, new DeploymentOptions().setConfig(config)));

      // After the initialization the agent reports readiness over the messenger. That message never
      // leaves the node, so the agent aborts the run; the abort report never leaves it either.
      String agentAddress = "__hyperfoil.agent." + RUN_ID + ".test-agent.in-vm." + agentId;
      await(vertx.eventBus().request(agentAddress,
            new AgentControlMessage(AgentControlMessage.Command.INITIALIZE, 0, benchmark("agent-abort-notification"))));

      awaitAgentGone(agentId);

      // The agent sent "ready" first, then the fatal abort.
      assertFatalAbortFollowsReady(sentMessages);
   }

   /**
    * An agent whose response-feed messages never leave the node: the request fails on the spot, as
    * a failed future or as a throw. It records what it tried to send.
    */
   private static final class AgentWithBrokenRequests extends AgentVerticle {
      private final List<Object> sentMessages = new CopyOnWriteArrayList<>();
      private final boolean failByThrowing;

      AgentWithBrokenRequests(boolean failByThrowing) {
         this.failByThrowing = failByThrowing;
      }

      @Override
      Messenger createMessenger() {
         return new EventBusMessenger(vertx) {
            @Override
            public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
               if (Feeds.RESPONSE.equals(address)) {
                  return failedResponse(message, onFailure);
               }
               return super.request(address, message, onFailure);
            }

            @Override
            public <T> Future<T> request(String address, Object message, long timeoutMs, Consumer<Throwable> onFailure) {
               if (Feeds.RESPONSE.equals(address)) {
                  return failedResponse(message, onFailure);
               }
               return super.request(address, message, timeoutMs, onFailure);
            }

            private <T> Future<T> failedResponse(Object message, Consumer<Throwable> onFailure) {
               sentMessages.add(message);
               RuntimeException failure = new UncheckedIOException(new IOException("Send failed"));
               if (failByThrowing) {
                  throw failure;
               }
               onFailure.accept(failure);
               return Future.failedFuture(failure);
            }
         };
      }
   }
}
