/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.nio.charset.StandardCharsets;

/** The {@link BuildLog} the executor writes to on the agent; every line goes to the uploader. */
final class AgentLog implements BuildLog {
  private final AgentLogUploader uploader;

  AgentLog(AgentLogUploader uploader) {
    this.uploader = uploader;
  }

  @Override
  public void append(byte[] bytes, int off, int len) {
    uploader.append(bytes, off, len);
  }

  @Override
  public void line(String text) {
    byte[] bytes = (text + "\n").getBytes(StandardCharsets.UTF_8);
    append(bytes, 0, bytes.length);
  }

  @Override
  public void mask(java.util.Collection<String> values) {
    // Remote builds do not receive project secrets; the executor rejects a workflow that asks
    // for them before any output is written.
  }

  @Override
  public void endOutput() {
    // Nothing is masked on the agent for remote builds.
  }

  @Override
  public void close() {
    uploader.flush();
  }

  @Override
  public Throwable failure() {
    return uploader.failure();
  }
}
