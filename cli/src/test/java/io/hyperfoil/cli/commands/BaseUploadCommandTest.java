package io.hyperfoil.cli.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import org.aesh.command.CommandException;
import org.aesh.command.CommandResult;
import org.junit.jupiter.api.Test;

import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.hyperfoil.core.impl.ProvidedBenchmarkData;

public class BaseUploadCommandTest {
   private static final String MALFORMED_YAML = """
         name: invalid
         reader:
           message: Streaming response received, size: ${response.length()}
         """;

   @Test
   public void yamlSyntaxErrorIsReportedAsBenchmarkParseError() {
      BaseUploadCommand command = new BaseUploadCommand() {
         @Override
         public CommandResult execute(HyperfoilCommandInvocation invocation) {
            return CommandResult.SUCCESS;
         }
      };
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);

      CommandException exception = assertThrows(CommandException.class,
            () -> command.loadBenchmarkSource(invocation, MALFORMED_YAML, new ProvidedBenchmarkData()));

      assertEquals("Failed to parse the benchmark.", exception.getMessage());
   }
}
