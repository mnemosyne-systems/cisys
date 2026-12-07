/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentCredentialsTest {
  @TempDir Path temp;

  @Test
  void aMode600FileIsAccepted() throws Exception {
    Path file = temp.resolve("credential");
    Files.writeString(file, "secret-token\n");
    Files.setPosixFilePermissions(
        file, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
    assertEquals("secret-token", AgentCredentials.load(file));
  }

  @Test
  void aGroupOrWorldReadableFileIsRefused() throws Exception {
    Path file = temp.resolve("credential");
    Files.writeString(file, "secret-token\n");
    Files.setPosixFilePermissions(
        file,
        Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.GROUP_READ));
    assertThrows(java.io.IOException.class, () -> AgentCredentials.load(file));
  }

  @Test
  void aMissingOrEmptyFileIsRefused() throws Exception {
    assertThrows(java.io.IOException.class, () -> AgentCredentials.load(temp.resolve("missing")));
    Path empty = temp.resolve("empty");
    Files.writeString(empty, "   ");
    Files.setPosixFilePermissions(
        empty, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
    assertThrows(java.io.IOException.class, () -> AgentCredentials.load(empty));
  }

  @Test
  void theLoadedTokenIsTrimmed() throws Exception {
    Path file = temp.resolve("credential");
    Files.writeString(file, "  token-value \n");
    Files.setPosixFilePermissions(
        file, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
    assertEquals("token-value", AgentCredentials.load(file));
    assertTrue(Files.size(file) > 0);
  }
}
