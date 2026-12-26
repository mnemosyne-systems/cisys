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
  private final long retryInitialMillis;
  private final long retryMaxMillis;

  AgentJobExecutor(
      AgentTransport transport,
      String session,
      BuildRuntime runtime,
      Path workRoot,
      int chunkBytes,
      java.util.function.LongSupplier builderId,
      long retryInitialMillis,
      long retryMaxMillis) {
    this.transport = transport;
    this.session = session;
    this.runtime = runtime;
    this.workRoot = workRoot;
    this.chunkBytes = chunkBytes;
    this.builderId = builderId;
    this.retryInitialMillis = Math.max(1, retryInitialMillis);
    this.retryMaxMillis = Math.max(this.retryInitialMillis, retryMaxMillis);
  }

  AgentJobExecutor(
      AgentTransport transport,
      String session,
      BuildRuntime runtime,
      Path workRoot,
      int chunkBytes,
      java.util.function.LongSupplier builderId) {
    this(transport, session, runtime, workRoot, chunkBytes, builderId, 500, 8000);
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
            job.logOffset(),
            cancellation);
    RemoteProgress progress = new RemoteProgress();
    String effectiveRevision = job.revision();
    Path archive = null;
    BuildOutcome outcome;
    try {
      Files.createDirectories(workRoot);
      archive = Files.createTempFile(workRoot, "source-", ".tar");
      AgentTransport.Source source = transport.downloadSource(job.buildId(), archive);
      if (source.revision() != null && !source.revision().isBlank()) {
        effectiveRevision = source.revision();
      }
      SourceExtractor.Limits limits =
          SourceExtractor.Limits.fromCheckout(job.checkoutMib(), job.checkoutFiles());
      ArchiveWorkspaceSource workspace =
          new ArchiveWorkspaceSource(
              archive, source.size(), source.sha256(), effectiveRevision, limits);
      try {
        transport.started(job.buildId(), session);
      } catch (AgentTransport.Fatal fatal) {
        // The server no longer knows this build; stop and kill the container.
        cancellation.requestCancel();
        completeWithBackoff(
            job.buildId(),
            "FAILED",
            null,
            null,
            true,
            reason(fatal),
            uploader.uploadedBytes(),
            effectiveRevision,
            progress,
            cancellation);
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
              progress,
              cancellation,
              workspace,
              null,
              null,
              (workflow, checkout, line) -> {},
              new AgentArtifacts(transport, job.buildId(), session, cancellation),
              new AgentNetwork(runtime.runtime, job.networkPorts()),
              () -> true);
      BuildJob build =
          new BuildJob(
              job.buildId(),
              null,
              job.branch(),
              effectiveRevision,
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
      try {
        outcome = new LocalBuildExecutor(runtime).execute(build, ctx);
      } finally {
        flusher.shutdownNow();
      }
    } catch (AgentTransport.Fatal fatal) {
      LOG.log(
          System.Logger.Level.WARNING,
          "Build " + job.buildId() + " lost its server session on the agent",
          fatal);
      cancellation.requestCancel();
      uploader.flush();
      completeWithBackoff(
          job.buildId(),
          "FAILED",
          null,
          null,
          true,
          reason(fatal),
          uploader.uploadedBytes(),
          effectiveRevision,
          progress,
          cancellation);
      return new Result("FAILED", null, null, true, uploader.uploadedBytes());
    } catch (Exception e) {
      LOG.log(System.Logger.Level.WARNING, "Build " + job.buildId() + " failed on the agent", e);
      uploader.flush();
      completeWithBackoff(
          job.buildId(),
          "FAILED",
          null,
          null,
          true,
          reason(e),
          uploader.uploadedBytes(),
          effectiveRevision,
          progress,
          cancellation);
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
    uploader.flush();
    String revision =
        progress.revision() != null
            ? progress.revision()
            : (outcome.revision() != null ? outcome.revision() : effectiveRevision);
    completeWithBackoff(
        job.buildId(),
        outcome.status().name(),
        outcome.exitCode(),
        outcome.imageDigest(),
        outcome.logTruncated(),
        null,
        uploader.uploadedBytes(),
        revision,
        progress,
        cancellation);
    return new Result(
        outcome.status().name(),
        outcome.exitCode(),
        outcome.imageDigest(),
        outcome.logTruncated(),
        uploader.uploadedBytes());
  }

  /**
   * Completion is retried with exponential backoff until accepted, reported terminal, interrupted,
   * or the build's last-known lease deadline passes. A terminal result must never be lost while the
   * agent still owns a live lease.
   */
  private void completeWithBackoff(
      long buildId,
      String status,
      Integer exitCode,
      String digest,
      boolean truncated,
      String reason,
      long logBytes,
      String revision,
      RemoteProgress progress,
      AgentCancellation cancellation) {
    long delay = retryInitialMillis;
    while (!Thread.currentThread().isInterrupted()) {
      try {
        transport.complete(
            buildId,
            session,
            status,
            exitCode,
            digest,
            truncated,
            reason,
            logBytes,
            revision,
            progress.workflow(),
            progress.image(),
            progress.dockerfile());
        return;
      } catch (AgentTransport.Fatal fatal) {
        // 404 after an already-committed completion is terminal; the server has the result.
        return;
      } catch (Exception e) {
        long now = System.nanoTime();
        if (cancellation.leaseExpired(now)) {
          LOG.log(
              System.Logger.Level.WARNING,
              "Could not report completion of build "
                  + buildId
                  + " as "
                  + status
                  + " before its lease expired",
              e);
          return;
        }
        long wait = delay;
        long deadline = cancellation.leaseDeadlineNanos();
        if (deadline > 0) {
          long remainingMillis = Math.max(1, (deadline - now) / 1_000_000L);
          wait = Math.min(wait, remainingMillis);
        }
        try {
          Thread.sleep(wait);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
        delay = Math.min(delay * 2, retryMaxMillis);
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

  /** Captures the metadata LocalBuildExecutor reports while the remote build runs. */
  private static final class RemoteProgress implements BuildProgress {
    private String revision;
    private String workflow;
    private String image;
    private String dockerfile;

    @Override
    public void revision(String value) {
      revision = value;
    }

    @Override
    public void workflow(String text) {
      workflow = text;
    }

    @Override
    public void image(String name) {
      image = name;
    }

    @Override
    public void dockerfile(String text) {
      dockerfile = text;
    }

    String revision() {
      return revision;
    }

    String workflow() {
      return workflow;
    }

    String image() {
      return image;
    }

    String dockerfile() {
      return dockerfile;
    }
  }
}
