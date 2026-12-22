/*
 * Copyright 2018 Red Hat Inc. and/or its affiliates and other contributors
 * as indicated by the @authors tag. All rights reserved.
 * See the copyright.txt in the distribution for a
 * full listing of individual contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package io.hyperfoil.cli;

import java.io.BufferedReader;
import java.io.Console;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BinaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.aesh.command.CommandException;
import org.aesh.io.FileResource;
import org.aesh.io.Resource;

import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.hyperfoil.controller.Client;

public final class CliUtil {
   // Console#isTerminal exists from JDK 22 on; the build targets Java 21.
   private static final MethodHandle IS_TERMINAL_FUNCTION = findIsTerminal();

   private CliUtil() {
   }

   public static String sanitize(String path) {
      if (path.startsWith("~/")) {
         return System.getProperty("user.home") + path.substring(1);
      }
      return path;
   }

   public static Resource sanitize(Resource resource) {
      if (resource instanceof FileResource) {
         File file = ((FileResource) resource).getFile();
         if (file.getPath().startsWith("~/")) {
            return new FileResource(System.getProperty("user.home") + file.getPath().substring(1));
         }
      }
      return resource;
   }

   /**
    * Returns whether this JVM has a controlling terminal (stdin and stdout both attached to a TTY).
    * Processes started in CI, containers, as services, or with piped input have none.
    * <p>
    * Commands deciding whether to prompt should call
    * {@link io.hyperfoil.cli.context.HyperfoilCliContext#canPromptUser()} instead: that is a
    * decision per session, and a session whose user is remote (e.g. the web console) can
    * prompt even when this JVM has no terminal.
    * <p>
    * JDK 22 to 24 can return a non-null console even when the streams are piped, and only
    * Console#isTerminal() tells them apart. That method does not exist on Java 21, where
    * Hyperfoil compiles, so it is looked up reflectively: without it, a non-null console
    * is taken as a terminal.
    */
   public static boolean hasControllingTerminal() {
      Console console = System.console();
      if (console == null) {
         return false;
      }
      if (IS_TERMINAL_FUNCTION == null) {
         return true;
      }
      try {
         return (boolean) IS_TERMINAL_FUNCTION.invokeExact(console);
      } catch (Throwable t) {
         return true;
      }
   }

   // Package-private for the test: a typo in the name or MethodType would silently
   // disable the isTerminal() call and fall back to treating any console as a terminal.
   static MethodHandle findIsTerminal() {
      try {
         return MethodHandles.publicLookup().findVirtual(
               Console.class, "isTerminal", MethodType.methodType(boolean.class));
      } catch (NoSuchMethodException | IllegalAccessException e) {
         return null;
      }
   }

   public static boolean isPortListening(String hostname, int port) {
      try (ServerSocket serverSocket = new ServerSocket()) {
         serverSocket.setReuseAddress(false);
         serverSocket.bind(new InetSocketAddress(InetAddress.getByName(hostname), port), 1);
         return false;
      } catch (Exception ex) {
         return true;
      }
   }

   public static String fromCommand(String... command) {
      String result = null;
      try {
         Process process = new ProcessBuilder(command).start();
         try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            result = reader.readLine();
         }
         process.destroy();
      } catch (IOException e) {
         // ignore error
      }
      return result;
   }

   public static void execProcess(HyperfoilCommandInvocation invocation, boolean expectNewWindow, String command,
         String... params) throws IOException {
      Process process = null;
      try {
         if (expectNewWindow) {
            invocation.println("Press Ctrl+C when done...");
         }
         ArrayList<String> cmdline = new ArrayList<>();
         cmdline.addAll(Arrays.asList(command.split("[\t \n]+", 0)));
         cmdline.addAll(Arrays.asList(params));
         process = new ProcessBuilder(cmdline.toArray(new String[0])).inheritIO().start();
         process.waitFor();
      } catch (InterruptedException e) {
         process.destroy();
      }
   }

   public static Map<String, Stream<Map.Entry<String, Client.MinMax>>> toMapOfStreams(
         Map<String, Map<String, Client.MinMax>> stats) {
      return stats.entrySet().stream()
            .collect(Collectors.toMap(Map.Entry::getKey, CliUtil::sortedEntries, throwingMerger(), TreeMap::new));
   }

   private static Stream<Map.Entry<String, Client.MinMax>> sortedEntries(Map.Entry<String, Map<String, Client.MinMax>> e) {
      return e.getValue().entrySet().stream().sorted(Map.Entry.comparingByKey());
   }

   private static BinaryOperator<Stream<Map.Entry<String, Client.MinMax>>> throwingMerger() {
      return (u, v) -> {
         throw new IllegalStateException();
      };
   }

   public static Path getLocalFileForUpload(HyperfoilCommandInvocation invocation, String file)
         throws InterruptedException, CommandException {
      File ff = new File(file);
      if (ff.exists()) {
         if (!ff.canRead()) {
            return askForFile(invocation, "File " + file + " cannot be read, provide another path or leave empty to skip: ",
                  file);
         } else {
            String answer = invocation.ask("Upload file " + file + "? [y/N] ");
            switch (answer.trim().toLowerCase()) {
               case "y":
               case "yes":
                  return ff.toPath();
               default:
                  return null;
            }
         }
      } else if (!ff.isAbsolute()) {
         return askForFile(invocation,
               "Non-absolute path " + file + ", provide absolute path or leave empty to skip: ", file);
      } else {
         invocation.println("Ignoring file " + file + " as it doesn't exist on local file system.");
      }
      return null;
   }

   private static Path askForFile(HyperfoilCommandInvocation invocation, String prompt, String file)
         throws InterruptedException, CommandException {
      File ff;
      for (;;) {
         String path = invocation.ask(prompt).trim();
         if (path.isEmpty()) {
            invocation.println("Ignoring file " + file + ".");
            return null;
         }
         ff = new File(path);
         if (!ff.exists()) {
            prompt = "Invalid path " + path + ", retry or leave empty to skip: ";
         } else if (!ff.canRead()) {
            prompt = "Cannot read file " + path + ", retry or leave empty to skip: ";
         } else {
            return ff.toPath();
         }
      }
   }
}
