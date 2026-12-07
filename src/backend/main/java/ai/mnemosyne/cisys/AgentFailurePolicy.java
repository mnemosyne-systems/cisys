/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

/**
 * How the agent reacts to server answers. A 401/403/404/409 means the build or session is gone, so
 * the agent stops and kills the container immediately. A lost lease or a 5xx is retried, but the
 * build is cancelled when the last-known lease deadline minus the margin passes on the monotonic
 * clock. The margin is ten seconds, so the build stops before the server's reaper would fail it.
 */
final class AgentFailurePolicy {
  static final long LEASE_MARGIN_MILLIS = 10_000;

  private AgentFailurePolicy() {}

  static boolean fatal(int status) {
    return status == 401 || status == 403 || status == 404 || status == 409;
  }

  /** True when a lost lease has run past its deadline minus the margin. */
  static boolean cancelWhenLeaseLost(long lastDeadlineNanos, long nowNanos) {
    return lastDeadlineNanos > 0 && nowNanos > lastDeadlineNanos - LEASE_MARGIN_MILLIS * 1_000_000L;
  }
}
