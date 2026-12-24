/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CredentialCipherTest {
  private static final String TOKEN = "ghp_a-very-secret-token";
  private static final Long TEAM_ID = 42L;

  /** A former CISYS_SECRET_KEY: base64 of "0123456789abcdef0123456789abcdef". */
  static final String LEGACY_KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

  @TempDir static Path dir;

  // Each key costs a 600,000-iteration derivation, so the ciphers are shared.
  private static CredentialCipher cipher;
  private static CredentialCipher other;

  @BeforeAll
  static void keys() throws IOException {
    cipher = cipher("a", "first-master-key");
    other = cipher("b", "second-master-key");
  }

  private static CredentialCipher cipher(String name, String key) throws IOException {
    Path file = dir.resolve(name).resolve("master.key");
    MasterKey.create(file, key);
    return new CredentialCipher(file);
  }

  /** A value as the former cipher wrote it with {@link #LEGACY_KEY}. */
  static byte[] legacy(String plaintext, Long id) throws GeneralSecurityException {
    byte[] nonce = new byte[CredentialCipher.NONCE_BYTES];
    new SecureRandom().nextBytes(nonce);
    Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
    aes.init(
        Cipher.ENCRYPT_MODE,
        new SecretKeySpec(Base64.getDecoder().decode(LEGACY_KEY), "AES"),
        new GCMParameterSpec(CredentialCipher.TAG_BITS, nonce));
    aes.updateAAD(id.toString().getBytes(StandardCharsets.UTF_8));
    byte[] encrypted = aes.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
    byte[] stored = new byte[1 + nonce.length + encrypted.length];
    stored[0] = CredentialCipher.LEGACY_VERSION;
    System.arraycopy(nonce, 0, stored, 1, nonce.length);
    System.arraycopy(encrypted, 0, stored, 1 + nonce.length, encrypted.length);
    return stored;
  }

  /** A value as the v2 cipher wrote it (before key IDs were added). */
  static byte[] legacyV2(Path masterKeyFile, String plaintext, String context)
      throws GeneralSecurityException {
    byte[] nonce = new byte[CredentialCipher.NONCE_BYTES];
    new SecureRandom().nextBytes(nonce);
    Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
    aes.init(
        Cipher.ENCRYPT_MODE,
        new SecretKeySpec(MasterKey.derive(masterKeyFile), "AES"),
        new GCMParameterSpec(CredentialCipher.TAG_BITS, nonce));
    aes.updateAAD(context.getBytes(StandardCharsets.UTF_8));
    byte[] encrypted = aes.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
    byte[] stored = new byte[1 + nonce.length + encrypted.length];
    stored[0] = CredentialCipher.V2_VERSION;
    System.arraycopy(nonce, 0, stored, 1, nonce.length);
    System.arraycopy(encrypted, 0, stored, 1 + nonce.length, encrypted.length);
    return stored;
  }

  @Test
  void readsAndReencryptsAValueWrittenWithTheFormerKey() throws GeneralSecurityException {
    CredentialCipher migrating =
        new CredentialCipher(dir.resolve("a").resolve("master.key"), LEGACY_KEY);
    byte[] old = legacy(TOKEN, TEAM_ID);
    assertTrue(CredentialCipher.isLegacy(old));
    assertEquals(TOKEN, migrating.decrypt(old, TEAM_ID));
    byte[] next = migrating.reencrypt(old, TEAM_ID);
    assertEquals(CredentialCipher.VERSION, next[0]);
    assertEquals(TOKEN, cipher.decrypt(next, TEAM_ID));
    assertThrows(CredentialCipher.CredentialException.class, () -> migrating.decrypt(old, 43L));
  }

  @Test
  void rejectsAValueWrittenWithTheFormerKeyWhenItIsNotSet() throws GeneralSecurityException {
    byte[] old = legacy(TOKEN, TEAM_ID);
    assertThrows(CredentialCipher.CredentialException.class, () -> cipher.decrypt(old, TEAM_ID));
  }

  @Test
  void roundTripsAToken() {
    byte[] stored = cipher.encrypt(TOKEN, TEAM_ID);
    assertEquals(TOKEN, cipher.decrypt(stored, TEAM_ID));
  }

  @Test
  void writesTheFormatVersionAndAFreshNonce() {
    byte[] first = cipher.encrypt(TOKEN, TEAM_ID);
    byte[] second = cipher.encrypt(TOKEN, TEAM_ID);
    assertEquals(CredentialCipher.VERSION, first[0]);
    assertFalse(Arrays.equals(first, second), "two encryptions must not be identical");
    assertFalse(
        Arrays.equals(
            Arrays.copyOfRange(
                first,
                1 + CredentialCipher.KEY_ID_BYTES,
                1 + CredentialCipher.KEY_ID_BYTES + CredentialCipher.NONCE_BYTES),
            Arrays.copyOfRange(
                second,
                1 + CredentialCipher.KEY_ID_BYTES,
                1 + CredentialCipher.KEY_ID_BYTES + CredentialCipher.NONCE_BYTES)),
        "every encryption must use a fresh nonce");
    assertEquals(TOKEN, cipher.decrypt(first, TEAM_ID));
    assertEquals(TOKEN, cipher.decrypt(second, TEAM_ID));
  }

  @Test
  void decryptsV2AndRotatedV3CiphertextsWithRetiredKeys() throws Exception {
    Path oldFile = dir.resolve("rot-old").resolve("master.key");
    Path newFile = dir.resolve("rot-new").resolve("master.key");
    MasterKey.create(oldFile, "old-master-key-1");
    MasterKey.create(newFile, "new-master-key-2");

    CredentialCipher oldCipher = new CredentialCipher(oldFile);
    byte[] v3Old = oldCipher.encrypt(TOKEN, TEAM_ID);
    byte[] v2Old = legacyV2(oldFile, TOKEN, TEAM_ID.toString());
    byte[] v2Current = legacyV2(newFile, TOKEN, TEAM_ID.toString());

    CredentialCipher rotated = new CredentialCipher(newFile, List.of(oldFile), null);
    assertEquals(TOKEN, rotated.decrypt(v3Old, TEAM_ID));
    assertEquals(TOKEN, rotated.decrypt(v2Old, TEAM_ID));
    assertEquals(TOKEN, rotated.decrypt(v2Current, TEAM_ID));
    assertTrue(rotated.needsReencryption(v3Old));
    assertTrue(rotated.needsReencryption(v2Old));

    byte[] v3New = rotated.reencrypt(v3Old, TEAM_ID);
    assertEquals(CredentialCipher.VERSION, v3New[0]);
    assertFalse(rotated.needsReencryption(v3New));
    assertEquals(TOKEN, rotated.decrypt(v3New, TEAM_ID));
    assertThrows(
        CredentialCipher.CredentialException.class, () -> oldCipher.decrypt(v3New, TEAM_ID));
  }

  @Test
  void unknownKeyIdFailsWithFixedMessage() {
    byte[] stored = cipher.encrypt(TOKEN, TEAM_ID);
    byte[] tamperedKeyId = stored.clone();
    tamperedKeyId[1] ^= 0xFF;
    CredentialCipher.CredentialException failure =
        assertThrows(
            CredentialCipher.CredentialException.class,
            () -> cipher.decrypt(tamperedKeyId, TEAM_ID));
    assertEquals("The stored team credential cannot be decrypted", failure.getMessage());
    assertFalse(failure.getMessage().contains(TOKEN));
  }

  @Test
  void rejectsATamperedCiphertext() {
    byte[] stored = cipher.encrypt(TOKEN, TEAM_ID);
    stored[stored.length - 1] ^= 1;
    CredentialCipher.CredentialException failure =
        assertThrows(
            CredentialCipher.CredentialException.class, () -> cipher.decrypt(stored, TEAM_ID));
    assertFalse(failure.getMessage().contains(TOKEN));
  }

  @Test
  void rejectsADifferentMasterKey() {
    byte[] stored = cipher.encrypt(TOKEN, TEAM_ID);
    assertThrows(CredentialCipher.CredentialException.class, () -> other.decrypt(stored, TEAM_ID));
  }

  @Test
  void rejectsADifferentTeamId() {
    byte[] stored = cipher.encrypt(TOKEN, TEAM_ID);
    assertThrows(CredentialCipher.CredentialException.class, () -> cipher.decrypt(stored, 43L));
  }

  @Test
  void rejectsAMissingFileWithoutLeakingTheToken() {
    CredentialCipher missing = new CredentialCipher(dir.resolve("none").resolve("master.key"));
    CredentialCipher.CredentialException failure =
        assertThrows(
            CredentialCipher.CredentialException.class, () -> missing.encrypt(TOKEN, TEAM_ID));
    assertTrue(failure.getMessage().contains("not configured"));
    assertFalse(failure.getMessage().contains(TOKEN));
    assertThrows(CredentialCipher.CredentialException.class, missing::checkKey);
  }

  @Test
  void rejectsAnUnsafeFileWithoutNamingIt() throws IOException {
    Path file = dir.resolve("unsafe").resolve("master.key");
    MasterKey.create(file, "unsafe-master-key");
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
    CredentialCipher.CredentialException failure =
        assertThrows(
            CredentialCipher.CredentialException.class,
            () -> new CredentialCipher(file).encrypt(TOKEN, TEAM_ID));
    assertTrue(failure.getMessage().contains("misconfigured"));
    assertFalse(failure.getMessage().contains(file.toString()));
  }

  @Test
  void picksUpAFileCreatedAfterAFailedRead() throws IOException {
    Path file = dir.resolve("later").resolve("master.key");
    CredentialCipher later = new CredentialCipher(file);
    assertThrows(CredentialCipher.CredentialException.class, later::checkKey);
    MasterKey.create(file, "created-later-key");
    later.checkKey();
    assertEquals(TOKEN, later.decrypt(later.encrypt(TOKEN, TEAM_ID), TEAM_ID));
  }

  @Test
  void rejectsTheOldFormatAndUnknownVersions() {
    byte[] stored = cipher.encrypt(TOKEN, TEAM_ID);
    for (byte version : new byte[] {1, 99}) {
      byte[] changed = stored.clone();
      changed[0] = version;
      assertThrows(
          CredentialCipher.CredentialException.class, () -> cipher.decrypt(changed, TEAM_ID));
    }
  }

  @Test
  void rejectsTruncatedOrMissingCiphertext() {
    assertThrows(CredentialCipher.CredentialException.class, () -> cipher.decrypt(null, TEAM_ID));
    assertThrows(
        CredentialCipher.CredentialException.class, () -> cipher.decrypt(new byte[3], TEAM_ID));
  }

  @Test
  void checkKeyReportsAWorkingKey() {
    cipher.checkKey();
  }
}
