/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MasterKeyTest {
  private static final String KEY = "correct horse battery staple";

  @TempDir Path home;

  private Path file() {
    return home.resolve(".cisys").resolve("master.key");
  }

  /** Writes a file by hand, as pgmoneta-admin would, with the given modes. */
  private Path write(String dirMode, String fileMode, String... lines) throws IOException {
    Path file = file();
    Files.createDirectories(file.getParent());
    Files.writeString(file, String.join("\n", lines) + "\n");
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(fileMode));
    Files.setPosixFilePermissions(file.getParent(), PosixFilePermissions.fromString(dirMode));
    return file;
  }

  private static String b64(byte[] bytes) {
    return Base64.getEncoder().encodeToString(bytes);
  }

  private static String b64(String text) {
    return b64(text.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void pbkdf2MatchesTheRfc7914Vector() {
    byte[] expected =
        HexFormat.of()
            .parseHex(
                "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc"
                    + "49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783");
    assertArrayEquals(
        expected, MasterKey.pbkdf2("passwd", "salt".getBytes(StandardCharsets.UTF_8), 1, 64));
  }

  @Test
  void createWritesTheKeyAndARandomSaltWithPrivateModes() throws IOException {
    Path file = file();
    MasterKey.create(file, KEY);

    assertEquals(
        "rwx------",
        PosixFilePermissions.toString(Files.getPosixFilePermissions(home.resolve(".cisys"))));
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    List<String> lines = Files.readAllLines(file);
    assertEquals(2, lines.size());
    assertEquals(KEY, new String(Base64.getDecoder().decode(lines.get(0)), StandardCharsets.UTF_8));
    byte[] salt = Base64.getDecoder().decode(lines.get(1));
    assertEquals(MasterKey.SALT_BYTES, salt.length);

    byte[] derived = MasterKey.derive(file);
    assertEquals(MasterKey.KEY_BYTES, derived.length);
    assertArrayEquals(
        MasterKey.pbkdf2(KEY, salt, MasterKey.ITERATIONS, MasterKey.KEY_BYTES), derived);
  }

  @Test
  void createNeverReplacesAnExistingFile() throws IOException {
    Path file = file();
    MasterKey.create(file, KEY);
    String before = Files.readString(file);
    assertThrows(FileAlreadyExistsException.class, () -> MasterKey.create(file, "another-key"));
    assertEquals(before, Files.readString(file));
  }

  @Test
  void createLeavesNoTemporaryFile() throws IOException {
    Path file = file();
    MasterKey.create(file, KEY);
    try (Stream<Path> files = Files.list(file.getParent())) {
      assertEquals(List.of(file.getFileName()), files.map(Path::getFileName).toList());
    }
  }

  @Test
  void createSucceedsAfterAnInterruptedRun() throws IOException {
    Path file = file();
    Files.createDirectories(
        file.getParent(),
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    Files.writeString(file.getParent().resolve(".master.key.1.tmp"), "partial");
    MasterKey.create(file, KEY);
    assertEquals(32, MasterKey.derive(file).length);
  }

  @Test
  void createRejectsAShortKeyWithoutWritingAFile() {
    assertThrows(IllegalArgumentException.class, () -> MasterKey.create(file(), "short"));
    assertFalse(Files.exists(file()));
  }

  @Test
  void createRefusesADirectoryOthersCanRead() throws IOException {
    Files.createDirectories(file().getParent());
    Files.setPosixFilePermissions(file().getParent(), PosixFilePermissions.fromString("rwxr-x---"));
    assertThrows(MasterKey.MasterKeyException.class, () -> MasterKey.create(file(), KEY));
    assertFalse(Files.exists(file()));
  }

  @Test
  void deriveRefusesAFileGroupOrOthersCanAccess() throws IOException {
    for (String mode : List.of("rw-r-----", "rw----r--", "rw-----w-", "rw---x---")) {
      Path file = write("rwx------", mode, b64(KEY), b64(new byte[16]));
      MasterKey.MasterKeyException failure =
          assertThrows(MasterKey.MasterKeyException.class, () -> MasterKey.derive(file), mode);
      assertTrue(failure.getMessage().contains("group or others"), mode);
      assertFalse(failure.getMessage().contains(KEY));
    }
  }

  @Test
  void deriveRefusesADirectoryGroupOrOthersCanAccess() throws IOException {
    for (String mode : List.of("rwxr-x---", "rwx--x--x", "rwx---rwx")) {
      Path file = write(mode, "rw-------", b64(KEY), b64(new byte[16]));
      MasterKey.MasterKeyException failure =
          assertThrows(MasterKey.MasterKeyException.class, () -> MasterKey.derive(file), mode);
      assertTrue(failure.getMessage().contains("group or others"), mode);
    }
  }

  @Test
  void deriveReportsAMissingFileOrDirectory() throws IOException {
    assertThrows(MasterKey.Missing.class, () -> MasterKey.derive(file()));
    Files.createDirectories(file().getParent());
    Files.setPosixFilePermissions(file().getParent(), PosixFilePermissions.fromString("rwx------"));
    assertThrows(MasterKey.Missing.class, () -> MasterKey.derive(file()));
  }

  @Test
  void deriveRejectsInvalidContent() throws IOException {
    List<String[]> invalid =
        List.of(
            new String[] {b64(KEY)},
            new String[] {"not base64!", b64(new byte[16])},
            new String[] {b64(KEY), "not base64!"},
            new String[] {b64(KEY), b64(new byte[8])},
            new String[] {b64("short"), b64(new byte[16])},
            new String[] {
              b64(new byte[] {(byte) 0xff, (byte) 0xfe, 1, 2, 3, 4, 5, 6, 7}), b64(new byte[16])
            });
    for (String[] lines : invalid) {
      Files.deleteIfExists(file());
      Path file = write("rwx------", "rw-------", lines);
      MasterKey.MasterKeyException failure =
          assertThrows(MasterKey.MasterKeyException.class, () -> MasterKey.derive(file));
      assertFalse(failure instanceof MasterKey.Missing);
    }
  }

  @Test
  void generateMakesALongRandomKey() {
    String first = MasterKey.generate();
    assertEquals(MasterKey.GENERATED_CHARS, first.length());
    assertTrue(first.matches("[A-Za-z0-9_-]+"));
    assertNotEquals(first, MasterKey.generate());
    MasterKey.checkKey(first);
  }
}
