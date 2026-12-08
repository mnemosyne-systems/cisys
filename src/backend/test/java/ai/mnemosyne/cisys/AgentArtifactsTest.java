/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentArtifactsTest {
  @TempDir Path temp;

  @Test
  void anUploadFailureOnlyLogsAndNeverThrows() throws Exception {
    Path dir = Files.createDirectories(temp.resolve("artifacts"));
    Files.writeString(dir.resolve(Workflow.ARTIFACT_ARCHIVE), "tar");
    Workflow workflow =
        Workflow.parse(
            """
            name: t
            container: alpine:3.23
            jobs:
              - job: J
                steps:
                  - name: S
                    run: echo x
            artifacts:
              - name: Out
                path: out
            """);
    AtomicBoolean logged = new AtomicBoolean();
    AgentArtifacts artifacts =
        new AgentArtifacts(
            new AgentTransport() {
              @Override
              public ClaimResult claim(String s, int n, List<Long> r) {
                throw new UnsupportedOperationException();
              }

              @Override
              public Heartbeat heartbeat(String s, int n, List<Long> r) {
                throw new UnsupportedOperationException();
              }

              @Override
              public Source downloadSource(long id, Path target) {
                throw new UnsupportedOperationException();
              }

              @Override
              public void started(long id, String s) {
                throw new UnsupportedOperationException();
              }

              @Override
              public Lease lease(long id, String s) {
                throw new UnsupportedOperationException();
              }

              @Override
              public void complete(
                  long id, String s, String st, Integer e, String d, boolean t, String r, long b) {
                throw new UnsupportedOperationException();
              }

              @Override
              public long uploadLog(long id, String s, long o, String h, byte[] data) {
                throw new UnsupportedOperationException();
              }

              @Override
              public Artifacts uploadArtifacts(
                  long id, String s, Path archive, List<Workflow.Artifact> a) {
                throw new IllegalStateException("server rejected the upload");
              }
            },
            1,
            "session");

    artifacts.collect(workflow, dir, line -> logged.set(line.contains("not uploaded")));

    assertTrue(logged.get(), "the failure must be visible in the build log");
    assertTrue(Files.notExists(dir.resolve(Workflow.ARTIFACT_ARCHIVE)), "the archive is removed");
  }

  @Test
  void truncationNotesFromTheServerAppearInTheBuildLog() throws Exception {
    Path dir = Files.createDirectories(temp.resolve("artifacts-notes"));
    Files.writeString(dir.resolve(Workflow.ARTIFACT_ARCHIVE), "tar");
    Workflow workflow =
        Workflow.parse(
            """
            name: t
            container: alpine:3.23
            jobs:
              - job: J
                steps:
                  - name: S
                    run: echo x
            artifacts:
              - name: Out
                path: out
            """);
    java.util.List<String> lines = new java.util.ArrayList<>();
    AgentArtifacts artifacts =
        new AgentArtifacts(
            new AgentTransport() {
              @Override
              public ClaimResult claim(String s, int n, List<Long> r) {
                throw new UnsupportedOperationException();
              }

              @Override
              public Heartbeat heartbeat(String s, int n, List<Long> r) {
                throw new UnsupportedOperationException();
              }

              @Override
              public Source downloadSource(long id, Path target) {
                throw new UnsupportedOperationException();
              }

              @Override
              public void started(long id, String s) {
                throw new UnsupportedOperationException();
              }

              @Override
              public Lease lease(long id, String s) {
                throw new UnsupportedOperationException();
              }

              @Override
              public void complete(
                  long id, String s, String st, Integer e, String d, boolean t, String r, long b) {
                throw new UnsupportedOperationException();
              }

              @Override
              public long uploadLog(long id, String s, long o, String h, byte[] data) {
                throw new UnsupportedOperationException();
              }

              @Override
              public Artifacts uploadArtifacts(
                  long id, String s, Path archive, List<Workflow.Artifact> a) {
                return new Artifacts(2, 1048576, true, List.of("==> Artifacts truncated at 1 MiB"));
              }
            },
            1,
            "session");

    artifacts.collect(workflow, dir, lines::add);

    assertEquals(
        java.util.List.of("==> Artifacts truncated at 1 MiB", "==> Artifacts: 2 files, 1.0 MiB"),
        lines);
  }
}
