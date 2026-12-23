package io.hyperfoil.cli.commands;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;

import org.aesh.command.CommandException;
import org.aesh.command.CommandResult;
import org.aesh.command.shell.Shell;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.MockedStatic;

import io.hyperfoil.cli.context.HyperfoilCliContext;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.hyperfoil.client.RestClient;
import io.hyperfoil.controller.Client;

public class OutputCommandUtilTest {

   @Test
   public void rootPathDoesNotCrashAndFallsBackToHtml() throws Exception {
      // Path.of("/").getFileName() is null: there is no file name to parse an extension from.
      // Not throwing here (e.g. a NullPointerException) is itself the assertion.
      Client.RunRef runRef = mock(Client.RunRef.class);
      when(runRef.id()).thenReturn("testrun");
      when(runRef.report(any())).thenReturn(new byte[] { 1 });
      HyperfoilCommandInvocation invocation = mockInvocation(mockConnectedContext(runRef));

      // Fakes java.nio.file.Files, no real disk access.
      try (MockedStatic<Files> files = mockStatic(Files.class)) {
         files.when(() -> Files.isDirectory(any(Path.class))).thenReturn(true);

         CommandResult result = OutputCommandUtil.executeOutputCommand(invocation, "/", true);

         assertEquals(CommandResult.SUCCESS, result);
         files.verify(() -> Files.write(eq(Path.of("/testrun.html")), any(byte[].class)));
         // the html report was fetched, not the exported statistics
         verify(runRef, never()).statsAll(anyString());
      }
   }

   @Test
   public void blankOutputFails() throws Exception {
      // a blank destination is a caller bug: fail before running any command
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);

      assertThrows(CommandException.class, () -> OutputCommandUtil.executeOutputCommand(invocation, null, true));
      assertThrows(CommandException.class, () -> OutputCommandUtil.executeOutputCommand(invocation, "  ", true));
   }

   @Test
   public void outputWithPromptableUserAsksAndHonoursNo(@TempDir Path dir) throws Exception {
      // A session that can prompt its user (e.g. the web console, whatever terminal the
      // controller JVM has): the overwrite question for the --output file must be asked
      // and honoured there, not auto-answered.
      Path existing = dir.resolve("result.json");
      Files.write(existing, new byte[] { 9 });

      Client.RunRef runRef = mock(Client.RunRef.class);
      when(runRef.id()).thenReturn("testrun");
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(true);
      Shell shell = mock(Shell.class);
      when(shell.readLine()).thenReturn("n");
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell);

      CommandResult result = OutputCommandUtil.executeOutputCommand(invocation, existing.toString(), false);

      assertEquals(CommandResult.SUCCESS, result);
      assertArrayEquals(new byte[] { 9 }, Files.readAllBytes(existing), "Answering 'n' must keep the existing file");
      verify(shell).readLine();
      // Declining must happen before the statistics are fetched from the controller.
      verify(runRef, never()).statsAll(anyString());
   }

   @Test
   public void outputWithPromptableUserAsksAndHonoursYes(@TempDir Path dir) throws Exception {
      // Answering 'y' must confirm the overwrite; the statistics are fetched from the
      // controller only after the confirmation.
      Path existing = dir.resolve("result.json");
      Files.write(existing, new byte[] { 9 });

      Client.RunRef runRef = mock(Client.RunRef.class);
      when(runRef.id()).thenReturn("testrun");
      when(runRef.statsAll(anyString())).thenReturn(new byte[] { 1, 2, 3 });
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(true);
      Shell shell = mock(Shell.class);
      when(shell.readLine()).thenReturn("y");
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell);

      CommandResult result = OutputCommandUtil.executeOutputCommand(invocation, existing.toString(), false);

      assertEquals(CommandResult.SUCCESS, result);
      assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(existing), "Answering 'y' must overwrite the file");
      InOrder inOrder = inOrder(shell, runRef);
      inOrder.verify(shell).readLine();
      inOrder.verify(runRef).statsAll(anyString());
   }

   @Test
   public void closedInputKeepsTheExistingFile(@TempDir Path dir) throws Exception {
      // readLine() returns null when the input delivers EOF (Ctrl+D): a browser
      // user can send it at the prompt. That must be declined, not crash the command.
      Path existing = dir.resolve("result.json");
      Files.write(existing, new byte[] { 9 });

      Client.RunRef runRef = mock(Client.RunRef.class);
      when(runRef.id()).thenReturn("testrun");
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(true);
      Shell shell = mock(Shell.class);
      when(shell.readLine()).thenReturn(null);
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell);

      CommandResult result = OutputCommandUtil.executeOutputCommand(invocation, existing.toString(), false);

      assertEquals(CommandResult.SUCCESS, result);
      assertArrayEquals(new byte[] { 9 }, Files.readAllBytes(existing), "A closed input must keep the existing file");
      verify(shell).readLine();
      // Declining must happen before the statistics are fetched from the controller.
      verify(runRef, never()).statsAll(anyString());
   }

   @Test
   public void headlessSessionOverwritesWithoutAsking(@TempDir Path dir) throws Exception {
      // Nobody can answer in a session without a user (CI, piped input): the overwrite
      // must be assumed instead of blocking on the question.
      Path existing = dir.resolve("result.json");
      Files.write(existing, new byte[] { 9 });

      Client.RunRef runRef = mock(Client.RunRef.class);
      when(runRef.id()).thenReturn("testrun");
      when(runRef.statsAll(anyString())).thenReturn(new byte[] { 1, 2, 3 });
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(false);
      Shell shell = mock(Shell.class);
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell);

      CommandResult result = OutputCommandUtil.executeOutputCommand(invocation, existing.toString(), false);

      assertEquals(CommandResult.SUCCESS, result);
      verify(shell, never()).readLine();
      assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(existing),
            "Without a promptable user the overwrite must be assumed");
   }

   @Test
   public void assumeYesSkipsThePromptWhenUserCanAnswer(@TempDir Path dir) throws Exception {
      // -y with a user who could answer: effectiveAssumeYes must pass the flag through
      // and the question must never be asked.
      Path existing = dir.resolve("result.json");
      Files.write(existing, new byte[] { 9 });

      Client.RunRef runRef = mock(Client.RunRef.class);
      when(runRef.id()).thenReturn("testrun");
      when(runRef.statsAll(anyString())).thenReturn(new byte[] { 1, 2, 3 });
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(true);
      Shell shell = mock(Shell.class);
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell);

      CommandResult result = OutputCommandUtil.executeOutputCommand(invocation, existing.toString(), true);

      assertEquals(CommandResult.SUCCESS, result);
      verify(shell, never()).readLine();
      assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(existing), "-y must overwrite without asking");
   }

   private HyperfoilCommandInvocation mockInvocation(HyperfoilCliContext ctx) {
      return mockInvocation(ctx, mock(Shell.class));
   }

   private HyperfoilCommandInvocation mockInvocation(HyperfoilCliContext ctx, Shell shell) {
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);
      when(invocation.context()).thenReturn(ctx);
      when(invocation.getShell()).thenReturn(shell);
      return invocation;
   }

   private HyperfoilCliContext mockConnectedContext(Client.RunRef runRef) {
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.client()).thenReturn(mock(RestClient.class));
      when(ctx.serverRun()).thenReturn(runRef);
      return ctx;
   }
}
