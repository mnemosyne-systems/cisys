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
import static org.junit.jupiter.api.Assertions.assertNull;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The local runner claims only LOCAL builds; new builds snapshot the project's location. */
@QuarkusTest
class BuildQueueLocationTest {
  @Inject BuildRunner runner;
  @Inject BuildLogs logs;
  Long project;

  @BeforeEach
  void setup() {
    runner = io.quarkus.arc.ClientProxy.unwrap(runner);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          Project.deleteAll();
        });
    runner.concurrency = 1;
    runner.queueLimit = 100;
    project =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              String n = UUID.randomUUID().toString();
              p.name = "location-" + n;
              p.ownerSubject = "owner";
              p.repositoryUrl = "https://github.com/example/" + n + ".git";
              p.persist();
              return p.id;
            });
  }

  @AfterEach
  void cleanup() {
    runner.concurrency = 1;
    runner.queueLimit = 100;
    SettingsResourceTest.clearQueue();
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          Project.deleteAll();
        });
  }

  private Build submit() {
    return runner.submit(
        project,
        "owner",
        "https://github.com/example/" + project + ".git",
        new BuildResource.RunRequest("main", null));
  }

  private Build read(Long id) {
    return QuarkusTransaction.requiringNew().call(() -> Build.findById(id));
  }

  private void projectLocation(Build.Location location) {
    QuarkusTransaction.requiringNew()
        .run(() -> Project.<Project>findById(project).buildLocation = location);
  }

  private void move(Long buildId, Build.Location location) {
    QuarkusTransaction.requiringNew()
        .run(() -> Build.update("location = ?1 where id = ?2", location, buildId));
  }

  @Test
  void localClaimSkipsRemoteQueuedBuilds() {
    Build remote = submit();
    move(remote.id, Build.Location.REMOTE);
    Build local = submit();

    Build claimed = runner.claim();
    assertNotNull(claimed);
    assertEquals(local.id, claimed.id);
    assertNull(runner.claim(), "the remote build must not be claimed locally");
    assertEquals(Build.Status.QUEUED, read(remote.id).status);
  }

  @Test
  void localRunningCountCountsLocalBuildsOnly() {
    Build remote = submit();
    move(remote.id, Build.Location.REMOTE);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build b = Build.findById(remote.id);
          b.status = Build.Status.RUNNING;
          b.startedAt = java.time.Instant.now();
        });
    Build local = submit();

    // concurrency is 1, but the remote RUNNING row does not consume the local slot.
    assertEquals(local.id, runner.claim().id);
    assertNull(runner.claim());
    assertEquals(Build.Status.RUNNING, read(remote.id).status);
  }

  @Test
  void manualAndPollSnapshotsProjectLocation() {
    projectLocation(Build.Location.REMOTE);
    Build manual = submit();
    assertEquals(Build.Location.REMOTE, manual.location);
    assertEquals(Build.Location.REMOTE, read(manual.id).location);

    Build poll =
        runner.submit(
            project,
            "poll",
            "https://github.com/example/" + project + ".git",
            "main",
            null,
            "abc123",
            Build.Trigger.POLL,
            "poll",
            null,
            null);
    assertEquals(Build.Location.REMOTE, poll.location);
    assertEquals(Build.Location.REMOTE, read(poll.id).location);
  }

  @Test
  void pullRequestBuildsAreAlwaysLocal() {
    projectLocation(Build.Location.REMOTE);
    BuildRunner.Submission submission =
        runner.submitPullRequest(
            project,
            "https://github.com/example/" + project + ".git",
            "main",
            "pr-" + UUID.randomUUID(),
            7,
            "GITHUB");
    assertEquals(Build.Location.LOCAL, submission.build().location);
    assertEquals(Build.Location.LOCAL, read(submission.build().id).location);
  }

  @Test
  void resubmissionSnapshotsTheProjectsCurrentLocation() {
    Build first = submit();
    assertEquals(Build.Location.LOCAL, first.location);
    projectLocation(Build.Location.REMOTE);
    Build rerun = submit();
    assertEquals(Build.Location.REMOTE, read(rerun.id).location);
  }
}
