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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Phase 2 ownership service: conditional updates, database-time leases, reaper and recovery. */
@QuarkusTest
class BuildOwnershipTest {
  @Inject BuildOwnership ownership;
  @Inject BuildRunner runner;
  @Inject BuildLogs logs;
  @Inject CredentialCipher cipher;

  Long project;
  String url;

  @BeforeEach
  void setup() {
    ownership = io.quarkus.arc.ClientProxy.unwrap(ownership);
    runner = io.quarkus.arc.ClientProxy.unwrap(runner);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          WebhookDelivery.deleteAll();
          ProjectWebhook.deleteAll();
          Build.deleteAll();
          Project.deleteAll();
        });
    String n = UUID.randomUUID().toString();
    url = "https://github.com/example/" + n + ".git";
    project =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = "ownership-" + n;
              p.ownerSubject = "owner";
              p.repositoryUrl = url;
              p.persist();
              return p.id;
            });
    ownership.resetStartup(Instant.now().minus(Duration.ofHours(1)));
  }

  @AfterEach
  void cleanup() {
    SettingsResourceTest.clearQueue();
    QuarkusTransaction.requiringNew()
        .run(() -> {
          WebhookDelivery.deleteAll();
          ProjectWebhook.deleteAll();
          Build.deleteAll();
          Project.deleteAll();
        });
  }

  private void hook(Long projectId) {
    byte[] sealed = cipher.encrypt(WebhookService.newSecret(), projectId);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          ProjectWebhook h = new ProjectWebhook();
          h.projectId = projectId;
          h.url = "https://hooks.example.com/ownership";
          h.encryptedSecret = sealed;
          h.onFinished = true;
          h.onFailed = true;
          h.onFixed = true;
          h.createdAt = Instant.now();
          h.persist();
        });
  }

  private static List<WebhookDelivery> deliveries(Long buildId) {
    return QuarkusTransaction.requiringNew()
        .call(() -> WebhookDelivery.<WebhookDelivery>list("buildId = ?1 order by id", buildId));
  }

  private Long newRemoteQueued() {
    return newQueued(Build.Location.REMOTE);
  }

  private Long newQueued(Build.Location location) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = project;
          b.number = Build.nextNumber(project);
          b.requestedBy = "ownership";
          b.status = Build.Status.QUEUED;
          b.requestedAt = Instant.now();
          b.repositoryUrl = url;
          b.branch = "main";
          b.location = location;
          b.persist();
          return b.id;
        });
  }

  /** A local running build that already looks owned, to prove REMOTE actions still refuse it. */
  private Long newLocalRunningOwned() {
    Long id = newQueued(Build.Location.LOCAL);
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set status = 'RUNNING', ownerid = 11,"
                        + " ownersession = 'session-a', startedat = now(),"
                        + " leaseexpiresat = now() + interval '60 seconds',"
                        + " deadlineat = now() + interval '600 seconds' where id = ?1")
                .setParameter(1, id)
                .executeUpdate());
    return id;
  }

  private Build read(Long id) {
    return QuarkusTransaction.requiringNew().call(() -> Build.findById(id));
  }

  private static void expireLease(Long id, String secondsAgo) {
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set leaseexpiresat = now() - (?1 * interval '1 second')"
                        + " where id = ?2")
                .setParameter(1, Long.parseLong(secondsAgo))
                .setParameter(2, id)
                .executeUpdate());
  }

  private static void expireDeadline(Long id, String secondsAgo) {
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set deadlineat = now() - (?1 * interval '1 second')"
                        + " where id = ?2")
                .setParameter(1, Long.parseLong(secondsAgo))
                .setParameter(2, id)
                .executeUpdate());
  }

  @Test
  void claimSetsOwnerSessionAndDatabaseTimestamps() {
    Long id = newRemoteQueued();
    Build claimed =
        ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    assertNotNull(claimed);
    assertEquals(id, claimed.id);
    assertEquals(Build.Status.RUNNING, claimed.status);
    assertEquals(11L, claimed.ownerId);
    assertEquals("session-a", claimed.ownerSession);

    Build stored = read(id);
    assertEquals(Build.Status.RUNNING, stored.status);
    assertEquals(11L, stored.ownerId);
    assertEquals("session-a", stored.ownerSession);
    assertNull(stored.executionAckedAt);
    assertNotNull(stored.startedAt);
    assertNotNull(stored.leaseExpiresAt);
    assertNotNull(stored.deadlineAt);

    // The timestamps come from the database clock, not the JVM clock.
    double leaseSeconds =
        ((Number)
                Build.getEntityManager()
                    .createNativeQuery(
                        "select extract(epoch from (leaseexpiresat - now())) from build where id = ?1")
                    .setParameter(1, id)
                    .getSingleResult())
            .doubleValue();
    double deadlineSeconds =
        ((Number)
                Build.getEntityManager()
                    .createNativeQuery(
                        "select extract(epoch from (deadlineat - now())) from build where id = ?1")
                    .setParameter(1, id)
                    .getSingleResult())
            .doubleValue();
    assertTrue(leaseSeconds > 58 && leaseSeconds <= 60, "lease seconds: " + leaseSeconds);
    assertTrue(deadlineSeconds > 598 && deadlineSeconds <= 600, "deadline: " + deadlineSeconds);
  }

  @Test
  void ackIsIdempotentAndFencedByOwnerSession() {
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    assertFalse(ownership.ack(id, 12L, "session-a", Duration.ofSeconds(60)));
    assertFalse(ownership.ack(id, 11L, "session-b", Duration.ofSeconds(60)));
    assertNull(read(id).executionAckedAt);

    assertTrue(ownership.ack(id, 11L, "session-a", Duration.ofSeconds(60)));
    Instant acked = read(id).executionAckedAt;
    assertNotNull(acked);
    assertTrue(ownership.ack(id, 11L, "session-a", Duration.ofSeconds(60)));
    assertEquals(acked, read(id).executionAckedAt, "a repeated ack must not move the timestamp");
    assertTrue(read(id).leaseExpiresAt.isAfter(Instant.now()));
  }

  @Test
  void completionIsConditionalAndCancellationWins() {
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    assertFalse(
        ownership.complete(id, 11L, "session-b", Build.Status.PASSED, 0, "digest", false, null));
    assertFalse(
        ownership.complete(id, 12L, "session-a", Build.Status.PASSED, 0, "digest", false, null));
    assertEquals(Build.Status.RUNNING, read(id).status);

    assertTrue(
        ownership.complete(id, 11L, "session-a", Build.Status.PASSED, 0, "digest", true, null));
    Build stored = read(id);
    assertEquals(Build.Status.PASSED, stored.status);
    assertEquals(0, stored.exitCode);
    assertEquals("digest", stored.imageDigest);
    assertTrue(stored.logTruncated);
    assertNotNull(stored.finishedAt);
    assertFalse(
        ownership.complete(id, 11L, "session-a", Build.Status.FAILED, 9, null, false, "late"),
        "a finished build cannot be completed again");

    Long cancelled = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    QuarkusTransaction.requiringNew()
        .run(() -> Build.update("cancelRequested = true where id = ?1", cancelled));
    assertTrue(
        ownership.complete(cancelled, 11L, "session-a", Build.Status.PASSED, 0, null, false, null));
    assertEquals(Build.Status.CANCELLED, read(cancelled).status);
  }

  @Test
  void leaseRenewalUsesDatabaseTime() {
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(5), Duration.ofSeconds(600));
    assertEquals(
        0, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)), "a fresh lease is not expired");
    assertTrue(ownership.renewLease(id, 11L, "session-a", Duration.ofSeconds(120)));
    double remaining =
        ((Number)
                Build.getEntityManager()
                    .createNativeQuery(
                        "select extract(epoch from (leaseexpiresat - now())) from build where id = ?1")
                    .setParameter(1, id)
                    .getSingleResult())
            .doubleValue();
    assertTrue(remaining > 118 && remaining <= 120, "renewed lease: " + remaining);
    assertFalse(ownership.renewLease(id, 12L, "session-a", Duration.ofSeconds(120)));
  }

  @Test
  void reaperRespectsReaperGrace() {
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    expireLease(id, "10");
    assertEquals(
        0,
        ownership.reap(Duration.ZERO, Duration.ofSeconds(30)),
        "lease expired for less than the grace");
    assertEquals(Build.Status.RUNNING, read(id).status);

    expireLease(id, "31");
    assertEquals(1, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    Build stored = read(id);
    assertEquals(Build.Status.FAILED, stored.status);
    assertEquals("Builder lease expired", stored.failureReason);
    assertNotNull(stored.finishedAt);
  }

  @Test
  void reaperCancelsWhenCancellationWasRequested() {
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    QuarkusTransaction.requiringNew()
        .run(() -> Build.update("cancelRequested = true where id = ?1", id));
    expireLease(id, "31");
    assertEquals(1, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(Build.Status.CANCELLED, read(id).status);
    assertNull(read(id).failureReason);
  }

  @Test
  void leaseReapingQueuesExactlyOneFailedWebhookPerBuild() {
    hook(project);
    Long first = newRemoteQueued();
    Long second = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    expireLease(first, "31");
    expireLease(second, "31");

    assertEquals(2, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(Build.Status.FAILED, read(first).status);
    assertEquals(Build.Status.FAILED, read(second).status);
    for (Long id : List.of(first, second)) {
      List<WebhookDelivery> queued = deliveries(id);
      assertEquals(1, queued.size(), "one delivery for build " + id);
      assertEquals(WebhookDelivery.Event.FAILED, queued.get(0).event);
      assertEquals(WebhookDelivery.Status.PENDING, queued.get(0).status);
    }

    // A second tick finds nothing to transition and must not duplicate the notifications.
    assertEquals(0, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(1, deliveries(first).size());
    assertEquals(1, deliveries(second).size());
  }

  @Test
  void deadlineReapingQueuesExactlyOneFailedWebhook() {
    hook(project);
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(600), Duration.ofSeconds(60));
    expireDeadline(id, "31");

    assertEquals(1, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(Build.Status.FAILED, read(id).status);
    List<WebhookDelivery> queued = deliveries(id);
    assertEquals(1, queued.size());
    assertEquals(WebhookDelivery.Event.FAILED, queued.get(0).event);

    assertEquals(0, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(1, deliveries(id).size(), "a repeated tick must not enqueue again");
  }

  @Test
  void aReapedCancellationStillSendsNoWebhook() {
    // WebhookService only emits PASSED/FAILED; the reaper must not invent a CANCELLED event.
    hook(project);
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    QuarkusTransaction.requiringNew()
        .run(() -> Build.update("cancelRequested = true where id = ?1", id));
    expireLease(id, "31");

    assertEquals(1, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(Build.Status.CANCELLED, read(id).status);
    assertTrue(deliveries(id).isEmpty());
  }

  @Test
  void startupGraceDelaysReaping() {
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    expireLease(id, "600");
    ownership.resetStartup(Instant.now());
    assertEquals(
        0,
        ownership.reap(Duration.ofSeconds(45), Duration.ZERO),
        "no remote build is reaped during startup grace");
    assertEquals(Build.Status.RUNNING, read(id).status);

    ownership.resetStartup(Instant.now().minus(Duration.ofSeconds(46)));
    assertEquals(1, ownership.reap(Duration.ofSeconds(45), Duration.ZERO));
    assertEquals(Build.Status.FAILED, read(id).status);
  }

  @Test
  void reaperLeavesLiveAndFinishedBuildsAlone() {
    Long running = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));

    Long finished = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    assertTrue(
        ownership.complete(finished, 11L, "session-a", Build.Status.PASSED, 0, null, false, null));

    Long queued = newRemoteQueued();
    assertEquals(0, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(Build.Status.RUNNING, read(running).status);
    assertEquals(Build.Status.QUEUED, read(queued).status);
    assertEquals(Build.Status.PASSED, read(finished).status);
  }

  @Test
  void deadlineReapsWithReason() {
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(600), Duration.ofSeconds(60));
    expireDeadline(id, "31");
    assertEquals(1, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(Build.Status.FAILED, read(id).status);
    assertEquals("Build exceeded its deadline", read(id).failureReason);
  }

  @Test
  void deadlineCancelsWhenCancellationWasRequested() {
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(600), Duration.ofSeconds(60));
    QuarkusTransaction.requiringNew()
        .run(() -> Build.update("cancelRequested = true where id = ?1", id));
    expireDeadline(id, "31");
    assertEquals(1, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(Build.Status.CANCELLED, read(id).status);
    assertNull(read(id).failureReason);
  }

  @Test
  void recoverFailsLocalRunningOnly() {
    Long local = newRemoteQueued();
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build b = Build.findById(local);
          b.location = Build.Location.LOCAL;
          b.status = Build.Status.RUNNING;
          b.startedAt = Instant.now();
        });
    Long remote = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));

    BuildRunner restarted = new BuildRunner();
    restarted.logs = logs;
    restarted.concurrency = 1;
    restarted.queueLimit = 100;
    try {
      restarted.recover(null);
      assertEquals(Build.Status.FAILED, read(local).status);
      assertEquals(Build.Status.RUNNING, read(remote).status);
      assertNull(read(remote).failureReason);
    } finally {
      restarted.stop();
    }
  }

  @Test
  void claimSkipsAnOlderLocalBuild() {
    Long local = newQueued(Build.Location.LOCAL);
    Long remote = newRemoteQueued();
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set requestedat = now() - interval '1 minute' where id = ?1")
                .setParameter(1, local)
                .executeUpdate());
    Build claimed =
        ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    assertNotNull(claimed);
    assertEquals(remote, claimed.id, "the older local build must not shadow the remote queue");
    assertEquals(Build.Status.QUEUED, read(local).status);
  }

  @Test
  void remoteActionsRejectLocalBuilds() {
    Long id = newLocalRunningOwned();
    assertFalse(ownership.ack(id, 11L, "session-a", Duration.ofSeconds(60)));
    assertNull(read(id).executionAckedAt);
    assertFalse(ownership.renewLease(id, 11L, "session-a", Duration.ofSeconds(60)));
    assertFalse(
        ownership.complete(id, 11L, "session-a", Build.Status.PASSED, 0, null, false, null));
    assertEquals(Build.Status.RUNNING, read(id).status);

    expireLease(id, "31");
    assertEquals(
        0,
        ownership.reap(Duration.ZERO, Duration.ofSeconds(30)),
        "the reaper must not touch a local build");
    assertEquals(Build.Status.RUNNING, read(id).status);

    expireDeadline(id, "31");
    assertEquals(
        0,
        ownership.reap(Duration.ZERO, Duration.ofSeconds(30)),
        "the deadline reaper must not touch a local build");
    assertEquals(Build.Status.RUNNING, read(id).status);
  }

  @Test
  void aStaleAgentWriteAfterTheReaperCannotResurrectTheBuild() {
    // Kill -STOP beyond the lease, the reaper fails the build, then kill -CONT: the old session's
    // ack and completion must both be rejected.
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    expireLease(id, "31");
    assertEquals(1, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(Build.Status.FAILED, read(id).status);

    assertFalse(ownership.ack(id, 11L, "session-a", Duration.ofSeconds(60)));
    assertFalse(
        ownership.complete(id, 11L, "session-a", Build.Status.PASSED, 0, "late", false, null));
    assertFalse(ownership.renewLease(id, 11L, "session-a", Duration.ofSeconds(60)));
    Build stored = read(id);
    assertEquals(Build.Status.FAILED, stored.status);
    assertEquals("Builder lease expired", stored.failureReason);
    assertNull(stored.exitCode);
    assertNull(stored.imageDigest);
  }

  @Test
  void duplicateCompletionIsANoOp() {
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    assertTrue(
        ownership.complete(id, 11L, "session-a", Build.Status.PASSED, 0, "digest", false, null));
    assertFalse(
        ownership.complete(id, 11L, "session-a", Build.Status.FAILED, 9, null, false, "second"),
        "a duplicate completion must change nothing");
    Build stored = read(id);
    assertEquals(Build.Status.PASSED, stored.status);
    assertEquals(0, stored.exitCode);
    assertEquals("digest", stored.imageDigest);
    assertNull(stored.failureReason);
  }

  @Test
  void completionRejectsNonTerminalStatus() {
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));

    assertThrows(
        IllegalArgumentException.class,
        () -> ownership.complete(id, 11L, "session-a", Build.Status.QUEUED, 0, null, false, null),
        "a builder must not put its build back in the queue");
    assertThrows(
        IllegalArgumentException.class,
        () -> ownership.complete(id, 11L, "session-a", Build.Status.RUNNING, 0, null, false, null),
        "a builder must not complete a build back to RUNNING");
    assertEquals(Build.Status.RUNNING, read(id).status);
    assertNull(read(id).finishedAt);
  }

  @Test
  void ackAndRenewRejectFinishedBuilds() {
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    assertTrue(ownership.complete(id, 11L, "session-a", Build.Status.PASSED, 0, null, false, null));

    assertFalse(ownership.ack(id, 11L, "session-a", Duration.ofSeconds(60)));
    assertNull(read(id).executionAckedAt, "a finished build cannot be acknowledged");
    assertFalse(ownership.renewLease(id, 11L, "session-a", Duration.ofSeconds(60)));
  }

  /** Two real connections enter their transactions, meet at the barrier, then race one update. */
  @Test
  void concurrentClaimsHaveOneWinner() throws Exception {
    Long id = newRemoteQueued();
    List<Build> results =
        race(
            () ->
                ownership.claimRemoteInTransaction(
                    11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600)),
            () ->
                ownership.claimRemoteInTransaction(
                    12L, "session-b", Duration.ofSeconds(60), Duration.ofSeconds(600)));
    long claimed = results.stream().filter(java.util.Objects::nonNull).count();
    assertEquals(1, claimed, "exactly one claim may win");
    Build stored = read(id);
    assertEquals(Build.Status.RUNNING, stored.status);
    Build winner = results.stream().filter(java.util.Objects::nonNull).findFirst().orElseThrow();
    assertEquals(winner.ownerId, stored.ownerId);
    assertEquals(winner.ownerSession, stored.ownerSession);
  }

  @Test
  void completionAndReaperRaceToOneTerminalOutcome() throws Exception {
    Long id = newRemoteQueued();
    ownership.claimRemote(11L, "session-a", Duration.ofSeconds(60), Duration.ofSeconds(600));
    expireLease(id, "60");

    List<Object> results =
        race(
            () ->
                ownership.completeInTransaction(
                    id, 11L, "session-a", Build.Status.PASSED, 0, "digest", false, null),
            () -> ownership.reapExpiredInTransaction(Duration.ZERO));
    boolean completed = (Boolean) results.get(0);
    int reaped = (Integer) results.get(1);
    assertEquals(
        1, (completed ? 1 : 0) + reaped, "exactly one of completion and lease reaping may win");

    Build stored = read(id);
    if (completed) {
      assertEquals(Build.Status.PASSED, stored.status);
      assertNull(stored.failureReason);
    } else {
      assertEquals(Build.Status.FAILED, stored.status);
      assertEquals("Builder lease expired", stored.failureReason);
    }
  }

  /**
   * Runs two actions in two database connections. Each action opens its own transaction, touches
   * the connection, waits at the barrier, and only then calls into the ownership service.
   */
  private static <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<T> a =
          pool.submit(() ->
              QuarkusTransaction.requiringNew()
                  .call(() -> {
                    Build.getEntityManager().createNativeQuery("select 1").getSingleResult();
                    barrier.await(10, TimeUnit.SECONDS);
                    return first.call();
                  }));
      Future<T> b =
          pool.submit(() ->
              QuarkusTransaction.requiringNew()
                  .call(() -> {
                    Build.getEntityManager().createNativeQuery("select 1").getSingleResult();
                    barrier.await(10, TimeUnit.SECONDS);
                    return second.call();
                  }));
      return java.util.Arrays.asList(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));
    }
  }
}
