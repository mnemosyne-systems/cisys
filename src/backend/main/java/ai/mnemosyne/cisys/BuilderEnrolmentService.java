/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The builder registry: issue single-use enrolment tokens, exchange them for credentials, and apply
 * the admin drain/revoke/delete actions. Every state change is a conditional update so a revoked or
 * deleted builder cannot come back through a stale request.
 */
@ApplicationScoped
public class BuilderEnrolmentService {
  /** How long an issued enrolment token stays valid. */
  static final Duration TOKEN_TTL = Duration.ofHours(24);

  @Inject SourceArchiveService sourceArchives;
  @Inject NotificationService notifications;

  /** The raw token and the builder it belongs to; only the caller may show the token. */
  record Issued(Builder builder, String token) {}

  /** The credential returned once from {@link #enrol}. */
  record Enrolment(Long builderId, String builderName, String credential) {}

  /** Whether the caller revoked the builder, and the running builds it terminated. */
  record Revocation(boolean revoked, List<Long> terminatedBuilds) {}

  /** Creates the single-use token in the caller's transaction. */
  Issued issueToken(Builder builder) {
    String token = BuilderTokens.newToken();
    BuilderEnrolment enrolment = new BuilderEnrolment();
    enrolment.builderId = builder.id;
    enrolment.tokenHash = BuilderTokens.hash(token);
    enrolment.createdAt = Instant.now();
    enrolment.expiresAt = enrolment.createdAt.plus(TOKEN_TTL);
    enrolment.persist();
    return new Issued(builder, token);
  }

  /**
   * Exchanges an enrolment token for a credential. The token is consumed by a conditional update,
   * so two concurrent exchanges cannot both succeed. Returns {@code null} for an unknown, expired,
   * used, revoked, or draining builder.
   */
  Enrolment enrol(String token, String version, Integer slots) {
    if (token == null || token.isBlank()) {
      return null;
    }
    String hash = BuilderTokens.hash(token);
    return QuarkusTransaction.requiringNew().call(() -> enrolInTransaction(hash, version, slots));
  }

  Enrolment enrolInTransaction(String hash, String version, Integer slots) {
    EntityManager em = Build.getEntityManager();
    var ids =
        em.createNativeQuery(
                "select builderid from builderenrolment"
                    + " where tokenhash = ?1 and usedat is null and expiresat > now()")
            .setParameter(1, hash)
            .getResultList();
    if (ids.isEmpty()) {
      return null;
    }
    long builderId = ((Number) ids.get(0)).longValue();
    int changed =
        em.createNativeQuery(
                "update builderenrolment set usedat = now()"
                    + " where tokenhash = ?1 and usedat is null and expiresat > now()")
            .setParameter(1, hash)
            .executeUpdate();
    if (changed != 1) {
      return null;
    }
    Builder builder = em.find(Builder.class, builderId);
    if (builder == null
        || builder.status == Builder.Status.REVOKED
        || builder.status == Builder.Status.DRAINING) {
      return null;
    }
    String credential = BuilderTokens.newToken();
    int boundedSlots = slots == null ? builder.slots : slots;
    int applied =
        em.createNativeQuery(
                "update builder set credentialhash = ?1, status = 'ONLINE',"
                    + " version = ?2, slots = ?3, lastseenat = now()"
                    + " where id = ?4 and status in ('PENDING', 'OFFLINE', 'ONLINE')")
            .setParameter(1, BuilderTokens.hash(credential))
            .setParameter(2, version)
            .setParameter(3, boundedSlots)
            .setParameter(4, builderId)
            .executeUpdate();
    if (applied != 1) {
      return null;
    }
    return new Enrolment(builderId, builder.name, credential);
  }

  /** Resolves an Authorization bearer credential. Returns {@code null} when it is not valid. */
  Builder authenticated(String credential) {
    if (credential == null || credential.isBlank()) {
      return null;
    }
    return Builder.find(
            "credentialHash = ?1 and status in ('ONLINE', 'OFFLINE', 'DRAINING')",
            BuilderTokens.hash(credential))
        .firstResult();
  }

  /** Stops new claims but lets running builds finish. */
  boolean drain(long id) {
    return QuarkusTransaction.requiringNew().call(() -> drainInTransaction(id));
  }

  boolean drainInTransaction(long id) {
    return Build.getEntityManager()
            .createNativeQuery(
                "update builder set status = 'DRAINING'"
                    + " where id = ?1 and status in ('PENDING', 'ONLINE', 'OFFLINE')")
            .setParameter(1, id)
            .executeUpdate()
        == 1;
  }

  /**
   * Clears the credential and ends the builder's running builds. A build that was already
   * cancellation-requested is recorded as CANCELLED, exactly like the reaper.
   */
  boolean revoke(long id) {
    return QuarkusTransaction.requiringNew().call(() -> revokeInTransaction(id)).revoked();
  }

  Revocation revokeInTransaction(long id) {
    EntityManager em = Build.getEntityManager();
    int changed =
        em.createNativeQuery(
                "update builder set status = 'REVOKED', credentialhash = null,"
                    + " revokedat = now(), activesession = null, sessionheartbeatat = null"
                    + " where id = ?1 and status <> 'REVOKED'")
            .setParameter(1, id)
            .executeUpdate();
    if (changed == 0) {
      return new Revocation(false, List.of());
    }
    List<Long> terminated = terminateRunningBuilds(em, id);
    return new Revocation(true, terminated);
  }

  /**
   * Ends each running build owned by the builder with its own conditional update, so exactly one
   * process flips it, queues its webhook and schedules its source-archive cleanup.
   */
  @SuppressWarnings("unchecked")
  private List<Long> terminateRunningBuilds(EntityManager em, long builderId) {
    List<Number> ids =
        em.createNativeQuery(
                "select id from build where ownerid = ?1 and location = 'REMOTE'"
                    + " and status = 'RUNNING'")
            .setParameter(1, builderId)
            .getResultList();
    List<Long> terminated = new ArrayList<>();
    for (Number number : ids) {
      long buildId = number.longValue();
      int changed =
          em.createNativeQuery(
                  "update build set"
                      + " status = case when cancelrequested then 'CANCELLED' else 'FAILED' end,"
                      + " failurereason = case when cancelrequested"
                      + " then 'Builder revoked after cancellation' else 'Builder revoked' end,"
                      + " finishedat = now()"
                      + " where id = ?1 and ownerid = ?2 and location = 'REMOTE'"
                      + " and status = 'RUNNING'")
              .setParameter(1, buildId)
              .setParameter(2, builderId)
              .executeUpdate();
      if (changed == 1) {
        terminated.add(buildId);
        WebhookService.enqueue(buildId);
        notifications.enqueueBuildFinished(buildId);
        sourceArchives.deleteAfterCommit(buildId);
      }
    }
    return terminated;
  }

  /** Deletes a builder only when none of its builds is still running. */
  boolean delete(long id) {
    return QuarkusTransaction.requiringNew().call(() -> deleteInTransaction(id));
  }

  boolean deleteInTransaction(long id) {
    EntityManager em = Build.getEntityManager();
    Builder builder = em.find(Builder.class, id);
    if (builder == null) {
      return false;
    }
    long running =
        ((Number)
                em.createNativeQuery(
                        "select count(*) from build"
                            + " where ownerid = ?1 and location = 'REMOTE' and status = 'RUNNING'")
                    .setParameter(1, id)
                    .getSingleResult())
            .longValue();
    if (running > 0) {
      throw new IllegalStateException("The builder still has running builds");
    }
    em.createNativeQuery("delete from builderenrolment where builderid = ?1")
        .setParameter(1, id)
        .executeUpdate();
    em.remove(builder);
    return true;
  }
}
