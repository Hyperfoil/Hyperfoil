package io.hyperfoil.benchmark.clustering;

import static io.hyperfoil.http.steps.HttpStepCatalog.SC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.BenchmarkBuilder;
import io.hyperfoil.http.api.HttpMethod;
import io.hyperfoil.http.config.HttpPluginBuilder;
import io.netty.buffer.Unpooled;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.internal.buffer.BufferInternal;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import io.vertx.junit5.Checkpoint;
import io.vertx.junit5.VertxTestContext;

// Note: the production SshDeployer copies just the .jar files on the classpath, which would leave the agents
// without any Hyperfoil classes when running from an IDE; the tests therefore use ClasspathDirSshDeployer, which
// also packs the classpath directories into jars.
// How to run this test: mvn clean package -Pbenchmark -pl test-suite -am -Dtest=ClusterTestCase -Dsurefire.failIfNoSpecifiedTests=false
// How to check the logs from the server side ( debug enabled by default ): tail -f test-suite/target/surefire-reports/io.hyperfoil.benchmark.clustering.ClusterTestCase-output.txt
// How to check the logs from the agent side: tail -f test-suite/target/hyperfoil/agents/ClusterTestCase/*/agent.*.log
@Tag("io.hyperfoil.test.Benchmark")
public class ClusterTestCase extends BaseClusteredTest {
   private static final int AGENTS = 2;

   public static io.hyperfoil.api.config.Benchmark testBenchmark(int agents, int port) {
      BenchmarkBuilder benchmarkBuilder = BenchmarkBuilder.builder().name("test");
      for (int i = 0; i < agents; ++i) {
         String agent = "agent" + i;
         benchmarkBuilder.addAgent(agent, "localhost", ClusterTestProperties.agentOptions(ClusterTestCase.class, agent));
      }
      // @formatter:off
      benchmarkBuilder
            .addPlugin(HttpPluginBuilder::new)
               .http()
                  .host("localhost").port(port)
                  .sharedConnections(10)
               .endHttp()
            .endPlugin()
            .addPhase("test").always(agents)
               .duration(5000)
               .scenario()
                  .initialSequence("test")
                     .step(SC).httpRequest(HttpMethod.GET)
                        .path("test")
                        .sla().addItem()
                           .meanResponseTime(10, TimeUnit.MILLISECONDS)
                           .limits().add(0.99, TimeUnit.MILLISECONDS.toNanos(100)).end()
                           .errorRatio(0.02)
                           .window(3000, TimeUnit.MILLISECONDS)
                        .endSLA().endList()
                     .endStep()
                  .endSequence()
               .endScenario()
            .endPhase();
      // @formatter:on
      return benchmarkBuilder.build();
   }

   @Override
   protected Handler<HttpServerRequest> getRequestHandler() {
      return req -> {
         try {
            Thread.sleep(10);
         } catch (InterruptedException e) {
            e.printStackTrace(); // TODO: Customise this generated block
         }
         req.response().end("test");
      };
   }

   @BeforeEach
   public void before(Vertx vertx, VertxTestContext ctx) {
      super.before(vertx, ctx);
      startController(ctx);
   }

   @Test
   public void startClusteredBenchmarkTest(VertxTestContext ctx) {
      assertTimeout(Duration.ofSeconds(120), () -> {
         WebClientOptions options = new WebClientOptions().setDefaultHost("localhost").setDefaultPort(controllerPort);
         WebClient client = WebClient.create(this.vertx, options.setFollowRedirects(false));
         var termination = ctx.checkpoint();

         // upload benchmark
         Promise<HttpResponse<Buffer>> uploadPromise = Promise.promise();
         client.post("/benchmark")
               .putHeader(HttpHeaders.CONTENT_TYPE.toString(), "application/java-serialized-object")
               .sendBuffer(
                     BufferInternal.buffer(Unpooled.wrappedBuffer(serialize(testBenchmark(AGENTS, httpServer.actualPort())))))
               .onComplete(ctx.succeeding(uploadPromise::complete));

         Promise<HttpResponse<Buffer>> benchmarkPromise = Promise.promise();
         uploadPromise.future().onSuccess(response -> {
            assertEquals(response.statusCode(), 204);
            assertEquals(response.getHeader(HttpHeaders.LOCATION.toString()),
                  "http://localhost:" + controllerPort + "/benchmark/test");
            // list benchmarks
            client.get("/benchmark").send().onComplete(ctx.succeeding(benchmarkPromise::complete));
         });

         Promise<HttpResponse<Buffer>> startPromise = Promise.promise();
         benchmarkPromise.future().onSuccess(response -> {
            assertEquals(response.statusCode(), 200);
            assertTrue(new JsonArray(response.bodyAsString()).contains("test"));
            //start benchmark running
            client.get("/benchmark/test/start").send().onComplete(ctx.succeeding(startPromise::complete));
         });

         startPromise.future().onSuccess(response -> {
            assertEquals(response.statusCode(), 202);
            String location = response.getHeader(HttpHeaders.LOCATION.toString());
            getStatus(ctx, client, location, termination);
         });
      });
   }

   private void getStatus(VertxTestContext ctx, WebClient client, String location, Checkpoint termination) {
      client.get(location).send().onComplete(ctx.succeeding(response -> {
         assertEquals(response.statusCode(), 200);
         try {
            JsonObject status = new JsonObject(response.bodyAsString());
            assertThat(status.getString("benchmark")).isEqualTo("test");
            if (status.getString("terminated") != null) {
               JsonArray errors = status.getJsonArray("errors");
               assertThat(errors).isNotNull();
               assertThat(errors.size()).withFailMessage("Found errors: %s", errors).isEqualTo(0);
               assertThat(status.getString("started")).isNotNull();
               JsonArray agents = status.getJsonArray("agents");
               for (int i = 0; i < agents.size(); ++i) {
                  assertThat(agents.getJsonObject(i).getString("status")).isNotEqualTo("STARTING");
               }
               termination.flag();
            } else {
               vertx.setTimer(100, id -> {
                  getStatus(ctx, client, location, termination);
               });
            }
         } catch (Throwable t) {
            log.error("Error checking benchmark status", t);
            ctx.failNow(t);
            throw t;
         }
      }));
   }

   private byte[] serialize(Serializable object) {
      try {
         ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
         try (ObjectOutputStream objectOutputStream = new ObjectOutputStream(byteArrayOutputStream)) {
            objectOutputStream.writeObject(object);
         }
         byteArrayOutputStream.flush();
         return byteArrayOutputStream.toByteArray();
      } catch (IOException e) {
         throw new AssertionError(e);
      }
   }

}
