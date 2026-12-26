/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Scheduled builds against a real local repository, like {@link CommitPollerTest}. */
@QuarkusTest
class ScheduledBuildsTest {
  @Inject ScheduledBuilds schedules;
  @Inject BuildRunner runner;
  @Inject RepositoryMirror mirrors;

  @TempDir Path root;

  static final Instant DUE = Instant.parse("2026-11-30T02:00:00Z");
  static final Instant NOW = Instant.parse("2026-11-30T02:00:10Z");

  @BeforeEach
  void setUp() {
    runner = io.quarkus.arc.ClientProxy.unwrap(runner);
    mirrors = io.quarkus.arc.ClientProxy.unwrap(mirrors);
    schedules = io.quarkus.arc.ClientProxy.unwrap(schedules);
    schedules.beforeInsert = () -> {};
    schedules.maxDelay = Duration.ofHours(1);
    schedules.warned.clear();
    clean();
    schedulesEnabled(true);
    mirrors.maxMib = 4096;
    mirrors.readFailure = (op, detail) -> false;
    runner.queueLimit = 100;
  }

  @AfterEach
  void clean() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          BuildSchedule.deleteAll();
          ProjectBranch.deleteAll();
          Project.deleteAll();
          Settings.deleteAll();
        });
    mirrors.deleteAll();
  }

  static void schedulesEnabled(boolean enabled) {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Settings s = Settings.findById(1L);
          if (s == null) {
            s = new Settings();
            s.persist();
          }
          s.schedulesEnabled = enabled;
        });
  }

  Path repository() throws Exception {
    Path dir = Files.createDirectory(root.resolve("repo"));
    try (Git git = Git.init().setDirectory(dir.toFile()).setInitialBranch("main").call()) {
      return dir;
    }
  }

  String commit(Path repo, String path, String content) throws Exception {
    Path file = repo.resolve(path);
    Files.createDirectories(file.getParent() == null ? repo : file.getParent());
    Files.writeString(file, content);
    try (Git git = Git.open(repo.toFile())) {
      git.add().addFilepattern(".").call();
      return git.commit()
          .setMessage("change")
          .setAuthor("tester", "t@example.com")
          .setCommitter("tester", "t@example.com")
          .call()
          .name();
    }
  }

  String workflow(Path repo) throws Exception {
    return commit(repo, Workflow.PATH, "name: test\ncontainer: alpine:3.23\n");
  }

  Long project(Path repo) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Project p = new Project();
          p.name = "scheduled";
          p.ownerSubject = "owner";
          p.repositoryUrl = repo.toUri().toString();
          p.persist();
          return p.id;
        });
  }

  Long schedule(Long projectId, String branch, Instant nextRunAt) {
    return schedule(projectId, branch, nextRunAt, null, true);
  }

  Long schedule(
      Long projectId, String branch, Instant nextRunAt, Instant lastFiredAt, boolean enabled) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          BuildSchedule s = new BuildSchedule();
          s.projectId = projectId;
          s.branch = branch;
          s.cron = "0 2 * * *";
          s.timeZone = "UTC";
          s.nextRunAt = nextRunAt;
          s.lastFiredAt = lastFiredAt;
          s.enabled = enabled;
          s.persist();
          return s.id;
        });
  }

  List<Build> builds(Long projectId) {
    return QuarkusTransaction.requiringNew()
        .call(() -> Build.<Build>list("projectId = ?1 order by number", projectId));
  }

  Instant nextRunAt(Long id) {
    return QuarkusTransaction.requiringNew()
        .call(() -> BuildSchedule.<BuildSchedule>findById(id).nextRunAt);
  }

  Instant lastFiredAt(Long id) {
    return QuarkusTransaction.requiringNew()
        .call(() -> BuildSchedule.<BuildSchedule>findById(id).lastFiredAt);
  }

  @Test
  void queuesTheBranchTipAndAdvances() throws Exception {
    Path repo = repository();
    String tip = workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE);

    assertEquals(1, schedules.run(NOW));

    List<Build> builds = builds(projectId);
    assertEquals(1, builds.size());
    assertEquals(Build.Trigger.SCHEDULE, builds.get(0).trigger);
    assertEquals("schedule#" + id, builds.get(0).triggerActor);
    assertEquals(tip, builds.get(0).revision);
    assertEquals("main", builds.get(0).branch);
    assertEquals(DUE, lastFiredAt(id));
    assertEquals(Instant.parse("2026-12-01T02:00:00Z"), nextRunAt(id));
    assertEquals(0, schedules.run(NOW));
  }

  @Test
  void worksWithPollingOff() throws Exception {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Settings s = Settings.findById(1L);
          if (s == null) {
            s = new Settings();
            s.persist();
          }
          s.pollEnabled = false;
          s.pullRequestsEnabled = false;
        });
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    schedule(projectId, "main", DUE);

    assertEquals(1, schedules.run(NOW));
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = @Claim(key = "sub", value = "admin-id"))
  void runsOlderThanTheMaximumDelayAreDropped() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE);
    Instant next = DUE.plus(Duration.ofDays(1));
    Instant afterDeadline = DUE.plus(schedules.maxDelay).plusSeconds(1);

    assertEquals(0, schedules.run(afterDeadline));
    assertEquals(next, nextRunAt(id));
    assertEquals(0, schedules.run(afterDeadline.plusSeconds(30)));
    assertEquals(0, builds(projectId).size());
    assertNull(lastFiredAt(id));
    given()
        .get("/api/projects/" + projectId + "/schedules")
        .then()
        .statusCode(200)
        .body("schedules[0].nextRunAt", equalTo(next.toString()))
        .body("schedules[0].lastFiredAt", nullValue());

    assertEquals(1, schedules.run(next));
    assertEquals(next, lastFiredAt(id));
  }

  @Test
  void aLateTickStillFiresOnce() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE);

    assertEquals(1, schedules.run(DUE.plusSeconds(600)));
    assertEquals(DUE, lastFiredAt(id));
    assertEquals(0, schedules.run(DUE.plusSeconds(630)));
    assertEquals(1, builds(projectId).size());
  }

  @Test
  void nothingRunsWhileScheduledBuildsAreOff() throws Exception {
    schedulesEnabled(false);
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE);

    assertEquals(0, schedules.run(NOW));
    assertEquals(0, builds(projectId).size());
    assertEquals(DUE, nextRunAt(id));
    assertNull(lastFiredAt(id));
  }

  @Test
  void disabledScheduleIsSkipped() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE, null, false);

    assertEquals(0, schedules.run(NOW));
    assertEquals(0, builds(projectId).size());
    assertNull(lastFiredAt(id));
  }

  @Test
  void notDueYet() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE);

    assertEquals(0, schedules.run(DUE.minusSeconds(1)));
    assertEquals(0, builds(projectId).size());
    assertNull(lastFiredAt(id));
  }

  @Test
  void doesNotFireInCurrentMinuteWhenInitializedAtNow() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE.plusSeconds(86400), DUE.plusSeconds(5), true);

    assertEquals(0, schedules.run(NOW));
    assertEquals(0, builds(projectId).size());
    assertEquals(DUE.plusSeconds(5), lastFiredAt(id));
  }

  @Test
  void skipsWhileThePreviousScheduledBuildIsActive() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE);
    assertEquals(1, schedules.run(NOW));

    QuarkusTransaction.requiringNew()
        .run(() ->
            BuildSchedule.update("lastFiredAt = ?1 where id = ?2", DUE.minusSeconds(86400), id));
    assertEquals(0, schedules.run(NOW));
    assertEquals(1, builds(projectId).size());
    assertEquals(DUE, lastFiredAt(id));
    assertEquals(Instant.parse("2026-12-01T02:00:00Z"), nextRunAt(id));
  }

  @Test
  void skipsAMissingBranchOrWorkflow() throws Exception {
    Path repo = repository();
    commit(repo, "README.md", "no workflow");
    Long projectId = project(repo);
    Long missing = schedule(projectId, "gone", DUE);
    Long noWorkflow = schedule(projectId, "main", DUE);

    assertEquals(0, schedules.run(NOW));
    assertEquals(0, builds(projectId).size());
    assertEquals(DUE, lastFiredAt(missing));
    assertEquals(DUE, lastFiredAt(noWorkflow));
    assertEquals(Instant.parse("2026-12-01T02:00:00Z"), nextRunAt(missing));
    assertEquals(Instant.parse("2026-12-01T02:00:00Z"), nextRunAt(noWorkflow));
  }

  @Test
  void aFullQueueSkipsRunAndAdvancesLastFiredAt() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE);
    runner.queueLimit = 0;

    assertEquals(0, schedules.run(NOW));
    assertEquals(0, builds(projectId).size());
    assertEquals(DUE, lastFiredAt(id));

    runner.queueLimit = 100;
    assertEquals(0, schedules.run(NOW.plusSeconds(5)));
    assertEquals(0, builds(projectId).size());
  }

  @Test
  void aRunWhoseBuildNeverCommitsStaysDue() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE);
    schedules.beforeInsert =
        () -> {
          throw new IllegalStateException("stopped");
        };

    assertEquals(0, schedules.run(NOW));
    assertEquals(0, builds(projectId).size());
    assertNull(lastFiredAt(id));

    schedules.beforeInsert = () -> {};
    assertEquals(1, schedules.run(NOW));
    assertEquals(1, builds(projectId).size());
    assertEquals(DUE, lastFiredAt(id));
  }

  @Test
  void aFailedFetchRetriesUntilItSucceeds() throws Exception {
    Long projectId = project(root.resolve("repo"));
    Long id = schedule(projectId, "main", DUE);

    assertEquals(0, schedules.run(NOW));
    assertEquals(0, schedules.run(NOW.plusSeconds(30)));
    assertNull(lastFiredAt(id));

    workflow(repository());
    assertEquals(1, schedules.run(NOW.plusSeconds(60)));
    assertEquals(1, builds(projectId).size());
    assertEquals(DUE, lastFiredAt(id));
  }

  @Test
  void scheduledBuildsUseTheMirrorAndKeepIt() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    schedule(projectId, "main", DUE);
    schedules.run(NOW);

    Build build = builds(projectId).get(0);
    assertEquals(mirrors.path(projectId), runner.mirrorFor(build));
    assertNotNull(build.revision);
  }

  @Test
  void schedulesAreDeletedWithTheirProject() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    schedule(projectId, "main", DUE);

    QuarkusTransaction.requiringNew().run(() -> Project.deleteById(projectId));
    assertEquals(0L, (long) QuarkusTransaction.requiringNew().call(() -> BuildSchedule.count()));
  }
}
