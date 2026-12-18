/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Encrypts team Git tokens, webhook secrets and project build secrets with AES-256-GCM. Format
 * version 3 stores {@code [version=3][keyId 8B][nonce 12B][ciphertext and tag]} using the active
 * key from {@link Keyring}. Version 2 ciphertexts ({@code [2][nonce 12B][ciphertext and tag]}) try
 * the active key then retired keys from {@code cisys.credential.retired-key-files}. Version 1
 * values were encrypted with the former {@code CISYS_SECRET_KEY} ({@code cisys.secret-key}).
 *
 * <p>Exception messages never contain the token or the key.
 */
@ApplicationScoped
public class CredentialCipher {
  /** The format version this build writes. */
  static final byte VERSION = 3;

  /** The previous master-key format without a key ID, still decrypted and migrated. */
  static final byte V2_VERSION = 2;

  /** The format written with the former CISYS_SECRET_KEY, read only to migrate it. */
  static final byte LEGACY_VERSION = 1;

  static final int KEY_ID_BYTES = Keyring.KEY_ID_BYTES;
  static final int NONCE_BYTES = 12;
  static final int TAG_BITS = 128;

  private static final String INVALID_KEY = "Team credential encryption is misconfigured";
  private static final String CANNOT_DECRYPT = "The stored team credential cannot be decrypted";

  private final Keyring keyring;
  private final SecureRandom random = new SecureRandom();

  @Inject
  public CredentialCipher(
      @ConfigProperty(name = "cisys.master-key-file") Optional<String> configuredFile,
      @ConfigProperty(name = "cisys.credential.retired-key-files") Optional<String> retiredFiles,
      @ConfigProperty(name = "cisys.secret-key") Optional<String> legacyKey) {
    this(
        configuredFile
            .filter(value -> !value.isBlank())
            .map(Path::of)
            .orElseGet(MasterKey::defaultPath),
        Keyring.parsePaths(retiredFiles.orElse("")),
        legacyKey.orElse(null));
  }

  /** For tests and callers that already know the file. */
  CredentialCipher(Path file) {
    this(file, List.of(), null);
  }

  CredentialCipher(Path file, String legacyKey) {
    this(file, List.of(), legacyKey);
  }

  CredentialCipher(Path file, List<Path> retiredFiles, String legacyKey) {
    this.keyring = new Keyring(file, retiredFiles, legacyKey);
  }

  /** Whether a stored value was written with the former CISYS_SECRET_KEY. */
  public static boolean isLegacy(byte[] stored) {
    return stored != null && stored.length > 0 && stored[0] == LEGACY_VERSION;
  }

  /** Whether the former CISYS_SECRET_KEY is set, so version 1 values can be read. */
  public boolean hasLegacyKey() {
    return keyring.hasLegacyKey();
  }

  /** Returns the 8-byte key identifier of the active encryption key. */
  byte[] activeKeyId() {
    return keyring.active().id().clone();
  }

  /** Whether {@code stored} needs re-encryption to version 3 under the active key. */
  boolean needsReencryption(byte[] stored) {
    if (stored == null || stored.length == 0) {
      return false;
    }
    if (stored[0] != VERSION || stored.length < 1 + KEY_ID_BYTES + NONCE_BYTES + TAG_BITS / 8) {
      return true;
    }
    byte[] id = Arrays.copyOfRange(stored, 1, 1 + KEY_ID_BYTES);
    return !MessageDigest.isEqual(id, keyring.active().id());
  }

  /** Re-encrypts a stored value with the active master key; the plaintext itself is unchanged. */
  public byte[] reencrypt(byte[] stored, Long associatedId) {
    if (associatedId == null) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    return reencrypt(stored, associatedId.toString());
  }

  /** Re-encrypts a stored value for {@code context} with the active master key. */
  public byte[] reencrypt(byte[] stored, String context) {
    return encrypt(decrypt(stored, context), context);
  }

  /** Fails fast when the active key is missing or invalid, before any token is accepted. */
  public void checkKey() {
    keyring.active();
  }

  /**
   * Encrypts a token bound to a team or project id; the result is safe to store as {@code bytea}.
   */
  public byte[] encrypt(String token, Long teamId) {
    if (teamId == null) {
      throw new IllegalArgumentException("team id is required");
    }
    return encrypt(token, teamId.toString());
  }

  /**
   * Encrypts {@code token} bound to {@code context}, which must be given again to decrypt it. A
   * prefixed context, such as {@link ProjectSecret#context}, keeps the value from being read as
   * another kind.
   */
  public byte[] encrypt(String token, String context) {
    if (token == null) {
      throw new IllegalArgumentException("token is required");
    }
    if (context == null) {
      throw new IllegalArgumentException("context is required");
    }
    Keyring.KeyEntry entry = keyring.active();
    try {
      byte[] nonce = new byte[NONCE_BYTES];
      random.nextBytes(nonce);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, entry.spec(), new GCMParameterSpec(TAG_BITS, nonce));
      cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
      byte[] encrypted = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
      byte[] stored = new byte[1 + KEY_ID_BYTES + NONCE_BYTES + encrypted.length];
      stored[0] = VERSION;
      System.arraycopy(entry.id(), 0, stored, 1, KEY_ID_BYTES);
      System.arraycopy(nonce, 0, stored, 1 + KEY_ID_BYTES, NONCE_BYTES);
      System.arraycopy(encrypted, 0, stored, 1 + KEY_ID_BYTES + NONCE_BYTES, encrypted.length);
      return stored;
    } catch (GeneralSecurityException e) {
      // The message is fixed: a JCE provider error must not expose the plaintext.
      throw new CredentialException(INVALID_KEY);
    }
  }

  /** Decrypts a team- or project-bound token; a tampered value, id or key is rejected. */
  public String decrypt(byte[] stored, Long teamId) {
    if (teamId == null) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    return decrypt(stored, teamId.toString());
  }

  /** Decrypts a value stored with {@link #encrypt(String, String)} for the same context. */
  public String decrypt(byte[] stored, String context) {
    if (stored == null || context == null) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    byte[] aad = context.getBytes(StandardCharsets.UTF_8);
    if (stored.length < 1 + NONCE_BYTES + TAG_BITS / 8) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    return switch (stored[0]) {
      case VERSION -> decryptV3(stored, aad);
      case V2_VERSION -> decryptV2(stored, aad);
      case LEGACY_VERSION -> decryptWithKey(stored, 1, keyring.legacyKey(), aad);
      default -> throw new CredentialException(CANNOT_DECRYPT);
    };
  }

  private String decryptV3(byte[] stored, byte[] aad) {
    if (stored.length < 1 + KEY_ID_BYTES + NONCE_BYTES + TAG_BITS / 8) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    byte[] keyId = Arrays.copyOfRange(stored, 1, 1 + KEY_ID_BYTES);
    Keyring.KeyEntry entry = keyring.findById(keyId);
    if (entry == null) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    return decryptWithKey(stored, 1 + KEY_ID_BYTES, entry.spec(), aad);
  }

  private String decryptV2(byte[] stored, byte[] aad) {
    Keyring.KeyEntry active = keyring.active();
    try {
      return decryptWithKey(stored, 1, active.spec(), aad);
    } catch (CredentialException firstFailure) {
      for (Keyring.KeyEntry retired : keyring.retired()) {
        try {
          return decryptWithKey(stored, 1, retired.spec(), aad);
        } catch (CredentialException ignored) {
          // Try the next retired key before failing closed.
        }
      }
      throw firstFailure;
    }
  }

  private static String decryptWithKey(
      byte[] stored, int nonceOffset, SecretKeySpec key, byte[] aad) {
    try {
      byte[] nonce = new byte[NONCE_BYTES];
      System.arraycopy(stored, nonceOffset, nonce, 0, NONCE_BYTES);
      int cipherOffset = nonceOffset + NONCE_BYTES;
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
      cipher.updateAAD(aad);
      byte[] plaintext = cipher.doFinal(stored, cipherOffset, stored.length - cipherOffset);
      return new String(plaintext, StandardCharsets.UTF_8);
    } catch (GeneralSecurityException e) {
      // Do not attach the cause: it is not needed and could carry provider detail.
      throw new CredentialException(CANNOT_DECRYPT);
    }
  }

  /** A key or decryption problem; the message is safe to show to callers and log. */
  public static class CredentialException extends RuntimeException {
    CredentialException(String message) {
      super(message);
    }
  }
}
