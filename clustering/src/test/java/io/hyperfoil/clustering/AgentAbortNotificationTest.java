package io.hyperfoil.clustering;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.config.BenchmarkBuilder;
import io.hyperfoil.clustering.messages.AgentControlMessage;
import io.hyperfoil.clustering.messages.AgentReadyMessage;
import io.hyperfoil.clustering.messages.ErrorMessage;
import io.hyperfoil.clustering.messenger.EventBusMessenger;
import io.hyperfoil.clustering.messenger.Messenger;
import io.hyperfoil.core.builders.StepCatalog;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;

/**
 * In local mode, the agent and the controller use the same Vert.x instance.
 * When the agent cannot send the abort message, it must undeploy itself.
 * It must not close Vert.x, because that also stops the controller.
 */
public class AgentAbortNotificationTest {
   private static final long TIMEOUT_MS = 10_000;
   private static final String RUN_ID = "0000000000000000";

   private Vertx vertx;

   @BeforeEach
   public void before() {
      vertx = Vertx.vertx();
      Codecs.register(vertx);
   }

   @AfterEach
   public void after() throws Exception {
      await(vertx.close());
   }

   @Test
   public void agentUndeploysItselfAndDoesNotCloseVertx() throws Exception {
      CountDownLatch settled = new CountDownLatch(1);
      FakeController controller = new FakeController(settled);
      await(vertx.deployVerticle(controller));

      AgentWithBrokenSend agent = new AgentWithBrokenSend();
      JsonObject config = new JsonObject().put("name", "test-agent").put("runId", RUN_ID);
      String agentId = await(vertx.deployVerticle(agent, new DeploymentOptions().setConfig(config)));

      // After the initialization the agent reports readiness over the messenger. That send
      // fails, so the agent aborts the run; the error report fails too.
      String agentAddress = "__hyperfoil.agent." + RUN_ID + ".test-agent.in-vm." + agentId;
      await(vertx.eventBus().request(agentAddress,
            new AgentControlMessage(AgentControlMessage.Command.INITIALIZE, 0, benchmark())));

      // The wait ends when the agent is gone, or when the controller is stopped (the bug).
      // The timer notices when the agent is gone. If Vert.x is closed, the timer dies
      // with it, and the controller's stop() ends the wait instead.
      long timerId = vertx.setPeriodic(20, nil -> {
         if (!vertx.deploymentIDs().contains(agentId)) {
            settled.countDown();
         }
      });
      try {
         if (!settled.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw new AssertionError("The agent did not undeploy");
         }
      } finally {
         vertx.cancelTimer(timerId);
      }

      assertFalse(controller.stopped, "Vert.x was closed, so the controller stopped");
      assertFalse(vertx.deploymentIDs().contains(agentId), "The agent is still deployed");

      // The agent sent "ready" first, then the error.
      assertEquals(AgentReadyMessage.class, agent.sentMessages.get(0));
      assertEquals(ErrorMessage.class, agent.sentMessages.get(1));
   }

   /** The phase starts after one hour, so nothing runs during the test. */
   private static Benchmark benchmark() {
      BenchmarkBuilder builder = BenchmarkBuilder.builder().name("agent-abort-notification");
      builder.addPhase("main").always(1).startTime(TimeUnit.HOURS.toMillis(1)).duration(1000)
            .scenario()
            .initialSequence("sequence")
            .step(StepCatalog.SC).thinkTime(1, TimeUnit.MILLISECONDS)
            .endStep()
            .endSequence();
      return builder.build();
   }

   private static <T> T await(Future<T> future) throws Exception {
      return future.toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
   }

   /** Plays the controller. If Vert.x is closed, stop() is called. */
   private static final class FakeController extends AbstractVerticle {
      private final CountDownLatch settled;
      private volatile boolean stopped;

      FakeController(CountDownLatch settled) {
         this.settled = settled;
      }

      @Override
      public void stop() {
         stopped = true;
         // When Vert.x is closed the timer does not run anymore; this ends the wait.
         settled.countDown();
      }
   }

   /** An agent where every send fails. It records what it tried to send. */
   private static final class AgentWithBrokenSend extends AgentVerticle {
      private final List<Class<?>> sentMessages = new CopyOnWriteArrayList<>();

      @Override
      Messenger createMessenger() {
         return new EventBusMessenger(vertx) {
            @Override
            public void send(String address, Object message, Consumer<Throwable> onFailure) {
               sentMessages.add(message.getClass());
               onFailure.accept(new UncheckedIOException(new IOException("Send failed")));
            }
         };
      }
   }
}
