package io.hyperfoil.core.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.kohsuke.MetaInfServices;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.config.BenchmarkBuilder;
import io.hyperfoil.api.config.PluginBuilder;
import io.hyperfoil.api.config.PluginConfig;
import io.hyperfoil.api.config.Scenario;
import io.hyperfoil.api.connection.ConnectionStatsConsumer;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.core.api.Plugin;
import io.hyperfoil.core.api.PluginRunData;
import io.hyperfoil.core.builders.StepCatalog;
import io.hyperfoil.core.parser.ErgonomicsParser;
import io.hyperfoil.core.parser.Parser;
import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;

/**
 * Verifies that failures propagate through the Vert.x future to JDK completion stage bridging in
 * {@code SimulationRunner.openConnections}, covering:
 * <ul>
 * <li>a blocking handler that fails (the blocking operation throws),</li>
 * <li>a plugin-registered stage that completes exceptionally on a non-Vert.x thread once the completion
 * handler is registered, and</li>
 * <li>invocation both outside of a Vert.x context (like {@link LocalSimulationRunner}, which runs the blocking
 * handler inline) and inside one (like the clustering agent verticle, which uses {@code vertx::executeBlocking}),
 * asserting that the completion handler is dispatched back onto the invoking context.</li>
 * </ul>
 */
@ExtendWith(VertxExtension.class)
public class SimulationRunnerOpenConnectionsTest {
   private static final long TIMEOUT_SECONDS = 20;

   /**
    * Mimics the blocking handler used by {@link LocalSimulationRunner}: the callable runs inline on the invoking
    * thread and failures are reported through the returned future.
    */
   private static final Function<Callable<Void>, Future<Void>> INLINE_BLOCKING_HANDLER = callable -> {
      try {
         callable.call();
         return Future.succeededFuture();
      } catch (Exception e) {
         return Future.failedFuture(e);
      }
   };

   @Test
   public void testBlockingHandlerFailureWithoutVertxContext() throws InterruptedException {
      SimulationRunner runner = newRunner(OpenConnectionsBehavior.FAIL_IN_BLOCKING_HANDLER);
      try {
         runner.init();
         OpenConnectionsInvocation invocation = openConnections(runner, INLINE_BLOCKING_HANDLER, null);
         assertTrue(invocation.asyncResult.failed());
         assertThat(invocation.asyncResult.cause()).isInstanceOf(IllegalStateException.class)
               .hasMessage(TestConnectionRunData.BLOCKING_HANDLER_FAILURE_MESSAGE);
      } finally {
         runner.shutdown();
      }
   }

   @Test
   public void testBlockingHandlerFailureOnVertxContext(Vertx vertx) throws InterruptedException {
      SimulationRunner runner = newRunner(OpenConnectionsBehavior.FAIL_IN_BLOCKING_HANDLER);
      try {
         runner.init();
         OpenConnectionsInvocation invocation = openConnections(runner, vertx::executeBlocking, vertx);
         assertThat(invocation.callbackContext).isSameAs(invocation.invokingContext);
         assertTrue(invocation.asyncResult.failed());
         assertThat(invocation.asyncResult.cause()).isInstanceOf(IllegalStateException.class)
               .hasMessage(TestConnectionRunData.BLOCKING_HANDLER_FAILURE_MESSAGE);
      } finally {
         runner.shutdown();
      }
   }

   @Test
   public void testExceptionallyCompletedStageWithoutVertxContext() throws InterruptedException {
      CompletableFuture<Void> stage = new CompletableFuture<>();
      SimulationRunner runner = newRunner(OpenConnectionsBehavior.COMPLETE_STAGE_EXCEPTIONALLY, stage);
      try {
         runner.init();
         OpenConnectionsInvocation invocation = openConnections(runner, INLINE_BLOCKING_HANDLER, null, stage);
         assertTrue(invocation.asyncResult.failed());
         assertThat(invocation.asyncResult.cause()).isInstanceOf(IllegalStateException.class)
               .hasMessage(TestConnectionRunData.EXCEPTIONALLY_COMPLETED_STAGE_MESSAGE);
      } finally {
         runner.shutdown();
      }
   }

   /**
    * Unlike the other on-context tests, the stage is completed from a non-Vert.x thread after
    * {@code SimulationRunner.openConnections} returned, so this test locks down the context-aware dispatch in
    * {@code SimulationRunner.openConnections} ({@code Future.fromCompletionStage(stage, ctx)}): the completion
    * handler must be dispatched onto the invoking context, not run on the thread that completed the stage.
    */
   @Test
   public void testExceptionallyCompletedStageOnVertxContext(Vertx vertx) throws InterruptedException {
      CompletableFuture<Void> stage = new CompletableFuture<>();
      SimulationRunner runner = newRunner(OpenConnectionsBehavior.COMPLETE_STAGE_EXCEPTIONALLY, stage);
      try {
         runner.init();
         OpenConnectionsInvocation invocation = openConnections(runner, vertx::executeBlocking, vertx, stage);
         assertThat(invocation.callbackContext).isSameAs(invocation.invokingContext);
         assertTrue(invocation.asyncResult.failed());
         assertThat(invocation.asyncResult.cause()).isInstanceOf(IllegalStateException.class)
               .hasMessage(TestConnectionRunData.EXCEPTIONALLY_COMPLETED_STAGE_MESSAGE);
      } finally {
         runner.shutdown();
      }
   }

   @Test
   public void testSuccessWithoutVertxContext() throws InterruptedException {
      SimulationRunner runner = newRunner(OpenConnectionsBehavior.SUCCEED);
      try {
         runner.init();
         OpenConnectionsInvocation invocation = openConnections(runner, INLINE_BLOCKING_HANDLER, null);
         assertTrue(invocation.asyncResult.succeeded());
      } finally {
         runner.shutdown();
      }
   }

   @Test
   public void testSuccessOnVertxContext(Vertx vertx) throws InterruptedException {
      SimulationRunner runner = newRunner(OpenConnectionsBehavior.SUCCEED);
      try {
         runner.init();
         OpenConnectionsInvocation invocation = openConnections(runner, vertx::executeBlocking, vertx);
         assertThat(invocation.callbackContext).isSameAs(invocation.invokingContext);
         assertTrue(invocation.asyncResult.succeeded());
      } finally {
         runner.shutdown();
      }
   }

   private static SimulationRunner newRunner(OpenConnectionsBehavior behavior) {
      return newRunner(behavior, null);
   }

   /**
    * @param stage the stage the run data registers; completed by the test on a non-Vert.x thread after
    *        {@code SimulationRunner.openConnections} returned, or {@code null} when the behavior
    *        does not use a stage
    */
   private static SimulationRunner newRunner(OpenConnectionsBehavior behavior, CompletableFuture<Void> stage) {
      return new SimulationRunner(benchmark(behavior, stage), "open-connections-test", 0, error -> {
      });
   }

   private static Benchmark benchmark(OpenConnectionsBehavior behavior, CompletableFuture<Void> stage) {
      BenchmarkBuilder builder = BenchmarkBuilder.builder().name("open-connections-test");
      builder.addPlugin(parent -> new TestConnectionPluginBuilder(parent, behavior, stage));
      // The phase is never started: the test exercises init() and openConnections() only
      builder.addPhase("main").constantRate(1).duration(1000)
            .scenario()
            .initialSequence("sequence")
            .step(StepCatalog.SC).thinkTime(1, TimeUnit.MILLISECONDS)
            .endStep()
            .endSequence();
      return builder.build();
   }

   /**
    * Invokes {@code SimulationRunner.openConnections} either on the current thread (when {@code vertx} is null, i.e.
    * without a Vert.x context) or on a Vert.x context thread, and awaits the completion handler.
    */
   private static OpenConnectionsInvocation openConnections(SimulationRunner runner,
         Function<Callable<Void>, Future<Void>> blockingHandler, Vertx vertx) throws InterruptedException {
      return openConnections(runner, blockingHandler, vertx, null);
   }

   /**
    * Same as above, and when {@code stage} is non-null it is completed exceptionally on a non-Vert.x thread after
    * {@code SimulationRunner.openConnections} returned. The completion handler is registered by then, so the
    * callback can only run on the invoking context through the context dispatch, never synchronously on this
    * thread: completing the stage earlier would let the handler fire inline before it is registered.
    */
   private static OpenConnectionsInvocation openConnections(SimulationRunner runner,
         Function<Callable<Void>, Future<Void>> blockingHandler, Vertx vertx, CompletableFuture<Void> stage)
         throws InterruptedException {
      CountDownLatch latch = new CountDownLatch(1);
      AtomicReference<AsyncResult<Void>> asyncResult = new AtomicReference<>();
      AtomicReference<Context> invokingContext = new AtomicReference<>();
      AtomicReference<Context> callbackContext = new AtomicReference<>();
      Handler<Void> invocation = ignored -> {
         invokingContext.set(Vertx.currentContext());
         runner.openConnections(blockingHandler, res -> {
            callbackContext.set(Vertx.currentContext());
            asyncResult.set(res);
            latch.countDown();
         });
         if (stage != null) {
            CompletableFuture.runAsync(() -> stage.completeExceptionally(
                  new IllegalStateException(TestConnectionRunData.EXCEPTIONALLY_COMPLETED_STAGE_MESSAGE)));
         }
      };
      if (vertx != null) {
         vertx.runOnContext(invocation);
      } else {
         invocation.handle(null);
      }
      assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
            "The openConnections completion handler was not invoked within " + TIMEOUT_SECONDS + " s");
      return new OpenConnectionsInvocation(asyncResult.get(), invokingContext.get(), callbackContext.get());
   }

   /**
    * Result of one {@code openConnections} invocation: the result passed to the completion handler, the Vert.x
    * context in which {@code openConnections} was invoked, and the context in which the completion handler ran.
    */
   private static final class OpenConnectionsInvocation {
      final AsyncResult<Void> asyncResult;
      final Context invokingContext;
      final Context callbackContext;

      OpenConnectionsInvocation(AsyncResult<Void> asyncResult, Context invokingContext, Context callbackContext) {
         this.asyncResult = asyncResult;
         this.invokingContext = invokingContext;
         this.callbackContext = callbackContext;
      }
   }

   /** How the test plugin run data behaves in {@code openConnections}. */
   private enum OpenConnectionsBehavior {
      /** The operation delegated to the blocking handler completes normally. */
      SUCCEED,
      /** The operation delegated to the blocking handler throws, so the handler's stage must complete exceptionally. */
      FAIL_IN_BLOCKING_HANDLER,
      /** The plugin registers a stage that the test completes exceptionally after the completion handler is registered. */
      COMPLETE_STAGE_EXCEPTIONALLY
   }

   /**
    * Test-only plugin; discovered through {@link Plugin#lookup} via the service file generated by the
    * {@code metainf-services} annotation processor.
    */
   @MetaInfServices(Plugin.class)
   public static class TestConnectionPlugin implements Plugin {
      @Override
      public Class<? extends PluginConfig> configClass() {
         return TestConnectionConfig.class;
      }

      @Override
      public String name() {
         return "open-connections-test";
      }

      @Override
      public Parser<BenchmarkBuilder> parser() {
         // This plugin cannot be configured from YAML; the no-op keeps BenchmarkParser registration satisfied
         return (ctx, target) -> {
         };
      }

      @Override
      public void enhanceErgonomics(ErgonomicsParser ergonomicsParser) {
      }

      @Override
      public PluginRunData createRunData(Benchmark benchmark, ScheduledExecutorService[] executors, int agentId) {
         return new TestConnectionRunData(benchmark.plugin(TestConnectionConfig.class));
      }
   }

   public static class TestConnectionConfig implements PluginConfig {
      final OpenConnectionsBehavior behavior;
      /** Registered by the run data; completed by the test on a non-Vert.x thread after registration. */
      final CompletableFuture<Void> stage;

      TestConnectionConfig(OpenConnectionsBehavior behavior, CompletableFuture<Void> stage) {
         this.behavior = behavior;
         this.stage = stage;
      }
   }

   public static class TestConnectionPluginBuilder extends PluginBuilder<TestConnectionConfig> {
      private final OpenConnectionsBehavior behavior;
      private final CompletableFuture<Void> stage;

      public TestConnectionPluginBuilder(BenchmarkBuilder parent, OpenConnectionsBehavior behavior,
            CompletableFuture<Void> stage) {
         super(parent);
         this.behavior = behavior;
         this.stage = stage;
      }

      @Override
      public TestConnectionConfig ergonomics() {
         // This plugin does not define any ergonomics
         return null;
      }

      @Override
      public void prepareBuild() {
      }

      @Override
      public TestConnectionConfig build() {
         return new TestConnectionConfig(behavior, stage);
      }
   }

   public static class TestConnectionRunData implements PluginRunData {
      static final String BLOCKING_HANDLER_FAILURE_MESSAGE = "Blocking handler operation failed";
      static final String EXCEPTIONALLY_COMPLETED_STAGE_MESSAGE = "Client pool failed to start";

      private final OpenConnectionsBehavior behavior;
      private final CompletableFuture<Void> stage;

      TestConnectionRunData(TestConnectionConfig config) {
         this.behavior = config.behavior;
         this.stage = config.stage;
      }

      @Override
      public void initSession(Session session, int executorId, Scenario scenario, Clock clock) {
      }

      @Override
      public void openConnections(Function<Callable<Void>, CompletionStage<Void>> blockingHandler,
            Consumer<CompletionStage<Void>> promiseCollector) {
         switch (behavior) {
            case SUCCEED:
               // Mimics HotRodRunData: the blocking operation is delegated to the handler
               promiseCollector.accept(blockingHandler.apply(() -> null));
               break;
            case FAIL_IN_BLOCKING_HANDLER:
               promiseCollector.accept(blockingHandler.apply(() -> {
                  throw new IllegalStateException(BLOCKING_HANDLER_FAILURE_MESSAGE);
               }));
               break;
            case COMPLETE_STAGE_EXCEPTIONALLY:
               // Mimics HttpRunData: register a stage that is completed later. The test completes it on a
               // non-Vert.x thread after SimulationRunner.openConnections returned, so the completion handler
               // is registered by then and the on-context test locks down the context dispatch in
               // SimulationRunner.openConnections (Future.fromCompletionStage(stage, ctx)).
               promiseCollector.accept(stage);
               break;
         }
      }

      @Override
      public void listConnections(Consumer<String> connectionCollector) {
      }

      @Override
      public void visitConnectionStats(ConnectionStatsConsumer consumer) {
      }

      @Override
      public void shutdown() {
      }
   }
}
