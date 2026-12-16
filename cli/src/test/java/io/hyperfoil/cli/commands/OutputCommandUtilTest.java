package io.hyperfoil.cli.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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

   private HyperfoilCommandInvocation mockInvocation(HyperfoilCliContext ctx) {
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);
      when(invocation.context()).thenReturn(ctx);
      when(invocation.getShell()).thenReturn(mock(Shell.class));
      return invocation;
   }

   private HyperfoilCliContext mockConnectedContext(Client.RunRef runRef) {
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.client()).thenReturn(mock(RestClient.class));
      when(ctx.serverRun()).thenReturn(runRef);
      return ctx;
   }
}
