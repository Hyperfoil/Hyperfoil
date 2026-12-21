package io.hyperfoil.webcli;

import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;

import io.hyperfoil.cli.commands.BaseExportCommand;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.hyperfoil.controller.Client;

@CommandDefinition(name = "export", description = "Export run statistics.")
public class WebExport extends BaseExportCommand {
   @Override
   protected CommandResult export(HyperfoilCommandInvocation invocation, Client.RunRef runRef, String defaultFilename) {
      invocation.println("Sending exported statistics...");
      invocation.println("__HYPERFOIL_DOWNLOAD_MAGIC__ /run/" + runRef.id() + "/stats/all/"
            + format.toLowerCase() + " " + defaultFilename);
      return CommandResult.SUCCESS;
   }
}
