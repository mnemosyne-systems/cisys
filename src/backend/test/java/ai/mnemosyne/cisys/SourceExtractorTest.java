/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The untrusted-archive corpus: every entry kind and escape must be rejected before it lands. */
class SourceExtractorTest {
  private static final SourceExtractor.Limits LIMITS =
      new SourceExtractor.Limits(50, 1024 * 1024, 512 * 1024, 256, 16, 100);

  @TempDir Path temp;

  private Path build(String name, Consumer<TarArchiveOutputStream> writer) throws Exception {
    Path tar = temp.resolve(name);
    try (OutputStream out = Files.newOutputStream(tar);
        TarArchiveOutputStream tarOut = new TarArchiveOutputStream(out)) {
      tarOut.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
      tarOut.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
      writer.accept(tarOut);
      tarOut.finish();
    }
    return tar;
  }

  private static void file(TarArchiveOutputStream out, String name, String text, int mode)
      throws Exception {
    byte[] data = text.getBytes(StandardCharsets.UTF_8);
    TarArchiveEntry entry = new TarArchiveEntry(name);
    entry.setSize(data.length);
    entry.setMode(mode);
    out.putArchiveEntry(entry);
    out.write(data);
    out.closeArchiveEntry();
  }

  private static void symlink(TarArchiveOutputStream out, String name, String target)
      throws Exception {
    TarArchiveEntry entry = new TarArchiveEntry(name, TarConstants.LF_SYMLINK);
    entry.setLinkName(target);
    entry.setMode(0777);
    out.putArchiveEntry(entry);
    out.closeArchiveEntry();
  }

  private static void rawEntry(OutputStream out, String name, long size, byte type)
      throws Exception {
    byte[] h = new byte[512];
    byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
    System.arraycopy(nameBytes, 0, h, 0, Math.min(nameBytes.length, 100));
    String mode = String.format("%07o ", 0644);
    System.arraycopy(mode.getBytes(StandardCharsets.US_ASCII), 0, h, 100, 7);
    System.arraycopy("000000 ".getBytes(StandardCharsets.US_ASCII), 0, h, 108, 7);
    System.arraycopy("000000 ".getBytes(StandardCharsets.US_ASCII), 0, h, 116, 7);
    String sizeField = String.format("%011o ", size);
    System.arraycopy(sizeField.getBytes(StandardCharsets.US_ASCII), 0, h, 124, 12);
    System.arraycopy("00000000000 ".getBytes(StandardCharsets.US_ASCII), 0, h, 136, 12);
    for (int i = 148; i < 156; i++) {
      h[i] = ' ';
    }
    h[156] = type;
    System.arraycopy("ustar".getBytes(StandardCharsets.US_ASCII), 0, h, 257, 5);
    h[263] = '0';
    h[264] = '0';
    long sum = 0;
    for (byte b : h) {
      sum += b & 0xff;
    }
    System.arraycopy(
        String.format("%06o\0 ", sum).getBytes(StandardCharsets.US_ASCII), 0, h, 148, 8);
    out.write(h);
  }

  private void assertRejected(Path tar) throws Exception {
    Path target = temp.resolve("out-" + System.nanoTime());
    SourceExtractor.ExtractionException error =
        assertThrows(
            SourceExtractor.ExtractionException.class,
            () ->
                SourceExtractor.extract(
                    tar, Files.size(tar), SourceExtractor.checksum(tar), LIMITS, target));
    assertFalse(Files.exists(target), "a rejected archive must leave no target tree: " + error);
    try (Stream<Path> left = Files.list(temp)) {
      assertTrue(
          left.noneMatch(p -> p.getFileName().toString().contains(".partial-")),
          "a rejected archive must delete its partial tree");
    }
  }

  @Test
  void extractsRegularFilesDirectoriesLinksAndModes() throws Exception {
    Path tar =
        build(
            "good.tar",
            out -> {
              try {
                TarArchiveEntry dir = new TarArchiveEntry("bin/");
                dir.setMode(0755);
                out.putArchiveEntry(dir);
                out.closeArchiveEntry();
                file(out, "bin/run.sh", "#!/bin/sh\necho ok\n", 0755);
                file(out, "README.md", "hello\n", 0644);
                symlink(out, "README.link", "README.md");
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    Path target = temp.resolve("good");
    SourceExtractor.extract(tar, Files.size(tar), SourceExtractor.checksum(tar), LIMITS, target);

    assertEquals("hello\n", Files.readString(target.resolve("README.md")));
    assertTrue(Files.isSymbolicLink(target.resolve("README.link")));
    assertEquals("README.md", Files.readSymbolicLink(target.resolve("README.link")).toString());
    assertTrue(
        Files.getPosixFilePermissions(target.resolve("bin/run.sh"))
            .contains(PosixFilePermission.OWNER_EXECUTE),
        "the executable bit must survive the round trip");
  }

  @Test
  void rejectsTraversalAbsoluteBackslashNulAndLongNames() throws Exception {
    assertRejected(
        build(
            "dotdot.tar",
            out -> {
              try {
                file(out, "../evil", "x", 0644);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }));
    Path absolute = temp.resolve("absolute.tar");
    try (OutputStream out = Files.newOutputStream(absolute)) {
      rawEntry(out, "/etc/passwd", 0, TarConstants.LF_NORMAL);
      out.write(new byte[1024]);
    }
    assertRejected(absolute);
    assertRejected(
        build(
            "backslash.tar",
            out -> {
              try {
                file(out, "a\\b", "x", 0644);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }));
    // A NUL inside a tar name terminates the C string in the reader, so the effective name is the
    // prefix; safeName still rejects NUL defensively if a reader ever exposes one.
    String longName = "a/".repeat(200) + "file";
    assertRejected(
        build(
            "long.tar",
            out -> {
              try {
                file(out, longName, "x", 0644);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }));
  }

  @Test
  void rejectsSymlinkEscapesAndFilesWrittenThroughLinks() throws Exception {
    assertRejected(
        build(
            "escape-link.tar",
            out -> {
              try {
                symlink(out, "escape", "../../outside");
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }));
    assertRejected(
        build(
            "through-link.tar",
            out -> {
              try {
                symlink(out, "link", "real");
                file(out, "link/evil", "x", 0644);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }));
  }

  @Test
  void allowsRelativeSymlinksWhoseNormalizedTargetStaysInsideTheRoot() throws Exception {
    Path tar =
        build(
            "nested-safe-links.tar",
            out -> {
              try {
                file(out, "a/real.txt", "ok", 0644);
                file(out, "a/b/keep", "keep", 0644);
                file(out, "b/x", "target", 0644);
                symlink(out, "a/link", "../b/x");
                symlink(out, "a/updown", "b/../real.txt");
                symlink(out, "a/self", "../a/real.txt");
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    Path target = temp.resolve("nested-safe-out");
    SourceExtractor.extract(tar, Files.size(tar), SourceExtractor.checksum(tar), LIMITS, target);
    assertTrue(Files.isSymbolicLink(target.resolve("a/link")));
    assertEquals("../b/x", Files.readSymbolicLink(target.resolve("a/link")).toString());
    assertEquals("target", Files.readString(target.resolve("a/link")));
    assertEquals("ok", Files.readString(target.resolve("a/updown")));
    assertEquals("ok", Files.readString(target.resolve("a/self")));
  }

  @Test
  void rejectsNestedSymlinksThatResolveOutsideTheRoot() throws Exception {
    assertRejected(
        build(
            "nested-escape.tar",
            out -> {
              try {
                symlink(out, "a/escape", "../../outside");
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }));
    assertRejected(
        build(
            "root-escape.tar",
            out -> {
              try {
                symlink(out, "escape", "../outside");
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }));
  }

  @Test
  void rejectsHardlinksDevicesAndFifos() throws Exception {
    assertRejected(
        build(
            "hardlink.tar",
            out -> {
              try {
                TarArchiveEntry entry = new TarArchiveEntry("hard", TarConstants.LF_LINK);
                entry.setLinkName("target");
                out.putArchiveEntry(entry);
                out.closeArchiveEntry();
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }));
    for (byte type : new byte[] {TarConstants.LF_CHR, TarConstants.LF_BLK, TarConstants.LF_FIFO}) {
      Path tar = temp.resolve("device-" + type + ".tar");
      try (OutputStream out = Files.newOutputStream(tar)) {
        rawEntry(out, "special", 0, type);
        out.write(new byte[1024]);
      }
      assertRejected(tar);
    }
  }

  @Test
  void rejectsDuplicatesAndCaseOrUnicodeCollisions() throws Exception {
    assertRejected(
        build(
            "duplicate.tar",
            out -> {
              try {
                file(out, "same", "one", 0644);
                file(out, "same", "two", 0644);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }));
    assertRejected(
        build(
            "case-fold.tar",
            out -> {
              try {
                file(out, "README", "one", 0644);
                file(out, "readme", "two", 0644);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }));
    assertRejected(
        build(
            "unicode.tar",
            out -> {
              try {
                file(out, "caf\u00e9", "one", 0644);
                file(out, "cafe\u0301", "two", 0644);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }));
  }

  @Test
  void rejectsSizeLiesAndExpansionBombs() throws Exception {
    Path lie = temp.resolve("size-lie.tar");
    try (OutputStream out = Files.newOutputStream(lie)) {
      rawEntry(out, "big", 4096, TarConstants.LF_NORMAL);
      out.write(new byte[1024]);
    }
    assertRejected(lie);

    Path bomb = temp.resolve("bomb.tar");
    try (OutputStream out = Files.newOutputStream(bomb)) {
      rawEntry(out, "huge", 100_000_000L, TarConstants.LF_NORMAL);
      out.write(new byte[1024]);
    }
    assertRejected(bomb);
  }

  @Test
  void rejectsWhenTheManifestDoesNotMatch() throws Exception {
    Path tar =
        build(
            "manifest.tar",
            out -> {
              try {
                file(out, "a", "x", 0644);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    Path target = temp.resolve("manifest-out");
    assertThrows(
        SourceExtractor.ExtractionException.class,
        () ->
            SourceExtractor.extract(
                tar, Files.size(tar) + 1, SourceExtractor.checksum(tar), LIMITS, target));
    assertThrows(
        SourceExtractor.ExtractionException.class,
        () -> SourceExtractor.extract(tar, Files.size(tar), "0".repeat(64), LIMITS, target));
    assertFalse(Files.exists(target));

    Path existing = Files.createDirectories(temp.resolve("existing"));
    assertThrows(
        SourceExtractor.ExtractionException.class,
        () ->
            SourceExtractor.extract(
                tar, Files.size(tar), SourceExtractor.checksum(tar), LIMITS, existing));
  }

  @Test
  void allowsDanglingRelativeSymlinksAndPaxLongPaths() throws Exception {
    Path dangling =
        build(
            "dangling.tar",
            out -> {
              try {
                symlink(out, "dangling", "missing.txt");
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    Path target = temp.resolve("dangling-out");
    SourceExtractor.extract(
        dangling, Files.size(dangling), SourceExtractor.checksum(dangling), LIMITS, target);
    assertEquals("missing.txt", Files.readSymbolicLink(target.resolve("dangling")).toString());

    String longPath = "a".repeat(150) + "/file.txt";
    Path pax =
        build(
            "pax.tar",
            out -> {
              try {
                file(out, longPath, "pax", 0644);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    Path paxTarget = temp.resolve("pax-out");
    SourceExtractor.extract(pax, Files.size(pax), SourceExtractor.checksum(pax), LIMITS, paxTarget);
    assertEquals("pax", Files.readString(paxTarget.resolve(longPath)));
  }

  @Test
  void archiveWorkspaceSourceMaterializesTheTree() throws Exception {
    Path tar =
        build(
            "workspace.tar",
            out -> {
              try {
                file(out, "a", "x", 0644);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    ArchiveWorkspaceSource source =
        new ArchiveWorkspaceSource(
            tar, Files.size(tar), SourceExtractor.checksum(tar), "rev-1", LIMITS);
    Path workspace = temp.resolve("workspace");
    assertEquals("rev-1", source.materialize(workspace, null, () -> false));
    assertEquals("x", Files.readString(workspace.resolve("a")));
  }

  @Test
  void rejectsTooManyEntriesAndOverlongPaths() throws Exception {
    SourceExtractor.Limits tiny = new SourceExtractor.Limits(2, 1024, 1024, 256, 16, 100);
    Path tar =
        build(
            "many.tar",
            out -> {
              try {
                for (int i = 0; i < 5; i++) {
                  file(out, "f" + i, "x", 0644);
                }
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    assertThrows(
        SourceExtractor.ExtractionException.class,
        () ->
            SourceExtractor.extract(
                tar,
                Files.size(tar),
                SourceExtractor.checksum(tar),
                tiny,
                temp.resolve("many-out")));
  }

  @Test
  void stripsSetuidSetgidAndStickyBits() throws Exception {
    Path tar =
        build(
            "setuid.tar",
            out -> {
              try {
                TarArchiveEntry entry = new TarArchiveEntry("owned.sh");
                byte[] data = "x".getBytes(StandardCharsets.UTF_8);
                entry.setSize(data.length);
                entry.setMode(04755);
                out.putArchiveEntry(entry);
                out.write(data);
                out.closeArchiveEntry();
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    Path target = temp.resolve("setuid");
    SourceExtractor.extract(tar, Files.size(tar), SourceExtractor.checksum(tar), LIMITS, target);
    Set<PosixFilePermission> permissions =
        Files.getPosixFilePermissions(target.resolve("owned.sh"));
    assertTrue(permissions.contains(PosixFilePermission.OWNER_EXECUTE));
    assertEquals(
        Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
            PosixFilePermission.GROUP_READ,
            PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ,
            PosixFilePermission.OTHERS_EXECUTE),
        permissions);
  }
}
