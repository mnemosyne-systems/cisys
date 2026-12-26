/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.util.concurrent.TimeUnit;

/**
 * The agent's cancellation state for one build. A real cancel request sends SIGTERM, waits the
 * grace period and then SIGKILLs the container command; {@link #confirmCancelled()} returns only
 * whether such a request actually arrived, so an ordinary failure stays FAILED.
 */
final class AgentCancellation implements BuildCancellation {
  private final long graceSeconds;
  private volatile Process process;
  private volatile boolean cancelled;
  private volatile long leaseDeadlineNanos;

  AgentCancellation(long graceSeconds) {
    this.graceSeconds = Math.max(1, graceSeconds);
  }

  /**
   * Records the last lease deadline the heartbeat learned from the server, on the monotonic clock.
   */
  void updateLeaseDeadline(long deadlineNanos) {
    leaseDeadlineNanos = deadlineNanos;
  }

  long leaseDeadlineNanos() {
    return leaseDeadlineNanos;
  }

  /** True once a known lease deadline has passed; an unknown deadline never expires. */
  boolean leaseExpired(long nowNanos) {
    long deadline = leaseDeadlineNanos;
    return deadline > 0 && nowNanos >= deadline;
  }

  /** Called from the heartbeat thread when the lease reports {@code cancelRequested}. */
  void requestCancel() {
    cancelled = true;
    Process current = process;
    if (current != null) {
      terminate(current);
    }
  }

  private void terminate(Process target) {
    Thread.ofVirtual()
        .name("cisys-agent-cancel")
        .start(() -> {
          target.destroy();
          try {
            if (!target.waitFor(graceSeconds, TimeUnit.SECONDS)) {
              target.destroyForcibly();
            }
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            target.destroyForcibly();
          }
        });
  }

  @Override
  public boolean isCancelled() {
    return cancelled;
  }

  @Override
  public void start(Process process) {
    this.process = process;
    if (cancelled) {
      terminate(process);
    }
  }

  @Override
  public Process process() {
    return process;
  }

  @Override
  public boolean confirmCancelled() {
    return cancelled;
  }

  @Override
  public void detach() {
    process = null;
  }

  @Override
  public boolean serverStopping() {
    return false;
  }
}
