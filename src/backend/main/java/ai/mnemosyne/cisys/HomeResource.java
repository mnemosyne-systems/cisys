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
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.List;

/**
 * The signed-in user's home page. Admins get one figure per administration area; everyone else gets
 * the front page over their own projects: the statistics bar, the projects and their newest builds,
 * a page at a time (see {@link FrontPageData}).
 *
 * <p>Everything is read-only. The page covers the projects the caller owns or is a member of,
 * directly or through the project's team, private ones included, and only the ones they can still
 * view, so it never shows a project the rest of the API answers 404 for.
 */
@Path("/api/home")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
public class HomeResource {
  @Inject ProjectAccess access;
  @Inject UserDirectory directory;

  /**
   * The figures on the admins' home page, one per area. {@code users} is null when the user
   * directory cannot be reached, so the page still loads when Keycloak is down.
   */
  public record AdminSummary(
      long projects,
      long teams,
      Integer users,
      long images,
      long running,
      long queued,
      long builds,
      long auditEvents,
      long articles,
      long builders,
      String instanceName) {}

  /** The admins' home page: one figure for each administration area. */
  @GET
  @Path("/admin")
  public AdminSummary admin() {
    if (!access.isAdmin()) {
      throw new ForbiddenException();
    }
    Integer users;
    try {
      users = directory.count("");
    } catch (RuntimeException e) {
      users = null;
    }
    Branding branding = Project.getEntityManager().find(Branding.class, 1L);
    return new AdminSummary(
        Project.count(),
        Team.count(),
        users,
        AllowedImage.count(),
        Build.count("status", Build.Status.RUNNING),
        Build.count("status", Build.Status.QUEUED),
        Build.count(),
        AuditEvent.count(),
        Article.count(),
        Builder.count(),
        branding == null ? new Branding().name : branding.name);
  }

  /** The statistics bar over the caller's projects. */
  @GET
  @Path("/stats")
  public StatsResource.PublicStats stats() {
    return FrontPageData.stats(myProjectIds());
  }

  /** The caller's projects, by name, each with its newest build. */
  @GET
  @Path("/projects")
  public List<FrontPageData.ProjectRow> projects() {
    access.requireCisysRole();
    return FrontPageData.projects(myProjects());
  }

  /** The builds of the caller's projects, newest first, a page at a time. */
  @GET
  @Path("/builds")
  public FrontPageData.BuildPage builds(@QueryParam("page") Integer page) {
    return FrontPageData.builds(myProjectIds(), page);
  }

  private List<Long> myProjectIds() {
    access.requireCisysRole();
    return myProjects().stream().map(project -> project.id).toList();
  }

  /**
   * The caller's own projects: the ones they own, the ones they are a member of directly, and the
   * ones they are a member of through the project's team. Admins get every project.
   *
   * <p>Owning a project is not enough to see it: {@link ProjectAccess#canView(Project)} drops a
   * private project the caller can no longer view, such as one they created and then left, so the
   * page never lists a project the rest of the API answers 404 for.
   */
  private List<Project> myProjects() {
    if (access.isAdmin()) {
      return Project.list("order by lower(name)");
    }
    List<Project> projects =
        Project.list(
            "ownerSubject = ?1"
                + " or id in (select m.projectId from ProjectMember m where m.subject = ?1)"
                + " or teamId in (select tm.teamId from TeamMember tm where tm.subject = ?1)"
                + " order by lower(name)",
            access.subject());
    return projects.stream().filter(access::canView).toList();
  }
}
