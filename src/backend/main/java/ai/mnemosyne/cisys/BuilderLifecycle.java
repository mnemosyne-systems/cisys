/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.util.List;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Wires the ownership reaper and builder presence to the server clock. Presence is inert when the
 * builder feature is off, but the reaper keeps running so disabling builders cannot leave a remote
 * build RUNNING forever: agents can no longer renew its lease, so it must still expire.
 */
@ApplicationScoped
public class BuilderLifecycle {
  private static final Logger LOG = Logger.getLogger(BuilderLifecycle.class);

  @ConfigProperty(name = "cisys.builders.enabled", defaultValue = "false")
  boolean enabled;

  @ConfigProperty(name = "cisys.builders.online-window-seconds", defaultValue = "45")
  long onlineWindowSeconds = 45;

  @Inject BuildOwnership ownership;
  @Inject RemoteEligibility remoteEligibility;
  @Inject NotificationService notifications;

  /** Test seams: the same code path the scheduler calls. */
  boolean enabled() {
    return enabled;
  }

  void setEnabled(boolean value) {
    enabled = value;
  }

  /**
   * A restarted server gives agents one startup grace to reconnect. Extending the lease of every
   * RUNNING REMOTE build once at boot means the reaper cannot fail a build before the agent has had
   * the documented window to claim its session again. LOCAL (server-owned) builds are left to
   * {@link BuildRunner#recover}, exactly as before.
   */
  void startup(@Observes StartupEvent event) {
    if (!enabled) {
      return;
    }
    int extended =
        QuarkusTransaction.requiringNew()
            .call(() ->
                Build.getEntityManager()
                    .createNativeQuery(
                        "update build set leaseexpiresat = now() + make_interval(secs => ?1)"
                            + " where location = 'REMOTE' and status = 'RUNNING'"
                            + " and leaseexpiresat is not null")
                    .setParameter(1, BuildOwnership.STARTUP_GRACE.toSeconds())
                    .executeUpdate());
    if (extended > 0) {
      LOG.infof("Extended the lease of %d running remote builds by the startup grace", extended);
    }
  }

  /** The reaper tick. Inert when no remote build is running, even when builders are disabled. */
  @Scheduled(
      every = "{cisys.builders.reaper.every:1s}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void reap() {
    try {
      // A queued remote build the server can no longer serve would otherwise wait forever. This is
      // state-based, not a timeout: it only fails builds that are provably unclaimable now.
      int ineligible = failIneligibleQueued();
      if (ineligible > 0) {
        LOG.infof("Failed %d remote builds that are no longer eligible", ineligible);
      }
      if (!remoteRunning()) {
        return;
      }
      int reaped = ownership.reap(BuildOwnership.STARTUP_GRACE, BuildOwnership.REAPER_GRACE);
      if (reaped > 0) {
        LOG.infof("Reaped %d remote builds with an expired lease or deadline", reaped);
      }
    } catch (RuntimeException e) {
      LOG.error("Remote build reaper failed; will retry", e);
    }
  }

  /**
   * Fails QUEUED REMOTE builds that can never be claimed under the current configuration: every one
   * when builders are disabled, or the private-project ones when private remote builds are off.
   * Each row is flipped with a conditional update, and only the winner queues the webhook.
   */
  @SuppressWarnings("unchecked")
  int failIneligibleQueued() {
    final String reason;
    final String sql;
    if (!enabled) {
      reason = RemoteEligibility.DISABLED;
      sql = "select id from build where status = 'QUEUED' and location = 'REMOTE'";
    } else if (!remoteEligibility.allowPrivateProjects()) {
      reason = RemoteEligibility.PRIVATE;
      sql =
          "select b.id from build b join project p on p.id = b.projectid"
              + " where b.status = 'QUEUED' and b.location = 'REMOTE'"
              + " and p.privaterepository is true";
    } else {
      return 0;
    }
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          EntityManager em = Build.getEntityManager();
          List<Number> ids = em.createNativeQuery(sql).getResultList();
          int failed = 0;
          for (Number number : ids) {
            long id = number.longValue();
            int changed =
                em.createNativeQuery(
                        "update build set status = 'FAILED', failurereason = ?1,"
                            + " finishedat = now()"
                            + " where id = ?2 and status = 'QUEUED' and location = 'REMOTE'")
                    .setParameter(1, reason)
                    .setParameter(2, id)
                    .executeUpdate();
            if (changed == 1) {
              failed++;
              WebhookService.enqueue(id);
              notifications.enqueueBuildFinished(id);
            }
          }
          return failed;
        });
  }

  /**
   * Presence only: a builder whose session stopped heart-beating becomes OFFLINE. This never fails
   * its builds; the lease reaper does that after the documented lease and reaper grace.
   */
  @Scheduled(
      every = "{cisys.builders.presence.every:5s}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void presence() {
    if (!enabled) {
      return;
    }
    try {
      int changed = QuarkusTransaction.requiringNew().call(this::markOffline);
      if (changed > 0) {
        LOG.infof("Marked %d builders OFFLINE after the heartbeat window", changed);
      }
    } catch (RuntimeException e) {
      LOG.error("Builder presence sweep failed; will retry", e);
    }
  }

  int markOffline() {
    return Build.getEntityManager()
        .createNativeQuery(
            "update builder set status = 'OFFLINE'"
                + " where status = 'ONLINE'"
                + " and (sessionheartbeatat is null"
                + " or sessionheartbeatat < now() - make_interval(secs => ?1))")
        .setParameter(1, onlineWindowSeconds)
        .executeUpdate();
  }

  private boolean remoteRunning() {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            ((Number)
                        Build.getEntityManager()
                            .createNativeQuery(
                                "select count(*) from build where location = 'REMOTE'"
                                    + " and status = 'RUNNING'")
                            .getSingleResult())
                    .longValue()
                > 0);
  }

  /** The documented worst-case detection time of a lost builder. */
  static Duration detectionTime(Duration lease, Duration reaperGrace) {
    return lease.plus(reaperGrace);
  }
}
