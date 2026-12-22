package io.hyperfoil.cli.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.aesh.command.CommandException;
import org.aesh.command.invocation.CommandInvocation;
import org.aesh.readline.prompt.Prompt;
import org.junit.jupiter.api.Test;

/**
 * ask() is the prompt for questions that must be answered to proceed: unlike confirm()
 * it must not guess an answer. These tests run against the real invocation with mocked
 * context and aesh invocation.
 */
public class HyperfoilCommandInvocationTest {

   @Test
   public void askFailsWhenNobodyCanAnswer() throws Exception {
      TestInvocation invocation = invocation(false, "y");

      CommandException e = assertThrows(CommandException.class, () -> invocation.ask("Upload file foo? [y/N] "));

      assertTrue(e.getMessage().contains("nobody can answer"), "the failure must say why: " + e.getMessage());
      assertTrue(e.getMessage().contains("Upload file foo? [y/N]"),
            "the failure must name the question: " + e.getMessage());
      verify(invocation.aesh, never()).inputLine();
   }

   @Test
   public void askReturnsTheAnswerWhenTheUserCanAnswer() throws Exception {
      TestInvocation invocation = invocation(true, "y");

      assertEquals("y", invocation.ask("Upload file foo? [y/N] "));

      verify(invocation.aesh).inputLine();
   }

   @Test
   public void askFailsWhenTheInputEnds() throws Exception {
      // The stream feeding the prompt can end while the question is pending, e.g. when the
      // browser websocket closes: the command must fail instead of crashing on the null.
      TestInvocation invocation = invocation(true, null);

      CommandException e = assertThrows(CommandException.class, () -> invocation.ask("Upload file foo? [y/N] "));

      assertTrue(e.getMessage().contains("the input ended"), "the failure must say why: " + e.getMessage());
   }

   @Test
   public void maskedAskFailsWhenNobodyCanAnswer() throws Exception {
      TestInvocation invocation = invocation(false, "secret");

      CommandException e = assertThrows(CommandException.class, () -> invocation.ask("password: ", '*'));

      assertTrue(e.getMessage().contains("password"), "the failure must name the question: " + e.getMessage());
      verify(invocation.aesh, never()).inputLine(any(Prompt.class));
   }

   @Test
   public void maskedAskReturnsTheAnswerWhenTheUserCanAnswer() throws Exception {
      TestInvocation invocation = invocation(true, "secret");

      assertEquals("secret", invocation.ask("password: ", '*'));

      verify(invocation.aesh).inputLine(any(Prompt.class));
   }

   @Test
   public void maskedAskFailsWhenTheInputEnds() throws Exception {
      // The stream feeding the prompt can end while the password is pending: the command
      // must fail instead of proceeding without the password.
      TestInvocation invocation = invocation(true, null);

      CommandException e = assertThrows(CommandException.class, () -> invocation.ask("password: ", '*'));

      assertTrue(e.getMessage().contains("the input ended"), "the failure must say why: " + e.getMessage());
      assertTrue(e.getMessage().contains("password"), "the failure must name the question: " + e.getMessage());
   }

   private TestInvocation invocation(boolean canPromptUser, String answer) throws Exception {
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.canPromptUser()).thenReturn(canPromptUser);
      CommandInvocation aeshInvocation = mock(CommandInvocation.class);
      if (answer != null) {
         when(aeshInvocation.inputLine()).thenReturn(answer);
         when(aeshInvocation.inputLine(any(Prompt.class))).thenReturn(answer);
      }
      return new TestInvocation(ctx, aeshInvocation);
   }

   // The constructor is protected: a same-package subclass makes it reachable from the test.
   private static class TestInvocation extends HyperfoilCommandInvocation {
      final CommandInvocation aesh;

      TestInvocation(HyperfoilCliContext context, CommandInvocation commandInvocation) {
         super(context, commandInvocation);
         this.aesh = commandInvocation;
      }
   }
}
