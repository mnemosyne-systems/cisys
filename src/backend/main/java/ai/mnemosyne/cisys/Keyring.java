/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.crypto.spec.SecretKeySpec;
import org.jboss.logging.Logger;

/**
 * Manages the active master key, retired master key files kept during rotation, and the legacy
 * {@code CISYS_SECRET_KEY}. Each derived AES-256 key is identified by the first 8 bytes of its
 * SHA-256 digest.
 */
final class Keyring {
  static final int KEY_ID_BYTES = 8;
  private static final int LEGACY_KEY_BYTES = 32;
  private static final Logger LOG = Logger.getLogger(Keyring.class);
  private static final String NOT_CONFIGURED = "Team credential encryption is not configured";
  private static final String INVALID_KEY = "Team credential encryption is misconfigured";
  private static final String CANNOT_DECRYPT = "The stored team credential cannot be decrypted";

  record KeyEntry(byte[] id, SecretKeySpec spec) {}

  private final Path activeFile;
  private final List<Path> retiredFiles;
  private final String legacyKey;
  private volatile KeyEntry active;
  private volatile List<KeyEntry> retired;

  Keyring(Path activeFile, List<Path> retiredFiles, String legacyKey) {
    this.activeFile = activeFile;
    this.retiredFiles = List.copyOf(retiredFiles);
    this.legacyKey = legacyKey == null || legacyKey.isBlank() ? null : legacyKey.trim();
  }

  static List<Path> parsePaths(String value) {
    if (value == null || value.isBlank()) {
      return List.of();
    }
    List<Path> paths = new ArrayList<>();
    for (String part : value.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        paths.add(Path.of(trimmed));
      }
    }
    return List.copyOf(paths);
  }

  static byte[] keyId(byte[] aesKey) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(aesKey);
      return Arrays.copyOf(digest, KEY_ID_BYTES);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  boolean hasLegacyKey() {
    return legacyKey != null;
  }

  KeyEntry active() {
    KeyEntry cached = active;
    if (cached != null) {
      return cached;
    }
    synchronized (this) {
      if (active == null) {
        active = load(activeFile);
      }
      return active;
    }
  }

  List<KeyEntry> retired() {
    List<KeyEntry> cached = retired;
    if (cached != null) {
      return cached;
    }
    synchronized (this) {
      if (retired == null) {
        List<KeyEntry> loaded = new ArrayList<>();
        for (Path file : retiredFiles) {
          try {
            loaded.add(load(file));
          } catch (CredentialCipher.CredentialException e) {
            // Logged in load() for unsafe files; a missing or invalid retired key stays skipped
            // so decryption fails closed with CANNOT_DECRYPT.
          }
        }
        retired = List.copyOf(loaded);
      }
      return retired;
    }
  }

  KeyEntry findById(byte[] id) {
    if (id == null || id.length != KEY_ID_BYTES) {
      return null;
    }
    KeyEntry current = active();
    if (MessageDigest.isEqual(current.id(), id)) {
      return current;
    }
    for (KeyEntry entry : retired()) {
      if (MessageDigest.isEqual(entry.id(), id)) {
        return entry;
      }
    }
    return null;
  }

  SecretKeySpec legacyKey() {
    if (legacyKey == null) {
      throw new CredentialCipher.CredentialException(CANNOT_DECRYPT);
    }
    byte[] bytes;
    try {
      bytes = Base64.getDecoder().decode(legacyKey);
    } catch (IllegalArgumentException e) {
      throw new CredentialCipher.CredentialException(CANNOT_DECRYPT);
    }
    if (bytes.length != LEGACY_KEY_BYTES) {
      throw new CredentialCipher.CredentialException(CANNOT_DECRYPT);
    }
    return new SecretKeySpec(bytes, "AES");
  }

  private static KeyEntry load(Path file) {
    byte[] derived;
    try {
      derived = MasterKey.derive(file);
    } catch (MasterKey.Missing e) {
      throw new CredentialCipher.CredentialException(NOT_CONFIGURED);
    } catch (MasterKey.MasterKeyException e) {
      // The reason names the file, so it is logged and not returned to the caller.
      LOG.warn(e.getMessage());
      throw new CredentialCipher.CredentialException(INVALID_KEY);
    }
    try {
      return new KeyEntry(keyId(derived), new SecretKeySpec(derived, "AES"));
    } finally {
      Arrays.fill(derived, (byte) 0);
    }
  }
}
