package io.hyperfoil.benchmark.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

import org.aesh.command.CommandResult;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.hyperfoil.benchmark.BaseBenchmarkTest;
import io.hyperfoil.benchmark.OutputValidation;
import io.hyperfoil.cli.commands.LoadAndRun;

@Tag("io.hyperfoil.test.Benchmark")
public class RunTest extends BaseBenchmarkTest {

   @Test
   public void testRunMain() {
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");
      int result = LoadAndRun.run(new String[] { "-PSERVER_PORT=" + httpServer.actualPort(), benchmark });
      assertEquals(CommandResult.SUCCESS.getResultValue(), result);
   }

   @Test
   public void testRun() {
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");
      LoadAndRun cmd = new LoadAndRun();
      int result = cmd.exec(new String[] { benchmark, "-PSERVER_PORT=" + httpServer.actualPort() });
      assertEquals(CommandResult.SUCCESS.getResultValue(), result);
   }

   @Test
   public void testRunMissingBenchmarkArg() {
      LoadAndRun cmd = new LoadAndRun();
      int result = cmd.exec(new String[] {});
      assertEquals(CommandResult.FAILURE.getResultValue(), result);
   }

   @Test
   public void testRunBenchmarkNotFound() {
      LoadAndRun cmd = new LoadAndRun();
      int result = cmd.exec(new String[] { "not-found.hf.yaml" });
      assertEquals(CommandResult.FAILURE.getResultValue(), result);
   }

   @Test
   public void testRunMalformedYaml(@TempDir Path tempDir) throws IOException {
      Path benchmarkFile = tempDir.resolve("malformed.hf.yaml");
      Files.writeString(benchmarkFile, """
            name: malformed
            reader:
              message: Streaming response received, size: ${response.length()}
            """);

      PrintStream originalOut = System.out;
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
      int result;
      try {
         result = new LoadAndRun().exec(new String[] { benchmarkFile.toString() });
      } finally {
         System.setOut(originalOut);
      }

      String console = output.toString(StandardCharsets.UTF_8);
      assertEquals(CommandResult.FAILURE.getResultValue(), result);
      assertTrue(console.contains("YAML is malformed at line 3, column 45"), console);
      assertTrue(console.contains("Failed to parse the benchmark."), console);
      assertFalse(console.contains("Unknown error"), console);
   }

   @Test
   public void testRunClusteredRejectsBenchmarkWithoutAgents() {
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");
      LoadAndRun cmd = new LoadAndRun();
      int result = cmd.exec(new String[] { "--clustered", benchmark, "-PSERVER_PORT=" + httpServer.actualPort() });
      assertEquals(CommandResult.FAILURE.getResultValue(), result);
   }

   @Test
   public void testRunFailsOnValidationErrorsOnlyWhenRequested(@TempDir Path tempDir)
         throws IOException {
      Path benchmarkFile = tempDir.resolve("invalid-response.hf.yaml");
      // the test server always responds with 200, so every response is invalid for this benchmark
      Files.writeString(benchmarkFile, """
            name: invalid-response
            http:
              protocol: http
              host: localhost
              port: !param SERVER_PORT
            phases:
            - test:
                atOnce:
                  users: 1
                  duration: 0s
                  scenario:
                    initialSequences:
                    - request:
                      - httpRequest:
                          GET: /foo
                          handler:
                            status:
                              range: 5xx
            """);
      String benchmark = benchmarkFile.toString();
      String port = "-PSERVER_PORT=" + httpServer.actualPort();
      Path resultFile = tempDir.resolve("failed-result.json");

      assertEquals(CommandResult.SUCCESS.getResultValue(),
            new LoadAndRun().exec(new String[] { port, benchmark }));
      assertEquals(CommandResult.FAILURE.getResultValue(),
            new LoadAndRun()
                  .exec(new String[] { "--fail-on-errors", "--output", resultFile.toString(), port, benchmark }));
      OutputValidation.validateJsonContent(resultFile);
   }

   @Test
   public void testRunHtmlOutput(@TempDir Path tempDir) {
      testRunReportExportOutput(tempDir, ".html");
   }

   @Test
   public void testRunHtmlOutputWithSpaceInName(@TempDir Path tempDir) throws IOException {
      // a space in the output path must not break the report command invocation
      Path reportFile = tempDir.resolve("result report.html");
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");

      int result = new LoadAndRun().exec(new String[] { benchmark, "-PSERVER_PORT=" + httpServer.actualPort(),
            "--output", reportFile.toString() });

      assertEquals(CommandResult.SUCCESS.getResultValue(), result, "Run command should succeed.");
      assertTrue(Files.isRegularFile(reportFile), "Expected HTML report to be created at: " + reportFile);
   }

   @Test
   public void testRunJsonOutput(@TempDir Path tempDir) throws Exception {
      Path jsonFile = testRunReportExportOutput(tempDir, ".json");
      OutputValidation.validateJsonContent(jsonFile);
   }

   @Test
   public void testRunJsonOutputWithSpaceInName(@TempDir Path tempDir) throws Exception {
      // a space in the output path must not break the export command invocation
      Path jsonFile = tempDir.resolve("result file.json");
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");

      int result = new LoadAndRun().exec(new String[] { benchmark, "-PSERVER_PORT=" + httpServer.actualPort(),
            "--output", jsonFile.toString() });

      assertEquals(CommandResult.SUCCESS.getResultValue(), result, "Run command should succeed.");
      OutputValidation.validateJsonContent(jsonFile);
   }

   @Test
   public void testRunFailsWhenOutputFileCannotBeWritten(@TempDir Path tempDir) {
      // the parent directory does not exist, so writing the statistics fails
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");
      Path resultFile = tempDir.resolve("missing").resolve("result.json");

      int result = new LoadAndRun().exec(new String[] { benchmark, "-PSERVER_PORT=" + httpServer.actualPort(),
            "--output", resultFile.toString() });

      assertEquals(CommandResult.FAILURE.getResultValue(), result);
   }

   @Test
   public void testRunFailsWhenHtmlReportCannotBeWritten(@TempDir Path tempDir) {
      // the parent directory does not exist, so writing the report fails
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");
      Path reportFile = tempDir.resolve("missing").resolve("report.html");

      int result = new LoadAndRun().exec(new String[] { benchmark, "-PSERVER_PORT=" + httpServer.actualPort(),
            "--output", reportFile.toString() });

      assertEquals(CommandResult.FAILURE.getResultValue(), result);
   }

   @Test
   public void testRunCsvOutput(@TempDir Path tempDir) throws Exception {
      Path csvFile = testRunReportExportOutput(tempDir, ".csv");
      assertTrue(csvFile.toString().endsWith(".zip"));
      OutputValidation.validateCsvZipContent(csvFile, tempDir);
   }

   @Test
   public void testRunZipOutput(@TempDir Path tempDir) throws Exception {
      Path zipFile = testRunReportExportOutput(tempDir, ".zip");
      OutputValidation.validateCsvZipContent(zipFile, tempDir);
   }

   @Test
   public void testRunOutputDirectoryGeneratesHtmlReport(@TempDir Path tempDir) throws IOException {
      // --output pointing at an existing directory (no extension) is documented usage:
      // it should write <runId>.html inside that directory, like the "report" command does.
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");
      LoadAndRun cmd = new LoadAndRun();
      int result = cmd.exec(new String[] { benchmark, "-PSERVER_PORT=" + httpServer.actualPort(), "--output",
            tempDir.toString() });
      assertEquals(CommandResult.SUCCESS.getResultValue(), result, "Run command should succeed.");

      try (var files = Files.list(tempDir)) {
         assertTrue(files.anyMatch(p -> p.toString().endsWith(".html")),
               "Expected an .html report to be created inside " + tempDir);
      }
   }

   @Test
   public void testRunOutputDirectoryWithDotInNameGeneratesHtmlReport(@TempDir Path tempDir) throws IOException {
      // A dot in the directory name (not the file name) must not be mistaken for an extension
      Path dir = tempDir.resolve("my.dir");
      Files.createDirectory(dir);
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");
      LoadAndRun cmd = new LoadAndRun();
      int result = cmd.exec(new String[] { benchmark, "-PSERVER_PORT=" + httpServer.actualPort(), "--output",
            dir.toString() });
      assertEquals(CommandResult.SUCCESS.getResultValue(), result, "Run command should succeed.");

      try (var files = Files.list(dir)) {
         assertTrue(files.anyMatch(p -> p.toString().endsWith(".html")),
               "Expected an .html report to be created inside " + dir);
      }
   }

   @Test
   public void testRunOutputWithUnrecognizedExtensionGeneratesHtmlReport(@TempDir Path tempDir) {
      // An extension that isn't .html/.json/.csv/.zip should fall back to HTML
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");
      Path outputFile = tempDir.resolve("report.txt");
      LoadAndRun cmd = new LoadAndRun();
      int result = cmd.exec(new String[] { benchmark, "-PSERVER_PORT=" + httpServer.actualPort(), "--output",
            outputFile.toString() });
      assertEquals(CommandResult.SUCCESS.getResultValue(), result, "Run command should succeed.");
      assertTrue(outputFile.toFile().exists(), "Expected HTML report to be created at: " + outputFile);
   }

   @Test
   public void testRunOutputWithoutExtensionGeneratesHtmlReport(@TempDir Path tempDir) {
      // --output pointing at a file name with no extension should fall back to HTML,
      // not fail with a confusing "Unknown format" error.
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");
      Path outputFile = tempDir.resolve("report");
      LoadAndRun cmd = new LoadAndRun();
      int result = cmd.exec(new String[] { benchmark, "-PSERVER_PORT=" + httpServer.actualPort(), "--output",
            outputFile.toString() });
      assertEquals(CommandResult.SUCCESS.getResultValue(), result, "Run command should succeed.");
      assertTrue(outputFile.toFile().exists(), "Expected HTML report to be created at: " + outputFile);
   }

   @Test
   public void testRunOutputTwiceOverwritesExistingFile(@TempDir Path tempDir) throws IOException {
      byte[] marker = "stale report".getBytes(StandardCharsets.UTF_8);
      // Two runs against the same --output file, e.g. a reused path in CI without a
      // terminal: the second run must overwrite the file, not keep the old content.
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");
      Path outputFile = tempDir.resolve("report.html");

      LoadAndRun first = new LoadAndRun();
      int firstResult = first.exec(new String[] { benchmark, "-PSERVER_PORT=" + httpServer.actualPort(), "--output",
            outputFile.toString() });
      assertEquals(CommandResult.SUCCESS.getResultValue(), firstResult, "First run should succeed.");
      assertTrue(outputFile.toFile().exists(), "First run should write the report.");

      Files.write(outputFile, marker);

      LoadAndRun second = new LoadAndRun();
      int secondResult = second.exec(new String[] { benchmark, "-PSERVER_PORT=" + httpServer.actualPort(), "--output",
            outputFile.toString() });
      assertEquals(CommandResult.SUCCESS.getResultValue(), secondResult, "Second run should succeed.");
      byte[] secondContent = Files.readAllBytes(outputFile);
      assertFalse(Arrays.equals(marker, secondContent),
            "Second run against the same --output file must overwrite it.");
      assertTrue(secondContent.length > marker.length, "The overwritten file must contain a report.");
   }

   private Path testRunReportExportOutput(@TempDir Path tempDir, String extension) {
      String benchmark = getBenchmarkPath("scenarios/httpRequestParameterized.hf.yaml");
      Path outputFile = tempDir.resolve(UUID.randomUUID() + extension);
      assertFalse(outputFile.toFile().exists());
      LoadAndRun cmd = new LoadAndRun();
      int result = cmd.exec(new String[] { benchmark, "-PSERVER_PORT=" + httpServer.actualPort(), "--output",
            outputFile.toString() });
      assertEquals(CommandResult.SUCCESS.getResultValue(), result, "Run command should succeed.");

      if (".csv".equals(extension)) {
         outputFile = Path.of(outputFile.toString().replace(".csv", ".zip"));
         assertTrue(outputFile.toString().endsWith(".zip"));
      }
      assertTrue(outputFile.toFile().exists(), "Expected " + extension + " output file to be created at: " + outputFile);
      return outputFile;
   }
}
