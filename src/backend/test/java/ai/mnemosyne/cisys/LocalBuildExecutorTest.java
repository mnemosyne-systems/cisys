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
            %s
            ;;
        esac
        exit 0
        """
            .formatted(IMAGE_ID, IMAGE_ID, behavior));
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
            () -> true);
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
            () -> true);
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
            () -> true);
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
}
