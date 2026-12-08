/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

/**
 * Reads the builder credential from a file. The file must not be readable or writable by group or
 * others: the agent refuses to start instead of using a credential any local user could steal.
 */
final class AgentCredentials {
  private AgentCredentials() {}

  static String load(Path file) throws IOException {
    if (file == null || !Files.isRegularFile(file)) {
      throw new IOException("The credential file is missing: " + file);
    }
    Set<PosixFilePermission> permissions;
    try {
      permissions = Files.getPosixFilePermissions(file);
    } catch (UnsupportedOperationException e) {
      permissions = Set.of();
    }
    for (PosixFilePermission permission : permissions) {
      boolean sensitive =
          permission == PosixFilePermission.GROUP_READ
              || permission == PosixFilePermission.GROUP_WRITE
              || permission == PosixFilePermission.GROUP_EXECUTE
              || permission == PosixFilePermission.OTHERS_READ
              || permission == PosixFilePermission.OTHERS_WRITE
              || permission == PosixFilePermission.OTHERS_EXECUTE;
      if (sensitive) {
        throw new IOException(
            "The credential file must not be group- or world-accessible: " + file);
      }
    }
    String token = Files.readString(file).strip();
    if (token.isEmpty()) {
      throw new IOException("The credential file is empty: " + file);
    }
    return token;
  }
}
