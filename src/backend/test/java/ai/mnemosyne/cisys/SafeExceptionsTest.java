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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.junit.jupiter.api.Test;

class SafeExceptionsTest {
  @Test
  void includesOwnScrubbedMessageWithoutCauseChain() {
    String secret = "ghp_should_never_appear";
    Exception root = new IOException("root cause " + secret);
    Exception outer = new RuntimeException("outer failed token=" + secret, root);
    String formatted = SafeExceptions.format("Fetch failed", outer);
    assertEquals("Fetch failed (RuntimeException: outer failed token=***)", formatted);
    assertFalse(formatted.contains(secret));
    assertFalse(formatted.contains("root cause"));
  }

  @Test
  void usesRootCauseScrubbedMessageWhenOwnMessageIsEmpty() {
    String secret = "ghp_root_secret";
    Exception root =
        new IOException("Connection refused for https://user:" + secret + "@git.example.com/repo");
    Exception wrapper = new RuntimeException("", root);
    String formatted = SafeExceptions.format("Fetch failed", wrapper);
    assertEquals(
        "Fetch failed (RuntimeException: Connection refused for https://git.example.com/repo)",
        formatted);
    assertFalse(formatted.contains(secret));
    assertFalse(formatted.contains("user:"));
  }

  @Test
  void scrubsUrlsAuthHeadersTokensAndPasswords() {
    String message =
        "POST https://alice:s3cr3t@hooks.example.com/hook?token=urltok#frag failed; "
            + "Authorization: Bearer jwt_secret_1, Basic dXNlcjpwYXNz, "
            + "password=\"p@ss word\", secret='sec123', access_token=tok456, "
            + "X-Vault-Token: hvs.999";
    String formatted = SafeExceptions.format("Delivery failed", new IOException(message));
    assertEquals(
        "Delivery failed (IOException: POST https://hooks.example.com/hook failed; "
            + "Authorization: ***, Basic ***, password=***, secret=***, "
            + "access_token=***, X-Vault-Token: ***)",
        formatted);
    for (String leaked :
        new String[] {
          "alice",
          "s3cr3t",
          "urltok",
          "frag",
          "jwt_secret_1",
          "dXNlcjpwYXNz",
          "p@ss",
          "sec123",
          "tok456",
          "hvs.999"
        }) {
      assertFalse(formatted.contains(leaked), "should not contain " + leaked);
    }
    assertEquals(
        "Fetch failed (IOException: https://git.example.com/repo: Permission denied)",
        SafeExceptions.format(
            "Fetch failed",
            new IOException(
                "https://user:pass@git.example.com/repo?ids=1,2&token=secret: Permission denied")));
  }

  @Test
  void collapsesWhitespaceAndCapsLength() {
    String longReason = "line1\n\tline2   " + "a".repeat(400);
    String formatted =
        SafeExceptions.format("Build failed", new IllegalArgumentException(longReason));
    assertTrue(formatted.startsWith("Build failed (IllegalArgumentException: line1 line2 "));
    assertTrue(formatted.endsWith("…)"));
    int innerStart = "Build failed (IllegalArgumentException: ".length();
    int innerLength = formatted.length() - innerStart - 1;
    assertEquals(SafeExceptions.MAX_MESSAGE_LENGTH, innerLength);
  }

  @Test
  void handlesNullMessagesAndNullInputsSafely() {
    assertEquals(
        "Fetch failed (IOException)", SafeExceptions.format("Fetch failed", new IOException()));
    assertEquals("Fetch failed", SafeExceptions.format("Fetch failed", null));
    assertEquals("IOException: boom", SafeExceptions.format(null, new IOException("boom")));
    assertEquals("", SafeExceptions.format(null, null));
  }

  @Test
  void handlesAnonymousSubclasses() {
    GitAPIException anonymous = new GitAPIException("failed Bearer ghp_secret") {};
    String formatted = SafeExceptions.format("Git error", anonymous);
    assertEquals("Git error (GitAPIException: failed Bearer ***)", formatted);
    assertFalse(formatted.contains("ghp_secret"));
  }

  @Test
  void claimToStringRedactsSecretAndUrl() {
    WebhookDispatcher.Claim claim =
        new WebhookDispatcher.Claim(
            7L,
            "https://hooks.example.com/hook?token=secret-url-token",
            "signing-secret-xyz",
            "build.passed",
            "{}");
    String rendered = claim.toString();
    assertTrue(rendered.contains("id=7"));
    assertFalse(rendered.contains("signing-secret-xyz"));
    assertFalse(rendered.contains("secret-url-token"));
  }
}
