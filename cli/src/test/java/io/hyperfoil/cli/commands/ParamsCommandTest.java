package io.hyperfoil.cli.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.aesh.command.CommandException;
import org.aesh.command.CommandResult;
import org.aesh.command.invocation.CommandInvocation;
import org.junit.jupiter.api.Test;

import io.hyperfoil.cli.context.HyperfoilCliContext;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;

public class ParamsCommandTest {

   @Test
   public void readParamsFailsWhenNobodyCanAnswer() throws Exception {
      // Headless run (CI, containers, piped input) of a template with unset
      // mandatory parameters: the command must fail instead of proceeding without them.
      TestParamsCommand command = new TestParamsCommand();
      HyperfoilCommandInvocation invocation = invocation(false, new ArrayList<>());

      CommandException e = assertThrows(CommandException.class,
            () -> command.readParams(invocation, List.of("foo", "bar"), new HashMap<>()));

      assertTrue(e.getMessage().contains("foo") && e.getMessage().contains("bar"),
            "the failure must name the parameters: " + e.getMessage());
      assertTrue(e.getMessage().contains("param"), "the failure must point at the param option: " + e.getMessage());
   }

   @Test
   public void readParamsWithoutMissingParamsDoesNotFailWhenNobodyCanAnswer() throws Exception {
      // A template whose parameters are all set or have defaults must run headless.
      TestParamsCommand command = new TestParamsCommand();
      List<String> printed = new ArrayList<>();
      TestInvocation invocation = invocation(false, printed);

      Map<String, String> params = new HashMap<>();
      assertTrue(command.readParams(invocation, List.of(), params));
      assertTrue(params.isEmpty());
      verify(invocation.aesh, never()).inputLine();
      assertTrue(printed.isEmpty(), "nothing must be printed when there is nothing to ask: " + printed);
   }

   @Test
   public void readParamsReadsTheAnswersWhenTheUserCanAnswer() throws Exception {
      TestParamsCommand command = new TestParamsCommand();
      List<String> printed = new ArrayList<>();
      HyperfoilCommandInvocation invocation = invocation(true, printed, "value-foo", "value-bar");

      Map<String, String> params = new HashMap<>();
      assertTrue(command.readParams(invocation, List.of("foo", "bar"), params));

      assertEquals("value-foo", params.get("foo"));
      assertEquals("value-bar", params.get("bar"));
      assertTrue(printed.stream().anyMatch(s -> s.contains("foo: ")),
            "each parameter must be asked: " + printed);
      assertTrue(printed.stream().anyMatch(s -> s.contains("bar: ")),
            "each parameter must be asked: " + printed);
   }

   @Test
   public void readParamsFailsWhenTheInputEnds() throws Exception {
      // The stream feeding the prompt can end while a parameter is pending, e.g. when the
      // browser websocket closes: the command must fail instead of storing a null value.
      TestParamsCommand command = new TestParamsCommand();
      HyperfoilCommandInvocation invocation = invocation(true, new ArrayList<>());

      Map<String, String> params = new HashMap<>();
      CommandException e = assertThrows(CommandException.class,
            () -> command.readParams(invocation, List.of("foo"), params));

      assertTrue(e.getMessage().contains("foo"), "the failure must name the parameter: " + e.getMessage());
      assertTrue(e.getMessage().contains("the input ended"), "the failure must say why: " + e.getMessage());
      assertTrue(params.isEmpty(), "no value must be stored when the input ended");
   }

   /**
    * A real invocation around mocked context and aesh invocation, so the tests run the
    * actual question logic. The answers are what aesh's inputLine() would return, one
    * per question asked.
    */
   private TestInvocation invocation(boolean canPromptUser, List<String> printed, String... answers)
         throws InterruptedException {
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.canPromptUser()).thenReturn(canPromptUser);
      CommandInvocation aeshInvocation = mock(CommandInvocation.class);
      if (answers.length > 0) {
         when(aeshInvocation.inputLine()).thenReturn(answers[0], Arrays.copyOfRange(answers, 1, answers.length));
      }
      doAnswer(inv -> {
         printed.add(inv.getArgument(0));
         return null;
      }).when(aeshInvocation).print(anyString(), anyBoolean());
      doAnswer(inv -> {
         printed.add(inv.getArgument(0));
         return null;
      }).when(aeshInvocation).println(anyString(), anyBoolean());
      return new TestInvocation(ctx, aeshInvocation);
   }

   // The constructor is protected: this subclass makes it reachable from the test.
   private static class TestInvocation extends HyperfoilCommandInvocation {
      final CommandInvocation aesh;

      TestInvocation(HyperfoilCliContext context, CommandInvocation commandInvocation) {
         super(context, commandInvocation);
         this.aesh = commandInvocation;
      }
   }

   private static class TestParamsCommand extends ParamsCommand {
      @Override
      public CommandResult execute(HyperfoilCommandInvocation invocation) {
         return CommandResult.SUCCESS;
      }
   }
}
