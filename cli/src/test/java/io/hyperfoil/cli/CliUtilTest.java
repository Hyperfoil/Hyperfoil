package io.hyperfoil.cli;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;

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
}
