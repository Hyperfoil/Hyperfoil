package io.hyperfoil.webcli;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.TimeUnit;

import org.aesh.command.invocation.CommandInvocationProvider;
import org.aesh.command.registry.CommandRegistryException;
import org.aesh.command.settings.SettingsBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.hyperfoil.cli.context.HyperfoilCliContext;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.vertx.core.Vertx;
import io.vertx.core.http.ServerWebSocket;

public class WebCliSessionTest {
   private static final long TIMEOUT_MS = 10_000;

   private Vertx vertx;
   private ServerWebSocket socket;

   @BeforeEach
   public void before() {
      vertx = Vertx.vertx();
      socket = mock(ServerWebSocket.class);
      when(socket.query()).thenReturn("session-test");
   }

   @AfterEach
   public void after() throws Exception {
      vertx.close().toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
   }

   @Test
   public void failedSetupClosesTheSocket() {
      WebCLI webCli = new WebCLI(vertx) {
         @Override
         protected <CI extends HyperfoilCommandInvocation> SettingsBuilder<CI> settingsBuilder(
               HyperfoilCliContext context, CommandInvocationProvider<CI> provider) throws CommandRegistryException {
            throw new CommandRegistryException("no commands in this test");
         }
      };

      assertThrows(IllegalStateException.class, () -> webCli.handle(socket));

      // The browser must not be left waiting on a session that will never start.
      // closeFailedSession closes the connection, the client and the pipes first and
      // the socket last, so seeing the socket closed proves the cleanup ran at all.
      verify(socket).close();
   }
}
