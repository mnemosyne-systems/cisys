/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/**
 * The server protocol as the agent sees it. The real implementation speaks HTTP; tests supply a
 * fake. Keeping this an interface means the loop has no HTTP, CDI or database dependency.
 */
interface AgentTransport {
  /** One build the server handed out. */
  record Job(
      long buildId,
      String branch,
      String revision,
      int checkoutMib,
      int checkoutFiles,
      int memoryMib,
      int cpus,
      int pids,
      long timeoutSeconds,
      long logMaxBytes,
      long logOffset,
      List<Integer> networkPorts,
      List<String> allowlist,
      List<String> allowedImages,
      Instant deadline) {}

  /** Jobs to run and builds to stop. */
  record ClaimResult(List<Job> jobs, List<Long> kill) {}

  record Lease(boolean cancelRequested, Instant deadline) {}

  /** The builder status and the identifier the server uses for this credential. */
  record Heartbeat(long builderId, String status, Instant serverTime, long leaseSeconds) {}

  record Source(long size, String sha256, int entries, String revision) {}

  ClaimResult claim(String session, int slots, List<Long> running) throws Exception;

  Heartbeat heartbeat(String session, int slots, List<Long> running) throws Exception;

  Source downloadSource(long buildId, Path target) throws Exception;

  void started(long buildId, String session) throws Exception;

  Lease lease(long buildId, String session) throws Exception;

  void complete(
      long buildId,
      String session,
      String status,
      Integer exitCode,
      String imageDigest,
      boolean logTruncated,
      String failureReason,
      long logBytes,
      String revision,
      String workflow,
      String image,
      String dockerfile)
      throws Exception;

  /**
   * Uploads one log chunk. Throws {@link Gap} with the server's expected offset, {@link Retry} with
   * the Retry-After seconds, or {@link TooLarge} for a rejected chunk.
   */
  long uploadLog(long buildId, String session, long offset, String sha256, byte[] data)
      throws Exception;

  /** What the server stored from an artifact upload, and the notes it logged. */
  record Artifacts(int files, long bytes, boolean truncated, java.util.List<String> notes) {}

  Artifacts uploadArtifacts(
      long buildId, String session, java.nio.file.Path archive, List<Workflow.Artifact> artifacts)
      throws Exception;

  /** The chunk does not start where the server expects it. */
  class Gap extends RuntimeException {
    final long expectedOffset;

    Gap(long expectedOffset) {
      this.expectedOffset = expectedOffset;
    }
  }

  /** The server asked the agent to slow down. */
  class Retry extends RuntimeException {
    final long seconds;

    Retry(long seconds) {
      this.seconds = seconds;
    }
  }

  /** The server refused the chunk size. */
  class TooLarge extends RuntimeException {}

  /** A 401/403/404/409: the build or session is gone, so stop and kill the container. */
  class Fatal extends RuntimeException {
    final int status;

    Fatal(int status, String message) {
      super(message);
      this.status = status;
    }
  }

  /** A 5xx or network failure: retry until the lease deadline. */
  class Retryable extends RuntimeException {
    Retryable(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
