package io.hyperfoil.core.parser;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Collections;

import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.BenchmarkSource;
import io.hyperfoil.core.test.TestUtil;

public class BenchmarkParserTest {
   private static final String MALFORMED_YAML = """
         name: invalid
         reader:
           message: Streaming response received, size: ${response.length()}
         """;

   @Test
   public void createSourceWrapsYamlSyntaxErrors() {
      assertThatThrownBy(() -> BenchmarkParser.instance().createSource(MALFORMED_YAML, TestUtil.benchmarkData()))
            .isInstanceOf(ParserException.class)
            .hasMessageContaining("YAML is malformed at line 3, column 45")
            .hasMessageContaining("mapping values are not allowed here");
   }

   @Test
   public void createSourceWrapsYamlScannerErrors() {
      String yaml = "name: invalid\n\treader: x\n";

      assertThatThrownBy(() -> BenchmarkParser.instance().createSource(yaml, TestUtil.benchmarkData()))
            .isInstanceOf(ParserException.class)
            .hasMessageContaining("YAML is malformed at line 2, column 1")
            .hasMessageContaining("found character");
   }

   @Test
   public void buildBenchmarkWrapsYamlSyntaxErrors() {
      BenchmarkSource source = new BenchmarkSource("invalid", "name: foo: bar\n", TestUtil.benchmarkData(),
            Collections.emptyMap());

      assertThatThrownBy(() -> BenchmarkParser.instance().buildBenchmark(source, Collections.emptyMap()))
            .isInstanceOf(ParserException.class)
            .hasMessageContaining("YAML is malformed at line 1, column 10")
            .hasMessageContaining("mapping values are not allowed here");
   }
}
