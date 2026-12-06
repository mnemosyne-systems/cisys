/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.hibernate.orm.panache.Panache;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

/** A project's build schedules. Project LEADs and admins only, like the rest of its settings. */
@Path("/api/projects/{id}/schedules")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Authenticated
public class BuildScheduleResource {
  @Inject ProjectAccess access;
  @Inject AuditService audit;

  static final int MAX_PER_PROJECT = 20;

  /** A schedule to create or the new values of one. A blank time zone means UTC. */
  public record ScheduleInput(String branch, String cron, String timeZone) {}

  /** A schedule and the next time it is due. */
  public record ScheduleResponse(
      Long id, String branch, String cron, String timeZone, Instant nextRunAt) {}

  /** Whether scheduled builds are on, and the project's schedules. */
  public record ScheduleList(boolean enabled, List<ScheduleResponse> schedules) {}

  /** The project's schedules, oldest first, and whether scheduled builds are on. */
  @GET
  public ScheduleList list(@PathParam("id") Long id) {
    Project project = access.editable(id);
    return new ScheduleList(
        Settings.current().schedulesEnabled,
        BuildSchedule.<BuildSchedule>list("projectId = ?1 order by id", project.id).stream()
            .map(BuildScheduleResource::response)
            .toList());
  }

  /** Adds a schedule; 400 when the input is invalid or the project has too many. */
  @POST
  @Transactional
  @Audited(
      action = AuditAction.PROJECT_SCHEDULE_CREATE,
      target = AuditTargetType.BUILD_SCHEDULE,
      summary = "Create build schedule")
  public Response create(@PathParam("id") Long id, ScheduleInput input) {
    Project project = lock(id);
    requireEnabled();
    Valid valid = validate(input);
    if (BuildSchedule.count("projectId", project.id) >= MAX_PER_PROJECT) {
      throw badRequest("A project can have at most " + MAX_PER_PROJECT + " schedules");
    }
    BuildSchedule s = new BuildSchedule();
    s.projectId = project.id;
    apply(s, valid);
    s.persist();
    audit.success(
        AuditAction.PROJECT_SCHEDULE_CREATE,
        AuditTargetType.BUILD_SCHEDULE,
        s.id,
        s.branch,
        project,
        "Added a build schedule for " + s.branch,
        AuditDetails.of("branch", s.branch, "cron", s.cron, "timeZone", s.timeZone));
    return Response.status(201).entity(response(s)).build();
  }

  /** Changes a schedule; its next run is computed again from now. */
  @PUT
  @Path("/{scheduleId}")
  @Transactional
  @Audited(
      action = AuditAction.PROJECT_SCHEDULE_UPDATE,
      target = AuditTargetType.BUILD_SCHEDULE,
      summary = "Update build schedule")
  public ScheduleResponse update(
      @PathParam("id") Long id, @PathParam("scheduleId") Long scheduleId, ScheduleInput input) {
    Project project = access.editable(id);
    requireEnabled();
    BuildSchedule s = find(project, scheduleId);
    Valid valid = validate(input);
    String branch = s.branch, cron = s.cron, timeZone = s.timeZone;
    if (branch.equals(valid.branch)
        && cron.equals(valid.cron)
        && timeZone.equals(valid.zone.getId())) {
      return response(s);
    }
    apply(s, valid);
    audit.success(
        AuditAction.PROJECT_SCHEDULE_UPDATE,
        AuditTargetType.BUILD_SCHEDULE,
        s.id,
        s.branch,
        project,
        "Changed the build schedule for " + s.branch,
        AuditDetails.of(
            "branchBefore",
            branch,
            "branchAfter",
            s.branch,
            "cronBefore",
            cron,
            "cronAfter",
            s.cron,
            "timeZoneBefore",
            timeZone,
            "timeZoneAfter",
            s.timeZone));
    return response(s);
  }

  /** Removes a schedule. */
  @DELETE
  @Path("/{scheduleId}")
  @Transactional
  @Audited(
      action = AuditAction.PROJECT_SCHEDULE_DELETE,
      target = AuditTargetType.BUILD_SCHEDULE,
      summary = "Delete build schedule")
  public Response delete(@PathParam("id") Long id, @PathParam("scheduleId") Long scheduleId) {
    Project project = access.editable(id);
    BuildSchedule s = find(project, scheduleId);
    s.delete();
    audit.success(
        AuditAction.PROJECT_SCHEDULE_DELETE,
        AuditTargetType.BUILD_SCHEDULE,
        s.id,
        s.branch,
        project,
        "Removed the build schedule for " + s.branch,
        AuditDetails.of("branch", s.branch, "cron", s.cron, "timeZone", s.timeZone));
    return Response.noContent().build();
  }

  /**
   * Authorizes, then locks the project row so the per-project limit holds under concurrency. Only
   * create takes it: a scheduled build locks the schedule row before the project row.
   */
  private Project lock(Long id) {
    Project p = access.editable(id);
    Panache.getEntityManager().refresh(p, LockModeType.PESSIMISTIC_WRITE);
    return p;
  }

  /** Schedules can be removed while scheduled builds are off, but not added or changed. */
  private static void requireEnabled() {
    if (!Settings.current().schedulesEnabled) {
      throw new WebApplicationException(
          Response.status(409)
              .type(MediaType.APPLICATION_JSON)
              .entity(Map.of("error", "Scheduled builds are off"))
              .build());
    }
  }

  private static BuildSchedule find(Project project, Long scheduleId) {
    BuildSchedule s = BuildSchedule.findById(scheduleId);
    if (s == null || !s.projectId.equals(project.id)) {
      throw new NotFoundException();
    }
    return s;
  }

  private record Valid(String branch, String cron, Cron parsed, ZoneId zone) {}

  static Valid validate(ScheduleInput input) {
    if (input == null || input.branch() == null || input.branch().isBlank()) {
      throw badRequest("A branch is required");
    }
    String branch = input.branch().trim();
    if (branch.length() > 150
        || branch.startsWith("-")
        || !org.eclipse.jgit.lib.Repository.isValidRefName("refs/heads/" + branch)) {
      throw badRequest("Invalid branch name");
    }
    String cron = input.cron() == null ? "" : input.cron().trim().replaceAll("\\s+", " ");
    if (cron.length() > 100) {
      throw badRequest("The cron expression is too long");
    }
    Cron parsed;
    try {
      parsed = Cron.parse(cron);
    } catch (IllegalArgumentException e) {
      throw badRequest(e.getMessage());
    }
    String zoneId =
        input.timeZone() == null || input.timeZone().isBlank() ? "UTC" : input.timeZone().trim();
    ZoneId zone;
    try {
      zone = ZoneId.of(zoneId);
    } catch (DateTimeException e) {
      throw badRequest("Unknown time zone");
    }
    if (zone.getId().length() > 64) {
      throw badRequest("Unknown time zone");
    }
    return new Valid(branch, cron, parsed, zone);
  }

  private static void apply(BuildSchedule s, Valid valid) {
    s.branch = valid.branch;
    s.cron = valid.cron;
    s.timeZone = valid.zone.getId();
    s.nextRunAt = valid.parsed.next(Instant.now(), valid.zone);
  }

  private static ScheduleResponse response(BuildSchedule s) {
    return new ScheduleResponse(s.id, s.branch, s.cron, s.timeZone, s.nextRunAt);
  }

  private static WebApplicationException badRequest(String message) {
    return new WebApplicationException(
        Response.status(400)
            .type(MediaType.APPLICATION_JSON)
            .entity(Map.of("error", message))
            .build());
  }
}
