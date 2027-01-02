/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** End-to-end persistence, REST API, access-control, and recovery checks for independent jobs. */
@QuarkusTest
class BuildJobsTest {
  @Inject BuildRunner runner;
  @Inject RepositoryMirror mirrors;
  @Inject BuildLogs logs;

  @TempDir Path temp;

  @BeforeEach
  void unwrap() {
    runner = io.quarkus.arc.ClientProxy.unwrap(runner);
  }

  private String script() throws Exception {
    Path script = temp.resolve("fake-runtime");
    Files.writeString(
        script,
        """
        #!/bin/sh
        case "$1" in
          images)
            for arg in "$@"; do
              if [ "$arg" = "-q" ]; then exit 0; fi
            done
            printf 'alpine\\t3.23\\t0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\\n'
            ;;
          image)
            echo 'example/alpine@sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'
            ;;
          build)
            for arg in "$@"; do
              case "$arg" in
                *Dockerfile.prepare) echo 'prepare ok'; exit 0;;
                *Dockerfile.job-0) echo 'job zero ok'; exit 0;;
                *Dockerfile.job-1) echo 'job one boom'; exit 4;;
              esac
            done
            ;;
        esac
        exit 0
        """);
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
    return script.toString();
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = @Claim(key = "sub", value = "jobs-lead"))
  void executesJobsIndependentlyWithPerJobLogsAndExposesEndpoints() throws Exception {
    String unique = "jobs-" + UUID.randomUUID();
    long projectId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = unique;
              p.repositoryUrl = "https://example.invalid/" + unique + ".git";
              p.ownerSubject = "jobs-lead";
              p.privateRepository = false;
              p.persist();
              ProjectMember m = new ProjectMember();
              m.projectId = p.id;
              m.subject = "jobs-lead";
              m.role = ProjectMember.TeamRole.LEAD;
              m.createdAt = Instant.now();
              m.persist();
              return p.id;
            });

    Path repo = mirrors.path(projectId);
    Files.createDirectories(repo);
    try (Git git = Git.init().setDirectory(repo.toFile()).setInitialBranch("main").call()) {
      Files.createDirectories(repo.resolve(".cisys/workflows"));
      Files.writeString(
          repo.resolve(Workflow.PATH),
          """
          name: jobs
          container: alpine:3.23
          jobs:
            - job: Package
              needs: [Test]
              steps:
                - name: Zip
                  run: echo pkg
            - job: Test
              needs: [Build]
              timeout: 7
              steps:
                - name: Run
                  run: echo test
            - job: Build
              steps:
                - name: Compile
                  run: echo build
          """);
      git.add().addFilepattern(".").call();
      git.commit()
          .setMessage("jobs workflow")
          .setAuthor("Test", "test@example.com")
          .setCommitter("Test", "test@example.com")
          .call();
    }

    long buildId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              if (AllowedImage.findById("alpine:3.23") == null) {
                AllowedImage image = new AllowedImage();
                image.name = "alpine:3.23";
                image.persist();
              }
              Build b = new Build();
              b.projectId = projectId;
              b.repositoryUrl = "https://example.invalid/" + unique + ".git";
              b.number = Build.nextNumber(projectId);
              b.status = Build.Status.RUNNING;
              b.trigger = Build.Trigger.POLL;
              b.branch = "main";
              b.requestedBy = "test";
              b.requestedAt = Instant.now();
              b.startedAt = Instant.now();
              b.persist();
              return b.id;
            });

    runner.runtime = script();
    runner.logMaxBytes = 1_000_000;
    try {
      Build build = QuarkusTransaction.requiringNew().call(() -> Build.findById(buildId));
      runner.execute(build);
    } finally {
      runner.runtime = "podman";
    }

    Build completed = QuarkusTransaction.requiringNew().call(() -> Build.findById(buildId));
    assertEquals(Build.Status.FAILED, completed.status);
    assertEquals(4, completed.exitCode);

    List<BuildJobExecution> rows =
        QuarkusTransaction.requiringNew().call(() -> BuildJobExecution.of(buildId));
    assertEquals(3, rows.size());

    BuildJobExecution j0 = rows.get(0);
    assertEquals("Build", j0.name);
    assertEquals(BuildJobExecution.Status.PASSED, j0.status);
    assertEquals(0, j0.exitCode);
    assertNotNull(j0.startedAt);
    assertNotNull(j0.finishedAt);

    BuildJobExecution j1 = rows.get(1);
    assertEquals("Test", j1.name);
    assertEquals(BuildJobExecution.Status.FAILED, j1.status);
    assertEquals(4, j1.exitCode);
    assertEquals(7, j1.timeoutMinutes);

    BuildJobExecution j2 = rows.get(2);
    assertEquals("Package", j2.name);
    assertEquals(BuildJobExecution.Status.SKIPPED, j2.status);
    assertNull(j2.exitCode);
    assertNull(j2.startedAt);
    assertNotNull(j2.finishedAt);

    String log0 = QuarkusTransaction.requiringNew().call(() -> logs.readAllJob(j0.id));
    String log1 = QuarkusTransaction.requiringNew().call(() -> logs.readAllJob(j1.id));
    String log2 = QuarkusTransaction.requiringNew().call(() -> logs.readAllJob(j2.id));
    assertTrue(log0.contains("job zero ok"), log0);
    assertTrue(log1.contains("job one boom"), log1);
    assertEquals("", log2);

    given()
        .get("/api/project-pages/" + unique + "/builds/" + buildId + "/jobs")
        .then()
        .statusCode(200)
        .body("$", hasSize(3))
        .body("[0].name", equalTo("Build"))
        .body("[0].status", equalTo("PASSED"))
        .body("[1].name", equalTo("Test"))
        .body("[1].needs[0]", equalTo("Build"))
        .body("[1].timeoutMinutes", equalTo(7))
        .body("[1].status", equalTo("FAILED"))
        .body("[2].name", equalTo("Package"))
        .body("[2].status", equalTo("SKIPPED"));

    given()
        .get("/api/project-pages/" + unique + "/builds/" + buildId + "/jobs/" + j1.id + "/log")
        .then()
        .statusCode(200)
        .body(containsString("job one boom"));

    given()
        .get("/api/projects/" + projectId + "/builds/" + buildId + "/jobs")
        .then()
        .statusCode(200)
        .body("$", hasSize(3))
        .body("[1].status", equalTo("FAILED"));

    given()
        .get("/api/projects/" + projectId + "/builds/" + buildId + "/jobs/" + j0.id + "/log")
        .then()
        .statusCode(200)
        .body(containsString("job zero ok"));

    // Cross-build job lookup is rejected.
    given()
        .get(
            "/api/project-pages/"
                + unique
                + "/builds/"
                + (buildId + 999)
                + "/jobs/"
                + j0.id
                + "/log")
        .then()
        .statusCode(404);
  }

  @Test
  void recoverMarksRunningAndQueuedJobsAsFailedAndSkipped() {
    long[] ids =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = "recover-jobs-" + UUID.randomUUID();
              p.repositoryUrl = "https://example.invalid/r.git";
              p.ownerSubject = "owner";
              p.persist();

              Build b = new Build();
              b.projectId = p.id;
              b.number = Build.nextNumber(p.id);
              b.status = Build.Status.RUNNING;
              b.location = Build.Location.LOCAL;
              b.branch = "main";
              b.startedAt = Instant.now();
              b.persist();

              BuildJobExecution running = new BuildJobExecution();
              running.buildId = b.id;
              running.position = 0;
              running.name = "Build";
              running.status = BuildJobExecution.Status.RUNNING;
              running.startedAt = Instant.now();
              running.persist();

              BuildJobExecution queued = new BuildJobExecution();
              queued.buildId = b.id;
              queued.position = 1;
              queued.name = "Test";
              queued.status = BuildJobExecution.Status.QUEUED;
              queued.persist();

              return new long[] {b.id, running.id, queued.id};
            });

    runner.recover(null);

    BuildJobExecution r =
        QuarkusTransaction.requiringNew().call(() -> BuildJobExecution.findById(ids[1]));
    BuildJobExecution q =
        QuarkusTransaction.requiringNew().call(() -> BuildJobExecution.findById(ids[2]));
    assertEquals(BuildJobExecution.Status.FAILED, r.status);
    assertNotNull(r.finishedAt);
    assertEquals(BuildJobExecution.Status.SKIPPED, q.status);
    assertNotNull(q.finishedAt);
    String recoveredLog = QuarkusTransaction.requiringNew().call(() -> logs.readAllJob(ids[1]));
    assertTrue(recoveredLog.contains("Server restarted during build"), recoveredLog);
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = @Claim(key = "sub", value = "jobs-lead"))
  void storesMultiJobArtifactsOnMainNodeAndSharesWorkspaceBetweenDependentJobs() throws Exception {
    String unique = "jobs-art-" + UUID.randomUUID();
    long projectId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = unique;
              p.repositoryUrl = "https://example.invalid/" + unique + ".git";
              p.ownerSubject = "jobs-lead";
              p.privateRepository = false;
              p.persist();
              ProjectMember m = new ProjectMember();
              m.projectId = p.id;
              m.subject = "jobs-lead";
              m.role = ProjectMember.TeamRole.LEAD;
              m.createdAt = Instant.now();
              m.persist();
              return p.id;
            });

    Path repo = mirrors.path(projectId);
    Files.createDirectories(repo);
    try (Git git = Git.init().setDirectory(repo.toFile()).setInitialBranch("main").call()) {
      Files.createDirectories(repo.resolve(".cisys/workflows"));
      Files.writeString(
          repo.resolve(Workflow.PATH),
          """
          name: jobs-art
          container: alpine:3.23
          jobs:
            - job: Build
              workspace: share
              artifacts:
                - name: Binaries
                  path: out/*.bin
              steps:
                - name: Compile
                  run: echo compile
            - job: Test
              needs: [Build]
              artifacts:
                - name: Results
                  path: reports/result.txt
              steps:
                - name: Verify
                  run: echo verify
          """);
      git.add().addFilepattern(".").call();
      git.commit()
          .setMessage("multi-job artifacts")
          .setAuthor("Test", "test@example.com")
          .setCommitter("Test", "test@example.com")
          .call();
    }

    Path jarArchive = temp.resolve("j0-art.tar");
    Files.write(
        jarArchive, new ArtifactArchiveTest.Tar().file("./out/app.bin", "bin-data").bytes());
    Path wsArchive = temp.resolve("j0-ws.tar");
    Files.write(
        wsArchive, new ArtifactArchiveTest.Tar().file("./build/gen.txt", "gen-data").bytes());
    Path reportArchive = temp.resolve("j1-art.tar");
    Files.write(
        reportArchive,
        new ArtifactArchiveTest.Tar().file("./reports/result.txt", "ok-data").bytes());

    Path podmanScript = temp.resolve("podman");
    Files.writeString(
        podmanScript,
        """
        #!/bin/sh
        case "$1" in
          version) echo '5.4.0'; exit 0;;
          info) echo 'cgroupfs'; exit 0;;
          images)
            for arg in "$@"; do if [ "$arg" = "-q" ]; then exit 0; fi; done
            printf 'alpine\\t3.23\\t0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\\n'
            ;;
          image)
            echo 'example/alpine@sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'
            ;;
          build)
            file="" art="" ws="" ctx="" prev=""
            for arg in "$@"; do
              case "$prev" in -f) file="$arg";; esac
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
                test -f "$ctx/inputs-1/out/app.bin" || exit 91
                test -f "$ctx/inputs-1/build/gen.txt" || exit 92
                cp "%s" "$art/artifacts.tar"
                ;;
            esac
            exit 0
            ;;
        esac
        exit 0
        """
            .formatted(jarArchive, wsArchive, reportArchive));
    Files.setPosixFilePermissions(podmanScript, PosixFilePermissions.fromString("rwx------"));

    long buildId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              if (AllowedImage.findById("alpine:3.23") == null) {
                AllowedImage image = new AllowedImage();
                image.name = "alpine:3.23";
                image.persist();
              }
              Build b = new Build();
              b.projectId = projectId;
              b.repositoryUrl = "https://example.invalid/" + unique + ".git";
              b.number = Build.nextNumber(projectId);
              b.status = Build.Status.RUNNING;
              b.trigger = Build.Trigger.POLL;
              b.branch = "main";
              b.requestedBy = "test";
              b.requestedAt = Instant.now();
              b.startedAt = Instant.now();
              b.persist();
              return b.id;
            });

    runner.runtime = podmanScript.toString();
    runner.logMaxBytes = 1_000_000;
    try {
      Build build = QuarkusTransaction.requiringNew().call(() -> Build.findById(buildId));
      runner.execute(build);
    } finally {
      runner.runtime = "podman";
    }

    Build completed = QuarkusTransaction.requiringNew().call(() -> Build.findById(buildId));
    assertEquals(Build.Status.PASSED, completed.status, logs.readAll(buildId));

    given()
        .get("/api/project-pages/" + unique + "/builds/" + buildId + "/artifacts")
        .then()
        .statusCode(200)
        .body("truncated", equalTo(false))
        .body("files", hasSize(2))
        .body("files[0].name", equalTo("Binaries"))
        .body("files[0].path", equalTo("out/app.bin"))
        .body("files[1].name", equalTo("Results"))
        .body("files[1].path", equalTo("reports/result.txt"));
  }
}
