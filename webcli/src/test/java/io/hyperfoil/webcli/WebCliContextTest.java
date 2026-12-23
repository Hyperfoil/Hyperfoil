package io.hyperfoil.webcli;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.OutputStreamWriter;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.vertx.core.Vertx;
import io.vertx.core.http.ServerWebSocket;

/**
 * Unlike WebCliPromptTest these tests run whatever terminal the JVM has: the web
 * console's user sits in the browser, not at the controller's terminal.
 */
public class WebCliContextTest {
   private static final long TIMEOUT_MS = 10_000;

   private Vertx vertx;

   @BeforeEach
   public void before() {
      vertx = Vertx.vertx();
   }

   @AfterEach
   public void after() throws Exception {
      vertx.close().toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
   }

   @Test
   public void browserSessionCanAlwaysPromptItsUser() {
      WebCliContext context = new WebCliContext(vertx,
            mock(OutputStreamWriter.class), mock(WebsocketOutputStream.class), mock(ServerWebSocket.class));

      assertTrue(context.canPromptUser(), "the browser user can always be prompted");
   }
}
