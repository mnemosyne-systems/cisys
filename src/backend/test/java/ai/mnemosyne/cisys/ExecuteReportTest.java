/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExecuteReportTest {
  private static ExecuteReport running(String script) {
    return new ExecuteReport() {
      @Override
      public String type() {
        return "test";
      }

      @Override
      protected List<String> command(Context context) {
        return List.of("sh", "-c", script);
      }

      @Override
      int timeoutSeconds() {
        return 1;
      }
    };
  }

  private static ReportType.Context context(Path checkout) {
    return new ReportType.Context(checkout, null, Map.of());
  }

  @Test
  void aProgramThatPrintsNothingAndNeverEndsTimesOut(@TempDir Path checkout) {
    assertTimeoutPreemptively(
        Duration.ofSeconds(15),
        () -> assertThrows(IOException.class, () -> running("sleep 30").run(context(checkout))));
  }

  @Test
  void theProgramDoesNotGetTheServersSecrets(@TempDir Path checkout) throws Exception {
    // Set by surefire in pom.xml.
    assertEquals("leaked", System.getenv("CISYS_TEST_SECRET"));
    String seen = running("echo \"${CISYS_TEST_SECRET-unset}\"").run(context(checkout)).content();
    assertEquals("unset\n", seen);
  }

  @Test
  void theProgramGetsThePath(@TempDir Path checkout) throws Exception {
    assertEquals(
        System.getenv("PATH") + "\n", running("echo \"$PATH\"").run(context(checkout)).content());
  }

  @Test
  void aProgramThatPrintsAndEndsIsKept(@TempDir Path checkout) throws Exception {
    ReportType.Report report = running("echo hi").run(context(checkout));
    assertEquals("hi\n", report.content());
    assertEquals(0, report.exitCode());
  }

  @Test
  void aProgramThatFailsWithOutputIsKept(@TempDir Path checkout) throws Exception {
    ReportType.Report report = running("printf '## Review\\n'; exit 2").run(context(checkout));
    assertEquals("## Review\n", report.content());
    assertEquals(2, report.exitCode());
  }

  @Test
  void aProgramThatFailsWithoutOutputIsAnError(@TempDir Path checkout) {
    assertThrows(IOException.class, () -> running("exit 2").run(context(checkout)));
  }

  @Test
  void aProgramThatFailsWithOnlyStderrIsAnError(@TempDir Path checkout) {
    assertThrows(IOException.class, () -> running("echo no >&2; exit 3").run(context(checkout)));
  }

  @Test
  void theOutputIsCapped(@TempDir Path checkout) throws Exception {
    ReportType.Report report =
        running("dd if=/dev/zero bs=1024 count=1025 2>/dev/null | tr '\\0' x")
            .run(context(checkout));
    assertEquals(1024 * 1024, report.content().length());
    assertEquals(0, report.exitCode());
  }
}
