/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.util.Set;

/**
 * Turns a stored failure reason into the version a public project page may show. Server-owned
 * reasons are already safe; a source-archive failure keeps only its stable prefix, and an agent
 * exception becomes a generic remote-builder message so host paths and other builder-local details
 * never reach anonymous callers. Signed-in readers keep the stored reason.
 */
final class FailureReasons {
  static final String REMOTE_FAILED = "The remote builder could not run the build";
  static final String UNKNOWN = "The build failed";
  private static final String SOURCE_ARCHIVE = "Could not prepare the source archive";

  private static final Set<String> SAFE =
      Set.of(
          BuildOwnership.LEASE_EXPIRED,
          BuildOwnership.DEADLINE_EXCEEDED,
          BuilderControlPlane.RESTARTED,
          "Builder revoked",
          "Builder revoked after cancellation",
          "Source archive expired");

  private FailureReasons() {}

  static String publicReason(String reason) {
    if (reason == null || reason.isBlank()) {
      return null;
    }
    String value = reason.strip();
    if (SAFE.contains(value)) {
      return value;
    }
    if (value.startsWith(SOURCE_ARCHIVE)) {
      return SOURCE_ARCHIVE;
    }
    if (value.startsWith("The agent could not run the build")) {
      return REMOTE_FAILED;
    }
    return UNKNOWN;
  }
}
