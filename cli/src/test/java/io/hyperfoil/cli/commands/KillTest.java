package io.hyperfoil.cli.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import org.aesh.command.CommandResult;
import org.aesh.command.shell.Shell;
import org.junit.jupiter.api.Test;

import io.hyperfoil.cli.context.HyperfoilCliContext;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.hyperfoil.client.RestClient;
import io.hyperfoil.controller.Client;
import io.hyperfoil.controller.model.Phase;
import io.hyperfoil.controller.model.Run;

public class KillTest {

   @Test
   public void printsNoPromptWhenNobodyCanAnswer() throws Exception {
      // Headless run (CI, containers, piped input): nobody can answer the kill
      // question, so it is not printed at all and the run is killed.
      Kill kill = newKill(false);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(false);
      List<String> printed = new ArrayList<>();
      Shell shell = mock(Shell.class);
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell, printed);

      CommandResult result = kill.execute(invocation);

      assertEquals(CommandResult.SUCCESS, result);
      verify(shell, never()).readLine();
      assertTrue(printed.stream().noneMatch(s -> s.contains("Kill run") || s.contains("[y/N]:")),
            "the kill question must not be printed when nobody can answer");
      verify(runRef).kill();
   }

   @Test
   public void asksTheWholeQuestionInOnePiece() throws Exception {
      // The whole question must reach confirm(): a prefix printed before it would
      // still print in headless runs, where the question itself is suppressed.
      Kill kill = newKill(false);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(true);
      List<String> printed = new ArrayList<>();
      Shell shell = mock(Shell.class);
      when(shell.readLine()).thenReturn("y");
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell, printed);

      CommandResult result = kill.execute(invocation);

      assertEquals(CommandResult.SUCCESS, result);
      assertTrue(printed.stream().anyMatch(s -> s.contains("Kill run") && s.contains("[y/N]:")),
            "the whole kill question must be printed as one piece; printed so far: " + printed);
      verify(runRef).kill();
   }

   @Test
   public void answeringNoCancelsTheKill() throws Exception {
      Kill kill = newKill(false);
      Client.RunRef runRef = mockRunRef();
      HyperfoilCliContext ctx = mockConnectedContext(runRef);
      when(ctx.canPromptUser()).thenReturn(true);
      Shell shell = mock(Shell.class);
      when(shell.readLine()).thenReturn("n");
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, shell, new ArrayList<>());

      CommandResult result = kill.execute(invocation);

      assertEquals(CommandResult.SUCCESS, result);
      verify(runRef, never()).kill();
   }

   private Kill newKill(boolean assumeYes) throws Exception {
      Kill kill = new Kill();
      kill.assumeYes = assumeYes;
      // runId is a private field on BaseRunIdCommand; leaving it null makes Kill fall back to
      // HyperfoilCliContext#serverRun(), which we stub below.
      Field runId = BaseRunIdCommand.class.getDeclaredField("runId");
      runId.setAccessible(true);
      runId.set(kill, null);
      return kill;
   }

   private HyperfoilCommandInvocation mockInvocation(HyperfoilCliContext ctx, Shell shell, List<String> printed) {
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);
      when(invocation.context()).thenReturn(ctx);
      when(invocation.getShell()).thenReturn(shell);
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
      when(runRef.id()).thenReturn("0001");
      when(runRef.get()).thenReturn(run());
      return runRef;
   }

   private static Run run() {
      Phase running = new Phase("running-phase", "RUNNING", null, null, null, null, false, null, null);
      Phase finished = new Phase("finished-phase", "FINISHED", null, null, null, null, false, null, null);
      Phase terminated = new Phase("terminated-phase", "TERMINATED", null, null, null, null, false, null, null);
      return new Run("0001", "benchmark", null, null, false, false, false, null,
            List.of(running, finished, terminated), List.of(), List.of());
   }
}
