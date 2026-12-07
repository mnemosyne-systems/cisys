/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class FailureReasonsTest {
  @Test
  void keepsTheServerOwnedReasonsThatAreSafeToPublish() {
    for (String reason :
        new String[] {
          "Builder lease expired",
          "Build exceeded its deadline",
          "Builder restarted",
          "Builder revoked",
          "Builder revoked after cancellation",
          "Source archive expired"
        }) {
      assertEquals(reason, FailureReasons.publicReason(reason));
    }
  }

  @Test
  void reducesTheSourceArchiveDetailsToTheirSafePrefix() {
    assertEquals(
        "Could not prepare the source archive",
        FailureReasons.publicReason(
            "Could not prepare the source archive: a secret is present in .env"));
  }

  @Test
  void hidesTheAgentExceptionMessage() {
    assertEquals(
        "The remote builder could not run the build",
        FailureReasons.publicReason(
            "The agent could not run the build (IOException): /home/builder/private/repo"));
  }

  @Test
  void hidesUnknownMessagesThatCouldCarryHostDetails() {
    assertEquals("The build failed", FailureReasons.publicReason("worker crashed"));
    assertEquals("The build failed", FailureReasons.publicReason("/var/lib/cisys/secret"));
  }

  @Test
  void leavesAnAbsentReasonAbsent() {
    assertNull(FailureReasons.publicReason(null));
    assertNull(FailureReasons.publicReason(""));
    assertNull(FailureReasons.publicReason("  "));
  }
}
