/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The 3e wiring: reaper schedule, startup grace, presence and shutdown semantics. */
@QuarkusTest
class BuilderLifecycleTest {
  @Inject BuilderLifecycle lifecycle;
  @Inject BuildOwnership ownership;
  @Inject BuildRunner runner;
  @Inject RemoteEligibility remoteEligibility;
  @Inject SourceArchiveService archives;
  @Inject CredentialCipher cipher;

  Long project;
  String url;
  Long builder;
  private boolean configuredEnabled;
  private boolean configuredAllowPrivate;

  @BeforeEach
  void setup() {
    lifecycle = io.quarkus.arc.ClientProxy.unwrap(lifecycle);
    ownership = io.quarkus.arc.ClientProxy.unwrap(ownership);
    runner = io.quarkus.arc.ClientProxy.unwrap(runner);
    remoteEligibility = io.quarkus.arc.ClientProxy.unwrap(remoteEligibility);
    archives = io.quarkus.arc.ClientProxy.unwrap(archives);
    configuredEnabled = remoteEligibility.enabled();
    configuredAllowPrivate = remoteEligibility.allowPrivateProjects();
    QuarkusTransaction.requiringNew()
        .run(() -> {
          WebhookDelivery.deleteAll();
          ProjectWebhook.deleteAll();
          Build.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
    String n = UUID.randomUUID().toString();
    url = "https://github.com/example/" + n + ".git";
    project =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = "lifecycle-" + n;
              p.ownerSubject = "owner";
              p.repositoryUrl = url;
              p.persist();
              return p.id;
            });
    builder =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Builder b = new Builder();
              b.name = "lifecycle-" + n;
              b.status = Builder.Status.ONLINE;
              b.createdAt = Instant.now();
              b.sessionHeartbeatAt = Instant.now();
              b.persist();
              return b.id;
            });
    ownership.resetStartup(Instant.now().minus(Duration.ofHours(1)));
    lifecycle.setEnabled(true);
  }

  @AfterEach
  void cleanup() {
    lifecycle.setEnabled(false);
    remoteEligibility.setEnabled(configuredEnabled);
    remoteEligibility.setAllowPrivateProjects(configuredAllowPrivate);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          WebhookDelivery.deleteAll();
          ProjectWebhook.deleteAll();
          Build.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
  }

  private Long remoteRunning() {
    Long id =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Build b = new Build();
              b.projectId = project;
              b.number = Build.nextNumber(project);
              b.requestedBy = "lifecycle";
              b.status = Build.Status.QUEUED;
              b.requestedAt = Instant.now();
              b.repositoryUrl = url;
              b.branch = "main";
              b.location = Build.Location.REMOTE;
              b.persist();
              return b.id;
            });
    QuarkusTransaction.requiringNew()
        .run(() ->
            ownership.claimRemote(
                builder, "session-a", Duration.ofSeconds(30), Duration.ofSeconds(600)));
    return id;
  }

  private Build read(Long id) {
    return QuarkusTransaction.requiringNew().call(() -> Build.findById(id));
  }

  private Long queued(Build.Location location, boolean privateProject) {
    if (privateProject) {
      QuarkusTransaction.requiringNew()
          .run(() -> {
            Project p = Project.findById(project);
            p.privateRepository = true;
          });
    }
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = project;
          b.number = Build.nextNumber(project);
          b.requestedBy = "lifecycle";
          b.status = Build.Status.QUEUED;
          b.requestedAt = Instant.now();
          b.repositoryUrl = url;
          b.branch = "main";
          b.location = location;
          b.persist();
          return b.id;
        });
  }

  private void hook() {
    byte[] sealed = cipher.encrypt(WebhookService.newSecret(), project);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          ProjectWebhook h = new ProjectWebhook();
          h.projectId = project;
          h.url = "https://hooks.example.com/lifecycle";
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

  private static void expireLease(Long id) {
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set leaseexpiresat = now() - interval '600 seconds'"
                        + " where id = ?1")
                .setParameter(1, id)
                .executeUpdate());
  }

  @Test
  void reaperStillFailsExpiredRemoteBuildsWhenBuildersAreDisabled() {
    lifecycle.setEnabled(false);
    Long id = remoteRunning();
    lifecycle.reap();
    assertEquals(
        Build.Status.RUNNING, read(id).status, "a live lease must not be failed while disabled");

    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set leaseexpiresat = now() - interval '600 seconds' where id = ?1")
                .setParameter(1, id)
                .executeUpdate());
    lifecycle.reap();
    Build stored = read(id);
    assertEquals(Build.Status.FAILED, stored.status);
    assertEquals("Builder lease expired", stored.failureReason);

    lifecycle.setEnabled(true);
    QuarkusTransaction.requiringNew().run(() -> Build.deleteAll());
    lifecycle.reap();
    assertEquals(0, Build.count(), "an idle server has nothing to reap");
  }

  @Test
  void reaperRunsWhenEnabledAndFailsTheExpiredLease() {
    Long id = remoteRunning();
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set leaseexpiresat = now() - interval '600 seconds' where id = ?1")
                .setParameter(1, id)
                .executeUpdate());
    lifecycle.reap();
    Build stored = read(id);
    assertEquals(Build.Status.FAILED, stored.status);
    assertEquals("Builder lease expired", stored.failureReason);
  }

  @Test
  void startupExtendsRemoteLeasesOnceAndLeavesServerOwnedBuildsAlone() {
    Long id = remoteRunning();
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set leaseexpiresat = now() + interval '1 second' where id = ?1")
                .setParameter(1, id)
                .executeUpdate());
    lifecycle.startup(null);
    double seconds =
        ((Number)
                Build.getEntityManager()
                    .createNativeQuery(
                        "select extract(epoch from (leaseexpiresat - now())) from build where id = ?1")
                    .setParameter(1, id)
                    .getSingleResult())
            .doubleValue();
    assertTrue(seconds > 40, "the startup grace extends the lease: " + seconds);

    Long local =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Build b = new Build();
              b.projectId = project;
              b.number = Build.nextNumber(project);
              b.requestedBy = "lifecycle";
              b.status = Build.Status.RUNNING;
              b.requestedAt = Instant.now();
              b.startedAt = Instant.now();
              b.repositoryUrl = url;
              b.branch = "main";
              b.location = Build.Location.LOCAL;
              b.persist();
              return b.id;
            });
    BuildRunner restarted = new BuildRunner();
    restarted.logs = runner.logs;
    restarted.concurrency = 1;
    restarted.queueLimit = 100;
    try {
      restarted.recover(null);
      assertEquals(Build.Status.FAILED, read(local).status);
      assertEquals(
          Build.Status.RUNNING, read(id).status, "recover must leave a remote build alone");
    } finally {
      restarted.stop();
    }
  }

  @Test
  void presenceMarksABuilderOfflineWithoutFailingItsBuilds() {
    remoteRunning();
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update builder set sessionheartbeatat = now() - interval '60 seconds'"
                        + " where id = ?1")
                .setParameter(1, builder)
                .executeUpdate());
    lifecycle.presence();
    Builder stored = QuarkusTransaction.requiringNew().call(() -> Builder.findById(builder));
    assertEquals(Builder.Status.OFFLINE, stored.status);
    assertEquals(
        1,
        Build.count("location = ?1 and status = ?2", Build.Location.REMOTE, Build.Status.RUNNING),
        "presence must not fail a build by itself");

    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update builder set status = 'ONLINE', sessionheartbeatat = now()"
                        + " where id = ?1")
                .setParameter(1, builder)
                .executeUpdate());
    lifecycle.presence();
    assertEquals(
        Builder.Status.ONLINE,
        QuarkusTransaction.requiringNew().call(() -> (Builder) Builder.findById(builder)).status);
  }

  @Test
  void gracefulShutdownDoesNotCancelRemoteBuilds() {
    Long id = remoteRunning();
    BuildRunner restarted = new BuildRunner();
    restarted.logs = runner.logs;
    restarted.concurrency = 1;
    restarted.queueLimit = 100;
    restarted.stop();
    Build stored = read(id);
    assertEquals(Build.Status.RUNNING, stored.status);
    assertEquals(null, stored.failureReason);
    assertNotNull(stored.leaseExpiresAt);
  }

  @Test
  void detectionTimeMatchesTheDocumentedLeasePlusReaperGrace() {
    assertEquals(
        Duration.ofSeconds(60),
        BuilderLifecycle.detectionTime(Duration.ofSeconds(30), Duration.ofSeconds(30)));

    // Short timings: a lost lease is detected after lease + grace, not before.
    Long id = remoteRunning();
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set leaseexpiresat = now() - interval '1 second' where id = ?1")
                .setParameter(1, id)
                .executeUpdate());
    assertEquals(0, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(Build.Status.RUNNING, read(id).status);
    assertEquals(1, ownership.reap(Duration.ZERO, Duration.ofSeconds(0)));
    assertEquals(Build.Status.FAILED, read(id).status);
  }

  @Test
  void queuedRemoteBuildsAreFailedWhenBuildersAreDisabled() {
    lifecycle.setEnabled(false);
    hook();
    Long id = queued(Build.Location.REMOTE, false);

    lifecycle.reap();

    Build stored = read(id);
    assertEquals(Build.Status.FAILED, stored.status);
    assertEquals(RemoteEligibility.DISABLED, stored.failureReason);
    List<WebhookDelivery> queued = deliveries(id);
    assertEquals(1, queued.size());
    assertEquals(WebhookDelivery.Event.FAILED, queued.get(0).event);

    // The sweep is state-based, so another tick finds nothing and does not duplicate the webhook.
    lifecycle.reap();
    assertEquals(1, deliveries(id).size());
  }

  @Test
  void aQueuedPrivateRemoteBuildIsFailedWhenPrivateRemoteBuildsAreOff() {
    lifecycle.setEnabled(true);
    remoteEligibility.setAllowPrivateProjects(false);
    hook();
    Long id = queued(Build.Location.REMOTE, true);

    lifecycle.reap();

    Build stored = read(id);
    assertEquals(Build.Status.FAILED, stored.status);
    assertEquals(RemoteEligibility.PRIVATE, stored.failureReason);
    assertEquals(1, deliveries(id).size());
  }

  @Test
  void eligibleAndLocalQueuedBuildsAreLeftAlone() {
    lifecycle.setEnabled(true);
    remoteEligibility.setAllowPrivateProjects(false);
    Long publicRemote = queued(Build.Location.REMOTE, false);
    Long local = queued(Build.Location.LOCAL, false);

    lifecycle.reap();

    assertEquals(Build.Status.QUEUED, read(publicRemote).status);
    assertEquals(Build.Status.QUEUED, read(local).status);
  }

  @Test
  void reapingAnExpiredRemoteBuildDeletesItsSourceArchive() throws Exception {
    Long id = remoteRunning();
    Path archiveDir = Files.createDirectories(archives.root().resolve("archive-" + id + "-test"));
    Files.writeString(archiveDir.resolve("source.tar"), "pending");
    expireLease(id);

    lifecycle.reap();

    assertEquals(Build.Status.FAILED, read(id).status);
    assertTrue(Files.notExists(archiveDir), "the reaped build's archive must be deleted");
  }
}
