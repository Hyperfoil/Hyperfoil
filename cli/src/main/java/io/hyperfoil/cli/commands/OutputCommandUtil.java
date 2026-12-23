package io.hyperfoil.cli.commands;

import java.nio.file.Files;
import java.nio.file.Path;

import org.aesh.command.CommandException;
import org.aesh.command.CommandResult;

import io.hyperfoil.cli.context.HyperfoilCommandInvocation;

public class OutputCommandUtil {

   public static CommandResult executeOutputCommand(HyperfoilCommandInvocation invocation, String output, boolean assumeYes)
         throws CommandException {
      if (output == null || output.isBlank()) {
         throw new CommandException("Output destination must not be empty");
      }
      // Without a promptable user (CI, piped input) the commands must not block on the
      // overwrite question: assume yes.
      boolean effectiveAssumeYes = assumeYes || !invocation.context().canPromptUser();
      Path outputPath = Path.of(output);
      // Extension comes from the file name only, so dots in directory names don't count.
      // getFileName() is null for a root path (e.g. "/"), which has no file name to parse.
      Path fileNamePath = outputPath.getFileName();
      String fileName = fileNamePath == null ? "" : fileNamePath.toString();
      int dotIndex = fileName.lastIndexOf('.');
      // A directory or an extensionless name falls back to an HTML report, like on master.
      String extension = (dotIndex < 0 || Files.isDirectory(outputPath)) ? "html" : fileName.substring(dotIndex + 1);
      // Any extension that isn't a recognized export format also falls back to HTML,
      // instead of forwarding it to export and failing with "Unknown format".
      if (!"html".equalsIgnoreCase(extension) && !"json".equalsIgnoreCase(extension)
            && !"csv".equalsIgnoreCase(extension) && !"zip".equalsIgnoreCase(extension)) {
         extension = "html";
      }
      // the report and export commands are invoked directly, not through a command
      // line, so the destination does not need escaping (e.g. spaces) and the
      // result is not swallowed
      if ("html".equalsIgnoreCase(extension)) {
         Report reportCommand = new Report();
         reportCommand.destination = output;
         reportCommand.assumeYes = effectiveAssumeYes;
         reportCommand.silent = true;
         return reportCommand.execute(invocation);
      }
      String destination = output;
      if ("zip".equalsIgnoreCase(extension)) {
         extension = "csv";
      } else if ("csv".equalsIgnoreCase(extension)) {
         // CSV export is actually a zip archive, save it with the correct extension.
         destination = destination.substring(0, destination.length() - extension.length()) + "zip";
      }
      Export exportCommand = new Export();
      exportCommand.format = extension.toUpperCase();
      exportCommand.destination = destination;
      exportCommand.assumeYes = effectiveAssumeYes;
      try {
         return exportCommand.execute(invocation);
      } catch (InterruptedException e) {
         Thread.currentThread().interrupt();
         throw new CommandException("Interrupted while exporting run statistics", e);
      }
   }
}
