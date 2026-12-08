/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.security.Authenticated;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** The admin-only view of running and queued builds across all projects. */
@Path("/api/queue")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
public class BuildQueueResource {
  @Inject SecurityIdentity identity;
  @Inject BuildRunner runner;
  @Inject ProjectAccess access;
  @Inject AuditService audit;

  /** {@code position} is the place in the claim order, set for queued builds only. */
  public record Entry(
      Long id,
      Long number,
      Long projectId,
      String projectName,
      Build.Status status,
      Integer position,
      Build.Trigger trigger,
      String requestedBy,
      String triggerActor,
      String branch,
      Build.Location location,
      String builderDisplayName,
      Instant requestedAt,
      Instant startedAt) {}

  /** Running builds first, then queued ones in the order they will be claimed. */
  @GET
  public List<Entry> list() {
    requireAdmin();
    List<Build> running = Build.list("status = ?1 order by startedAt, id", Build.Status.RUNNING);
    List<Build> queued = Build.list("status = ?1 order by requestedAt, id", Build.Status.QUEUED);
    List<Long> projectIds =
        java.util.stream.Stream.concat(running.stream(), queued.stream())
            .map(b -> b.projectId)
            .distinct()
            .toList();
    Map<Long, String> names =
        projectIds.isEmpty()
            ? Map.of()
            : Project.<Project>list("id in ?1", projectIds).stream()
                .collect(Collectors.toMap(p -> p.id, p -> p.name, (a, b) -> a));
    List<Entry> entries = new ArrayList<>();
    running.forEach(b -> entries.add(entry(b, names, null)));
    for (int i = 0; i < queued.size(); i++) {
      entries.add(entry(queued.get(i), names, i + 1));
    }
    return entries;
  }

  /** Cancels every queued build of the project; running builds are left alone. */
  @POST
  @Path("/projects/{projectId}/cancel")
  @Audited(
      action = AuditAction.BUILD_CANCEL,
      target = AuditTargetType.PROJECT,
      summary = "Cancel queued builds")
  public Map<String, Integer> cancelQueued(@PathParam("projectId") Long projectId) {
    requireAdmin();
    Project p = Project.findById(projectId);
    if (p == null) {
      throw new NotFoundException();
    }
    List<Build> cancelled = runner.cancelQueued(projectId, b -> access.mayCancel(p, b));
    for (Build b : cancelled) {
      audit.bestEffortSuccess(
          AuditAction.BUILD_CANCEL,
          AuditTargetType.BUILD,
          b.id,
          "#" + b.number,
          p,
          "Cancelled build #" + b.number,
          AuditDetails.of("branch", b.branch, "bulk", true));
    }
    return Map.of("cancelled", cancelled.size());
  }

  private static Entry entry(Build b, Map<Long, String> names, Integer position) {
    return new Entry(
        b.id,
        b.number,
        b.projectId,
        names.get(b.projectId),
        b.status,
        position,
        b.trigger == null ? Build.Trigger.MANUAL : b.trigger,
        b.requestedBy,
        b.triggerActor,
        b.branch,
        b.location,
        b.builderDisplayName,
        b.requestedAt,
        b.startedAt);
  }

  private void requireAdmin() {
    if (!identity.hasRole("admin")) {
      throw new ForbiddenException();
    }
  }
}
