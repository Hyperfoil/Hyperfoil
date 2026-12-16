package io.hyperfoil.cli.commands;

import java.nio.file.Path;
import java.util.List;

import org.aesh.command.Command;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandException;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Option;

import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.hyperfoil.controller.Client;
import io.hyperfoil.controller.model.RequestStatisticsResponse;
import io.hyperfoil.internal.Controller;

public class LoadAndRun extends BaseStandaloneCommand {

   private static final String CMD = "run";

   public static void main(String[] args) {
      System.exit(run(args));
   }

   /**
    * Runs the standalone command and returns the process exit status.
    */
   public static int run(String[] args) {
      return new LoadAndRun().exec(args);
   }

   @Override
   protected Command<HyperfoilCommandInvocation> getCommand() {
      return new LoadAndRunCommand();
   }

   @Override
   protected List<Class<? extends Command<HyperfoilCommandInvocation>>> getDependencyCommands() {
      // report/export are invoked directly, not through the command registry
      return List.of(Upload.class, Wait.class, Stats.class);
   }

   @Override
   protected String getCommandName() {
      return CMD;
   }

   @Override
   protected boolean startLocalBeforeCommand() {
      // the controller is started by the command itself: whether it has to be clustered depends on
      // --clustered and on the benchmark, and both are known only after the command line is parsed
      return false;
   }

   @CommandDefinition(name = "run", description = "Load and start a benchmark on Hyperfoil controller server, the argument can be the benchmark definition directly.")
   public static class LoadAndRunCommand extends io.hyperfoil.cli.commands.Run {

      @Option(name = "output", shortName = 'o', description = "Output destination path for the statistics (format detected from file extension: .html, .json, or .csv/.zip; CSV output is always packaged inside a .zip archive)")
      private String output;

      @Option(name = "clustered", description = "Start the local controller in clustered mode. Inferred automatically when the benchmark declares agents.", hasValue = false)
      private boolean clustered;

      @Option(name = "print-stack-trace", hasValue = false)
      public boolean printStackTrace;

      @Option(name = "fail-on-errors", description = "Fail when the run has runtime, validation, or SLA errors; warmup phases are ignored", hasValue = false)
      private boolean failOnErrors;

      @Option(shortName = 'y', description = "Assume yes for all interactive questions (e.g. overwriting an existing output file).", hasValue = false)
      private boolean assumeYes;

      @Override
      protected void setup(HyperfoilCommandInvocation invocation) throws CommandException {
         // if benchmarkFile is provided load the benchmark as first step and fail fast if something went wrong
         if (benchmark == null || benchmark.isBlank()) {
            throw new CommandException("No benchmark file specified");
         }
         startLocalController(invocation);
         invocation.executeSwitchable("upload " + (printStackTrace ? "--print-stack-trace " : "") + benchmark);
         // once used, reset it as it needs to be populated by the actual benchmark name
         benchmark = null;
      }

      private void startLocalController(HyperfoilCommandInvocation invocation) throws CommandException {
         boolean clusteredRun = clustered;
         if (!clusteredRun && ClusteredDetector.hasAgents(benchmark, getParams(invocation))) {
            // the benchmark declares agents: the local controller must be able to deploy them
            clusteredRun = true;
            invocation.println("Benchmark declares agents, starting the local controller in clustered mode.");
         }
         invocation.executeSwitchable(BaseStandaloneCommand.START_LOCAL + (clusteredRun ? " --clustered" : ""));
      }

      @Override
      protected CommandResult monitor(HyperfoilCommandInvocation invocation) throws CommandException {
         invocation.executeSwitchable("wait");
         invocation.executeSwitchable("stats -t");
         CommandResult result = CommandResult.SUCCESS;
         if (output != null && !output.isBlank()) {
            result = OutputCommandUtil.executeOutputCommand(invocation, output, assumeYes);
         } else {
            invocation.println(
                  "Run files are in " + runDir(invocation) + ". Use --output to save an HTML, JSON, or CSV report.");
         }
         if (failOnErrors) {
            Client.RunRef runRef = invocation.context().serverRun();
            if (hasErrors(runRef.get(), runRef.statsTotal())) {
               invocation.error("Run " + runRef.id() + " completed with errors");
               result = CommandResult.FAILURE;
            }
         }
         return result;
      }

      private String runDir(HyperfoilCommandInvocation invocation) {
         Client.RunRef runRef = invocation.context().serverRun();
         Path runDir = Controller.RUN_DIR;
         return (runRef == null ? runDir : runDir.resolve(runRef.id())).toString();
      }

      static boolean hasErrors(io.hyperfoil.controller.model.Run run, RequestStatisticsResponse stats) {
         return run.cancelled || !run.completed || !run.errors.isEmpty() || run.phases.stream().anyMatch(phase -> phase.failed)
               || stats.statistics.stream().filter(s -> !s.isWarmup).anyMatch(stat -> !stat.failedSLAs.isEmpty()
                     || stat.summary.invalid > 0 || stat.summary.requestTimeouts > 0 || stat.summary.connectionErrors > 0
                     || stat.summary.internalErrors > 0);
      }
   }
}
