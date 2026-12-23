package io.hyperfoil.cli.commands;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.aesh.command.CommandResult;
import org.aesh.command.shell.Shell;
import org.junit.jupiter.api.Test;

import io.hyperfoil.cli.context.HyperfoilCliContext;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;

public class ServerCommandTest {

   @Test
   public void readYesAssumesYesWhenNobodyCanPrompt() throws InterruptedException {
      // Without a promptable user the question must not block on reading an answer.
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.canPromptUser()).thenReturn(false);
      Shell shell = mock(Shell.class);

      assertTrue(new TestCommand().readYes(invocation(ctx, shell)));

      verify(shell, never()).readLine();
   }

   @Test
   public void readYesReadsTheAnswerWhenUserCanPrompt() throws InterruptedException {
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.canPromptUser()).thenReturn(true);
      Shell shell = mock(Shell.class);
      TestCommand command = new TestCommand();

      when(shell.readLine()).thenReturn("y");
      assertTrue(command.readYes(invocation(ctx, shell)));

      when(shell.readLine()).thenReturn("no");
      assertFalse(command.readYes(invocation(ctx, shell)));
   }

   @Test
   public void readYesTreatsClosedInputAsNo() throws InterruptedException {
      // readLine() returns null when the input is closed: treating that as "no" must not
      // crash the command.
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.canPromptUser()).thenReturn(true);
      Shell shell = mock(Shell.class);
      when(shell.readLine()).thenReturn(null);

      assertFalse(new TestCommand().readYes(invocation(ctx, shell)));
   }

   private HyperfoilCommandInvocation invocation(HyperfoilCliContext ctx, Shell shell) {
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);
      when(invocation.context()).thenReturn(ctx);
      when(invocation.getShell()).thenReturn(shell);
      return invocation;
   }

   private static class TestCommand extends ServerCommand {
      @Override
      public CommandResult execute(HyperfoilCommandInvocation invocation) {
         return CommandResult.SUCCESS;
      }
   }
}
