/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.arc.Arc;
import io.quarkus.logging.Log;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Queues builds and runs each one in a container, within the configured limits. */
@ApplicationScoped
public class BuildRunner {
  @Inject BuildLogs logs;
  @Inject RepositoryUrlValidator repositoryUrls;
  @Inject RepositoryMirror mirrors;
  @Inject ProjectCredentials projectCredentials;
  @Inject CredentialCipher cipher;

  @Inject ProjectCache caches;
  @Inject NotificationService notifications;
  @Inject BuildMetrics metrics;

  @ConfigProperty(name = "cisys.build.log-max-bytes", defaultValue = "1073741824")
  long logMaxBytes;

  String runtime;

  BuildRuntime.RuntimeCommand commands = BuildRuntime::command;

  private BuildRuntime runtimeInstance;

  /** One runtime instance per process, so its lazy cgroup probe runs at most once. */
  synchronized BuildRuntime runtimeInstance() {
    if (runtimeInstance == null
        || !java.util.Objects.equals(runtimeInstance.runtime, runtime)
        || runtimeInstance.commands != commands) {
      runtimeInstance = new BuildRuntime(runtime, commands);
    }
    return runtimeInstance;
  }

  /** Uses podman when it is installed, otherwise docker. */
  @PostConstruct
  void resolveRuntime() {
    runtime = onPath("podman") ? "podman" : onPath("docker") ? "docker" : "podman";
    Log.infof("Build runner uses the %s container runtime", runtime);
  }

  String runtime() {
    return runtime;
  }

  /** Checks workflow features that depend on the configured runtime. */
  void validateWorkflowSupport(Workflow workflow) {
    if (!"podman".equals(runtime)) {
      if (workflow.hasArtifacts()) {
        throw new Workflow.InvalidWorkflowException("Artifacts are not supported with docker");
      }
      if (workflow.hasSharedWorkspaces()) {
        throw new Workflow.InvalidWorkflowException("Workspaces are not supported with docker");
      }
      if (!workflow.secrets().isEmpty()) {
        throw new Workflow.InvalidWorkflowException("Secrets are not supported with docker");
      }
    }
  }

  private static boolean onPath(String program) {
    for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
      if (!dir.isEmpty() && Files.isExecutable(Path.of(dir, program))) {
        return true;
      }
    }
    return false;
  }

  @ConfigProperty(name = "cisys.build.concurrency", defaultValue = "1")
  int concurrency;

  @ConfigProperty(name = "cisys.build.queue-limit", defaultValue = "100")
  int queueLimit;

  /** An admin's setting replaces the configured limit. */
  int concurrency() {
    Integer v = Settings.current().maxConcurrentBuilds;
    return v != null ? v : concurrency;
  }

  int queueLimit() {
    Integer v = Settings.current().maxQueuedBuilds;
    return v != null ? v : queueLimit;
  }

  @ConfigProperty(name = "cisys.build.max-checkout-mib", defaultValue = "1024")
  int maxCheckoutMib = 1024;

  @ConfigProperty(name = "cisys.build.max-checkout-files", defaultValue = "100000")
  int maxCheckoutFiles = 100000;

  int maxCheckoutMib() {
    Integer v = Settings.current().maxCheckoutMib;
    return v != null ? v : maxCheckoutMib;
  }

  int maxCheckoutFiles() {
    Integer v = Settings.current().maxCheckoutFiles;
    return v != null ? v : maxCheckoutFiles;
  }

  @ConfigProperty(name = "cisys.build.artifacts.max-mib", defaultValue = "100")
  int maxArtifactMib = 100;

  @ConfigProperty(name = "cisys.build.artifacts.max-files", defaultValue = "1000")
  int maxArtifactFiles = 1000;

  int maxArtifactMib() {
    Integer v = Settings.current().maxArtifactMib;
    return v != null ? v : maxArtifactMib;
  }

  int maxArtifactFiles() {
    Integer v = Settings.current().maxArtifactFiles;
    return v != null ? v : maxArtifactFiles;
  }

  @Inject BuildArtifacts artifacts;

  /**
   * Stores what the collect script wrote. The steps could also have written there, so the archive
   * must be a regular file, and is opened without following links; the build's processes have all
   * ended by now. A failure is only logged, as artifacts never change the build's result.
   */
  void collectArtifacts(long id, Workflow workflow, Path dir, Consumer<String> log) {
    Path archive = dir.resolve(Workflow.ARTIFACT_ARCHIVE);
    try {
      java.nio.file.attribute.BasicFileAttributes a;
      try {
        a =
            Files.readAttributes(
                archive,
                java.nio.file.attribute.BasicFileAttributes.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS);
      } catch (java.nio.file.NoSuchFileException e) {
        return;
      }
      if (!a.isRegularFile()) {
        log.accept(
            "==> Artifacts skipped: " + Workflow.ARTIFACT_ARCHIVE + " is not a regular file");
        return;
      }
      int[] limits =
          QuarkusTransaction.requiringNew()
              .call(() -> new int[] {maxArtifactMib(), maxArtifactFiles()});
      ArtifactArchive.Result r;
      try (InputStream in =
          new java.io.BufferedInputStream(
              Files.newInputStream(archive, java.nio.file.LinkOption.NOFOLLOW_LINKS))) {
        r =
            artifacts.store(
                id, workflow.allArtifacts(), in, limits[0] * 1024L * 1024L, limits[1], log);
      }
      log.accept(
          "==> Artifacts: "
              + r.files()
              + (r.files() == 1 ? " file, " : " files, ")
              + String.format(Locale.ROOT, "%.1f", r.bytes() / 1048576.0)
              + " MiB");
    } catch (Exception e) {
      Log.warnf(e, "Artifacts of build %d could not be stored", id);
      log.accept("==> Could not store the artifacts (" + e.getClass().getSimpleName() + ")");
    }
  }

  /** The host directory mounted at {@link Workflow#ARTIFACT_DIR}, writable by the steps' user. */
  static Path artifactDirectory(Path dir) throws IOException {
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

  @ConfigProperty(name = "cisys.build.max-memory-mib", defaultValue = "1024")
  int maxMemoryMib = 1024;

  @ConfigProperty(name = "cisys.build.max-cpus", defaultValue = "1")
  int maxCpus = 1;

  @ConfigProperty(name = "cisys.build.max-pids", defaultValue = "512")
  int maxPids = 512;

  int maxMemoryMib() {
    Integer v = Settings.current().maxBuildMemoryMib;
    return v != null ? v : maxMemoryMib;
  }

  int maxCpus() {
    Integer v = Settings.current().maxBuildCpus;
    return v != null ? v : maxCpus;
  }

  int maxPids() {
    Integer v = Settings.current().maxBuildPids;
    return v != null ? v : maxPids;
  }

  @ConfigProperty(name = "cisys.build.timeout-minutes", defaultValue = "10")
  int timeoutMinutes = 10;

  /** Minutes a build's image build may take. */
  int timeoutMinutes() {
    Integer v = Settings.current().buildTimeoutMinutes;
    return v != null ? v : timeoutMinutes;
  }

  private final ExecutorService executor = Executors.newCachedThreadPool();
  private final Map<Long, Completion> completions = new ConcurrentHashMap<>();

  record Completion(
      Long id,
      Build.Status status,
      String revision,
      Integer exitCode,
      String imageDigest,
      boolean logTruncated,
      Instant finishedAt) {}

  /** Keep the result until its transaction commits; retry persistence, never execution. */
  void complete(Completion result) {
    completions.put(result.id(), result);
    retryCompletions();
  }

  private synchronized void retryCompletions() {
    // After shutdown there is no transaction manager; the next start marks the build failed.
    if (!running()) {
      if (!completions.isEmpty()) {
        Log.warnf(
            "Not saving the result of builds %s: the server has stopped", completions.keySet());
      }
      return;
    }
    for (Completion result : completions.values()) {
      try {
        QuarkusTransaction.requiringNew().run(() -> persistCompletion(result));
        completions.remove(result.id(), result);
      } catch (RuntimeException e) {
        Log.errorf(e, "Could not save result for build %d; will retry", result.id());
      }
    }
  }

  /**
   * Called inside a fresh transaction, also when retrying a failed commit. A cancellation requested
   * meanwhile wins.
   */
  void persistCompletion(Completion r) {
    int updated =
        Build.update(
            "status = case when cancelRequested = true then ?9 else ?1 end, revision = ?2,"
                + " exitCode = case when cancelRequested = true then null else ?3 end,"
                + " imageDigest = ?4, logTruncated = ?5, finishedAt = ?6 where id = ?7 and status = ?8",
            r.status(),
            r.revision(),
            r.exitCode(),
            r.imageDigest(),
            r.logTruncated(),
            r.finishedAt(),
            r.id(),
            Build.Status.RUNNING,
            Build.Status.CANCELLED);
    if (updated == 1) {
      WebhookService.enqueue(r.id());
      if (notifications != null) {
        notifications.enqueueBuildFinished(r.id());
      }
      completedMetric(r.id());
    }
  }

  /** A build this runner executes, with the container command currently running for it. */
  static final class Running {
    volatile boolean cancelled;
    volatile Process process;
  }

  final Map<Long, Running> running = new ConcurrentHashMap<>();

  /**
   * A queued build is cancelled at once; a running one is stopped by the runner executing it. False
   * when it already finished.
   */
  boolean cancel(Long id) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          lockQueue();
          if (Build.update(
                  "status = ?1, finishedAt = ?2, cancelRequested = true where id = ?3 and status = ?4",
                  Build.Status.CANCELLED,
                  Instant.now(),
                  id,
                  Build.Status.QUEUED)
              == 1) {
            completedMetric(id);
            return true;
          }
          return Build.update(
                  "cancelRequested = true where id = ?1 and status = ?2", id, Build.Status.RUNNING)
              == 1;
        });
  }

  /** Cancels the project's queued builds that {@code allowed} accepts, in one locked step. */
  List<Build> cancelQueued(Long projectId, java.util.function.Predicate<Build> allowed) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          lockQueue();
          Instant now = Instant.now();
          List<Build> cancelled = new ArrayList<>();
          for (Build b :
              Build.<Build>list(
                  "projectId = ?1 and status = ?2 order by requestedAt, id",
                  projectId,
                  Build.Status.QUEUED)) {
            if (allowed.test(b)) {
              b.status = Build.Status.CANCELLED;
              b.finishedAt = now;
              b.cancelRequested = true;
              completedMetric(
                  b.location,
                  b.trigger,
                  b.status,
                  BuildMetrics.durationBetween(b.startedAt, b.finishedAt));
              cancelled.add(b);
            }
          }
          return cancelled;
        });
  }

  /** Stops this runner's builds whose cancellation was requested through the API. */
  void stopCancelled() {
    if (running.isEmpty()) {
      return;
    }
    List<Long> ids =
        QuarkusTransaction.requiringNew()
            .call(() ->
                Build.getEntityManager()
                    .createQuery(
                        "select b.id from Build b where b.status = ?1 and b.cancelRequested = true and b.id in ?2",
                        Long.class)
                    .setParameter(1, Build.Status.RUNNING)
                    .setParameter(2, List.copyOf(running.keySet()))
                    .getResultList());
    for (Long id : ids) {
      Running r = running.get(id);
      if (r != null && !r.cancelled) {
        kill(r);
      }
    }
  }

  /**
   * The flag is set before the process is read, and {@link #started} does the reverse, so one of
   * them always stops it.
   */
  void kill(Running r) {
    r.cancelled = true;
    Process p = r.process;
    if (p != null) {
      terminate(p);
    }
  }

  void started(Running r, Process p) {
    r.process = p;
    if (r.cancelled) {
      terminate(p);
    }
  }

  /** SIGTERM first so the runtime removes its build container, then forcibly. */
  private void terminate(Process p) {
    p.destroy();
    Runnable force =
        () -> {
          try {
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
              p.descendants().forEach(ProcessHandle::destroyForcibly);
              p.destroyForcibly();
            }
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        };
    try {
      executor.submit(force);
    } catch (RejectedExecutionException e) {
      p.descendants().forEach(ProcessHandle::destroyForcibly);
      p.destroyForcibly();
    }
  }

  private volatile boolean ready;
  private volatile boolean stopping;

  private void submittedMetric(Build.Location location) {
    if (metrics != null) {
      metrics.submittedAfterCommit(location);
    }
  }

  private void claimedMetric(
      Build.Location location, Build.Trigger trigger, Instant requestedAt, Instant startedAt) {
    if (metrics != null) {
      metrics.claimedAfterCommit(
          location,
          trigger,
          BuildMetrics.Claim.CLAIMED,
          BuildMetrics.durationBetween(requestedAt, startedAt));
    }
  }

  private void completedMetric(long id) {
    if (metrics == null) {
      return;
    }
    Object[] row =
        (Object[])
            Build.getEntityManager()
                .createNativeQuery(
                    "select status, location, trigger, startedat, finishedat"
                        + " from build where id = ?1")
                .setParameter(1, id)
                .getSingleResult();
    BuildMetrics.completedAfterCommit(metrics, row, 0);
  }

  private void completedMetric(
      Build.Location location,
      Build.Trigger trigger,
      Build.Status status,
      Duration executionDuration) {
    if (metrics != null) {
      metrics.completedAfterCommit(location, trigger, status, executionDuration);
    }
  }

  /** Serialize admission and claims in the database, including the capacity check. */
  static void lockQueue() {
    Build.getEntityManager()
        .createNativeQuery("select 1 from pg_advisory_xact_lock(1128878931)")
        .getSingleResult();
  }

  void recover(@Observes StartupEvent event) {
    if (concurrency < 1 || queueLimit < 1) {
      throw new IllegalArgumentException("Build concurrency and queue limit must be positive");
    }
    if (maxCheckoutMib < 1 || maxCheckoutFiles < 1) {
      throw new IllegalArgumentException("Checkout size and file limits must be positive");
    }
    if (maxMemoryMib < 1 || maxCpus < 1 || maxPids < 1) {
      throw new IllegalArgumentException("Build memory, CPU and process limits must be positive");
    }
    if (timeoutMinutes < 1) {
      throw new IllegalArgumentException("Build timeout must be positive");
    }
    cleanupOrphans();
    // LOCAL builds belong to this server and are failed as before. REMOTE builds are owned by an
    // agent lease and are left to the ownership reaper after its startup grace.
    List<Build> interrupted =
        QuarkusTransaction.requiringNew()
            .call(() ->
                Build.<Build>list(
                    "status = ?1 and location = ?2", Build.Status.RUNNING, Build.Location.LOCAL));
    for (Build build : interrupted) {
      Long id = build.id;
      boolean cancelled = build.cancelRequested;
      Throwable failure =
          logs.appendLine(id, cancelled ? "Build cancelled" : "Server restarted during build");
      if (failure != null) {
        Log.errorf(failure, "Could not append to the log of build %d", id);
      }
      QuarkusTransaction.requiringNew()
          .run(() -> {
            Build b = Build.findById(id);
            b.status = cancelled ? Build.Status.CANCELLED : Build.Status.FAILED;
            b.finishedAt = Instant.now();
            if (failure != null) {
              b.logTruncated = true;
            }
            if (!cancelled) {
              WebhookService.enqueue(id, WebhookService.SERVER_RESTART);
              if (notifications != null) {
                notifications.enqueueBuildFinished(id, NotificationService.SERVER_RESTART);
              }
            }
            completedMetric(
                b.location,
                b.trigger,
                b.status,
                BuildMetrics.durationBetween(b.startedAt, b.finishedAt));
            for (BuildJobExecution job : BuildJobExecution.of(id)) {
              if (job.status == BuildJobExecution.Status.RUNNING) {
                Throwable jobFailure =
                    logs.appendJobLine(
                        job.id, cancelled ? "Build cancelled" : "Server restarted during build");
                job.status =
                    cancelled
                        ? BuildJobExecution.Status.CANCELLED
                        : BuildJobExecution.Status.FAILED;
                job.finishedAt = b.finishedAt;
                if (jobFailure != null) {
                  job.logTruncated = true;
                }
              } else if (job.status == BuildJobExecution.Status.QUEUED) {
                job.status = BuildJobExecution.Status.SKIPPED;
                job.finishedAt = b.finishedAt;
              }
            }
          });
    }
    ready = true;
  }

  /** Containers a previous runner process left behind when it did not get to remove them. */
  List<String> staleContainers() {
    return runtimeInstance().staleContainers();
  }

  /** Removes one stale build container. */
  void removeContainer(String name) {
    runtimeInstance().removeContainer(name);
  }

  /** The parent slice of every build's slice. */
  static final String BUILDS_SLICE = "cisys-build.slice";

  /** Podman 4's builder cannot read the heredocs in the generated Containerfiles. */
  void requireSupportedPodman() throws Exception {
    runtimeInstance().requireSupportedPodman();
  }

  /** True from Podman 5 on, and for a version that cannot be read. */
  static boolean supportedPodman(String version) {
    return BuildRuntime.supportedPodman(version);
  }

  private volatile Boolean systemdCgroups;

  /** Whether Podman manages cgroups with systemd, so builds can run in a slice of their own. */
  boolean systemdCgroups() {
    Boolean v = systemdCgroups;
    if (v == null) {
      v = runtimeInstance().systemdCgroups();
      systemdCgroups = v;
    }
    return v;
  }

  /** Stops a systemd slice, and so every process in it, of this user's manager. */
  private void stopSlice(String slice) throws Exception {
    runtimeInstance().stopSlice(slice);
  }

  /** Images of builds a previous runner process did not get to remove. */
  List<String> staleImages() {
    return runtimeInstance().staleImages();
  }

  /** A base tag is only untagged: the image it names may have no other name, and stays. */
  void removeImage(String name) {
    runtimeInstance().removeImage(name);
  }

  /** Root of the checkout directories created by a build. */
  Path checkoutRoot() {
    return Path.of(System.getProperty("java.io.tmpdir"));
  }

  /**
   * Best-effort cleanup of a previous runner process. A failure is logged and does not stop
   * startup.
   */
  private void cleanupOrphans() {
    try {
      cleanupOrphansUnchecked();
    } catch (RuntimeException e) {
      Log.warn("Could not clean up orphaned runner state", e);
    }
  }

  private void cleanupOrphansUnchecked() {
    // RUN processes of builds a previous process did not stop.
    if ("podman".equals(runtime) && systemdCgroups()) {
      try {
        stopSlice(BUILDS_SLICE);
      } catch (Exception e) {
        Log.warnf(e, "Could not stop orphaned build processes");
      }
    }
    try {
      for (String name : staleContainers()) {
        try {
          removeContainer(name);
          Log.infof("Removed orphaned build container %s", name);
        } catch (Exception e) {
          Log.warnf(e, "Could not remove orphaned build container %s", name);
        }
      }
    } catch (RuntimeException e) {
      Log.warn("Could not list orphaned build containers", e);
    }
    try {
      for (String image : staleImages()) {
        try {
          removeImage(image);
          Log.infof("Removed orphaned build image %s", image);
        } catch (Exception e) {
          Log.warnf(e, "Could not remove orphaned build image %s", image);
        }
      }
    } catch (RuntimeException e) {
      Log.warn("Could not list orphaned build images", e);
    }
    Path root = checkoutRoot();
    if (!Files.isDirectory(root)) {
      return;
    }
    try (var entries = Files.list(root)) {
      for (Path path :
          entries.filter(p -> p.getFileName().toString().startsWith("cisys-")).toList()) {
        try {
          if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path);
          } else {
            BuildRuntime.delete(path);
          }
        } catch (Exception e) {
          Log.warnf(e, "Could not remove stale checkout %s", path);
        }
      }
    } catch (Exception e) {
      Log.warnf(e, "Could not list stale checkouts in %s", root);
    }
  }

  Build submit(Long projectId, String actor, String url, BuildResource.RunRequest request) {
    return submit(
        projectId,
        actor,
        url,
        request.branch(),
        request.credentialRef(),
        null,
        Build.Trigger.MANUAL,
        null,
        null,
        null);
  }

  /**
   * Queues one build. The poller passes the commit as {@code revision}; a manual request leaves it
   * null so the checkout follows the branch tip. A pull request build always stores the provider
   * and number that created it, and never receives a credential reference.
   */
  Build submit(
      Long projectId,
      String actor,
      String url,
      String branch,
      String credentialRef,
      String revision,
      Build.Trigger trigger,
      String triggerActor,
      Integer pullRequest,
      String pullRequestProvider) {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            insert(
                projectId,
                actor,
                url,
                branch,
                credentialRef,
                revision,
                trigger,
                triggerActor,
                pullRequest,
                pullRequestProvider));
  }

  /** {@link #submit} inside the caller's transaction, so the caller can commit more with it. */
  Build insert(
      Long projectId,
      String actor,
      String url,
      String branch,
      String credentialRef,
      String revision,
      Build.Trigger trigger,
      String triggerActor,
      Integer pullRequest,
      String pullRequestProvider) {
    Build.Trigger kind = trigger == null ? Build.Trigger.MANUAL : trigger;
    lockQueue();
    Project project = Project.findById(projectId);
    if (project == null) {
      throw new jakarta.ws.rs.NotFoundException();
    }
    if (Build.count("status", Build.Status.QUEUED) >= queueLimit()) {
      throw queueFull();
    }
    Build b = new Build();
    b.projectId = projectId;
    b.number = Build.nextNumber(projectId);
    b.requestedBy = actor;
    b.status = Build.Status.QUEUED;
    b.requestedAt = Instant.now();
    b.repositoryUrl = url;
    b.branch = branch;
    b.credentialRef = kind == Build.Trigger.PULL_REQUEST ? null : credentialRef;
    b.revision = revision;
    b.trigger = kind;
    b.triggerActor = triggerActor;
    b.pullRequest = kind == Build.Trigger.PULL_REQUEST ? pullRequest : null;
    b.pullRequestProvider = kind == Build.Trigger.PULL_REQUEST ? pullRequestProvider : null;
    // Snapshot the project's current location. A pull request build is always local.
    b.location =
        kind == Build.Trigger.PULL_REQUEST || project.buildLocation == null
            ? Build.Location.LOCAL
            : project.buildLocation;
    b.persist();
    submittedMetric(b.location);
    return b;
  }

  /** A pull request submission, and whether it created a new build or matched an existing one. */
  record Submission(Build build, boolean created) {}

  /**
   * Queues a pull request build, or succeeds without queueing when the project already has a usable
   * build for the same commit. A usable build is any non-cancelled build, whatever its trigger, so
   * a cancelled pull request row never masks a live poll or manual build. When the only build is a
   * pull request row that this poller cancelled before it started, that row is revived instead of
   * inserting a duplicate, which the partial unique index would reject anyway. Builds cancelled on
   * request or after they started keep the existing no-retry policy. The check and the insert share
   * the queue lock, and the partial unique index protects them across instances. The credential
   * reference is always null.
   */
  Submission submitPullRequest(
      Long projectId, String url, String branch, String revision, int number, String provider) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          lockQueue();
          if (Project.findById(projectId) == null) {
            throw new jakarta.ws.rs.NotFoundException();
          }
          List<Build> existing =
              Build.<Build>find("projectId = ?1 and revision = ?2 order by id", projectId, revision)
                  .list();
          for (Build b : existing) {
            if (b.status != Build.Status.CANCELLED) {
              return new Submission(b, false);
            }
          }
          Build revivable =
              existing.stream().filter(BuildRunner::revivablePullRequest).findFirst().orElse(null);
          if (revivable == null) {
            if (!existing.isEmpty()) {
              // A finished or intentionally cancelled build covers the revision, like before.
              return new Submission(existing.get(0), false);
            }
            if (Build.count("status", Build.Status.QUEUED) >= queueLimit()) {
              throw queueFull();
            }
            Build b = new Build();
            b.projectId = projectId;
            b.number = Build.nextNumber(projectId);
            b.requestedBy = "poll";
            b.status = Build.Status.QUEUED;
            b.requestedAt = Instant.now();
            b.repositoryUrl = url;
            b.branch = branch;
            b.credentialRef = null;
            b.revision = revision;
            b.trigger = Build.Trigger.PULL_REQUEST;
            b.triggerActor = "pull-request";
            b.pullRequest = number;
            b.pullRequestProvider = provider;
            b.location = Build.Location.LOCAL;
            b.persist();
            submittedMetric(b.location);
            return new Submission(b, true);
          }
          if (Build.count("status", Build.Status.QUEUED) >= queueLimit()) {
            throw queueFull();
          }
          revivable.status = Build.Status.QUEUED;
          revivable.requestedAt = Instant.now();
          revivable.finishedAt = null;
          revivable.repositoryUrl = url;
          revivable.branch = branch;
          revivable.credentialRef = null;
          revivable.cancelRequested = false;
          revivable.pullRequest = number;
          revivable.pullRequestProvider = provider;
          revivable.location = Build.Location.LOCAL;
          submittedMetric(revivable.location);
          return new Submission(revivable, true);
        });
  }

  /** A queued pull request row this poller cancelled before it ever started. */
  private static boolean revivablePullRequest(Build b) {
    return b.status == Build.Status.CANCELLED
        && b.trigger == Build.Trigger.PULL_REQUEST
        && b.startedAt == null
        && !b.cancelRequested;
  }

  private static WebApplicationException queueFull() {
    return new WebApplicationException(
        jakarta.ws.rs.core.Response.status(429)
            .type(jakarta.ws.rs.core.MediaType.APPLICATION_JSON)
            .entity(Map.of("error", "Build queue is full. Try again later."))
            .build());
  }

  /**
   * Cancels every queued pull request build of the project whose revision no currently eligible
   * pull request needs, and clears the submitted marker of the cursors that still point at it so a
   * returning head is submitted again. Running and terminal builds and poll or manual builds are
   * never touched. Runs on every successful discovery pass and is idempotent. Returns the number of
   * cancelled builds.
   */
  int reconcilePullRequestBuilds(Long projectId, Set<String> eligibleRevisions) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          lockQueue();
          List<Build> queued =
              Build.<Build>find(
                      "projectId = ?1 and trigger = ?2 and status = ?3",
                      projectId,
                      Build.Trigger.PULL_REQUEST,
                      Build.Status.QUEUED)
                  .list();
          int cancelled = 0;
          for (Build b : queued) {
            if (eligibleRevisions.contains(b.revision)) {
              continue;
            }
            // Only a build that is still QUEUED is cancelled; a build that started meanwhile is
            // left alone, and its cursor is not reset.
            Instant finishedAt = Instant.now();
            if (Build.update(
                    "status = ?1, finishedAt = ?2 where id = ?3 and status = ?4",
                    Build.Status.CANCELLED,
                    finishedAt,
                    b.id,
                    Build.Status.QUEUED)
                == 1) {
              cancelled++;
              completedMetric(Build.Location.LOCAL, b.trigger, Build.Status.CANCELLED, null);
              ProjectPullRequest.update(
                  "lastSubmittedRevision = null where projectId = ?1 and lastSubmittedRevision = ?2",
                  projectId,
                  b.revision);
            }
          }
          return cancelled;
        });
  }

  /** Committed RUNNING LOCAL rows reserve local slots before any task is handed to the executor. */
  Build claim() {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          lockQueue();
          if (Build.count(
                  "status = ?1 and location = ?2", Build.Status.RUNNING, Build.Location.LOCAL)
              >= concurrency()) {
            return null;
          }
          Build b =
              Build.<Build>find(
                      "status = ?1 and location = ?2 order by requestedAt, id",
                      Build.Status.QUEUED,
                      Build.Location.LOCAL)
                  .firstResult();
          if (b == null) {
            return null;
          }
          int changed =
              Build.update(
                  "status = ?1, startedAt = ?2 where id = ?3 and status = ?4 and location = ?5",
                  Build.Status.RUNNING,
                  Instant.now(),
                  b.id,
                  Build.Status.QUEUED,
                  Build.Location.LOCAL);
          if (changed != 1) {
            return null;
          }
          Build.getEntityManager().refresh(b);
          claimedMetric(b.location, b.trigger, b.requestedAt, b.startedAt);
          return b;
        });
  }

  @io.quarkus.scheduler.Scheduled(
      every = "1s",
      concurrentExecution = io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP)
  synchronized void dispatch() {
    if (!ready || stopping) {
      return;
    }
    try {
      retryCompletions();
      stopCancelled();
      Build b;
      while ((b = claim()) != null) {
        Build task = b;
        try {
          schedule(() -> execute(task));
        } catch (RejectedExecutionException e) {
          QuarkusTransaction.requiringNew()
              .run(() ->
                  Build.update(
                      "status = ?1, startedAt = null where id = ?2 and status = ?3",
                      Build.Status.QUEUED,
                      task.id,
                      Build.Status.RUNNING));
          throw e;
        }
      }
    } catch (RuntimeException e) {
      Log.error("Build queue dispatch failed; will retry", e);
    }
  }

  /** Hands a claimed build to the executor. Overridden in tests to simulate a rejected schedule. */
  void schedule(Runnable task) {
    executor.submit(task);
  }

  void execute(Build b) {
    long id = b.id;
    Running handle = new Running();
    running.put(id, handle);
    try {
      boolean pullRequest = b.trigger == Build.Trigger.PULL_REQUEST;
      Path localMirror = mirrorFor(b);
      BuildJob job =
          new BuildJob(
              id,
              b.repositoryUrl,
              b.branch,
              b.revision,
              localMirror,
              pullRequest,
              null,
              () -> {
                Project project =
                    QuarkusTransaction.requiringNew()
                        .call(() -> Project.<Project>findById(b.projectId));
                return tokenFor(b, project);
              });
      BuildPolicy policy =
          new BuildPolicy(
              () ->
                  QuarkusTransaction.requiringNew()
                      .call(() ->
                          new int[] {
                            maxCheckoutMib(),
                            maxCheckoutFiles(),
                            maxMemoryMib(),
                            maxCpus(),
                            maxPids(),
                            timeoutMinutes()
                          }),
              () -> logMaxBytes,
              () -> QuarkusTransaction.requiringNew().call(NetworkHost::allowlist),
              () ->
                  QuarkusTransaction.requiringNew()
                      .call(() -> {
                        Set<String> names = new HashSet<>();
                        AllowedImage.<AllowedImage>listAll().forEach(i -> names.add(i.name));
                        return names;
                      }));
      BuildExecution ctx =
          new BuildExecution(
              policy,
              logs::open,
              new Progress(id),
              new Cancellation(id, handle),
              (workspace, token, cancelled) ->
                  prepareWorkspace(
                      workspace,
                      job.url(),
                      job.branch(),
                      token,
                      job.expectedRevision(),
                      job.localMirror(),
                      policy.checkoutMib(),
                      policy.checkoutFiles(),
                      cancelled,
                      job.requireLocalMirror()),
              cacheFor(b.projectId),
              names -> secrets(b.projectId, names),
              (workflow, checkout, log) ->
                  runReports(id, workflow, checkout, b.trigger == Build.Trigger.PULL_REQUEST, log),
              (workflow, artifactDir, log) -> collectArtifacts(id, workflow, artifactDir, log),
              (dir, allowlist, log) -> network(dir, allowlist, log),
              BuildRunner::running,
              metrics == null ? BuildExecution.PhaseObserver.NOOP : metrics,
              new JobLifecycle(id));
      BuildOutcome outcome = new LocalBuildExecutor(runtimeInstance()).execute(job, ctx);
      complete(
          new Completion(
              id,
              Build.Status.valueOf(outcome.status().name()),
              outcome.revision(),
              outcome.exitCode(),
              outcome.imageDigest(),
              outcome.logTruncated(),
              outcome.finishedAt()));
    } catch (RuntimeException e) {
      // The executor catches everything; this is only a guard so a build can never stay RUNNING.
      Log.errorf(e, "Build %d failed outside the executor", id);
      running.remove(id, handle);
      complete(
          new Completion(id, Build.Status.FAILED, b.revision, null, null, true, Instant.now()));
    }
  }

  /** Writes the fields a running build shows before it finishes. */
  final class Progress implements BuildProgress {
    private final long id;

    Progress(long id) {
      this.id = id;
    }

    @Override
    public void revision(String value) {
      QuarkusTransaction.requiringNew()
          .run(() -> Build.update("revision = ?1 where id = ?2", value, id));
    }

    @Override
    public void workflow(String text) {
      QuarkusTransaction.requiringNew()
          .run(() -> Build.update("workflow = ?1 where id = ?2", text, id));
    }

    @Override
    public void image(String name) {
      QuarkusTransaction.requiringNew()
          .run(() -> Build.update("image = ?1 where id = ?2", name, id));
    }

    @Override
    public void dockerfile(String text) {
      QuarkusTransaction.requiringNew()
          .run(() -> Build.update("dockerfile = ?1 where id = ?2", text, id));
    }
  }

  private static final JsonMapper JSON = new JsonMapper();

  /** Persists independent job rows and opens per-job logs during a local build attempt. */
  final class JobLifecycle implements BuildExecution.JobObserver {
    private final long buildId;
    private final List<Long> jobIds = new ArrayList<>();

    JobLifecycle(long buildId) {
      this.buildId = buildId;
    }

    @Override
    public void planned(List<BuildExecution.PlannedJob> jobs) {
      List<Long> created =
          QuarkusTransaction.requiringNew()
              .call(() -> {
                List<Long> ids = new ArrayList<>(jobs.size());
                for (BuildExecution.PlannedJob pj : jobs) {
                  BuildJobExecution row = new BuildJobExecution();
                  row.buildId = buildId;
                  row.position = pj.position();
                  row.name = pj.name();
                  row.needs = encodeNeeds(pj.needs());
                  row.status = BuildJobExecution.Status.QUEUED;
                  row.timeoutMinutes = pj.timeoutMinutes();
                  row.persist();
                  ids.add(row.id);
                }
                return ids;
              });
      jobIds.clear();
      jobIds.addAll(created);
    }

    @Override
    public BuildLog openLog(int position, String name) {
      if (position < 0 || position >= jobIds.size()) {
        return null;
      }
      return logs.openJob(jobIds.get(position));
    }

    @Override
    public void started(int position, Instant startedAt) {
      if (position < 0 || position >= jobIds.size()) {
        return;
      }
      long jobId = jobIds.get(position);
      QuarkusTransaction.requiringNew()
          .run(() ->
              BuildJobExecution.update(
                  "status = ?1, startedAt = ?2 where id = ?3",
                  BuildJobExecution.Status.RUNNING,
                  startedAt,
                  jobId));
    }

    @Override
    public void finished(
        int position,
        BuildExecution.JobStatus status,
        Integer exitCode,
        boolean logTruncated,
        Instant finishedAt) {
      if (position < 0 || position >= jobIds.size()) {
        return;
      }
      long jobId = jobIds.get(position);
      BuildJobExecution.Status mapped = BuildJobExecution.Status.valueOf(status.name());
      QuarkusTransaction.requiringNew()
          .run(() ->
              BuildJobExecution.update(
                  "status = ?1, exitCode = ?2, logTruncated = ?3, finishedAt = ?4 where id = ?5",
                  mapped,
                  exitCode,
                  logTruncated,
                  finishedAt,
                  jobId));
    }

    private static String encodeNeeds(List<String> needs) {
      if (needs == null || needs.isEmpty()) {
        return null;
      }
      try {
        return JSON.writeValueAsString(needs);
      } catch (JacksonException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /** The cancellation and lifecycle state of one build attempt. */
  final class Cancellation implements BuildCancellation {
    private final long id;
    private final Running handle;

    Cancellation(long id, Running handle) {
      this.id = id;
      this.handle = handle;
    }

    @Override
    public boolean isCancelled() {
      return handle.cancelled;
    }

    @Override
    public void start(Process process) {
      started(handle, process);
    }

    @Override
    public Process process() {
      return handle.process;
    }

    @Override
    public boolean confirmCancelled() {
      boolean cancelled = handle.cancelled;
      if (!cancelled && running()) {
        try {
          cancelled =
              QuarkusTransaction.requiringNew()
                  .call(() -> Build.count("id = ?1 and cancelRequested = true", id) > 0);
        } catch (RuntimeException e) {
          Log.warnf(e, "Could not check whether build %d was cancelled", id);
        }
      }
      return cancelled;
    }

    @Override
    public void detach() {
      running.remove(id, handle);
    }

    @Override
    public boolean serverStopping() {
      return stopping;
    }
  }

  /** The project cache, or null when the build has no project. */
  BuildExecution.BuildCache cacheFor(Long projectId) {
    if (projectId == null) {
      return null;
    }
    return new BuildExecution.BuildCache() {
      private boolean resolved;
      private String name;

      @Override
      public synchronized String name() {
        if (!resolved) {
          resolved = true;
          name =
              QuarkusTransaction.requiringNew()
                  .call(() -> {
                    Project p = Project.findById(projectId);
                    return p == null || !p.cache ? null : p.name;
                  });
        }
        return name;
      }

      @Override
      public void copyIn(Path context) throws Exception {
        caches.copyIn(projectId, context);
      }

      @Override
      public void save(String image, Path dir, Consumer<String> log) {
        saveCache(projectId, image, dir, log);
      }
    };
  }

  /**
   * The mirror a build checks out from, or null to clone from the repository. Poll, pull request
   * and scheduled builds always use it. A manual build uses it when {@link
   * Settings#mirrorManualBuilds} is on: the mirror is fetched first, so the build gets the branch's
   * current tip, and a failed fetch falls back to the repository.
   */
  Path mirrorFor(Build b) {
    if (b.trigger == Build.Trigger.POLL
        || b.trigger == Build.Trigger.PULL_REQUEST
        || b.trigger == Build.Trigger.SCHEDULE) {
      return mirrors.path(b.projectId);
    }
    Project p =
        QuarkusTransaction.requiringNew()
            .call(() ->
                Settings.current().mirrorManualBuilds
                    ? Project.<Project>findById(b.projectId)
                    : null);
    if (p == null) {
      return null;
    }
    java.util.concurrent.locks.ReentrantLock lock = mirrors.lock(p.id);
    lock.lock();
    try {
      mirrors.fetch(p);
      return mirrors.path(p.id);
    } catch (Exception e) {
      Log.warnf("Project %d: could not fetch the mirror; cloning from the repository: %s", p.id, e);
      return null;
    } finally {
      lock.unlock();
    }
  }

  /** Prefixes the environment variable podman reads a secret from. */
  static final String SECRET_ENVIRONMENT = "CISYS_SECRET_";

  /**
   * The decrypted values of the project secrets {@code names}. A missing secret fails the build, as
   * does one that cannot be decrypted; the message never holds a value.
   */
  Map<String, String> secrets(Long projectId, java.util.Set<String> names) {
    Map<String, byte[]> stored =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Map<String, byte[]> found = new java.util.HashMap<>();
              if (projectId != null) {
                ProjectSecret.of(projectId).forEach(s -> found.put(s.name, s.value));
              }
              return found;
            });
    Map<String, String> values = new java.util.LinkedHashMap<>();
    for (String name : names) {
      byte[] value = stored.get(name);
      if (value == null) {
        throw new IllegalArgumentException("The project has no secret " + name);
      }
      try {
        values.put(name, cipher.decrypt(value, ProjectSecret.context(projectId, name)));
      } catch (CredentialCipher.CredentialException e) {
        throw new IllegalArgumentException("Secret " + name + " cannot be decrypted");
      }
    }
    return values;
  }

  /**
   * The token a build fetches with. A pull request build never gets one. Otherwise a queued team
   * reference is resolved only against the same team and repository URL; rotating the token applies
   * to queued builds, but a team change fails the build before credentials are used.
   */
  String tokenFor(Build b, Project project) {
    if (b.trigger == Build.Trigger.PULL_REQUEST || project == null) {
      return null;
    }
    return projectCredentials.token(project, b.credentialRef, b.repositoryUrl);
  }

  @Inject HostResolver resolver;

  @ConfigProperty(name = "cisys.build.network.ports", defaultValue = "443")
  String networkPorts;

  @ConfigProperty(name = "quarkus.datasource.jdbc.url")
  Optional<String> datasourceUrl;

  @ConfigProperty(name = "quarkus.oidc.auth-server-url")
  Optional<String> oidcUrl;

  @ConfigProperty(name = "cisys.keycloak.url")
  Optional<String> keycloakUrl;

  @ConfigProperty(name = "quarkus.http.host")
  Optional<String> httpHost;

  /**
   * Starts the build's egress proxy in {@code dir}, or returns null when the allowlist is empty.
   * Anything that keeps the proxy from enforcing its rules fails the build; a build never falls
   * back to unrestricted networking.
   */
  EgressProxy network(
      Path dir, NetworkAllowlist allowlist, java.util.function.Consumer<String> log) {
    if (allowlist.isEmpty()) {
      return null;
    }
    // Docker's build only forwards SSH agent sockets, so its steps cannot reach the proxy.
    if (!"podman".equals(runtime)) {
      throw new IllegalArgumentException("Network access is not supported with " + runtime);
    }
    try {
      EgressProxy.Policy policy = networkPolicy(allowlist);
      // What the proxy will allow, so a denied or unreachable host can be read against it.
      log.accept(
          "==> Network: HTTPS through the proxy to "
              + String.join(", ", allowlist.entries())
              + " on port"
              + (policy.ports().size() == 1 ? " " : "s ")
              + policy.ports().stream()
                  .sorted()
                  .map(String::valueOf)
                  .collect(java.util.stream.Collectors.joining(", ")));
      return EgressProxy.start(dir.resolve("proxy"), policy, resolver, EgressProxy.TCP, log);
    } catch (Exception e) {
      Log.errorf(e, "Could not start the network proxy");
      throw new IllegalArgumentException("Network access could not be set up");
    }
  }

  /**
   * The allowlist plus the backend's own addresses and the internal services it uses, which are
   * always denied.
   */
  EgressProxy.Policy networkPolicy(NetworkAllowlist allowlist) throws Exception {
    Set<Integer> ports = new HashSet<>();
    for (String p : networkPorts.split(",")) {
      if (p.isBlank()) {
        continue;
      }
      int port = Integer.parseInt(p.strip());
      if (port < 1 || port > 65535) {
        throw new IllegalArgumentException("Invalid cisys.build.network.ports");
      }
      ports.add(port);
    }
    Set<String> hosts = new HashSet<>();
    for (Optional<String> u : List.of(datasourceUrl, oidcUrl, keycloakUrl)) {
      u.ifPresent(v -> hosts.addAll(hostsOf(v)));
    }
    httpHost.ifPresent(h -> hosts.add(h.strip()));
    hosts.removeIf(h -> h.isEmpty() || h.equals("0.0.0.0") || h.equals("::"));
    Set<java.net.InetAddress> addresses = new HashSet<>();
    for (var nic : Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
      addresses.addAll(Collections.list(nic.getInetAddresses()));
    }
    for (String h : hosts) {
      java.net.InetAddress literal = NetworkAllowlist.literal(h);
      addresses.addAll(literal != null ? List.of(literal) : List.of(resolver.resolve(h)));
    }
    return new EgressProxy.Policy(allowlist, ports, hosts, addresses);
  }

  /** The host names in a URL such as {@code jdbc:postgresql://a:5432,b:5432/db}. */
  static List<String> hostsOf(String url) {
    int start = url.indexOf("//");
    if (start < 0) {
      return List.of();
    }
    String authority = url.substring(start + 2).split("[/?#]", 2)[0];
    authority = authority.substring(authority.lastIndexOf('@') + 1);
    List<String> hosts = new ArrayList<>();
    for (String part : authority.split(",")) {
      String h =
          part.startsWith("[")
              ? part.substring(1, Math.max(1, part.indexOf(']')))
              : part.replaceFirst(":[0-9]*$", "");
      if (!h.isBlank()) {
        hosts.add(h.toLowerCase(Locale.ROOT));
      }
    }
    return hosts;
  }

  /** For tests waiting for the queue to drain. */
  boolean hasPendingBuilds() {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            Build.count("status in ?1", List.of(Build.Status.QUEUED, Build.Status.RUNNING)) > 0);
  }

  /**
   * Prepares a build workspace from the project's local mirror (a {@code file:} URI) or from the
   * network, then checks out the requested revision. Package-private so a test can exercise the
   * mirror path without a container.
   */
  String prepareWorkspace(
      Path workspace,
      String url,
      String branch,
      String token,
      String expectedRevision,
      Path localMirror,
      int maxCheckoutMib,
      int maxCheckoutFiles,
      java.util.function.BooleanSupplier cancelled)
      throws Exception {
    return prepareWorkspace(
        workspace,
        url,
        branch,
        token,
        expectedRevision,
        localMirror,
        maxCheckoutMib,
        maxCheckoutFiles,
        cancelled,
        false);
  }

  /**
   * As above. A pull request build passes {@code requireLocalMirror} so a missing mirror fails the
   * build instead of falling back to a remote fetch, which could use a project credential.
   */
  String prepareWorkspace(
      Path workspace,
      String url,
      String branch,
      String token,
      String expectedRevision,
      Path localMirror,
      int maxCheckoutMib,
      int maxCheckoutFiles,
      java.util.function.BooleanSupplier cancelled,
      boolean requireLocalMirror)
      throws Exception {
    String cloneUrl;
    UsernamePasswordCredentialsProvider credentials = null;
    if (localMirror != null && Files.isDirectory(localMirror)) {
      cloneUrl = localMirror.toUri().toString();
    } else {
      if (requireLocalMirror) {
        throw new IllegalArgumentException(
            "The repository mirror is missing; a pull request build cannot run");
      }
      if (localMirror != null) {
        Log.infof("The repository mirror is missing; fetching the commit from the repository");
      }
      // Checked again here because DNS can change after the project was saved.
      cloneUrl = RepositoryUrls.cloneUrl(url);
      repositoryUrls.validate(cloneUrl);
      if (token != null) {
        credentials = new UsernamePasswordCredentialsProvider("oauth2", token);
      }
    }
    return Checkout.fetch(
        workspace,
        cloneUrl,
        branch,
        credentials,
        repositoryUrls.verifyTls(url),
        maxCheckoutMib,
        maxCheckoutFiles,
        expectedRevision,
        cancelled);
  }

  @Inject jakarta.enterprise.inject.Instance<ReportType> reportTypes;

  /**
   * Runs the reports the workflow asks for, in workflow order, against the checkout and stores each
   * one with the build. A report that fails or has no registered type is noted in the log; neither
   * changes the build's result.
   */
  void runReports(
      Long id,
      Workflow workflow,
      Path checkout,
      boolean pullRequest,
      java.util.function.Consumer<String> log) {
    if (workflow.reports() == null) {
      return;
    }
    Map<String, ReportType> types = new HashMap<>();
    Map<String, ReportType> byClass = new HashMap<>();
    for (ReportType t : reportTypes) {
      types.put(t.type(), t);
      byClass.put(io.quarkus.arc.ClientProxy.unwrap(t).getClass().getName(), t);
    }
    // An admin's setting names the class that runs a type, and gives it its variables.
    Map<String, ReportPlugin> plugins = new HashMap<>();
    QuarkusTransaction.requiringNew()
        .run(() -> ReportPlugin.<ReportPlugin>listAll().forEach(p -> plugins.put(p.type, p)));
    for (Map.Entry<String, List<Map<String, String>>> e : workflow.reports().entrySet()) {
      ReportPlugin plugin = plugins.get(e.getKey());
      ReportType type = plugin == null ? types.get(e.getKey()) : byClass.get(plugin.className);
      Map<String, String> variables = plugin == null ? Map.of() : plugin.variableMap();
      for (Map<String, String> options : e.getValue()) {
        String name = options.get("name");
        if (type == null) {
          log.accept("Report " + name + " skipped: no report type " + e.getKey());
          continue;
        }
        if (type.runsOnHost() && plugin == null) {
          log.accept("Report " + name + " skipped: an admin has not set up " + e.getKey());
          continue;
        }
        if (type.runsOnHost() && pullRequest) {
          log.accept("Report " + name + " skipped: pull request builds do not run " + e.getKey());
          continue;
        }
        try {
          ReportType.Report report =
              type.run(new ReportType.Context(checkout, workflow, Map.copyOf(options), variables));
          if (report == null || report.format() == null || report.content() == null) {
            throw new IllegalStateException("the report type returned no content");
          }
          String content = report.content();
          boolean truncated = content.length() > BuildReport.MAX_CONTENT;
          String kept = truncated ? content.substring(0, BuildReport.MAX_CONTENT) : content;
          QuarkusTransaction.requiringNew()
              .run(() -> {
                BuildReport r = new BuildReport();
                r.buildId = id;
                r.type = e.getKey();
                r.name = name;
                r.format = report.format();
                r.content = kept;
                r.truncated = truncated;
                r.createdAt = Instant.now();
                r.persist();
              });
          log.accept("Report " + name + " done");
        } catch (Exception ex) {
          Log.warnf(ex, "Report %s of build %d failed", name, id);
          log.accept("Report " + name + " failed: " + ex.getClass().getSimpleName());
        }
      }
    }
  }

  /**
   * Takes {@value Workflow#SAVED_CACHE} out of the build's image and makes it the project's cache.
   * A cache that cannot be saved is noted in the log; it does not change the build's result.
   */
  void saveCache(Long projectId, String image, Path dir, java.util.function.Consumer<String> log) {
    String container = image + "-cache";
    try {
      BuildRuntime.Result created =
          BuildRuntime.command(
              List.of(runtime, "create", "--name", container, image, "true"), 60, 4096);
      if (created.code() != 0) {
        throw new IOException("create exited with " + created.code());
      }
      Path saved = dir.resolve("saved-cache");
      BuildRuntime.Result copied =
          BuildRuntime.command(
              List.of(
                  runtime, "cp", container + ":" + Workflow.SAVED_CACHE + "/.", saved.toString()),
              600,
              4096);
      if (copied.code() != 0) {
        throw new IOException("cp exited with " + copied.code());
      }
      if (caches.save(projectId, saved)) {
        log.accept("Cache saved");
      } else {
        log.accept(
            "Cache not saved: larger than "
                + caches.maxMib
                + " MiB; an admin can change cisys.cache.max-mib");
      }
    } catch (Exception e) {
      Log.warnf(e, "Could not save the cache of project %d", projectId);
      log.accept("Cache not saved: " + e.getMessage());
    } finally {
      try {
        BuildRuntime.command(List.of(runtime, "rm", "-f", container), 60, 4096);
      } catch (Exception ignored) {
      }
    }
  }

  record LocalImage(String name, String id, String size, String created) {}

  /** Lists the tagged images in the local container runtime. */
  List<LocalImage> images() throws Exception {
    return runtimeInstance().images().stream()
        .map(i -> new LocalImage(i.name(), i.id(), i.size(), i.created()))
        .toList();
  }

  /**
   * Pulls an image into the local container runtime. Returns the runtime's output when the pull
   * fails.
   */
  Optional<String> pull(String name) throws Exception {
    return runtimeInstance().pull(name);
  }

  /**
   * Removes an image from the local container runtime. Returns the runtime's output when the
   * removal fails.
   */
  Optional<String> remove(String name) throws Exception {
    return runtimeInstance().remove(name);
  }

  static void delete(Path dir) throws IOException {
    BuildRuntime.delete(dir);
  }

  /** Whether the CDI container, and with it the database and transactions, is still available. */
  static boolean running() {
    var c = Arc.container();
    return c != null && c.isRunning();
  }

  /** Seconds a shutdown waits for running builds to save their log and result. */
  static final int STOP_SECONDS = 30;

  /** Runs while every bean still works, so interrupted builds can save their log and result. */
  void onShutdown(@Observes ShutdownEvent event) {
    stop();
  }

  /**
   * Interrupts the running builds and waits for them to finish their cleanup. Not synchronized: a
   * build's cleanup takes this object's lock to save its result.
   */
  @PreDestroy
  void stop() {
    stopping = true;
    executor.shutdownNow();
    try {
      if (!executor.awaitTermination(STOP_SECONDS, TimeUnit.SECONDS)) {
        Log.warnf("Builds still running after %d seconds of shutdown", STOP_SECONDS);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
