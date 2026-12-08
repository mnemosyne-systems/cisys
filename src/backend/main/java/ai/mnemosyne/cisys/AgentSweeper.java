/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The agent's startup sweep and kill list. Every container and image the agent creates carries
 * {@code cisys.build=<id>} and {@code cisys.builder=<builderId>}; leftovers of a previous process
 * are removed on the first heartbeat, before any new work is claimed.
 */
final class AgentSweeper implements BuilderAgent.Sweeper {
  private static final System.Logger LOG = System.getLogger(AgentSweeper.class.getName());

  private final BuildRuntime runtime;
  private final AtomicLong builderId;

  AgentSweeper(BuildRuntime runtime, AtomicLong builderId) {
    this.runtime = runtime;
    this.builderId = builderId;
  }

  @Override
  public void sweep(long id, Set<Long> keep) {
    builderId.set(id);
    try {
      runtime.sweep(id, keep);
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "Could not sweep the leftovers of builder " + id, e);
    }
  }

  @Override
  public void kill(long buildId) {
    runtime.kill(buildId);
  }
}
