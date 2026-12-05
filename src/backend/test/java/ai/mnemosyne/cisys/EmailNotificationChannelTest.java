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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class EmailNotificationChannelTest {
  @Test
  void buildUrlEncodesProjectBranchSlashesSpacesAndEmptyBranch() {
    assertEquals(
        "https://ci.example.com/demo/feature%2Fa%20b/build/42",
        NotificationChannel.buildUrl("https://ci.example.com/", "demo", "feature/a b", 42L));
    assertEquals(
        "http://localhost:5173/demo/~/build/7",
        NotificationChannel.buildUrl("http://localhost:5173", "demo", "", 7L));
    assertEquals(
        "http://localhost:5173/demo/~/build/7",
        NotificationChannel.buildUrl("http://localhost:5173///", "demo", null, 7L));
    assertNull(NotificationChannel.buildUrl("", "demo", "main", 7L));
    assertNull(NotificationChannel.buildUrl("   ", "demo", "main", 7L));
    assertNull(NotificationChannel.buildUrl(null, "demo", "main", 7L));
  }

  @Test
  void subjectStripsCarriageReturnsAndNewlines() {
    assertEquals(
        "[cisys] demo #5 failed",
        EmailNotificationChannel.sanitizeHeader("[cisys] demo\r\n#5 failed"));
  }

  @Test
  void isConfiguredRequiresFromAndEitherMockOrExplicitHost() {
    assertFalse(
        new EmailNotificationChannel(null, false, Optional.empty(), Optional.empty())
            .isConfigured());
    assertFalse(
        new EmailNotificationChannel(null, false, Optional.of("ci@example.com"), Optional.empty())
            .isConfigured());
    assertFalse(
        new EmailNotificationChannel(null, false, Optional.of("ci@example.com"), Optional.of("  "))
            .isConfigured());
    assertFalse(
        new EmailNotificationChannel(
                null, false, Optional.of("   "), Optional.of("smtp.example.com"))
            .isConfigured());
    assertTrue(
        new EmailNotificationChannel(
                null, false, Optional.of("ci@example.com"), Optional.of("smtp.example.com"))
            .isConfigured());
    assertTrue(
        new EmailNotificationChannel(null, true, Optional.of("ci@example.com"), Optional.empty())
            .isConfigured());
    assertFalse(
        new EmailNotificationChannel(null, true, Optional.empty(), Optional.empty())
            .isConfigured());
  }

  @Test
  void blankRecipientEmailThrowsPermanentFailure() {
    EmailNotificationChannel channel =
        new EmailNotificationChannel(null, true, Optional.of("ci@example.com"), Optional.empty());
    NotificationChannel.Message message =
        new NotificationChannel.Message(
            new NotificationChannel.Recipient("sub-1", "alice", "   "),
            NotificationDelivery.Event.BUILD_PASSED,
            new NotificationChannel.ProjectInfo(1L, "demo", false),
            new NotificationChannel.BuildInfo(2L, 1L, Build.Status.PASSED, "main", "abcdef1", 0),
            null,
            null,
            "http://localhost:5173/demo/main/build/2");
    NotificationChannel.DeliveryException ex =
        assertThrows(NotificationChannel.DeliveryException.class, () -> channel.send(message));
    assertTrue(ex.isPermanent());
  }

  @Test
  void privateProjectBodyContainsMetadataAndLinkOnly() {
    NotificationChannel.Message message =
        new NotificationChannel.Message(
            new NotificationChannel.Recipient("sub-1", "alice", "alice@example.com"),
            NotificationDelivery.Event.BUILD_FAILED,
            new NotificationChannel.ProjectInfo(1L, "secret-proj", true),
            new NotificationChannel.BuildInfo(
                9L, 3L, Build.Status.FAILED, "feature/x", "1234567890abcdef", 2),
            null,
            null,
            "https://ci.example.com/secret-proj/feature%2Fx/build/9");
    String body = EmailNotificationChannel.body(message);
    assertTrue(body.contains("Project: secret-proj"));
    assertTrue(body.contains("Build: #3"));
    assertTrue(body.contains("Status: FAILED"));
    assertTrue(body.contains("Branch: feature/x"));
    assertTrue(body.contains("https://ci.example.com/secret-proj/feature%2Fx/build/9"));
    assertFalse(body.contains("1234567"));
    assertFalse(body.contains("Exit code"));
  }

  @Test
  void publicProjectBodyIncludesRevisionExitCodeAndOmitsBlankLink() {
    NotificationChannel.Message message =
        new NotificationChannel.Message(
            new NotificationChannel.Recipient("sub-1", "alice", "alice@example.com"),
            NotificationDelivery.Event.BUILD_FAILED,
            new NotificationChannel.ProjectInfo(1L, "pub-proj", false),
            new NotificationChannel.BuildInfo(
                9L, 3L, Build.Status.FAILED, "main", "1234567890abcdef", 2),
            null,
            "server_restart",
            null);
    String body = EmailNotificationChannel.body(message);
    assertTrue(body.contains("Revision: 1234567"));
    assertTrue(body.contains("Exit code: 2"));
    assertTrue(body.contains("Server restarted during build"));
    assertFalse(body.contains("View build:"));
  }

  @Test
  void publicBuildCommentIncludesAuthorExcerptAndLink() {
    String longComment = "x".repeat(EmailNotificationChannel.MAX_COMMENT_EXCERPT + 20);
    NotificationChannel.Message message =
        new NotificationChannel.Message(
            new NotificationChannel.Recipient("sub-1", "alice", "alice@example.com"),
            NotificationDelivery.Event.BUILD_COMMENT,
            new NotificationChannel.ProjectInfo(1L, "pub-proj", false),
            new NotificationChannel.BuildInfo(
                9L, 4L, Build.Status.PASSED, "feature/a", "1234567890abcdef", 0),
            new NotificationChannel.CommentInfo(12L, "bob", longComment),
            null,
            "https://ci.example.com/pub-proj/feature%2Fa/build/9");
    assertEquals("[cisys] pub-proj #4 new comment", EmailNotificationChannel.subject(message));
    String body = EmailNotificationChannel.body(message);
    assertTrue(body.contains("Project: pub-proj"));
    assertTrue(body.contains("Build: #4"));
    assertTrue(body.contains("Branch: feature/a"));
    assertTrue(body.contains("Comment by: bob"));
    assertTrue(body.contains("x".repeat(EmailNotificationChannel.MAX_COMMENT_EXCERPT) + "…"));
    assertFalse(body.contains("x".repeat(EmailNotificationChannel.MAX_COMMENT_EXCERPT + 1)));
    assertTrue(body.contains("View build: https://ci.example.com/pub-proj/feature%2Fa/build/9"));
  }

  @Test
  void excerptTruncatesWithoutSplittingSurrogatePair() {
    String prefix = "a".repeat(EmailNotificationChannel.MAX_COMMENT_EXCERPT - 1);
    String input = prefix + "\uD83D\uDE00 trailing";
    String result = EmailNotificationChannel.excerpt(input);
    assertEquals(prefix + "…", result);
    assertFalse(Character.isHighSurrogate(result.charAt(result.length() - 2)));
  }

  @Test
  void privateBuildCommentOmitsCommentBody() {
    NotificationChannel.Message message =
        new NotificationChannel.Message(
            new NotificationChannel.Recipient("sub-1", "alice", "alice@example.com"),
            NotificationDelivery.Event.BUILD_COMMENT,
            new NotificationChannel.ProjectInfo(1L, "secret-proj", true),
            new NotificationChannel.BuildInfo(
                9L, 4L, Build.Status.FAILED, "main", "1234567890abcdef", 1),
            new NotificationChannel.CommentInfo(12L, "bob", "TOP_SECRET_COMMENT_BODY"),
            null,
            "https://ci.example.com/secret-proj/main/build/9");
    assertEquals("[cisys] secret-proj #4 new comment", EmailNotificationChannel.subject(message));
    String body = EmailNotificationChannel.body(message);
    assertTrue(body.contains("Project: secret-proj"));
    assertTrue(body.contains("Build: #4"));
    assertTrue(body.contains("Branch: main"));
    assertTrue(body.contains("Comment by: bob"));
    assertTrue(body.contains("View build: https://ci.example.com/secret-proj/main/build/9"));
    assertFalse(body.contains("TOP_SECRET_COMMENT_BODY"));
    assertFalse(body.contains("1234567"));
    assertFalse(body.contains("Exit code"));
  }
}
