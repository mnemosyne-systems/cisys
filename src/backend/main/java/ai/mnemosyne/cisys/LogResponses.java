/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

/** The response shape shared by the authenticated and public build-log endpoints. */
final class LogResponses {
  private LogResponses() {}

  /**
   * Streams the resolved range as plain text. The headers let a client continue from the end of
   * this response without downloading the whole log again.
   */
  static Response stream(BuildLogs logs, long buildId, long size, BuildLogs.Range range) {
    return response(
        out -> logs.streamTo(buildId, out, range.offset(), range.length()), size, range);
  }

  /** Streams an individual job's log range with the same headers as {@link #stream}. */
  static Response streamJob(BuildLogs logs, long jobId, long size, BuildLogs.Range range) {
    return response(
        out -> logs.streamJobTo(jobId, out, range.offset(), range.length()), size, range);
  }

  private static Response response(StreamingOutput body, long size, BuildLogs.Range range) {
    return Response.ok(body)
        .type("text/plain; charset=UTF-8")
        .header("X-Log-Size", size)
        .header("X-Log-Offset", range.offset())
        .header("X-Log-Length", range.length())
        .build();
  }
}
