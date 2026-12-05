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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
@TestProfile(UnconfiguredEmailProfile.class)
class NotificationUnconfiguredEmailTest {
  @Inject BuildRunner runner;
  @Inject NotificationService notifications;
  @Inject NotificationDispatcher dispatcher;

  @BeforeEach
  @AfterEach
  void reset() {
    TestUserDirectory.reset();
    QuarkusTransaction.requiringNew()
        .run(() -> {
          NotificationDelivery.deleteAll();
          NotificationPreference.deleteAll();
        });
  }

  private static Long project() {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Project p = new Project();
          String n = UUID.randomUUID().toString();
          p.name = "unconf-" + n;
          p.repositoryUrl = "https://github.com/octocat/unconf-" + n + ".git";
          p.ownerSubject = "alice-id";
          p.persist();
          return p.id;
        });
  }

  @Test
  void unconfiguredEmailEnqueuesNoBacklogForOptedInUser() {
    assertFalse(notifications.isChannelConfigured(EmailNotificationChannel.ID));
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project();
    QuarkusTransaction.requiringNew()
        .run(() -> {
          NotificationPreference pref = new NotificationPreference();
          pref.subject = "alice-id";
          pref.channel = EmailNotificationChannel.ID;
          pref.myBuilds = true;
          pref.updatedAt = Instant.now();
          pref.persist();
        });
    Long buildId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Build b = new Build();
              b.projectId = p;
              b.number = Build.nextNumber(p);
              b.requestedBy = "alice-id";
              b.trigger = Build.Trigger.MANUAL;
              b.status = Build.Status.RUNNING;
              b.branch = "main";
              b.requestedAt = Instant.now();
              b.startedAt = Instant.now();
              b.persist();
              return b.id;
            });

    runner.complete(
        new BuildRunner.Completion(
            buildId, Build.Status.PASSED, "rev", 0, null, false, Instant.now()));

    long rows =
        QuarkusTransaction.requiringNew()
            .call(() -> NotificationDelivery.count("buildId = ?1", buildId));
    assertEquals(0L, rows);
  }

  @Test
  void pendingEmailDeliveryIsSkippedWhenChannelBecomesUnconfigured() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    Long p = project();
    Long deliveryId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              NotificationPreference pref = new NotificationPreference();
              pref.subject = "alice-id";
              pref.channel = EmailNotificationChannel.ID;
              pref.myBuilds = true;
              pref.updatedAt = Instant.now();
              pref.persist();

              Build b = new Build();
              b.projectId = p;
              b.number = Build.nextNumber(p);
              b.requestedBy = "alice-id";
              b.trigger = Build.Trigger.MANUAL;
              b.status = Build.Status.PASSED;
              b.branch = "main";
              b.requestedAt = Instant.now();
              b.startedAt = Instant.now();
              b.finishedAt = Instant.now();
              b.persist();

              NotificationDelivery d = new NotificationDelivery();
              d.channel = EmailNotificationChannel.ID;
              d.recipientSubject = "alice-id";
              d.event = NotificationDelivery.Event.BUILD_PASSED;
              d.projectId = p;
              d.buildId = b.id;
              d.status = NotificationDelivery.Status.PENDING;
              d.attempts = 0;
              d.nextAttemptAt = Instant.now().minusSeconds(1);
              d.createdAt = Instant.now();
              d.persist();
              return d.id;
            });

    dispatcher.dispatch(Instant.now());

    NotificationDelivery after =
        QuarkusTransaction.requiringNew().call(() -> NotificationDelivery.findById(deliveryId));
    assertEquals(NotificationDelivery.Status.SKIPPED, after.status);
    assertNull(after.nextAttemptAt);
    assertTrue(after.error.contains("not configured"));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "member-id"))
  void preferenceEndpointReportsEmailNotConfigured() {
    given()
        .get("/api/profile/notifications")
        .then()
        .statusCode(200)
        .body("myBuilds", equalTo(false))
        .body("buildComments", equalTo(false))
        .body("otherBuilds", equalTo(false))
        .body("emailConfigured", equalTo(false));
  }

  @Test
  void unconfiguredEmailEnqueuesNoBacklogForBuildComment() {
    TestUserDirectory.add("alice-id", "alice", "alice@example.com", "member", true);
    TestUserDirectory.add("bob-id", "bob", "bob@example.com", "member", true);
    Long p = project();
    Long commentId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              NotificationPreference pref = new NotificationPreference();
              pref.subject = "alice-id";
              pref.channel = EmailNotificationChannel.ID;
              pref.buildComments = true;
              pref.updatedAt = Instant.now();
              pref.persist();

              Build b = new Build();
              b.projectId = p;
              b.number = Build.nextNumber(p);
              b.requestedBy = "alice-id";
              b.trigger = Build.Trigger.MANUAL;
              b.status = Build.Status.PASSED;
              b.branch = "main";
              b.requestedAt = Instant.now();
              b.startedAt = Instant.now();
              b.finishedAt = Instant.now();
              b.persist();

              BuildComment c = new BuildComment();
              c.buildId = b.id;
              c.authorSubject = "bob-id";
              c.body = "Looks good";
              c.createdAt = Instant.now();
              c.persist();
              return c.id;
            });

    QuarkusTransaction.requiringNew().run(() -> notifications.enqueueBuildComment(commentId));

    long rows =
        QuarkusTransaction.requiringNew()
            .call(() -> NotificationDelivery.count("commentId = ?1", commentId));
    assertEquals(0L, rows);
  }
}
