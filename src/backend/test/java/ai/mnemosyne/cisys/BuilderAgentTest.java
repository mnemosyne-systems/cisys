/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class BuilderAgentTest {
  private static AgentTransport.Job job(long id) {
    return new AgentTransport.Job(
        id,
        "main",
        "rev" + id,
        64,
        1000,
        512,
        1,
        128,
        600,
        1_000_000,
        0,
        List.of(443),
        List.of(),
        List.of(),
        Instant.now().plusSeconds(600));
  }

  private static final class FakeTransport implements AgentTransport {
    final List<AgentTransport.Job> jobs = new ArrayList<>();
    final List<List<Long>> heartbeats = new CopyOnWriteArrayList<>();
    final List<Long> leases = new CopyOnWriteArrayList<>();
    volatile boolean cancel;
    volatile Instant leaseDeadline = Instant.now().plusSeconds(60);
    volatile boolean leaseFails;
    volatile AgentTransport.Fatal leaseFatal;
    volatile AgentTransport.Fatal heartbeatFatal;
    volatile AgentTransport.Fatal claimFatal;
    volatile long nextKill;
    final AtomicBoolean claimed = new AtomicBoolean();

    @Override
    public ClaimResult claim(String session, int slots, List<Long> running) {
      if (claimFatal != null) {
        throw claimFatal;
      }
      if (nextKill > 0) {
        long kill = nextKill;
        nextKill = 0;
        return new ClaimResult(List.of(), List.of(kill));
      }
      if (claimed.compareAndSet(false, true)) {
        return new ClaimResult(jobs, List.of());
      }
      return new ClaimResult(List.of(), List.of());
    }

    @Override
    public Heartbeat heartbeat(String session, int slots, List<Long> running) {
      if (heartbeatFatal != null) {
        throw heartbeatFatal;
      }
      heartbeats.add(List.copyOf(running));
      return new Heartbeat(42, "ONLINE", Instant.now(), 60);
    }

    @Override
    public Source downloadSource(long buildId, Path target) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void started(long buildId, String session) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Lease lease(long buildId, String session) {
      leases.add(buildId);
      if (leaseFatal != null) {
        throw leaseFatal;
      }
      if (leaseFails) {
        throw new IllegalStateException("connection reset");
      }
      return new Lease(cancel, leaseDeadline);
    }

    @Override
    public void complete(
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
        String dockerfile) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long uploadLog(long buildId, String session, long offset, String sha, byte[] data) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Artifacts uploadArtifacts(
        long buildId, String session, java.nio.file.Path archive, List<Workflow.Artifact> a) {
      throw new UnsupportedOperationException();
    }
  }

  @Test
  void oneTickClaimsAndRunsEachJobInOrder() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(1));
    transport.jobs.add(job(2));
    List<Long> ran = new ArrayList<>();
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            1,
            (job, cancellation) -> {
              ran.add(job.buildId());
              return new AgentJobExecutor.Result("PASSED", 0, "sha256:x", false, 10);
            },
            1000,
            10,
            1);

    agent.runOnce();

    assertEquals(List.of(1L, 2L), ran);
    assertEquals(1, transport.heartbeats.size(), "one heartbeat per tick");
  }

  @Test
  void heartbeatsIncludeABuildWhileItIsBeingPrepared() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(7));
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            1,
            (job, cancellation) -> {
              entered.countDown();
              release.await(5, TimeUnit.SECONDS);
              return new AgentJobExecutor.Result("PASSED", 0, null, false, 0);
            },
            10,
            10,
            1);
    Thread loop =
        Thread.ofVirtual()
            .start(() -> {
              try {
                agent.run();
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    try {
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline
          && transport.heartbeats.stream().noneMatch(list -> list.contains(7L))) {
        Thread.sleep(10);
      }
      assertTrue(
          transport.heartbeats.stream().anyMatch(list -> list.contains(7L)),
          "a build being prepared must be in running[]: " + transport.heartbeats);
      assertTrue(
          transport.leases.contains(7L),
          "a running build's lease must be renewed on the heartbeat: " + transport.leases);
    } finally {
      release.countDown();
      loop.interrupt();
    }
  }

  @Test
  void heartbeatRenewsTheLeaseDeadlineUsedForCompletionRetries() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(1));
    transport.leaseDeadline = Instant.now().plusSeconds(5);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicReference<AgentCancellation> cancellationRef =
        new java.util.concurrent.atomic.AtomicReference<>();
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            1,
            (job, cancellation) -> {
              cancellationRef.set(cancellation);
              entered.countDown();
              release.await(5, TimeUnit.SECONDS);
              return new AgentJobExecutor.Result("PASSED", 0, null, false, 0);
            },
            10,
            10,
            1);
    Thread loop =
        Thread.ofVirtual()
            .start(() -> {
              try {
                agent.run();
              } catch (Exception e) {
                // Interrupted in finally.
              }
            });
    try {
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      long remaining;
      do {
        Thread.sleep(10);
        remaining = cancellationRef.get().leaseDeadlineNanos() - System.nanoTime();
      } while (remaining > TimeUnit.SECONDS.toNanos(10) && System.nanoTime() < until);
      assertTrue(transport.leases.contains(1L), "the heartbeat must renew the job's lease");
      assertTrue(remaining > 0, "the job must have a live lease deadline");
      assertTrue(
          remaining <= TimeUnit.SECONDS.toNanos(10),
          "the lease renewal must update the deadline used by completion retries: " + remaining);
    } finally {
      release.countDown();
      loop.interrupt();
      loop.join(5000);
    }
  }

  @Test
  void aCancelRequestFromTheLeaseReachesTheRunningBuild() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(9));
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch cancelled = new CountDownLatch(1);
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            1,
            (job, cancellation) -> {
              entered.countDown();
              while (!cancellation.isCancelled()) {
                Thread.sleep(5);
              }
              cancelled.countDown();
              return new AgentJobExecutor.Result("CANCELLED", null, null, false, 0);
            },
            10,
            10,
            1);
    Thread loop =
        Thread.ofVirtual()
            .start(() -> {
              try {
                agent.run();
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    try {
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      transport.cancel = true;
      assertTrue(
          cancelled.await(5, TimeUnit.SECONDS),
          "the lease's cancelRequested must reach the cancellation state");
    } finally {
      loop.interrupt();
    }
  }

  @Test
  void theFirstHeartbeatSweepsWithTheRunningSetAndOnlyOnce() throws Exception {
    FakeTransport transport = new FakeTransport();
    List<Long> sweptBuilders = new ArrayList<>();
    List<List<Long>> sweptKeep = new ArrayList<>();
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            1,
            (job, cancellation) -> new AgentJobExecutor.Result("PASSED", 0, null, false, 0),
            1000,
            10,
            1,
            new BuilderAgent.Sweeper() {
              @Override
              public void sweep(long builderId, java.util.Set<Long> keep) {
                sweptBuilders.add(builderId);
                sweptKeep.add(List.copyOf(keep));
              }

              @Override
              public void kill(long buildId) {}
            });

    agent.runOnce();
    agent.runOnce();

    assertEquals(List.of(42L), sweptBuilders, "the builder id comes from the first heartbeat");
    assertEquals(List.of(List.of()), sweptKeep, "a startup sweep keeps nothing it is running");
  }

  @Test
  void concurrentClaimedBuildsRunTogetherAndAreLeased() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(1));
    transport.jobs.add(job(2));
    List<Long> ran = new CopyOnWriteArrayList<>();
    AtomicInteger active = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger();
    CountDownLatch bothEntered = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            2,
            (job, cancellation) -> {
              maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
              ran.add(job.buildId());
              bothEntered.countDown();
              try {
                release.await(5, TimeUnit.SECONDS);
              } finally {
                active.decrementAndGet();
              }
              return new AgentJobExecutor.Result("PASSED", 0, null, false, 0);
            },
            10,
            10,
            1);
    Thread loop =
        Thread.ofVirtual()
            .start(() -> {
              try {
                agent.run();
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    try {
      assertTrue(bothEntered.await(5, TimeUnit.SECONDS), "both claimed jobs must start at once");
      assertEquals(2, maxActive.get(), "slots=2 must run both jobs concurrently");
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline
          && !(transport.leases.contains(1L) && transport.leases.contains(2L))) {
        Thread.sleep(10);
      }
      assertTrue(
          transport.leases.contains(1L) && transport.leases.contains(2L),
          "both concurrent builds' leases must be renewed: " + transport.leases);
      assertTrue(
          transport.heartbeats.stream().anyMatch(list -> list.contains(1L) && list.contains(2L)),
          "heartbeat must report both concurrent builds: " + transport.heartbeats);
      release.countDown();
      deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline && ran.size() < 2) {
        Thread.sleep(10);
      }
    } finally {
      release.countDown();
      loop.interrupt();
      loop.join(5000);
    }
    assertEquals(Set.of(1L, 2L), new HashSet<>(ran), "both claimed builds must execute");
  }

  @Test
  void jobsClaimedBeyondSlotsWaitAndNeverExceedTheLimit() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(1));
    transport.jobs.add(job(2));
    transport.jobs.add(job(3));
    Set<Long> ran = ConcurrentHashMap.newKeySet();
    AtomicInteger active = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger();
    CountDownLatch twoStarted = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            2,
            (job, cancellation) -> {
              maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
              if (ran.add(job.buildId())) {
                twoStarted.countDown();
              }
              try {
                release.await(5, TimeUnit.SECONDS);
              } finally {
                active.decrementAndGet();
              }
              return new AgentJobExecutor.Result("PASSED", 0, null, false, 0);
            },
            10,
            10,
            1);
    Thread loop =
        Thread.ofVirtual()
            .start(() -> {
              try {
                // A single tick starts the first two jobs and queues the third.
                agent.runOnce();
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    try {
      assertTrue(twoStarted.await(5, TimeUnit.SECONDS));
      Thread.sleep(100);
      assertEquals(2, ran.size(), "the third claimed job must wait for a free slot");
      assertEquals(2, maxActive.get(), "concurrency must stay bounded by slots");
      release.countDown();
      loop.join(5000);
    } finally {
      release.countDown();
      loop.interrupt();
      loop.join(5000);
    }
    assertEquals(Set.of(1L, 2L, 3L), ran);
    assertTrue(maxActive.get() <= 2, "never more than slots jobs at once: " + maxActive.get());
  }

  @Test
  void completedBuildsAreRemovedFromLeaseTracking() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(1));
    transport.jobs.add(job(2));
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            2,
            (job, cancellation) -> new AgentJobExecutor.Result("PASSED", 0, null, false, 0),
            1000,
            10,
            1);

    agent.runOnce();
    int leasesAfterRun = transport.leases.size();
    agent.heartbeat();

    assertEquals(
        List.of(),
        transport.heartbeats.get(transport.heartbeats.size() - 1),
        "a completed build must not be reported as still running");
    assertEquals(
        leasesAfterRun, transport.leases.size(), "a completed build must not be leased again");
  }

  @Test
  void failedAndCancelledBuildsAreRemovedFromLeaseTracking() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(1));
    transport.jobs.add(job(2));
    List<Long> ran = new CopyOnWriteArrayList<>();
    BuilderAgent agent2 =
        new BuilderAgent(
            transport,
            "session-a",
            2,
            (job, cancellation) -> {
              ran.add(job.buildId());
              if (job.buildId() == 2) {
                throw new IllegalStateException("execution failed");
              }
              return new AgentJobExecutor.Result("CANCELLED", null, null, false, 0);
            },
            1000,
            10,
            1);
    agent2.runOnce();
    agent2.heartbeat();

    assertEquals(Set.of(1L, 2L), new HashSet<>(ran), "one job failure must not stop its sibling");
    assertEquals(
        List.of(),
        transport.heartbeats.get(transport.heartbeats.size() - 1),
        "a failed or cancelled build must not remain tracked");
  }

  @Test
  void aFailedLeaseRenewalKeepsTheWaitingBuildTrackedForRetry() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(1));
    transport.jobs.add(job(2));
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            1,
            (job, cancellation) -> {
              if (job.buildId() == 1) {
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
              }
              return new AgentJobExecutor.Result("PASSED", 0, null, false, 0);
            },
            10,
            10,
            1);
    Thread loop =
        Thread.ofVirtual()
            .start(() -> {
              try {
                agent.run();
              } catch (Exception e) {
                // Interrupted in finally.
              }
            });
    try {
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline && !transport.leases.contains(2L)) {
        Thread.sleep(10);
      }
      assertTrue(transport.leases.contains(2L));
      transport.leaseFails = true;
      Thread.sleep(100);
      long beforeRecovery = transport.leases.stream().filter(id -> id == 2L).count();
      transport.leaseFails = false;
      deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline
          && transport.leases.stream().filter(id -> id == 2L).count() <= beforeRecovery) {
        Thread.sleep(10);
      }
      assertTrue(
          transport.leases.stream().filter(id -> id == 2L).count() > beforeRecovery,
          "a transient lease failure must not drop the waiting build from tracking");
    } finally {
      release.countDown();
      loop.interrupt();
      loop.join(5000);
    }
  }

  @Test
  void aServerKillIsHonouredByTheSweeper() throws Exception {
    FakeTransport transport = new FakeTransport();
    List<Long> killed = new ArrayList<>();
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            1,
            (job, cancellation) -> new AgentJobExecutor.Result("PASSED", 0, null, false, 0),
            1000,
            10,
            1,
            new BuilderAgent.Sweeper() {
              @Override
              public void sweep(long builderId, java.util.Set<Long> keep) {}

              @Override
              public void kill(long buildId) {
                killed.add(buildId);
              }
            });

    transport.nextKill = 5L;
    agent.runOnce();

    assertEquals(List.of(5L), killed, "the server kill list must reach the container sweeper");
  }

  @Test
  void aLostLeaseCancelsBeforeTheServerReaperWouldFailTheBuild() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(3));
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch cancelled = new CountDownLatch(1);
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            1,
            (job, cancellation) -> {
              entered.countDown();
              while (!cancellation.isCancelled()) {
                Thread.sleep(5);
              }
              cancelled.countDown();
              return new AgentJobExecutor.Result("CANCELLED", null, null, false, 0);
            },
            10,
            10,
            1);
    // The last-known deadline is already inside the cancellation margin, so a network cut cancels.
    transport.leaseDeadline = Instant.now().plusSeconds(1);
    Thread loop =
        Thread.ofVirtual()
            .start(() -> {
              try {
                agent.run();
              } catch (Exception e) {
                // Interrupted in finally.
              }
            });
    try {
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline && transport.leases.isEmpty()) {
        Thread.sleep(10);
      }
      transport.leaseFails = true;
      assertTrue(
          cancelled.await(5, TimeUnit.SECONDS),
          "a lost lease must cancel the build before the server's reaper");
    } finally {
      loop.interrupt();
    }
  }

  @Test
  void aFatalLeaseResponseCancelsAndKillsTheBuildImmediately() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(4));
    List<Long> killed = new CopyOnWriteArrayList<>();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch cancelled = new CountDownLatch(1);
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            1,
            (job, cancellation) -> {
              entered.countDown();
              while (!cancellation.isCancelled()) {
                Thread.sleep(5);
              }
              cancelled.countDown();
              return new AgentJobExecutor.Result("CANCELLED", null, null, false, 0);
            },
            10,
            10,
            1,
            new BuilderAgent.Sweeper() {
              @Override
              public void sweep(long builderId, Set<Long> keep) {}

              @Override
              public void kill(long buildId) {
                killed.add(buildId);
              }
            });
    Thread loop =
        Thread.ofVirtual()
            .start(() -> {
              try {
                agent.run();
              } catch (Exception e) {
                // Interrupted in finally.
              }
            });
    try {
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline && !transport.leases.contains(4L)) {
        Thread.sleep(10);
      }
      transport.leaseFatal = new AgentTransport.Fatal(404, "The build is gone");
      assertTrue(cancelled.await(5, TimeUnit.SECONDS));
      assertTrue(killed.contains(4L), "the fatal lease must also sweep the build's container");
    } finally {
      loop.interrupt();
      loop.join(5000);
    }
  }

  @Test
  void aFatalHeartbeatCancelsAndKillsAllRunningBuilds() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(5));
    List<Long> killed = new CopyOnWriteArrayList<>();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch cancelled = new CountDownLatch(1);
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            1,
            (job, cancellation) -> {
              entered.countDown();
              while (!cancellation.isCancelled()) {
                Thread.sleep(5);
              }
              cancelled.countDown();
              return new AgentJobExecutor.Result("CANCELLED", null, null, false, 0);
            },
            10,
            10,
            1,
            new BuilderAgent.Sweeper() {
              @Override
              public void sweep(long builderId, Set<Long> keep) {}

              @Override
              public void kill(long buildId) {
                killed.add(buildId);
              }
            });
    Thread loop =
        Thread.ofVirtual()
            .start(() -> {
              try {
                agent.run();
              } catch (Exception e) {
                // Interrupted in finally.
              }
            });
    try {
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      transport.heartbeatFatal = new AgentTransport.Fatal(401, "The credential is gone");
      assertTrue(cancelled.await(5, TimeUnit.SECONDS));
      assertTrue(killed.contains(5L), "a fatal heartbeat must stop every running build");
    } finally {
      loop.interrupt();
      loop.join(5000);
    }
  }

  @Test
  void aFatalClaimCancelsAndKillsAllRunningBuilds() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(6));
    List<Long> killed = new CopyOnWriteArrayList<>();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch cancelled = new CountDownLatch(1);
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            1,
            (job, cancellation) -> {
              entered.countDown();
              while (!cancellation.isCancelled()) {
                Thread.sleep(5);
              }
              cancelled.countDown();
              return new AgentJobExecutor.Result("CANCELLED", null, null, false, 0);
            },
            10,
            10,
            1,
            new BuilderAgent.Sweeper() {
              @Override
              public void sweep(long builderId, Set<Long> keep) {}

              @Override
              public void kill(long buildId) {
                killed.add(buildId);
              }
            });
    Thread loop =
        Thread.ofVirtual()
            .start(() -> {
              try {
                agent.run();
              } catch (Exception e) {
                // Interrupted in finally.
              }
            });
    try {
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      transport.claimFatal = new AgentTransport.Fatal(409, "The session was replaced");
      assertTrue(cancelled.await(5, TimeUnit.SECONDS));
      assertTrue(killed.contains(6L), "a fatal claim must stop every running build");
    } finally {
      loop.interrupt();
      loop.join(5000);
    }
  }
}
