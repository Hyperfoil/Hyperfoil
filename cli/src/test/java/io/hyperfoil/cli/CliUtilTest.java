package io.hyperfoil.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.aesh.command.CommandException;
import org.aesh.command.invocation.CommandInvocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.hyperfoil.cli.context.HyperfoilCliContext;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;

public class CliUtilTest {

   @Test
   public void jvmWithoutConsoleHasNoControllingTerminal() {
      // A TTY-attached runner would have a console: skip there, this tests the headless path.
      assumeTrue(System.console() == null, "this test needs a JVM without a console");
      assertFalse(CliUtil.hasControllingTerminal(), "a JVM without a console must not report a terminal");
   }

   @Test
   public void jdk22to24PipedConsoleIsNotATerminal() {
      // JDK 22 to 24 return a console even when the streams are piped, and surefire's forked
      // runner pipes stdout, so the console is not a terminal there: this checks that
      // hasControllingTerminal() consults isTerminal() instead of stopping at the console.
      // JDK 21 and JDK 25+ return a null console on piped streams, so this skips outside
      // JDK 22 to 24. It relies on the forked runner: in-process on a real terminal the
      // console reports a terminal and the assert fails.
      int feature = Runtime.version().feature();
      assumeTrue(feature >= 22 && feature <= 24, "needs the JDK 22 to 24 piped console");
      assumeTrue(System.console() != null, "this test needs a JVM with a console");
      assertFalse(CliUtil.hasControllingTerminal(), "a console on piped streams must not report a terminal");
   }

   @Test
   public void isTerminalLookupExistsOnModernJdk() {
      // The lookup must find Console#isTerminal() where it exists, so the isTerminal() call
      // is not silently skipped on the JDKs that have the method.
      assumeTrue(Runtime.version().feature() >= 22, "Console#isTerminal exists from JDK 22 on");
      assertNotNull(CliUtil.findIsTerminal());
   }

   @Test
   public void uploadQuestionFailsWhenNobodyCanAnswer(@TempDir Path dir) throws Exception {
      // Headless run (CI, containers, piped input): the command must fail
      // instead of guessing whether the file is uploaded.
      Path file = dir.resolve("data.csv");
      Files.write(file, new byte[] { 1 });
      List<String> printed = new ArrayList<>();
      HyperfoilCommandInvocation invocation = invocation(false, printed);

      CommandException e = assertThrows(CommandException.class,
            () -> CliUtil.getLocalFileForUpload(invocation, file.toString()));

      assertTrue(e.getMessage().contains("nobody can answer"), "the failure must say why: " + e.getMessage());
      assertTrue(e.getMessage().contains("Upload file"), "the failure must name the question: " + e.getMessage());
      assertTrue(printed.stream().noneMatch(s -> s.contains("[y/N]")),
            "the question must not be printed when nobody can answer");
   }

   @Test
   public void uploadQuestionReturnsTheFileOnYes(@TempDir Path dir) throws Exception {
      Path file = dir.resolve("data.csv");
      Files.write(file, new byte[] { 1 });
      HyperfoilCommandInvocation invocation = invocation(true, new ArrayList<>(), "y");

      assertEquals(file, CliUtil.getLocalFileForUpload(invocation, file.toString()));
   }

   @Test
   public void uploadQuestionReturnsNullOnNo(@TempDir Path dir) throws Exception {
      Path file = dir.resolve("data.csv");
      Files.write(file, new byte[] { 1 });
      HyperfoilCommandInvocation invocation = invocation(true, new ArrayList<>(), "n");

      assertNull(CliUtil.getLocalFileForUpload(invocation, file.toString()));
   }

   @Test
   public void pathQuestionFailsWhenNobodyCanAnswer() throws Exception {
      // A relative path that does not exist asks for another path: headless it must fail
      // instead of crashing on the missing answer.
      HyperfoilCommandInvocation invocation = invocation(false, new ArrayList<>());

      CommandException e = assertThrows(CommandException.class,
            () -> CliUtil.getLocalFileForUpload(invocation, "some/relative/path.csv"));

      assertTrue(e.getMessage().contains("nobody can answer"), "the failure must say why: " + e.getMessage());
   }

   @Test
   public void pathQuestionReadsTheAnswer(@TempDir Path dir) throws Exception {
      Path file = dir.resolve("data.csv");
      Files.write(file, new byte[] { 1 });
      HyperfoilCommandInvocation invocation = invocation(true, new ArrayList<>(), file.toString());

      assertEquals(file, CliUtil.getLocalFileForUpload(invocation, "some/relative/path.csv"));
   }

   @Test
   public void pathQuestionRetriesWithAnotherPromptAfterInvalidPath(@TempDir Path dir) throws Exception {
      // A wrong answer re-asks with the reason; the answers are consumed one per ask.
      Path file = dir.resolve("data.csv");
      Files.write(file, new byte[] { 1 });
      List<String> printed = new ArrayList<>();
      HyperfoilCommandInvocation invocation = invocation(true, printed, "no/such/path", file.toString());

      assertEquals(file, CliUtil.getLocalFileForUpload(invocation, "some/relative/path.csv"));

      assertTrue(printed.stream().anyMatch(s -> s.contains("Invalid path no/such/path")),
            "the retry must say what was wrong: " + printed);
      assertEquals(1, printed.stream().filter(s -> s.contains("Invalid path")).count(),
            "the retry prompt must be shown exactly once: " + printed);
   }

   @Test
   public void pathQuestionSkipsTheFileOnEmptyAnswerAfterRetry() throws Exception {
      List<String> printed = new ArrayList<>();
      HyperfoilCommandInvocation invocation = invocation(true, printed, "no/such/path", "");

      assertNull(CliUtil.getLocalFileForUpload(invocation, "some/relative/path.csv"));

      assertTrue(printed.stream().anyMatch(s -> s.contains("Ignoring file some/relative/path.csv")),
            "the skip message must be shown after the retry: " + printed);
   }

   @Test
   public void missingAbsoluteFileIsIgnoredWithoutPrompting(@TempDir Path dir) throws Exception {
      // The only case that does not need an answer must keep working headless.
      List<String> printed = new ArrayList<>();
      HyperfoilCommandInvocation invocation = invocation(false, printed);

      assertNull(CliUtil.getLocalFileForUpload(invocation, dir.resolve("missing.csv").toString()));
      assertTrue(printed.stream().anyMatch(s -> s.contains("Ignoring file")),
            "the missing file must be skipped with a message");
   }

   /**
    * A real invocation around mocked context and aesh invocation, so the tests run the
    * actual question logic. The answers are what aesh's inputLine() would return, one
    * per question asked.
    */
   private HyperfoilCommandInvocation invocation(boolean canPromptUser, List<String> printed, String... answers)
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
      return new HyperfoilCommandInvocation(ctx, aeshInvocation) {
      };
   }
}
