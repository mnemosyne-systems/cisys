/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Uploads the artifact archive the collect script wrote. An upload that fails or is rejected only
 * logs a line; it never changes the build result, so a build that passed but could not deliver its
 * artifacts still reports PASSED.
 */
final class AgentArtifacts implements BuildExecution.ArtifactCollector {
  private final AgentTransport transport;
  private final long buildId;
  private final String session;
  private final AgentCancellation cancellation;

  AgentArtifacts(AgentTransport transport, long buildId, String session) {
    this(transport, buildId, session, null);
  }

  AgentArtifacts(
      AgentTransport transport, long buildId, String session, AgentCancellation cancellation) {
    this.transport = transport;
    this.buildId = buildId;
    this.session = session;
    this.cancellation = cancellation;
  }

  @Override
  public void collect(Workflow workflow, Path artifactDir, Consumer<String> log) {
    Path archive = artifactDir.resolve(Workflow.ARTIFACT_ARCHIVE);
    if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try {
      AgentTransport.Artifacts stored =
          transport.uploadArtifacts(
              buildId,
              session,
              archive,
              workflow.allArtifacts(),
              cancellation == null ? () -> false : cancellation::isCancelled);
      for (String note : stored.notes()) {
        log.accept(note);
      }
      log.accept(
          "==> Artifacts: "
              + stored.files()
              + (stored.files() == 1 ? " file, " : " files, ")
              + String.format(java.util.Locale.ROOT, "%.1f", stored.bytes() / 1048576.0)
              + " MiB");
    } catch (Exception e) {
      if (e instanceof AgentTransport.Fatal && cancellation != null) {
        cancellation.requestCancel();
      }
      log.accept("==> Artifacts not uploaded (" + e.getClass().getSimpleName() + ")");
    } finally {
      try {
        Files.deleteIfExists(archive);
      } catch (Exception ignored) {
        // The workspace is disposable.
      }
    }
  }
}
