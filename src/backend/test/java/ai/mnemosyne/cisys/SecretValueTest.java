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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SecretValueTest {
  @Test
  void toStringAndConcatenationNeverExposeSecret() {
    String raw = "ghp_super_secret_token_12345";
    try (SecretValue secret = SecretValue.of(raw)) {
      assertEquals("[REDACTED]", secret.toString());
      assertEquals("token=[REDACTED]", "token=" + secret);
      assertFalse(secret.toString().contains(raw));
      assertTrue(secret.contentEquals(raw));
    }
  }

  @Test
  void closeZeroesBackingBufferAndRejectsFurtherUse() {
    String raw = "ghp_close_zero_token_9876";
    SecretValue secret = SecretValue.of(raw);
    byte[] utf8 = secret.utf8Bytes();
    assertTrue(utf8.length > 0);
    secret.close();
    assertFalse(secret.contentEquals(raw));
    assertThrows(IllegalStateException.class, secret::jgitCredentials);
    assertThrows(IllegalStateException.class, secret::utf8Bytes);
  }
}
