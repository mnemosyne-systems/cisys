/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.NotFoundException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The remote-builder protocol logic: session fencing, replay, kill lists, slot accounting, and the
 * build-scoped start/lease/complete transitions. It runs inside the caller's transaction; the
 * resource opens one per request. A per-builder advisory lock serialises claim/heartbeat without
 * locking the builder row, so revoke and drain can commit while a claim is between its SELECT and
 * UPDATE and the claim then sees the new status.
 */
@ApplicationScoped
public class BuilderControlPlane {
  static final String RESTARTED = "Builder restarted";

  @ConfigProperty(name = "cisys.builders.lease-seconds", defaultValue = "30")
  long leaseSeconds = 30;

  @ConfigProperty(name = "cisys.builders.online-window-seconds", defaultValue = "45")
  long onlineWindowSeconds = 45;

  @ConfigProperty(name = "cisys.builders.allow-private-projects", defaultValue = "false")
  boolean allowPrivateProjects;

  @ConfigProperty(name = "cisys.build.log-max-bytes", defaultValue = "1073741824")
  long logMaxBytes;

  @ConfigProperty(name = "cisys.build.network.ports", defaultValue = "443")
  String networkPorts = "443";

  @Inject BuildLogs logs;
  @Inject NotificationService notifications;

  @ConfigProperty(name = "cisys.build.timeout-minutes", defaultValue = "10")
  int defaultTimeoutMinutes = 10;

  /** Test seams. */
  volatile Runnable claimUpdateHook;

  volatile Runnable heartbeatHook;
  volatile Runnable afterClaimHook;

  void setClaimUpdateHook(Runnable hook) {
    claimUpdateHook = hook;
  }

  void setHeartbeatHook(Runnable hook) {
    heartbeatHook = hook;
  }

  void setAfterClaimHook(Runnable hook) {
    afterClaimHook = hook;
  }

  Duration lease() {
    return Duration.ofSeconds(leaseSeconds);
  }

  /** Limits the agent must apply to one checkout and container. */
  public record Limits(int checkoutMib, int checkoutFiles, int memoryMib, int cpus, int pids) {}

  /** One build handed to an agent, with everything needed to prepare and run it. */
  public record Job(
      long buildId,
      boolean replayed,
      String branch,
      String revision,
      Limits limits,
      long timeoutSeconds,
      long logMaxBytes,
      long logOffset,
      List<Integer> networkPorts,
      List<String> allowlist,
      List<String> allowedImages,
      String sourceUrl,
      Instant deadline) {}

  /** Jobs to run now and builds the agent must stop. */
  public record ClaimResult(List<Job> jobs, List<Long> kill) {}

  /** The renewed lease, whether cancellation was requested, and the absolute deadline. */
  public record LeaseResult(boolean cancelRequested, Instant deadline) {}

  /** Whether a build-scoped write succeeded, missed, or came from the wrong process. */
  public enum WriteResult {
    OK,
    NOT_FOUND,
    SESSION_MISMATCH
  }

  /** A lease attempt and, when it succeeded, the renewed lease. */
  public record LeaseOutcome(WriteResult result, LeaseResult lease) {}

  /** Builder status and database time, so the agent can size its next heartbeat. */
  public record HeartbeatResult(
      String status, Instant serverTime, long leaseSeconds, long builderId) {}

  /** Another live process holds the builder's session. */
  public static class SessionConflict extends RuntimeException {
    public SessionConflict() {
      super("Another session is active");
    }
  }

  /** A claim, heartbeat, or session release from a builder process. */
  public ClaimResult claim(
      long builderId, String session, Integer slots, List<Long> running, boolean claimNew) {
    EntityManager em = Build.getEntityManager();
    Builder builder = em.find(Builder.class, builderId);
    if (builder == null || builder.status == Builder.Status.REVOKED) {
      throw new NotFoundException();
    }
    advisoryLock(em, builderId);
    em.refresh(builder);
    if (builder.status == Builder.Status.REVOKED) {
      throw new NotFoundException();
    }
    Instant dbNow = dbNow(em);
    List<Long> reported = running == null ? List.of() : running;
    Set<Long> kill = new LinkedHashSet<>();
    String previous = builder.activeSession;
    boolean newSession = previous != null && !previous.equals(session);
    if (newSession) {
      boolean live =
          builder.sessionHeartbeatAt != null
              && builder.sessionHeartbeatAt.isAfter(
                  dbNow.minus(Duration.ofSeconds(onlineWindowSeconds)));
      if (live) {
        throw new SessionConflict();
      }
      takeover(em, builderId, previous, session);
    }

    failAckedMissing(em, builderId, session, reported);
    addUnownedToKill(em, builderId, session, reported, kill);
    List<Job> jobs = new ArrayList<>();
    if (claimNew) {
      String replaySql =
          "select id from build where ownerid = ?1 and ownersession = ?2"
              + " and location = 'REMOTE' and status = 'RUNNING'"
              + " and executionackedat is null"
              + (reported.isEmpty() ? "" : " and id not in (" + notIn(reported) + ")");
      for (Long id : selectIds(em, replaySql, builderId, session)) {
        jobs.add(job(em, id, true));
      }
    }
    List<Long> claimedNow = new ArrayList<>();
    if (claimNew && builder.status != Builder.Status.DRAINING) {
      int active = countOwnedRunning(em, builderId);
      int free = Math.max(0, builder.slots - active);
      for (int i = 0; i < free; i++) {
        Long id = claimNext(em, builderId, builder.name, session);
        if (id == null) {
          break;
        }
        claimedNow.add(id);
        jobs.add(job(em, id, false));
      }
    }
    Runnable afterClaim = afterClaimHook;
    if (afterClaim != null) {
      afterClaim.run();
    }
    if (!newSession) {
      int touched =
          em.createNativeQuery(
                  "update builder set activesession = ?1, sessionheartbeatat = now(),"
                      + " lastseenat = now(),"
                      + " status = case when status = 'OFFLINE' then 'ONLINE' else status end,"
                      + " slots = coalesce(?2, slots)"
                      + " where id = ?3 and status <> 'REVOKED'")
              .setParameter(1, session)
              .setParameter(2, slots)
              .setParameter(3, builderId)
              .executeUpdate();
      if (touched == 0) {
        // Revoke committed after our claim UPDATE; the build-fail update in revoke could not see
        // this transaction's uncommitted claim, so fail the builds we just took. Throwing here
        // would roll that compensation back with the rest of the transaction, so return an empty
        // claim instead; the next request fails authentication because revoke cleared the
        // credential.
        revokeClaimedBuilds(em, builderId, session, claimedNow);
        return new ClaimResult(List.of(), List.of());
      }
    } else if (slots != null) {
      em.createNativeQuery("update builder set slots = ?1 where id = ?2")
          .setParameter(1, slots)
          .setParameter(2, builderId)
          .executeUpdate();
    }
    return new ClaimResult(List.copyOf(jobs), List.copyOf(kill));
  }

  /** Heartbeat reuses the same session/takeover rules but never claims new work. */
  HeartbeatResult heartbeat(long builderId, String session, Integer slots, List<Long> running) {
    claim(builderId, session, slots, running, false);
    EntityManager em = Build.getEntityManager();
    Object[] row =
        (Object[])
            em.createNativeQuery("select status, now() from builder where id = ?1")
                .setParameter(1, builderId)
                .getSingleResult();
    Runnable hook = heartbeatHook;
    if (hook != null) {
      hook.run();
    }
    return new HeartbeatResult(String.valueOf(row[0]), toInstant(row[1]), leaseSeconds, builderId);
  }

  /** Clears the active session when the agent shuts down cleanly and has no running builds. */
  boolean release(long builderId, String session) {
    EntityManager em = Build.getEntityManager();
    advisoryLock(em, builderId);
    int changed =
        em.createNativeQuery(
                "update builder set activesession = null, sessionheartbeatat = null"
                    + " where id = ?1 and activesession = ?2"
                    + " and not exists (select 1 from build where ownerid = ?1"
                    + " and location = 'REMOTE' and status = 'RUNNING')")
            .setParameter(1, builderId)
            .setParameter(2, session)
            .executeUpdate();
    return changed == 1;
  }

  /** Ack-before-start. Only an owned RUNNING remote build acknowledges. */
  WriteResult started(long buildId, long builderId, String session) {
    EntityManager em = Build.getEntityManager();
    int changed =
        em.createNativeQuery(
                "update build set executionackedat = coalesce(executionackedat, now()),"
                    + " leaseexpiresat = now() + make_interval(secs => ?1)"
                    + " where id = ?2 and ownerid = ?3 and ownersession = ?4"
                    + " and location = 'REMOTE' and status = 'RUNNING'")
            .setParameter(1, leaseSeconds)
            .setParameter(2, buildId)
            .setParameter(3, builderId)
            .setParameter(4, session)
            .executeUpdate();
    return writeResult(em, buildId, builderId, session, changed);
  }

  /** Extends the lease and reports cancellation/deadline. */
  LeaseOutcome lease(long buildId, long builderId, String session) {
    EntityManager em = Build.getEntityManager();
    int changed =
        em.createNativeQuery(
                "update build set leaseexpiresat = now() + make_interval(secs => ?1)"
                    + " where id = ?2 and ownerid = ?3 and ownersession = ?4"
                    + " and location = 'REMOTE' and status = 'RUNNING'")
            .setParameter(1, leaseSeconds)
            .setParameter(2, buildId)
            .setParameter(3, builderId)
            .setParameter(4, session)
            .executeUpdate();
    WriteResult result = writeResult(em, buildId, builderId, session, changed);
    if (result != WriteResult.OK) {
      return new LeaseOutcome(result, null);
    }
    Object[] row =
        (Object[])
            em.createNativeQuery("select cancelrequested, deadlineat from build where id = ?1")
                .setParameter(1, buildId)
                .getSingleResult();
    return new LeaseOutcome(
        WriteResult.OK, new LeaseResult(Boolean.TRUE.equals(row[0]), toInstant(row[1])));
  }

  /**
   * Completes an owned build and queues the webhook in the same transaction. A stale or duplicate
   * completion changes nothing.
   */
  WriteResult complete(
      long buildId,
      long builderId,
      String session,
      Build.Status status,
      Integer exitCode,
      String imageDigest,
      boolean logTruncated,
      String failureReason) {
    return complete(
        buildId,
        builderId,
        session,
        status,
        exitCode,
        imageDigest,
        logTruncated,
        failureReason,
        null,
        null,
        null,
        null);
  }

  /**
   * Completes an owned build and queues the webhook in the same transaction. A stale or duplicate
   * completion changes nothing. The server-set revision wins when present; metadata the agent
   * reports is stored when the corresponding value is absent.
   */
  WriteResult complete(
      long buildId,
      long builderId,
      String session,
      Build.Status status,
      Integer exitCode,
      String imageDigest,
      boolean logTruncated,
      String failureReason,
      String revision,
      String workflow,
      String image,
      String dockerfile) {
    EntityManager em = Build.getEntityManager();
    int changed =
        em.createNativeQuery(
                "update build set"
                    + " status = case when cancelrequested then 'CANCELLED' else ?1 end,"
                    + " exitcode = case when cancelrequested then null"
                    + " else cast(?2 as integer) end,"
                    + " imagedigest = ?3, logtruncated = ?4,"
                    + " failurereason = case when cancelrequested then null else ?5 end,"
                    + " revision = coalesce(revision, ?9),"
                    + " workflow = coalesce(?10, workflow),"
                    + " image = coalesce(?11, image),"
                    + " dockerfile = coalesce(?12, dockerfile),"
                    + " finishedat = now()"
                    + " where id = ?6 and ownerid = ?7 and ownersession = ?8"
                    + " and location = 'REMOTE' and status = 'RUNNING'")
            .setParameter(1, status.name())
            .setParameter(2, exitCode)
            .setParameter(3, imageDigest)
            .setParameter(4, logTruncated)
            .setParameter(5, failureReason)
            .setParameter(6, buildId)
            .setParameter(7, builderId)
            .setParameter(8, session)
            .setParameter(9, revision)
            .setParameter(10, workflow)
            .setParameter(11, image)
            .setParameter(12, dockerfile)
            .executeUpdate();
    WriteResult result = writeResult(em, buildId, builderId, session, changed);
    if (result != WriteResult.OK) {
      return result;
    }
    WebhookService.enqueue(buildId);
    notifications.enqueueBuildFinished(buildId);
    return WriteResult.OK;
  }

  // --- internals ------------------------------------------------------------------------------

  /**
   * A zero-row conditional update is either a bad id or a different process on the same builder.
   * The latter must be SESSION_MISMATCH so the old process stops writing and kills its containers.
   */
  private static WriteResult writeResult(
      EntityManager em, long buildId, long builderId, String session, int changed) {
    if (changed == 1) {
      return WriteResult.OK;
    }
    @SuppressWarnings("unchecked")
    List<Object[]> rows =
        em.createNativeQuery(
                "select ownerid, ownersession, location, status from build where id = ?1")
            .setParameter(1, buildId)
            .getResultList();
    if (rows.isEmpty()) {
      return WriteResult.NOT_FOUND;
    }
    Object[] row = rows.get(0);
    Long ownerId = row[0] == null ? null : ((Number) row[0]).longValue();
    String ownerSession = (String) row[1];
    boolean runningRemote = "REMOTE".equals(row[2]) && "RUNNING".equals(row[3]);
    if (ownerId != null
        && ownerId == builderId
        && runningRemote
        && ownerSession != null
        && !ownerSession.equals(session)) {
      return WriteResult.SESSION_MISMATCH;
    }
    return WriteResult.NOT_FOUND;
  }

  private void takeover(EntityManager em, long builderId, String previous, String session) {
    em.createNativeQuery(
            "update build set status = 'FAILED', failurereason = ?1, finishedat = now()"
                + " where ownerid = ?2 and ownersession = ?3 and location = 'REMOTE'"
                + " and status = 'RUNNING' and executionackedat is not null")
        .setParameter(1, RESTARTED)
        .setParameter(2, builderId)
        .setParameter(3, previous)
        .executeUpdate();
    em.createNativeQuery(
            "update build set ownersession = ?1"
                + " where ownerid = ?2 and ownersession = ?3 and location = 'REMOTE'"
                + " and status = 'RUNNING' and executionackedat is null")
        .setParameter(1, session)
        .setParameter(2, builderId)
        .setParameter(3, previous)
        .executeUpdate();
    em.createNativeQuery(
            "update builder set activesession = ?1, sessionheartbeatat = now()"
                + " where id = ?2 and status <> 'REVOKED'")
        .setParameter(1, session)
        .setParameter(2, builderId)
        .executeUpdate();
  }

  private void revokeClaimedBuilds(
      EntityManager em, long builderId, String session, List<Long> claimed) {
    if (claimed.isEmpty()) {
      return;
    }
    em.createNativeQuery(
            "update build set status = 'FAILED', failurereason = 'Builder revoked',"
                + " finishedat = now() where ownerid = ?1 and ownersession = ?2"
                + " and location = 'REMOTE' and status = 'RUNNING'"
                + " and id in ("
                + notIn(claimed)
                + ")")
        .setParameter(1, builderId)
        .setParameter(2, session)
        .executeUpdate();
  }

  private void failAckedMissing(
      EntityManager em, long builderId, String session, List<Long> reported) {
    String notIn = notIn(reported);
    String sql =
        "update build set status = 'FAILED', failurereason = ?1, finishedat = now()"
            + " where ownerid = ?2 and ownersession = ?3 and location = 'REMOTE'"
            + " and status = 'RUNNING' and executionackedat is not null"
            + " and leaseexpiresat is not null and leaseexpiresat < now()"
            + (notIn.isEmpty() ? "" : " and id not in (" + notIn + ")");
    var query = em.createNativeQuery(sql).setParameter(1, RESTARTED);
    query.setParameter(2, builderId).setParameter(3, session);
    query.executeUpdate();
  }

  private void addUnownedToKill(
      EntityManager em, long builderId, String session, List<Long> reported, Set<Long> kill) {
    if (reported.isEmpty()) {
      return;
    }
    @SuppressWarnings("unchecked")
    List<Object[]> rows =
        em.createNativeQuery(
                "select id, ownerid, ownersession, location, status from build where id in ("
                    + notIn(reported)
                    + ")")
            .getResultList();
    Set<Long> known = new java.util.HashSet<>();
    for (Object[] row : rows) {
      long id = ((Number) row[0]).longValue();
      known.add(id);
      Long ownerId = row[1] == null ? null : ((Number) row[1]).longValue();
      String ownerSession = (String) row[2];
      boolean remoteRunning = "REMOTE".equals(row[3]) && "RUNNING".equals(row[4]);
      boolean ownedByThisSession =
          ownerId != null
              && ownerId == builderId
              && ownerSession != null
              && ownerSession.equals(session);
      // A terminal build has already been dropped by the agent. Re-sending kill would make it
      // chase an id it completed, so only live builds (and unknown ids) are echoed.
      if (remoteRunning && !ownedByThisSession) {
        kill.add(id);
      }
    }
    for (Long id : reported) {
      if (!known.contains(id)) {
        kill.add(id);
      }
    }
  }

  private Long claimNext(EntityManager em, long builderId, String builderName, String session) {
    String sql =
        "select b.id from build b left join project p on p.id = b.projectid"
            + " where b.status = 'QUEUED' and b.location = 'REMOTE'"
            + " and b.trigger <> 'PULL_REQUEST'"
            + (allowPrivateProjects ? "" : " and p.privateRepository is not true")
            + " order by b.requestedat, b.id limit 1";
    @SuppressWarnings("unchecked")
    List<Number> ids = em.createNativeQuery(sql).getResultList();
    if (ids.isEmpty()) {
      return null;
    }
    long id = ids.get(0).longValue();
    Runnable hook = claimUpdateHook;
    if (hook != null) {
      hook.run();
    }
    int changed =
        em.createNativeQuery(
                "update build set status = 'RUNNING', startedat = coalesce(startedat, now()),"
                    + " ownerid = ?1, ownersession = ?2, builderdisplayname = ?3,"
                    + " leaseexpiresat = now() + make_interval(secs => ?4),"
                    + " deadlineat = coalesce(deadlineat, now() + make_interval(secs => ?5))"
                    + " where id = ?6 and status = 'QUEUED' and location = 'REMOTE'"
                    + " and exists (select 1 from builder where id = ?1"
                    + " and status in ('ONLINE', 'OFFLINE'))")
            .setParameter(1, builderId)
            .setParameter(2, session)
            .setParameter(3, builderName)
            .setParameter(4, leaseSeconds)
            .setParameter(5, deadlineSeconds())
            .setParameter(6, id)
            .executeUpdate();
    return changed == 1 ? id : null;
  }

  private Job job(EntityManager em, long id, boolean replayed) {
    Build build = em.find(Build.class, id);
    Settings s = Settings.current();
    Limits limits =
        new Limits(
            value(s.maxCheckoutMib, 1024),
            value(s.maxCheckoutFiles, 100000),
            value(s.maxBuildMemoryMib, 1024),
            value(s.maxBuildCpus, 1),
            value(s.maxBuildPids, 512));
    int timeout = s.buildTimeoutMinutes != null ? s.buildTimeoutMinutes : defaultTimeoutMinutes;
    return new Job(
        id,
        replayed,
        build.branch,
        build.revision,
        limits,
        timeout * 60L,
        logMaxBytes,
        logs.size(id),
        List.copyOf(RepositoryUrls.parsePorts(networkPorts)),
        NetworkHost.allowlist().entries(),
        AllowedImage.<AllowedImage>listAll().stream().map(i -> i.name).toList(),
        "/api/builder/builds/" + id + "/source",
        build.deadlineAt);
  }

  private long deadlineSeconds() {
    int timeout =
        Settings.current().buildTimeoutMinutes != null
            ? Settings.current().buildTimeoutMinutes
            : defaultTimeoutMinutes;
    return timeout * 60L;
  }

  private static int value(Integer value, int fallback) {
    return value == null ? fallback : value;
  }

  private int countOwnedRunning(EntityManager em, long builderId) {
    return ((Number)
            em.createNativeQuery(
                    "select count(*) from build where ownerid = ?1 and location = 'REMOTE'"
                        + " and status = 'RUNNING'")
                .setParameter(1, builderId)
                .getSingleResult())
        .intValue();
  }

  @SuppressWarnings("unchecked")
  private static List<Long> selectIds(EntityManager em, String sql, Object... params) {
    var query = em.createNativeQuery(sql);
    for (int i = 0; i < params.length; i++) {
      query.setParameter(i + 1, params[i]);
    }
    List<Number> rows = query.getResultList();
    List<Long> ids = new ArrayList<>(rows.size());
    for (Number row : rows) {
      ids.add(row.longValue());
    }
    return ids;
  }

  private static String notIn(List<Long> ids) {
    if (ids == null || ids.isEmpty()) {
      return "";
    }
    StringBuilder sql = new StringBuilder();
    for (int i = 0; i < ids.size(); i++) {
      if (i > 0) {
        sql.append(',');
      }
      sql.append(ids.get(i));
    }
    return sql.toString();
  }

  private static Instant dbNow(EntityManager em) {
    return toInstant(em.createNativeQuery("select now()").getSingleResult());
  }

  private static Instant toInstant(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Instant instant) {
      return instant;
    }
    if (value instanceof java.time.OffsetDateTime offset) {
      return offset.toInstant();
    }
    return ((java.sql.Timestamp) value).toInstant();
  }

  private static void advisoryLock(EntityManager em, long builderId) {
    em.createNativeQuery("select pg_advisory_xact_lock(hashtext(?1)::bigint)")
        .setParameter(1, "cisys-builder-" + builderId)
        .getSingleResult();
  }
}
