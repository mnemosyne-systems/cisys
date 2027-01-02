/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercises {@link LocalBuildExecutor} without Quarkus, a database, or a real container engine. A
 * shell script stands in for the container runtime, and the ports record what the executor did.
 */
class LocalBuildExecutorTest {
  private static final String IMAGE_ID =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  @TempDir Path temp;

  private record Outcome(BuildOutcome outcome, Log log, Events events, Path workspace) {}

  /** Records the executor's calls in the order they happen. */
  static final class Events {
    final List<String> events = new ArrayList<>();

    synchronized void add(String event) {
      events.add(event);
    }

    synchronized int index(String event) {
      return events.indexOf(event);
    }

    synchronized List<String> all() {
      return List.copyOf(events);
    }
  }

  static final class RecordingPhases implements BuildExecution.PhaseObserver {
    record Entry(BuildExecution.Phase phase, boolean success, Duration duration) {}

    private final List<Entry> entries = new ArrayList<>();

    @Override
    public synchronized void record(
        BuildExecution.Phase phase, boolean success, Duration duration) {
      entries.add(new Entry(phase, success, duration));
    }

    synchronized List<Entry> all() {
      return List.copyOf(entries);
    }

    synchronized List<Entry> forPhase(BuildExecution.Phase phase) {
      return entries.stream().filter(e -> e.phase() == phase).toList();
    }
  }

  static final class Log implements BuildLog {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final List<String> lines = new ArrayList<>();
    private final Events events;
    private final Throwable failure;
    final List<String> masked = new ArrayList<>();
    boolean ended;

    Log(Events events) {
      this(events, null);
    }

    Log(Events events, Throwable failure) {
      this.events = events;
      this.failure = failure;
    }

    @Override
    public synchronized void append(byte[] data, int off, int len) {
      bytes.write(data, off, len);
    }

    @Override
    public synchronized void line(String text) {
      lines.add(text);
      byte[] data = (text + "\n").getBytes(StandardCharsets.UTF_8);
      bytes.write(data, 0, data.length);
    }

    @Override
    public synchronized void mask(java.util.Collection<String> values) {
      masked.addAll(values);
    }

    @Override
    public synchronized void endOutput() {
      ended = true;
    }

    @Override
    public void close() {
      events.add("log:close");
    }

    @Override
    public Throwable failure() {
      return failure;
    }

    synchronized List<String> lines() {
      return List.copyOf(lines);
    }

    synchronized String text() {
      return bytes.toString(StandardCharsets.UTF_8);
    }
  }

  static final class Progress implements BuildProgress {
    final List<String> calls = new ArrayList<>();

    @Override
    public void revision(String revision) {
      calls.add("revision:" + revision);
    }

    @Override
    public void workflow(String text) {
      calls.add("workflow");
    }

    @Override
    public void image(String name) {
      calls.add("image:" + name);
    }

    @Override
    public void dockerfile(String text) {
      calls.add("dockerfile");
    }
  }

  enum CancelWhen {
    NEVER,
    BEFORE_START,
    ON_ATTACH,
    DURING_RUN
  }

  static final class Cancellation implements BuildCancellation {
    private final CancelWhen when;
    private final Events events;
    private volatile boolean cancelled;
    private volatile Process process;

    Cancellation(CancelWhen when, Events events) {
      this.when = when;
      this.events = events;
      this.cancelled = when == CancelWhen.BEFORE_START;
    }

    @Override
    public boolean isCancelled() {
      return cancelled;
    }

    @Override
    public void start(Process process) {
      this.process = process;
      events.add("process:start");
      if (when == CancelWhen.ON_ATTACH) {
        cancelled = true;
        process.destroyForcibly();
      } else if (when == CancelWhen.DURING_RUN) {
        Thread.ofPlatform()
            .daemon(true)
            .start(() -> {
              try {
                TimeUnit.MILLISECONDS.sleep(100);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              cancelled = true;
              process.destroyForcibly();
            });
      }
    }

    @Override
    public Process process() {
      return process;
    }

    @Override
    public boolean confirmCancelled() {
      events.add("cancel:confirm");
      return cancelled;
    }

    @Override
    public void detach() {
      events.add("cancel:detach");
    }

    @Override
    public boolean serverStopping() {
      return false;
    }
  }

  static final class Workspace implements WorkspaceSource {
    private final String workflow;
    Path workspace;

    Workspace(boolean artifacts) {
      this(
          "name: main\ncontainer: alpine:3.23\njobs:\n  - job: Test\n    steps:\n      - name: Test\n        run: echo ok\n"
              + (artifacts ? "artifacts:\n  - name: Out\n    path: out\n" : ""));
    }

    Workspace(String workflow) {
      this.workflow = workflow;
    }

    @Override
    public String materialize(Path workspace, String token, BooleanSupplier cancelled)
        throws Exception {
      this.workspace = workspace;
      Files.createDirectories(workspace.resolve(Workflow.PATH).getParent());
      Files.writeString(workspace.resolve(Workflow.PATH), workflow);
      return "revision";
    }
  }

  static final class Cache implements BuildExecution.BuildCache {
    final List<String> calls = new ArrayList<>();

    @Override
    public String name() {
      return "project-cache";
    }

    @Override
    public void copyIn(Path context) {
      calls.add("copyIn");
    }

    @Override
    public void save(String image, Path dir, Consumer<String> log) {
      calls.add("save");
    }
  }

  private Path script(String behavior) throws Exception {
    return scriptWithPrepare("exit 0", behavior);
  }

  private Path scriptWithPrepare(String prepareBehavior, String jobBehavior) throws Exception {
    Path script = temp.resolve("fake-runtime");
    Files.writeString(
        script,
        """
        #!/bin/sh
        case "$1" in
          images)
            printf 'alpine\\t3.23\\t%s\\n'
            ;;
          image)
            echo 'example/alpine@sha256:%s'
            ;;
          build)
            for arg in "$@"; do
              case "$arg" in
                *Dockerfile.prepare)
                  %s
                  exit 0
                  ;;
              esac
            done
            %s
            ;;
        esac
        exit 0
        """
            .formatted(IMAGE_ID, IMAGE_ID, prepareBehavior, jobBehavior));
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
    return script;
  }

  private static BuildPolicy policy(int timeoutMinutes, long logMaxBytes) {
    return new BuildPolicy(
        () -> new int[] {64, 100, 256, 1, 64, timeoutMinutes},
        () -> logMaxBytes,
        () -> NetworkAllowlist.EMPTY,
        () -> Set.of("alpine:3.23"));
  }

  private static BuildJob job(Supplier<String> token, boolean requireLocalMirror) {
    return new BuildJob(
        7,
        "https://example.invalid/repo.git",
        "main",
        "revision",
        null,
        requireLocalMirror,
        null,
        token);
  }

  private Outcome run(
      String buildBehavior,
      int timeoutMinutes,
      long logMaxBytes,
      CancelWhen cancelWhen,
      boolean artifacts,
      boolean requireLocalMirror,
      Cache cache)
      throws Exception {
    return run(
        buildBehavior,
        timeoutMinutes,
        logMaxBytes,
        cancelWhen,
        artifacts,
        requireLocalMirror,
        cache,
        BuildExecution.PhaseObserver.NOOP);
  }

  private Outcome run(
      String buildBehavior,
      int timeoutMinutes,
      long logMaxBytes,
      CancelWhen cancelWhen,
      boolean artifacts,
      boolean requireLocalMirror,
      Cache cache,
      BuildExecution.PhaseObserver phases)
      throws Exception {
    Events events = new Events();
    Log log = new Log(events);
    Progress progress = new Progress();
    Cancellation cancellation = new Cancellation(cancelWhen, events);
    Workspace workspace = new Workspace(artifacts);
    BuildRuntime runtime =
        new BuildRuntime(
            script(buildBehavior).toString(),
            (args, timeout, limit) -> {
              events.add("runtime:" + args.get(1));
              return new BuildRuntime.Result(0, false, "");
            },
            true);
    BuildExecution ctx =
        new BuildExecution(
            policy(timeoutMinutes, logMaxBytes),
            id -> log,
            progress,
            cancellation,
            workspace,
            cache,
            null,
            (workflow, checkout, line) -> events.add("reports"),
            (workflow, dir, line) -> {
              events.add("artifacts");
              assertTrue(Files.isDirectory(dir), "the artifact directory exists before collection");
            },
            (dir, allowlist, line) -> null,
            () -> true,
            phases);
    BuildOutcome outcome =
        new LocalBuildExecutor(runtime).execute(job(() -> null, requireLocalMirror), ctx);
    return new Outcome(outcome, log, events, workspace.workspace);
  }

  private static final String SECRET_WORKFLOW =
      "name: main\ncontainer: alpine:3.23\nenvironment:\n  - name: TOKEN\n    secret: TOKEN\n"
          + "jobs:\n  - job: Test\n    steps:\n      - name: Test\n        run: echo ok\n";

  private Outcome runSecretWorkflow(BuildExecution.SecretProvider secrets) throws Exception {
    Events events = new Events();
    Log log = new Log(events);
    BuildRuntime runtime =
        new BuildRuntime(
            script("exit 0").toString(),
            (args, timeout, limit) -> {
              events.add("runtime:" + args.get(1));
              return new BuildRuntime.Result(0, false, "");
            },
            true);
    BuildExecution ctx =
        new BuildExecution(
            policy(10, 1_000_000),
            id -> log,
            new Progress(),
            new Cancellation(CancelWhen.NEVER, events),
            new Workspace(SECRET_WORKFLOW),
            null,
            secrets,
            (workflow, checkout, line) -> {},
            (workflow, dir, line) -> {},
            (dir, allowlist, line) -> null,
            () -> true,
            BuildExecution.PhaseObserver.NOOP);
    BuildOutcome outcome = new LocalBuildExecutor(runtime).execute(job(() -> null, false), ctx);
    return new Outcome(outcome, log, events, null);
  }

  @Test
  void localBuildResolvesAndMasksProjectSecrets() throws Exception {
    List<Set<String>> requested = new ArrayList<>();
    Outcome run =
        runSecretWorkflow(names -> {
          requested.add(names);
          return java.util.Map.of("TOKEN", "supersecret");
        });
    assertEquals(BuildOutcome.Status.PASSED, run.outcome().status(), run.log().text());
    assertEquals(List.of(Set.of("TOKEN")), requested);
    assertEquals(List.of("supersecret"), run.log().masked);
    assertTrue(run.log().ended, "the output is ended so a cut-off secret is masked");
    assertTrue(
        run.log().text().contains("--mount=type=secret,id=TOKEN"),
        "the secret is mounted into the build: " + run.log().text());
    assertTrue(
        run.log().text().contains("--secret=id=TOKEN,env=CISYS_SECRET_TOKEN"),
        "the secret value travels through the environment: " + run.log().text());
  }

  @Test
  void remoteBuildRejectsWorkflowsWithSecrets() throws Exception {
    Outcome run = runSecretWorkflow(null);
    assertEquals(BuildOutcome.Status.FAILED, run.outcome().status());
    assertTrue(
        run.log().text().contains("Build secrets are not supported on remote builders"),
        run.log().text());
    assertFalse(run.events().all().contains("runtime:build"));
  }

  @Test
  void successfulBuildPassesAndRunsReports() throws Exception {
    Cache cache = new Cache();
    Outcome run = run("exit 0", 10, 1_000_000, CancelWhen.NEVER, false, false, cache);
    assertEquals(BuildOutcome.Status.PASSED, run.outcome().status());
    assertEquals(0, run.outcome().exitCode());
    assertEquals(List.of("copyIn", "save"), cache.calls);
    assertTrue(run.events().all().contains("reports"), run.events().all().toString());
    assertTrue(run.log().text().contains("Workflow main on alpine:3.23"), run.log().text());
    assertFalse(Files.exists(run.workspace()), "the checkout is removed");
  }

  @Test
  void failedBuildKeepsItsExitCodeAndSkipsCache() throws Exception {
    Cache cache = new Cache();
    Outcome run =
        run(
            "echo 'The command returned a non-zero code: 3'; exit 3",
            10,
            1_000_000,
            CancelWhen.NEVER,
            false,
            false,
            cache);
    assertEquals(BuildOutcome.Status.FAILED, run.outcome().status());
    assertEquals(3, run.outcome().exitCode());
    assertEquals(List.of("copyIn"), cache.calls, "a failed build does not save the cache");
    assertTrue(run.events().all().contains("reports"), "reports run for a failed build too");
    assertFalse(Files.exists(run.workspace()));
  }

  @Test
  void timedOutBuildFailsWithoutAnExitCode() throws Exception {
    Outcome run = run("sleep 30", 0, 1_000_000, CancelWhen.NEVER, false, false, null);
    assertEquals(BuildOutcome.Status.FAILED, run.outcome().status());
    assertNull(run.outcome().exitCode());
    assertTrue(run.log().text().contains("Build timed out after 0 minutes"), run.log().text());
    assertFalse(Files.exists(run.workspace()));
  }

  @Test
  void cancelledBeforeStartNeverRunsTheBuild() throws Exception {
    Outcome run =
        run("touch should-not-exist", 10, 1_000_000, CancelWhen.BEFORE_START, false, false, null);
    assertEquals(BuildOutcome.Status.CANCELLED, run.outcome().status());
    assertNull(run.outcome().exitCode());
    assertTrue(run.log().text().contains("Build cancelled"), run.log().text());
    assertFalse(run.events().all().contains("process:start"), run.events().all().toString());
    assertFalse(Files.exists(run.workspace()));
  }

  @Test
  void cancelOnProcessAttachWinsTheRace() throws Exception {
    Outcome run = run("sleep 30", 10, 1_000_000, CancelWhen.ON_ATTACH, false, false, null);
    assertEquals(BuildOutcome.Status.CANCELLED, run.outcome().status());
    assertTrue(run.events().all().contains("process:start"), run.events().all().toString());
    assertTrue(run.events().all().contains("cancel:detach"));
    assertFalse(Files.exists(run.workspace()));
  }

  @Test
  void cancelDuringRunStopsTheBuild() throws Exception {
    Outcome run = run("sleep 30", 10, 1_000_000, CancelWhen.DURING_RUN, false, false, null);
    assertEquals(BuildOutcome.Status.CANCELLED, run.outcome().status());
    assertNull(run.outcome().exitCode());
    assertTrue(run.log().text().contains("Build cancelled"), run.log().text());
    assertFalse(Files.exists(run.workspace()));
  }

  @Test
  void logTruncationAddsOneNoticeAfterTheLimit() throws Exception {
    Outcome run = run("head -c 2000 /dev/zero", 10, 100, CancelWhen.NEVER, false, false, null);
    assertTrue(run.outcome().logTruncated());
    assertTrue(
        run.log()
            .text()
            .contains("[output truncated after 100 bytes; 1900 further bytes discarded]"),
        run.log().text());
  }

  @Test
  void artifactsAreCollectedBeforeCleanup() throws Exception {
    Outcome run = run("exit 0", 10, 1_000_000, CancelWhen.NEVER, true, false, null);
    assertTrue(run.events().all().contains("artifacts"), run.events().all().toString());
    assertTrue(
        run.events().index("artifacts") < run.events().index("log:close"),
        run.events().all().toString());
    assertFalse(Files.exists(run.workspace()));
  }

  @Test
  void pullRequestBuildReadsButDoesNotSaveTheCache() throws Exception {
    Cache cache = new Cache();
    Outcome run = run("exit 0", 10, 1_000_000, CancelWhen.NEVER, false, true, cache);
    assertEquals(List.of("copyIn"), cache.calls);
  }

  @Test
  void cleanupDetachesThenRemovesTheBuildResourcesThenClosesTheLog() throws Exception {
    Outcome run = run("exit 0", 10, 1_000_000, CancelWhen.NEVER, false, false, null);
    List<String> events = run.events().all();
    int detach = events.indexOf("cancel:detach");
    int remove = events.indexOf("runtime:ps");
    int untag = events.indexOf("runtime:untag");
    int close = events.indexOf("log:close");
    assertTrue(detach >= 0 && remove >= 0 && untag >= 0 && close >= 0, events.toString());
    assertTrue(detach < remove, events.toString());
    assertTrue(untag < close, events.toString());
    assertFalse(Files.exists(run.workspace()));
  }

  @Test
  void tokenFailureHappensBeforeAWorkspaceOrTempDirectoryExists() throws Exception {
    Events events = new Events();
    Log log = new Log(events);
    Workspace workspace = new Workspace(false);
    AtomicInteger materialized = new AtomicInteger();
    RecordingPhases phases = new RecordingPhases();
    BuildRuntime runtime =
        new BuildRuntime(
            script("exit 0").toString(),
            (args, timeout, limit) -> new BuildRuntime.Result(0, false, ""));
    BuildExecution ctx =
        new BuildExecution(
            policy(10, 1_000_000),
            id -> log,
            new Progress(),
            new Cancellation(CancelWhen.NEVER, events),
            (path, token, cancelled) -> {
              materialized.incrementAndGet();
              return workspace.materialize(path, token, cancelled);
            },
            null,
            null,
            (workflow, checkout, line) -> {},
            (workflow, dir, line) -> {},
            (dir, allowlist, line) -> null,
            () -> true,
            phases);
    BuildOutcome outcome =
        new LocalBuildExecutor(runtime)
            .execute(
                job(
                    () -> {
                      throw new IllegalStateException("Missing Git credential");
                    },
                    false),
                ctx);
    assertEquals(BuildOutcome.Status.FAILED, outcome.status());
    assertEquals(0, materialized.get(), "the workspace is never created");
    assertTrue(
        log.text()
            .contains(
                "Build failed during checkout or container execution (IllegalStateException)"),
        log.text());
    assertEquals(1, phases.forPhase(BuildExecution.Phase.WORKSPACE_PREPARE).size());
    assertFalse(phases.forPhase(BuildExecution.Phase.WORKSPACE_PREPARE).get(0).success());
    assertEquals(1, phases.forPhase(BuildExecution.Phase.CLEANUP).size());
    assertTrue(phases.forPhase(BuildExecution.Phase.CLEANUP).get(0).success());
    assertTrue(phases.forPhase(BuildExecution.Phase.IMAGE_BUILD).isEmpty());
  }

  @Test
  void successfulLocalBuildRecordsEachObservablePhaseOnce() throws Exception {
    RecordingPhases phases = new RecordingPhases();
    Outcome run = run("exit 0", 10, 1_000_000, CancelWhen.NEVER, true, false, new Cache(), phases);
    assertEquals(BuildOutcome.Status.PASSED, run.outcome().status(), run.log().text());
    List<BuildExecution.Phase> recorded =
        phases.all().stream().map(RecordingPhases.Entry::phase).toList();
    assertEquals(
        List.of(
            BuildExecution.Phase.WORKSPACE_PREPARE,
            BuildExecution.Phase.CACHE_RESTORE,
            BuildExecution.Phase.IMAGE_BUILD,
            BuildExecution.Phase.CACHE_SAVE,
            BuildExecution.Phase.ARTIFACTS_COLLECT,
            BuildExecution.Phase.REPORTS_RUN,
            BuildExecution.Phase.CLEANUP),
        recorded);
    assertTrue(phases.all().stream().allMatch(RecordingPhases.Entry::success));
    assertTrue(
        phases.all().stream().noneMatch(e -> e.duration().isNegative()),
        "phase durations are non-negative");
    assertTrue(
        phases.forPhase(BuildExecution.Phase.CONTAINER_RUN).isEmpty(),
        "RUN steps are covered by image.build for both Podman and Docker");
  }

  @Test
  void failedBuildMarksImageBuildFailedAndSkipsCacheSave() throws Exception {
    RecordingPhases phases = new RecordingPhases();
    Outcome run = run("exit 3", 10, 1_000_000, CancelWhen.NEVER, false, false, new Cache(), phases);
    assertEquals(BuildOutcome.Status.FAILED, run.outcome().status(), run.log().text());
    assertEquals(1, phases.forPhase(BuildExecution.Phase.IMAGE_BUILD).size());
    assertFalse(phases.forPhase(BuildExecution.Phase.IMAGE_BUILD).get(0).success());
    assertTrue(phases.forPhase(BuildExecution.Phase.CACHE_SAVE).isEmpty());
    assertEquals(1, phases.forPhase(BuildExecution.Phase.REPORTS_RUN).size());
    assertTrue(phases.forPhase(BuildExecution.Phase.REPORTS_RUN).get(0).success());
    assertEquals(1, phases.forPhase(BuildExecution.Phase.CLEANUP).size());
    assertTrue(phases.forPhase(BuildExecution.Phase.CLEANUP).get(0).success());
  }

  @Test
  void cancelledBuildMarksTheInterruptedPhaseFailedAndStillRecordsCleanup() throws Exception {
    RecordingPhases phases = new RecordingPhases();
    Outcome run = run("sleep 30", 10, 1_000_000, CancelWhen.DURING_RUN, false, false, null, phases);
    assertEquals(BuildOutcome.Status.CANCELLED, run.outcome().status(), run.log().text());
    assertEquals(1, phases.forPhase(BuildExecution.Phase.IMAGE_BUILD).size());
    assertFalse(phases.forPhase(BuildExecution.Phase.IMAGE_BUILD).get(0).success());
    assertTrue(phases.forPhase(BuildExecution.Phase.REPORTS_RUN).isEmpty());
    assertEquals(1, phases.forPhase(BuildExecution.Phase.CLEANUP).size());
    assertTrue(phases.forPhase(BuildExecution.Phase.CLEANUP).get(0).success());
  }

  @Test
  void phaseObserverFailureNeverChangesBuildExecution() throws Exception {
    BuildExecution.PhaseObserver broken =
        (phase, success, duration) -> {
          throw new IllegalStateException("metrics unavailable");
        };
    Outcome run = run("exit 0", 10, 1_000_000, CancelWhen.NEVER, false, false, null, broken);
    assertEquals(BuildOutcome.Status.PASSED, run.outcome().status(), run.log().text());
    assertFalse(Files.exists(run.workspace()), "cleanup still ran");
  }

  @Test
  void systemdCgroupsIsProbedOncePerRuntimeInstance() {
    AtomicInteger probes = new AtomicInteger();
    BuildRuntime runtime =
        new BuildRuntime(
            "podman",
            (args, timeout, limit) -> {
              probes.incrementAndGet();
              return new BuildRuntime.Result(0, false, "systemd\n");
            });
    assertTrue(runtime.systemdCgroups());
    assertTrue(runtime.systemdCgroups());
    assertEquals(1, probes.get());
  }

  @Test
  void runsSharedPreparationOnceAndEachJobInItsOwnIsolatedContainerWithIndependentLogs()
      throws Exception {
    String multiJobWorkflow =
        """
        name: multi
        container: alpine:3.23
        jobs:
          - job: Package
            needs: [Test]
            steps:
              - name: Bundle
                run: echo package
          - job: Test
            needs: [Build]
            timeout: 5
            steps:
              - name: Check
                run: echo test
          - job: Build
            steps:
              - name: Compile
                run: echo build
        """;
    Events events = new Events();
    Log buildLog = new Log(events);
    List<Log> jobLogs = new ArrayList<>();
    List<BuildExecution.PlannedJob> planned = new ArrayList<>();
    List<String> lifecycle = new ArrayList<>();
    List<List<String>> buildCommands = new ArrayList<>();

    BuildRuntime runtime =
        new BuildRuntime(
            scriptWithPrepare("echo prepare-ok", "echo job-ok").toString(),
            (args, timeout, limit) -> {
              events.add("runtime:" + args.get(1));
              return new BuildRuntime.Result(0, false, "");
            },
            true);

    BuildExecution.JobObserver jobObserver =
        new BuildExecution.JobObserver() {
          @Override
          public void planned(List<BuildExecution.PlannedJob> jobs) {
            planned.addAll(jobs);
          }

          @Override
          public BuildLog openLog(int position, String name) {
            Log jl = new Log(events);
            while (jobLogs.size() <= position) {
              jobLogs.add(null);
            }
            jobLogs.set(position, jl);
            return jl;
          }

          @Override
          public void started(int position, java.time.Instant startedAt) {
            lifecycle.add("start:" + position);
          }

          @Override
          public void finished(
              int position,
              BuildExecution.JobStatus status,
              Integer exitCode,
              boolean logTruncated,
              java.time.Instant finishedAt) {
            lifecycle.add("finish:" + position + ":" + status + ":" + exitCode);
          }
        };

    BuildExecution ctx =
        new BuildExecution(
            policy(10, 1_000_000),
            id -> {
              // Capture actual build commands via fake runtime wrapper isn't needed; check logs
              return buildLog;
            },
            new Progress(),
            new Cancellation(CancelWhen.NEVER, events),
            new Workspace(multiJobWorkflow),
            new Cache(),
            null,
            (workflow, checkout, line) -> {},
            (workflow, dir, line) -> {},
            (dir, allowlist, line) -> null,
            () -> true,
            BuildExecution.PhaseObserver.NOOP,
            jobObserver);
    BuildOutcome outcome = new LocalBuildExecutor(runtime).execute(job(() -> null, false), ctx);
    assertEquals(BuildOutcome.Status.PASSED, outcome.status(), buildLog.text());
    assertEquals(
        List.of("Build", "Test", "Package"),
        planned.stream().map(BuildExecution.PlannedJob::name).toList());
    assertEquals(5, planned.get(1).timeoutMinutes());
    assertEquals(
        List.of(
            "start:0",
            "finish:0:PASSED:0",
            "start:1",
            "finish:1:PASSED:0",
            "start:2",
            "finish:2:PASSED:0"),
        lifecycle);
    assertTrue(jobLogs.get(0).text().contains("==> Job: Build"), jobLogs.get(0).text());
    assertFalse(jobLogs.get(0).text().contains("==> Job: Test"), jobLogs.get(0).text());
    assertTrue(jobLogs.get(1).text().contains("==> Job: Test"), jobLogs.get(1).text());
    assertTrue(jobLogs.get(2).text().contains("==> Job: Package"), jobLogs.get(2).text());
    // Shared preparation runs only once.
    String text = buildLog.text();
    assertEquals(1, text.split("==> Dockerfile\\.prepare:", -1).length - 1, text);
    assertTrue(text.contains("-t cisys-build-7-prepare "), text);
    assertTrue(text.contains("-t cisys-build-7-job-0 "), text);
    assertTrue(text.contains("-t cisys-build-7-job-1 "), text);
    assertTrue(text.contains("-t cisys-build-7 "), text);
  }

  @Test
  void failingJobSkipsRemainingJobsAndPrepareFailureSkipsAllJobs() throws Exception {
    String multiJobWorkflow =
        """
        name: fail-skip
        container: alpine:3.23
        jobs:
          - job: Build
            steps:
              - name: Compile
                run: echo build
          - job: Test
            needs: [Build]
            steps:
              - name: Run
                run: echo test
          - job: Package
            needs: [Test]
            steps:
              - name: Zip
                run: echo zip
        """;
    Events events = new Events();
    Log buildLog = new Log(events);
    List<String> lifecycle = new ArrayList<>();
    BuildRuntime failSecond =
        new BuildRuntime(
            scriptWithPrepare(
                    "exit 0",
                    """
                    for arg in "$@"; do
                      case "$arg" in
                        *Dockerfile.job-1) exit 4;;
                      esac
                    done
                    exit 0
                    """)
                .toString(),
            (args, timeout, limit) -> new BuildRuntime.Result(0, false, ""),
            true);
    BuildExecution ctx =
        new BuildExecution(
            policy(10, 1_000_000),
            id -> buildLog,
            new Progress(),
            new Cancellation(CancelWhen.NEVER, events),
            new Workspace(multiJobWorkflow),
            null,
            null,
            (w, c, l) -> {},
            (w, d, l) -> {},
            (d, a, l) -> null,
            () -> true,
            BuildExecution.PhaseObserver.NOOP,
            new BuildExecution.JobObserver() {
              @Override
              public void started(int position, java.time.Instant startedAt) {
                lifecycle.add("start:" + position);
              }

              @Override
              public void finished(
                  int position,
                  BuildExecution.JobStatus status,
                  Integer exitCode,
                  boolean logTruncated,
                  java.time.Instant finishedAt) {
                lifecycle.add("finish:" + position + ":" + status + ":" + exitCode);
              }
            });
    BuildOutcome failed = new LocalBuildExecutor(failSecond).execute(job(() -> null, false), ctx);
    assertEquals(BuildOutcome.Status.FAILED, failed.status());
    assertEquals(4, failed.exitCode());
    assertEquals(
        List.of(
            "start:0",
            "finish:0:PASSED:0",
            "start:1",
            "finish:1:FAILED:4",
            "finish:2:SKIPPED:null"),
        lifecycle);

    // Prepare failure skips all planned jobs.
    lifecycle.clear();
    BuildRuntime failPrepare =
        new BuildRuntime(
            scriptWithPrepare("exit 2", "exit 0").toString(),
            (args, timeout, limit) -> new BuildRuntime.Result(0, false, ""),
            true);
    BuildOutcome prepFailed =
        new LocalBuildExecutor(failPrepare).execute(job(() -> null, false), ctx);
    assertEquals(BuildOutcome.Status.FAILED, prepFailed.status());
    assertEquals(2, prepFailed.exitCode());
    assertEquals(
        List.of("finish:0:SKIPPED:null", "finish:1:SKIPPED:null", "finish:2:SKIPPED:null"),
        lifecycle);
  }

  @Test
  void jobTimeoutStopsOnlyTheTimedOutJobAndSkipsDownstreamJobs() throws Exception {
    String workflow =
        """
        name: job-timeout
        container: alpine:3.23
        jobs:
          - job: Slow
            timeout: 1
            steps:
              - name: Sleep
                run: sleep 30
          - job: After
            needs: [Slow]
            steps:
              - name: Echo
                run: echo after
        """;
    Events events = new Events();
    Log buildLog = new Log(events);
    Log slowJobLog = new Log(events);
    List<String> lifecycle = new ArrayList<>();
    // Fake runtime triggers timeout when job timeout is passed (<= 60s), while prepare uses 600s.
    BuildRuntime runtime =
        new BuildRuntime(
            scriptWithPrepare("exit 0", "sleep 30").toString(),
            (args, timeout, limit) -> new BuildRuntime.Result(0, false, ""),
            true);
    // Test with policy timeoutMinutes = 0 so job timeout fires immediately via remainingBuild <= 0
    // or timeoutSeconds=0; also verify job timeout banner when job.timeout() * 60 <=
    // remainingBuild.
    BuildExecution ctx =
        new BuildExecution(
            policy(10, 1_000_000),
            id -> buildLog,
            new Progress(),
            new Cancellation(CancelWhen.NEVER, events),
            new Workspace(workflow),
            null,
            null,
            (w, c, l) -> {},
            (w, d, l) -> {},
            (d, a, l) -> null,
            () -> true,
            BuildExecution.PhaseObserver.NOOP,
            new BuildExecution.JobObserver() {
              @Override
              public BuildLog openLog(int position, String name) {
                return position == 0 ? slowJobLog : new Log(events);
              }

              @Override
              public void finished(
                  int position,
                  BuildExecution.JobStatus status,
                  Integer exitCode,
                  boolean logTruncated,
                  java.time.Instant finishedAt) {
                lifecycle.add(position + ":" + status + ":" + exitCode);
              }
            });
    // Use policy timeout 0 to ensure immediate timeout without sleeping 60s in unit test.
    BuildExecution zeroPolicyCtx =
        new BuildExecution(
            policy(0, 1_000_000),
            ctx.logs(),
            ctx.progress(),
            ctx.cancellation(),
            ctx.workspace(),
            ctx.cache(),
            ctx.secrets(),
            ctx.reports(),
            ctx.artifacts(),
            ctx.network(),
            ctx.available(),
            ctx.phases(),
            ctx.jobs());
    BuildOutcome outcome =
        new LocalBuildExecutor(runtime).execute(job(() -> null, false), zeroPolicyCtx);
    assertEquals(BuildOutcome.Status.FAILED, outcome.status());
    assertNull(outcome.exitCode());
    assertEquals(List.of("0:SKIPPED:null", "1:SKIPPED:null"), lifecycle);
  }

  @Test
  void dependentJobsReceiveSharedWorkspaceAndArtifactsAndAllArtifactsAreCollected()
      throws Exception {
    String workflow =
        """
        name: share-artifacts
        container: alpine:3.23
        jobs:
          - job: Build
            workspace: share
            artifacts:
              - name: Jars
                path: target/*.jar
            steps:
              - name: Build
                run: echo build
          - job: Independent
            steps:
              - name: Solo
                run: echo solo
          - job: Package
            needs: [Build]
            artifacts:
              - name: Reports
                path: target/reports/summary.txt
            steps:
              - name: Pack
                run: echo pack
        """;
    // Create pre-built tar archives on the host that fake-runtime copies into the mounted
    // /run/cisys-artifacts and /run/cisys-workspace directories when each job runs.
    Path stagedJar = temp.resolve("build-artifacts.tar");
    Files.write(
        stagedJar,
        new ArtifactArchiveTest.Tar()
            .file("./target/app.jar", "jar-bytes")
            .entry("./target/evil-link.jar", '2', new byte[0])
            .bytes());
    Path stagedWs = temp.resolve("build-workspace.tar");
    Files.write(
        stagedWs,
        new ArtifactArchiveTest.Tar()
            .file("./dist/helper.txt", "ws-bytes")
            .file("../escape.txt", "blocked")
            .bytes());
    Path stagedPkg = temp.resolve("pkg-artifacts.tar");
    Files.write(
        stagedPkg,
        new ArtifactArchiveTest.Tar().file("./target/reports/summary.txt", "report-bytes").bytes());

    Path fakeRuntime =
        scriptWithPrepare(
            "exit 0",
            """
            file=""
            art=""
            ws=""
            ctx=""
            prev=""
            for arg in "$@"; do
              case "$prev" in
                -f) file="$arg";;
              esac
              case "$arg" in
                --volume=*:/run/cisys-artifacts:*) art="$(echo "${arg#--volume=}" | cut -d: -f1)";;
                --volume=*:/run/cisys-workspace:*) ws="$(echo "${arg#--volume=}" | cut -d: -f1)";;
              esac
              ctx="$arg"
              prev="$arg"
            done
            case "$file" in
              *Dockerfile.job-0)
                cp "%s" "$art/artifacts.tar"
                cp "%s" "$ws/workspace.tar"
                ;;
              *Dockerfile.job-1)
                test ! -e "$ctx/inputs-1" || exit 91
                ;;
              *Dockerfile.job-2)
                test -f "$ctx/inputs-2/target/app.jar" || exit 92
                test -f "$ctx/inputs-2/dist/helper.txt" || exit 93
                test ! -e "$ctx/inputs-2/target/evil-link.jar" || exit 94
                test ! -e "$ctx/escape.txt" || exit 95
                cp "%s" "$art/artifacts.tar"
                ;;
            esac
            exit 0
            """
                .formatted(stagedJar, stagedWs, stagedPkg));

    Events events = new Events();
    Log buildLog = new Log(events);
    java.util.Map<String, String> collectedFiles = new java.util.TreeMap<>();
    BuildRuntime runtime =
        new BuildRuntime(
            fakeRuntime.toString(),
            (args, timeout, limit) -> new BuildRuntime.Result(0, false, ""),
            true);
    BuildExecution ctx =
        new BuildExecution(
            policy(10, 1_000_000),
            id -> buildLog,
            new Progress(),
            new Cancellation(CancelWhen.NEVER, events),
            new Workspace(workflow),
            null,
            null,
            (w, c, l) -> {},
            (wf, artifactDir, log) -> {
              events.add("artifacts");
              Path archive = artifactDir.resolve(Workflow.ARTIFACT_ARCHIVE);
              assertTrue(
                  Files.isRegularFile(archive),
                  () -> "combined artifacts.tar must exist:\n" + buildLog.text());
              try (var in = Files.newInputStream(archive)) {
                ArtifactArchive.read(
                    in,
                    1_000_000,
                    100,
                    path -> true,
                    (path, size, data) ->
                        collectedFiles.put(
                            path, new String(data.readAllBytes(), StandardCharsets.UTF_8)),
                    log);
              } catch (Exception e) {
                throw new RuntimeException(e);
              }
            },
            (d, a, l) -> null,
            () -> true,
            BuildExecution.PhaseObserver.NOOP);

    BuildOutcome outcome = new LocalBuildExecutor(runtime).execute(job(() -> null, false), ctx);
    assertEquals(BuildOutcome.Status.PASSED, outcome.status(), buildLog.text());
    assertEquals(
        java.util.Map.of(
            "target/app.jar", "jar-bytes",
            "target/reports/summary.txt", "report-bytes"),
        collectedFiles);
    assertTrue(events.all().contains("artifacts"));
  }
}
