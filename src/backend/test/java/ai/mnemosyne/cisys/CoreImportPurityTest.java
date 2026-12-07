/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Keeps the classes that a future {@code cisys-build-core} module ({@code A2}) would move free of
 * server dependencies. When the physical move happens the same file is found under either the
 * current server tree or the new module root, so the guard survives.
 */
class CoreImportPurityTest {
  /** The A2 core classes. */
  private static final List<String> CORE =
      List.of(
          "LocalBuildExecutor",
          "BuildRuntime",
          "BuildExecution",
          "BuildJob",
          "BuildPolicy",
          "BuildOutcome",
          "BuildLog",
          "WorkspaceSource",
          "BuildProgress",
          "BuildCancellation",
          "Workflow",
          "ImageReference",
          "NetworkAllowlist",
          "EgressProxy",
          "RepositoryUrls",
          "Checkout",
          "SourceExtractor",
          "ArchiveWorkspaceSource",
          "AgentTransport",
          "AgentCredentials",
          "AgentLogUploader",
          "AgentLog",
          "AgentCancellation",
          "AgentArtifacts",
          "AgentFailurePolicy",
          "AgentJobExecutor",
          "AgentNetwork",
          "BuilderAgent",
          "HttpAgentTransport",
          "AgentMain");

  /** Everything a core class may import: the JDK, JGit and Jackson 3. */
  private static final List<String> ALLOWED =
      List.of(
          "java.",
          "javax.crypto.",
          "org.eclipse.jgit.",
          "org.apache.commons.compress.",
          "io.quarkus.runtime.annotations.",
          "tools.jackson.",
          "com.fasterxml.jackson.annotation.");

  @Test
  void coreClassesDoNotImportServerLibraries() throws IOException {
    List<String> violations = new ArrayList<>();
    List<Path> roots =
        Stream.of(
                Path.of("src/backend/main/java/ai/mnemosyne/cisys"),
                Path.of("cisys-build-core/src/main/java/ai/mnemosyne/cisys"))
            .filter(Files::isDirectory)
            .toList();
    assertTrue(!roots.isEmpty(), "no core source root found");
    for (String name : CORE) {
      for (Path root : roots) {
        Path source = root.resolve(name + ".java");
        if (!Files.isRegularFile(source)) {
          continue;
        }
        for (String line : Files.readAllLines(source, StandardCharsets.UTF_8)) {
          String trimmed = line.strip();
          if (!trimmed.startsWith("import ")) {
            continue;
          }
          String imported = trimmed.substring("import ".length()).replace(";", "").strip();
          if (imported.startsWith("static ")) {
            imported = imported.substring("static ".length()).strip();
          }
          boolean allowed = false;
          for (String prefix : ALLOWED) {
            if (imported.startsWith(prefix)) {
              allowed = true;
              break;
            }
          }
          if (!allowed && !imported.startsWith("ai.mnemosyne.cisys.")) {
            violations.add(source.getFileName() + " imports " + imported);
          }
        }
      }
    }
    assertTrue(violations.isEmpty(), "core classes must stay server-free: " + violations);
  }
}
