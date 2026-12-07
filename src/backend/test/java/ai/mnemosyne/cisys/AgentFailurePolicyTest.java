/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AgentFailurePolicyTest {
  @Test
  void authAndMissingAnswersAreFatal() {
    for (int status : new int[] {401, 403, 404, 409}) {
      assertTrue(AgentFailurePolicy.fatal(status), status + " must stop the job");
    }
    for (int status : new int[] {400, 408, 429, 500, 502, 503}) {
      assertFalse(AgentFailurePolicy.fatal(status), status + " must be retried or handled");
    }
  }

  @Test
  void aLostLeaseCancelsOnlyAfterTheDeadlineMinusTheMargin() {
    long now = System.nanoTime();
    long deadline = now + 60_000_000_000L; // 60 s away
    assertFalse(AgentFailurePolicy.cancelWhenLeaseLost(deadline, now));
    assertFalse(AgentFailurePolicy.cancelWhenLeaseLost(deadline, deadline - 11_000_000_000L));
    assertTrue(AgentFailurePolicy.cancelWhenLeaseLost(deadline, deadline - 9_000_000_000L));
    assertTrue(AgentFailurePolicy.cancelWhenLeaseLost(deadline, deadline + 1));
    assertFalse(
        AgentFailurePolicy.cancelWhenLeaseLost(0, now), "no known deadline means no cancel");
  }
}
