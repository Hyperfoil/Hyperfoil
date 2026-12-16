package io.hyperfoil.benchmark.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.aesh.command.CommandNotFoundException;
import org.aesh.command.CommandResult;
import org.aesh.command.container.CommandContainer;
import org.aesh.command.impl.internal.ProcessedCommand;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.hyperfoil.api.statistics.StatisticsSummary;
import io.hyperfoil.benchmark.BaseWrkBenchmarkTest;
import io.hyperfoil.benchmark.OutputValidation;
import io.hyperfoil.cli.commands.Wrk;
import io.hyperfoil.cli.commands.Wrk2;
import io.hyperfoil.cli.commands.WrkAbstract;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.hyperfoil.controller.model.RequestStats;

@Tag("io.hyperfoil.test.Benchmark")
// If you need to debug use "-Dio.hyperfoil.controller.log.level=debug" VM option and read the file target/hyperfoil/hyperfoil.local.log
public class WrkTest extends BaseWrkBenchmarkTest {

   @Test
   public void testWrk() {
      Wrk cmd = new Wrk();
      int result = cmd.exec(new String[] { "-c", "10", "-d", "5s", "--latency", "--timeout", "1s",
            "localhost:" + httpServer.actualPort() + "/highway" });
      assertEquals(CommandResult.SUCCESS.getResultValue(), result);
   }

   @Test
   public void testWrkUnpredictable() {
      Wrk cmd = new Wrk();
      int result = cmd.exec(new String[] { "-c", "10", "-d", "5s", "--latency", "--timeout", "1s",
            "localhost:" + httpServer.actualPort() + "/unpredictable" });
      assertEquals(CommandResult.SUCCESS.getResultValue(), result);
   }

   @Test
   public void testFailFastWrk() {
      Wrk cmd = new Wrk();
      int result = cmd.exec(new String[] { "-c", "10", "-d", "5s", "--latency", "--timeout", "1s",
            "nonExistentHost:" + httpServer.actualPort() + "/unpredictable" });
      assertEquals(CommandResult.FAILURE.getResultValue(), result);
   }

   @Test
   public void testWrk2() {
      Wrk2 cmd = new Wrk2();
      int result = cmd.exec(new String[] { "-c", "10", "-d", "5s", "-R", "20", "--latency", "--timeout", "1s",
            "localhost:" + httpServer.actualPort() + "/highway" });
      assertEquals(CommandResult.SUCCESS.getResultValue(), result);
   }

   @Test
   public void testWrk2Unpredictable() {
      Wrk2 cmd = new Wrk2();
      int result = cmd.exec(new String[] { "-c", "10", "-d", "5s", "-R", "20", "--latency", "--timeout", "1s",
            "localhost:" + httpServer.actualPort() + "/unpredictable" });
      assertEquals(CommandResult.SUCCESS.getResultValue(), result);
   }

   @Test
   public void testWrkReportOutput(@TempDir Path tempDir) {
      testWrk2ReportExportOutput(tempDir, ".html");
   }

   @Test
   public void testWrkJsonOutput(@TempDir Path tempDir) throws Exception {
      Path jsonFile = testWrk2ReportExportOutput(tempDir, ".json");
      OutputValidation.validateJsonContent(jsonFile);
   }

   @Test
   public void testWrkCsvOutput(@TempDir Path tempDir) throws Exception {
      Path csvFile = testWrk2ReportExportOutput(tempDir, ".csv");
      OutputValidation.validateCsvZipContent(csvFile, tempDir);
   }

   @Test
   public void testWrkZipOutput(@TempDir Path tempDir) throws Exception {
      Path zipFile = testWrk2ReportExportOutput(tempDir, ".zip");
      OutputValidation.validateCsvZipContent(zipFile, tempDir);
   }

   @Test
   public void testWrk2OutputTwiceOverwritesExistingFile(@TempDir Path tempDir) throws Exception {
      byte[] marker = "stale report".getBytes(StandardCharsets.UTF_8);
      // Two wrk2 runs against the same --output file, e.g. a reused path in CI
      // without a terminal: the second run must overwrite the file.
      Path reportFile = tempDir.resolve("wrk2-report.html");
      Wrk2 first = new Wrk2();
      int firstResult = first.exec(new String[] { "-c", "10", "-d", "5s", "-R", "20", "--latency", "--timeout", "1s",
            "--output", reportFile.toString(), "localhost:" + httpServer.actualPort() + "/unpredictable" });
      assertEquals(CommandResult.SUCCESS.getResultValue(), firstResult, "First wrk2 run should succeed.");
      assertTrue(reportFile.toFile().exists(), "First wrk2 run should write the report.");

      Files.write(reportFile, marker);

      Wrk2 second = new Wrk2();
      int secondResult = second.exec(new String[] { "-c", "10", "-d", "5s", "-R", "20", "--latency", "--timeout", "1s",
            "--output", reportFile.toString(), "localhost:" + httpServer.actualPort() + "/unpredictable" });
      assertEquals(CommandResult.SUCCESS.getResultValue(), secondResult, "Second wrk2 run should succeed.");
      assertFalse(Arrays.equals(marker, Files.readAllBytes(reportFile)),
            "Second wrk2 run against the same --output file must overwrite it.");
   }

   @Test
   public void testWrk2FailsWhenOutputFileCannotBeWritten(@TempDir Path tempDir) {
      // the parent directory does not exist, so writing the statistics fails
      // and wrk2 must report it with a non-zero exit status
      Path resultFile = tempDir.resolve("missing").resolve("result.json");

      int result = new Wrk2().exec(new String[] { "-c", "10", "-d", "5s", "-R", "20", "--latency", "--timeout", "1s",
            "--output", resultFile.toString(), "localhost:" + httpServer.actualPort() + "/unpredictable" });

      assertEquals(CommandResult.FAILURE.getResultValue(), result,
            "wrk2 must fail when the --output file cannot be written.");
   }

   private Path testWrk2ReportExportOutput(@TempDir Path tempDir, String extension) {
      Path reportFile = tempDir.resolve(UUID.randomUUID() + extension);
      assertFalse(reportFile.toFile().exists());
      Wrk2 cmd = new Wrk2();
      int result = cmd.exec(new String[] { "-c", "10", "-d", "5s", "-R", "20", "--latency", "--timeout", "1s", "--output",
            reportFile.toString(), "localhost:" + httpServer.actualPort() + "/unpredictable" });
      assertEquals(CommandResult.SUCCESS.getResultValue(), result, "Wrk2 command should succeed.");
      if (".csv".equals(extension)) {
         reportFile = Path.of(reportFile.toString().replace(".csv", ".zip"));
         assertTrue(reportFile.toString().endsWith(".zip"));
      }
      assertTrue(reportFile.toFile().exists(), "Expected " + extension + " report file to be created at: " + reportFile);
      return reportFile;
   }

   @Test
   public void testWrkStats() throws CommandNotFoundException {
      Wrk2 cmd = new Wrk2();
      int result = cmd.exec(new String[] { "-c", "10", "-d", "10s", "-R", "1", "--latency", "--timeout", "2s",
            "localhost:" + httpServer.actualPort() + "/1s" });

      // Due to the nature of instances being created in runtime the only way to retrieve is by using the commandRegistry
      CommandContainer<HyperfoilCommandInvocation> commandContainer = cmd.getCommandRegistry().getCommand("wrk2", null);
      ProcessedCommand processedCommand = commandContainer.getParser().getProcessedCommand();
      Wrk2.Wrk2Command wrk2Command = (Wrk2.Wrk2Command) processedCommand.getCommand();
      WrkAbstract.WrkCommandResult wrkCommandResult = wrk2Command.getWrkCommandResult();

      // assert
      assertEquals(CommandResult.SUCCESS.getResultValue(), result);
      assertFalse(wrkCommandResult.getRequestStatisticsResponse().statistics.isEmpty());
      for (RequestStats requestStats : wrkCommandResult.getRequestStatisticsResponse().statistics) {
         assertTrue(requestStats.failedSLAs.isEmpty());
      }
   }

   @Test
   public void testWrk2CalibrationDoesNotCancelTestPhase() throws CommandNotFoundException {
      Wrk2 cmd = new Wrk2();
      int result = cmd.exec(new String[] { "-c", "10", "-d", "5s", "-R", "60000", "--latency", "--timeout", "1s",
            "localhost:" + httpServer.actualPort() + "/highway" });

      CommandContainer<HyperfoilCommandInvocation> commandContainer = cmd.getCommandRegistry().getCommand("wrk2", null);
      ProcessedCommand processedCommand = commandContainer.getParser().getProcessedCommand();
      Wrk2.Wrk2Command wrk2Command = (Wrk2.Wrk2Command) processedCommand.getCommand();
      WrkAbstract.WrkCommandResult wrkCommandResult = wrk2Command.getWrkCommandResult();

      assertEquals(CommandResult.SUCCESS.getResultValue(), result,
            "wrk2 should succeed even when calibration SLA fails — wrk2 does not enforce SLA");
      assertFalse(wrkCommandResult.getRequestStatisticsResponse().statistics.isEmpty());
      boolean testPhaseFound = wrkCommandResult.getRequestStatisticsResponse().statistics.stream()
            .anyMatch(rs -> "test".equals(rs.phase));
      assertTrue(testPhaseFound,
            "Test phase must have statistics even when calibration fails SLA validation");
   }

   @Test
   public void testWrk2HighLoad() throws CommandNotFoundException {
      Wrk2 cmd = new Wrk2();
      int result = cmd.exec(new String[] { "-c", "10", "-d", "5s", "-R", "20000", "--latency", "--timeout", "1s",
            "localhost:" + httpServer.actualPort() + "/unpredictable" });

      // Due to the nature of instances being created in runtime the only way to retrieve is by using the commandRegistry
      CommandContainer<HyperfoilCommandInvocation> commandContainer = cmd.getCommandRegistry().getCommand("wrk2", null);
      ProcessedCommand processedCommand = commandContainer.getParser().getProcessedCommand();
      Wrk2.Wrk2Command wrk2Command = (Wrk2.Wrk2Command) processedCommand.getCommand();
      WrkAbstract.WrkCommandResult wrkCommandResult = wrk2Command.getWrkCommandResult();

      assertEquals(CommandResult.SUCCESS.getResultValue(), result);
      assertFalse(wrkCommandResult.getRequestStatisticsResponse().statistics.isEmpty());

      boolean failedSLA = false;
      for (RequestStats requestStats : wrkCommandResult.getRequestStatisticsResponse().statistics) {
         failedSLA = !requestStats.failedSLAs.isEmpty();
         if (failedSLA) {
            break;
         }
      }
      // we are expecting at least one failed SLA because of the high rate
      assertTrue(failedSLA);
   }

   @Test
   public void testWrk2ReqSec() throws CommandNotFoundException {
      int seconds = 5;
      Wrk2 cmd = new Wrk2();
      int result = cmd.exec(new String[] { "-t", "1", "-c", "5", "-d", seconds + "s", "-R", "1000", "--timeout", "1s",
            "localhost:" + httpServer.actualPort() + "/50ms" });

      CommandContainer<HyperfoilCommandInvocation> commandContainer = cmd.getCommandRegistry().getCommand("wrk2", null);
      ProcessedCommand processedCommand = commandContainer.getParser().getProcessedCommand();
      Wrk2.Wrk2Command wrk2Command = (Wrk2.Wrk2Command) processedCommand.getCommand();
      WrkAbstract.WrkCommandResult wrkCommandResult = wrk2Command.getWrkCommandResult();

      assertEquals(CommandResult.SUCCESS.getResultValue(), result);
      List<StatisticsSummary> series = wrkCommandResult.getSeries();
      assertNotNull(series, "Series list should not be null");
      int size = series.size();
      assertTrue(size >= (seconds - 1) && size <= (seconds + 1), "Expected ~" + seconds + " buckets, but got: " + size);
   }

}
