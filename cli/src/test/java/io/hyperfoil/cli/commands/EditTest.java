package io.hyperfoil.cli.commands;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.aesh.command.CommandException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.hyperfoil.cli.context.HyperfoilCommandInvocation;

public class EditTest {

   @Test
   public void retryEditsDeletesTheTempFileWhenNobodyCanAnswer(@TempDir Path dir) throws Exception {
      // Headless edit that does not parse: the retry question cannot be asked, so the
      // command must fail without leaving the temporary file behind.
      Edit edit = new Edit();
      File sourceFile = tempSourceFile(dir);
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);
      when(invocation.ask("Retry edits? [Y/n] "))
            .thenThrow(new CommandException("nobody can answer in this session."));

      assertThrows(CommandException.class, () -> edit.retryEdits(invocation, sourceFile));

      assertFalse(sourceFile.exists(), "the temporary file must be deleted when the command fails");
   }

   @Test
   public void retryEditsReturnsTrueToRetryByDefault(@TempDir Path dir) throws Exception {
      Edit edit = new Edit();
      File sourceFile = tempSourceFile(dir);
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);
      when(invocation.ask("Retry edits? [Y/n] ")).thenReturn("");

      assertTrue(edit.retryEdits(invocation, sourceFile));

      assertTrue(sourceFile.exists(), "the file is edited again, it must be kept");
   }

   @Test
   public void retryEditsReturnsFalseWithoutRetryOnNo(@TempDir Path dir) throws Exception {
      Edit edit = new Edit();
      File sourceFile = tempSourceFile(dir);
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);
      when(invocation.ask("Retry edits? [Y/n] ")).thenReturn("no");

      assertFalse(edit.retryEdits(invocation, sourceFile));
   }

   @Test
   public void retryEditsDeletesTheTempFileWhenInterrupted(@TempDir Path dir) throws Exception {
      Edit edit = new Edit();
      File sourceFile = tempSourceFile(dir);
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);
      when(invocation.ask("Retry edits? [Y/n] ")).thenThrow(new InterruptedException());

      assertFalse(edit.retryEdits(invocation, sourceFile));

      assertFalse(sourceFile.exists(), "the temporary file must be deleted when the command is interrupted");
   }

   @Test
   public void resolveConflictKeepsTheEditsAndFailsWhenNobodyCanAnswer(@TempDir Path dir) throws Exception {
      // The conflict question cannot be asked: the command fails, the edits are kept
      // and the user is told where to find them.
      Edit edit = new Edit();
      File sourceFile = tempSourceFile(dir);
      List<String> printed = new ArrayList<>();
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);
      doAnswer(inv -> {
         printed.add(inv.getArgument(0));
         return null;
      }).when(invocation).print(anyString());
      doAnswer(inv -> {
         printed.add(inv.getArgument(0));
         return null;
      }).when(invocation).println(anyString());
      when(invocation.ask("Options: [C]ancel edit, [r]etry edits, [o]verwrite: "))
            .thenThrow(new CommandException("nobody can answer in this session."));

      assertThrows(CommandException.class, () -> edit.resolveConflict(invocation, sourceFile));

      assertTrue(printed.stream().anyMatch(s -> s.contains("You can find your edits in")),
            "the user must be told where the edits are: " + printed);
      assertTrue(sourceFile.exists(), "the edits must be kept");
   }

   private File tempSourceFile(Path dir) throws IOException {
      File sourceFile = dir.resolve("benchmark-000.yaml").toFile();
      Files.write(sourceFile.toPath(), new byte[] { 1 });
      return sourceFile;
   }
}
