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

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AgentCancellationTest {
  @Test
  void aCancelRequestSendsSigtermThenKillsAfterTheGrace() throws Exception {
    Process process = new ProcessBuilder("sleep", "300").start();
    AgentCancellation cancellation = new AgentCancellation(1);
    cancellation.start(process);
    assertFalse(cancellation.isCancelled());
    assertFalse(cancellation.confirmCancelled());

    cancellation.requestCancel();

    assertTrue(cancellation.isCancelled());
    assertTrue(cancellation.confirmCancelled());
    assertTrue(process.waitFor(5, TimeUnit.SECONDS), "the process must be terminated");
    assertFalse(process.isAlive());
  }

  @Test
  void aCancelBeforeTheProcessStartsIsAppliedWhenItArrives() throws Exception {
    AgentCancellation cancellation = new AgentCancellation(1);
    cancellation.requestCancel();
    Process process = new ProcessBuilder("sleep", "300").start();
    cancellation.start(process);
    assertTrue(process.waitFor(5, TimeUnit.SECONDS));
  }

  @Test
  void aProcessThatIgnoresSigtermIsKilledAfterTheGrace() throws Exception {
    Process process = new ProcessBuilder("sh", "-c", "trap '' TERM; sleep 300").start();
    AgentCancellation cancellation = new AgentCancellation(1);
    cancellation.start(process);
    long started = System.nanoTime();
    cancellation.requestCancel();
    assertTrue(process.waitFor(10, TimeUnit.SECONDS));
    long elapsedMillis = (System.nanoTime() - started) / 1_000_000L;
    assertFalse(process.isAlive());
    assertTrue(
        elapsedMillis >= 800 && elapsedMillis < 10_000,
        "the grace must be applied before SIGKILL, elapsed=" + elapsedMillis + "ms");
  }
}
