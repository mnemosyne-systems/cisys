/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentJobExecutorTest {
  private static final String IMAGE_ID =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  @TempDir Path temp;

  private static final class FakeTransport implements AgentTransport {
    final byte[] archive;
    final String archiveSha;
    String sourceRevision = "rev-source";
    AgentTransport.Fatal sourceFatal;
    int failCompletions;
    AgentTransport.Fatal fatal;
    final List<String> completions = new CopyOnWriteArrayList<>();
    final List<Integer> exitCodes = new CopyOnWriteArrayList<>();
    final List<String> revisions = new CopyOnWriteArrayList<>();
    final List<String> workflows = new CopyOnWriteArrayList<>();
    final List<String> images = new CopyOnWriteArrayList<>();
    final List<String> dockerfiles = new CopyOnWriteArrayList<>();

    FakeTransport(byte[] archive) throws Exception {
      this.archive = archive;
      this.archiveSha =
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(archive));
    }

    @Override
    public ClaimResult claim(String session, int slots, List<Long> running) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Heartbeat heartbeat(String session, int slots, List<Long> running) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Source downloadSource(long buildId, Path target) throws Exception {
      if (sourceFatal != null) {
        throw sourceFatal;
      }
      Files.write(target, archive);
      return new Source(archive.length, archiveSha, 1, sourceRevision);
    }

    @Override
    public void started(long buildId, String session) {}

    @Override
    public Lease lease(long buildId, String session) {
      return new Lease(false, Instant.now().plusSeconds(600));
    }

    @Override
    public void complete(
        long buildId,
        String session,
        String status,
        Integer exitCode,
        String imageDigest,
        boolean logTruncated,
        String failureReason,
        long logBytes,
        String revision,
        String workflow,
        String image,
        String dockerfile) {
      completions.add(status);
      exitCodes.add(exitCode);
      revisions.add(revision);
      workflows.add(workflow);
      images.add(image);
      dockerfiles.add(dockerfile);
      if (fatal != null) {
        throw fatal;
      }
      if (failCompletions > 0) {
        failCompletions--;
        throw new AgentTransport.Retryable("The builder server returned 503", null);
      }
    }

    @Override
    public long uploadLog(long buildId, String session, long offset, String sha, byte[] data) {
      return offset + data.length;
    }

    @Override
    public Artifacts uploadArtifacts(
        long buildId, String session, Path archive, List<Workflow.Artifact> artifacts) {
      return new Artifacts(0, 0, false, List.of());
    }
  }

  private byte[] sourceArchive() throws Exception {
    Path tar = temp.resolve("source.tar");
    byte[] workflow =
        ("name: main\ncontainer: alpine:3.23\njobs:\n  - job: Test\n    steps:\n"
                + "      - name: Test\n        run: echo ok\n")
            .getBytes(StandardCharsets.UTF_8);
    try (OutputStream raw = Files.newOutputStream(tar);
        TarArchiveOutputStream out = new TarArchiveOutputStream(raw)) {
      TarArchiveEntry entry = new TarArchiveEntry(".cisys/workflows/ci.yml");
      entry.setSize(workflow.length);
      entry.setMode(0644);
      out.putArchiveEntry(entry);
      out.write(workflow);
      out.closeArchiveEntry();
    }
    return Files.readAllBytes(tar);
  }

  private Path fakeRuntime(String buildBehavior) throws Exception {
    Path script = temp.resolve("fake-podman");
    Files.writeString(
        script,
        """
        #!/bin/sh
        case "$1" in
          version) echo "5.8.6" ;;
          images) printf 'alpine\\t3.23\\t%s\\n' ;;
          image) echo 'example/alpine@sha256:%s' ;;
          build) %s ;;
        esac
        exit 0
        """
            .formatted(IMAGE_ID, IMAGE_ID, buildBehavior));
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
    return script;
  }

  private AgentJobExecutor.Result execute(FakeTransport transport, String buildBehavior)
      throws Exception {
    return execute(transport, buildBehavior, new AgentCancellation(1));
  }

  private AgentJobExecutor.Result execute(
      FakeTransport transport, String buildBehavior, AgentCancellation cancellation)
      throws Exception {
    BuildRuntime runtime =
        new BuildRuntime(fakeRuntime(buildBehavior).toString(), BuildRuntime::command, true);
    AgentJobExecutor executor =
        new AgentJobExecutor(
            transport, "session", runtime, temp.resolve("work"), 65536, () -> 7L, 5, 20);
    AgentTransport.Job job =
        new AgentTransport.Job(
            1,
            "main",
            "rev",
            64,
            1000,
            256,
            1,
            128,
            600,
            1_000_000,
            0,
            List.of(443),
            List.of(),
            List.of("alpine:3.23"),
            Instant.now().plusSeconds(600));
    return executor.execute(job, cancellation);
  }

  @Test
  void completionRetryPreservesAPassedOutcome() throws Exception {
    FakeTransport transport = new FakeTransport(sourceArchive());
    transport.failCompletions = 1;
    AgentJobExecutor.Result result = execute(transport, "exit 0");
    assertEquals("PASSED", result.status());
    assertEquals(0, result.exitCode());
    assertNotNull(result.digest());
    assertEquals(List.of("PASSED", "PASSED"), new ArrayList<>(transport.completions));
    assertEquals(List.of(0, 0), new ArrayList<>(transport.exitCodes));
  }

  @Test
  void completionRetryPreservesAFailedOutcomeAndExitCode() throws Exception {
    FakeTransport transport = new FakeTransport(sourceArchive());
    transport.failCompletions = 1;
    AgentJobExecutor.Result result = execute(transport, "exit 7");
    assertEquals("FAILED", result.status());
    assertEquals(7, result.exitCode());
    assertEquals(List.of("FAILED", "FAILED"), new ArrayList<>(transport.completions));
    assertEquals(List.of(7, 7), new ArrayList<>(transport.exitCodes));
  }

  @Test
  void temporaryOutageBeyondSixAttemptsPreservesAPassedOutcome() throws Exception {
    FakeTransport transport = new FakeTransport(sourceArchive());
    transport.failCompletions = 7;
    AgentJobExecutor.Result result = execute(transport, "exit 0");
    assertEquals("PASSED", result.status());
    assertEquals(0, result.exitCode());
    assertEquals(8, transport.completions.size());
    assertTrue(transport.completions.stream().allMatch("PASSED"::equals));
  }

  @Test
  void completionRetriesStopAtTheLeaseDeadlineAndPreserveAPassedOutcome() throws Exception {
    FakeTransport transport = new FakeTransport(sourceArchive());
    transport.failCompletions = 1_000_000;
    AgentCancellation cancellation = new AgentCancellation(1);
    cancellation.updateLeaseDeadline(System.nanoTime() + 250_000_000L);
    long started = System.nanoTime();
    AgentJobExecutor.Result result = execute(transport, "exit 0", cancellation);
    long elapsedMillis = (System.nanoTime() - started) / 1_000_000L;
    assertEquals("PASSED", result.status());
    assertEquals(0, result.exitCode());
    assertTrue(
        transport.completions.size() > 6,
        "completion must keep retrying past six attempts while the lease is live: "
            + transport.completions.size());
    assertTrue(transport.completions.stream().allMatch("PASSED"::equals));
    assertTrue(elapsedMillis >= 200, "must retry until the lease deadline: " + elapsedMillis);
    assertTrue(elapsedMillis < 2000, "must stop once the lease expires: " + elapsedMillis);
  }

  @Test
  void completion404AfterALostResponseIsTerminal() throws Exception {
    FakeTransport transport = new FakeTransport(sourceArchive());
    transport.fatal = new AgentTransport.Fatal(404, "The build is not owned by this session");
    AgentJobExecutor.Result result = execute(transport, "exit 0");
    assertEquals("PASSED", result.status());
    assertEquals(0, result.exitCode());
    assertEquals(List.of("PASSED"), new ArrayList<>(transport.completions));
  }

  @Test
  void completionCarriesTheCheckedOutRevisionAndBuildMetadata() throws Exception {
    FakeTransport transport = new FakeTransport(sourceArchive());
    transport.sourceRevision = "actual-checked-out-revision";
    AgentJobExecutor.Result result = execute(transport, "exit 0");
    assertEquals("PASSED", result.status());
    assertEquals(List.of("actual-checked-out-revision"), new ArrayList<>(transport.revisions));
    assertTrue(transport.workflows.get(0).contains("name: main"));
    assertTrue(transport.images.get(0).contains("alpine"), transport.images.get(0));
    assertTrue(transport.dockerfiles.get(0).contains("FROM"), transport.dockerfiles.get(0));
  }

  @Test
  void aFatalSourceResponseCancelsTheBuildImmediately() throws Exception {
    FakeTransport transport = new FakeTransport(sourceArchive());
    transport.sourceFatal = new AgentTransport.Fatal(404, "The build is gone");
    AgentCancellation cancellation = new AgentCancellation(1);
    AgentJobExecutor.Result result = execute(transport, "exit 0", cancellation);
    assertEquals("FAILED", result.status());
    assertTrue(cancellation.isCancelled(), "a fatal source response must cancel the build");
    assertEquals(List.of("FAILED"), new ArrayList<>(transport.completions));
  }
}
