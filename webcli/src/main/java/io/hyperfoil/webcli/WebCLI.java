package io.hyperfoil.webcli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.aesh.AeshConsoleRunner;
import org.aesh.command.Command;
import org.aesh.command.registry.CommandRegistryException;
import org.aesh.console.ReadlineConsole;
import org.aesh.terminal.tty.Signal;
import org.aesh.terminal.tty.Size;
import org.aesh.terminal.tty.TerminalConnection;
import org.aesh.terminal.tty.impl.ExternalTerminal;
import org.aesh.terminal.tty.impl.LineDisciplineTerminal;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.message.FormattedMessage;
import org.kohsuke.MetaInfServices;

import io.hyperfoil.cli.HyperfoilCli;
import io.hyperfoil.cli.commands.Connect;
import io.hyperfoil.cli.commands.Edit;
import io.hyperfoil.cli.commands.Exit;
import io.hyperfoil.cli.commands.Export;
import io.hyperfoil.cli.commands.Report;
import io.hyperfoil.cli.commands.Run;
import io.hyperfoil.cli.commands.StartLocal;
import io.hyperfoil.cli.commands.Upload;
import io.hyperfoil.client.RestClient;
import io.hyperfoil.impl.Util;
import io.hyperfoil.internal.WebCliProvider;
import io.vertx.core.Vertx;
import io.vertx.core.http.ServerWebSocket;

public class WebCLI extends HyperfoilCli implements WebCliProvider.WebCli {
   private static final Logger log = LogManager.getLogger(WebCLI.class);
   private static final String EDITS_BEGIN = "__HYPERFOIL_EDITS_BEGIN__\n";
   private static final String EDITS_END = "__HYPERFOIL_EDITS_END__\n";
   private static final String INTERRUPT_SIGNAL = "__HYPERFOIL_INTERRUPT_SIGNAL__";
   private static final String AUTH_TOKEN = "__HYPERFOIL_AUTH_TOKEN__";
   private static final String UPLOAD_URL = "__HYPERFOIL_UPLOAD_URL__";
   private static final String SET_BENCHMARK = "__HYPERFOIL_SET_BENCHMARK__";
   private static final String SET_TERM_SIZE = "__HYPERFOIL_SET_TERM_SIZE__";
   private static final String SEND_NOTIFICATIONS = "__HYPERFOIL_SEND_NOTIFICATIONS__";
   private static final String FILE_TRANSFER = "__HYPERFOIL_FILE_TRANSFER__";
   private static final long SESSION_TIMEOUT = 60000;

   static final ScheduledExecutorService SCHEDULED_EXECUTOR = Executors.newScheduledThreadPool(1,
         Util.daemonThreadFactory("webcli-timer"));

   private final Vertx vertx;
   private final ConcurrentMap<String, WebCliContext> contextMap = new ConcurrentHashMap<>();
   private final ConcurrentMap<String, ClosedContext> closedRunners = new ConcurrentHashMap<>();
   private String hostname = "localhost";
   private int port = 8090;
   private boolean ssl = false;

   @MetaInfServices(WebCliProvider.class)
   public static class Provider implements WebCliProvider {
      @Override
      public WebCli create(Vertx vertx) {
         return new WebCLI(vertx);
      }
   }

   public WebCLI(Vertx vertx) {
      this.vertx = vertx;
   }

   @Override
   public void handle(ServerWebSocket webSocket) {
      String sessionId = webSocket.query();
      if (sessionId == null || sessionId.isEmpty()) {
         throw new IllegalStateException();
      }
      ClosedContext closed = closedRunners.remove(sessionId);
      if (closed != null) {
         closed.future.cancel(false);
      }
      WebCliContext context = contextMap.compute(sessionId, (sid, existing) -> {
         if (existing == null) {
            return createNewContext(webSocket);
         } else {
            existing.reattach(webSocket);
            return existing;
         }
      });
      webSocket.closeHandler(nil -> {
         if (context.runCompletionFuture != null) {
            context.runCompletionFuture.cancel(false);
         }
         ScheduledFuture<?> future = SCHEDULED_EXECUTOR.schedule(() -> {
            ClosedContext closedContext = closedRunners.get(context.sessionId);
            if (closedContext != null && closedContext.closed <= System.currentTimeMillis() - SESSION_TIMEOUT) {
               stopSession(context);
            }
         }, SESSION_TIMEOUT, TimeUnit.MILLISECONDS);
         closedRunners.put(context.sessionId, new ClosedContext(System.currentTimeMillis(), context, future));
      });

      webSocket.textMessageHandler(msg -> {
         synchronized (context) {
            if (context.editBenchmark != null) {
               int editsEnd = msg.indexOf(EDITS_END);
               if (editsEnd >= 0) {
                  context.editBenchmark.append(msg, 0, editsEnd);
                  context.latch.countDown();
               } else {
                  context.editBenchmark.append(msg);
               }
               return;
            } else if (msg.equals(INTERRUPT_SIGNAL)) {
               if (context.latch != null) {
                  context.latch.countDown();
               } else {
                  TerminalConnection connection = getConnection(context.runner);
                  if (connection != null) {
                     connection.getTerminal().raise(Signal.INT);
                  }
               }
               return;
            } else if (msg.startsWith(EDITS_BEGIN)) {
               context.editBenchmark = new StringBuilder();
               context.editBenchmark.append(msg.substring(EDITS_BEGIN.length()));
               return;
            } else if (msg.startsWith(AUTH_TOKEN)) {
               context.client().setToken(msg.substring(AUTH_TOKEN.length()));
               return;
            } else if (msg.startsWith(SET_BENCHMARK)) {
               context.setServerBenchmark(context.client().benchmark(msg.substring(SET_BENCHMARK.length())));
               return;
            } else if (msg.startsWith(SET_TERM_SIZE)) {
               setTermSize(context, msg.substring(SET_TERM_SIZE.length()));
               return;
            } else if (msg.startsWith(SEND_NOTIFICATIONS)) {
               context.startNotifications();
               return;
            } else if (msg.startsWith(FILE_TRANSFER)) {
               try {
                  synchronized (context) {
                     context.binaryLength = Integer.parseInt(msg.substring(FILE_TRANSFER.length()));
                     // we don't initalize binaryContent here to prevent risk of receiving 'empty' file on interrupt.
                  }
               } catch (NumberFormatException e) {
                  context.outputStream.writeSingleText("Failed to parse file transfer length: closing.");
                  webSocket.close();
               }
               return;
            } else if (msg.startsWith(UPLOAD_URL)) {
               context.uploadUrl = msg.substring(UPLOAD_URL.length());
               context.latch.countDown();
               return;
            }
         }
         try {
            context.inputStream.write(msg);
            context.inputStream.flush();
         } catch (IOException e) {
            log.error(new FormattedMessage("Failed to write '{}' to Aesh input", msg), e);
            webSocket.close();
         }
      });
      webSocket.binaryMessageHandler(buffer -> {
         try {
            byte[] bytes = buffer.getBytes();
            synchronized (context) {
               if (context.binaryContent == null) {
                  context.binaryContent = new ByteArrayOutputStream();
               }
               context.binaryContent.write(bytes);
               context.binaryLength -= bytes.length;
            }
            if (context.binaryLength == 0) {
               synchronized (context) {
                  context.latch.countDown();
               }
            } else if (context.binaryLength < 0) {
               log.error("Expected binary input underflow");
               context.outputStream.writeSingleText("ERROR: Expected binary input underflow.");
               webSocket.close();
            }
         } catch (IOException e) {
            log.error("Failed to append bytes", e);
         }
      });
   }

   private void setTermSize(WebCliContext context, String value) {
      String[] dimensions = value.split("x");
      if (dimensions.length == 2) {
         try {
            int width = Integer.parseInt(dimensions[0]);
            int height = Integer.parseInt(dimensions[1]);
            TerminalConnection connection = getConnection(context.runner);
            if (connection != null) {
               ExternalTerminal terminal = (ExternalTerminal) connection.getTerminal();
               Field f = LineDisciplineTerminal.class.getDeclaredField("size");
               f.setAccessible(true);
               f.set(terminal, new Size(width, height));
            }
         } catch (NumberFormatException | NoSuchFieldException | IllegalAccessException e) {
            // ignore
         }
      }
   }

   private WebCliContext createNewContext(ServerWebSocket webSocket) {
      PipedOutputStream pos = new PipedOutputStream();
      PipedInputStream pis = null;
      InteractiveConnection connection = null;
      WebCliContext ctx = null;
      try {
         pis = new PipedInputStream(pos);
         WebsocketOutputStream stream = new WebsocketOutputStream(webSocket);
         PrintStream output = new PrintStream(stream, false, StandardCharsets.UTF_8);
         connection = new InteractiveConnection(pis, output);
         // The websocket frames are UTF-8, so the session reads and writes that charset
         // explicitly, whatever -Dfile.encoding the controller JVM was started with.
         OutputStreamWriter inputStream = new OutputStreamWriter(pos, StandardCharsets.UTF_8);
         ctx = new WebCliContext(vertx, inputStream, stream, webSocket);
         ctx.setClient(new RestClient(vertx, hostname, port, ssl, true, null));
         ctx.setOnline(true);
         var settingsBuilder = settingsBuilder(ctx, new WebCliCommandInvocation.Provider(ctx));
         // The connection owns the console's streams; the settings still name the same
         // streams so a reader of stdIn()/stdOut() does not get the controller's own.
         settingsBuilder.inputStream(pis)
               .persistHistory(false)
               .historySize(Integer.MAX_VALUE)
               .outputStreamError(output)
               .outputStream(output)
               .connection(connection);
         ctx.runner = configureRunner(ctx, settingsBuilder.build(), null);
      } catch (IOException e) {
         log.error("Failed to create terminal connection", e);
         closeFailedSession(e, connection, ctx, pis, pos, webSocket);
         throw new IllegalStateException(e);
      } catch (CommandRegistryException e) {
         closeFailedSession(e, connection, ctx, pis, pos, webSocket);
         throw new IllegalStateException(e);
      } catch (RuntimeException e) {
         closeFailedSession(e, connection, ctx, pis, pos, webSocket);
         throw e;
      }

      webSocket.writeTextMessage("__HYPERFOIL_SESSION_START__\n");
      webSocket.writeTextMessage("Welcome to Hyperfoil! Type 'help' for commands overview.\n");

      Thread cliThread = new Thread(ctx.runner::start, "webcli-" + webSocket.remoteAddress());
      cliThread.setDaemon(true);
      cliThread.start();

      return ctx;
   }

   /**
    * The browser has been gone for the whole session timeout: no reconnect will come,
    * so stop the session. The session's command can be parked waiting for the browser
    * (a prompt, a pager, a file upload). Stopping the runner alone never delivers
    * anything to a parked command, so interrupt it first, like the browser's own
    * interrupt does; without that the command would wait until the JVM exits.
    */
   void stopSession(WebCliContext context) {
      try {
         try {
            synchronized (context) {
               if (context.latch != null) {
                  context.latch.countDown();
               } else {
                  TerminalConnection connection = getConnection(context.runner);
                  if (connection != null) {
                     connection.getTerminal().raise(Signal.INT);
                  }
               }
            }
         } finally {
            // The runner must be stopped even when the interrupt fails.
            context.runner.stop();
         }
      } catch (RuntimeException e) {
         log.error("Failed to stop expired session {}", context.sessionId, e);
         throw e;
      } finally {
         // Whatever escapes here is swallowed by the scheduled task: forget the
         // session even when the interrupt or the stop fails.
         contextMap.remove(context.sessionId);
         closedRunners.remove(context.sessionId);
      }
   }

   private TerminalConnection getConnection(AeshConsoleRunner runner) {
      try {
         Field consoleField = AeshConsoleRunner.class.getDeclaredField("console");
         consoleField.setAccessible(true);
         ReadlineConsole console = (ReadlineConsole) consoleField.get(runner);
         if (console == null) {
            return null;
         }
         Field connectionField = ReadlineConsole.class.getDeclaredField("connection");
         connectionField.setAccessible(true);
         return (TerminalConnection) connectionField.get(console);
      } catch (NoSuchFieldException | IllegalAccessException e) {
         return null;
      }
   }

   @Override
   protected List<Class<? extends Command>> getCommands() {
      ArrayList<Class<? extends Command>> commands = new ArrayList<>(super.getCommands());
      commands.remove(Connect.class);
      commands.remove(Edit.class);
      commands.remove(Exit.class);
      commands.remove(Export.class);
      commands.remove(Report.class);
      commands.remove(Run.class);
      commands.remove(StartLocal.class);
      commands.remove(Upload.class);
      commands.add(Plot.class);
      commands.add(WebEdit.class);
      commands.add(WebExport.class);
      commands.add(WebReport.class);
      commands.add(WebRun.class);
      commands.add(WebUpload.class);
      return commands;
   }

   public void setConnectionOptions(String hostname, int port, boolean ssl) {
      this.hostname = hostname;
      this.port = port;
      this.ssl = ssl;
   }

   private static class ClosedContext {
      final long closed;
      final WebCliContext context;
      final ScheduledFuture<?> future;

      private ClosedContext(long closed, WebCliContext context, ScheduledFuture<?> future) {
         this.closed = closed;
         this.context = context;
         this.future = future;
      }
   }

   /**
    * The session could not start: close what createNewContext created so far. The
    * browser must not be left waiting on a session that will never run, and the
    * terminal connection, the client and the pipes must not outlive it. Every step
    * runs even if an earlier one fails; a failing step is added to setupFailure
    * instead of hiding the setup failure.
    */
   private static void closeFailedSession(Throwable setupFailure, InteractiveConnection connection, WebCliContext ctx,
         PipedInputStream pis, PipedOutputStream pos, ServerWebSocket webSocket) {
      closeQuietly(connection, setupFailure);
      closeQuietly(ctx == null ? null : ctx.client(), setupFailure);
      closeQuietly(pis, setupFailure);
      closeQuietly(pos, setupFailure);
      // ServerWebSocket.close() returns a future, so it is not an AutoCloseable.
      try {
         webSocket.close();
      } catch (Exception e) {
         setupFailure.addSuppressed(e);
      }
   }

   private static void closeQuietly(AutoCloseable resource, Throwable setupFailure) {
      if (resource == null) {
         return;
      }
      try {
         resource.close();
      } catch (Exception e) {
         setupFailure.addSuppressed(e);
      }
   }

   /**
    * aesh decides whether a connection is interactive from the controller JVM's stdin and
    * refuses to read prompts on a connection that is not. This connection reads the pipe
    * the websocket feeds, and the browser user can always answer: it stays interactive
    * whatever terminal the controller JVM has.
    */
   private static class InteractiveConnection extends TerminalConnection {
      InteractiveConnection(InputStream input, PrintStream output) throws IOException {
         super(StandardCharsets.UTF_8, input, output, null);
      }

      @Override
      public boolean isInteractive() {
         return true;
      }
   }

}
