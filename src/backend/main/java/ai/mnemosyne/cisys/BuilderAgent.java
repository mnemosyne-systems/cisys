/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The agent process: one random session id for the process lifetime, a heartbeat carrying the
 * builds being prepared or run, and a claim loop that runs up to {@code slots} jobs concurrently.
 * It has no database or CDI dependency, so it can move to {@code cisys-build-core}.
 */
final class BuilderAgent {
  private static final System.Logger LOG = System.getLogger(BuilderAgent.class.getName());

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
  private volatile long leaseSeconds;
  private final Object scheduleLock = new Object();
  private final Deque<AgentTransport.Job> pending = new ArrayDeque<>();
  private final java.util.concurrent.ConcurrentHashMap<Long, Thread> workers =
      new java.util.concurrent.ConcurrentHashMap<>();
  private volatile boolean stopping;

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

  /**
   * One heartbeat, one claim, then start every job that can run now. Exposed so a test can run a
   * single tick and wait for the claimed jobs to finish.
   */
  void runOnce() throws Exception {
    tick();
    awaitIdle();
  }

  /** One non-blocking tick: claim work and start up to {@code slots} jobs. */
  private void tick() throws Exception {
    heartbeat();
    AgentTransport.ClaimResult claim;
    try {
      claim = transport.claim(session, slots, List.copyOf(running));
    } catch (AgentTransport.Fatal fatal) {
      cancelAllRunning();
      throw fatal;
    }
    for (Long kill : claim.kill()) {
      // The server says this process must not run the build. Stop it now and make sure it cannot
      // be started again this tick; the sweeper also removes a container the server does not own.
      running.remove(kill);
      synchronized (scheduleLock) {
        pending.removeIf(job -> job.buildId() == kill);
      }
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
    synchronized (scheduleLock) {
      for (AgentTransport.Job job : claim.jobs()) {
        if (running.add(job.buildId())) {
          cancellations.computeIfAbsent(
              job.buildId(),
              id -> {
                AgentCancellation cancellation = new AgentCancellation(cancelGraceSeconds);
                long seconds = leaseSeconds;
                if (seconds > 0) {
                  cancellation.updateLeaseDeadline(System.nanoTime() + seconds * 1_000_000_000L);
                }
                return cancellation;
              });
          pending.addLast(job);
        }
      }
    }
    startPending();
  }

  /** Starts queued jobs while a slot is free; never runs more than {@code slots} at once. */
  private void startPending() {
    while (true) {
      AgentTransport.Job nextJob;
      AgentCancellation nextCancellation;
      synchronized (scheduleLock) {
        if (stopping || pending.isEmpty() || executing.size() >= slots) {
          scheduleLock.notifyAll();
          return;
        }
        nextJob = pending.pollFirst();
        long buildId = nextJob.buildId();
        if (!running.contains(buildId)) {
          continue;
        }
        executing.add(buildId);
        nextCancellation =
            cancellations.computeIfAbsent(buildId, id -> new AgentCancellation(cancelGraceSeconds));
      }
      AgentTransport.Job job = nextJob;
      AgentCancellation cancellation = nextCancellation;
      Thread worker =
          Thread.ofVirtual()
              .name("cisys-agent-job-" + job.buildId())
              .unstarted(() -> runJob(job, cancellation));
      workers.put(job.buildId(), worker);
      worker.start();
    }
  }

  private void runJob(AgentTransport.Job job, AgentCancellation cancellation) {
    long buildId = job.buildId();
    try {
      runner.run(job, cancellation);
    } catch (Throwable failure) {
      LOG.log(System.Logger.Level.WARNING, "Build " + buildId + " failed on the agent", failure);
    } finally {
      synchronized (scheduleLock) {
        executing.remove(buildId);
        running.remove(buildId);
        cancellations.remove(buildId);
        leaseDeadlines.remove(buildId);
        workers.remove(buildId, Thread.currentThread());
        scheduleLock.notifyAll();
      }
      startPending();
    }
  }

  private void awaitIdle() throws InterruptedException {
    synchronized (scheduleLock) {
      while (!executing.isEmpty() || !pending.isEmpty()) {
        scheduleLock.wait();
      }
    }
  }

  void heartbeat() throws Exception {
    AgentTransport.Heartbeat beat;
    try {
      beat = transport.heartbeat(session, slots, List.copyOf(running));
    } catch (AgentTransport.Fatal fatal) {
      cancelAllRunning();
      throw fatal;
    }
    if (beat != null && beat.leaseSeconds() > 0) {
      leaseSeconds = beat.leaseSeconds();
    }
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
        long deadlineNanos = System.nanoTime() + Math.max(0, remaining) * 1_000_000L;
        leaseDeadlines.put(buildId, deadlineNanos);
        AgentCancellation cancellation = cancellations.get(buildId);
        if (cancellation != null) {
          cancellation.updateLeaseDeadline(deadlineNanos);
          if (lease.cancelRequested()) {
            cancellation.requestCancel();
          }
        }
      } catch (AgentTransport.Fatal fatal) {
        // The timeout-based margin is only for transient failures; a fatal answer means the
        // server no longer knows this build or session, so stop and kill it immediately.
        cancelBuild(buildId);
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

  /** Cancels one owned build and asks the sweeper to remove its container and image now. */
  private void cancelBuild(long buildId) {
    AgentCancellation cancellation = cancellations.get(buildId);
    if (cancellation != null) {
      cancellation.requestCancel();
    }
    if (sweeper != null) {
      try {
        sweeper.kill(buildId);
      } catch (RuntimeException e) {
        // A failed sweep must not stop the agent loop; the next startup sweep retries.
      }
    }
  }

  /** A session-level fatal answer affects every build this process owns. */
  private void cancelAllRunning() {
    List<Long> owned = new ArrayList<>(running);
    for (Long buildId : owned) {
      cancelBuild(buildId);
    }
    synchronized (scheduleLock) {
      for (AgentTransport.Job job : pending) {
        long id = job.buildId();
        running.remove(id);
        if (!executing.contains(id)) {
          cancellations.remove(id);
          leaseDeadlines.remove(id);
        }
      }
      pending.clear();
      scheduleLock.notifyAll();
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
        try {
          tick();
        } catch (Exception e) {
          // A transient heartbeat/claim failure is retried on the next tick; jobs already running
          // keep their own heartbeat and cancellation path.
        }
        Thread.sleep(pollMillis);
      }
    } finally {
      stopping = true;
      heartbeat.interrupt();
      List<Thread> active;
      synchronized (scheduleLock) {
        active = new ArrayList<>(workers.values());
        scheduleLock.notifyAll();
      }
      for (Thread worker : active) {
        worker.interrupt();
      }
      for (Thread worker : active) {
        try {
          worker.join(5000);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }
  }
}
