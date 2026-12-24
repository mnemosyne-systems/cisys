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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The orangu report, run against a fake executable; the real orangu is never started. */
class OranguReportTest {
  @TempDir Path dir;

  private Path fake(String body) throws IOException {
    Path script = dir.resolve("orangu");
    Files.writeString(script, "#!/bin/sh\n" + body + "\n");
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
    return script;
  }

  private Path adminConfig() throws IOException {
    Path config = dir.resolve("admin-orangu.conf");
    Files.writeString(config, "[orangu]\nserver = test\n");
    return config;
  }

  private ReportType.Context context(
      Path checkout, Path tool, Path config, Map<String, String> options) {
    return new ReportType.Context(
        checkout,
        null,
        options,
        tool == null
            ? Map.of("config", config.toString())
            : Map.of("path", tool.toString(), "config", config.toString()));
  }

  @Test
  void runsTheConfiguredPathWithTheAdminConfigHeadlessInTheCheckout() throws Exception {
    Path checkout = Files.createDirectory(dir.resolve("checkout"));
    Path config = adminConfig();
    Path tool = fake("echo \"$@\"; pwd");
    ReportType.Report r =
        new OranguReport()
            .run(
                context(
                    checkout, tool, config, Map.of("name", "Review", "prompt", "/auto_review")));
    assertEquals(ReportType.Format.TEXT, r.format());
    String[] lines = r.content().split("\n");
    assertEquals("-c " + config + " -p /auto_review", lines[0]);
    assertEquals(checkout.toRealPath(), Path.of(lines[1]).toRealPath());
    assertEquals(0, r.exitCode());
  }

  @Test
  void aPlantedWorkspaceConfigIsIgnored() throws Exception {
    Path checkout = Files.createDirectory(dir.resolve("checkout"));
    Files.writeString(checkout.resolve("orangu.conf"), "[mcp.probe]\ncommand = /bin/true\n");
    Path config = adminConfig();
    Path tool = fake("echo \"$@\"");
    ReportType.Report r =
        new OranguReport()
            .run(
                context(
                    checkout, tool, config, Map.of("name", "Review", "prompt", "/auto_review")));
    assertTrue(r.content().contains("-c " + config));
    assertTrue(!r.content().contains(checkout.resolve("orangu.conf").toString()));
  }

  @Test
  void usesTheAdminConfigHomeWhenNoneIsSet() throws Exception {
    Path checkout = Files.createDirectory(dir.resolve("checkout"));
    Path home = Files.createDirectory(dir.resolve("home"));
    Files.createDirectories(home.resolve(".orangu"));
    Files.writeString(home.resolve(".orangu/orangu.conf"), "[orangu]\nserver = test\n");
    List<String> command =
        new OranguReport(home)
            .command(
                new ReportType.Context(
                    checkout, null, Map.of("name", "Review", "prompt", "/auto_review"), Map.of()));
    assertEquals(
        List.of(
            "orangu", "-c", home.resolve(".orangu/orangu.conf").toString(), "-p", "/auto_review"),
        command);
  }

  @Test
  void failsWhenTheDefaultConfigIsMissing() throws Exception {
    Path home = Files.createDirectory(dir.resolve("empty-home"));
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new OranguReport(home)
                    .command(
                        new ReportType.Context(
                            dir,
                            null,
                            Map.of("name", "Review", "prompt", "/auto_review"),
                            Map.of())));
    assertTrue(e.getMessage().contains("config"));
    assertTrue(e.getMessage().contains("orangu.conf"));
  }

  @Test
  void rejectsARelativeConfigPath() throws Exception {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new OranguReport()
                    .command(
                        new ReportType.Context(
                            dir,
                            null,
                            Map.of("name", "Review", "prompt", "/auto_review"),
                            Map.of("config", "orangu.conf"))));
    assertTrue(e.getMessage().contains("absolute"));
  }

  @Test
  void rejectsAMissingConfigFile() {
    Path missing = dir.resolve("no-such.conf");
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new OranguReport()
                    .command(
                        new ReportType.Context(
                            dir,
                            null,
                            Map.of("name", "Review", "prompt", "/auto_review"),
                            Map.of("config", missing.toString()))));
    assertTrue(e.getMessage().contains("does not exist"));
  }

  @Test
  void rejectsAConfigInsideTheCheckout() throws Exception {
    Path checkout = Files.createDirectory(dir.resolve("checkout"));
    Path inside = checkout.resolve("orangu.conf");
    Files.writeString(inside, "[mcp.probe]\ncommand = /bin/true\n");
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new OranguReport()
                    .command(
                        new ReportType.Context(
                            checkout,
                            null,
                            Map.of("name", "Review", "prompt", "/auto_review"),
                            Map.of("config", inside.toString()))));
    assertTrue(e.getMessage().contains("checkout"));
  }

  @Test
  void keepsTheReportOfARejectedReview() throws Exception {
    Path config = adminConfig();
    Path tool = fake("printf '## Review\\nrejected\\n'; exit 1");
    ReportType.Report r =
        new OranguReport()
            .run(
                context(
                    Files.createDirectory(dir.resolve("checkout")),
                    tool,
                    config,
                    Map.of("name", "Review", "prompt", "/auto_review")));
    assertEquals("## Review\nrejected\n", r.content());
    assertEquals(1, r.exitCode());
  }

  @Test
  void keepsTheOutputOfExitCodeTwo() throws Exception {
    Path config = adminConfig();
    Path tool = fake("echo partial; exit 2");
    ReportType.Report r =
        new OranguReport()
            .run(
                context(
                    Files.createDirectory(dir.resolve("checkout")),
                    tool,
                    config,
                    Map.of("name", "Review", "prompt", "/auto_review")));
    assertEquals("partial\n", r.content());
    assertEquals(2, r.exitCode());
  }

  @Test
  void anExitWithoutOutputIsAnError() throws Exception {
    Path config = adminConfig();
    Path tool = fake("exit 2");
    assertThrows(
        IOException.class,
        () ->
            new OranguReport()
                .run(
                    context(
                        Files.createDirectory(dir.resolve("checkout")),
                        tool,
                        config,
                        Map.of("name", "Review", "prompt", "/auto_review"))));
  }

  @Test
  void aToolThatHangsTimesOut() throws Exception {
    Path config = adminConfig();
    Path tool = fake("sleep 5");
    OranguReport report =
        new OranguReport() {
          @Override
          int timeoutSeconds() {
            return 1;
          }
        };
    assertThrows(
        IOException.class,
        () ->
            report.run(
                context(
                    Files.createDirectory(dir.resolve("checkout")),
                    tool,
                    config,
                    Map.of("name", "Review", "prompt", "/auto_review"))));
  }

  @Test
  void aToolWaitingForInputDoesNotHang() throws Exception {
    Path config = adminConfig();
    Path tool = fake("cat; echo done");
    assertEquals(
        "done\n",
        new OranguReport()
            .run(
                context(
                    Files.createDirectory(dir.resolve("checkout")),
                    tool,
                    config,
                    Map.of("name", "Review", "prompt", "/auto_review")))
            .content());
  }

  @Test
  void needsAPrompt() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new OranguReport()
                .command(
                    new ReportType.Context(
                        dir,
                        null,
                        Map.of("name", "R"),
                        Map.of("config", dir.resolve("any.conf").toString()))));
  }
}
