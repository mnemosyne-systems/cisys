/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The signed-in user's own home page: the projects they can see, the newest builds in those
 * projects and what is active in them right now.
 *
 * <p>Everything is read-only. The page lists the projects the caller owns or is a member of,
 * directly or through the project's team, and only the ones they can still view, so it never shows
 * a project the rest of the API answers 404 for. The build queue endpoint is admin-only, so the
 * running and queued counts are computed here for those projects instead.
 */
@Path("/api/home")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
public class HomeResource {
  /** How many recent builds the page lists across all of the caller's projects. */
  static final int RECENT_BUILDS = 20;

  @Inject ProjectAccess access;

  /** The newest build of a project, shown next to the project. */
  public record LastBuild(
      Long id, Long number, Build.Status status, String branch, Instant finishedAt) {}

  /** One of the caller's projects, with its newest build and its active build counts. */
  public record ProjectSummary(
      Long id,
      String name,
      boolean privateRepository,
      String effectiveRole,
      LastBuild lastBuild,
      int running,
      int queued) {}

  /** One build in the recent list; {@code projectName} is there so the page can link to it. */
  public record BuildSummary(
      Long id,
      Long number,
      Long projectId,
      String projectName,
      Build.Status status,
      String branch,
      Build.Trigger trigger,
      String revision,
      Instant startedAt,
      Instant finishedAt) {}

  /**
   * The totals shown in the page's tiles; {@code failing} counts the projects whose newest build
   * failed.
   */
  public record Counts(int projects, int running, int queued, int failing) {}

  /** Everything the home page renders, in one response. */
  public record HomeView(Counts counts, List<ProjectSummary> projects, List<BuildSummary> builds) {}

  /** The caller's projects, their newest builds and the active builds in them. */
  @GET
  public HomeView get() {
    access.requireCisysRole();
    List<Project> projects = myProjects();
    if (projects.isEmpty()) {
      return new HomeView(new Counts(0, 0, 0, 0), List.of(), List.of());
    }
    List<Long> ids = projects.stream().map(project -> project.id).toList();
    Map<Long, Build> newest = newestBuilds(ids);
    Map<Long, int[]> active = activeBuilds(ids);
    Map<Long, String> names = new HashMap<>();
    for (Project project : projects) {
      names.put(project.id, project.name);
    }
    boolean admin = access.isAdmin();
    Map<Long, ProjectMember.TeamRole> projectRoles = admin ? Map.of() : roles(ids);
    List<ProjectSummary> summaries = new ArrayList<>(projects.size());
    int running = 0;
    int queued = 0;
    int failing = 0;
    for (Project project : projects) {
      int[] counts = active.getOrDefault(project.id, new int[2]);
      running += counts[0];
      queued += counts[1];
      Build last = newest.get(project.id);
      if (last != null && last.status == Build.Status.FAILED) {
        failing++;
      }
      summaries.add(
          new ProjectSummary(
              project.id,
              project.name,
              project.privateRepository,
              admin ? "ADMIN" : roleName(projectRoles.get(project.id)),
              lastBuild(last),
              counts[0],
              counts[1]));
    }
    return new HomeView(
        new Counts(projects.size(), running, queued, failing), summaries, recentBuilds(ids, names));
  }

  /**
   * The caller's own projects: the ones they own, the ones they are a member of directly, and the
   * ones they are a member of through the project's team. Admins get every project, because the
   * page is theirs too.
   *
   * <p>Owning a project is not enough to see it: {@link ProjectAccess#canView(Project)} drops a
   * private project the caller can no longer view, such as one they created and then left, so the
   * page never lists a project the rest of the API answers 404 for.
   */
  private List<Project> myProjects() {
    if (access.isAdmin()) {
      return Project.listAll();
    }
    List<Project> projects =
        Project.list(
            "ownerSubject = ?1"
                + " or id in (select m.projectId from ProjectMember m where m.subject = ?1)"
                + " or teamId in (select tm.teamId from TeamMember tm where tm.subject = ?1)",
            access.subject());
    return projects.stream().filter(access::canView).toList();
  }

  /** The newest build of every project in {@code ids}, in one query. */
  private static Map<Long, Build> newestBuilds(List<Long> ids) {
    List<Build> builds =
        Build.<Build>list(
            "select b from Build b where b.projectId in ?1 and b.number ="
                + " (select max(b2.number) from Build b2 where b2.projectId = b.projectId)",
            ids);
    Map<Long, Build> newest = new HashMap<>();
    for (Build build : builds) {
      newest.put(build.projectId, build);
    }
    return newest;
  }

  /** How many builds are running and queued per project, in one grouped query. */
  private static Map<Long, int[]> activeBuilds(List<Long> ids) {
    List<Object[]> rows =
        Build.getEntityManager()
            .createQuery(
                "select b.projectId, b.status, count(b) from Build b"
                    + " where b.projectId in ?1 and b.status in ?2"
                    + " group by b.projectId, b.status",
                Object[].class)
            .setParameter(1, ids)
            .setParameter(2, List.of(Build.Status.RUNNING, Build.Status.QUEUED))
            .getResultList();
    Map<Long, int[]> active = new HashMap<>();
    for (Object[] row : rows) {
      int[] counts = active.computeIfAbsent((Long) row[0], key -> new int[2]);
      int count = ((Number) row[2]).intValue();
      if (row[1] == Build.Status.RUNNING) {
        counts[0] += count;
      } else {
        counts[1] += count;
      }
    }
    return active;
  }

  /** The newest builds across the caller's projects, newest first. */
  private static List<BuildSummary> recentBuilds(List<Long> ids, Map<Long, String> names) {
    List<Build> builds =
        Build.<Build>find("projectId in ?1 order by requestedAt desc, id desc", ids)
            .page(0, RECENT_BUILDS)
            .list();
    List<BuildSummary> summaries = new ArrayList<>(builds.size());
    for (Build build : builds) {
      summaries.add(
          new BuildSummary(
              build.id,
              build.number,
              build.projectId,
              names.get(build.projectId),
              build.status,
              build.branch,
              build.trigger == null ? Build.Trigger.MANUAL : build.trigger,
              build.revision,
              build.startedAt,
              build.finishedAt));
    }
    return summaries;
  }

  private static LastBuild lastBuild(Build build) {
    return build == null
        ? null
        : new LastBuild(build.id, build.number, build.status, build.branch, build.finishedAt);
  }

  /**
   * The caller's effective role on each project: the direct project membership, or the project's
   * team membership, whichever is higher. Two queries for the whole page, not two per project.
   */
  private Map<Long, ProjectMember.TeamRole> roles(List<Long> ids) {
    Map<Long, ProjectMember.TeamRole> roles = new HashMap<>();
    for (Object[] row :
        Project.getEntityManager()
            .createQuery(
                "select m.projectId, m.role from ProjectMember m"
                    + " where m.subject = ?1 and m.projectId in ?2",
                Object[].class)
            .setParameter(1, access.subject())
            .setParameter(2, ids)
            .getResultList()) {
      roles.put((Long) row[0], (ProjectMember.TeamRole) row[1]);
    }
    for (Object[] row :
        Project.getEntityManager()
            .createQuery(
                "select p.id, tm.role from TeamMember tm, Project p"
                    + " where p.teamId = tm.teamId and tm.subject = ?1 and p.id in ?2",
                Object[].class)
            .setParameter(1, access.subject())
            .setParameter(2, ids)
            .getResultList()) {
      roles.merge((Long) row[0], (ProjectMember.TeamRole) row[1], ProjectRoles::higher);
    }
    return roles;
  }

  private static String roleName(ProjectMember.TeamRole role) {
    return role == null ? null : role.name();
  }
}
