/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

/**
 * Runs one local build attempt in a container. The server supplies everything that touches the
 * database, an HTTP request, or a project through {@link BuildExecution}, so this class is plain
 * Java.
 */
final class LocalBuildExecutor {
  private static final System.Logger LOG = System.getLogger(LocalBuildExecutor.class.getName());

  private final BuildRuntime runtime;
  private final Path checkoutRoot;

  LocalBuildExecutor(BuildRuntime runtime) {
    this(runtime, Path.of(System.getProperty("java.io.tmpdir")));
  }

  LocalBuildExecutor(BuildRuntime runtime, Path checkoutRoot) {
    this.runtime = runtime;
    this.checkoutRoot = checkoutRoot;
  }

  BuildOutcome execute(BuildJob job, BuildExecution ctx) {
    long id = job.id();
    Path dir = null;
    String name = "cisys-build-" + id,
        prepare = name + "-prepare",
        revision = job.expectedRevision(),
        status = "FAILED",
        digest = null;
    Integer exit = null;
    boolean truncated = false;
    Throwable captureError = null;
    BuildLog log = null;
    EgressProxy proxy = null;
    String baseTag = null, slice = null;
    BuildRuntime.StepImages prepareImages = null;
    List<BuildRuntime.StepImages> jobStepImages = new ArrayList<>();
    List<String> jobTags = new ArrayList<>();
    int plannedCount = 0;
    int nextJobIndex = 0;
    boolean activeJobStarted = false;
    BuildLog activeJobLog = null;
    try {
      log = ctx.logs().open(id);
      BuildPolicy policy = ctx.policy();
      Path context;
      Path workspace;
      try (PhaseTimer phase = phase(ctx, BuildExecution.Phase.WORKSPACE_PREPARE)) {
        // Resolved on the build thread before the checkout directory exists, as before the
        // extraction: a missing or undecryptable credential fails this build without a temp tree.
        String token = job.token().get();
        dir = Files.createTempDirectory(checkoutRoot, "cisys-");
        // The image copies this checkout, so what it gets is what was measured against the
        // limits.
        context = Files.createDirectory(dir.resolve("context"));
        workspace = context.resolve(Workflow.WORKSPACE);
        revision =
            ctx.workspace().materialize(workspace, token, () -> ctx.cancellation().isCancelled());
        phase.success();
      }
      // Read when the build starts, like the limits. A pull request build reads the cache but never
      // saves it, so code from a pull request cannot change what later builds start from. Holds the
      // project's name when its cache is on, else null.
      String cache = ctx.cache() == null ? null : ctx.cache().name();
      if (cache != null) {
        try (PhaseTimer phase = phase(ctx, BuildExecution.Phase.CACHE_RESTORE)) {
          ctx.cache().copyIn(context.resolve(Workflow.CACHE));
          log.line("Cache: $HOME/.cisys/" + cache);
          phase.success();
        }
      }
      // Shown while the build runs, not only once it finishes.
      ctx.progress().revision(revision);
      // The workflow on the fetched branch describes the image.
      String text = Workflow.read(workspace);
      if (ctx.cancellation().isCancelled()) {
        throw new CancellationException();
      }
      if (text == null) {
        throw new IllegalArgumentException("The branch has no " + Workflow.PATH);
      }
      // Stored before parsing, so a build keeps the file that it ran or that failed validation.
      ctx.progress().workflow(text);
      Workflow workflow = Workflow.parse(text);
      if (workflow.hasArtifacts() && !runtime.podman()) {
        throw new IllegalArgumentException("Artifacts are not supported with docker");
      }
      if (workflow.hasSharedWorkspaces() && !runtime.podman()) {
        throw new IllegalArgumentException("Workspaces are not supported with docker");
      }
      Map<String, String> secretValues = Map.of();
      if (!workflow.secrets().isEmpty()) {
        if (!runtime.podman()) {
          throw new IllegalArgumentException("Secrets are not supported with docker");
        }
        if (job.requireLocalMirror()) {
          // Code from a pull request must not read them; the variables are empty.
          log.line("==> Secrets are not passed to pull request builds");
        } else if (ctx.secrets() == null) {
          throw new IllegalArgumentException("Build secrets are not supported on remote builders");
        } else {
          secretValues = ctx.secrets().resolve(workflow.secrets());
          log.mask(secretValues.values());
        }
      }
      String base = workflow.container();
      ImageReference.Resolved from = ImageReference.resolve(base, runtime.localImages());
      ctx.progress().image(from.name());
      // Allowed when the admin allowed any name of the image, whichever way the workflow names it.
      if (from.names().stream().noneMatch(policy.allowedImages()::contains)) {
        throw new IllegalArgumentException("Image " + base + " is not allowed");
      }
      // A stored list that no longer validates fails the build rather than running it without its
      // rules.
      NetworkAllowlist allowlist = policy.allowlist();
      // Podman builds from a tag of the base image for this build only, as the builder names its
      // working containers after the image; so the build's containers can be found and removed.
      boolean podman = runtime.podman();
      List<Workflow.Job> orderedJobs = workflow.orderedJobs();
      plannedCount = orderedJobs.size();
      List<BuildExecution.PlannedJob> plannedJobs = new ArrayList<>(plannedCount);
      for (int i = 0; i < plannedCount; i++) {
        Workflow.Job wfJob = orderedJobs.get(i);
        plannedJobs.add(
            new BuildExecution.PlannedJob(i, wfJob.job(), wfJob.needs(), wfJob.timeout()));
      }
      ctx.jobs().planned(plannedJobs);

      String baseOrId = podman ? BuildRuntime.baseTag(id) : from.id();
      String prepareContainerfile =
          workflow.sharedPrepareContainerfile(baseOrId, !allowlist.isEmpty(), podman, cache);
      String prepareHeader =
          podman
              ? "# "
                  + baseOrId
                  + " is image "
                  + from.id()
                  + ", tagged for this build\n"
                  + prepareContainerfile
              : prepareContainerfile;
      StringBuilder shownDockerfiles =
          new StringBuilder("# Dockerfile.prepare\n").append(prepareHeader);
      ctx.progress().dockerfile(shownDockerfiles.toString());
      log.line(
          "Workflow "
              + workflow.name()
              + " on "
              + from.name()
              + " ("
              + from.id().substring(0, 12)
              + ")");
      // Read when the build starts, so a changed setting applies to the next build.
      int timeoutSeconds = policy.timeoutMinutes() * 60;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
      long outputBytes = 0;
      boolean anyTimedOut = false;
      Path artifactDir = null;
      String lastJobTag = null;
      boolean multiJob = plannedCount > 1;
      boolean hasSharedWorkspaces = workflow.hasSharedWorkspaces();
      Map<String, Integer> jobIndexByName = new HashMap<>();
      for (int i = 0; i < plannedCount; i++) {
        jobIndexByName.put(orderedJobs.get(i).job(), i);
      }
      Path outputsRoot = null;
      Path combinedArtifactsRoot = null;
      Set<String> combinedArtifactPaths = new LinkedHashSet<>();

      try (PhaseTimer phase = phase(ctx, BuildExecution.Phase.IMAGE_BUILD)) {
        proxy = ctx.network().start(dir, allowlist, log::line);
        if (podman) {
          runtime.requireSupportedPodman();
          baseTag = baseOrId;
          runtime.tag(from.id(), baseTag);
          if (runtime.systemdCgroups()) {
            slice = BuildRuntime.slice(id);
          }
          if (workflow.hasArtifacts()) {
            artifactDir = artifactDirectory(dir);
            if (multiJob) {
              combinedArtifactsRoot = Files.createDirectory(dir.resolve("combined-artifacts"));
            }
          }
          if (multiJob && (workflow.hasArtifacts() || hasSharedWorkspaces)) {
            outputsRoot = Files.createDirectory(dir.resolve("job-outputs"));
          }
        }
        Path prepareFile =
            Files.writeString(dir.resolve("Dockerfile.prepare"), prepareContainerfile);
        List<String> prepareBuild =
            runtime.buildCommand(prepareFile, prepare, limits(policy), id, job.builderId());
        if (podman && slice != null) {
          prepareBuild.add("--cgroup-parent=" + slice);
        }
        prepareBuild.add(context.toString());
        header(log, "Dockerfile.prepare", prepareHeader, prepareBuild);
        if (ctx.cancellation().isCancelled()) {
          throw new CancellationException();
        }
        BuildRuntime.LogSink prepareSink = log;
        if (!podman) {
          prepareImages = new BuildRuntime.StepImages(log);
          prepareSink = prepareImages;
        }
        BuildRuntime.Streamed prepared =
            BuildRuntime.stream(
                prepareBuild,
                remainingTimeout(deadline, timeoutSeconds),
                prepareSink,
                policy.logMaxBytes(),
                ctx.cancellation()::start,
                podman ? Map.of() : BuildRuntime.LEGACY_BUILDER);
        if (prepared.readerError() != null) {
          captureError = prepared.readerError();
        }
        outputBytes = prepared.totalBytes();
        if (ctx.cancellation().isCancelled()) {
          throw new CancellationException();
        }
        if (prepared.timeout()) {
          anyTimedOut = true;
          logTimeout(log, policy.timeoutMinutes());
          markSkipped(ctx, 0, plannedCount);
          nextJobIndex = plannedCount;
        } else if (prepared.code() != 0) {
          exit = prepared.code();
          status = "FAILED";
          markSkipped(ctx, 0, plannedCount);
          nextJobIndex = plannedCount;
        } else {
          for (int j = 0; j < plannedCount; j++) {
            nextJobIndex = j;
            if (ctx.cancellation().isCancelled()) {
              throw new CancellationException();
            }
            Workflow.Job wfJob = orderedJobs.get(j);
            int remainingBuild = remainingTimeout(deadline, timeoutSeconds);
            if (timeoutSeconds > 0 && remainingBuild <= 0) {
              anyTimedOut = true;
              logTimeout(log, policy.timeoutMinutes());
              ctx.jobs().started(j, Instant.now());
              ctx.jobs().finished(j, BuildExecution.JobStatus.FAILED, null, false, Instant.now());
              markSkipped(ctx, j + 1, plannedCount);
              nextJobIndex = plannedCount;
              status = "FAILED";
              exit = null;
              break;
            }
            boolean jobScopedTimeout =
                timeoutSeconds > 0
                    && wfJob.timeout() != null
                    && wfJob.timeout() * 60 <= remainingBuild;
            int jobTimeoutSeconds =
                timeoutSeconds <= 0
                    ? 0
                    : (wfJob.timeout() != null
                        ? Math.min(remainingBuild, wfJob.timeout() * 60)
                        : remainingBuild);
            String inputsDirName = null;
            Path inputsDir = null;
            if (outputsRoot != null && wfJob.needs() != null && !wfJob.needs().isEmpty()) {
              Path candidate = context.resolve("inputs-" + j);
              if (stageDependentInputs(
                  wfJob.needs(), jobIndexByName, outputsRoot, candidate, policy)) {
                inputsDirName = "inputs-" + j;
                inputsDir = candidate;
              }
            }
            boolean isLast = j == plannedCount - 1;
            String jobContainerfile =
                workflow.jobContainerfile(
                    prepare,
                    j,
                    wfJob,
                    !allowlist.isEmpty(),
                    Workflow.WAIT_SECONDS,
                    podman,
                    cache,
                    secretValues.keySet(),
                    isLast && cache != null,
                    inputsDirName);
            String jobTitle = plannedCount == 1 ? "Dockerfile" : "Dockerfile.job-" + j;
            shownDockerfiles.append("\n# ").append(jobTitle).append('\n').append(jobContainerfile);
            ctx.progress().dockerfile(shownDockerfiles.toString());

            String jobTag = isLast ? name : name + "-job-" + j;
            jobTags.add(jobTag);
            Path file = Files.writeString(dir.resolve(jobTitle), jobContainerfile);
            List<String> build =
                runtime.buildCommand(file, jobTag, limits(policy), id, job.builderId());
            Map<String, String> secretEnvironment = new HashMap<>();
            List<Workflow.Artifact> jobArtifacts = workflow.effectiveArtifacts(wfJob);
            Path jobArtifactDir = null;
            Path jobWorkspaceDir = null;
            if (podman) {
              if (slice != null) {
                build.add("--cgroup-parent=" + slice);
              }
              if (artifactDir != null && !jobArtifacts.isEmpty()) {
                jobArtifactDir = multiJob ? writableDirectory(dir, "artifacts-" + j) : artifactDir;
                build.add("--volume=" + jobArtifactDir + ":" + Workflow.ARTIFACT_DIR + ":rw,Z");
              }
              if (wfJob.sharesWorkspace()) {
                jobWorkspaceDir = writableDirectory(dir, "workspace-" + j);
                build.add("--volume=" + jobWorkspaceDir + ":" + Workflow.WORKSPACE_DIR + ":rw,Z");
              }
              if (proxy != null) {
                build.add("--volume=" + proxy.directory() + ":" + Workflow.PROXY_DIR + ":ro,Z");
                // SELinux does not let a container connect to a socket that a host process serves,
                // and has no boolean for it. Builds with network therefore run without SELinux
                // labels; they stay rootless, without privileges and without network of their own.
                build.add("--security-opt=label=disable");
              }
              // The values travel in podman's environment, never on its command line.
              for (Map.Entry<String, String> secret : secretValues.entrySet()) {
                String variable = BuildRunner.SECRET_ENVIRONMENT + secret.getKey();
                secretEnvironment.put(variable, secret.getValue());
                build.add("--secret=id=" + secret.getKey() + ",env=" + variable);
              }
            } else {
              build.add("--network=none");
            }
            build.add(context.toString());

            activeJobLog = ctx.jobs().openLog(j, wfJob.job());
            if (activeJobLog != null && !secretValues.isEmpty()) {
              activeJobLog.mask(secretValues.values());
            }
            BuildLog tee = new TeeBuildLog(log, activeJobLog);
            header(tee, jobTitle, jobContainerfile, build);
            if (ctx.cancellation().isCancelled()) {
              throw new CancellationException();
            }
            ctx.jobs().started(j, Instant.now());
            activeJobStarted = true;
            BuildRuntime.LogSink jobSink = tee;
            if (!podman) {
              BuildRuntime.StepImages images = new BuildRuntime.StepImages(tee);
              jobStepImages.add(images);
              jobSink = images;
            }
            BuildRuntime.Streamed jobResult =
                BuildRuntime.stream(
                    build,
                    jobTimeoutSeconds,
                    jobSink,
                    Math.max(0L, policy.logMaxBytes() - outputBytes),
                    ctx.cancellation()::start,
                    podman ? secretEnvironment : BuildRuntime.LEGACY_BUILDER);
            outputBytes += jobResult.totalBytes();
            if (jobResult.readerError() != null && captureError == null) {
              captureError = jobResult.readerError();
            }
            if (ctx.cancellation().isCancelled()) {
              throw new CancellationException();
            }
            if (jobResult.timeout()) {
              anyTimedOut = true;
              if (jobScopedTimeout) {
                tee.line(
                    "Job "
                        + wfJob.job()
                        + " timed out after "
                        + wfJob.timeout()
                        + (wfJob.timeout() == 1 ? " minute" : " minutes"));
              } else {
                logTimeout(tee, policy.timeoutMinutes());
              }
              boolean jobTruncated = closeJobLog(activeJobLog);
              activeJobLog = null;
              ctx.jobs()
                  .finished(j, BuildExecution.JobStatus.FAILED, null, jobTruncated, Instant.now());
              activeJobStarted = false;
              markSkipped(ctx, j + 1, plannedCount);
              nextJobIndex = plannedCount;
              status = "FAILED";
              exit = null;
              break;
            }
            int code = jobResult.code();
            if (multiJob && jobArtifactDir != null) {
              collectJobArtifacts(
                  jobArtifactDir,
                  jobArtifacts,
                  combinedArtifactsRoot,
                  combinedArtifactPaths,
                  code == 0 && outputsRoot != null ? outputsRoot.resolve(String.valueOf(j)) : null,
                  policy,
                  tee::line);
            }
            if (code == 0 && outputsRoot != null && wfJob.sharesWorkspace()) {
              Path jobOut = outputsRoot.resolve(String.valueOf(j));
              if (inputsDir != null) {
                copyDirectoryContents(inputsDir, jobOut, policy);
              }
              if (jobWorkspaceDir != null) {
                collectSharedWorkspace(jobWorkspaceDir, jobOut, policy, tee::line);
              }
            }
            boolean jobTruncated = closeJobLog(activeJobLog);
            activeJobLog = null;
            activeJobStarted = false;
            if (code != 0) {
              ctx.jobs()
                  .finished(j, BuildExecution.JobStatus.FAILED, code, jobTruncated, Instant.now());
              markSkipped(ctx, j + 1, plannedCount);
              nextJobIndex = plannedCount;
              status = "FAILED";
              exit = code;
              break;
            }
            ctx.jobs().finished(j, BuildExecution.JobStatus.PASSED, 0, jobTruncated, Instant.now());
            nextJobIndex = j + 1;
            if (!isLast) {
              removeImageQuietly(jobTag);
            } else {
              lastJobTag = jobTag;
              exit = 0;
              status = "PASSED";
            }
          }
        }
        if (multiJob
            && artifactDir != null
            && combinedArtifactsRoot != null
            && !combinedArtifactPaths.isEmpty()
            && !anyTimedOut
            && !ctx.cancellation().isCancelled()) {
          writeTarArchive(
              combinedArtifactsRoot,
              combinedArtifactPaths,
              artifactDir.resolve(Workflow.ARTIFACT_ARCHIVE));
        }
        log.endOutput();
        if (outputBytes > policy.logMaxBytes()) {
          truncated = true;
          log.line(
              "[output truncated after "
                  + policy.logMaxBytes()
                  + " bytes; "
                  + (outputBytes - policy.logMaxBytes())
                  + " further bytes discarded]");
        }
        digest = runtime.digest(from.id());
        if (ctx.cancellation().isCancelled()) {
          throw new CancellationException();
        }
        if (!anyTimedOut
            && exit != null
            && exit == 0
            && captureError == null
            && !ctx.cancellation().isCancelled()) {
          phase.success();
        }
      }
      if (exit != null
          && exit == 0
          && cache != null
          && lastJobTag != null
          && !job.requireLocalMirror()
          && !ctx.cancellation().isCancelled()) {
        try (PhaseTimer phase = phase(ctx, BuildExecution.Phase.CACHE_SAVE)) {
          ctx.cache().save(lastJobTag, dir, log::line);
          if (!ctx.cancellation().isCancelled()) {
            phase.success();
          }
        }
      }
      // A timed-out build was killed, possibly while it wrote the archive.
      if (!ctx.cancellation().isCancelled() && !anyTimedOut && artifactDir != null) {
        try (PhaseTimer phase = phase(ctx, BuildExecution.Phase.ARTIFACTS_COLLECT)) {
          ctx.artifacts().collect(workflow, artifactDir, log::line);
          if (!ctx.cancellation().isCancelled()) {
            phase.success();
          }
        }
      }
      if (!ctx.cancellation().isCancelled()) {
        try (PhaseTimer phase = phase(ctx, BuildExecution.Phase.REPORTS_RUN)) {
          ctx.reports().run(workflow, workspace, log::line);
          if (!ctx.cancellation().isCancelled()) {
            phase.success();
          }
        }
      }
    } catch (Exception e) {
      boolean jobTruncated = closeJobLog(activeJobLog);
      activeJobLog = null;
      if (activeJobStarted) {
        BuildExecution.JobStatus terminal =
            ctx.cancellation().isCancelled()
                ? BuildExecution.JobStatus.CANCELLED
                : BuildExecution.JobStatus.FAILED;
        ctx.jobs().finished(nextJobIndex, terminal, null, jobTruncated, Instant.now());
        activeJobStarted = false;
        nextJobIndex++;
      }
      if (nextJobIndex < plannedCount) {
        markSkipped(ctx, nextJobIndex, plannedCount);
        nextJobIndex = plannedCount;
      }
      // A failure caused by the cancellation is not reported as one.
      if (!ctx.cancellation().isCancelled()) {
        if (e instanceof InterruptedException) {
          if (log != null) {
            log.line("Build stopped: the server is shutting down");
          } else {
            captureError = e;
          }
        } else if (e instanceof IllegalArgumentException) {
          if (log != null) {
            log.line("Build failed: " + e.getMessage());
          } else {
            captureError = e;
          }
        } else if (log != null) {
          log.line(
              ctx.cancellation().serverStopping()
                  ? "Build stopped: the server is shutting down"
                  : "Build failed during checkout or container execution ("
                      + e.getClass().getSimpleName()
                      + "). Check the runner configuration.");
        } else {
          captureError = e;
        }
      }
    } finally {
      // A shutdown interrupts the build; the cleanup and the result must still run, so clear the
      // flag until done.
      boolean interrupted = Thread.interrupted();
      try (PhaseTimer phase = phase(ctx, BuildExecution.Phase.CLEANUP)) {
        Process buildProcess = ctx.cancellation().process();
        ctx.cancellation().detach();
        // The request can arrive after the last dispatcher poll; persistCompletion also honours one
        // that arrives after this read.
        boolean cancelled = ctx.cancellation().confirmCancelled();
        if (cancelled) {
          status = "CANCELLED";
          exit = null;
          if (log != null) {
            log.line("Build cancelled");
          }
        }
        if (baseTag != null) {
          runtime.removeBase(baseTag, slice, buildProcess);
        }
        // The images only exist to run the preparation and isolated jobs.
        for (int i = jobTags.size() - 1; i >= 0; i--) {
          removeImageQuietly(jobTags.get(i));
        }
        removeImageQuietly(prepare);
        if (!runtime.podman()) {
          for (BuildRuntime.StepImages images : jobStepImages) {
            runtime.removeStepImage(images);
          }
          runtime.removeStepImage(prepareImages);
        }
        if (proxy != null) {
          try {
            proxy.close();
          } catch (Exception e) {
            LOG.log(
                System.Logger.Level.ERROR, "Could not stop the network proxy of build " + id, e);
          }
        }
        if (dir != null) {
          try {
            BuildRuntime.delete(dir);
          } catch (Exception e) {
            // Directories a step made in the artifact mount belong to a user of Podman's namespace.
            if (runtime.podman()) {
              try {
                BuildRuntime.command(
                    List.of(runtime.runtime, "unshare", "rm", "-rf", dir.toString()), 60, 4096);
              } catch (Exception ignored) {
              }
            }
          }
        }
        // A log failure must not stop the status update.
        try {
          if (log != null && ctx.available().getAsBoolean()) {
            if (captureError == null) {
              captureError = log.failure();
            }
            if (captureError != null) {
              log.line("[log capture failed: " + captureError.getClass().getSimpleName() + "]");
            }
            log.close();
            if (captureError == null) {
              captureError = log.failure();
            }
          }
        } catch (Throwable t) {
          if (captureError == null) {
            captureError = t;
          }
        }
        if (captureError != null) {
          truncated = true;
          LOG.log(System.Logger.Level.ERROR, "Log capture failed for build " + id, captureError);
        }
        phase.success();
      } finally {
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }
    return new BuildOutcome(
        BuildOutcome.Status.valueOf(status), revision, exit, digest, truncated, Instant.now());
  }

  private static int remainingTimeout(long deadlineNanos, int timeoutSeconds) {
    if (timeoutSeconds <= 0) {
      return 0;
    }
    long seconds = TimeUnit.NANOSECONDS.toSeconds(deadlineNanos - System.nanoTime());
    return (int) Math.max(0L, seconds);
  }

  private static void logTimeout(BuildLog log, int timeoutMinutes) {
    log.line(
        "Build timed out after "
            + timeoutMinutes
            + (timeoutMinutes == 1 ? " minute" : " minutes")
            + "; an admin can change the timeout under Settings > Builds");
  }

  private static void markSkipped(BuildExecution ctx, int from, int count) {
    Instant now = Instant.now();
    for (int i = from; i < count; i++) {
      ctx.jobs().finished(i, BuildExecution.JobStatus.SKIPPED, null, false, now);
    }
  }

  private static boolean closeJobLog(BuildLog jobLog) {
    if (jobLog == null) {
      return false;
    }
    try {
      jobLog.endOutput();
      jobLog.close();
      return jobLog.failure() != null;
    } catch (Throwable ignored) {
      return true;
    }
  }

  private void removeImageQuietly(String image) {
    try {
      BuildRuntime.command(List.of(runtime.runtime, "rmi", "-f", image), 60, 4096);
    } catch (Exception ignored) {
    }
  }

  /** Mirrors log output to both the build-level log and the active job's independent log. */
  private static final class TeeBuildLog implements BuildLog {
    private final BuildLog primary;
    private final BuildLog secondary;

    TeeBuildLog(BuildLog primary, BuildLog secondary) {
      this.primary = primary;
      this.secondary = secondary;
    }

    @Override
    public void append(byte[] bytes, int off, int len) {
      primary.append(bytes, off, len);
      if (secondary != null) {
        secondary.append(bytes, off, len);
      }
    }

    @Override
    public void line(String text) {
      primary.line(text);
      if (secondary != null) {
        secondary.line(text);
      }
    }

    @Override
    public void mask(Collection<String> values) {
      primary.mask(values);
      if (secondary != null) {
        secondary.mask(values);
      }
    }

    @Override
    public void endOutput() {
      primary.endOutput();
      if (secondary != null) {
        secondary.endOutput();
      }
    }

    @Override
    public Throwable failure() {
      return primary.failure();
    }

    @Override
    public void close() {
      primary.close();
      if (secondary != null) {
        secondary.close();
      }
    }
  }

  private static PhaseTimer phase(BuildExecution ctx, BuildExecution.Phase phase) {
    BuildExecution.PhaseObserver observer = ctx.phases();
    return new PhaseTimer(observer == null ? BuildExecution.PhaseObserver.NOOP : observer, phase);
  }

  /** Times one observable phase; a failing observer never escapes into build execution. */
  private static final class PhaseTimer implements AutoCloseable {
    private final BuildExecution.PhaseObserver observer;
    private final BuildExecution.Phase phase;
    private final long start = System.nanoTime();
    private boolean success;

    PhaseTimer(BuildExecution.PhaseObserver observer, BuildExecution.Phase phase) {
      this.observer = observer;
      this.phase = phase;
    }

    void success() {
      success = true;
    }

    @Override
    public void close() {
      long elapsed = Math.max(0L, System.nanoTime() - start);
      try {
        observer.record(phase, success, Duration.ofNanos(elapsed));
      } catch (RuntimeException e) {
        LOG.log(System.Logger.Level.WARNING, "Could not observe build phase " + phase.label(), e);
      }
    }
  }

  private static int[] limits(BuildPolicy policy) {
    return new int[] {
      policy.checkoutMib(),
      policy.checkoutFiles(),
      policy.memoryMib(),
      policy.cpus(),
      policy.pids(),
      policy.timeoutMinutes()
    };
  }

  /** The host directory mounted at {@link Workflow#ARTIFACT_DIR}, writable by the steps' user. */
  static Path artifactDirectory(Path dir) throws IOException {
    return writableDirectory(dir, "artifacts");
  }

  private static Path writableDirectory(Path dir, String name) throws IOException {
    Path target = Files.createDirectory(dir.resolve(name));
    try {
      // The build's user is mapped to another host user; the parent directory keeps other host
      // users out.
      Files.setPosixFilePermissions(
          target, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
    } catch (UnsupportedOperationException ignored) {
    }
    return target;
  }

  private static boolean stageDependentInputs(
      List<String> needs,
      Map<String, Integer> jobIndexByName,
      Path outputsRoot,
      Path inputsDir,
      BuildPolicy policy)
      throws IOException {
    boolean staged = false;
    for (String need : needs) {
      Integer depIndex = jobIndexByName.get(need);
      if (depIndex == null) {
        continue;
      }
      Path depOut = outputsRoot.resolve(String.valueOf(depIndex));
      if (Files.isDirectory(depOut)) {
        copyDirectoryContents(depOut, inputsDir, policy);
        staged = true;
      }
    }
    return staged;
  }

  private static void copyDirectoryContents(Path sourceDir, Path targetDir, BuildPolicy policy)
      throws IOException {
    long maxBytes = policy.checkoutMib() * 1024L * 1024L;
    int maxFiles = policy.checkoutFiles();
    long[] totals = {0L, 0L};
    if (Files.isDirectory(targetDir)) {
      try (var existing = Files.walk(targetDir)) {
        for (Path p : existing.filter(Files::isRegularFile).toList()) {
          totals[0] += Files.size(p);
          totals[1]++;
        }
      }
    }
    try (var stream = Files.walk(sourceDir)) {
      for (Path p : stream.filter(Files::isRegularFile).toList()) {
        Path rel = sourceDir.relativize(p);
        long size = Files.size(p);
        if (totals[1] + 1 > maxFiles || totals[0] + size > maxBytes) {
          throw new IllegalArgumentException(
              "Shared workspace and artifact inputs exceed checkout limits");
        }
        totals[0] += size;
        totals[1]++;
        Path dest = targetDir.resolve(rel);
        Files.createDirectories(dest.getParent());
        Files.copy(p, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      }
    }
  }

  private static void collectJobArtifacts(
      Path jobArtifactDir,
      List<Workflow.Artifact> jobArtifacts,
      Path combinedRoot,
      Set<String> combinedPaths,
      Path jobOutputsDir,
      BuildPolicy policy,
      java.util.function.Consumer<String> log)
      throws IOException {
    Path archive = jobArtifactDir.resolve(Workflow.ARTIFACT_ARCHIVE);
    if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    List<Pattern> patterns =
        jobArtifacts.stream().map(a -> ArtifactArchive.pattern(a.path())).toList();
    long maxBytes = policy.checkoutMib() * 1024L * 1024L;
    int maxFiles = policy.checkoutFiles();
    try (InputStream in =
        new BufferedInputStream(Files.newInputStream(archive, LinkOption.NOFOLLOW_LINKS))) {
      ArtifactArchive.read(
          in,
          maxBytes,
          maxFiles,
          path -> matchesAny(patterns, path),
          (path, size, data) -> {
            byte[] content = data.readAllBytes();
            if (combinedRoot != null && combinedPaths.add(path)) {
              Path dest = combinedRoot.resolve(path);
              Files.createDirectories(dest.getParent());
              Files.write(dest, content);
            }
            if (jobOutputsDir != null) {
              Path outDest = jobOutputsDir.resolve(path);
              Files.createDirectories(outDest.getParent());
              Files.write(outDest, content);
            }
          },
          log);
    }
  }

  private static void collectSharedWorkspace(
      Path jobWorkspaceDir,
      Path jobOutputsDir,
      BuildPolicy policy,
      java.util.function.Consumer<String> log)
      throws IOException {
    Path archive = jobWorkspaceDir.resolve(Workflow.WORKSPACE_ARCHIVE);
    if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    long maxBytes = policy.checkoutMib() * 1024L * 1024L;
    int maxFiles = policy.checkoutFiles();
    try (InputStream in =
        new BufferedInputStream(Files.newInputStream(archive, LinkOption.NOFOLLOW_LINKS))) {
      ArtifactArchive.read(
          in,
          maxBytes,
          maxFiles,
          path -> true,
          (path, size, data) -> {
            Path dest = jobOutputsDir.resolve(path);
            Files.createDirectories(dest.getParent());
            try (var out = Files.newOutputStream(dest)) {
              data.transferTo(out);
            }
          },
          log);
    }
  }

  private static boolean matchesAny(List<Pattern> patterns, String path) {
    for (Pattern pattern : patterns) {
      if (pattern.matcher(path).matches()) {
        return true;
      }
    }
    return false;
  }

  private static void writeTarArchive(Path sourceRoot, Set<String> paths, Path targetArchive)
      throws IOException {
    try (TarArchiveOutputStream tar =
        new TarArchiveOutputStream(
            new BufferedOutputStream(Files.newOutputStream(targetArchive)))) {
      tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
      tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
      for (String path : paths) {
        Path file = sourceRoot.resolve(path);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        TarArchiveEntry entry = new TarArchiveEntry("./" + path);
        entry.setSize(Files.size(file));
        tar.putArchiveEntry(entry);
        Files.copy(file, tar);
        tar.closeArchiveEntry();
      }
      tar.finish();
    }
  }

  /**
   * The Dockerfiles a build runs, as one text for the build page: Docker builds run a preparation
   * Dockerfile and then the steps' Dockerfile.
   */
  static String dockerfiles(String prepare, String steps) {
    return "# Dockerfile.prepare\n" + prepare + "\n# Dockerfile\n" + steps;
  }

  /**
   * Writes the generated Dockerfile, as it was written, and the command that builds it to the build
   * log, so a failing build can be read against what actually ran. Neither holds a secret: the
   * backend clones the branch itself and copies the checkout in, so no Git token reaches the build.
   */
  static void header(BuildLog log, String title, String dockerfile, List<String> command) {
    log.line("==> " + title + ":");
    dockerfile.lines().forEach(log::line);
    log.line("==> Command: " + String.join(" ", command));
  }
}
