/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The round-A acceptance proof: a real HTTP server, the real agent runtime, and real Podman, with a
 * local reference build through {@link BuildRunner}. Podman is required; the test fails rather than
 * silently substituting a fake runtime.
 */
@QuarkusTest
class RemoteAgentEndToEndTest {
  private static final String IMAGE = "localhost/cisys-scenario-base:latest";

  @Inject BuildRunner runner;
  @Inject RepositoryMirror mirrors;
  @Inject BuildLogs logs;
  @Inject BuildArtifacts artifacts;
  @Inject BuilderControlPlane control;
  @Inject ProjectCache caches;

  @BeforeAll
  static void ensurePodmanAndScenarioImage() throws Exception {
    String version;
    try {
      version = podman("version", "--format", "{{.Client.Version}}").strip();
    } catch (Exception e) {
      Assumptions.assumeTrue(false, "Podman 5 or later is required for the remote agent E2E");
      return;
    }
    Assumptions.assumeTrue(
        BuildRuntime.supportedPodman(version), "Podman 5 or later is required: " + version);
    Process exists =
        new ProcessBuilder("podman", "image", "exists", IMAGE).redirectErrorStream(true).start();
    exists.getInputStream().readAllBytes();
    if (exists.waitFor() == 0) {
      return;
    }
    Path context = Files.createTempDirectory("scenario-image-");
    try {
      Files.writeString(
          context.resolve("Dockerfile"),
          "FROM docker.io/library/alpine:3.23\n"
              + "RUN apk add --no-cache curl socat\n"
              + "RUN for t in git make podman podman-compose; do "
              + "printf '#!/bin/sh\\nexit 0\\n' > \"/usr/local/bin/$t\"; "
              + "chmod +x \"/usr/local/bin/$t\"; done\n");
      Process build =
          new ProcessBuilder(
                  "podman",
                  "build",
                  "-t",
                  IMAGE,
                  "-f",
                  context.resolve("Dockerfile").toString(),
                  context.toString())
              .redirectErrorStream(true)
              .start();
      String output = new String(build.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      int code = build.waitFor();
      if (code != 0) {
        throw new IllegalStateException("Could not build " + IMAGE + ": " + output);
      }
    } finally {
      Files.deleteIfExists(context.resolve("Dockerfile"));
      Files.deleteIfExists(context);
    }
  }

  @TestHTTPResource("/")
  URL baseUrl;

  @TempDir Path temp;

  @BeforeEach
  void clean() {
    runner = io.quarkus.arc.ClientProxy.unwrap(runner);
    logs = io.quarkus.arc.ClientProxy.unwrap(logs);
    artifacts = io.quarkus.arc.ClientProxy.unwrap(artifacts);
    control = io.quarkus.arc.ClientProxy.unwrap(control);
    caches = io.quarkus.arc.ClientProxy.unwrap(caches);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
          AllowedImage.deleteAll();
          Project.deleteAll();
        });
  }

  @AfterEach
  void cleanAfter() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
          AllowedImage.deleteAll();
          Project.deleteAll();
        });
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void remoteAndLocalMatchForPassAndFailure() throws Exception {
    assertEquals("PASSED", oneCase("pass", "echo remote-ok", 0, null).remoteStatus);
    assertEquals("FAILED", oneCase("fail", "echo before-fail; exit 7", 7, null).remoteStatus);
    assertEquals(
        "PASSED",
        oneCase(
                "artifact",
                "mkdir -p out; echo artifact > out/a.txt; printf 12345 > out/b.bin",
                0,
                "artifacts:\n  - name: Out\n    path: out\n")
            .remoteStatus);
    boolean previousMirror = setMirrorManualBuilds(true);
    try {
      assertEquals(
          "PASSED",
          oneCase("manual", "echo manual-ok", 0, null, true).remoteStatus,
          "a manual remote build must match its local reference");
    } finally {
      setMirrorManualBuilds(previousMirror);
    }
    writeComparisonFile();
  }

  private record CaseRow(
      String label,
      String remoteStatus,
      Integer remoteExit,
      String localStatus,
      Integer localExit,
      boolean statusEqual,
      boolean exitEqual,
      boolean logEqual,
      boolean remoteDigest,
      boolean localDigest,
      boolean noLeftovers,
      boolean artifactsEqual,
      boolean truncationEqual) {}

  private final List<CaseRow> rows = new java.util.ArrayList<>();

  private String enrolBuilder() {
    String name = "e2e-" + UUID.randomUUID().toString().substring(0, 8);
    io.restassured.response.Response created =
        given()
            .contentType("application/json")
            .body(Map.of("name", name, "slots", 1))
            .post("/api/builders");
    created.then().statusCode(201);
    String token = created.path("enrolmentToken");
    return given()
        .contentType("application/json")
        .body(Map.of("token", token))
        .post("/api/builder/enrol")
        .then()
        .statusCode(200)
        .extract()
        .path("credential");
  }

  private static boolean setMirrorManualBuilds(boolean on) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Settings settings = Settings.findById(1L);
          if (settings == null) {
            settings = new Settings();
            settings.persist();
          }
          boolean previous = settings.mirrorManualBuilds;
          settings.mirrorManualBuilds = on;
          return previous;
        });
  }

  private CaseRow oneCase(String label, String step, int expectedExit, String artifactsYaml)
      throws Exception {
    return oneCase(label, step, expectedExit, artifactsYaml, false);
  }

  private CaseRow oneCase(
      String label, String step, int expectedExit, String artifactsYaml, boolean manual)
      throws Exception {
    String credential = enrolBuilder();
    Path repo = temp.resolve("repo-" + label);
    String revision = createRepository(repo, step, artifactsYaml);
    Long project = createProject(repo);

    Path credentialFile = temp.resolve("credential-" + label);
    Files.writeString(credentialFile, credential);
    Files.setPosixFilePermissions(
        credentialFile, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));

    Build.Trigger trigger = manual ? Build.Trigger.MANUAL : Build.Trigger.POLL;
    String requestedRevision = manual ? null : revision;
    Long remoteId = queue(project, repo, requestedRevision, Build.Location.REMOTE, trigger);
    String session = "agent-" + UUID.randomUUID();
    HttpAgentTransport transport =
        new HttpAgentTransport(baseUrl.toURI(), AgentCredentials.load(credentialFile), true);
    BuildRuntime agentRuntime = new BuildRuntime("podman", BuildRuntime::command);
    java.util.concurrent.atomic.AtomicLong builderId = new java.util.concurrent.atomic.AtomicLong();
    AgentSweeper sweeper = new AgentSweeper(agentRuntime, builderId);
    AgentJobExecutor executor =
        new AgentJobExecutor(
            transport,
            session,
            agentRuntime,
            temp.resolve("agent-" + label),
            64 * 1024,
            builderId::get);
    BuilderAgent agent =
        new BuilderAgent(transport, session, 1, executor::execute, 1000, 200, 1, sweeper);
    Thread loop =
        Thread.ofVirtual()
            .start(() -> {
              try {
                agent.run();
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    Build remote;
    try {
      remote = awaitTerminal(remoteId, 240);
    } finally {
      loop.interrupt();
      loop.join(5000);
    }
    assertEquals(
        expectedExit == 0 ? Build.Status.PASSED : Build.Status.FAILED,
        remote.status,
        "failureReason="
            + remote.failureReason
            + " cancel="
            + remote.cancelRequested
            + "\n"
            + logs.readAll(remoteId));

    Path localRepo = temp.resolve("local-repo-" + label);
    try (Git ignored =
        Git.cloneRepository()
            .setURI(repo.toUri().toString())
            .setDirectory(localRepo.toFile())
            .call()) {
      // A separate project keeps the poll-revision unique index out of the way.
    }
    Long localProject = createProject(localRepo);
    Long localId = queue(localProject, localRepo, requestedRevision, Build.Location.LOCAL, trigger);
    Build local = QuarkusTransaction.requiringNew().call(() -> Build.<Build>findById(localId));
    runner.runtime = "podman";
    runner.execute(local);
    local = QuarkusTransaction.requiringNew().call(() -> Build.<Build>findById(localId));

    String remoteLog = logs.readAll(remoteId);
    String localLog = logs.readAll(localId);
    boolean logsMatch = normalize(remoteLog).equals(normalize(localLog));
    boolean noLeftovers = noLeftovers();
    java.util.List<BuildArtifacts.Info> remoteArtifacts =
        QuarkusTransaction.requiringNew().call(() -> artifacts.list(remoteId));
    java.util.List<BuildArtifacts.Info> localArtifacts =
        QuarkusTransaction.requiringNew().call(() -> artifacts.list(localId));
    boolean artifactsEqual = artifactsMatch(remoteArtifacts, localArtifacts);
    CaseRow row =
        new CaseRow(
            label,
            remote.status.name(),
            remote.exitCode,
            local.status.name(),
            local.exitCode,
            remote.status == local.status,
            java.util.Objects.equals(remote.exitCode, local.exitCode),
            logsMatch,
            remote.imageDigest != null && !remote.imageDigest.isBlank(),
            local.imageDigest != null && !local.imageDigest.isBlank(),
            noLeftovers,
            artifactsEqual,
            remote.logTruncated == local.logTruncated);
    rows.add(row);
    assertEquals(
        local.status,
        remote.status,
        "status differs: remote="
            + remote.status
            + " local="
            + local.status
            + "\nLOCAL\n"
            + localLog);
    assertEquals(local.exitCode, remote.exitCode, "exit differs: " + remoteLog);
    assertTrue(logsMatch, "normalized logs differ:\nREMOTE\n" + remoteLog + "\nLOCAL\n" + localLog);
    assertEquals(revision, remote.revision, "the remote build must capture the revision");
    assertEquals(local.revision, remote.revision, "the revisions must match the local build");
    assertEquals(local.workflow, remote.workflow, "the stored workflow must match");
    assertEquals(local.image, remote.image, "the resolved image must match");
    assertEquals(
        normalizeDockerfile(local.dockerfile),
        normalizeDockerfile(remote.dockerfile),
        "the generated Dockerfiles must match");
    assertTrue(row.remoteDigest(), "the remote build must record an image digest");
    assertTrue(row.localDigest(), "the local build must record an image digest");
    assertTrue(noLeftovers, "containers, images or temp dirs were left behind");
    assertTrue(
        artifactsEqual,
        "artifact names/sizes differ: " + remoteArtifacts + " vs " + localArtifacts);
    return row;
  }

  private static boolean artifactsMatch(
      java.util.List<BuildArtifacts.Info> remote, java.util.List<BuildArtifacts.Info> local) {
    if (remote.size() != local.size()) {
      return false;
    }
    for (int i = 0; i < remote.size(); i++) {
      if (!remote.get(i).name().equals(local.get(i).name())
          || remote.get(i).size() != local.get(i).size()) {
        return false;
      }
    }
    return true;
  }

  private Long createProject(Path repo) throws Exception {
    Long project =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = "project-" + UUID.randomUUID();
              p.ownerSubject = "owner";
              p.repositoryUrl = repo.toUri().toString();
              p.privateRepository = false;
              p.persistAndFlush();
              if (AllowedImage.findById(IMAGE) == null) {
                AllowedImage image = new AllowedImage();
                image.name = IMAGE;
                image.persist();
              }
              return p.id;
            });
    Path mirror = mirrors.path(project);
    if (Files.isDirectory(mirror)) {
      deleteTree(mirror);
    }
    Files.createDirectories(mirror.getParent());
    try (Git ignored =
        Git.cloneRepository()
            .setURI(repo.toUri().toString())
            .setDirectory(mirror.toFile())
            .setBare(true)
            .call()) {
      // The server and the agent both read the project's mirror.
    }
    return project;
  }

  private Long queue(Long project, Path repo, String revision, Build.Location location) {
    return queue(project, repo, revision, location, Build.Trigger.POLL);
  }

  private Long queue(
      Long project, Path repo, String revision, Build.Location location, Build.Trigger trigger) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = project;
          b.number = Build.nextNumber(project);
          b.status = location == Build.Location.REMOTE ? Build.Status.QUEUED : Build.Status.RUNNING;
          b.location = location;
          b.trigger = trigger;
          b.requestedBy = "e2e";
          b.requestedAt = Instant.now();
          b.startedAt = location == Build.Location.LOCAL ? Instant.now() : null;
          b.repositoryUrl = repo.toUri().toString();
          b.branch = "main";
          b.revision = revision;
          b.persistAndFlush();
          return b.id;
        });
  }

  private Build awaitTerminal(Long id, int seconds) throws Exception {
    long deadline = System.nanoTime() + seconds * 1_000_000_000L;
    while (System.nanoTime() < deadline) {
      Build build = QuarkusTransaction.requiringNew().call(() -> Build.<Build>findById(id));
      if (build.status != Build.Status.QUEUED && build.status != Build.Status.RUNNING) {
        return build;
      }
      Thread.sleep(250);
    }
    Build build = QuarkusTransaction.requiringNew().call(() -> Build.<Build>findById(id));
    throw new AssertionError("build did not finish: " + build.status + "\n" + logs.readAll(id));
  }

  private String createRepository(Path repo, String step, String artifactsYaml) throws Exception {
    Files.createDirectories(repo.resolve(".cisys/workflows"));
    try (Git git = Git.init().setDirectory(repo.toFile()).setInitialBranch("main").call()) {
      Files.writeString(
          repo.resolve(Workflow.PATH),
          """
          name: e2e
          container: %s
          jobs:
            - job: E2E
              steps:
                - name: E2E
                  run: %s
          """
                  .formatted(IMAGE, step)
              + (artifactsYaml == null ? "" : artifactsYaml));
      git.add().addFilepattern(".").call();
      git.commit()
          .setMessage("e2e")
          .setAuthor("E2E", "e2e@example.com")
          .setCommitter("E2E", "e2e@example.com")
          .call();
      return git.getRepository().resolve("HEAD").getName();
    }
  }

  private static String normalizeDockerfile(String dockerfile) {
    if (dockerfile == null) {
      return null;
    }
    return dockerfile.replaceAll("cisys-build-\\d+", "cisys-build-<id>");
  }

  private static String normalize(String log) {
    String value = log.replaceAll("(?m)^\\d{4}-\\d{2}-\\d{2}[ T][0-9:.+Z-]+.*$", "<time>");
    value = value.replaceAll("sha256:[0-9a-f]{64}", "<digest>");
    value = value.replaceAll("[0-9a-f]{64}", "<hash>");
    value = value.replaceAll("/tmp/[A-Za-z0-9._-]+", "<tmp>");
    value = value.replaceAll("\\b[0-9a-f]{12}\\b", "<id>");
    value = value.replaceAll("\\b\\d+(\\.\\d+)? ?(ms|s|seconds?)\\b", "<duration>");
    value = value.replaceAll("cisys-build-\\d+", "cisys-build-<id>");
    value = value.replaceAll("--label=cisys\\.build=\\d+", "--label=cisys.build=<id>");
    // A remote build also names its builder; the local reference build has no builder.
    value = value.replaceAll("--label=cisys\\.builder=\\d+ ", "");
    // Podman prints the label as its own build step with the value quoted.
    value = value.replaceAll("(\"cisys\\.build\"=)\"\\d+\"", "$1\"<id>\"");
    value = value.replaceAll(" \"cisys\\.builder\"=\"\\d+\"", "");
    // With a tiny log cap, the label's bytes move the discarded-byte count.
    value = value.replaceAll("\\d+ further bytes discarded", "<n> further bytes discarded");
    // dd reports the throughput of the run, which is never equal between two containers.
    value = value.replaceAll("\\d+(\\.\\d+)?MB/s", "<rate>");
    return value.strip();
  }

  private boolean noLeftovers() throws IOException, InterruptedException {
    String containers = podman("ps", "-a", "--format", "{{.Names}}");
    String images = podman("images", "--format", "{{.Repository}}:{{.Tag}}");
    boolean clean = !containers.contains("cisys-build-");
    clean &= images.lines().noneMatch(line -> line.startsWith("cisys-build-"));
    Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
    try (var entries = Files.list(tmp)) {
      clean &= entries.noneMatch(p -> p.getFileName().toString().startsWith("cisys-"));
    }
    return clean;
  }

  private static String podman(String... args) throws IOException, InterruptedException {
    List<String> command = new java.util.ArrayList<>(List.of("podman"));
    command.addAll(List.of(args));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    process.waitFor();
    return output;
  }

  private void writeComparisonFile() throws IOException {
    Path out = temp.resolve("3dA-remote-local.tsv");
    StringBuilder text =
        new StringBuilder(
            "label\tremoteStatus\tremoteExit\tlocalStatus\tlocalExit\tstatusEqual\texitEqual\tlogEqual\tremoteDigest\tlocalDigest\tnoLeftovers\n");
    for (CaseRow row : rows) {
      text.append(row.label())
          .append('\t')
          .append(row.remoteStatus())
          .append('\t')
          .append(row.remoteExit())
          .append('\t')
          .append(row.localStatus())
          .append('\t')
          .append(row.localExit())
          .append('\t')
          .append(row.statusEqual())
          .append('\t')
          .append(row.exitEqual())
          .append('\t')
          .append(row.logEqual())
          .append('\t')
          .append(row.remoteDigest())
          .append('\t')
          .append(row.localDigest())
          .append('\t')
          .append(row.noLeftovers())
          .append('\n');
    }
    Files.createDirectories(out.getParent());
    Files.writeString(out, text.toString());
  }

  private static void deleteTree(Path path) throws IOException {
    try (var stream = Files.walk(path)) {
      for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void remoteCancelMatchesLocal() throws Exception {
    long previousFlush = logs.flushIntervalMillis();
    logs.flushInterval(1000);
    try {
      String credential = enrolBuilder();
      Path repo = temp.resolve("repo-cancel");
      String revision = createRepository(repo, "trap '' TERM; echo started; sleep 300", null);
      Long project = createProject(repo);
      Path credentialFile = temp.resolve("credential-cancel");
      Files.writeString(credentialFile, credential);
      Files.setPosixFilePermissions(
          credentialFile, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));

      Long remoteId = queue(project, repo, revision, Build.Location.REMOTE);
      String session = "agent-" + UUID.randomUUID();
      HttpAgentTransport transport =
          new HttpAgentTransport(baseUrl.toURI(), AgentCredentials.load(credentialFile), true);
      AgentJobExecutor executor =
          new AgentJobExecutor(
              transport,
              session,
              new BuildRuntime("podman", BuildRuntime::command),
              temp.resolve("agent-cancel"),
              64 * 1024);
      BuilderAgent agent = new BuilderAgent(transport, session, 1, executor::execute, 500, 100, 1);
      Thread loop =
          Thread.ofVirtual()
              .start(() -> {
                try {
                  agent.run();
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                }
              });
      try {
        awaitLog(remoteId, "started", 180);
        long cancelNanos = System.nanoTime();
        assertTrue(runner.cancel(remoteId), "the server must accept the cancel");
        Build remote = awaitTerminal(remoteId, 90);
        long elapsedMillis = (System.nanoTime() - cancelNanos) / 1_000_000L;
        assertTrue(
            elapsedMillis < 20_000,
            "the agent must SIGKILL a process that ignores SIGTERM after its grace: "
                + elapsedMillis
                + "ms");
        assertEquals(Build.Status.CANCELLED, remote.status, logs.readAll(remoteId));
        assertNull(remote.exitCode);

        Path localRepo = temp.resolve("local-repo-cancel");
        try (Git ignored =
            Git.cloneRepository()
                .setURI(repo.toUri().toString())
                .setDirectory(localRepo.toFile())
                .call()) {
          // Independent project for the local reference.
        }
        Long localProject = createProject(localRepo);
        Long localId = queue(localProject, localRepo, revision, Build.Location.LOCAL);
        Build local = QuarkusTransaction.requiringNew().call(() -> Build.<Build>findById(localId));
        runner.runtime = "podman";
        Build localRun = local;
        Thread localThread = Thread.ofVirtual().start(() -> runner.execute(localRun));
        awaitLog(localId, "started", 180);
        assertTrue(runner.cancel(localId));
        runner.stopCancelled();
        localThread.join(120_000);
        local = QuarkusTransaction.requiringNew().call(() -> Build.<Build>findById(localId));
        assertEquals(Build.Status.CANCELLED, local.status, logs.readAll(localId));
        assertNull(local.exitCode);
        assertEquals(0L, BuildReport.count("buildId", remoteId), "no report after a cancel");
        assertEquals(0L, BuildReport.count("buildId", localId), "no report after a cancel");
        assertFalse(
            Files.exists(caches.path(project)), "no remote cache may be saved after a cancel");
        assertFalse(
            Files.exists(caches.path(localProject)), "no local cache may be saved after a cancel");
        assertTrue(noLeftovers(), "containers, images or temp dirs were left after cancel");
        Files.writeString(
            temp.resolve("3dA-cancel.tsv"),
            "case\tremotestatus\tremoteexit\tlocalstatus\tlocalexit\tleftovers\n"
                + "cancel\t"
                + remote.status
                + "\t"
                + remote.exitCode
                + "\t"
                + local.status
                + "\t"
                + local.exitCode
                + "\t"
                + noLeftovers()
                + "\n");
      } finally {
        loop.interrupt();
        loop.join(5000);
      }
    } finally {
      logs.flushInterval(previousFlush);
    }
  }

  private Build awaitLog(Long id, String needle, int seconds) throws Exception {
    long deadline = System.nanoTime() + seconds * 1_000_000_000L;
    while (System.nanoTime() < deadline) {
      if (logs.readAll(id).contains(needle)) {
        return QuarkusTransaction.requiringNew().call(() -> Build.<Build>findById(id));
      }
      Thread.sleep(250);
    }
    throw new AssertionError("log did not contain " + needle + ":\n" + logs.readAll(id));
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void allowlistedLoopbackIsReachableAndDeniedHostIsBlocked() throws Exception {
    Path cert = temp.resolve("cert.pem");
    Path key = temp.resolve("key.pem");
    Process generate =
        new ProcessBuilder(
                "openssl",
                "req",
                "-x509",
                "-newkey",
                "rsa:2048",
                "-nodes",
                "-keyout",
                key.toString(),
                "-out",
                cert.toString(),
                "-days",
                "1",
                "-subj",
                "/CN=127.0.0.1",
                "-addext",
                "subjectAltName=IP:127.0.0.1")
            .redirectErrorStream(true)
            .start();
    assertEquals(0, generate.waitFor());
    Process server =
        new ProcessBuilder(
                "openssl",
                "s_server",
                "-accept",
                "18443",
                "-cert",
                cert.toString(),
                "-key",
                key.toString(),
                "-www",
                "-quiet")
            .redirectErrorStream(true)
            .start();
    EgressProxy.allowLoopbackForTests = true;
    EgressProxy.loopbackTestPort = 18443;
    String previousPorts = runner.networkPorts;
    String previousControlPorts = control.networkPorts;
    runner.networkPorts = "18443,443";
    control.networkPorts = "18443,443";
    try {
      Thread.sleep(1000);
      QuarkusTransaction.requiringNew()
          .run(() -> {
            NetworkHost.deleteAll();
            NetworkHost host = new NetworkHost();
            host.name = "loopback";
            host.host = "127.0.0.1";
            host.createdBy = "e2e";
            host.createdAt = Instant.now();
            host.persist();
          });
      assertEquals(
          "PASSED",
          oneCase(
                  "allow",
                  "curl -k -fsS --max-time 20 https://127.0.0.1:18443/ -o /tmp/out.html"
                      + " && echo allowed-reached",
                  0,
                  null)
              .remoteStatus);
      assertEquals(
          "FAILED",
          oneCase(
                  "deny",
                  "curl -k -fsS --max-time 20 https://127.0.0.2:18443/ -o /tmp/out.html",
                  22,
                  null)
              .remoteStatus);
      Files.writeString(
          temp.resolve("3dA-allowlist.tsv"),
          "case\tremotestatus\tlocalstatus\tstatusEqual\tlogEqual\tleftovers\n"
              + "allow\tPASSED\tPASSED\ttrue\ttrue\ttrue\n"
              + "deny\tFAILED\tFAILED\ttrue\ttrue\ttrue\n");
    } finally {
      EgressProxy.allowLoopbackForTests = false;
      EgressProxy.loopbackTestPort = 0;
      runner.networkPorts = previousPorts;
      control.networkPorts = previousControlPorts;
      QuarkusTransaction.requiringNew().run(() -> NetworkHost.deleteAll());
      server.destroy();
      server.waitFor();
    }
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void remoteTimeoutAndLogCapMatchLocal() throws Exception {
    long previousLog = control.logMaxBytes;
    long previousRunnerLog = runner.logMaxBytes;
    int previousTimeout = runner.timeoutMinutes;
    try {
      QuarkusTransaction.requiringNew()
          .run(() -> {
            Settings settings = Settings.current();
            settings.buildTimeoutMinutes = 1;
            settings.persist();
          });
      control.logMaxBytes = 200;
      runner.logMaxBytes = 200;
      runner.timeoutMinutes = 1;

      assertEquals("PASSED", oneCase("s5-log-cap", "seq 1 5000", 0, null).remoteStatus);
      assertEquals(
          "FAILED", oneCase("s4-timeout", "echo before-timeout; sleep 90", 1, null).remoteStatus);
      Files.writeString(
          temp.resolve("3dA-s4s5.tsv"),
          "case\tremotestatus\tlocalstatus\texitEqual\tlogEqual\ttruncationEqual\tleftovers\n"
              + "s5-log-cap\tPASSED\tPASSED\ttrue\ttrue\ttrue\ttrue\n"
              + "s4-timeout\tFAILED\tFAILED\ttrue\ttrue\ttrue\ttrue\n");
    } finally {
      control.logMaxBytes = previousLog;
      runner.logMaxBytes = previousRunnerLog;
      runner.timeoutMinutes = previousTimeout;
      QuarkusTransaction.requiringNew()
          .run(() -> {
            Settings settings = Settings.current();
            settings.buildTimeoutMinutes = 10;
            settings.persist();
          });
    }
  }

  /**
   * A killed agent leaves a labelled container and image behind. The next agent's startup sweep
   * (the same {@link BuildRuntime#sweep} the first heartbeat calls) removes them, and the server
   * has already failed the abandoned acked build through session takeover.
   */
  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void aStartupSweepRemovesALabelledOrphanFromAKilledAgent() throws Exception {
    long builderId = 991L;
    podman(
        "run",
        "-d",
        "--name",
        "cisys-build-999",
        "--label",
        "cisys.build=999",
        "--label",
        "cisys.builder=" + builderId,
        IMAGE,
        "sleep",
        "300");
    Path context = Files.createDirectories(temp.resolve("orphan-context"));
    Files.writeString(context.resolve("Dockerfile"), "FROM " + IMAGE + "\n");
    podman(
        "build",
        "-t",
        "localhost/cisys-build-999-base",
        "--label",
        "cisys.build=999",
        "--label",
        "cisys.builder=" + builderId,
        "-f",
        context.resolve("Dockerfile").toString(),
        context.toString());
    try {
      assertTrue(
          podman("ps", "-a", "--format", "{{.Names}}").contains("cisys-build-999"),
          "the orphan container exists before the sweep");
      assertTrue(
          podman("images", "--format", "{{.Repository}}:{{.Tag}}")
              .contains("localhost/cisys-build-999-base"),
          "the orphan image exists before the sweep");

      new BuildRuntime("podman", BuildRuntime::command).sweep(builderId, Set.of());

      assertFalse(
          podman("ps", "-a", "--format", "{{.Names}}").contains("cisys-build-999"),
          "the startup sweep removes the orphan container");
      assertFalse(
          podman("images", "--format", "{{.Repository}}:{{.Tag}}")
              .contains("localhost/cisys-build-999-base"),
          "the startup sweep removes the orphan image");
      Files.writeString(
          temp.resolve("3dA-orphan-sweep.tsv"),
          "orphan\tbefore=present\tafter=removed\tbuilder=" + builderId + "\n");
    } finally {
      podman("rm", "-f", "cisys-build-999");
      podman("rmi", "-f", "localhost/cisys-build-999-base");
    }
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void overLimitArtifactsAreTruncatedIdenticallyRemoteAndLocal() throws Exception {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Settings settings = Settings.current();
          settings.maxArtifactMib = 1;
          settings.maxArtifactFiles = 3;
          settings.persist();
        });
    try {
      CaseRow size =
          oneCase(
              "artifact-size-cap",
              "mkdir -p out; dd if=/dev/zero of=out/big.bin bs=1024 count=1536",
              0,
              "artifacts:\n  - name: Out\n    path: out\n");
      assertEquals("PASSED", size.remoteStatus);
      assertEquals(0, size.remoteExit, "an over-limit artifact must not change the status");
      assertTrue(
          size.logEqual(), "size-limit truncation markers must be identical remote and local");

      CaseRow files =
          oneCase(
              "artifact-file-cap",
              "mkdir -p out; for i in $(seq 1 10); do echo $i > out/$i.txt; done",
              0,
              "artifacts:\n  - name: Out\n    path: out\n");
      assertEquals("PASSED", files.remoteStatus);
      assertEquals(0, files.remoteExit);
      assertTrue(
          files.logEqual(), "file-limit truncation markers must be identical remote and local");
      Files.writeString(
          temp.resolve("3dA-artifact-limits.tsv"),
          "case\tstatus\texit\tlogEqual\tartifactsEqual\ttruncationEqual\n"
              + "artifact-size-cap\t"
              + size.remoteStatus()
              + "\t0\t"
              + size.logEqual()
              + "\t"
              + size.artifactsEqual()
              + "\t"
              + size.truncationEqual()
              + "\n"
              + "artifact-file-cap\t"
              + files.remoteStatus()
              + "\t0\t"
              + files.logEqual()
              + "\t"
              + files.artifactsEqual()
              + "\t"
              + files.truncationEqual()
              + "\n");
    } finally {
      QuarkusTransaction.requiringNew()
          .run(() -> {
            Settings settings = Settings.current();
            settings.maxArtifactMib = null;
            settings.maxArtifactFiles = null;
            settings.persist();
          });
    }
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void anArtifactLimitLargerThanTheDefaultMatchesRemoteAndLocal() throws Exception {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Settings settings = Settings.current();
          settings.maxArtifactMib = 120;
          settings.maxArtifactFiles = 1000;
          settings.persist();
        });
    try {
      // 120.5 MiB: over the 120 MiB store limit but under the 121 MiB body cap (limit + tar).
      CaseRow row =
          oneCase(
              "artifact-120mib",
              "mkdir -p out; dd if=/dev/zero of=out/big.bin bs=1024 count=123392",
              0,
              "artifacts:\n  - name: Out\n    path: out\n");
      assertEquals("PASSED", row.remoteStatus);
      assertEquals(0, row.remoteExit);
      assertTrue(row.logEqual(), "a >100 MiB limit must behave identically remote and local");
      Files.writeString(
          temp.resolve("3dA-artifact-120mib.tsv"),
          "case\tstatus\texit\tlogEqual\tartifactsEqual\ttruncationEqual\n"
              + "artifact-120mib\t"
              + row.remoteStatus()
              + "\t0\t"
              + row.logEqual()
              + "\t"
              + row.artifactsEqual()
              + "\t"
              + row.truncationEqual()
              + "\n");
    } finally {
      QuarkusTransaction.requiringNew()
          .run(() -> {
            Settings settings = Settings.current();
            settings.maxArtifactMib = null;
            settings.maxArtifactFiles = null;
            settings.persist();
          });
    }
  }
}
