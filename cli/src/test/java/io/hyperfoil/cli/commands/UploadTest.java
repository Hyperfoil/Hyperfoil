package io.hyperfoil.cli.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.aesh.command.CommandException;
import org.junit.jupiter.api.Test;

import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.hyperfoil.core.impl.ProvidedBenchmarkData;

public class UploadTest {
   @Test
   public void reportsYamlSyntaxErrorWithLocation() {
      StringBuilder output = new StringBuilder();
      HyperfoilCommandInvocation invocation = new HyperfoilCommandInvocation(null, null) {
         @Override
         public void println(String message, boolean paging) {
            output.append(message).append('\n');
         }
      };
      String yaml = "name: test\nreader:\n  message: Streaming response received, size: 42\n";

      CommandException failure = assertThrows(CommandException.class,
            () -> new Upload().loadBenchmarkSource(invocation, yaml, new ProvidedBenchmarkData()));

      assertEquals("Failed to parse benchmark YAML.", failure.getMessage());
      assertTrue(output.toString().contains("mapping values are not allowed here"));
      assertTrue(output.toString().contains("line 3, column"));
   }
}
