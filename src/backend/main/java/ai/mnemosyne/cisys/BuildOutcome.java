/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.time.Instant;

/** What one local build attempt produced, before it is stored. */
record BuildOutcome(
    Status status,
    String revision,
    Integer exitCode,
    String imageDigest,
    boolean logTruncated,
    Instant finishedAt) {
  enum Status {
    PASSED,
    FAILED,
    CANCELLED
  }
}
