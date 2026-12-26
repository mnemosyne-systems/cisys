/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The database side of remote build ownership for Phase 2. It has no transport: tests and, later,
 * the builder resource call it directly. Every state change is a conditional update, so a stale
 * owner or session can never write; leases and deadlines use the database clock.
 */
@ApplicationScoped
public class BuildOwnership {
  /** The reason stored when the reaper ends a build whose lease expired. */
  static final String LEASE_EXPIRED = "Builder lease expired";

  /** The reason stored when the reaper ends a build past its deadline. */
  static final String DEADLINE_EXCEEDED = "Build exceeded its deadline";

  /** How long a restarted server waits for agents to reconnect before reaping remote builds. */
  static final Duration STARTUP_GRACE = Duration.ofSeconds(45);

  /** How long an expired lease or deadline is tolerated before the reaper acts. */
  static final Duration REAPER_GRACE = Duration.ofSeconds(30);

  private volatile Instant startedAt = Instant.now();

  @Inject SourceArchiveService sourceArchives;
  @Inject NotificationService notifications;

  /** Test seam: the reaper's startup grace is server-local, unlike the database-time leases. */
  void resetStartup(Instant at) {
    startedAt = at;
  }

  /** Whether the server has waited long enough after startup for agents to reconnect. */
  boolean startupGraceElapsed(Duration grace) {
    return !Instant.now().isBefore(startedAt.plus(grace));
  }

  /** Claims the oldest QUEUED REMOTE build for one owner and agent session. */
  Build claimRemote(long ownerId, String session, Duration lease, Duration deadline) {
    return QuarkusTransaction.requiringNew()
        .call(() -> claimRemoteInTransaction(ownerId, session, lease, deadline));
  }

  /**
   * The claim body. The caller must already be in a transaction; the test race calls it this way so
   * both connections can meet at a barrier before the conditional update.
   */
  @SuppressWarnings("unchecked")
  Build claimRemoteInTransaction(long ownerId, String session, Duration lease, Duration deadline) {
    EntityManager em = Build.getEntityManager();
    List<Number> ids =
        em.createNativeQuery(
                "select id from build where status = 'QUEUED' and location = 'REMOTE'"
                    + " order by requestedat, id limit 1")
            .getResultList();
    if (ids.isEmpty()) {
      return null;
    }
    long id = ids.get(0).longValue();
    int changed =
        em.createNativeQuery(
                "update build set status = 'RUNNING',"
                    + " startedat = coalesce(startedat, now()),"
                    + " ownerid = ?1, ownersession = ?2,"
                    + " leaseexpiresat = now() + make_interval(secs => ?3),"
                    + " deadlineat = coalesce(deadlineat, now() + make_interval(secs => ?4))"
                    + " where id = ?5 and status = 'QUEUED' and location = 'REMOTE'")
            .setParameter(1, ownerId)
            .setParameter(2, session)
            .setParameter(3, lease.toSeconds())
            .setParameter(4, deadline.toSeconds())
            .setParameter(5, id)
            .executeUpdate();
    if (changed != 1) {
      return null;
    }
    Build build = em.find(Build.class, id);
    em.refresh(build);
    return build;
  }

  /** Acknowledges the start, idempotently, and extends the lease. */
  boolean ack(long id, long ownerId, String session, Duration lease) {
    return QuarkusTransaction.requiringNew()
        .call(() -> ackInTransaction(id, ownerId, session, lease));
  }

  boolean ackInTransaction(long id, long ownerId, String session, Duration lease) {
    return Build.getEntityManager()
            .createNativeQuery(
                "update build set executionackedat = coalesce(executionackedat, now()),"
                    + " leaseexpiresat = now() + make_interval(secs => ?1)"
                    + " where id = ?2 and ownerid = ?3 and ownersession = ?4"
                    + " and status = 'RUNNING' and location = 'REMOTE'")
            .setParameter(1, lease.toSeconds())
            .setParameter(2, id)
            .setParameter(3, ownerId)
            .setParameter(4, session)
            .executeUpdate()
        == 1;
  }

  /** Extends a still-running owned lease using the database clock. */
  boolean renewLease(long id, long ownerId, String session, Duration lease) {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            Build.getEntityManager()
                    .createNativeQuery(
                        "update build set leaseexpiresat ="
                            + " now() + make_interval(secs => ?1)"
                            + " where id = ?2 and ownerid = ?3 and ownersession = ?4"
                            + " and status = 'RUNNING' and location = 'REMOTE'")
                    .setParameter(1, lease.toSeconds())
                    .setParameter(2, id)
                    .setParameter(3, ownerId)
                    .setParameter(4, session)
                    .executeUpdate()
                == 1);
  }

  /** Completes an owned build; a cancellation requested meanwhile wins. */
  boolean complete(
      long id,
      long ownerId,
      String session,
      Build.Status status,
      Integer exitCode,
      String imageDigest,
      boolean logTruncated,
      String failureReason) {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            completeInTransaction(
                id, ownerId, session, status, exitCode, imageDigest, logTruncated, failureReason));
  }

  boolean completeInTransaction(
      long id,
      long ownerId,
      String session,
      Build.Status status,
      Integer exitCode,
      String imageDigest,
      boolean logTruncated,
      String failureReason) {
    if (status != Build.Status.PASSED
        && status != Build.Status.FAILED
        && status != Build.Status.CANCELLED) {
      throw new IllegalArgumentException("Build completion status must be terminal");
    }
    return Build.getEntityManager()
            .createNativeQuery(
                "update build set"
                    + " status = case when cancelrequested then 'CANCELLED' else ?1 end,"
                    + " exitcode = ?2, imagedigest = ?3, logtruncated = ?4,"
                    + " failurereason = ?5, finishedat = now()"
                    + " where id = ?6 and ownerid = ?7 and ownersession = ?8"
                    + " and status = 'RUNNING' and location = 'REMOTE'")
            .setParameter(1, status.name())
            .setParameter(2, exitCode)
            .setParameter(3, imageDigest)
            .setParameter(4, logTruncated)
            .setParameter(5, failureReason)
            .setParameter(6, id)
            .setParameter(7, ownerId)
            .setParameter(8, session)
            .executeUpdate()
        == 1;
  }

  /**
   * Reaps REMOTE builds whose lease or deadline expired longer than the reaper grace ago. It waits
   * for the startup grace first, so a server restart does not kill builds before agents reconnect.
   */
  int reap(Duration startupGrace, Duration reaperGrace) {
    if (!startupGraceElapsed(startupGrace)) {
      return 0;
    }
    return QuarkusTransaction.requiringNew().call(() -> reapExpiredInTransaction(reaperGrace));
  }

  int reapExpiredInTransaction(Duration reaperGrace) {
    long grace = reaperGrace.toSeconds();
    int leases = reapExpiredRows("leaseexpiresat", LEASE_EXPIRED, grace);
    int deadlines = reapExpiredRows("deadlineat", DEADLINE_EXCEEDED, grace);
    return leases + deadlines;
  }

  /**
   * Fails or cancels every running remote build whose {@code column} expired longer ago than the
   * grace. Each row is flipped with its own conditional update so exactly one transaction wins it;
   * only the winner queues the webhook and schedules the source-archive cleanup, giving exactly one
   * notification per build across concurrent reapers.
   */
  @SuppressWarnings("unchecked")
  private int reapExpiredRows(String column, String reason, long grace) {
    EntityManager em = Build.getEntityManager();
    List<Number> ids =
        em.createNativeQuery(
                "select id from build where status = 'RUNNING' and location = 'REMOTE'"
                    + " and "
                    + column
                    + " is not null and "
                    + column
                    + " < now() - make_interval(secs => ?1)")
            .setParameter(1, grace)
            .getResultList();
    int reaped = 0;
    for (Number number : ids) {
      long id = number.longValue();
      int changed =
          em.createNativeQuery(
                  "update build set"
                      + " status = case when cancelrequested then 'CANCELLED' else 'FAILED' end,"
                      + " failurereason = case when cancelrequested then failurereason"
                      + " else ?1 end, finishedat = now()"
                      + " where id = ?2 and status = 'RUNNING' and location = 'REMOTE'")
              .setParameter(1, reason)
              .setParameter(2, id)
              .executeUpdate();
      if (changed == 1) {
        reaped++;
        WebhookService.enqueue(id);
        notifications.enqueueBuildFinished(id);
        sourceArchives.deleteAfterCommit(id);
      }
    }
    return reaped;
  }
}
