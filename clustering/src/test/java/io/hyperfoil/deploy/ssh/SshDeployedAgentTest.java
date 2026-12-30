package io.hyperfoil.deploy.ssh;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.apache.sshd.client.channel.ChannelShell;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.future.SshFutureListener;
import org.apache.sshd.common.io.IoInputStream;
import org.apache.sshd.common.io.IoReadFuture;
import org.apache.sshd.common.util.buffer.Buffer;
import org.apache.sshd.common.util.buffer.ByteArrayBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.hyperfoil.api.deployment.DeploymentException;

/**
 * The controller can stop the same agent twice: once when the run ends while the agent is still deploying
 * and again when the deployer returns late.
 */
public class SshDeployedAgentTest {

   @Test
   public void testStopIsIdempotent(@TempDir Path dir) throws Exception {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22, dir.toString(),
            null,
            null);

      AtomicInteger sessionCloses = new AtomicInteger();
      AtomicInteger commandStreamCloses = new AtomicInteger();
      set(agent, "session", closeCounting(ClientSession.class, sessionCloses));
      set(agent, "commandStream", new PrintStream(new OutputStream() {
         @Override
         public void write(int b) {
         }

         @Override
         public void close() {
            commandStreamCloses.incrementAndGet();
         }
      }));

      assertDoesNotThrow(() -> {
         agent.stop();
         agent.stop();
      });

      // PrintStream swallows the repeated close, so the command stream is closed exactly once
      assertEquals(1, commandStreamCloses.get());
      // The SSHD session is closed on every call; SSHD close() is idempotent. The shell channel is left unset: stop() skips it when null.
      assertEquals(2, sessionCloses.get());
   }

   @Test
   public void testStopAfterFileTransferInitializationFailure(@TempDir Path dir) {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22,
            dir.toString(), null, null);

      AtomicInteger sessionCloses = new AtomicInteger();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      ClientSession session = closeCounting(ClientSession.class, sessionCloses);
      agent.deploy(session, "invalid", failure::set);

      assertInstanceOf(DeploymentException.class, failure.get());
      assertInstanceOf(IllegalArgumentException.class, failure.get().getCause());
      assertDoesNotThrow(agent::stop);
      assertEquals(1, sessionCloses.get());
   }

   @Test
   public void testRunCommandWithNonBashPrompt(@TempDir Path dir) throws Exception {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22,
            dir.toString(), null, null);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      set(agent, "exceptionHandler", (Consumer<Throwable>) failure::set);
      ByteArrayOutputStream commands = new ByteArrayOutputStream();
      set(agent, "commandStream", new PrintStream(commands, true, StandardCharsets.UTF_8));
      // zsh expands %@ and %# in PS1 and prints the prompt with extra carriage returns.
      mockShellOutput(agent, "\r\r\n%  \r \r\r\n<_#12:00PM_hyperfoil_@%_>"
            + "\u001b[?2004hprintf ...\u001b[?2004l\r\r\n"
            + "<_#hyperfoil_start_#>hello\r\n<_#hyperfoil_end_#>");

      Method runCommand = SshDeployedAgent.class.getDeclaredMethod("runCommand", String.class, boolean.class);
      runCommand.setAccessible(true);
      assertEquals("hello\r\n", runCommand.invoke(agent, "echo hello", true));
      assertNull(failure.get());
      String command = commands.toString(StandardCharsets.UTF_8);
      assertTrue(command.contains("printf"));
      assertFalse(command.contains("<_#hyperfoil_start_#>"));
      assertFalse(command.contains("<_#hyperfoil_end_#>"));
   }

   @Test
   public void testRunCommandReadsLongOutput(@TempDir Path dir) throws Exception {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22,
            dir.toString(), null, null);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      set(agent, "exceptionHandler", (Consumer<Throwable>) failure::set);
      set(agent, "commandStream", new PrintStream(OutputStream.nullOutputStream()));
      String expected = "x".repeat(600);
      mockShellOutput(agent, "<_#hyperfoil_start_#>" + expected + "<_#hyperfoil_end_#>");

      assertEquals(expected, invokeRunCommand(agent, "ignored", true));
      assertNull(failure.get());
   }

   @Test
   public void testRunCommandReportsClosedShell(@TempDir Path dir) throws Exception {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22,
            dir.toString(), null, null);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      set(agent, "exceptionHandler", (Consumer<Throwable>) failure::set);
      set(agent, "commandStream", new PrintStream(OutputStream.nullOutputStream()));
      ChannelShell shellChannel = mock(ChannelShell.class);
      IoInputStream asyncOut = mock(IoInputStream.class);
      when(shellChannel.getAsyncOut()).thenReturn(asyncOut);
      set(agent, "shellChannel", shellChannel);
      IoReadFuture future = mock(IoReadFuture.class);
      when(asyncOut.read(any(Buffer.class))).thenReturn(future);
      when(future.await(10, TimeUnit.SECONDS)).thenReturn(true);
      when(future.getRead()).thenReturn(-1);

      assertNull(invokeRunCommand(agent, "echo hello", true));
      assertInstanceOf(DeploymentException.class, failure.get());
   }

   @Test
   public void testCheckShellResolvesSh(@TempDir Path dir) throws Exception {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22,
            dir.toString(), null, null);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      set(agent, "exceptionHandler", (Consumer<Throwable>) failure::set);
      set(agent, "commandStream", new PrintStream(OutputStream.nullOutputStream()));
      mockShellOutput(agent, "<_#hyperfoil_start_#>/bin/sh\r\n/usr/bin/dash\r\n<_#hyperfoil_end_#>");

      assertTrue(checkShell(agent));
      assertNull(failure.get());
   }

   @Test
   public void testCheckShellRejectsUnsupportedShell(@TempDir Path dir) throws Exception {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22,
            dir.toString(), null, null);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      set(agent, "exceptionHandler", (Consumer<Throwable>) failure::set);
      set(agent, "commandStream", new PrintStream(OutputStream.nullOutputStream()));
      mockShellOutput(agent, "<_#hyperfoil_start_#>/bin/tcsh\r\n/usr/bin/tcsh\r\n<_#hyperfoil_end_#>");

      assertFalse(checkShell(agent));
      assertInstanceOf(DeploymentException.class, failure.get());
      assertTrue(failure.get().getMessage().contains("tcsh"));
      assertTrue(failure.get().getMessage().contains("bash, zsh, dash, fish"));
   }

   @Test
   public void testCheckShellIgnoresReadlinkErrors(@TempDir Path dir) throws Exception {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22,
            dir.toString(), null, null);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      set(agent, "exceptionHandler", (Consumer<Throwable>) failure::set);
      set(agent, "commandStream", new PrintStream(OutputStream.nullOutputStream()));
      mockShellOutput(agent, "<_#hyperfoil_start_#>/bin/sh\r\nreadlink: illegal option -- f\r\n"
            + "<_#hyperfoil_end_#>");

      assertFalse(checkShell(agent));
      assertInstanceOf(DeploymentException.class, failure.get());
      assertTrue(failure.get().getMessage().contains("'sh'"));
      assertFalse(failure.get().getMessage().contains("readlink"));
   }

   @Test
   public void testRemoteChecksumsIgnoreUnmatchedGlobError(@TempDir Path dir) throws Exception {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22,
            dir.toString(), null, null);
      set(agent, "exceptionHandler", (Consumer<Throwable>) failure -> {
      });
      set(agent, "commandStream", new PrintStream(OutputStream.nullOutputStream()));
      // zsh reports an unmatched glob itself instead of letting cksum print "No such file or directory".
      mockShellOutput(agent, "<_#hyperfoil_start_#>zsh: no matches found: /tmp/agent/agentlib/*\r\n"
            + "<_#hyperfoil_end_#>");

      Method getRemoteChecksums = SshDeployedAgent.class.getDeclaredMethod("getRemoteChecksums");
      getRemoteChecksums.setAccessible(true);
      assertTrue(((Map<?, ?>) getRemoteChecksums.invoke(agent)).isEmpty());
   }

   @Test
   public void testRemoteChecksumsParseCksumOutput(@TempDir Path dir) throws Exception {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22,
            dir.toString(), null, null);
      set(agent, "exceptionHandler", (Consumer<Throwable>) failure -> {
      });
      set(agent, "commandStream", new PrintStream(OutputStream.nullOutputStream()));
      mockShellOutput(agent, "<_#hyperfoil_start_#>cksum: /tmp/agent/agentlib/subdir: Is a directory\r\n"
            + "123456789 42 /tmp/agent/agentlib/test.jar\r\n"
            + "<_#hyperfoil_end_#>");

      Method getRemoteChecksums = SshDeployedAgent.class.getDeclaredMethod("getRemoteChecksums");
      getRemoteChecksums.setAccessible(true);
      assertEquals(Map.of("test.jar", "123456789 42"), getRemoteChecksums.invoke(agent));
   }

   @Test
   public void testRemoteChecksumsReturnNullOnFailure(@TempDir Path dir) throws Exception {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22,
            dir.toString(), null, null);
      set(agent, "exceptionHandler", (Consumer<Throwable>) failure -> {
      });
      set(agent, "commandStream", new PrintStream(OutputStream.nullOutputStream()));
      mockShellOutput(agent, "no markers");

      Method getRemoteChecksums = SshDeployedAgent.class.getDeclaredMethod("getRemoteChecksums");
      getRemoteChecksums.setAccessible(true);
      assertNull(getRemoteChecksums.invoke(agent));
   }

   @Test
   public void testOnAgentExitReportsTermination(@TempDir Path dir) throws Exception {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22,
            dir.toString(), null, null);
      mockShellOutput(agent, "<_#hyperfoil_end_#>");
      AtomicBoolean completed = new AtomicBoolean();

      invokeOnAgentExit(agent, () -> completed.set(true));

      assertTrue(completed.get());
   }

   @Test
   public void testOnAgentExitIgnoredAfterStop(@TempDir Path dir) throws Exception {
      SshDeployedAgent agent = new SshDeployedAgent("test-agent", "run-123", "user", "localhost", null, 22,
            dir.toString(), null, null);
      set(agent, "stopped", true);
      mockShellOutput(agent, "<_#hyperfoil_end_#>");
      AtomicBoolean completed = new AtomicBoolean();

      invokeOnAgentExit(agent, () -> completed.set(true));

      assertFalse(completed.get());
   }

   private static void mockShellOutput(SshDeployedAgent agent, String output) throws ReflectiveOperationException {
      ChannelShell shellChannel = mock(ChannelShell.class);
      IoInputStream asyncOut = mock(IoInputStream.class);
      when(shellChannel.getAsyncOut()).thenReturn(asyncOut);
      set(agent, "shellChannel", shellChannel);

      byte[] bytes = output.getBytes(StandardCharsets.UTF_8);
      AtomicInteger offset = new AtomicInteger();
      when(asyncOut.read(any(Buffer.class))).thenAnswer(invocation -> {
         Buffer buffer = invocation.getArgument(0);
         int position = offset.get();
         if (position < bytes.length) {
            int length = Math.min(buffer.capacity(), bytes.length - position);
            buffer.putRawBytes(bytes, position, length);
            offset.addAndGet(length);
            return completedRead(buffer, length);
         }
         return completedRead(buffer, -1);
      });
   }

   private static IoReadFuture completedRead(Buffer buffer, int read) throws IOException {
      IoReadFuture future = mock(IoReadFuture.class);
      when(future.await(10, TimeUnit.SECONDS)).thenReturn(read >= 0);
      when(future.getRead()).thenReturn(read);
      when(future.getBuffer()).thenReturn(buffer);
      when(future.addListener(any())).thenAnswer(invocation -> {
         SshFutureListener<IoReadFuture> listener = invocation.getArgument(0);
         listener.operationComplete(future);
         return future;
      });
      return future;
   }

   private static Object invokeRunCommand(SshDeployedAgent agent, String command, boolean wait)
         throws ReflectiveOperationException {
      Method method = SshDeployedAgent.class.getDeclaredMethod("runCommand", String.class, boolean.class);
      method.setAccessible(true);
      return method.invoke(agent, command, wait);
   }

   private static void invokeOnAgentExit(SshDeployedAgent agent, Runnable completion)
         throws ReflectiveOperationException {
      Method method = SshDeployedAgent.class.getDeclaredMethod("onAgentExit", StringBuilder.class,
            ByteArrayBuffer.class, Runnable.class);
      method.setAccessible(true);
      method.invoke(agent, new StringBuilder(), new ByteArrayBuffer(), completion);
   }

   private static boolean checkShell(SshDeployedAgent agent) throws ReflectiveOperationException {
      Method method = SshDeployedAgent.class.getDeclaredMethod("checkShell");
      method.setAccessible(true);
      return (boolean) method.invoke(agent);
   }

   private static <T> T closeCounting(Class<T> type, AtomicInteger closes) {
      return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
         if (method.getName().equals("close") && (args == null || args.length == 0)) {
            closes.incrementAndGet();
         }
         return null;
      }));
   }

   private static void set(Object target, String field, Object value) throws ReflectiveOperationException {
      Field f = SshDeployedAgent.class.getDeclaredField(field);
      f.setAccessible(true);
      f.set(target, value);
   }
}
