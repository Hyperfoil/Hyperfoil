package io.hyperfoil.cli.commands;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.aesh.command.CommandResult;
import org.aesh.command.shell.Shell;
import org.junit.jupiter.api.Test;

import io.hyperfoil.cli.context.HyperfoilCliContext;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;

public class ServerCommandTest {

   @Test
   public void confirmAssumesYesAndPrintsNothingWhenNobodyCanPrompt() throws InterruptedException {
      // Without a promptable user the question must not be printed and must not block
      // on reading an answer.
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.canPromptUser()).thenReturn(false);
      Shell shell = mock(Shell.class);
      List<String> printed = new ArrayList<>();
      HyperfoilCommandInvocation invocation = invocation(ctx, shell, printed);

      assertTrue(new TestCommand().confirm(invocation, "question [y/N]: "));

      verify(shell, never()).readLine();
      assertTrue(printed.isEmpty(), "the question must not be printed when nobody can answer");
   }

   @Test
   public void confirmPrintsTheQuestionAndReadsTheAnswerWhenUserCanPrompt() throws InterruptedException {
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.canPromptUser()).thenReturn(true);
      Shell shell = mock(Shell.class);
      List<String> printed = new ArrayList<>();
      HyperfoilCommandInvocation invocation = invocation(ctx, shell, printed);
      TestCommand command = new TestCommand();

      when(shell.readLine()).thenReturn("y");
      assertTrue(command.confirm(invocation, "question [y/N]: "));

      when(shell.readLine()).thenReturn("no");
      assertFalse(command.confirm(invocation, "question [y/N]: "));

      assertTrue(printed.stream().anyMatch(s -> s.contains("question [y/N]:")),
            "the question must be printed when the user can answer");
   }

   @Test
   public void confirmTreatsClosedInputAsNo() throws InterruptedException {
      // readLine() returns null when the input is closed: treating that as "no" must not
      // crash the command.
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.canPromptUser()).thenReturn(true);
      Shell shell = mock(Shell.class);
      when(shell.readLine()).thenReturn(null);

      assertFalse(new TestCommand().confirm(invocation(ctx, shell, new ArrayList<>()), "question [y/N]: "));
   }

   private HyperfoilCommandInvocation invocation(HyperfoilCliContext ctx, Shell shell, List<String> printed) {
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);
      when(invocation.context()).thenReturn(ctx);
      when(invocation.getShell()).thenReturn(shell);
      doAnswer(inv -> {
         printed.add(inv.getArgument(0));
         return null;
      }).when(invocation).print(anyString());
      return invocation;
   }

   private static class TestCommand extends ServerCommand {
      @Override
      public CommandResult execute(HyperfoilCommandInvocation invocation) {
         return CommandResult.SUCCESS;
      }
   }
}
