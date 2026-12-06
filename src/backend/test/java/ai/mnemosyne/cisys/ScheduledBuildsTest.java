/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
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
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          BuildSchedule s = new BuildSchedule();
          s.projectId = projectId;
          s.branch = branch;
          s.cron = "0 2 * * *";
          s.timeZone = "UTC";
          s.nextRunAt = nextRunAt;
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
    assertEquals(tip, builds.get(0).revision);
    assertEquals("main", builds.get(0).branch);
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
  void missedRunsQueueOnce() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE.minusSeconds(86400 * 5));

    assertEquals(1, schedules.run(NOW));
    assertEquals(1, builds(projectId).size());
    assertEquals(Instant.parse("2026-12-01T02:00:00Z"), nextRunAt(id));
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
  }

  @Test
  void notDueYet() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    schedule(projectId, "main", NOW.plusSeconds(60));

    assertEquals(0, schedules.run(NOW));
    assertEquals(0, builds(projectId).size());
  }

  @Test
  void skipsWhileThePreviousScheduledBuildIsActive() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE);
    assertEquals(1, schedules.run(NOW));

    QuarkusTransaction.requiringNew()
        .run(() -> BuildSchedule.update("nextRunAt = ?1 where id = ?2", DUE, id));
    assertEquals(0, schedules.run(NOW));
    assertEquals(1, builds(projectId).size());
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
    assertEquals(Instant.parse("2026-12-01T02:00:00Z"), nextRunAt(missing));
    assertEquals(Instant.parse("2026-12-01T02:00:00Z"), nextRunAt(noWorkflow));
  }

  @Test
  void aFullQueueRetriesNextTick() throws Exception {
    Path repo = repository();
    workflow(repo);
    Long projectId = project(repo);
    Long id = schedule(projectId, "main", DUE);
    runner.queueLimit = 0;

    assertEquals(0, schedules.run(NOW));
    assertEquals(DUE, nextRunAt(id));

    runner.queueLimit = 100;
    assertEquals(1, schedules.run(NOW));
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
    assertEquals(DUE, nextRunAt(id));

    schedules.beforeInsert = () -> {};
    assertEquals(1, schedules.run(NOW));
    assertEquals(1, builds(projectId).size());
  }

  @Test
  void aFailedFetchRetriesNextTick() {
    Long projectId = project(root.resolve("missing"));
    Long id = schedule(projectId, "main", DUE);

    assertEquals(0, schedules.run(NOW));
    assertEquals(DUE, nextRunAt(id));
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
