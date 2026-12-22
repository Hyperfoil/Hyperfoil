package io.hyperfoil.webcli;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.aesh.AeshConsoleRunner;
import org.aesh.command.Command;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandException;
import org.aesh.command.CommandResult;
import org.aesh.command.settings.Settings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.hyperfoil.cli.CliUtil;
import io.hyperfoil.cli.commands.ServerCommand;
import io.hyperfoil.cli.context.HyperfoilCliContext;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.ServerWebSocket;

/**
 * The controller usually runs headless (container, service), so the JVM running the web
 * console has no terminal. The browser user must still be asked: aesh reads the answer
 * from the pipe the websocket feeds. These tests run headless too, like CI.
 */
public class WebCliPromptTest {
   private static final long TIMEOUT_MS = 10_000;

   private Vertx vertx;
   private ServerWebSocket socket;
   private List<String> frames;
   private AeshConsoleRunner runner;
   private WebCliContext sessionContext;

   @BeforeEach
   public void before() {
      // A TTY-attached JVM could read the prompt through aesh even without the fix, so the
      // test would not catch the regression there. Surefire forks with piped streams, so
      // this runs like a headless controller.
      assumeFalse(CliUtil.hasControllingTerminal(), "this test needs a JVM without a controlling terminal");
      vertx = Vertx.vertx();
      frames = new CopyOnWriteArrayList<>();
      socket = mockSocket(frames);
      PromptCommand.answered = new CountDownLatch(1);
      PromptCommand.yes = false;
   }

   @AfterEach
   public void after() throws Exception {
      try {
         if (runner != null) {
            try {
               // The browser closes the tab: same session-teardown path as production.
               capturedCloseHandler().handle(null);
            } finally {
               // That teardown only schedules the session cleanup for later; stop the
               // runner now so the console thread and the pipes do not outlive the test.
               runner.stop();
            }
         }
      } finally {
         if (vertx != null) {
            vertx.close().toCompletionStage().toCompletableFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
         }
      }
   }

   @Test
   public void browserUserAnswersThePromptOverTheWebsocket() throws Exception {
      WebCLI webCli = webCliWithPromptCommand();
      webCli.handle(socket);
      Handler<String> onText = capturedTextHandler(socket);

      onText.handle("prompt-me\n");

      // The question must reach the browser even though this JVM has no terminal.
      awaitUntil("the question on the browser", () -> sentToBrowser("Please answer"));
      onText.handle("n\n");

      assertTrue(PromptCommand.answered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the command must finish after the browser answered; frames so far: " + frames);
      assertFalse(PromptCommand.yes, "the browser answer must be honoured");
      awaitUntil("the command's outcome on the browser", () -> sentToBrowser("declined"));
   }

   @Test
   public void browserUserConfirmsThePromptOverTheWebsocket() throws Exception {
      WebCLI webCli = webCliWithPromptCommand();
      webCli.handle(socket);
      Handler<String> onText = capturedTextHandler(socket);

      onText.handle("prompt-me\n");

      awaitUntil("the question on the browser", () -> sentToBrowser("Please answer"));
      onText.handle("y\n");

      assertTrue(PromptCommand.answered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the command must finish after the browser answered; frames so far: " + frames);
      assertTrue(PromptCommand.yes, "the browser answer must be honoured");
      awaitUntil("the command's outcome on the browser", () -> sentToBrowser("confirmed"));
   }

   @Test
   public void eofFromTheBrowserDeclinesThePrompt() throws Exception {
      WebCLI webCli = webCliWithPromptCommand();
      webCli.handle(socket);
      Handler<String> onText = capturedTextHandler(socket);

      onText.handle("prompt-me\n");

      awaitUntil("the question on the browser", () -> sentToBrowser("Please answer"));
      // Ctrl+D: readLine() returns null when the input delivers EOF.
      onText.handle("\u0004");

      assertTrue(PromptCommand.answered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the command must finish after EOF; frames so far: " + frames);
      assertFalse(PromptCommand.yes, "EOF must decline the question");
      awaitUntil("the command's outcome on the browser", () -> sentToBrowser("declined"));
   }

   @Test
   public void sessionExpiryUnblocksTheCommandParkedOnThePrompt() throws Exception {
      WebCLI webCli = webCliWithPromptCommand();
      webCli.handle(socket);
      Handler<String> onText = capturedTextHandler(socket);

      onText.handle("prompt-me\n");

      awaitUntil("the question on the browser", () -> sentToBrowser("Please answer"));

      // The browser never answers and never reconnects: when the session expires the
      // teardown must end the parked command instead of leaving it waiting forever.
      capturedCloseHandler().handle(null);
      webCli.stopSession(sessionContext);

      assertTrue(PromptCommand.answered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the parked command must end when its session expires; frames so far: " + frames);
      assertFalse(PromptCommand.yes, "session expiry must not confirm the prompt");
   }

   @Test
   public void reconnectAfterDisconnectContinuesTheSession() throws Exception {
      WebCLI webCli = webCliWithPromptCommand();
      webCli.handle(socket);
      Handler<String> onText = capturedTextHandler(socket);

      onText.handle("prompt-me\n");
      awaitUntil("the question on the browser", () -> sentToBrowser("Please answer"));
      onText.handle("y\n");

      assertTrue(PromptCommand.answered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the first command must finish after the browser answered; frames so far: " + frames);
      // The outcome is flushed on a timer: it must reach the socket that is about to be
      // dropped, or it would flush to the reconnected one instead.
      awaitUntil("the first command's outcome on the browser", () -> sentToBrowser("confirmed"));

      // The browser drops the socket and reconnects with a new one under the same session id.
      capturedCloseHandler().handle(null);
      List<String> reconnectedFrames = new CopyOnWriteArrayList<>();
      ServerWebSocket reconnected = mockSocket(reconnectedFrames);
      webCli.handle(reconnected);
      Handler<String> onReconnectedText = capturedTextHandler(reconnected);

      PromptCommand.answered = new CountDownLatch(1);
      onReconnectedText.handle("prompt-me\n");
      awaitUntil("the question on the reconnected socket",
            () -> String.join("", reconnectedFrames).contains("Please answer"), reconnectedFrames);
      onReconnectedText.handle("y\n");

      assertTrue(PromptCommand.answered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the session must still run commands after the reconnect");
      awaitUntil("the second command's outcome on the reconnected socket",
            () -> String.join("", reconnectedFrames).contains("confirmed"), reconnectedFrames);
      // The dropped socket keeps only the first run's output: the second run must have
      // gone to the reconnected socket.
      String droppedOutput = String.join("", frames);
      int confirmed = droppedOutput.indexOf("confirmed");
      assertTrue(confirmed >= 0 && confirmed == droppedOutput.lastIndexOf("confirmed"),
            "the dropped socket must not receive output after the reconnect; frames so far: " + frames);
      assertTrue(String.join("", reconnectedFrames).contains("confirmed"),
            "the reconnected socket must receive the second run's output");
   }

   private boolean sentToBrowser(String text) {
      // WebsocketOutputStream batches writes, so the text may span several frames.
      return String.join("", frames).contains(text);
   }

   @Test
   public void browserUserAnswersTheRequiredQuestionOverTheWebsocket() throws Exception {
      WebCLI webCli = webCliWithPromptCommand();
      webCli.handle(socket);
      Handler<String> onText = capturedTextHandler(socket);
      AskCommand.finished = new CountDownLatch(1);

      onText.handle("ask-me\n");

      awaitUntil("the question on the browser", () -> sentToBrowser("Please answer"));
      onText.handle("42\n");

      assertTrue(AskCommand.finished.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the command must finish after the browser answered; frames so far: " + frames);
      awaitUntil("the command's outcome on the browser", () -> sentToBrowser("ask-me got the answer 42"));
   }

   @Test
   public void eofFromTheBrowserFailsTheRequiredQuestion() throws Exception {
      WebCLI webCli = webCliWithPromptCommand();
      webCli.handle(socket);
      Handler<String> onText = capturedTextHandler(socket);
      AskCommand.finished = new CountDownLatch(1);

      onText.handle("ask-me\n");

      awaitUntil("the question on the browser", () -> sentToBrowser("Please answer"));
      // Ctrl+D: the input ends while the question is pending. A question that must be
      // answered must fail the command instead of proceeding on a guessed answer.
      onText.handle("\u0004");

      assertTrue(AskCommand.finished.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the command must end when the input ends; frames so far: " + frames);
      awaitUntil("the failure on the browser", () -> sentToBrowser("the input ended"));
      assertFalse(String.join("", frames).contains("got the answer"),
            "the command must not proceed when the input ends");
      // The session survives the failed command and still runs commands.
      PromptCommand.answered = new CountDownLatch(1);
      onText.handle("prompt-me\n");
      awaitUntil("the confirmation question on the browser", () -> sentToBrowser("[y/N]"));
      onText.handle("y\n");
      assertTrue(PromptCommand.answered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            "the session must still run commands after the failed one; frames so far: " + frames);
   }

   private ServerWebSocket mockSocket(List<String> frames) {
      ServerWebSocket webSocket = mock(ServerWebSocket.class);
      when(webSocket.query()).thenReturn("prompt-test");
      doAnswer(invocation -> {
         frames.add(invocation.getArgument(0));
         return Future.succeededFuture();
      }).when(webSocket).writeTextMessage(anyString());
      return webSocket;
   }

   private void awaitUntil(String what, BooleanSupplier condition) throws InterruptedException {
      awaitUntil(what, condition, frames);
   }

   private void awaitUntil(String what, BooleanSupplier condition, List<String> framesSoFar)
         throws InterruptedException {
      CountDownLatch satisfied = new CountDownLatch(1);
      long timerId = vertx.setPeriodic(20, id -> {
         if (condition.getAsBoolean()) {
            satisfied.countDown();
         }
      });
      try {
         if (!satisfied.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw new AssertionError("Timed out after " + TIMEOUT_MS + "ms waiting for " + what
                  + "; frames so far: " + framesSoFar);
         }
      } finally {
         vertx.cancelTimer(timerId);
      }
   }

   @SuppressWarnings({ "unchecked", "rawtypes" })
   private Handler<String> capturedTextHandler(ServerWebSocket webSocket) {
      ArgumentCaptor<Handler<String>> captor = ArgumentCaptor.forClass((Class) Handler.class);
      verify(webSocket).textMessageHandler(captor.capture());
      return captor.getValue();
   }

   @SuppressWarnings({ "unchecked", "rawtypes" })
   private Handler<Void> capturedCloseHandler() {
      ArgumentCaptor<Handler<Void>> captor = ArgumentCaptor.forClass((Class) Handler.class);
      verify(socket).closeHandler(captor.capture());
      return captor.getValue();
   }

   private WebCLI webCliWithPromptCommand() {
      return new WebCLI(vertx) {
         @Override
         protected <CI extends HyperfoilCommandInvocation> AeshConsoleRunner configureRunner(
               HyperfoilCliContext context, Settings<CI> settings, String cliPrompt) {
            runner = super.configureRunner(context, settings, cliPrompt);
            sessionContext = (WebCliContext) context;
            return runner;
         }

         @Override
         protected List<Class<? extends Command>> getCommands() {
            List<Class<? extends Command>> commands = super.getCommands();
            commands.add(PromptCommand.class);
            commands.add(AskCommand.class);
            return commands;
         }
      };
   }

   /**
    * Asks a confirmation question like Export, Report, Inspect and Kill do, and prints the
    * outcome so the tests can see it on the websocket.
    */
   @CommandDefinition(name = "prompt-me", description = "Prints a question and reads the answer.")
   public static class PromptCommand extends ServerCommand {
      static volatile boolean yes;
      static volatile CountDownLatch answered;

      @Override
      public CommandResult execute(HyperfoilCommandInvocation invocation) throws InterruptedException {
         try {
            yes = confirm(invocation, "Please answer [y/N]: ");
            invocation.println("prompt-me " + (yes ? "confirmed" : "declined"));
            return CommandResult.SUCCESS;
         } finally {
            // Count down also when an interrupt ends the command: the tests only
            // wait for the command to end.
            answered.countDown();
         }
      }
   }

   /**
    * Asks a question that must be answered like the upload and template questions do.
    * The browser user answers over the websocket; when the input ends the command
    * fails instead of proceeding on a guessed answer.
    */
   @CommandDefinition(name = "ask-me", description = "Asks a question that must be answered.")
   public static class AskCommand extends ServerCommand {
      static volatile CountDownLatch finished;

      @Override
      public CommandResult execute(HyperfoilCommandInvocation invocation) throws CommandException, InterruptedException {
         try {
            String answer = invocation.ask("Please answer: ");
            invocation.println("ask-me got the answer " + answer);
            return CommandResult.SUCCESS;
         } finally {
            // Count down also when a failure ends the command: the tests only
            // wait for the command to end.
            finished.countDown();
         }
      }
   }
}
