/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The agent process: one random session id for the process lifetime, a heartbeat carrying the
 * builds being prepared or run, and a claim loop that executes each job sequentially. It has no
 * database or CDI dependency, so it can move to {@code cisys-build-core}.
 */
final class BuilderAgent {
  /** Runs one claimed job. The real implementation is {@link AgentJobExecutor}. */
  interface JobRunner {
    AgentJobExecutor.Result run(AgentTransport.Job job, AgentCancellation cancellation)
        throws Exception;
  }

  /** Labels and orphan cleanup of the containers and images this agent creates. */
  interface Sweeper {
    void sweep(long builderId, Set<Long> keep);

    void kill(long buildId);
  }

  private final AgentTransport transport;
  private final String session;
  private final int slots;
  private final JobRunner runner;
  private final long heartbeatMillis;
  private final long pollMillis;
  private final long cancelGraceSeconds;
  private final Sweeper sweeper;
  private volatile long builderId;
  private volatile boolean swept;

  /** Every claimed build this process still owns, including ones waiting for their turn. */
  private final Set<Long> running = ConcurrentHashMap.newKeySet();

  /** The subset of {@link #running} whose container is being prepared or executed right now. */
  private final Set<Long> executing = ConcurrentHashMap.newKeySet();

  private final java.util.concurrent.ConcurrentHashMap<Long, AgentCancellation> cancellations =
      new java.util.concurrent.ConcurrentHashMap<>();
  private final java.util.concurrent.ConcurrentHashMap<Long, Long> leaseDeadlines =
      new java.util.concurrent.ConcurrentHashMap<>();

  BuilderAgent(
      AgentTransport transport,
      String session,
      int slots,
      JobRunner runner,
      long heartbeatMillis,
      long pollMillis,
      long cancelGraceSeconds) {
    this(transport, session, slots, runner, heartbeatMillis, pollMillis, cancelGraceSeconds, null);
  }

  BuilderAgent(
      AgentTransport transport,
      String session,
      int slots,
      JobRunner runner,
      long heartbeatMillis,
      long pollMillis,
      long cancelGraceSeconds,
      Sweeper sweeper) {
    this.transport = transport;
    this.session = session;
    this.slots = slots;
    this.runner = runner;
    this.heartbeatMillis = heartbeatMillis;
    this.pollMillis = pollMillis;
    this.cancelGraceSeconds = cancelGraceSeconds;
    this.sweeper = sweeper;
  }

  String session() {
    return session;
  }

  /** One heartbeat, one claim, then each job. Exposed so a test can run a single tick. */
  void runOnce() throws Exception {
    heartbeat();
    AgentTransport.ClaimResult claim = transport.claim(session, slots, List.copyOf(running));
    for (Long kill : claim.kill()) {
      // The server says this process must not run the build. Stop it now and make sure it cannot
      // be started again this tick; the sweeper also removes a container the server does not own.
      running.remove(kill);
      AgentCancellation cancellation = cancellations.get(kill);
      if (cancellation != null) {
        cancellation.requestCancel();
      }
      if (!executing.contains(kill)) {
        // A build that never started has no completion path to clean its bookkeeping.
        cancellations.remove(kill);
        leaseDeadlines.remove(kill);
      }
      if (sweeper != null) {
        try {
          sweeper.kill(kill);
        } catch (RuntimeException e) {
          // A failed sweep must not stop the agent loop; the next startup sweep retries.
        }
      }
    }
    // Track every claimed build before running any of them: jobs after the first wait while it
    // executes, and their leases must keep being renewed by the heartbeat thread.
    List<AgentTransport.Job> toRun = new java.util.ArrayList<>();
    for (AgentTransport.Job job : claim.jobs()) {
      if (running.add(job.buildId())) {
        cancellations.putIfAbsent(job.buildId(), new AgentCancellation(cancelGraceSeconds));
        toRun.add(job);
      }
    }
    for (AgentTransport.Job job : toRun) {
      long buildId = job.buildId();
      AgentCancellation cancellation = cancellations.get(buildId);
      if (cancellation == null) {
        cancellation = new AgentCancellation(cancelGraceSeconds);
        cancellations.put(buildId, cancellation);
      }
      executing.add(buildId);
      try {
        runner.run(job, cancellation);
      } finally {
        executing.remove(buildId);
        running.remove(buildId);
        cancellations.remove(buildId);
        leaseDeadlines.remove(buildId);
      }
    }
  }

  void heartbeat() throws Exception {
    AgentTransport.Heartbeat beat = transport.heartbeat(session, slots, List.copyOf(running));
    if (beat != null && beat.builderId() > 0 && builderId != beat.builderId()) {
      builderId = beat.builderId();
    }
    if (!swept && sweeper != null && builderId > 0) {
      // The first heartbeat is the earliest point at which the credential has been resolved to a
      // builder id. At startup nothing is running, so every labelled leftover is an orphan.
      sweeper.sweep(builderId, Set.copyOf(running));
      swept = true;
    }
    // Renew every tracked build's lease, including claimed jobs waiting behind a running one, so
    // a build longer than the lease cannot let a waiting job expire.
    Exception failure = null;
    for (Long buildId : running) {
      try {
        AgentTransport.Lease lease = transport.lease(buildId, session);
        long remaining =
            java.time.Duration.between(java.time.Instant.now(), lease.deadline()).toMillis();
        leaseDeadlines.put(buildId, System.nanoTime() + Math.max(0, remaining) * 1_000_000L);
        if (lease.cancelRequested()) {
          AgentCancellation cancellation = cancellations.get(buildId);
          if (cancellation != null) {
            cancellation.requestCancel();
          }
        }
      } catch (Exception e) {
        failure = e;
        Long deadline = leaseDeadlines.get(buildId);
        if (deadline != null
            && AgentFailurePolicy.cancelWhenLeaseLost(deadline, System.nanoTime())) {
          AgentCancellation cancellation = cancellations.get(buildId);
          if (cancellation != null) {
            cancellation.requestCancel();
          }
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  /** Runs until the thread is interrupted, heart-beating on a separate thread. */
  void run() throws Exception {
    Thread heartbeat =
        Thread.ofVirtual()
            .name("cisys-agent-heartbeat")
            .start(() -> {
              while (!Thread.currentThread().isInterrupted()) {
                try {
                  heartbeat();
                  Thread.sleep(heartbeatMillis);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                } catch (Exception e) {
                  // The next tick retries; the server treats a missed beat as a stale session.
                }
              }
            });
    try {
      while (!Thread.currentThread().isInterrupted()) {
        runOnce();
        Thread.sleep(pollMillis);
      }
    } finally {
      heartbeat.interrupt();
    }
  }
}
