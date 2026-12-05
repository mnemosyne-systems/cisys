/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.logging.Log;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Queues the builds of due {@link BuildSchedule}s while {@link Settings#schedulesEnabled} is on,
 * whatever the polling settings are. A schedule fetches the project's mirror, pins the branch tip
 * and queues it with {@link Build.Trigger#SCHEDULE}. Moving {@code nextRunAt} forward and inserting
 * the build commit together, so two instances never queue the same run and a run whose build never
 * commits stays due. A full queue or a failed fetch leaves the run due for the next tick; anything
 * else skips the run.
 */
@ApplicationScoped
public class ScheduledBuilds {
  @Inject RepositoryMirror mirrors;
  @Inject BuildRunner builds;
  @Inject ProjectCredentials credentials;

  /** Runs between the claim and the build insert; tests throw here to simulate a crash. */
  Runnable beforeInsert = () -> {};

  /** Schedules already warned about a skipped run; logged once until a run is queued. */
  private final Set<Long> warned = ConcurrentHashMap.newKeySet();

  @Scheduled(
      every = "{cisys.schedule.tick:30s}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void scheduled() {
    try {
      run(Instant.now());
    } catch (RuntimeException e) {
      Log.error("Scheduled builds failed", e);
    }
  }

  /** Queues every schedule due at {@code now}; nothing while scheduled builds are off. */
  public int run(Instant now) {
    if (!QuarkusTransaction.requiringNew().call(() -> Settings.current().schedulesEnabled)) {
      return 0;
    }
    List<BuildSchedule> due =
        QuarkusTransaction.requiringNew()
            .call(
                () -> BuildSchedule.<BuildSchedule>list("nextRunAt <= ?1 order by nextRunAt", now));
    int queued = 0;
    for (BuildSchedule schedule : due) {
      try {
        if (fire(schedule, now)) {
          queued++;
        }
      } catch (RuntimeException e) {
        Log.errorf(e, "Schedule %d failed; will retry", schedule.id);
      }
    }
    return queued;
  }

  private boolean fire(BuildSchedule schedule, Instant now) {
    Instant next;
    try {
      next = Cron.parse(schedule.cron).next(now, ZoneId.of(schedule.timeZone));
    } catch (RuntimeException e) {
      warn(schedule, "has an invalid cron expression or time zone");
      return false;
    }
    if (next == null) {
      return false;
    }
    Project project =
        QuarkusTransaction.requiringNew().call(() -> Project.<Project>findById(schedule.projectId));
    if (project == null) {
      return false;
    }
    if (project.privateRepository && !credentials.configured(project)) {
      warn(schedule, "skipped: the private project has no credential");
      move(schedule.id, schedule.nextRunAt, next);
      return false;
    }
    if (running(schedule)) {
      Log.debugf("Schedule %d skipped: its previous build has not finished", schedule.id);
      move(schedule.id, schedule.nextRunAt, next);
      return false;
    }
    String tip;
    ReentrantLock lock = mirrors.lock(project.id);
    lock.lock();
    try {
      mirrors.fetch(project);
      tip = mirrors.tip(project.id, schedule.branch);
      if (tip == null) {
        warn(schedule, "skipped: branch " + schedule.branch + " does not exist");
      } else if (!mirrors.hasFile(project.id, tip, Workflow.PATH)) {
        warn(schedule, "skipped: branch " + schedule.branch + " has no workflow file");
        tip = null;
      }
    } catch (RepositoryMirror.TooLargeException e) {
      warn(schedule, "skipped: " + e.getMessage());
      tip = null;
    } catch (Exception e) {
      warn(schedule, "could not fetch the repository; will retry");
      return false;
    } finally {
      lock.unlock();
    }
    if (tip == null) {
      move(schedule.id, schedule.nextRunAt, next);
      return false;
    }
    String pinned = tip;
    try {
      boolean queued =
          QuarkusTransaction.requiringNew()
              .call(() -> {
                if (!claim(schedule.id, schedule.nextRunAt, next)) {
                  return false;
                }
                beforeInsert.run();
                builds.insert(
                    project.id,
                    "schedule",
                    project.repositoryUrl,
                    schedule.branch,
                    credentials.snapshotRef(project),
                    pinned,
                    Build.Trigger.SCHEDULE,
                    "schedule",
                    null,
                    null);
                return true;
              });
      if (queued) {
        warned.remove(schedule.id);
      }
      return queued;
    } catch (NotFoundException e) {
      return false;
    } catch (WebApplicationException e) {
      if (CommitPoller.queueFull(e)) {
        Log.debugf("Schedule %d: the build queue is full; will retry", schedule.id);
        return false;
      }
      throw e;
    }
  }

  /** Whether the previous scheduled build of this branch is still queued or running. */
  private static boolean running(BuildSchedule schedule) {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            Build.count(
                    "projectId = ?1 and branch = ?2 and trigger = ?3 and status in ?4",
                    schedule.projectId,
                    schedule.branch,
                    Build.Trigger.SCHEDULE,
                    List.of(Build.Status.QUEUED, Build.Status.RUNNING))
                > 0);
  }

  /** Moves {@code nextRunAt} only if it still holds {@code from}; false when another tick won. */
  private static boolean claim(Long id, Instant from, Instant to) {
    return BuildSchedule.update("nextRunAt = ?1 where id = ?2 and nextRunAt = ?3", to, id, from)
        == 1;
  }

  /** Skips the run in a transaction of its own. */
  private static void move(Long id, Instant from, Instant to) {
    QuarkusTransaction.requiringNew().run(() -> claim(id, from, to));
  }

  private void warn(BuildSchedule schedule, String message) {
    if (warned.add(schedule.id)) {
      Log.warnf("Schedule %d of project %d %s", schedule.id, schedule.projectId, message);
    }
  }
}
