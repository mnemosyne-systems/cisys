/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * The master key file, as pgmoneta keeps it: line 1 is the base64 master key and line 2 a base64
 * random salt. The AES key is derived with PBKDF2-HMAC-SHA256. The file and its directory must not
 * be accessible to group or others. Messages name the file but never contain the key.
 */
public final class MasterKey {
  static final int SALT_BYTES = 16;
  static final int ITERATIONS = 600_000;
  static final int KEY_BYTES = 32;
  static final int MIN_CHARS = 8;
  static final int MAX_BYTES = 8191;
  static final int GENERATED_CHARS = 64;
  private static final int MAX_FILE_BYTES = 16 * 1024;
  private static final String ALPHABET =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
  private static final Set<PosixFilePermission> GROUP_OR_OTHERS =
      EnumSet.of(
          PosixFilePermission.GROUP_READ,
          PosixFilePermission.GROUP_WRITE,
          PosixFilePermission.GROUP_EXECUTE,
          PosixFilePermission.OTHERS_READ,
          PosixFilePermission.OTHERS_WRITE,
          PosixFilePermission.OTHERS_EXECUTE);

  private MasterKey() {}

  /** {@code ~/.cisys/master.key}. */
  public static Path defaultPath() {
    return Path.of(System.getProperty("user.home"), ".cisys", "master.key");
  }

  /** Reads the file, checks it and its directory, and derives the 32-byte AES key. */
  public static byte[] derive(Path file) {
    checkPermissions(file);
    List<String> lines;
    try {
      if (Files.size(file) > MAX_FILE_BYTES) {
        throw new MasterKeyException(file + " is not a master key file");
      }
      lines = Files.readAllLines(file, StandardCharsets.UTF_8);
    } catch (NoSuchFileException e) {
      throw new Missing(file);
    } catch (IOException e) {
      throw new MasterKeyException(file + " cannot be read");
    }
    if (lines.size() < 2) {
      throw new MasterKeyException(file + " must hold the key and the salt");
    }
    byte[] keyBytes = decode(file, lines.get(0));
    byte[] salt = decode(file, lines.get(1));
    try {
      if (salt.length != SALT_BYTES) {
        throw new MasterKeyException(file + " has an invalid salt");
      }
      String key = utf8(file, keyBytes);
      checkKey(key);
      return pbkdf2(key, salt, ITERATIONS, KEY_BYTES);
    } catch (IllegalArgumentException e) {
      throw new MasterKeyException(file + " has an invalid key: " + e.getMessage());
    } finally {
      Arrays.fill(keyBytes, (byte) 0);
    }
  }

  /**
   * Creates the file with a new random salt. The directory is created with mode 0700 and the file
   * with 0600; an existing file is never replaced. The content is written and synced to a temporary
   * file in the same directory, then published with a hard link, so the file is either complete or
   * absent.
   */
  public static void create(Path file, String key) throws IOException {
    checkKey(key);
    byte[] salt = new byte[SALT_BYTES];
    new SecureRandom().nextBytes(salt);
    Base64.Encoder base64 = Base64.getEncoder();
    byte[] content =
        (base64.encodeToString(key.getBytes(StandardCharsets.UTF_8))
                + "\n"
                + base64.encodeToString(salt)
                + "\n")
            .getBytes(StandardCharsets.UTF_8);
    Path dir = file.toAbsolutePath().getParent();
    if (Files.notExists(dir)) {
      Files.createDirectories(
          dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }
    checkPrivate(dir, true);
    if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new FileAlreadyExistsException(file.toString());
    }
    Path temp =
        Files.createTempFile(
            dir,
            ".master.key.",
            ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    try {
      try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
        ByteBuffer buffer = ByteBuffer.wrap(content);
        while (buffer.hasRemaining()) {
          channel.write(buffer);
        }
        channel.force(true);
      }
      // Unlike a rename, a link fails when the file exists.
      Files.createLink(file, temp);
    } finally {
      Arrays.fill(content, (byte) 0);
      Files.deleteIfExists(temp);
    }
    syncDirectory(dir);
  }

  private static void syncDirectory(Path dir) {
    try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
      channel.force(true);
    } catch (IOException e) {
      // Not every platform can sync a directory; the file itself is already synced.
    }
  }

  /** A random key of {@link #GENERATED_CHARS} letters, digits, {@code -} and {@code _}. */
  public static String generate() {
    SecureRandom random = new SecureRandom();
    StringBuilder key = new StringBuilder(GENERATED_CHARS);
    for (int i = 0; i < GENERATED_CHARS; i++) {
      key.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
    }
    return key.toString();
  }

  /** Rejects a key that is too short or too long. */
  public static void checkKey(String key) {
    if (key == null || key.codePointCount(0, key.length()) < MIN_CHARS) {
      throw new IllegalArgumentException("it must be at least " + MIN_CHARS + " characters");
    }
    if (key.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
      throw new IllegalArgumentException("it must be at most " + MAX_BYTES + " bytes");
    }
  }

  static byte[] pbkdf2(String key, byte[] salt, int iterations, int bytes) {
    char[] chars = key.toCharArray();
    PBEKeySpec spec = new PBEKeySpec(chars, salt, iterations, bytes * 8);
    try {
      // SunJCE encodes the characters as UTF-8, so this matches pgmoneta's byte input.
      return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("PBKDF2WithHmacSHA256 is not available");
    } finally {
      spec.clearPassword();
      Arrays.fill(chars, '\0');
    }
  }

  private static void checkPermissions(Path file) {
    Path dir = file.toAbsolutePath().getParent();
    try {
      checkPrivate(dir, true);
      checkPrivate(file, false);
    } catch (NoSuchFileException e) {
      throw new Missing(file);
    } catch (IOException e) {
      throw new MasterKeyException(file + " cannot be read");
    }
  }

  private static void checkPrivate(Path path, boolean directory) throws IOException {
    PosixFileAttributes attributes;
    try {
      attributes = Files.readAttributes(path, PosixFileAttributes.class);
    } catch (UnsupportedOperationException e) {
      throw new MasterKeyException(path + " must be on a file system with POSIX permissions");
    }
    if (directory ? !attributes.isDirectory() : !attributes.isRegularFile()) {
      throw new MasterKeyException(path + " must be a " + (directory ? "directory" : "file"));
    }
    Set<PosixFilePermission> permissions = attributes.permissions();
    if (!permissions.contains(PosixFilePermission.OWNER_READ)) {
      throw new MasterKeyException(path + " must be readable by its owner");
    }
    if (permissions.stream().anyMatch(GROUP_OR_OTHERS::contains)) {
      throw new MasterKeyException(
          path
              + " must not be accessible to group or others (use mode "
              + (directory ? "0700" : "0600")
              + ")");
    }
  }

  private static byte[] decode(Path file, String line) {
    try {
      return Base64.getDecoder().decode(line.trim());
    } catch (IllegalArgumentException e) {
      throw new MasterKeyException(file + " is not valid base64");
    }
  }

  private static String utf8(Path file, byte[] bytes) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      throw new MasterKeyException(file + " has a key that is not UTF-8");
    }
  }

  /** The master key file is missing, unreadable or unsafe; the message names only the file. */
  public static class MasterKeyException extends RuntimeException {
    MasterKeyException(String message) {
      super(message);
    }
  }

  /** The master key file or its directory does not exist. */
  public static class Missing extends MasterKeyException {
    Missing(Path file) {
      super(file + " does not exist; create it with cisys-admin master-key");
    }
  }
}
