/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

/**
 * Extracts the server's source archive. The input is untrusted: the repository can contain any
 * entry names, links and declared sizes, so every entry is checked before it touches the
 * filesystem. The archive is hashed and its announced size verified before the first entry is read;
 * extraction goes to a fresh temporary directory and is renamed into place only after the whole
 * tree has been validated. Any violation deletes the partial tree.
 *
 * <p>This class deliberately has no Quarkus, CDI or server imports so it can move to {@code
 * cisys-build-core}. commons-compress is used only as a tar reader; all path, link and limit checks
 * are ours.
 */
final class SourceExtractor {
  private SourceExtractor() {}

  /** Hard bounds for one extraction. */
  record Limits(
      int maxEntries,
      long maxTotalBytes,
      long maxFileBytes,
      int maxPathLength,
      int maxDepth,
      long maxCompressionRatio) {
    static Limits fromCheckout(int maxMib, int maxFiles) {
      long bytes = (long) maxMib * 1024 * 1024;
      return new Limits(maxFiles, bytes, bytes, 1024, 64, 100);
    }
  }

  /** A rejected archive. The message is safe to show to an operator. */
  static final class ExtractionException extends RuntimeException {
    ExtractionException(String message) {
      super(message);
    }

    ExtractionException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * Verifies the announced size and SHA-256, then extracts {@code tar} into {@code target}. The
   * target must not exist; the completed tree is moved there atomically.
   */
  static void extract(
      Path tar, long expectedSize, String expectedSha256, Limits limits, Path target) {
    if (expectedSha256 == null || expectedSha256.length() != 64) {
      throw new ExtractionException("The archive checksum is missing");
    }
    try {
      if (!Files.isRegularFile(tar, LinkOption.NOFOLLOW_LINKS)) {
        throw new ExtractionException("The source archive is missing");
      }
      if (Files.size(tar) != expectedSize) {
        throw new ExtractionException("The source archive size does not match the manifest");
      }
      if (!expectedSha256.equalsIgnoreCase(sha256(tar))) {
        throw new ExtractionException("The source archive checksum does not match the manifest");
      }
    } catch (IOException e) {
      throw new ExtractionException("The source archive could not be verified", e);
    }
    Path parent = target.toAbsolutePath().getParent();
    if (parent == null) {
      throw new ExtractionException("The extraction target has no parent directory");
    }
    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
      throw new ExtractionException("The extraction target already exists");
    }
    Path work;
    try {
      Files.createDirectories(parent);
      work = Files.createTempDirectory(parent, target.getFileName() + ".partial-");
    } catch (IOException e) {
      throw new ExtractionException("Could not create the extraction directory", e);
    }
    try {
      extractVerified(tar, limits, work);
      verifyLinksStayInside(work);
      try {
        Files.move(work, target, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        throw new ExtractionException("Could not move the extracted source into place", e);
      }
    } catch (RuntimeException | IOException e) {
      deleteTree(work);
      if (e instanceof ExtractionException extraction) {
        throw extraction;
      }
      throw new ExtractionException("The source archive could not be extracted", e);
    }
  }

  private static void extractVerified(Path tar, Limits limits, Path root) throws IOException {
    Set<String> exact = new HashSet<>();
    Set<String> folded = new HashSet<>();
    long[] total = {0};
    long[] declared = {0};
    long archiveSize = Files.size(tar);
    try (InputStream raw = Files.newInputStream(tar);
        TarArchiveInputStream in = new TarArchiveInputStream(raw)) {
      if (limits.maxEntries() < 1 || limits.maxFileBytes() < 1 || limits.maxTotalBytes() < 1) {
        throw new ExtractionException("The extraction limits are invalid");
      }
      TarArchiveEntry entry;
      while ((entry = in.getNextEntry()) != null) {
        if (limits.maxEntries() > 0 && exact.size() >= limits.maxEntries()) {
          throw new ExtractionException("The source archive has too many entries");
        }
        String name = safeName(entry.getName(), entry.isDirectory(), limits);
        String key = Normalizer.normalize(name, Normalizer.Form.NFC);
        String fold = key.toLowerCase(Locale.ROOT);
        if (!exact.add(key)) {
          throw new ExtractionException("The source archive lists " + shown(name) + " twice");
        }
        if (!folded.add(fold)) {
          throw new ExtractionException(
              "The source archive has names that collide when case is folded: " + shown(name));
        }
        if (entry.isSymbolicLink()) {
          extractSymlink(entry, name, root, limits);
          continue;
        }
        if (entry.isLink()) {
          throw new ExtractionException("Hard links are not allowed: " + shown(name));
        }
        if (entry.isCharacterDevice() || entry.isBlockDevice() || entry.isFIFO()) {
          throw new ExtractionException("Device and FIFO entries are not allowed: " + shown(name));
        }
        if (entry.isDirectory()) {
          Path dir = resolveInside(root, name);
          ensureParents(root, dir);
          if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(dir)) {
            throw new ExtractionException("A path is both a file and a directory: " + shown(name));
          }
          Files.createDirectories(dir);
          applyMode(dir, entry.getMode(), true);
          continue;
        }
        if (!entry.isFile()) {
          throw new ExtractionException("Unsupported archive entry: " + shown(name));
        }
        long size = entry.getSize();
        if (size < 0) {
          throw new ExtractionException("The archive entry has no size: " + shown(name));
        }
        if (size > limits.maxFileBytes()) {
          throw new ExtractionException("An archive entry is too large: " + shown(name));
        }
        declared[0] += size;
        if (declared[0] > limits.maxTotalBytes()) {
          throw new ExtractionException("The source archive expands beyond the size limit");
        }
        if (archiveSize > 0 && declared[0] > archiveSize * limits.maxCompressionRatio()) {
          throw new ExtractionException("The source archive expands beyond the compression limit");
        }
        if (total[0] + size > limits.maxTotalBytes()) {
          throw new ExtractionException("The source archive expands beyond the size limit");
        }
        Path file = resolveInside(root, name);
        ensureParents(root, file);
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
          throw new ExtractionException("The source archive reuses a path: " + shown(name));
        }
        copyEntry(in, file, size);
        total[0] += size;
        applyMode(file, entry.getMode(), false);
      }
    } catch (ExtractionException e) {
      throw e;
    } catch (IOException e) {
      throw new ExtractionException("The source archive is damaged or truncated", e);
    }
  }

  private static void extractSymlink(TarArchiveEntry entry, String name, Path root, Limits limits)
      throws IOException {
    String link = entry.getLinkName();
    if (!safeLink(link, limits)) {
      throw new ExtractionException("A symbolic link escapes the archive root: " + shown(name));
    }
    Path linkPath = resolveInside(root, name);
    ensureParents(root, linkPath);
    if (Files.exists(linkPath, LinkOption.NOFOLLOW_LINKS)) {
      throw new ExtractionException("The source archive reuses a path: " + shown(name));
    }
    Path target = linkPath.getParent().resolve(link).normalize();
    if (!target.startsWith(root.normalize())) {
      throw new ExtractionException("A symbolic link escapes the archive root: " + shown(name));
    }
    Files.createSymbolicLink(linkPath, Path.of(link));
  }

  private static void copyEntry(InputStream in, Path file, long size) throws IOException {
    Files.createFile(file);
    try (OutputStream out = Files.newOutputStream(file)) {
      byte[] buffer = new byte[64 * 1024];
      long left = size;
      while (left > 0) {
        int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
        if (read < 0) {
          throw new ExtractionException("The source archive ends inside a file");
        }
        out.write(buffer, 0, read);
        left -= read;
      }
    }
  }

  /** Creates every parent below {@code root}, refusing to pass through any existing symlink. */
  private static void ensureParents(Path root, Path path) throws IOException {
    Path parent = path.getParent();
    if (parent == null || parent.equals(root)) {
      return;
    }
    Path relative = root.relativize(parent);
    Path current = root;
    for (Path segment : relative) {
      current = current.resolve(segment);
      if (Files.isSymbolicLink(current)) {
        throw new ExtractionException("The archive writes through a symbolic link");
      }
      if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(current)) {
        throw new ExtractionException("A parent path is not a directory");
      }
      Files.createDirectories(current);
    }
  }

  private static String safeName(String raw, boolean directory, Limits limits) {
    if (raw == null || raw.isEmpty() || raw.indexOf('\0') >= 0 || raw.indexOf('\\') >= 0) {
      throw new ExtractionException("The archive contains an invalid path");
    }
    String name = raw;
    if (directory && name.endsWith("/")) {
      name = name.substring(0, name.length() - 1);
    }
    if (name.isEmpty() || name.startsWith("/") || name.matches("^[A-Za-z]:.*")) {
      throw new ExtractionException("The archive contains an absolute path");
    }
    if (name.length() > limits.maxPathLength()) {
      throw new ExtractionException("The archive contains a path that is too long");
    }
    String[] segments = name.split("/", -1);
    if (segments.length > limits.maxDepth()) {
      throw new ExtractionException("The archive contains a path that is too deep");
    }
    for (String segment : segments) {
      if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
        throw new ExtractionException("The archive contains a path that escapes the root");
      }
    }
    return name;
  }

  private static boolean safeLink(String link, Limits limits) {
    if (link == null
        || link.isEmpty()
        || link.indexOf('\0') >= 0
        || link.indexOf('\\') >= 0
        || link.startsWith("/")
        || link.matches("^[A-Za-z]:.*")
        || link.length() > limits.maxPathLength()) {
      return false;
    }
    String[] segments = link.split("/", -1);
    if (segments.length > limits.maxDepth()) {
      return false;
    }
    for (String segment : segments) {
      if (segment.equals("..")) {
        return false;
      }
    }
    return true;
  }

  private static Path resolveInside(Path root, String name) {
    Path resolved = root.resolve(name).normalize();
    if (!resolved.startsWith(root.normalize()) || resolved.equals(root)) {
      throw new ExtractionException("The archive path escapes the extraction root");
    }
    return resolved;
  }

  /** Confirms every symlink still points inside the tree, after all entries exist. */
  private static void verifyLinksStayInside(Path root) throws IOException {
    Path normalizedRoot = root.toRealPath();
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
              throws IOException {
            if (Files.isSymbolicLink(file)) {
              try {
                Path real = file.toRealPath();
                if (!real.startsWith(normalizedRoot)) {
                  throw new ExtractionException("A symbolic link escapes the archive root");
                }
              } catch (java.nio.file.NoSuchFileException dangling) {
                // A dangling link is allowed only when its lexical target stays inside the tree.
                Path target =
                    file.getParent()
                        .resolve(Files.readSymbolicLink(file))
                        .normalize()
                        .toAbsolutePath();
                if (!target.startsWith(normalizedRoot)) {
                  throw new ExtractionException("A symbolic link escapes the archive root");
                }
              }
            }
            return FileVisitResult.CONTINUE;
          }
        });
  }

  private static void applyMode(Path path, int mode, boolean directory) throws IOException {
    int permissions = mode & 0777;
    if (permissions == 0) {
      permissions = directory ? 0755 : 0644;
    }
    Set<PosixFilePermission> perms = EnumSet.noneOf(PosixFilePermission.class);
    if ((permissions & 0400) != 0) {
      perms.add(PosixFilePermission.OWNER_READ);
    }
    if ((permissions & 0200) != 0) {
      perms.add(PosixFilePermission.OWNER_WRITE);
    }
    if ((permissions & 0100) != 0) {
      perms.add(PosixFilePermission.OWNER_EXECUTE);
    }
    if ((permissions & 0040) != 0) {
      perms.add(PosixFilePermission.GROUP_READ);
    }
    if ((permissions & 0020) != 0) {
      perms.add(PosixFilePermission.GROUP_WRITE);
    }
    if ((permissions & 0010) != 0) {
      perms.add(PosixFilePermission.GROUP_EXECUTE);
    }
    if ((permissions & 0004) != 0) {
      perms.add(PosixFilePermission.OTHERS_READ);
    }
    if ((permissions & 0002) != 0) {
      perms.add(PosixFilePermission.OTHERS_WRITE);
    }
    if ((permissions & 0001) != 0) {
      perms.add(PosixFilePermission.OTHERS_EXECUTE);
    }
    try {
      Files.setPosixFilePermissions(path, perms);
    } catch (UnsupportedOperationException e) {
      // A non-POSIX filesystem keeps its default permissions.
    }
  }

  private static String sha256(Path file) throws IOException {
    try (InputStream in = Files.newInputStream(file)) {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] buffer = new byte[64 * 1024];
      int read;
      while ((read = in.read(buffer)) > 0) {
        digest.update(buffer, 0, read);
      }
      return java.util.HexFormat.of().formatHex(digest.digest());
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String shown(String value) {
    String safe = value.replaceAll("\\p{Cntrl}", "?");
    return safe.length() > 200 ? safe.substring(0, 200) + "..." : safe;
  }

  private static void deleteTree(Path path) {
    try {
      if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        try (var stream = Files.walk(path)) {
          for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
            Files.deleteIfExists(p);
          }
        }
      }
    } catch (IOException e) {
      // Best effort; the caller gets the original extraction error.
    }
  }

  /** Convenience for tests and callers that hash an archive already on disk. */
  static String checksum(Path tar) {
    try {
      return sha256(tar);
    } catch (IOException e) {
      throw new ExtractionException("The source archive could not be read", e);
    }
  }
}
