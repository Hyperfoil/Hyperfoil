package io.hyperfoil.cli.commands;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.aesh.command.CommandResult;
import org.aesh.command.shell.Shell;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.hyperfoil.cli.context.HyperfoilCliContext;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.hyperfoil.client.RestClient;
import io.hyperfoil.controller.Client;

public class ReportTest {

   @Test
   public void overwritesWithoutQuestionWhenNobodyCanAnswer(@TempDir Path dir) throws Exception {
      // Headless run (CI, containers, piped input): nobody can answer the
      // overwrite question, so it is not even printed and the report overwrites the file.
      Path existing = dir.resolve("report.html");
      Files.write(existing, new byte[] { 9 });

      Report report = newReport(existing.toString(), false);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      // Stated explicitly instead of relying on the mock default: nobody can answer.
      when(ctx.canPromptUser()).thenReturn(false);
      List<String> printed = new ArrayList<>();
      Shell shell = mock(Shell.class);
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell, printed);

      CommandResult result = report.execute(invocation);

      assertEquals(CommandResult.SUCCESS, result);
      verify(shell, never()).readLine();
      assertTrue(printed.stream().noneMatch(s -> s.contains("overwrite?")),
            "the overwrite question must not be printed when nobody can answer");
      assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(existing), "Existing file must be overwritten");
   }

   @Test
   public void answeringNoKeepsTheExistingFile(@TempDir Path dir) throws Exception {
      // A promptable session (mocked shell): the overwrite question must be asked
      // and honoured.
      Path existing = dir.resolve("report.html");
      Files.write(existing, new byte[] { 9 });

      Report report = newReport(existing.toString(), false);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(true);
      List<String> printed = new ArrayList<>();
      Shell shell = mock(Shell.class);
      when(shell.readLine()).thenReturn("n");
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell, printed);

      CommandResult result = report.execute(invocation);

      assertEquals(CommandResult.SUCCESS, result);
      assertTrue(printed.stream().anyMatch(s -> s.contains("already exists, overwrite?")),
            "the overwrite question must be printed when the user can answer");
      verify(shell).readLine();
      assertArrayEquals(new byte[] { 9 }, Files.readAllBytes(existing), "Answering 'n' must keep the existing file");
      // Declining must happen before the report is fetched from the controller.
      verify(runRef, never()).report(any());
   }

   @Test
   public void assumeYesSkipsThePromptWhenTheUserCanAnswer(@TempDir Path dir) throws Exception {
      // -y with a user who could answer: the question is skipped, the flag decides.
      Path existing = dir.resolve("report.html");
      Files.write(existing, new byte[] { 9 });

      Report report = newReport(existing.toString(), true);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(true);
      List<String> printed = new ArrayList<>();
      Shell shell = mock(Shell.class);
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell, printed);

      CommandResult result = report.execute(invocation);

      assertEquals(CommandResult.SUCCESS, result);
      verify(shell, never()).readLine();
      assertTrue(printed.stream().noneMatch(s -> s.contains("overwrite?")),
            "-y must not print the overwrite question");
      assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(existing), "-y must overwrite without asking");
   }

   private Report newReport(String destination, boolean assumeYes) {
      Report report = new Report();
      report.destination = destination;
      report.assumeYes = assumeYes;
      report.silent = true;
      return report;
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

   private Client.RunRef mockRunRef() {
      Client.RunRef runRef = mock(Client.RunRef.class);
      when(runRef.id()).thenReturn("testrun");
      when(runRef.report(any())).thenReturn(new byte[] { 1, 2, 3 });
      return runRef;
   }
}
