/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.hibernate.orm.panache.Panache;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.security.Authenticated;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceException;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotAuthorizedException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.hibernate.exception.ConstraintViolationException;

/** Projects, and the signed-in user's session. */
@Path("/api")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Authenticated
public class ProjectResource {
  @Inject SecurityIdentity identity;
  @Inject RepositoryUrlValidator repositoryUrls;
  @Inject RepositoryMirror mirrors;

  @Inject ProjectCache caches;
  @Inject ProjectAccess access;
  @Inject AuditService audit;
  @Inject TeamMemberService teamMembers;
  @Inject PullRequestPoller pullRequests;
  @Inject RemoteEligibility remoteEligibility;

  private JsonWebToken token() {
    if (identity.getPrincipal() instanceof JsonWebToken jwt) {
      return jwt;
    }
    throw new NotAuthorizedException("Bearer");
  }

  private String subject() {
    String sub = token().getSubject();
    if (sub == null || sub.isBlank()) {
      throw new NotAuthorizedException("Bearer");
    }
    return sub;
  }

  /** The token's display name, or the subject when it has none. */
  private String username() {
    Object claim = token().getClaim("preferred_username");
    if (claim == null || String.valueOf(claim).isBlank()) {
      return subject();
    }
    return String.valueOf(claim);
  }

  private void requireCisysRole() {
    if (!(identity.hasRole("member") || identity.hasRole("lead") || identity.hasRole("admin"))) {
      throw new ForbiddenException();
    }
  }

  static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");
  static final String NAME_RULE =
      "Project names use letters, digits, '.', '_' and '-', and start with a letter or digit";

  /** The UI's own pages, such as /manual and /settings, so no project may use these names. */
  static final Set<String> RESERVED_NAMES =
      Set.of(
          "manual",
          "articles",
          "home",
          "projects",
          "images",
          "users",
          "reports",
          "settings",
          "profile",
          "audit",
          "queue",
          "builders");

  static final String RESERVED_RULE =
      "The project names manual, articles, home, projects, images, users, reports, settings, profile,"
          + " audit, queue and builders are reserved";

  /** A project to create. */
  public record CreateProject(
      String name,
      String repositoryUrl,
      boolean privateRepository,
      String credentialRef,
      Long teamId) {}

  /** The new values of a project. Optional null fields, as from older clients, keep the value. */
  public record UpdateProject(
      String name,
      String repositoryUrl,
      boolean privateRepository,
      String credentialRef,
      Boolean cache,
      String buildLocation) {}

  /** A requested project-team assignment; null clears the project's team. */
  public record TeamAssignment(Long teamId) {}

  /** A project's credential reference. */
  public record Credential(String credentialRef) {}

  /** The project metadata returned to callers. Credential references are for admins only. */
  public record ProjectResponse(
      Long id,
      String name,
      String repositoryUrl,
      boolean privateRepository,
      @JsonInclude(JsonInclude.Include.NON_NULL) String effectiveRole,
      boolean owned,
      @JsonInclude(JsonInclude.Include.NON_NULL) String ownerSubject,
      @JsonInclude(JsonInclude.Include.NON_NULL) String credentialRef,
      Long teamId,
      @JsonInclude(JsonInclude.Include.NON_NULL) String teamName,
      boolean cache,
      boolean teamEditable,
      Build.Location buildLocation) {}

  private ProjectResponse response(Project p) {
    return response(p, null);
  }

  private ProjectResponse response(Project p, Map<Long, String> teamNames) {
    boolean admin = identity.hasRole("admin");
    String name =
        p.teamId == null ? null : teamNames != null ? teamNames.get(p.teamId) : teamName(p.teamId);
    String caller = subject();
    ProjectMember.TeamRole role = admin ? null : ProjectRoles.of(p.id, caller);
    boolean owned = caller.equals(p.ownerSubject);
    return new ProjectResponse(
        p.id,
        p.name,
        p.repositoryUrl,
        p.privateRepository,
        admin ? "ADMIN" : roleName(role),
        owned,
        admin ? p.ownerSubject : null,
        admin ? p.credentialRef : null,
        p.teamId,
        name,
        p.cache,
        teamEditable(p, caller, admin, owned, role),
        p.buildLocation);
  }

  /**
   * Whether the caller may change the project's team: the same rule as {@link #changeTeam}. A lead
   * only through the team may not, so the direct role is read only for an effective lead.
   */
  private static boolean teamEditable(
      Project p, String caller, boolean admin, boolean owned, ProjectMember.TeamRole role) {
    if (admin || owned) {
      return true;
    }
    return role == ProjectMember.TeamRole.LEAD
        && ProjectMember.roleOf(p.id, caller) == ProjectMember.TeamRole.LEAD;
  }

  private static Map<Long, String> teamNames(List<Project> projects) {
    java.util.Set<Long> ids = new java.util.HashSet<>();
    for (Project project : projects) {
      if (project.teamId != null) {
        ids.add(project.teamId);
      }
    }
    if (ids.isEmpty()) {
      return Map.of();
    }
    Map<Long, String> names = new java.util.HashMap<>();
    Team.<Team>list("id in ?1", ids).forEach(team -> names.put(team.id, team.name));
    return names;
  }

  private static String teamName(Long id) {
    if (id == null) {
      return null;
    }
    Team team = Team.findById(id);
    return team == null ? null : team.name;
  }

  private static String roleName(ProjectMember.TeamRole role) {
    return role == null ? null : role.name();
  }

  /** The signed-in user's name, subject and roles. */
  @GET
  @Path("/session")
  public Map<String, Object> session() {
    requireCisysRole();
    return Map.of(
        "username",
        token().getClaim("preferred_username") == null
            ? subject()
            : token().getClaim("preferred_username"),
        "subject",
        subject(),
        "roles",
        identity.getRoles());
  }

  /** All projects for admins; public, owned and assigned projects for everyone else. */
  @GET
  @Path("/projects")
  public List<ProjectResponse> list() {
    List<Project> projects = access.listVisible();
    Map<Long, String> teamNames = teamNames(projects);
    return projects.stream().map(p -> response(p, teamNames)).toList();
  }

  /** Creates a project. Leads and admins only. */
  @POST
  @Path("/projects")
  @Transactional
  @Audited(
      action = AuditAction.PROJECT_CREATE,
      target = AuditTargetType.PROJECT,
      summary = "Create project")
  public Response create(CreateProject input) {
    if (!(identity.hasRole("lead") || identity.hasRole("admin"))) {
      throw new ForbiddenException();
    }
    if (input == null
        || input.name() == null
        || input.name().isBlank()
        || input.name().length() > 100
        || input.repositoryUrl() == null
        || input.repositoryUrl().length() > 2048) {
      throw new BadRequestException("Name and repository URL are required");
    }
    String name = input.name().trim();
    // The name is the project's URL path, for example /cisys/ in the UI.
    if (!NAME.matcher(name).matches()) {
      throw badRequest(NAME_RULE);
    }
    if (reserved(name)) {
      throw badRequest(RESERVED_RULE);
    }
    String url;
    try {
      url = gitUrl(input.repositoryUrl().trim());
    } catch (WebApplicationException e) {
      throw e;
    } catch (IllegalArgumentException e) {
      throw new BadRequestException(RepositoryUrls.SHAPE);
    }
    try {
      repositoryUrls.validate(url);
    } catch (IllegalArgumentException e) {
      throw badRequest(e.getMessage());
    }
    if (input.credentialRef() != null
        && !input.credentialRef().isBlank()
        && !identity.hasRole("admin")) {
      throw new ForbiddenException();
    }
    Long teamId = teamForCreate(input.teamId());
    // Checked across all projects, including private projects the caller cannot see.
    if (Project.count("lower(name) = ?1", name.toLowerCase(Locale.ROOT)) > 0) {
      throw conflict("A project with this name already exists");
    }
    if (Project.count("repositoryUrl", url) > 0) {
      throw conflict("A project with this repository URL already exists");
    }
    Project p = new Project();
    p.name = name;
    p.repositoryUrl = url;
    p.privateRepository = input.privateRepository();
    p.ownerSubject = subject();
    p.credentialRef = credential(input.privateRepository(), input.credentialRef());
    p.teamId = teamId;
    try {
      p.persistAndFlush();
    } catch (PersistenceException e) {
      if (!isProjectUniqueViolation(e)) {
        throw e;
      }
      throw conflict("A project with this name or repository URL already exists");
    }
    ProjectMember lead = new ProjectMember();
    lead.projectId = p.id;
    lead.subject = subject();
    lead.role = ProjectMember.TeamRole.LEAD;
    lead.createdAt = java.time.Instant.now();
    lead.persist();
    audit.success(
        AuditAction.PROJECT_CREATE,
        AuditTargetType.PROJECT,
        p.id,
        p.name,
        p,
        "Created project " + p.name,
        AuditDetails.of(
            "name", p.name,
            "repositoryUrl", p.repositoryUrl,
            "privateRepository", p.privateRepository,
            "teamId", teamId));
    audit.success(
        AuditAction.PROJECT_MEMBER_ADD,
        AuditTargetType.PROJECT_MEMBER,
        lead.subject,
        username(),
        p,
        "Added the project creator as LEAD",
        AuditDetails.of("role", lead.role.name(), "initial", true));
    return Response.status(201).entity(response(p)).build();
  }

  /**
   * Changes or clears a project's team. A non-admin must be the project creator or a direct project
   * LEAD, and must also be a LEAD of the target team to attach it. Clearing requires only the
   * creator or direct LEAD.
   */
  @PUT
  @Path("/projects/{id}/team-assignment")
  @Transactional
  @Audited(
      action = AuditAction.PROJECT_TEAM_UPDATE,
      target = AuditTargetType.PROJECT,
      summary = "Change project team")
  public ProjectResponse changeTeam(@PathParam("id") Long id, TeamAssignment input) {
    Project project = access.visible(id);
    String caller = subject();
    boolean admin = identity.hasRole("admin");
    boolean creator = caller.equals(project.ownerSubject);
    boolean directLead = ProjectMember.roleOf(project.id, caller) == ProjectMember.TeamRole.LEAD;
    if (!admin && !creator && !directLead) {
      throw new ForbiddenException();
    }
    Long targetId = input == null ? null : input.teamId();
    if (targetId == null) {
      // The project is already managed; refresh it under the lock so a concurrent edit is seen
      // and not overwritten by the flush below.
      Panache.getEntityManager().refresh(project, LockModeType.PESSIMISTIC_WRITE);
      Long previousTeam = project.teamId;
      project.teamId = null;
      if (!Objects.equals(previousTeam, project.teamId)) {
        audit.success(
            AuditAction.PROJECT_TEAM_UPDATE,
            AuditTargetType.PROJECT,
            project.id,
            project.name,
            project,
            "Cleared the team from project " + project.name,
            AuditDetails.of("teamBefore", previousTeam, "teamAfter", null));
      }
      return response(project);
    }
    Team target = access.visibleTeam(targetId);
    if (!admin && TeamMember.roleOf(target.id, caller) != ProjectMember.TeamRole.LEAD) {
      throw new ForbiddenException();
    }
    teamMembers.lockTeam(target);
    // As above: refresh the already-managed project under its lock before deciding.
    Panache.getEntityManager().refresh(project, LockModeType.PESSIMISTIC_WRITE);
    Long previousTeam = project.teamId;
    project.teamId = target.id;
    if (!Objects.equals(previousTeam, project.teamId)) {
      audit.success(
          AuditAction.PROJECT_TEAM_UPDATE,
          AuditTargetType.PROJECT,
          project.id,
          project.name,
          project,
          "Changed the team of project " + project.name,
          AuditDetails.of("teamBefore", previousTeam, "teamAfter", project.teamId));
    }
    return response(project);
  }

  /** Sets or clears the read-only credential of a private project. Admins only. */
  @PUT
  @Path("/projects/{id}/credential")
  @Transactional
  @Audited(
      action = AuditAction.PROJECT_CREDENTIAL_UPDATE,
      target = AuditTargetType.PROJECT,
      summary = "Change project credential")
  public ProjectResponse credential(@PathParam("id") Long id, Credential input) {
    if (!identity.hasRole("admin")) {
      throw new ForbiddenException();
    }
    // The same row lock as update, so a concurrent edit cannot be lost.
    Project p = lockEditable(id);
    String previous = p.credentialRef;
    p.credentialRef = credential(p.privateRepository, input == null ? null : input.credentialRef());
    if (!Objects.equals(previous, p.credentialRef)) {
      audit.success(
          AuditAction.PROJECT_CREDENTIAL_UPDATE,
          AuditTargetType.PROJECT,
          p.id,
          p.name,
          p,
          p.credentialRef == null
              ? "Cleared the project credential reference"
              : "Changed the project credential reference",
          AuditDetails.of("cleared", p.credentialRef == null));
    }
    return response(p);
  }

  /** Authorizes first, then keeps the project row locked through the mutation transaction. */
  private Project lockEditable(Long id) {
    // The authorization read already put the project in the persistence context; refresh under
    // the lock so stale fields cannot drive the mutation.
    Project p = access.editable(id);
    Panache.getEntityManager().refresh(p, LockModeType.PESSIMISTIC_WRITE);
    return p;
  }

  /** Names the backend reads as configuration, so they cannot be project credentials. */
  private static boolean reserved(String name) {
    return RESERVED_NAMES.contains(name.toLowerCase(Locale.ROOT));
  }

  private Long teamForCreate(Long id) {
    if (id == null) {
      return null;
    }
    Team team = access.visibleTeam(id);
    if (!identity.hasRole("admin")
        && TeamMember.roleOf(id, subject()) != ProjectMember.TeamRole.LEAD) {
      throw new ForbiddenException();
    }
    return team.id;
  }

  private static final Set<String> RESERVED_CREDENTIALS =
      Set.of(
          "CISYS_GIT_ALLOWED_HOSTS",
          "CISYS_GIT_ALLOWED_PORTS",
          "CISYS_GIT_ALLOWED_NETWORKS",
          "CISYS_GIT_INSECURE_TLS_HOSTS");

  /** A project's build location; null keeps the stored value on update. */
  static Build.Location buildLocation(String value) {
    if (value == null) {
      return null;
    }
    String normalized = value.trim();
    if (!normalized.equalsIgnoreCase("LOCAL") && !normalized.equalsIgnoreCase("REMOTE")) {
      throw badRequest("Build location must be LOCAL or REMOTE");
    }
    return Build.Location.valueOf(normalized.toUpperCase(Locale.ROOT));
  }

  /** The reference must name an environment variable; the token itself is never stored. */
  static String credential(boolean privateRepository, String reference) {
    if (reference == null || reference.isBlank()) {
      return null;
    }
    if (!privateRepository) {
      throw badRequest("Only private projects can use a credential");
    }
    String trimmed = reference.trim();
    if (RESERVED_CREDENTIALS.contains(trimmed)) {
      throw badRequest("That environment variable configures the server, not a credential");
    }
    if (!trimmed.matches("CISYS_GIT_[A-Z0-9_]{1,80}")) {
      throw badRequest("Invalid credential reference");
    }
    return trimmed;
  }

  /** Deletes a project and its builds; the database unlinks their logs. Global admins only. */
  @DELETE
  @Path("/projects/{id}")
  @Audited(
      action = AuditAction.PROJECT_DELETE,
      target = AuditTargetType.PROJECT,
      summary = "Delete project")
  public Response delete(@PathParam("id") Long id) {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          BuildRunner.lockQueue();
          // By spec, only global admins may delete a project.
          Project p = access.deletable(id);
          if (Build.count("projectId = ?1 and status in ('RUNNING', 'QUEUED')", id) > 0) {
            throw conflict(
                "A build is queued or running. Delete the project when its builds finish.");
          }
          String name = p.name;
          String repositoryUrl = p.repositoryUrl;
          boolean privateRepository = p.privateRepository;
          ProjectBranch.delete("projectId", id);
          ProjectPullRequest.delete("projectId", id);
          BuildSchedule.delete("projectId", id);
          ProjectSecret.delete("projectId", id);
          p.delete();
          audit.success(
              AuditAction.PROJECT_DELETE,
              AuditTargetType.PROJECT,
              id,
              name,
              id,
              name,
              "Deleted project " + name,
              AuditDetails.of(
                  "repositoryUrl", repositoryUrl, "privateRepository", privateRepository));
        });
    // After commit, so the queue lock is released: the poller may hold the mirror lock while it
    // waits for the queue lock. If the lock cannot be taken the next tick's orphan sweep removes
    // the mirror.
    var lock = mirrors.lock(id);
    boolean locked = false;
    try {
      locked = lock.tryLock(5, java.util.concurrent.TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    caches.delete(id);
    if (locked) {
      try {
        mirrors.delete(id);
      } finally {
        lock.unlock();
      }
    }
    return Response.noContent().build();
  }

  /**
   * Updates a project. Admins can update any project; project LEADs can update the projects they
   * hold the LEAD role in. Safe while builds are queued or running: a build snapshots its
   * repository URL, branch, image, command and credential reference when submitted, so in-flight
   * builds keep building what was requested and edits affect only new page views and new builds.
   * For a private project with a team token, changing the repository URL requires a LEAD of that
   * team or a global admin; public projects and teams without a token are unaffected.
   */
  @PUT
  @Path("/projects/{id}")
  @Transactional
  @Audited(
      action = AuditAction.PROJECT_UPDATE,
      target = AuditTargetType.PROJECT,
      summary = "Update project")
  public Response update(@PathParam("id") Long id, UpdateProject input) {
    boolean admin = identity.hasRole("admin");
    Project p = access.editable(id);
    if (input == null
        || input.name() == null
        || input.name().isBlank()
        || input.name().length() > 100
        || input.repositoryUrl() == null
        || input.repositoryUrl().length() > 2048) {
      throw new BadRequestException("Name and repository URL are required");
    }
    String name = input.name().trim();
    if (!NAME.matcher(name).matches()) {
      throw badRequest(NAME_RULE);
    }
    // A project created before the name was reserved keeps it.
    if (reserved(name) && !name.equalsIgnoreCase(p.name)) {
      throw badRequest(RESERVED_RULE);
    }
    String url;
    try {
      url = gitUrl(input.repositoryUrl().trim());
    } catch (WebApplicationException e) {
      throw e;
    } catch (IllegalArgumentException e) {
      throw new BadRequestException(RepositoryUrls.SHAPE);
    }
    try {
      repositoryUrls.validate(url);
    } catch (IllegalArgumentException e) {
      throw badRequest(e.getMessage());
    }
    Build.Location buildLocation = buildLocation(input.buildLocation());
    // Exclude the current project from the uniqueness checks.
    if (Project.count("lower(name) = ?1 and id <> ?2", name.toLowerCase(Locale.ROOT), id) > 0) {
      throw conflict("A project with this name already exists");
    }
    if (Project.count("repositoryUrl = ?1 and id <> ?2", url, id) > 0) {
      throw conflict("A project with this repository URL already exists");
    }
    // This first comparison uses the pre-lock read only to decide which team row to lock.
    boolean urlChangedBeforeLock = !Objects.equals(RepositoryUrls.normalize(p.repositoryUrl), url);
    // Team rows are locked before project rows, the order documented on TeamMemberService: take the
    // team from this unlocked read, lock it, then lock the project and confirm it is still the
    // same.
    Long teamSnapshot = p.teamId;
    Team tokenTeam = null;
    if (!admin && urlChangedBeforeLock && p.privateRepository && teamSnapshot != null) {
      tokenTeam = teamMembers.lockTeam(Team.findById(teamSnapshot));
    }
    // The project is already managed, and locking it does not refresh its fields, so re-read it
    // under the lock. Every decision below must use the committed row, not the pre-lock read.
    Panache.getEntityManager().refresh(p, LockModeType.PESSIMISTIC_WRITE);
    boolean urlChanged = !Objects.equals(RepositoryUrls.normalize(p.repositoryUrl), url);
    // The prior state for the audit is the locked row, not the read that raced the lock.
    String previousName = p.name;
    String previousUrl = p.repositoryUrl;
    boolean previousPrivate = p.privateRepository;
    String previousCredential = p.credentialRef;
    Build.Location previousLocation = p.buildLocation;
    // Refuse a remote location the server cannot currently serve, rather than queueing builds no
    // builder may ever claim. A request that does not touch the location keeps working on a
    // project left remote by an earlier configuration.
    Build.Location effectiveLocation = buildLocation != null ? buildLocation : p.buildLocation;
    boolean becomingPrivate = input.privateRepository() && !p.privateRepository;
    if (effectiveLocation == Build.Location.REMOTE
        && (buildLocation == Build.Location.REMOTE || becomingPrivate)) {
      String reason = remoteEligibility.reason(input.privateRepository());
      if (reason != null) {
        throw badRequest(reason);
      }
    }
    // Authorize against the locked project. A concurrent change that attached a different team
    // after the read above would otherwise be checked against the wrong team, so refuse and let the
    // caller retry, which re-runs the check on fresh state.
    if (tokenTeam != null && !tokenTeam.id.equals(p.teamId)) {
      throw conflict("The project's team changed while saving; retry the request");
    }
    if (!admin && urlChanged && p.privateRepository && p.teamId != null) {
      if (tokenTeam == null) {
        // The unlocked read saw no team (or a public project), but the locked row needs a team
        // check that this request never prepared for.
        throw conflict("The project's team changed while saving; retry the request");
      }
      if (tokenTeam.tokenSecret != null
          && TeamMember.roleOf(tokenTeam.id, subject()) != ProjectMember.TeamRole.LEAD) {
        throw forbidden(
            "Changing a private project's repository URL requires a LEAD of its team's token");
      }
    }
    // Only global admins set or clear credentials — LEADs must not carry one to a new repository.
    if (!admin && input.credentialRef() != null && !input.credentialRef().isBlank()) {
      throw new ForbiddenException();
    }
    // A project's LEADs and global admins both decide who can see it and its build logs; making it
    // public clears the credential below, so a lead cannot expose it under another visibility.
    // A lead must not carry the admin-set credential to a new repository.
    p.name = name;
    p.repositoryUrl = url;
    p.privateRepository = input.privateRepository();
    if (input.cache() != null) {
      p.cache = input.cache();
    }
    if (buildLocation != null) {
      p.buildLocation = buildLocation;
    }
    if (admin) {
      p.credentialRef = credential(input.privateRepository(), input.credentialRef());
    } else if (urlChanged || !input.privateRepository()) {
      p.credentialRef = null;
    }
    // Nor the project's secrets.
    if (!admin && urlChanged) {
      ProjectSecret.delete("projectId", id);
    }
    try {
      p.persistAndFlush();
    } catch (PersistenceException e) {
      throw conflict("A project with this name or repository URL already exists");
    }
    // A different repository has different history; seed its branches again instead of building it.
    if (urlChanged) {
      pullRequests.invalidate();
      ProjectBranch.delete("projectId", id);
      ProjectPullRequest.delete("projectId", id);
      p.pullRequestProvider = null;
      p.pullRequestBaseline = null;
      caches.delete(id);
    }
    java.util.List<String> changed = new java.util.ArrayList<>();
    if (!Objects.equals(previousName, p.name)) {
      changed.add("name");
    }
    if (!Objects.equals(previousUrl, p.repositoryUrl)) {
      changed.add("repositoryUrl");
    }
    if (previousPrivate != p.privateRepository) {
      changed.add("privateRepository");
    }
    if (previousLocation != p.buildLocation) {
      changed.add("buildLocation");
    }
    if (!changed.isEmpty()) {
      audit.success(
          AuditAction.PROJECT_UPDATE,
          AuditTargetType.PROJECT,
          p.id,
          p.name,
          p,
          "Updated project " + p.name,
          AuditDetails.of(
              "changed",
              changed,
              "nameBefore",
              previousName,
              "nameAfter",
              p.name,
              "repositoryUrlBefore",
              previousUrl,
              "repositoryUrlAfter",
              p.repositoryUrl,
              "privateRepositoryBefore",
              previousPrivate,
              "privateRepositoryAfter",
              p.privateRepository,
              "buildLocationBefore",
              previousLocation,
              "buildLocationAfter",
              p.buildLocation,
              "repositoryChanged",
              urlChanged));
    }
    if (!Objects.equals(previousCredential, p.credentialRef)) {
      audit.success(
          AuditAction.PROJECT_CREDENTIAL_UPDATE,
          AuditTargetType.PROJECT,
          p.id,
          p.name,
          p,
          p.credentialRef == null
              ? "Cleared the project credential reference"
              : "Changed the project credential reference",
          AuditDetails.of("cleared", p.credentialRef == null));
    }
    return Response.ok(response(p)).build();
  }

  /**
   * Repository URLs name the Git repository itself: https://github.com/org/repo.git becomes
   * https://github.com/org/repo.
   */
  static String gitUrl(String url) {
    String trimmed = RepositoryUrls.normalize(url);
    URI parsed = URI.create(trimmed);
    String path = parsed.getPath();
    if (parsed.getQuery() != null
        || parsed.getFragment() != null
        || path == null
        || path.isEmpty()
        || path.endsWith("/.git")) {
      throw badRequest("Use the repository's URL, for example https://github.com/org/repo.git");
    }
    return trimmed;
  }

  private static boolean isProjectUniqueViolation(PersistenceException exception) {
    for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
      if (cause instanceof ConstraintViolationException violation
          && "23505".equals(violation.getSQLState())
          && ("uk_project_name".equals(violation.getConstraintName())
              || "uk_project_name_lower".equals(violation.getConstraintName())
              || "uk_project_repositoryurl".equals(violation.getConstraintName()))) {
        return true;
      }
    }
    return false;
  }

  private static WebApplicationException badRequest(String message) {
    return new WebApplicationException(
        Response.status(400)
            .type(MediaType.APPLICATION_JSON)
            .entity(Map.of("error", message))
            .build());
  }

  private static WebApplicationException forbidden(String message) {
    return new WebApplicationException(
        Response.status(403)
            .type(MediaType.APPLICATION_JSON)
            .entity(Map.of("error", message))
            .build());
  }

  private static WebApplicationException conflict(String message) {
    return new WebApplicationException(
        Response.status(409)
            .type(MediaType.APPLICATION_JSON)
            .entity(Map.of("error", message))
            .build());
  }
}
