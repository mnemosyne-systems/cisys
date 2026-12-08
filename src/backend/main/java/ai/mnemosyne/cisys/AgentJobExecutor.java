/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * Runs one claimed job on the agent. It downloads and extracts the source, acknowledges the start,
 * then runs the single shared {@link LocalBuildExecutor} with a policy built from the server's job
 * snapshot and a log sink that uploads chunks. A job the agent cannot run is reported FAILED with a
 * reason; it is never re-queued.
 */
final class AgentJobExecutor {
  private static final System.Logger LOG = System.getLogger(AgentJobExecutor.class.getName());

  private final AgentTransport transport;
  private final String session;
  private final BuildRuntime runtime;
  private final Path workRoot;
  private final int chunkBytes;
  private final java.util.function.LongSupplier builderId;

  AgentJobExecutor(
      AgentTransport transport,
      String session,
      BuildRuntime runtime,
      Path workRoot,
      int chunkBytes,
      java.util.function.LongSupplier builderId) {
    this.transport = transport;
    this.session = session;
    this.runtime = runtime;
    this.workRoot = workRoot;
    this.chunkBytes = chunkBytes;
    this.builderId = builderId;
  }

  AgentJobExecutor(
      AgentTransport transport,
      String session,
      BuildRuntime runtime,
      Path workRoot,
      int chunkBytes) {
    this(transport, session, runtime, workRoot, chunkBytes, () -> 0L);
  }

  record Result(String status, Integer exitCode, String digest, boolean truncated, long logBytes) {}

  Result execute(AgentTransport.Job job, AgentCancellation cancellation) {
    AgentLogUploader uploader =
        new AgentLogUploader(
            (offset, sha, data) -> transport.uploadLog(job.buildId(), session, offset, sha, data),
            chunkBytes,
            job.logOffset());
    Path archive = null;
    try {
      Files.createDirectories(workRoot);
      archive = Files.createTempFile(workRoot, "source-", ".tar");
      AgentTransport.Source source = transport.downloadSource(job.buildId(), archive);
      SourceExtractor.Limits limits =
          SourceExtractor.Limits.fromCheckout(job.checkoutMib(), job.checkoutFiles());
      ArchiveWorkspaceSource workspace =
          new ArchiveWorkspaceSource(
              archive, source.size(), source.sha256(), job.revision(), limits);
      try {
        transport.started(job.buildId(), session);
      } catch (AgentTransport.Fatal fatal) {
        // The server no longer knows this build; stop and kill the container.
        cancellation.requestCancel();
        completeWithBackoff(
            job.buildId(), "FAILED", null, null, true, reason(fatal), uploader.uploadedBytes());
        return new Result("FAILED", null, null, true, uploader.uploadedBytes());
      }

      BuildPolicy policy =
          new BuildPolicy(
              () ->
                  new int[] {
                    job.checkoutMib(),
                    job.checkoutFiles(),
                    job.memoryMib(),
                    job.cpus(),
                    job.pids(),
                    (int) Math.max(1, job.timeoutSeconds() / 60)
                  },
              job::logMaxBytes,
              () ->
                  EgressProxy.allowLoopbackForTests
                      ? NetworkAllowlist.ofTestLoopbackHosts(job.allowlist())
                      : NetworkAllowlist.of(job.allowlist()),
              () -> Set.copyOf(job.allowedImages()));
      BuildLog log = new AgentLog(uploader);
      BuildExecution ctx =
          new BuildExecution(
              policy,
              id -> log,
              new NoopProgress(),
              cancellation,
              workspace,
              null,
              (workflow, checkout, line) -> {},
              new AgentArtifacts(transport, job.buildId(), session),
              new AgentNetwork(runtime.runtime, job.networkPorts()),
              () -> true);
      BuildJob build =
          new BuildJob(
              job.buildId(),
              null,
              job.branch(),
              job.revision(),
              null,
              false,
              builderId.getAsLong(),
              () -> null);
      var flusher =
          java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "cisys-agent-log-flush");
            thread.setDaemon(true);
            return thread;
          });
      flusher.scheduleWithFixedDelay(uploader::flush, 1, 1, java.util.concurrent.TimeUnit.SECONDS);
      BuildOutcome outcome;
      try {
        outcome = new LocalBuildExecutor(runtime).execute(build, ctx);
      } finally {
        flusher.shutdownNow();
      }
      uploader.flush();
      transport.complete(
          job.buildId(),
          session,
          outcome.status().name(),
          outcome.exitCode(),
          outcome.imageDigest(),
          outcome.logTruncated(),
          null,
          uploader.uploadedBytes());
      return new Result(
          outcome.status().name(),
          outcome.exitCode(),
          outcome.imageDigest(),
          outcome.logTruncated(),
          uploader.uploadedBytes());
    } catch (Exception e) {
      LOG.log(System.Logger.Level.WARNING, "Build " + job.buildId() + " failed on the agent", e);
      uploader.flush();
      completeWithBackoff(
          job.buildId(), "FAILED", null, null, true, reason(e), uploader.uploadedBytes());
      return new Result("FAILED", null, null, true, uploader.uploadedBytes());
    } finally {
      if (archive != null) {
        try {
          Files.deleteIfExists(archive);
        } catch (Exception ignored) {
          // The work directory is disposable.
        }
      }
    }
  }

  /** Completion is retried with exponential backoff; a terminal result must never be lost. */
  private void completeWithBackoff(
      long buildId,
      String status,
      Integer exitCode,
      String digest,
      boolean truncated,
      String reason,
      long logBytes) {
    long delay = 500;
    for (int attempt = 0; attempt < 6; attempt++) {
      try {
        transport.complete(buildId, session, status, exitCode, digest, truncated, reason, logBytes);
        return;
      } catch (AgentTransport.Fatal fatal) {
        return;
      } catch (Exception e) {
        try {
          Thread.sleep(delay);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
        delay = Math.min(delay * 2, 8000);
      }
    }
  }

  private static String reason(Throwable error) {
    String message = error.getMessage();
    String name = error.getClass().getSimpleName();
    if (message == null || message.isBlank()) {
      return "The agent could not run the build (" + name + ")";
    }
    return "The agent could not run the build (" + name + "): " + message;
  }

  private static final class NoopProgress implements BuildProgress {
    @Override
    public void revision(String revision) {}

    @Override
    public void workflow(String text) {}

    @Override
    public void image(String name) {}

    @Override
    public void dockerfile(String text) {}
  }
}
