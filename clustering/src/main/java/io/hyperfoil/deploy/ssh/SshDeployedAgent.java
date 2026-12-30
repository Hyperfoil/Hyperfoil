package io.hyperfoil.deploy.ssh;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.sshd.client.channel.ChannelShell;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.future.OpenFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.io.IoOutputStream;
import org.apache.sshd.common.io.IoReadFuture;
import org.apache.sshd.common.util.buffer.ByteArrayBuffer;
import org.apache.sshd.common.util.io.output.NullOutputStream;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;

import io.hyperfoil.api.BenchmarkExecutionException;
import io.hyperfoil.api.deployment.DeployedAgent;
import io.hyperfoil.api.deployment.DeploymentException;
import io.hyperfoil.internal.Properties;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Handler;

public class SshDeployedAgent implements DeployedAgent {
   private static final Logger log = LogManager.getLogger(SshDeployedAgent.class);
   private static final String COMMAND_START = "<_#hyperfoil_start_#>";
   private static final String COMMAND_END = "<_#hyperfoil_end_#>";
   private static final String DEBUG_ADDRESS = Properties.get(Properties.AGENT_DEBUG_PORT, null);
   private static final String DEBUG_SUSPEND = Properties.get(Properties.AGENT_DEBUG_SUSPEND, "n");
   private static final String AGENTLIB = "/agentlib";

   final String name;
   final String runId;
   final String username;
   final String hostname;
   final String sshKey;
   final int port;
   final String dir;
   final String extras;
   final String cpu;

   public enum Shell {
      BASH("bash", "/bin/bash"),
      ZSH("zsh", "/usr/bin/zsh"),
      DASH("dash", "/bin/dash"),
      FISH("fish", "/usr/bin/fish");

      private final String executable;
      private final String path;

      Shell(String executable, String path) {
         this.executable = executable;
         this.path = path;
      }

      public String executable() {
         return executable;
      }

      public String path() {
         return path;
      }

      private static boolean supported(String executable) {
         for (Shell shell : values()) {
            if (shell.executable.equals(executable)) {
               return true;
            }
         }
         return false;
      }

      private static String supportedNames() {
         StringBuilder names = new StringBuilder();
         for (Shell shell : values()) {
            if (names.length() > 0) {
               names.append(", ");
            }
            names.append(shell.executable);
         }
         return names.toString();
      }
   }

   private ClientSession session;
   private ChannelShell shellChannel;
   private Consumer<Throwable> exceptionHandler;
   private PrintStream commandStream;
   private volatile boolean stopped;

   public SshDeployedAgent(String name, String runId, String username, String hostname, String sshKey, int port, String dir,
         String extras, String cpu) {
      this.name = name;
      this.runId = runId;
      this.username = username;
      this.hostname = hostname;
      this.sshKey = sshKey;
      this.port = port;
      this.dir = dir;
      this.extras = extras;
      this.cpu = cpu;
   }

   @Override
   public void stop() {
      log.info("Stopping agent {}", name);
      stopped = true;
      if (commandStream != null) {
         commandStream.close();
      }
      try {
         if (shellChannel != null) {
            shellChannel.close();
         }
      } catch (IOException e) {
         log.error("Failed closing shell for agent: {}", name, e);
      }
      try {
         session.close();
      } catch (IOException e) {
         log.error("Failed closing SSH session for agent: {}", name, e);
      }
   }

   public void deploy(ClientSession session, Consumer<Throwable> exceptionHandler) {
      deploy(session, Properties.get(Properties.FILE_TRANSFER_CLIENT, FileTransfer.PROTOCOL_SCP), exceptionHandler);
   }

   public void deploy(ClientSession session, String fileTransferClient, Consumer<Throwable> exceptionHandler) {
      this.session = session;
      this.exceptionHandler = exceptionHandler;

      FileTransfer fileTransfer;
      try {
         fileTransfer = new FileTransfer(session, fileTransferClient);
      } catch (IOException | IllegalArgumentException e) {
         exceptionHandler.accept(new DeploymentException("Failed to initialize file transfer", e));
         return;
      }

      try (fileTransfer) {
         deployAgent(session, fileTransfer);
      } catch (IOException e) {
         log.error("Failed closing file transfer for agent: {}", name, e);
      }
   }

   private void deployAgent(ClientSession session, FileTransfer fileTransfer) {
      try {
         this.shellChannel = session.createShellChannel();
         shellChannel.setStreaming(ClientChannel.Streaming.Async);
         shellChannel.setErr(new NullOutputStream());
         OpenFuture open = shellChannel.open();
         if (!open.await(SshDeployer.TIMEOUT)) {
            exceptionHandler.accept(new DeploymentException("Shell not opened within timeout", null));
         }
         if (!open.isOpened()) {
            exceptionHandler.accept(new DeploymentException("Could not open shell", open.getException()));
         }
      } catch (IOException e) {
         exceptionHandler.accept(new DeploymentException("Failed to open shell", e));
      }

      IoOutputStream inStream = shellChannel.getAsyncIn();
      commandStream = new PrintStream(new OutputStream() {
         final ByteArrayBuffer buffer = new ByteArrayBuffer();

         @Override
         public void write(byte[] b) throws IOException {
            buffer.clear(false);
            buffer.putRawBytes(b, 0, b.length);
            if (!inStream.writeBuffer(buffer).await()) {
               throw new IOException("Failed waiting for the write");
            }
         }

         @Override
         public void write(byte[] b, int off, int len) throws IOException {
            buffer.clear(false);
            buffer.putRawBytes(b, off, len);
            if (!inStream.writeBuffer(buffer).await()) {
               throw new IOException("Failed waiting for the write");
            }
         }

         @Override
         public void write(int b) throws IOException {
            buffer.clear(false);
            buffer.putByte((byte) b);
            if (!inStream.writeBuffer(buffer).await()) {
               throw new IOException("Failed waiting for the write");
            }
         }

         @Override
         public void close() throws IOException {
            inStream.close();
         }
      });
      if (!checkShell()) {
         return;
      }
      // Shells without a line editor (e.g. dash) use the terminal in canonical mode,
      // which truncates long command lines. Disable it so that the agent command fits.
      if (runCommand("stty -icanon", true) == null) {
         return;
      }
      if (runCommand("mkdir -p " + dir + AGENTLIB, true) == null) {
         return;
      }

      Map<String, String> remoteChecksums = getRemoteChecksums();
      if (remoteChecksums == null) {
         return;
      }
      Map<String, String> localChecksums = getLocalChecksums();
      if (localChecksums == null) {
         return;
      }

      String logFile = dir + "/agent." + name + ".log";
      StringBuilder startAgentCommmand = new StringBuilder();
      // noclobber would reject the output redirection when the log already exists.
      startAgentCommmand.append("rm -f ").append(logFile).append(" && ");
      if (cpu != null) {
         startAgentCommmand.append("taskset -c ").append(cpu).append(' ');
      }
      String java = Properties.get(Properties.AGENT_JAVA_EXECUTABLE, "java");
      startAgentCommmand.append(java).append(" -cp ");

      List<String> fileToUpload = new ArrayList<>();
      for (Map.Entry<String, String> entry : localChecksums.entrySet()) {
         int lastSlash = entry.getKey().lastIndexOf("/");
         String filename = lastSlash < 0 ? entry.getKey() : entry.getKey().substring(lastSlash + 1);
         String remoteChecksum = remoteChecksums.remove(filename);
         if (!entry.getValue().equals(remoteChecksum)) {
            log.debug("Checksum mismatch {}/{}, copying {}", entry.getValue(), remoteChecksum, entry.getKey());
            log.debug("Starting file transfer for {}", filename);
            fileToUpload.add(entry.getKey());
         }
         startAgentCommmand.append(dir).append(AGENTLIB).append('/').append(filename).append(':');
      }
      long startTime = System.nanoTime();
      try {
         fileTransfer.upload(fileToUpload, dir + AGENTLIB);
      } catch (IOException e) {
         exceptionHandler.accept(e);
         return;
      }
      log.info("File transfer completed in {} ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTime));
      if (!remoteChecksums.isEmpty()) {
         StringBuilder rmCommand = new StringBuilder();
         // Drop those files that are not on classpath
         rmCommand.append("rm -f ");
         for (Map.Entry<String, String> entry : remoteChecksums.entrySet()) {
            rmCommand.append(' ').append(dir).append(AGENTLIB).append('/').append(entry.getKey());
         }
         if (runCommand(rmCommand.toString(), true) == null) {
            return;
         }
      }
      String log4jConfigurationFile = Properties.get(Properties.LOG4J2_CONFIGURATION_FILE, null);
      if (log4jConfigurationFile != null) {
         if (log4jConfigurationFile.startsWith("file://")) {
            log4jConfigurationFile = log4jConfigurationFile.substring("file://".length());
         }
         String filename = log4jConfigurationFile.substring(log4jConfigurationFile.lastIndexOf(File.separatorChar) + 1);
         try {
            String targetFile = dir + AGENTLIB + "/" + filename;
            fileTransfer.upload(log4jConfigurationFile, targetFile);
            startAgentCommmand.append(" -D").append(Properties.LOG4J2_CONFIGURATION_FILE)
                  .append("=file://").append(targetFile);
         } catch (IOException e) {
            log.error("Cannot copy log4j2 configuration file.", e);
         }
      }

      startAgentCommmand.append(" -Dvertx.logger-delegate-factory-class-name=io.vertx.core.logging.Log4j2LogDelegateFactory");
      startAgentCommmand.append(" -D").append(Properties.AGENT_NAME).append('=').append(name);
      startAgentCommmand.append(" -D").append(Properties.RUN_ID).append('=').append(runId);
      startAgentCommmand.append(" -D").append(Properties.CONTROLLER_CLUSTER_IP).append('=')
            .append(Properties.get(Properties.CONTROLLER_CLUSTER_IP, ""));
      startAgentCommmand.append(" -D").append(Properties.CONTROLLER_CLUSTER_PORT).append('=')
            .append(Properties.get(Properties.CONTROLLER_CLUSTER_PORT, ""));
      String clusterName = Properties.get(Properties.CLUSTER_NAME, null);
      if (clusterName != null) {
         startAgentCommmand.append(" -D").append(Properties.CLUSTER_NAME).append('=').append(clusterName);
      }
      if (DEBUG_ADDRESS != null) {
         startAgentCommmand.append(" -agentlib:jdwp=transport=dt_socket,server=y,suspend=").append(DEBUG_SUSPEND)
               .append(",address=").append(DEBUG_ADDRESS);
      }
      if (extras != null) {
         startAgentCommmand.append(" ").append(extras);
      }
      startAgentCommmand.append(" io.hyperfoil.Hyperfoil\\$Agent > ")
            .append(logFile).append(" 2>&1");
      String startAgent = startAgentCommmand.toString();
      log.info("Starting agent {}", name);
      log.debug("Command: {}", startAgent);
      runCommand(startAgent, false);
      onAgentExit(new StringBuilder(), new ByteArrayBuffer(),
            () -> exceptionHandler.accept(new BenchmarkExecutionException(
                  "Agent process terminated prematurely. Hint: type 'log " + name + "' to see agent output.")));
   }

   private boolean checkShell() {
      String output = runCommand("echo \"$SHELL\"; readlink -f \"$SHELL\"", true);
      if (output == null) {
         return false;
      }
      String[] lines = output.trim().split("\\r?\\n");
      String shell = fileName(lines[0].trim());
      if ("sh".equals(shell) && lines.length > 1) {
         String resolved = lines[1].trim();
         if (resolved.startsWith("/")) {
            // /bin/sh is dash on Ubuntu, bash on RHEL and busybox on Alpine.
            shell = fileName(resolved);
         }
      }
      if (Shell.supported(shell)) {
         return true;
      }
      exceptionHandler.accept(new DeploymentException("Unsupported shell '" + shell
            + "'. Supported shells: " + Shell.supportedNames(), null));
      return false;
   }

   private static String fileName(String path) {
      int slash = path.lastIndexOf('/');
      return slash < 0 ? path : path.substring(slash + 1);
   }

   private void onAgentExit(StringBuilder sb, ByteArrayBuffer buffer, Runnable completion) {
      buffer.clear(false);
      shellChannel.getAsyncOut().read(buffer).addListener(future -> {
         if (stopped) {
            return;
         }
         int read = future.getRead();
         if (read < 0) {
            log.warn("SSH shell for agent {} closed before the end marker was received", name);
            return;
         }
         byte[] buf = new byte[read];
         future.getBuffer().getRawBytes(buf);
         String str = new String(buf, StandardCharsets.UTF_8);
         log.trace("Read: {}", str);
         sb.append(str);
         if (sb.indexOf(COMMAND_END) >= 0) {
            if (!stopped) {
               completion.run();
            }
         } else {
            if (sb.length() >= COMMAND_END.length()) {
               sb.delete(0, sb.length() - COMMAND_END.length());
            }
            onAgentExit(sb, buffer, completion);
         }
      });
   }

   private String runCommand(String cmd, boolean wait) {
      log.trace("Running command {}", cmd);
      commandStream.println(wrapCommand(cmd));
      commandStream.flush();
      if (!wait) {
         return null;
      }
      StringBuilder output = new StringBuilder();
      ByteArrayBuffer buffer = new ByteArrayBuffer();
      byte[] buf = new byte[buffer.capacity()];
      try {
         for (;;) {
            int start = output.indexOf(COMMAND_START);
            if (start >= 0) {
               int end = output.indexOf(COMMAND_END, start + COMMAND_START.length());
               if (end >= 0) {
                  return output.substring(start + COMMAND_START.length(), end);
               }
            }
            buffer.clear(false);
            IoReadFuture future = shellChannel.getAsyncOut().read(buffer);
            if (!future.await(10, TimeUnit.SECONDS)) {
               exceptionHandler.accept(new BenchmarkExecutionException("Timed out waiting for SSH output"));
               return null;
            }
            int read = future.getRead();
            if (read < 0) {
               if (!stopped) {
                  exceptionHandler.accept(new DeploymentException("SSH shell closed while running a command", null));
               }
               return null;
            }
            buffer.getRawBytes(buf, 0, read);
            output.append(new String(buf, 0, read, StandardCharsets.UTF_8));
         }
      } catch (IOException e) {
         exceptionHandler.accept(new DeploymentException("Error reading from shell", e));
         return null;
      }
   }

   private static String wrapCommand(String cmd) {
      return printMarker(COMMAND_START) + "; " + cmd + "; " + printMarker(COMMAND_END);
   }

   private static String printMarker(String marker) {
      // Split the marker into two arguments so that the command line echoed by the terminal
      // does not contain the marker itself.
      int mid = marker.length() / 2;
      return "printf '%s' '" + marker.substring(0, mid) + "' '" + marker.substring(mid) + "'";
   }

   protected String uploadableFile(String file) {
      return file.endsWith(".jar") ? file : null;
   }

   private Map<String, String> getLocalChecksums() {
      String classpath = System.getProperty("java.class.path");
      Map<String, String> checksums = new HashMap<>();
      for (String file : classpath.split(":")) {
         file = uploadableFile(file);
         if (file == null) {
            // ignore folders etc...
            continue;
         }
         try {
            Process process = new ProcessBuilder("cksum", file).start();
            process.waitFor();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
               String line = reader.readLine();
               if (line == null) {
                  log.warn("No output for cksum {}", file);
                  continue;
               }
               String checksum = parseChecksum(line);
               if (checksum == null) {
                  log.warn("Wrong output for cksum {}: {}", file, line);
                  continue;
               }
               checksums.put(file, checksum);
            }
         } catch (IOException e) {
            log.info("Cannot get cksum for {}", file, e);
         } catch (InterruptedException e) {
            log.info("Interrupted waiting for cksum{}", file);
            Thread.currentThread().interrupt();
            return null;
         }
      }
      return checksums;
   }

   private Map<String, String> getRemoteChecksums() {
      String output = runCommand("cksum " + dir + AGENTLIB + "/*", true);
      if (output == null) {
         return null;
      }
      String[] lines = output.split("\r*\n");
      Map<String, String> checksums = new HashMap<>();
      for (String line : lines) {
         if (line.isEmpty()) {
            continue;
         }
         String checksum = parseChecksum(line);
         // Shells report an unmatched glob differently; ignore anything that is not a cksum line.
         if (checksum == null) {
            continue;
         }
         int space = line.indexOf(' ');
         int fileIndex = line.lastIndexOf('/');
         if (fileIndex < 0) {
            fileIndex = space;
         }
         String file = line.substring(fileIndex + 1).trim();
         checksums.put(file, checksum);
      }
      return checksums;
   }

   private static String parseChecksum(String line) {
      String[] parts = line.trim().split(" +");
      if (parts.length < 3 || !isNumber(parts[0]) || !isNumber(parts[1])) {
         return null;
      }
      // The size is part of the checksum to tell apart files with the same CRC.
      return parts[0] + " " + parts[1];
   }

   private static boolean isNumber(String str) {
      if (str.isEmpty()) {
         return false;
      }
      for (int i = 0; i < str.length(); i++) {
         if (!Character.isDigit(str.charAt(i))) {
            return false;
         }
      }
      return true;
   }

   public void downloadLog(ClientSession session, long offset, long maxLength, String destinationFile,
         Handler<AsyncResult<Void>> handler) {
      try (SftpClient sftpClient = SftpClientFactory.instance().createSftpClient(session)) {
         try (SftpClient.CloseableHandle handle = sftpClient.open(dir + File.separatorChar + "agent." + name + ".log")) {
            byte[] buffer = new byte[65536];
            try (FileOutputStream output = new FileOutputStream(destinationFile)) {
               long readOffset = offset;
               long totalRead = 0;
               for (;;) {
                  long remaining = maxLength - totalRead;
                  if (remaining <= 0) {
                     break;
                  }
                  int nread = sftpClient.read(handle, readOffset, buffer, 0,
                        Math.toIntExact(Math.min(remaining, buffer.length)));
                  if (nread < 0) {
                     break;
                  }
                  output.write(buffer, 0, nread);
                  readOffset += nread;
                  totalRead += nread;
               }
            }
         }
         handler.handle(Future.succeededFuture());
      } catch (IOException e) {
         handler.handle(Future.failedFuture(e));
      }
   }
}
