package io.hyperfoil.cli.commands;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import org.aesh.command.CommandResult;
import org.aesh.command.shell.Shell;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import io.hyperfoil.cli.context.HyperfoilCliContext;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.hyperfoil.client.RestClient;
import io.hyperfoil.controller.Client;

@EnabledOnOs(OS.LINUX)
public class ExportTest {

   @Test
   public void tildeInDestinationIsExpandedToHomeDirectory() throws Exception {
      // "~/testrun.json" expanded to the real home dir.
      Path expected = Paths.get(System.getProperty("user.home"), "testrun.json");

      Export export = newExport("~/testrun.json", true);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, mock(Shell.class));

      // Fakes java.nio.file.Files, no real disk access.
      try (MockedStatic<Files> files = mockStatic(Files.class)) {
         // Skip the directory check and the overwrite prompt.
         files.when(() -> Files.isDirectory(any(Path.class))).thenReturn(false);
         files.when(() -> Files.exists(any(Path.class))).thenReturn(false);

         export.execute(invocation);

         // written.capture() matches any Path and also records the one actually used.
         ArgumentCaptor<Path> written = ArgumentCaptor.forClass(Path.class);
         files.verify(() -> Files.write(written.capture(), any(byte[].class)));
         // Was "~/" really expanded
         assertEquals(expected, written.getValue(),
               "destination starting with ~/ must be expanded to the user's home directory");
      }
   }

   @Test
   public void doesNotPromptWhenTargetFileInsideExistingDirectoryIsMissing(@TempDir Path dir) throws Exception {
      // export -d <dir>, where <dir> exists but the real target file inside it does not.
      Export export = newExport(dir.toString(), false);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      Shell shell = mock(Shell.class);
      // If Export wrongly prompts "overwrite?", it reads a line here. We make it
      // return "n", so the bug shows as "export silently cancelled" instead of a mock with no configured answer.
      when(shell.readLine()).thenReturn("n");
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell);

      export.execute(invocation);

      // Expected: write directly, no overwrite prompt.
      assertTrue(Files.exists(dir.resolve("testrun.json")), "Expected file to be written without prompting");
      // The target file does not exist, so no prompt is expected.
      verify(shell, never()).readLine();
   }

   @Test
   public void overwritesWithoutQuestionWhenNobodyCanAnswer(@TempDir Path dir) throws Exception {
      // Headless run (CI, containers, piped input): nobody can answer the
      // overwrite question, so it is not even printed and the file is overwritten.
      Path existing = dir.resolve("testrun.json");
      Files.write(existing, new byte[] { 9 });

      Export export = newExport(existing.toString(), false);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      // Stated explicitly instead of relying on the mock default: nobody can answer.
      when(ctx.canPromptUser()).thenReturn(false);
      List<String> printed = new ArrayList<>();
      Shell shell = mock(Shell.class);
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell, printed);

      CommandResult result = export.execute(invocation);

      assertEquals(CommandResult.SUCCESS, result);
      verify(shell, never()).readLine();
      assertTrue(printed.stream().noneMatch(s -> s.contains("override?")),
            "the overwrite question must not be printed when nobody can answer");
      assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(existing), "Existing file must be overwritten");
   }

   @Test
   public void answeringNoKeepsTheExistingFile(@TempDir Path dir) throws Exception {
      // A promptable session (mocked shell): the overwrite question must be asked and
      // honoured. The real web console prompts its browser user whatever terminal the
      // controller JVM has.
      Path existing = dir.resolve("testrun.json");
      Files.write(existing, new byte[] { 9 });

      Export export = newExport(existing.toString(), false);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(true);
      List<String> printed = new ArrayList<>();
      Shell shell = mock(Shell.class);
      when(shell.readLine()).thenReturn("n");
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell, printed);

      CommandResult result = export.execute(invocation);

      assertEquals(CommandResult.SUCCESS, result);
      assertTrue(printed.stream().anyMatch(s -> s.contains("already exists, override?")),
            "the overwrite question must be printed when the user can answer");
      assertTrue(printed.stream().anyMatch(s -> s.contains("Export cancelled.")),
            "answering 'n' must report the cancellation");
      assertArrayEquals(new byte[] { 9 }, Files.readAllBytes(existing), "Answering 'n' must keep the existing file");
      verify(shell).readLine();
      // Declining must happen before the statistics are fetched from the controller.
      verify(runRef, never()).statsAll(anyString());
   }

   @Test
   public void assumeYesSkipsThePromptWhenTheUserCanAnswer(@TempDir Path dir) throws Exception {
      // -y with a user who could answer: the question is skipped, the flag decides.
      Path existing = dir.resolve("testrun.json");
      Files.write(existing, new byte[] { 9 });

      Export export = newExport(existing.toString(), true);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(true);
      List<String> printed = new ArrayList<>();
      Shell shell = mock(Shell.class);
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell, printed);

      CommandResult result = export.execute(invocation);

      assertEquals(CommandResult.SUCCESS, result);
      verify(shell, never()).readLine();
      assertTrue(printed.stream().noneMatch(s -> s.contains("override?")),
            "-y must not print the overwrite question");
      assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(existing), "-y must overwrite without asking");
   }

   @Test
   public void answeringYesOverwritesTheFile(@TempDir Path dir) throws Exception {
      Path existing = dir.resolve("testrun.json");
      Files.write(existing, new byte[] { 9 });

      Export export = newExport(existing.toString(), false);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(true);
      List<String> printed = new ArrayList<>();
      Shell shell = mock(Shell.class);
      when(shell.readLine()).thenReturn("y");
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell, printed);

      CommandResult result = export.execute(invocation);

      assertEquals(CommandResult.SUCCESS, result);
      assertTrue(printed.stream().anyMatch(s -> s.contains("already exists, override?")),
            "the overwrite question must be printed when the user can answer");
      assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(existing), "Answering 'y' must overwrite the file");
      verify(shell).readLine();
   }

   @Test
   public void eofOnThePromptCancelsTheExport(@TempDir Path dir) throws Exception {
      // The stream feeding the prompt can end while the question is pending, e.g. when the
      // browser websocket closes: readLine() returns null and the export must be cancelled
      // as "no", not crash with a NullPointerException.
      Path existing = dir.resolve("testrun.json");
      Files.write(existing, new byte[] { 9 });

      Export export = newExport(existing.toString(), false);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(true);
      List<String> printed = new ArrayList<>();
      Shell shell = mock(Shell.class);
      when(shell.readLine()).thenReturn(null);
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell, printed);

      CommandResult result = export.execute(invocation);

      assertEquals(CommandResult.SUCCESS, result);
      assertTrue(printed.stream().anyMatch(s -> s.contains("already exists, override?")),
            "the overwrite question must be printed when the user can answer");
      assertArrayEquals(new byte[] { 9 }, Files.readAllBytes(existing), "EOF must keep the existing file");
      verify(shell).readLine();
      verify(runRef, never()).statsAll(anyString());
   }

   @Test
   public void returnsFailureWhenWriteFails(@TempDir Path dir) throws Exception {
      // Parent directory does not exist, so the write fails with a real IOException.
      Path destination = dir.resolve("missing-subdir").resolve("testrun.json");
      Export export = newExport(destination.toString(), true);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, mock(Shell.class));

      CommandResult result = export.execute(invocation);

      // A failed write must not be reported as success.
      assertEquals(CommandResult.FAILURE, result);
   }

   private Export newExport(String destination, boolean assumeYes) throws Exception {
      Export export = new Export();
      export.destination = destination;
      export.assumeYes = assumeYes;
      export.format = "JSON";
      // runId is a private field on BaseRunIdCommand; leaving it null makes Export fall back to
      // HyperfoilCliContext#serverRun(), which we stub below.
      Field runId = BaseRunIdCommand.class.getDeclaredField("runId");
      runId.setAccessible(true);
      runId.set(export, null);
      return export;
   }

   private HyperfoilCommandInvocation mockInvocation(HyperfoilCliContext ctx, Shell shell) {
      return mockInvocation(ctx, shell, new ArrayList<>());
   }

   private HyperfoilCommandInvocation mockInvocation(HyperfoilCliContext ctx, Shell shell, List<String> printed) {
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);
      when(invocation.context()).thenReturn(ctx);
      when(invocation.getShell()).thenReturn(shell);
      // Both print and println are captured: the question must not slip through either.
      doAnswer(inv -> {
         printed.add(inv.getArgument(0));
         return null;
      }).when(invocation).print(anyString());
      doAnswer(inv -> {
         printed.add(inv.getArgument(0));
         return null;
      }).when(invocation).println(anyString());
      return invocation;
   }

   private HyperfoilCliContext mockConnectedContext(Client.RunRef runRef) {
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.client()).thenReturn(mock(RestClient.class));
      when(ctx.serverRun()).thenReturn(runRef);
      return ctx;
   }

   private Client.RunRef mockRunRef() throws Exception {
      Client.RunRef runRef = mock(Client.RunRef.class);
      when(runRef.id()).thenReturn("testrun");
      when(runRef.statsAll(anyString())).thenReturn(new byte[] { 1, 2, 3 });
      return runRef;
   }
}
