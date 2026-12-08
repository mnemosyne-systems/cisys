/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
    volatile long nextKill;
    final AtomicBoolean claimed = new AtomicBoolean();

    @Override
    public ClaimResult claim(String session, int slots, List<Long> running) {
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
        long logBytes) {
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
  void waitingClaimedBuildsAreLeasedWhileTheFirstOneRuns() throws Exception {
    FakeTransport transport = new FakeTransport();
    transport.jobs.add(job(1));
    transport.jobs.add(job(2));
    List<Long> ran = new ArrayList<>();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch bothRan = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            2,
            (job, cancellation) -> {
              ran.add(job.buildId());
              bothRan.countDown();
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
                throw new IllegalStateException(e);
              }
            });
    try {
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline && !transport.leases.contains(2L)) {
        Thread.sleep(10);
      }
      assertTrue(
          transport.leases.contains(2L),
          "the waiting claimed build's lease must be renewed: " + transport.leases);
      assertTrue(
          transport.heartbeats.stream().anyMatch(list -> list.contains(1L) && list.contains(2L)),
          "heartbeat must report both the running and the waiting build: " + transport.heartbeats);
      assertTrue(transport.leases.contains(1L), "the executing build must stay leased too");
      release.countDown();
      assertTrue(bothRan.await(5, TimeUnit.SECONDS), "both claimed builds must execute");
    } finally {
      release.countDown();
      loop.interrupt();
      loop.join(5000);
    }
    assertEquals(List.of(1L, 2L), ran, "the waiting build must still run after the first");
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
    BuilderAgent agent =
        new BuilderAgent(
            transport,
            "session-a",
            2,
            (job, cancellation) -> {
              if (job.buildId() == 2) {
                throw new IllegalStateException("execution failed");
              }
              return new AgentJobExecutor.Result("CANCELLED", null, null, false, 0);
            },
            1000,
            10,
            1);

    assertThrows(IllegalStateException.class, agent::runOnce);
    agent.heartbeat();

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
            2,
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
}
