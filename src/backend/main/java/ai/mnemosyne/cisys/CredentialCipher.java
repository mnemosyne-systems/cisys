/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Encrypts team Git tokens, webhook secrets and project build secrets with AES-256-GCM. The stored
 * value is {@code [version][nonce][ciphertext and tag]}, and the id or context passed in is the
 * associated data. The key is derived from the master key file ({@code cisys.master-key-file}, by
 * default {@code ~/.cisys/master.key}) written by {@code cisys-admin master-key}; see {@link
 * MasterKey}. It is read on first use and then cached, so a missing or invalid file never prevents
 * the application from starting, and a file created later is picked up without a restart.
 *
 * <p>Values of version 1 were encrypted with the former {@code CISYS_SECRET_KEY} ({@code
 * cisys.secret-key}). While it is set they are still read, and {@link CredentialMigration}
 * re-encrypts them with the master key.
 *
 * <p>Exception messages never contain the token or the key.
 */
@ApplicationScoped
public class CredentialCipher {
  /** The format version this build writes. */
  static final byte VERSION = 2;

  /** The format written with the former CISYS_SECRET_KEY, read only to migrate it. */
  static final byte LEGACY_VERSION = 1;

  static final int LEGACY_KEY_BYTES = 32;

  static final int NONCE_BYTES = 12;
  static final int TAG_BITS = 128;

  private static final Logger LOG = Logger.getLogger(CredentialCipher.class);
  private static final String NOT_CONFIGURED = "Team credential encryption is not configured";
  private static final String INVALID_KEY = "Team credential encryption is misconfigured";
  private static final String CANNOT_DECRYPT = "The stored team credential cannot be decrypted";

  private final Path file;
  private final String legacyKey;
  private final SecureRandom random = new SecureRandom();
  private volatile SecretKeySpec key;

  @Inject
  public CredentialCipher(
      @ConfigProperty(name = "cisys.master-key-file") Optional<String> configuredFile,
      @ConfigProperty(name = "cisys.secret-key") Optional<String> legacyKey) {
    this(
        configuredFile
            .filter(value -> !value.isBlank())
            .map(Path::of)
            .orElseGet(MasterKey::defaultPath),
        legacyKey.orElse(null));
  }

  /** For tests and callers that already know the file. */
  CredentialCipher(Path file) {
    this(file, null);
  }

  CredentialCipher(Path file, String legacyKey) {
    this.file = file;
    this.legacyKey = legacyKey == null || legacyKey.isBlank() ? null : legacyKey.trim();
  }

  /** Whether a stored value was written with the former CISYS_SECRET_KEY. */
  public static boolean isLegacy(byte[] stored) {
    return stored != null && stored.length > 0 && stored[0] == LEGACY_VERSION;
  }

  /** Whether the former CISYS_SECRET_KEY is set, so version 1 values can be read. */
  public boolean hasLegacyKey() {
    return legacyKey != null;
  }

  /** Re-encrypts a version 1 value with the master key; the plaintext itself is unchanged. */
  public byte[] reencrypt(byte[] stored, Long teamId) {
    return encrypt(decrypt(stored, teamId), teamId);
  }

  /** Fails fast when the key is missing or invalid, before any token is accepted. */
  public void checkKey() {
    key();
  }

  /** Encrypts a token bound to a team; the result is safe to store as {@code bytea}. */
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
    try {
      byte[] nonce = new byte[NONCE_BYTES];
      random.nextBytes(nonce);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, nonce));
      cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
      byte[] encrypted = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
      byte[] stored = new byte[1 + NONCE_BYTES + encrypted.length];
      stored[0] = VERSION;
      System.arraycopy(nonce, 0, stored, 1, NONCE_BYTES);
      System.arraycopy(encrypted, 0, stored, 1 + NONCE_BYTES, encrypted.length);
      return stored;
    } catch (GeneralSecurityException e) {
      // The message is fixed: a JCE provider error must not expose the plaintext.
      throw new CredentialException(INVALID_KEY);
    }
  }

  /** Decrypts a team-bound token; a tampered value, team or key is rejected. */
  public String decrypt(byte[] stored, Long teamId) {
    if (teamId == null) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    return decrypt(stored, teamId.toString());
  }

  /** Decrypts a value stored with {@link #encrypt(String, String)} for the same context. */
  public String decrypt(byte[] stored, String context) {
    if (stored == null || stored.length < 1 + NONCE_BYTES + TAG_BITS / 8) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    if (stored[0] != VERSION && stored[0] != LEGACY_VERSION) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    if (context == null) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    SecretKeySpec decryptKey = stored[0] == VERSION ? key() : legacyKey();
    try {
      byte[] nonce = new byte[NONCE_BYTES];
      System.arraycopy(stored, 1, nonce, 0, NONCE_BYTES);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, decryptKey, new GCMParameterSpec(TAG_BITS, nonce));
      cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
      byte[] plaintext = cipher.doFinal(stored, 1 + NONCE_BYTES, stored.length - 1 - NONCE_BYTES);
      return new String(plaintext, StandardCharsets.UTF_8);
    } catch (GeneralSecurityException e) {
      // Do not attach the cause: it is not needed and could carry provider detail.
      throw new CredentialException(CANNOT_DECRYPT);
    }
  }

  private SecretKeySpec key() {
    SecretKeySpec cached = key;
    if (cached != null) {
      return cached;
    }
    synchronized (this) {
      if (key == null) {
        try {
          key = new SecretKeySpec(MasterKey.derive(file), "AES");
        } catch (MasterKey.Missing e) {
          throw new CredentialException(NOT_CONFIGURED);
        } catch (MasterKey.MasterKeyException e) {
          // The reason names the file, so it is logged and not returned to the caller.
          LOG.warn(e.getMessage());
          throw new CredentialException(INVALID_KEY);
        }
      }
      return key;
    }
  }

  private SecretKeySpec legacyKey() {
    if (legacyKey == null) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    byte[] bytes;
    try {
      bytes = Base64.getDecoder().decode(legacyKey);
    } catch (IllegalArgumentException e) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    if (bytes.length != LEGACY_KEY_BYTES) {
      throw new CredentialException(CANNOT_DECRYPT);
    }
    return new SecretKeySpec(bytes, "AES");
  }

  /** A key or decryption problem; the message is safe to show to callers and log. */
  public static class CredentialException extends RuntimeException {
    CredentialException(String message) {
      super(message);
    }
  }
}
