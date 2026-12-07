/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class BuilderControlPlaneTest {
  @Inject BuilderControlPlane control;
  @Inject BuilderEnrolmentService service;

  Long builder;
  Long project;
  String name;
  String previousNetworkPorts;

  @BeforeEach
  void setup() {
    control = io.quarkus.arc.ClientProxy.unwrap(control);
    service = io.quarkus.arc.ClientProxy.unwrap(service);
    control.claimUpdateHook = null;
    control.heartbeatHook = null;
    control.afterClaimHook = null;
    control.allowPrivateProjects = false;
    previousNetworkPorts = control.networkPorts;
    control.networkPorts = "443";
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
    name = "builder-" + UUID.randomUUID().toString().substring(0, 8);
    builder = newBuilder(name, 2, Builder.Status.ONLINE);
    project = newProject(false);
  }

  @AfterEach
  void cleanup() {
    control.claimUpdateHook = null;
    control.heartbeatHook = null;
    control.afterClaimHook = null;
    control.networkPorts = previousNetworkPorts;
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
  }

  private Long newBuilder(String builderName, int slots, Builder.Status status) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Builder b = new Builder();
          b.name = builderName;
          b.slots = slots;
          b.status = status;
          b.createdAt = Instant.now();
          b.persistAndFlush();
          return b.id;
        });
  }

  private Long newProject(boolean privateRepository) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Project p = new Project();
          p.name = "project-" + UUID.randomUUID();
          p.ownerSubject = "owner";
          p.repositoryUrl = "https://github.com/example/" + UUID.randomUUID() + ".git";
          p.privateRepository = privateRepository;
          p.persistAndFlush();
          return p.id;
        });
  }

  private Long queued(Long projectId, Build.Trigger trigger) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = projectId;
          b.number = System.nanoTime();
          b.status = Build.Status.QUEUED;
          b.location = Build.Location.REMOTE;
          b.trigger = trigger;
          b.requestedAt = Instant.now();
          b.repositoryUrl = "https://github.com/example/repo.git";
          b.branch = "main";
          b.revision = "abc" + System.nanoTime();
          b.persistAndFlush();
          return b.id;
        });
  }

  private BuilderControlPlane.ClaimResult claim(String session, int slots, List<Long> running) {
    return QuarkusTransaction.requiringNew()
        .call(() -> control.claim(builder, session, slots, running, true));
  }

  private BuilderControlPlane.WriteResult started(Long id, String session) {
    return QuarkusTransaction.requiringNew().call(() -> control.started(id, builder, session));
  }

  private BuilderControlPlane.LeaseOutcome lease(Long id, String session) {
    return QuarkusTransaction.requiringNew().call(() -> control.lease(id, builder, session));
  }

  private BuilderControlPlane.WriteResult complete(Long id, String session, Build.Status status) {
    return QuarkusTransaction.requiringNew()
        .call(() -> control.complete(id, builder, session, status, 0, null, false, null));
  }

  private Build read(Long id) {
    return QuarkusTransaction.requiringNew().call(() -> Build.findById(id));
  }

  @Test
  void claimSetsOwnershipLeaseAndDisplayName() {
    Long id = queued(project, Build.Trigger.MANUAL);
    BuilderControlPlane.ClaimResult result = claim("session-a", 2, List.of());
    assertEquals(1, result.jobs().size());
    assertEquals(id, result.jobs().get(0).buildId());
    assertFalse(result.jobs().get(0).replayed());
    assertEquals("/api/builder/builds/" + id + "/source", result.jobs().get(0).sourceUrl());
    assertNotNull(result.jobs().get(0).deadline());

    Build stored = read(id);
    assertEquals(Build.Status.RUNNING, stored.status);
    assertEquals(builder, stored.ownerId);
    assertEquals("session-a", stored.ownerSession);
    assertEquals(name, stored.builderDisplayName);
    assertNotNull(stored.startedAt);
    assertNotNull(stored.leaseExpiresAt);
    assertNotNull(stored.deadlineAt);
  }

  @Test
  void leaseAndDeadlineComeFromTheDatabaseClock() {
    Long id = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 1, List.of());
    double lease =
        ((Number)
                Build.getEntityManager()
                    .createNativeQuery(
                        "select extract(epoch from (leaseexpiresat - now())) from build where id = ?1")
                    .setParameter(1, id)
                    .getSingleResult())
            .doubleValue();
    double deadline =
        ((Number)
                Build.getEntityManager()
                    .createNativeQuery(
                        "select extract(epoch from (deadlineat - now())) from build where id = ?1")
                    .setParameter(1, id)
                    .getSingleResult())
            .doubleValue();
    assertTrue(lease > 25 && lease <= 30, "database lease seconds: " + lease);
    assertTrue(deadline > 590 && deadline <= 600, "database deadline seconds: " + deadline);
  }

  @Test
  void leaseRenewsAClaimedBuildBeforeItHasStarted() throws Exception {
    Long id = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 2, List.of());
    assertNull(read(id).executionAckedAt, "the build has been claimed but not acknowledged");
    Instant firstExpiry = read(id).leaseExpiresAt;
    Thread.sleep(50);
    assertEquals(
        BuilderControlPlane.WriteResult.OK,
        lease(id, "session-a").result(),
        "a claimed build may renew its lease before execution starts");
    assertTrue(
        read(id).leaseExpiresAt.isAfter(firstExpiry),
        "the lease must be extended for a claimed build that is still waiting");
  }

  @Test
  void preparationHeartbeatDoesNotClaimASecondCopy() {
    Long id = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 1, List.of());
    BuilderControlPlane.ClaimResult again = claim("session-a", 1, List.of(id));
    assertTrue(again.jobs().isEmpty(), "the build is already being prepared by this session");
    assertEquals(1L, countRunning());
    assertEquals(Build.Status.RUNNING, read(id).status);
  }

  @Test
  void unreportedUnackedIsReplayedAndReportedUnackedIsNot() {
    Long id = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 2, List.of());

    BuilderControlPlane.ClaimResult replayed = claim("session-a", 2, List.of());
    assertEquals(1, replayed.jobs().size());
    assertEquals(id, replayed.jobs().get(0).buildId());
    assertTrue(replayed.jobs().get(0).replayed());

    BuilderControlPlane.ClaimResult known = claim("session-a", 2, List.of(id));
    assertTrue(known.jobs().isEmpty());
  }

  @Test
  void ackedBuildMissingFromRunningIsKeptWhileItsLeaseIsLiveThenFailsWhenExpired() {
    Long id = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 1, List.of());
    assertEquals(BuilderControlPlane.WriteResult.OK, started(id, "session-a"));

    BuilderControlPlane.ClaimResult next = claim("session-a", 1, List.of());
    assertTrue(next.jobs().isEmpty());
    Build active = read(id);
    assertEquals(
        Build.Status.RUNNING,
        active.status,
        "a missing report must not fail an acked build while its lease is still live");
    assertNull(active.failureReason);
    assertNull(active.finishedAt);

    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set leaseexpiresat = now() - interval '1 second' where id = ?1")
                .setParameter(1, id)
                .executeUpdate());
    Long other = queued(project, Build.Trigger.MANUAL);
    BuilderControlPlane.ClaimResult claimed = claim("session-a", 1, List.of());
    Build stored = read(id);
    assertEquals(Build.Status.FAILED, stored.status);
    assertEquals("Builder restarted", stored.failureReason);
    assertNotNull(stored.finishedAt);
    assertEquals(other, claimed.jobs().get(0).buildId(), "the expired build must free its slot");
  }

  @Test
  void claimIsEmptyButUsableWithNoWork() {
    BuilderControlPlane.ClaimResult result = claim("session-a", 2, List.of());
    assertTrue(result.jobs().isEmpty());
    assertTrue(result.kill().isEmpty());
  }

  @Test
  void completedBuildIsNotKilledAgainWhenTheAgentReportsIt() {
    Long id = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 1, List.of());
    assertEquals(BuilderControlPlane.WriteResult.OK, started(id, "session-a"));
    assertEquals(
        BuilderControlPlane.WriteResult.OK, complete(id, "session-a", Build.Status.PASSED));

    BuilderControlPlane.ClaimResult result = claim("session-a", 2, List.of(id));
    assertFalse(
        result.kill().contains(id),
        "a terminal build was already dropped; the server must not echo it back as kill");
  }

  @Test
  void killListsBuildsTheSessionDoesNotOwn() {
    Long own = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 2, List.of());
    Long foreign = queued(project, Build.Trigger.MANUAL);
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set status = 'RUNNING', ownerid = 999,"
                        + " ownersession = 'other', location = 'REMOTE' where id = ?1")
                .setParameter(1, foreign)
                .executeUpdate());
    BuilderControlPlane.ClaimResult result = claim("session-a", 2, List.of(own, foreign, 123456L));
    assertTrue(result.kill().contains(foreign));
    assertTrue(result.kill().contains(123456L));
    assertFalse(result.kill().contains(own));
  }

  @Test
  void liveSecondSessionIsRefusedInsideTheWindow() {
    claim("session-a", 2, List.of());
    assertThrows(BuilderControlPlane.SessionConflict.class, () -> claim("session-b", 2, List.of()));
    assertEquals("session-a", readBuilder().activeSession);
  }

  @Test
  void staleSessionIsTakenOverAndAckedBuildsFail() {
    Long acked = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 2, List.of());
    assertEquals(BuilderControlPlane.WriteResult.OK, started(acked, "session-a"));

    Long unacked = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 2, List.of(acked));
    // The second build is now being prepared by session-a too.
    ageHeartbeat("session-a", 60);

    BuilderControlPlane.ClaimResult result = claim("session-b", 2, List.of());
    assertEquals(Build.Status.FAILED, read(acked).status);
    assertEquals("Builder restarted", read(acked).failureReason);
    assertFalse(
        result.kill().contains(acked),
        "the new session only kills builds it reported; it does not know the old ids");
    boolean replayed = result.jobs().stream().anyMatch(j -> j.buildId() == unacked);
    assertTrue(replayed, "unacked work moves to the new session");
    assertEquals("session-b", read(unacked).ownerSession);
    assertEquals("session-b", readBuilder().activeSession);
  }

  @Test
  void gracefulReleaseAllowsImmediateRestart() {
    claim("session-a", 2, List.of());
    assertTrue(QuarkusTransaction.requiringNew().call(() -> control.release(builder, "session-a")));
    claim("session-b", 2, List.of());
    assertEquals("session-b", readBuilder().activeSession);
  }

  @Test
  void releaseIsRefusedWhileABuildRuns() {
    queued(project, Build.Trigger.MANUAL);
    claim("session-a", 1, List.of());
    assertFalse(
        QuarkusTransaction.requiringNew().call(() -> control.release(builder, "session-a")));
    assertEquals("session-a", readBuilder().activeSession);
  }

  @Test
  void slotsAreNotExceededWhileWorkIsRunning() {
    Long first = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 1, List.of());
    Long second = queued(project, Build.Trigger.MANUAL);

    BuilderControlPlane.ClaimResult result = claim("session-a", 1, List.of(first));
    assertTrue(result.jobs().isEmpty(), "one running build fills a one-slot builder");
    assertEquals(Build.Status.QUEUED, read(second).status);
    assertEquals(1L, countRunning());
  }

  @Test
  void revokeAfterTheClaimUpdateCompensatesTheClaim() throws Exception {
    Long id = queued(project, Build.Trigger.MANUAL);
    CyclicBarrier afterClaim = new CyclicBarrier(2);
    CountDownLatch revokeCommitted = new CountDownLatch(1);
    control.afterClaimHook =
        () -> {
          try {
            afterClaim.await(10, TimeUnit.SECONDS);
            revokeCommitted.await(10, TimeUnit.SECONDS);
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        };
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<Object> claimed =
          pool.submit(() -> {
            try {
              return QuarkusTransaction.requiringNew()
                  .call(() -> control.claim(builder, "session-a", 1, List.of(), true));
            } catch (RuntimeException e) {
              return e;
            }
          });
      afterClaim.await(10, TimeUnit.SECONDS);
      QuarkusTransaction.requiringNew().run(() -> service.revoke(builder));
      revokeCommitted.countDown();
      Object outcome = claimed.get(30, TimeUnit.SECONDS);
      assertTrue(outcome instanceof BuilderControlPlane.ClaimResult);
      assertTrue(
          ((BuilderControlPlane.ClaimResult) outcome).jobs().isEmpty(),
          "a revoked builder must not receive the builds claimed in the losing transaction");
    } finally {
      control.afterClaimHook = null;
    }
    assertEquals(Builder.Status.REVOKED, readBuilder().status);
    assertEquals(
        Build.Status.FAILED,
        read(id).status,
        "revoke committed after the claim update; the claim must compensate");
    assertEquals("Builder revoked", read(id).failureReason);
  }

  @Test
  void drainKeepsRunningWorkButClaimsNothingNew() {
    Long running = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 1, List.of());
    Long queued = queued(project, Build.Trigger.MANUAL);
    assertTrue(QuarkusTransaction.requiringNew().call(() -> service.drain(builder)));

    BuilderControlPlane.ClaimResult result = claim("session-a", 1, List.of(running));
    assertTrue(result.jobs().isEmpty());
    assertEquals(Build.Status.QUEUED, read(queued).status);
    assertEquals(
        BuilderControlPlane.WriteResult.OK,
        lease(running, "session-a").result(),
        "a draining builder may renew its running lease");
    assertEquals(
        BuilderControlPlane.WriteResult.OK, complete(running, "session-a", Build.Status.PASSED));
  }

  @Test
  void revokeFailsRunningWorkAndFencesTheSession() {
    Long id = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 1, List.of());
    assertTrue(QuarkusTransaction.requiringNew().call(() -> service.revoke(builder)));
    Build stored = read(id);
    assertEquals(Build.Status.FAILED, stored.status);
    assertEquals("Builder revoked", stored.failureReason);
    assertEquals(BuilderControlPlane.WriteResult.NOT_FOUND, started(id, "session-a"));
    assertEquals(BuilderControlPlane.WriteResult.NOT_FOUND, lease(id, "session-a").result());
    assertThrows(NotFoundException.class, () -> claim("session-a", 1, List.of()));
  }

  @Test
  void buildScopedWritesAreFencedByBuilderAndSession() {
    Long id = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 1, List.of());
    assertEquals(BuilderControlPlane.WriteResult.SESSION_MISMATCH, started(id, "session-b"));
    assertEquals(BuilderControlPlane.WriteResult.SESSION_MISMATCH, lease(id, "session-b").result());
    assertEquals(
        BuilderControlPlane.WriteResult.SESSION_MISMATCH,
        complete(id, "session-b", Build.Status.PASSED));

    Long otherBuilder = newBuilder("other-" + UUID.randomUUID(), 1, Builder.Status.ONLINE);
    assertEquals(
        BuilderControlPlane.WriteResult.NOT_FOUND,
        QuarkusTransaction.requiringNew()
            .call(() -> control.started(id, otherBuilder, "session-a")));
    assertEquals(Build.Status.RUNNING, read(id).status);
    assertNull(read(id).executionAckedAt);
  }

  @Test
  void cancellationWinsAndDropsTheFailureReason() {
    Long id = queued(project, Build.Trigger.MANUAL);
    claim("session-a", 1, List.of());
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery("update build set cancelrequested = true where id = ?1")
                .setParameter(1, id)
                .executeUpdate());
    assertEquals(
        BuilderControlPlane.WriteResult.OK,
        QuarkusTransaction.requiringNew()
            .call(() ->
                control.complete(
                    id, builder, "session-a", Build.Status.FAILED, 1, null, false, "boom")));
    Build stored = read(id);
    assertEquals(Build.Status.CANCELLED, stored.status);
    assertNull(stored.failureReason, "cancellation must not keep the agent's failure reason");
  }

  @Test
  void privateProjectsAndPullRequestsAreNotClaimable() {
    Long privateProject = newProject(true);
    Long privateBuild = queued(privateProject, Build.Trigger.MANUAL);
    Long pullRequest = queued(project, Build.Trigger.PULL_REQUEST);
    BuilderControlPlane.ClaimResult result = claim("session-a", 2, List.of());
    assertTrue(result.jobs().isEmpty());
    assertEquals(Build.Status.QUEUED, read(privateBuild).status);
    assertEquals(Build.Status.QUEUED, read(pullRequest).status);

    control.allowPrivateProjects = true;
    BuilderControlPlane.ClaimResult allowed = claim("session-a", 2, List.of());
    assertEquals(privateBuild, allowed.jobs().get(0).buildId());
  }

  @Test
  void claimAndRevokeRaceDoesNotLeaveARevokedBuilderWithRunningWork() throws Exception {
    Long id = queued(project, Build.Trigger.MANUAL);
    CyclicBarrier afterSelect = new CyclicBarrier(2);
    CountDownLatch revokeCommitted = new CountDownLatch(1);
    control.claimUpdateHook =
        () -> {
          try {
            afterSelect.await(10, TimeUnit.SECONDS);
            revokeCommitted.await(10, TimeUnit.SECONDS);
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        };
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<Object> claimed =
          pool.submit(() -> {
            try {
              return QuarkusTransaction.requiringNew()
                  .call(() -> control.claim(builder, "session-a", 2, List.of(), true));
            } catch (RuntimeException e) {
              return e;
            }
          });
      afterSelect.await(10, TimeUnit.SECONDS);
      QuarkusTransaction.requiringNew().run(() -> service.revoke(builder));
      revokeCommitted.countDown();
      claimed.get(30, TimeUnit.SECONDS);
    } finally {
      control.claimUpdateHook = null;
    }
    assertEquals(Builder.Status.REVOKED, readBuilder().status);
    assertEquals(Build.Status.QUEUED, read(id).status, "a claim after revoke must not start work");
  }

  @Test
  void claimAndDrainRaceStopsNewClaims() throws Exception {
    Long id = queued(project, Build.Trigger.MANUAL);
    CyclicBarrier afterSelect = new CyclicBarrier(2);
    CountDownLatch drainCommitted = new CountDownLatch(1);
    control.claimUpdateHook =
        () -> {
          try {
            afterSelect.await(10, TimeUnit.SECONDS);
            drainCommitted.await(10, TimeUnit.SECONDS);
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        };
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<BuilderControlPlane.ClaimResult> claimed =
          pool.submit(() ->
              QuarkusTransaction.requiringNew()
                  .call(() -> control.claim(builder, "session-a", 2, List.of(), true)));
      afterSelect.await(10, TimeUnit.SECONDS);
      QuarkusTransaction.requiringNew().run(() -> service.drain(builder));
      drainCommitted.countDown();
      BuilderControlPlane.ClaimResult result = claimed.get(30, TimeUnit.SECONDS);
      assertTrue(result.jobs().isEmpty(), "drain committed before the claim UPDATE");
    } finally {
      control.claimUpdateHook = null;
    }
    assertEquals(Build.Status.QUEUED, read(id).status);
    assertEquals(Builder.Status.DRAINING, readBuilder().status);
  }

  private void ageHeartbeat(String session, long secondsAgo) {
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update builder set sessionheartbeatat = now() - (?1 * interval '1 second')"
                        + " where id = ?2 and activesession = ?3")
                .setParameter(1, secondsAgo)
                .setParameter(2, builder)
                .setParameter(3, session)
                .executeUpdate());
  }

  private long countRunning() {
    return ((Number)
            Build.getEntityManager()
                .createNativeQuery("select count(*) from build where status = 'RUNNING'")
                .getSingleResult())
        .longValue();
  }

  private Builder readBuilder() {
    return QuarkusTransaction.requiringNew().call(() -> Builder.findById(builder));
  }

  @Test
  void theClaimedJobSnapshotCarriesEveryPolicyField() {
    try {
      QuarkusTransaction.requiringNew()
          .run(() -> {
            Settings settings = Settings.current();
            settings.maxCheckoutMib = 111;
            settings.maxCheckoutFiles = 222;
            settings.maxBuildMemoryMib = 333;
            settings.maxBuildCpus = 2;
            settings.maxBuildPids = 444;
            settings.buildTimeoutMinutes = 5;
            settings.persist();
            NetworkHost.deleteAll();
            NetworkHost host = new NetworkHost();
            host.name = "snapshot";
            host.host = "example.com";
            host.createdBy = "snapshot";
            host.createdAt = Instant.now();
            host.persist();
            if (AllowedImage.findById("alpine:3.23") == null) {
              AllowedImage image = new AllowedImage();
              image.name = "alpine:3.23";
              image.persist();
            }
          });
      Long id = queued(project, Build.Trigger.MANUAL);
      control.networkPorts = "443,8443";
      BuilderControlPlane.Job job = claim("session-a", 1, List.of()).jobs().get(0);
      control.networkPorts = "443";
      assertEquals(id, job.buildId());
      assertEquals(111, job.limits().checkoutMib());
      assertEquals(222, job.limits().checkoutFiles());
      assertEquals(333, job.limits().memoryMib());
      assertEquals(2, job.limits().cpus());
      assertEquals(444, job.limits().pids());
      assertEquals(300, job.timeoutSeconds());
      assertTrue(job.logMaxBytes() > 0);
      assertEquals(0, job.logOffset());
      assertEquals(List.of(443, 8443), job.networkPorts());
      assertEquals(List.of("example.com"), job.allowlist());
      assertTrue(job.allowedImages().contains("alpine:3.23"), job.allowedImages().toString());
    } finally {
      QuarkusTransaction.requiringNew()
          .run(() -> {
            Settings.deleteAll();
            NetworkHost.deleteAll();
            AllowedImage.deleteAll();
          });
    }
  }

  @Test
  void completionPersistsMetadataAndServerRevisionWins() {
    Long manual = queued(project, Build.Trigger.MANUAL);
    QuarkusTransaction.requiringNew()
        .run(() -> Build.update("revision = null where id = ?1", manual));
    claim("session-a", 1, List.of());
    assertEquals(
        BuilderControlPlane.WriteResult.OK,
        QuarkusTransaction.requiringNew()
            .call(() ->
                control.complete(
                    manual,
                    builder,
                    "session-a",
                    Build.Status.PASSED,
                    0,
                    "sha256:x",
                    false,
                    null,
                    "agent-revision",
                    "name: manual",
                    "alpine:3.23",
                    "FROM alpine:3.23\n")));
    Build stored = read(manual);
    assertEquals("agent-revision", stored.revision);
    assertEquals("name: manual", stored.workflow);
    assertEquals("alpine:3.23", stored.image);
    assertEquals("FROM alpine:3.23\n", stored.dockerfile);

    Long poll = queued(project, Build.Trigger.POLL);
    claim("session-a", 1, List.of());
    assertEquals(
        BuilderControlPlane.WriteResult.OK,
        QuarkusTransaction.requiringNew()
            .call(() ->
                control.complete(
                    poll,
                    builder,
                    "session-a",
                    Build.Status.PASSED,
                    0,
                    "sha256:y",
                    false,
                    null,
                    "agent-other-revision",
                    "name: poll",
                    "alpine:3.23",
                    "FROM alpine:3.23\n")));
    stored = read(poll);
    assertTrue(stored.revision.startsWith("abc"), stored.revision);
    assertEquals("name: poll", stored.workflow);
    assertEquals("alpine:3.23", stored.image);
    assertEquals("FROM alpine:3.23\n", stored.dockerfile);
  }

  @Test
  void completionEnqueuesAWebhookOnceOnlyForPassedOrFailed() {
    ProjectWebhook hook = new ProjectWebhook();
    hook.projectId = project;
    hook.url = "https://example.invalid/hook";
    hook.encryptedSecret = new byte[] {1};
    hook.createdAt = Instant.now();
    hook.onFinished = true;
    try {
      QuarkusTransaction.requiringNew().run(hook::persist);
      Long passed = queued(project, Build.Trigger.MANUAL);
      claim("session-a", 1, List.of());
      assertEquals(
          BuilderControlPlane.WriteResult.OK,
          QuarkusTransaction.requiringNew()
              .call(() ->
                  control.complete(
                      passed,
                      builder,
                      "session-a",
                      Build.Status.PASSED,
                      0,
                      "sha256:x",
                      false,
                      null)));
      assertEquals(1L, deliveryCount(passed));
      // A repeated completion is terminal and must not enqueue a second delivery.
      assertEquals(
          BuilderControlPlane.WriteResult.NOT_FOUND,
          QuarkusTransaction.requiringNew()
              .call(() ->
                  control.complete(
                      passed,
                      builder,
                      "session-a",
                      Build.Status.PASSED,
                      0,
                      "sha256:x",
                      false,
                      null)));
      assertEquals(1L, deliveryCount(passed));

      Long failed = queued(project, Build.Trigger.MANUAL);
      claim("session-a", 1, List.of());
      assertEquals(
          BuilderControlPlane.WriteResult.OK,
          QuarkusTransaction.requiringNew()
              .call(() ->
                  control.complete(
                      failed, builder, "session-a", Build.Status.FAILED, 7, null, false, "exit")));
      assertEquals(1L, deliveryCount(failed));

      Long cancelled = queued(project, Build.Trigger.MANUAL);
      claim("session-a", 1, List.of());
      assertEquals(
          BuilderControlPlane.WriteResult.OK,
          QuarkusTransaction.requiringNew()
              .call(() ->
                  control.complete(
                      cancelled,
                      builder,
                      "session-a",
                      Build.Status.CANCELLED,
                      null,
                      null,
                      false,
                      null)));
      assertEquals(0L, deliveryCount(cancelled));
    } finally {
      QuarkusTransaction.requiringNew()
          .run(() -> {
            WebhookDelivery.deleteAll();
            ProjectWebhook.deleteAll();
          });
    }
  }

  private static long deliveryCount(Long buildId) {
    return ((Number)
            Build.getEntityManager()
                .createNativeQuery("select count(*) from webhookdelivery where buildid = ?1")
                .setParameter(1, buildId)
                .getSingleResult())
        .longValue();
  }
}
