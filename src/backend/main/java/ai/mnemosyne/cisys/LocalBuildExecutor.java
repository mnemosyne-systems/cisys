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
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

/**
 * Runs one local build attempt in a container. The server supplies everything that touches the
 * database, an HTTP request, or a project through {@link BuildExecution}, so this class is plain
 * Java.
 */
final class LocalBuildExecutor {
  private static final System.Logger LOG = System.getLogger(LocalBuildExecutor.class.getName());

  private final BuildRuntime runtime;

  LocalBuildExecutor(BuildRuntime runtime) {
    this.runtime = runtime;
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
    BuildRuntime.StepImages prepareImages = null, stepImages = null;
    try {
      log = ctx.logs().open(id);
      BuildPolicy policy = ctx.policy();
      // Resolved on the build thread before the checkout directory exists, as before the
      // extraction: a missing or undecryptable credential fails this build without a temp tree.
      String token = job.token().get();
      dir = Files.createTempDirectory(checkoutRoot(), "cisys-");
      // The image copies this checkout, so what it gets is what was measured against the limits.
      Path context = Files.createDirectory(dir.resolve("context"));
      Path workspace = context.resolve(Workflow.WORKSPACE);
      revision =
          ctx.workspace().materialize(workspace, token, () -> ctx.cancellation().isCancelled());
      // Read when the build starts, like the limits. A pull request build reads the cache but never
      // saves it, so code from a pull request cannot change what later builds start from. Holds the
      // project's name when its cache is on, else null.
      String cache = ctx.cache() == null ? null : ctx.cache().name();
      if (cache != null) {
        ctx.cache().copyIn(context.resolve(Workflow.CACHE));
        log.line("Cache: $HOME/.cisys/" + cache);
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
      String containerfile =
          podman
              ? "# "
                  + BuildRuntime.baseTag(id)
                  + " is image "
                  + from.id()
                  + ", tagged for this build\n"
                  + workflow.containerfile(
                      BuildRuntime.baseTag(id), !allowlist.isEmpty(), cache, secretValues.keySet())
              : workflow.containerfile(from.id(), !allowlist.isEmpty(), cache);
      // Stored before it runs, so the build page shows what ran, also when it failed.
      String shown =
          podman
              ? containerfile
              : dockerfiles(
                  workflow.prepareContainerfile(from.id(), !allowlist.isEmpty()),
                  workflow.stepsContainerfile(prepare, !allowlist.isEmpty(), cache));
      ctx.progress().dockerfile(shown);
      log.line(
          "Workflow "
              + workflow.name()
              + " on "
              + from.name()
              + " ("
              + from.id().substring(0, 12)
              + ")");
      proxy = ctx.network().start(dir, allowlist, log::line);
      // Read when the build starts, so a changed setting applies to the next build.
      int timeoutSeconds = policy.timeoutMinutes() * 60;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
      BuildRuntime.Streamed result;
      long outputBytes;
      Path artifactDir = null;
      if (podman) {
        runtime.requireSupportedPodman();
        Path file = Files.writeString(dir.resolve("Dockerfile"), containerfile);
        baseTag = BuildRuntime.baseTag(id);
        runtime.tag(from.id(), baseTag);
        List<String> build = runtime.buildCommand(file, name, limits(policy), id, job.builderId());
        if (runtime.systemdCgroups()) {
          slice = BuildRuntime.slice(id);
          build.add("--cgroup-parent=" + slice);
        }
        if (workflow.hasArtifacts()) {
          artifactDir = artifactDirectory(dir);
          build.add("--volume=" + artifactDir + ":" + Workflow.ARTIFACT_DIR + ":rw,Z");
        }
        if (proxy != null) {
          build.add("--volume=" + proxy.directory() + ":" + Workflow.PROXY_DIR + ":ro,Z");
          // SELinux does not let a container connect to a socket that a host process serves, and
          // has no boolean for it. Builds with network therefore run without SELinux labels; they
          // stay rootless, without privileges and without network of their own.
          build.add("--security-opt=label=disable");
        }
        // The values travel in podman's environment, never on its command line.
        Map<String, String> secretEnvironment = new HashMap<>();
        for (Map.Entry<String, String> secret : secretValues.entrySet()) {
          String variable = BuildRunner.SECRET_ENVIRONMENT + secret.getKey();
          secretEnvironment.put(variable, secret.getValue());
          build.add("--secret=id=" + secret.getKey() + ",env=" + variable);
        }
        build.add(context.toString());
        header(log, "Dockerfile", containerfile, build);
        if (ctx.cancellation().isCancelled()) {
          throw new CancellationException();
        }
        result =
            BuildRuntime.stream(
                build,
                timeoutSeconds,
                log,
                policy.logMaxBytes(),
                ctx.cancellation()::start,
                secretEnvironment);
        outputBytes = result.totalBytes();
      } else {
        // The Docker legacy builder enforces the resource flags, but it has no per-RUN network
        // flag. Tools and dependencies are installed first with network, then the steps build
        // from that image with network off. BuildKit ignores the resource flags.
        Path prepareFile =
            Files.writeString(
                dir.resolve("Dockerfile.prepare"),
                workflow.prepareContainerfile(from.id(), !allowlist.isEmpty()));
        List<String> prepareBuild =
            runtime.buildCommand(prepareFile, prepare, limits(policy), id, job.builderId());
        prepareBuild.add(context.toString());
        header(log, "Dockerfile.prepare", Files.readString(prepareFile), prepareBuild);
        if (ctx.cancellation().isCancelled()) {
          throw new CancellationException();
        }
        prepareImages = new BuildRuntime.StepImages(log);
        BuildRuntime.Streamed prepared =
            BuildRuntime.stream(
                prepareBuild,
                BuildRuntime.remainingSeconds(deadline),
                prepareImages,
                policy.logMaxBytes(),
                ctx.cancellation()::start,
                BuildRuntime.LEGACY_BUILDER);
        if (prepared.readerError() != null) {
          captureError = prepared.readerError();
        }
        outputBytes = prepared.totalBytes();
        if (prepared.timeout() || prepared.code() != 0) {
          result = prepared;
        } else {
          Path file =
              Files.writeString(
                  dir.resolve("Dockerfile"),
                  workflow.stepsContainerfile(prepare, !allowlist.isEmpty(), cache));
          List<String> build =
              runtime.buildCommand(file, name, limits(policy), id, job.builderId());
          build.add("--network=none");
          build.add(context.toString());
          header(log, "Dockerfile", Files.readString(file), build);
          if (ctx.cancellation().isCancelled()) {
            throw new CancellationException();
          }
          stepImages = new BuildRuntime.StepImages(log);
          result =
              BuildRuntime.stream(
                  build,
                  BuildRuntime.remainingSeconds(deadline),
                  stepImages,
                  BuildRuntime.remainingLogBytes(policy.logMaxBytes(), prepared),
                  ctx.cancellation()::start,
                  BuildRuntime.LEGACY_BUILDER);
          outputBytes += result.totalBytes();
        }
      }
      log.endOutput();
      if (result.readerError() != null) {
        captureError = result.readerError();
      }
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
      if (result.timeout()) {
        log.line(
            "Build timed out after "
                + policy.timeoutMinutes()
                + (policy.timeoutMinutes() == 1 ? " minute" : " minutes")
                + "; an admin can change the timeout under Settings > Builds");
      } else {
        // The image build stops at the first failing RUN and exits with its exit code.
        exit = result.code();
        status = exit == 0 ? "PASSED" : "FAILED";
        if (exit == 0
            && cache != null
            && !job.requireLocalMirror()
            && !ctx.cancellation().isCancelled()) {
          ctx.cache().save(name, dir, log::line);
        }
      }
      // A timed-out build was killed, possibly while it wrote the archive.
      if (!ctx.cancellation().isCancelled() && !result.timeout() && artifactDir != null) {
        ctx.artifacts().collect(workflow, artifactDir, log::line);
      }
      if (!ctx.cancellation().isCancelled()) {
        ctx.reports().run(workflow, workspace, log::line);
      }
    } catch (Exception e) {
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
        runtime.removeBase(baseTag, slice, ctx.cancellation().process());
      }
      // The image only exists to run the workflow.
      try {
        BuildRuntime.command(List.of(runtime.runtime, "rmi", "-f", name), 60, 4096);
      } catch (Exception ignored) {
      }
      // Docker builds prepare tools and dependencies in an intermediate image.
      if (!runtime.podman()) {
        try {
          BuildRuntime.command(List.of(runtime.runtime, "rmi", "-f", prepare), 60, 4096);
        } catch (Exception ignored) {
        }
        runtime.removeStepImage(stepImages);
        runtime.removeStepImage(prepareImages);
      }
      if (proxy != null) {
        try {
          proxy.close();
        } catch (Exception e) {
          LOG.log(System.Logger.Level.ERROR, "Could not stop the network proxy of build " + id, e);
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
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
    return new BuildOutcome(
        BuildOutcome.Status.valueOf(status), revision, exit, digest, truncated, Instant.now());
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

  private static Path checkoutRoot() {
    return Path.of(System.getProperty("java.io.tmpdir"));
  }

  /** The host directory mounted at {@link Workflow#ARTIFACT_DIR}, writable by the steps' user. */
  static Path artifactDirectory(Path dir) throws java.io.IOException {
    Path artifacts = Files.createDirectory(dir.resolve("artifacts"));
    try {
      // The build's user is mapped to another host user; the parent directory keeps other host
      // users out.
      Files.setPosixFilePermissions(
          artifacts, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
    } catch (UnsupportedOperationException ignored) {
    }
    return artifacts;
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
