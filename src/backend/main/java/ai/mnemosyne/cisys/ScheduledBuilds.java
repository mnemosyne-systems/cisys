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
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Queues the builds of due {@link BuildSchedule}s while {@link Settings#schedulesEnabled} is on,
 * whatever the polling settings are. A schedule fetches the project's mirror, pins the branch tip
 * and queues it with {@link Build.Trigger#SCHEDULE}. Each slot fires at most once, up to {@code
 * cisys.schedule.max-delay} late; older slots are dropped. Advancing {@code lastFiredAt} and
 * inserting the build commit together under {@link BuildRunner#lockQueue()}, so concurrent ticks
 * never double-queue. A failed fetch leaves the slot un-marked for retry until then; active builds,
 * missing branches, missing workflows and a full queue advance {@code lastFiredAt} and log once.
 */
@ApplicationScoped
public class ScheduledBuilds {
  @Inject RepositoryMirror mirrors;
  @Inject BuildRunner builds;
  @Inject ProjectCredentials credentials;

  /** How late a slot may still fire; must outlast slow ticks and brief fetch failures. */
  @ConfigProperty(name = "cisys.schedule.max-delay", defaultValue = "1h")
  Duration maxDelay;

  /** Runs between the claim and the build insert; tests throw here to simulate a crash. */
  Runnable beforeInsert = () -> {};

  /** Schedules already warned about a skipped run; logged once until a run is queued. */
  final Set<Long> warned = ConcurrentHashMap.newKeySet();

  private enum Outcome {
    QUEUED,
    CONFLICT,
    SKIPPED_ACTIVE
  }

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

  /** Queues every enabled schedule due at {@code now}; nothing while scheduled builds are off. */
  public int run(Instant now) {
    if (!QuarkusTransaction.requiringNew().call(() -> Settings.current().schedulesEnabled)) {
      return 0;
    }
    List<BuildSchedule> enabled =
        QuarkusTransaction.requiringNew()
            .call(() -> BuildSchedule.<BuildSchedule>list("enabled = true order by id"));
    int queued = 0;
    for (BuildSchedule schedule : enabled) {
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
    Instant slot;
    Instant next;
    try {
      Cron parsed = Cron.parse(schedule.cron);
      ZoneId zone = ZoneId.of(schedule.timeZone);
      slot = parsed.mostRecentAtOrBefore(now, zone);
      next = parsed.next(now, zone);
    } catch (RuntimeException e) {
      warn(schedule, "has an invalid cron expression or time zone");
      return false;
    }
    if (slot == null || next == null) {
      return false;
    }
    if (slot.isBefore(now.minus(maxDelay))) {
      if (!schedule.nextRunAt.isAfter(now)) {
        // For #229, refresh the advertised slot if the schedule still matches the values read.
        QuarkusTransaction.requiringNew()
            .run(() ->
                BuildSchedule.update(
                    "nextRunAt = ?1 where id = ?2 and enabled = true and nextRunAt = ?3"
                        + " and cron = ?4 and timeZone = ?5",
                    next,
                    schedule.id,
                    schedule.nextRunAt,
                    schedule.cron,
                    schedule.timeZone));
      }
      return false;
    }
    if (schedule.lastFiredAt != null && !schedule.lastFiredAt.isBefore(slot)) {
      return false;
    }
    Project project =
        QuarkusTransaction.requiringNew().call(() -> Project.<Project>findById(schedule.projectId));
    if (project == null) {
      return false;
    }
    if (project.privateRepository && !credentials.configured(project)) {
      warn(schedule, "skipped: the private project has no credential");
      advance(schedule.id, slot, next);
      return false;
    }
    if (QuarkusTransaction.requiringNew().call(() -> hasActiveBuild(project.id, schedule.branch))) {
      warn(schedule, "skipped: its previous build has not finished");
      advance(schedule.id, slot, next);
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
      warn(schedule, "could not fetch the repository; will retry until " + slot.plus(maxDelay));
      return false;
    } finally {
      lock.unlock();
    }
    if (tip == null) {
      advance(schedule.id, slot, next);
      return false;
    }
    String pinned = tip;
    try {
      Outcome outcome =
          QuarkusTransaction.requiringNew()
              .call(() -> {
                BuildRunner.lockQueue();
                if (!claim(schedule.id, slot, next)) {
                  return Outcome.CONFLICT;
                }
                if (hasActiveBuild(project.id, schedule.branch)) {
                  return Outcome.SKIPPED_ACTIVE;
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
                    "schedule#" + schedule.id,
                    null,
                    null);
                return Outcome.QUEUED;
              });
      if (outcome == Outcome.QUEUED) {
        warned.remove(schedule.id);
        return true;
      }
      if (outcome == Outcome.SKIPPED_ACTIVE) {
        warn(schedule, "skipped: its previous build has not finished");
      }
      return false;
    } catch (NotFoundException e) {
      return false;
    } catch (WebApplicationException e) {
      if (CommitPoller.queueFull(e)) {
        warn(schedule, "skipped: the build queue is full");
        advance(schedule.id, slot, next);
        return false;
      }
      throw e;
    }
  }

  /** Whether a scheduled build of this project and branch is still queued or running. */
  private static boolean hasActiveBuild(Long projectId, String branch) {
    return Build.count(
            "projectId = ?1 and branch = ?2 and trigger = ?3 and status in ?4",
            projectId,
            branch,
            Build.Trigger.SCHEDULE,
            List.of(Build.Status.QUEUED, Build.Status.RUNNING))
        > 0;
  }

  /** Claims {@code slot} only if the schedule is still enabled and has not fired it yet. */
  private static boolean claim(Long id, Instant slot, Instant next) {
    return BuildSchedule.update(
            "lastFiredAt = ?1, nextRunAt = ?2 where id = ?3 and enabled = true"
                + " and (lastFiredAt is null or lastFiredAt < ?1)",
            slot,
            next,
            id)
        == 1;
  }

  /** Marks {@code slot} handled in a transaction of its own. */
  private static void advance(Long id, Instant slot, Instant next) {
    QuarkusTransaction.requiringNew().run(() -> claim(id, slot, next));
  }

  private void warn(BuildSchedule schedule, String message) {
    if (warned.add(schedule.id)) {
      Log.warnf("Schedule %d of project %d %s", schedule.id, schedule.projectId, message);
    }
  }
}
