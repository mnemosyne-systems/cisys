/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.mailer.Mail;
import io.quarkus.mailer.MockMailbox;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class NotificationDeliveryTest {
  @Inject BuildRunner runner;
  @Inject BuildLogs logs;
  @Inject NotificationService notifications;
  @Inject NotificationDispatcher dispatcher;
  @Inject MockMailbox mailbox;
  @Inject CredentialCipher cipher;

  /** Controllable SPI bean for exercising channel isolation, retries and permanent failures. */
  @ApplicationScoped
  static class TestChannel implements NotificationChannel {
    static final String ID = "test-channel";
    static volatile boolean configured;
    static volatile DeliveryException failure;
    static volatile RuntimeException idFailure;
    static final List<Message> SENT = new CopyOnWriteArrayList<>();

    static void reset() {
      configured = false;
      failure = null;
      idFailure = null;
      SENT.clear();
    }

    @Override
    public String id() {
      RuntimeException ex = idFailure;
      if (ex != null) {
        throw ex;
      }
      return ID;
    }

    @Override
    public boolean isConfigured() {
      return configured;
    }

    @Override
    public void send(Message message) throws DeliveryException {
      DeliveryException ex = failure;
      if (ex != null) {
        throw ex;
      }
      SENT.add(message);
    }
  }

  @BeforeEach
  void reset() {
    mailbox.clear();
    TestUserDirectory.reset();
    TestChannel.reset();
    QuarkusTransaction.requiringNew()
        .run(() -> {
          NotificationDelivery.deleteAll();
          NotificationPreference.deleteAll();
        });
  }

  @AfterEach
  void cleanup() {
    mailbox.clear();
    TestUserDirectory.reset();
    TestChannel.reset();
    QuarkusTransaction.requiringNew()
        .run(() -> {
          NotificationDelivery.deleteAll();
          NotificationPreference.deleteAll();
        });
  }

  private static Long project(boolean priv, String member, ProjectMember.TeamRole role) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Project p = new Project();
          String n = UUID.randomUUID().toString();
          p.name = "notif-" + n;
          p.repositoryUrl = "https://github.com/octocat/notif-" + n + ".git";
          p.ownerSubject = member != null ? member : "owner-id";
          p.privateRepository = priv;
          p.persist();
          if (member != null) {
            ProjectMember m = new ProjectMember();
            m.projectId = p.id;
            m.subject = member;
            m.role = role;
            m.createdAt = Instant.now();
            m.persist();
          }
          return p.id;
        });
  }

  private static String projectName(Long projectId) {
    return QuarkusTransaction.requiringNew().call(() -> Project.<Project>findById(projectId).name);
  }

  private static void optIn(String subject, String channel, boolean myBuilds) {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          NotificationPreference pref = NotificationPreference.findFor(subject, channel);
          if (pref == null) {
            pref = new NotificationPreference();
            pref.subject = subject;
            pref.channel = channel;
          }
          pref.myBuilds = myBuilds;
          pref.updatedAt = Instant.now();
          pref.persist();
        });
  }

  private static Long runningBuild(
      Long projectId, String branch, String requestedBy, Build.Trigger trigger) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = projectId;
          b.number = Build.nextNumber(projectId);
          b.requestedBy = requestedBy;
          b.trigger = trigger;
          b.status = Build.Status.RUNNING;
          b.branch = branch;
          b.repositoryUrl = Project.<Project>findById(projectId).repositoryUrl;
          b.requestedAt = Instant.now();
          b.startedAt = Instant.now();
          b.persist();
          return b.id;
        });
  }

  private Long finishBuild(
      Long projectId,
      String branch,
      String requestedBy,
      Build.Trigger trigger,
      Build.Status status) {
    Long id = runningBuild(projectId, branch, requestedBy, trigger);
    runner.complete(
        new BuildRunner.Completion(
            id,
            status,
            "1234567890abcdef",
            status == Build.Status.PASSED ? 0 : 1,
            null,
            false,
            Instant.now()));
    return id;
  }

  private static List<NotificationDelivery> deliveries(Long buildId) {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            NotificationDelivery.<NotificationDelivery>list("buildId = ?1 order by id", buildId));
  }

  private static NotificationDelivery only(Long buildId) {
    List<NotificationDelivery> list = deliveries(buildId);
    assertEquals(1, list.size(), "expected one delivery for build " + buildId);
    return list.get(0);
  }

  private static NotificationDelivery reload(Long id) {
    return QuarkusTransaction.requiringNew().call(() -> NotificationDelivery.findById(id));
  }

  @Test
  void manualPassedBuildEmailsOptedInRequester() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    NotificationDelivery pending = only(buildId);
    assertEquals(NotificationDelivery.Status.PENDING, pending.status);
    assertEquals(NotificationDelivery.Event.BUILD_PASSED, pending.event);

    assertEquals(1, dispatcher.dispatch(Instant.now()));

    NotificationDelivery after = reload(pending.id);
    assertEquals(NotificationDelivery.Status.DELIVERED, after.status);
    assertEquals(1, after.attempts);
    assertNull(after.nextAttemptAt);
    assertNull(after.error);

    List<Mail> sent = mailbox.getMailsSentTo("alice@example.com");
    assertEquals(1, sent.size());
    assertTrue(sent.get(0).getSubject().contains(projectName(p) + " #1 passed"));
    assertTrue(sent.get(0).getText().contains("Status: PASSED"));
    assertTrue(sent.get(0).getText().contains("Revision: 1234567"));
    assertTrue(
        sent.get(0)
            .getText()
            .contains("http://localhost:5173/" + projectName(p) + "/main/build/" + buildId));
  }

  @Test
  void manualFailedBuildEmailsOptedInRequester() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.FAILED);
    NotificationDelivery pending = only(buildId);
    assertEquals(NotificationDelivery.Event.BUILD_FAILED, pending.event);

    dispatcher.dispatch(Instant.now());

    assertEquals(NotificationDelivery.Status.DELIVERED, reload(pending.id).status);
    List<Mail> sent = mailbox.getMailsSentTo("alice@example.com");
    assertEquals(1, sent.size());
    assertTrue(sent.get(0).getSubject().contains("#1 failed"));
    assertTrue(sent.get(0).getText().contains("Exit code: 1"));
  }

  @Test
  void enqueueChecksPreferencePerChannel() {
    TestChannel.configured = true;
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", TestChannel.ID, true);
    optIn("alice-id", EmailNotificationChannel.ID, false);

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    NotificationDelivery d = only(buildId);
    assertEquals(TestChannel.ID, d.channel);

    dispatcher.dispatch(Instant.now());
    assertEquals(1, TestChannel.SENT.size());
    assertEquals(0, mailbox.getTotalMessagesSent());
  }

  @Test
  void optedOutUserGetsNoDeliveryRow() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    assertTrue(deliveries(buildId).isEmpty());
  }

  @Test
  void automaticBuildsDoNotSendMyBuildsEmails() {
    TestUserDirectory.add("poll", "poll", "poll@example.com", "member", true);
    optIn("poll", EmailNotificationChannel.ID, true);
    Long p = project(false, "poll", ProjectMember.TeamRole.MEMBER);

    Long pollBuild = finishBuild(p, "main", "poll", Build.Trigger.POLL, Build.Status.FAILED);
    Long prBuild = finishBuild(p, "main", "poll", Build.Trigger.PULL_REQUEST, Build.Status.FAILED);

    assertTrue(deliveries(pollBuild).isEmpty());
    assertTrue(deliveries(prBuild).isEmpty());
  }

  @Test
  void pollBuildEmailsOptedInProjectMembers() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    optInOtherBuilds("bob-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "poll", Build.Trigger.POLL, Build.Status.PASSED);
    NotificationDelivery pending = only(buildId);
    assertEquals("bob-id", pending.recipientSubject);
    assertEquals(NotificationDelivery.Event.BUILD_PASSED, pending.event);

    dispatcher.dispatch(Instant.now());

    assertEquals(NotificationDelivery.Status.DELIVERED, reload(pending.id).status);
    List<Mail> sent = mailbox.getMailsSentTo("bob@example.com");
    assertEquals(1, sent.size());
    assertTrue(sent.get(0).getSubject().contains(projectName(p) + " #1 passed"));
    assertTrue(
        sent.get(0)
            .getText()
            .contains("http://localhost:5173/" + projectName(p) + "/main/build/" + buildId));
  }

  @Test
  void pullRequestBuildEmailsOptedInProjectMembers() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    optInOtherBuilds("bob-id", EmailNotificationChannel.ID, true);

    Long buildId =
        finishBuild(p, "feature/pr", "poll", Build.Trigger.PULL_REQUEST, Build.Status.FAILED);
    NotificationDelivery pending = only(buildId);
    assertEquals("bob-id", pending.recipientSubject);
    assertEquals(NotificationDelivery.Event.BUILD_FAILED, pending.event);

    dispatcher.dispatch(Instant.now());

    List<Mail> sent = mailbox.getMailsSentTo("bob@example.com");
    assertEquals(1, sent.size());
    assertTrue(sent.get(0).getSubject().contains("#1 failed"));
    assertTrue(sent.get(0).getText().contains("Branch: feature/pr"));
  }

  @Test
  void teammateManualBuildEmailsOtherMembersButNotTheRequester() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    optInOtherBuilds("alice-id", EmailNotificationChannel.ID, true);
    optInOtherBuilds("bob-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);

    NotificationDelivery pending = only(buildId);
    assertEquals("bob-id", pending.recipientSubject);

    dispatcher.dispatch(Instant.now());
    assertEquals(0, mailbox.getMailsSentTo("alice@example.com").size());
    assertEquals(1, mailbox.getMailsSentTo("bob@example.com").size());
  }

  @Test
  void teamMemberReceivesOtherBuildNotificationWithoutADirectMembership() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    team(p, "bob-id");
    optInOtherBuilds("bob-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    NotificationDelivery pending = only(buildId);
    assertEquals("bob-id", pending.recipientSubject);

    dispatcher.dispatch(Instant.now());
    assertEquals(1, mailbox.getMailsSentTo("bob@example.com").size());
  }

  @Test
  void nonMemberNeverReceivesOtherBuildNotifications() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("carol-id", "carol", "carol@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optInOtherBuilds("carol-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);

    assertTrue(deliveries(buildId).isEmpty());
  }

  @Test
  void otherBuildsToggleOffWritesNoRows() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    optInOtherBuilds("bob-id", EmailNotificationChannel.ID, false);

    Long buildId = finishBuild(p, "main", "poll", Build.Trigger.POLL, Build.Status.PASSED);

    assertTrue(deliveries(buildId).isEmpty());
  }

  @Test
  void cancelledBuildWritesNoOtherBuildRows() {
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    optInOtherBuilds("bob-id", EmailNotificationChannel.ID, true);

    Build queued =
        runner.submit(
            p,
            "alice-id",
            "https://github.com/octocat/notif.git",
            new BuildResource.RunRequest("main", null));
    assertTrue(runner.cancel(queued.id));

    assertTrue(deliveries(queued.id).isEmpty());
  }

  @Test
  void reconcilePullRequestBuildsWritesNoOtherBuildRows() {
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    optInOtherBuilds("bob-id", EmailNotificationChannel.ID, true);
    String repositoryUrl =
        QuarkusTransaction.requiringNew().call(() -> Project.<Project>findById(p).repositoryUrl);

    BuildRunner.Submission submitted =
        runner.submitPullRequest(p, repositoryUrl, "main", "abc123", 1, "GITHUB");
    assertTrue(submitted.created());
    assertEquals(1, runner.reconcilePullRequestBuilds(p, java.util.Set.of()));

    assertTrue(deliveries(submitted.build().id).isEmpty());
    Build after =
        QuarkusTransaction.requiringNew().call(() -> Build.findById(submitted.build().id));
    assertEquals(Build.Status.CANCELLED, after.status);
  }

  @Test
  void dispatcherRechecksOtherBuildsPreferenceBeforeSending() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    optInOtherBuilds("bob-id", EmailNotificationChannel.ID, true);

    NotificationDelivery pending =
        only(finishBuild(p, "main", "poll", Build.Trigger.POLL, Build.Status.PASSED));
    optInOtherBuilds("bob-id", EmailNotificationChannel.ID, false);

    dispatcher.dispatch(Instant.now());

    assertEquals(NotificationDelivery.Status.SKIPPED, reload(pending.id).status);
    assertEquals(0, mailbox.getMailsSentTo("bob@example.com").size());
  }

  @Test
  void dispatcherRechecksOtherBuildsProjectAccessBeforeSending() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(true, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    optInOtherBuilds("bob-id", EmailNotificationChannel.ID, true);

    NotificationDelivery pending =
        only(finishBuild(p, "main", "poll", Build.Trigger.POLL, Build.Status.PASSED));
    QuarkusTransaction.requiringNew()
        .run(() -> ProjectMember.delete("projectId = ?1 and subject = ?2", p, "bob-id"));

    dispatcher.dispatch(Instant.now());

    assertEquals(NotificationDelivery.Status.SKIPPED, reload(pending.id).status);
    assertEquals(0, mailbox.getMailsSentTo("bob@example.com").size());
  }

  @Test
  void privateProjectOtherBuildEmailOmitsRevisionAndExitCode() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(true, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    optInOtherBuilds("bob-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "poll", Build.Trigger.POLL, Build.Status.PASSED);
    dispatcher.dispatch(Instant.now());

    List<Mail> sent = mailbox.getMailsSentTo("bob@example.com");
    assertEquals(1, sent.size());
    String body = sent.get(0).getText();
    assertTrue(body.contains("Project: " + projectName(p)));
    assertTrue(body.contains("Status: PASSED"));
    assertTrue(body.contains("View build:"));
    assertFalse(body.contains("Revision:"));
    assertFalse(body.contains("Exit code:"));
  }

  @Test
  void manualBuildWithNullRequesterDoesNotFailCompletion() {
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    Long buildId = finishBuild(p, "main", null, Build.Trigger.MANUAL, Build.Status.PASSED);
    Build stored = QuarkusTransaction.requiringNew().call(() -> Build.findById(buildId));
    assertEquals(Build.Status.PASSED, stored.status);
    assertTrue(deliveries(buildId).isEmpty());
  }

  @Test
  void cancelledBuildAndConcurrentCancelWinNeverNotify() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "lead", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.LEAD);
    optIn("alice-id", EmailNotificationChannel.ID, true);

    Build queued =
        runner.submit(
            p,
            "alice-id",
            "https://github.com/octocat/notif.git",
            new BuildResource.RunRequest("main", null));
    assertTrue(runner.cancel(queued.id));
    assertTrue(deliveries(queued.id).isEmpty());

    Long runningId = runningBuild(p, "main", "alice-id", Build.Trigger.MANUAL);
    assertTrue(runner.cancel(runningId));
    runner.complete(
        new BuildRunner.Completion(
            runningId, Build.Status.PASSED, "rev", 0, null, false, Instant.now()));
    Build after = QuarkusTransaction.requiringNew().call(() -> Build.findById(runningId));
    assertEquals(Build.Status.CANCELLED, after.status);
    assertTrue(deliveries(runningId).isEmpty());
  }

  @Test
  void restartRecoveryFailureEnqueuesWithRestartReasonAndCancelledDoesNot() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", EmailNotificationChannel.ID, true);

    Long crashedId = runningBuild(p, "main", "alice-id", Build.Trigger.MANUAL);
    Long cancelledId = runningBuild(p, "main", "alice-id", Build.Trigger.MANUAL);
    QuarkusTransaction.requiringNew()
        .run(() -> Build.update("cancelRequested = true where id = ?1", cancelledId));

    BuildRunner restarted = new BuildRunner();
    restarted.logs = logs;
    restarted.notifications = notifications;
    restarted.concurrency = 1;
    restarted.queueLimit = 100;
    try {
      restarted.recover(null);
    } finally {
      restarted.stop();
    }

    NotificationDelivery d = only(crashedId);
    assertEquals(NotificationDelivery.Event.BUILD_FAILED, d.event);
    assertEquals(NotificationService.SERVER_RESTART, d.reason);
    assertTrue(deliveries(cancelledId).isEmpty());

    dispatcher.dispatch(Instant.now());
    List<Mail> sent = mailbox.getMailsSentTo("alice@example.com");
    assertEquals(1, sent.size());
    assertTrue(sent.get(0).getText().contains("Server restarted during build"));
  }

  @Test
  void completionUpdateAffectingZeroRowsEnqueuesNothing() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    assertEquals(1, deliveries(buildId).size());

    QuarkusTransaction.requiringNew()
        .run(() ->
            runner.persistCompletion(
                new BuildRunner.Completion(
                    buildId, Build.Status.PASSED, "rev", 0, null, false, Instant.now())));
    assertEquals(1, deliveries(buildId).size());
  }

  @Test
  void failedCompletionCommitRetriesWithoutDuplicateDelivery() throws Exception {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", EmailNotificationChannel.ID, true);

    Build submitted =
        runner.submit(
            p,
            "alice-id",
            "https://github.com/octocat/notif.git",
            new BuildResource.RunRequest("main", null));
    AtomicInteger failures = new AtomicInteger(1);
    CountDownLatch attempted = new CountDownLatch(1);
    BuildRunner worker =
        new BuildRunner() {
          @Override
          void execute(Build b) {
            complete(
                new Completion(b.id, Build.Status.PASSED, "rev", 0, null, false, Instant.now()));
            attempted.countDown();
          }

          @Override
          void persistCompletion(Completion r) {
            super.persistCompletion(r);
            if (r.id().equals(submitted.id) && failures.getAndDecrement() > 0) {
              throw new IllegalStateException("simulated commit failure");
            }
          }
        };
    worker.logs = logs;
    worker.notifications = notifications;
    worker.concurrency = 1;
    worker.queueLimit = 100;
    worker.recover(null);
    try {
      worker.dispatch();
      assertTrue(attempted.await(10, TimeUnit.SECONDS));
      assertTrue(deliveries(submitted.id).isEmpty());
      worker.dispatch();
      assertEquals(1, deliveries(submitted.id).size());
    } finally {
      worker.stop();
    }

    dispatcher.dispatch(Instant.now());
    assertEquals(1, mailbox.getMailsSentTo("alice@example.com").size());
  }

  @Test
  void webhookAndNotificationEnqueueIndependently() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", EmailNotificationChannel.ID, true);
    byte[] sealed = cipher.encrypt(WebhookService.newSecret(), p);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          ProjectWebhook hook = new ProjectWebhook();
          hook.projectId = p;
          hook.url = "https://hooks.example.com/build";
          hook.encryptedSecret = sealed;
          hook.onFinished = true;
          hook.createdAt = Instant.now();
          hook.persist();
        });

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    assertEquals(1, deliveries(buildId).size());
    long webhookCount =
        QuarkusTransaction.requiringNew()
            .call(() -> WebhookDelivery.count("buildId = ?1", buildId));
    assertEquals(1L, webhookCount);
  }

  @Test
  void privateProjectEmailContainsMetadataAndEncodedLinkOnly() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(true, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", EmailNotificationChannel.ID, true);

    Long buildId =
        finishBuild(p, "feature/x", "alice-id", Build.Trigger.MANUAL, Build.Status.FAILED);
    dispatcher.dispatch(Instant.now());

    List<Mail> sent = mailbox.getMailsSentTo("alice@example.com");
    assertEquals(1, sent.size());
    String body = sent.get(0).getText();
    assertTrue(body.contains("Project: " + projectName(p)));
    assertTrue(body.contains("Build: #1"));
    assertTrue(body.contains("Status: FAILED"));
    assertTrue(body.contains("Branch: feature/x"));
    assertTrue(
        body.contains("http://localhost:5173/" + projectName(p) + "/feature%2Fx/build/" + buildId));
    assertFalse(body.contains("1234567"));
    assertFalse(body.contains("Exit code"));
  }

  @Test
  void revokedPrivateProjectAccessAtSendTimeSkipsWithoutEmail() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(true, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    NotificationDelivery pending = only(buildId);

    QuarkusTransaction.requiringNew()
        .run(() -> ProjectMember.delete("projectId = ?1 and subject = ?2", p, "alice-id"));

    dispatcher.dispatch(Instant.now());
    NotificationDelivery after = reload(pending.id);
    assertEquals(NotificationDelivery.Status.SKIPPED, after.status);
    assertNull(after.nextAttemptAt);
    assertEquals(0, mailbox.getTotalMessagesSent());
  }

  @Test
  void nonMemberAdminRetainsPrivateProjectAccessAtSendTime() {
    TestUserDirectory.add("admin-id", "admin", "admin@example.com", "admin", true);
    Long p = project(true, null, null);
    optIn("admin-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "admin-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    dispatcher.dispatch(Instant.now());

    assertEquals(NotificationDelivery.Status.DELIVERED, reload(only(buildId).id).status);
    assertEquals(1, mailbox.getMailsSentTo("admin@example.com").size());
  }

  @Test
  void disabledDeletedAndRolelessUsersAreSkipped() {
    Long p = project(false, "u1", ProjectMember.TeamRole.MEMBER);
    TestUserDirectory.add("disabled-id", "dis", "dis@example.com", "member", false);
    TestUserDirectory.add("norole-id", "norole", "norole@example.com", null, true);
    optIn("disabled-id", EmailNotificationChannel.ID, true);
    optIn("deleted-id", EmailNotificationChannel.ID, true);
    optIn("norole-id", EmailNotificationChannel.ID, true);

    Long d1 =
        only(finishBuild(p, "main", "disabled-id", Build.Trigger.MANUAL, Build.Status.PASSED)).id;
    Long d2 =
        only(finishBuild(p, "main", "deleted-id", Build.Trigger.MANUAL, Build.Status.PASSED)).id;
    Long d3 =
        only(finishBuild(p, "main", "norole-id", Build.Trigger.MANUAL, Build.Status.PASSED)).id;

    dispatcher.dispatch(Instant.now());

    for (Long id : List.of(d1, d2, d3)) {
      NotificationDelivery after = reload(id);
      assertEquals(NotificationDelivery.Status.SKIPPED, after.status);
      assertEquals(0, after.attempts);
      assertNull(after.nextAttemptAt);
    }
    assertEquals(0, mailbox.getTotalMessagesSent());
  }

  @Test
  void blankEmailFailsPermanentlyInEmailChannel() {
    TestUserDirectory.add("noemail-id", "noemail", "   ", "member", true);
    Long p = project(false, "noemail-id", ProjectMember.TeamRole.MEMBER);
    optIn("noemail-id", EmailNotificationChannel.ID, true);

    NotificationDelivery pending =
        only(finishBuild(p, "main", "noemail-id", Build.Trigger.MANUAL, Build.Status.PASSED));

    dispatcher.dispatch(Instant.now());

    NotificationDelivery after = reload(pending.id);
    assertEquals(NotificationDelivery.Status.FAILED, after.status);
    assertEquals(1, after.attempts);
    assertNull(after.nextAttemptAt);
    assertEquals(0, mailbox.getTotalMessagesSent());
  }

  @Test
  void optingOutBeforeDispatchSkipsDelivery() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", EmailNotificationChannel.ID, true);

    NotificationDelivery pending =
        only(finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED));
    optIn("alice-id", EmailNotificationChannel.ID, false);

    dispatcher.dispatch(Instant.now());

    NotificationDelivery after = reload(pending.id);
    assertEquals(NotificationDelivery.Status.SKIPPED, after.status);
    assertNull(after.nextAttemptAt);
    assertEquals(0, mailbox.getTotalMessagesSent());
  }

  @Test
  void keycloakUnavailableRetriesWithBackoffThenDelivers() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", EmailNotificationChannel.ID, true);

    NotificationDelivery pending =
        only(finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED));

    TestUserDirectory.unavailable = true;
    Instant t0 = Instant.now();
    dispatcher.dispatch(t0);

    NotificationDelivery afterFail = reload(pending.id);
    assertEquals(NotificationDelivery.Status.PENDING, afterFail.status);
    assertEquals(1, afterFail.attempts);
    assertNotNull(afterFail.nextAttemptAt);
    assertTrue(afterFail.error.contains("Keycloak unavailable"));

    TestUserDirectory.unavailable = false;
    dispatcher.dispatch(afterFail.nextAttemptAt.plusSeconds(1));

    NotificationDelivery afterRecover = reload(pending.id);
    assertEquals(NotificationDelivery.Status.DELIVERED, afterRecover.status);
    assertEquals(2, afterRecover.attempts);
    assertEquals(1, mailbox.getMailsSentTo("alice@example.com").size());
  }

  @Test
  void transientChannelFailureRetriesWithBackoffAndGivesUpAtMaxAttempts() {
    TestChannel.configured = true;
    TestChannel.failure = NotificationChannel.DeliveryException.transientFailure("SMTP busy", null);
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", TestChannel.ID, true);

    NotificationDelivery d =
        only(finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED));

    Instant cursor = Instant.now();
    for (int i = 1; i < NotificationDispatcher.MAX_ATTEMPTS; i++) {
      dispatcher.dispatch(cursor);
      NotificationDelivery state = reload(d.id);
      assertEquals(NotificationDelivery.Status.PENDING, state.status);
      assertEquals(i, state.attempts);
      assertNotNull(state.nextAttemptAt);
      cursor = state.nextAttemptAt.plusSeconds(1);
    }
    dispatcher.dispatch(cursor);
    NotificationDelivery finalState = reload(d.id);
    assertEquals(NotificationDelivery.Status.FAILED, finalState.status);
    assertEquals(NotificationDispatcher.MAX_ATTEMPTS, finalState.attempts);
    assertNull(finalState.nextAttemptAt);
  }

  @Test
  void permanentChannelFailureStopsImmediately() {
    TestChannel.configured = true;
    TestChannel.failure = NotificationChannel.DeliveryException.permanentFailure("bad addr", null);
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", TestChannel.ID, true);

    NotificationDelivery d =
        only(finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED));

    dispatcher.dispatch(Instant.now());
    NotificationDelivery after = reload(d.id);
    assertEquals(NotificationDelivery.Status.FAILED, after.status);
    assertEquals(1, after.attempts);
    assertNull(after.nextAttemptAt);
  }

  @Test
  void leaseScalesWithMailerTimeoutAndRejectsNonPositiveTimeout() {
    Duration shortLease = NotificationDispatcher.lease(Duration.ofSeconds(15));
    Duration longLease = NotificationDispatcher.lease(Duration.ofSeconds(60));
    assertTrue(longLease.compareTo(shortLease) > 0);
    int rounds =
        (NotificationDispatcher.BATCH + NotificationDispatcher.PARALLEL - 1)
            / NotificationDispatcher.PARALLEL;
    assertTrue(
        shortLease.toMillis()
            > 2L * rounds * (15_000L + 2L * NotificationDispatcher.KEYCLOAK_TIMEOUT_MILLIS));
    assertThrows(IllegalArgumentException.class, () -> NotificationDispatcher.lease(Duration.ZERO));
    assertThrows(
        IllegalArgumentException.class, () -> NotificationDispatcher.lease(Duration.ofSeconds(-1)));
  }

  @Test
  void backoffGrowsFourfold() {
    assertEquals(Duration.ofSeconds(30), NotificationDispatcher.backoff(1));
    assertEquals(Duration.ofMinutes(2), NotificationDispatcher.backoff(2));
    assertEquals(Duration.ofMinutes(8), NotificationDispatcher.backoff(3));
    assertEquals(Duration.ofMinutes(32), NotificationDispatcher.backoff(4));
  }

  @Test
  void purgeRemovesOldFinishedDeliveriesAndKeepsPending() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    optIn("alice-id", EmailNotificationChannel.ID, true);

    NotificationDelivery oldDelivered =
        only(finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED));
    NotificationDelivery oldSkipped =
        only(finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED));
    NotificationDelivery oldPending =
        only(finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED));

    Instant past = Instant.now().minus(NotificationDispatcher.KEEP).minus(Duration.ofDays(1));
    QuarkusTransaction.requiringNew()
        .run(() -> {
          NotificationDelivery.update(
              "status = ?1, createdAt = ?2 where id = ?3",
              NotificationDelivery.Status.DELIVERED,
              past,
              oldDelivered.id);
          NotificationDelivery.update(
              "status = ?1, createdAt = ?2 where id = ?3",
              NotificationDelivery.Status.SKIPPED,
              past,
              oldSkipped.id);
          NotificationDelivery.update("createdAt = ?1 where id = ?2", past, oldPending.id);
        });

    dispatcher.purge(Instant.now());
    assertNull(reload(oldDelivered.id));
    assertNull(reload(oldSkipped.id));
    assertNotNull(reload(oldPending.id));
  }

  @Test
  @TestSecurity(user = "bob", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "bob-id"))
  void rerunEmailsRerunRequesterNotOriginalRequester() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          ProjectMember m = new ProjectMember();
          m.projectId = p;
          m.subject = "bob-id";
          m.role = ProjectMember.TeamRole.MEMBER;
          m.createdAt = Instant.now();
          m.persist();
        });
    optIn("alice-id", EmailNotificationChannel.ID, true);
    optIn("bob-id", EmailNotificationChannel.ID, true);

    Long original = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.FAILED);
    dispatcher.dispatch(Instant.now());
    mailbox.clear();

    Number rerunId =
        given()
            .contentType("application/json")
            .post("/api/projects/" + p + "/builds/" + original + "/rerun")
            .then()
            .statusCode(200)
            .extract()
            .path("id");
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.update(
                "status = ?1, startedAt = ?2 where id = ?3",
                Build.Status.RUNNING,
                Instant.now(),
                rerunId.longValue()));
    runner.complete(
        new BuildRunner.Completion(
            rerunId.longValue(),
            Build.Status.PASSED,
            "1234567890abcdef",
            0,
            null,
            false,
            Instant.now()));

    dispatcher.dispatch(Instant.now());
    assertEquals(0, mailbox.getMailsSentTo("alice@example.com").size());
    assertEquals(1, mailbox.getMailsSentTo("bob@example.com").size());
  }

  private static void optInComments(String subject, String channel, boolean buildComments) {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          NotificationPreference pref = NotificationPreference.findFor(subject, channel);
          if (pref == null) {
            pref = new NotificationPreference();
            pref.subject = subject;
            pref.channel = channel;
          }
          pref.buildComments = buildComments;
          pref.updatedAt = Instant.now();
          pref.persist();
        });
  }

  private static void addMember(Long projectId, String subject, ProjectMember.TeamRole role) {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          ProjectMember m = new ProjectMember();
          m.projectId = projectId;
          m.subject = subject;
          m.role = role;
          m.createdAt = Instant.now();
          m.persist();
        });
  }

  private static void optInOtherBuilds(String subject, String channel, boolean otherBuilds) {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          NotificationPreference pref = NotificationPreference.findFor(subject, channel);
          if (pref == null) {
            pref = new NotificationPreference();
            pref.subject = subject;
            pref.channel = channel;
          }
          pref.otherBuilds = otherBuilds;
          pref.updatedAt = Instant.now();
          pref.persist();
        });
  }

  /** Creates a team with {@code members} and makes it the project's team. */
  private static Long team(Long projectId, String... members) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Team t = new Team();
          t.name = "notif-team-" + UUID.randomUUID();
          t.ownerSubject = members.length == 0 ? "owner-id" : members[0];
          t.persist();
          for (String subject : members) {
            TeamMember m = new TeamMember();
            m.teamId = t.id;
            m.subject = subject;
            m.role = ProjectMember.TeamRole.MEMBER;
            m.createdAt = Instant.now();
            m.persist();
          }
          Project p = Project.findById(projectId);
          p.teamId = t.id;
          return t.id;
        });
  }

  @Test
  @TestSecurity(user = "bob", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "bob-id"))
  void commentNotifiesBuildRequesterAndPriorCommentersExcludingAuthor() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    TestUserDirectory.add("carol-id", "carol", "carol@example.com", "member", true);
    TestUserDirectory.add("dave-id", "dave", "dave@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "carol-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "dave-id", ProjectMember.TeamRole.MEMBER);

    optInComments("alice-id", EmailNotificationChannel.ID, true);
    optInComments("bob-id", EmailNotificationChannel.ID, true);
    optInComments("carol-id", EmailNotificationChannel.ID, true);
    optInComments("dave-id", EmailNotificationChannel.ID, true);

    Long buildId =
        finishBuild(p, "feature/ui", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          BuildComment prior = new BuildComment();
          prior.buildId = buildId;
          prior.authorSubject = "carol-id";
          prior.body = "Earlier comment";
          prior.createdAt = Instant.now().minusSeconds(60);
          prior.persist();
        });

    given()
        .contentType("application/json")
        .body("{\"body\":\"Looks ready to ship\"}")
        .post("/api/projects/" + p + "/builds/" + buildId + "/comments")
        .then()
        .statusCode(201);

    dispatcher.dispatch(Instant.now());

    List<Mail> aliceMails = mailbox.getMailsSentTo("alice@example.com");
    List<Mail> carolMails = mailbox.getMailsSentTo("carol@example.com");
    assertEquals(1, aliceMails.size());
    assertEquals(1, carolMails.size());
    assertEquals(0, mailbox.getMailsSentTo("bob@example.com").size());
    assertEquals(0, mailbox.getMailsSentTo("dave@example.com").size());
    assertEquals("[cisys] " + projectName(p) + " #1 new comment", aliceMails.get(0).getSubject());
    assertTrue(aliceMails.get(0).getText().contains("Comment by: bob"));
    assertTrue(aliceMails.get(0).getText().contains("Looks ready to ship"));
    assertTrue(
        aliceMails
            .get(0)
            .getText()
            .contains(
                "http://localhost:5173/" + projectName(p) + "/feature%2Fui/build/" + buildId));
  }

  @Test
  @TestSecurity(user = "bob", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "bob-id"))
  void commentOnPrivateProjectOmitsBodyAndRechecksProjectAccess() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    TestUserDirectory.add("carol-id", "carol", "carol@example.com", "member", true);
    Long p = project(true, "alice-id", ProjectMember.TeamRole.LEAD);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "carol-id", ProjectMember.TeamRole.MEMBER);

    optInComments("alice-id", EmailNotificationChannel.ID, true);
    optInComments("carol-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.FAILED);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          BuildComment prior = new BuildComment();
          prior.buildId = buildId;
          prior.authorSubject = "carol-id";
          prior.body = "Prior comment";
          prior.createdAt = Instant.now().minusSeconds(60);
          prior.persist();
        });

    given()
        .contentType("application/json")
        .body("{\"body\":\"PRIVATE_COMMENT_SECRET_TEXT\"}")
        .post("/api/projects/" + p + "/builds/" + buildId + "/comments")
        .then()
        .statusCode(201);

    // Revoke Carol's project membership before dispatch.
    QuarkusTransaction.requiringNew()
        .run(() -> ProjectMember.delete("projectId = ?1 and subject = ?2", p, "carol-id"));

    dispatcher.dispatch(Instant.now());

    List<Mail> aliceMails = mailbox.getMailsSentTo("alice@example.com");
    assertEquals(1, aliceMails.size());
    assertTrue(aliceMails.get(0).getText().contains("Comment by: bob"));
    assertFalse(aliceMails.get(0).getText().contains("PRIVATE_COMMENT_SECRET_TEXT"));
    assertEquals(0, mailbox.getMailsSentTo("carol@example.com").size());
  }

  @Test
  @TestSecurity(user = "bob", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "bob-id"))
  void editingOrDeletingCommentDoesNotNotifyAndCascadeRemovesPendingDelivery() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    optInComments("alice-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    Number commentId =
        given()
            .contentType("application/json")
            .body("{\"body\":\"Initial text\"}")
            .post("/api/projects/" + p + "/builds/" + buildId + "/comments")
            .then()
            .statusCode(201)
            .extract()
            .path("id");
    assertEquals(1, deliveries(buildId).size());

    // Editing the comment does not enqueue another delivery.
    given()
        .contentType("application/json")
        .body("{\"body\":\"Edited text\"}")
        .put("/api/projects/" + p + "/builds/" + buildId + "/comments/" + commentId)
        .then()
        .statusCode(200);
    assertEquals(1, deliveries(buildId).size());

    // Deleting the comment cascades and deletes the unsent delivery row.
    given()
        .delete("/api/projects/" + p + "/builds/" + buildId + "/comments/" + commentId)
        .then()
        .statusCode(204);
    assertTrue(deliveries(buildId).isEmpty());

    dispatcher.dispatch(Instant.now());
    assertEquals(0, mailbox.getMailsSentTo("alice@example.com").size());
  }

  @Test
  @TestSecurity(user = "bob", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "bob-id"))
  void commentToggleIsIndependentOfMyBuildsToggle() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);

    // Alice enables myBuilds only, NOT buildComments.
    optIn("alice-id", EmailNotificationChannel.ID, true);
    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    dispatcher.dispatch(Instant.now());
    assertEquals(1, mailbox.getMailsSentTo("alice@example.com").size());
    mailbox.clear();

    given()
        .contentType("application/json")
        .body("{\"body\":\"Comment while buildComments is off\"}")
        .post("/api/projects/" + p + "/builds/" + buildId + "/comments")
        .then()
        .statusCode(201);

    dispatcher.dispatch(Instant.now());
    assertEquals(0, mailbox.getMailsSentTo("alice@example.com").size());
  }

  @Test
  @TestSecurity(user = "bob", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "bob-id"))
  void failingNotificationEnqueueRollsTheCommentBack() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project(false, "alice-id", ProjectMember.TeamRole.MEMBER);
    addMember(p, "bob-id", ProjectMember.TeamRole.MEMBER);
    optInComments("alice-id", EmailNotificationChannel.ID, true);

    Long buildId = finishBuild(p, "main", "alice-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    TestChannel.configured = true;
    TestChannel.idFailure = new IllegalStateException("simulated enqueue failure");

    given()
        .contentType("application/json")
        .body("{\"body\":\"This comment must not survive a failed enqueue\"}")
        .post("/api/projects/" + p + "/builds/" + buildId + "/comments")
        .then()
        .statusCode(500);

    assertEquals(
        0L,
        QuarkusTransaction.requiringNew()
            .call(() ->
                BuildComment.count(
                    "buildId = ?1 and body = ?2",
                    buildId,
                    "This comment must not survive a failed enqueue")));
    assertTrue(deliveries(buildId).isEmpty());
  }

  @Test
  void deliversToUserWhoseCisysRoleIsInheritedThroughGroupOrComposite() {
    TestUserDirectory.add("group-user-id", "groupuser", "groupuser@example.com", null, true);
    TestUserDirectory.setEffectiveRole("group-user-id", "member");
    Long p = project(false, "group-user-id", ProjectMember.TeamRole.MEMBER);
    optIn("group-user-id", EmailNotificationChannel.ID, true);

    Long buildId =
        finishBuild(p, "main", "group-user-id", Build.Trigger.MANUAL, Build.Status.PASSED);
    NotificationDelivery delivery = only(buildId);

    dispatcher.dispatch(Instant.now());

    NotificationDelivery after = reload(delivery.id);
    assertEquals(NotificationDelivery.Status.DELIVERED, after.status);
    assertEquals(1, mailbox.getMailsSentTo("groupuser@example.com").size());
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = @Claim(key = "sub", value = "admin-id"))
  void deletingBuildOrUserCleansUpDeliveriesAndPreferences() {
    String doomed = "doomed-" + UUID.randomUUID();
    TestUserDirectory.add("admin-id", "admin", "admin@example.com", "admin", true);
    TestUserDirectory.add(doomed, "doomed", "doomed@example.com", "member", true);
    Long p = project(false, "admin-id", ProjectMember.TeamRole.LEAD);
    optIn(doomed, EmailNotificationChannel.ID, true);

    Long b1 = finishBuild(p, "main", doomed, Build.Trigger.MANUAL, Build.Status.PASSED);
    Long b2 = finishBuild(p, "main", doomed, Build.Trigger.MANUAL, Build.Status.PASSED);
    assertEquals(1, deliveries(b1).size());
    assertEquals(1, deliveries(b2).size());

    QuarkusTransaction.requiringNew().run(() -> Build.deleteById(b1));
    assertTrue(deliveries(b1).isEmpty());

    given().delete("/api/users/" + doomed).then().statusCode(204);
    assertTrue(deliveries(b2).isEmpty());
    assertNull(
        QuarkusTransaction.requiringNew()
            .call(() -> NotificationPreference.findFor(doomed, EmailNotificationChannel.ID)));
  }
}
