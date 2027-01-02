/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.security.Authenticated;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/** Lists, starts, cancels and pins a project's builds. */
@Path("/api/projects/{projectId}/builds")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Authenticated
public class BuildResource {
  @Inject SecurityIdentity identity;
  @Inject BuildRunner runner;
  @Inject BuildLogs logs;
  @Inject RepositoryUrlValidator repositoryUrls;
  @Inject ProjectCredentials credentials;
  @Inject ProjectAccess access;
  @Inject AuditService audit;

  /** The image and the commands come from the branch's {@value Workflow#PATH}. */
  public record RunRequest(String branch, String credentialRef) {}

  /**
   * Who requested the build and the credential reference are returned to admins only; the workflow
   * file only for a single build.
   */
  public record BuildResponse(
      Long id,
      Long number,
      Long projectId,
      @JsonInclude(JsonInclude.Include.NON_NULL) String requestedBy,
      Build.Status status,
      String revision,
      Instant startedAt,
      Instant finishedAt,
      String branch,
      String image,
      @JsonInclude(JsonInclude.Include.NON_NULL) String credentialRef,
      String imageDigest,
      Integer exitCode,
      Build.Location location,
      @JsonInclude(JsonInclude.Include.NON_NULL) String builderDisplayName,
      @JsonInclude(JsonInclude.Include.NON_NULL) String failureReason,
      boolean logTruncated,
      boolean pinned,
      Build.Trigger trigger,
      @JsonInclude(JsonInclude.Include.NON_NULL) String triggerActor,
      @JsonInclude(JsonInclude.Include.NON_NULL) String pullRequestProvider,
      @JsonInclude(JsonInclude.Include.NON_NULL) Integer pullRequest,
      @JsonInclude(JsonInclude.Include.NON_NULL) String workflow,
      boolean inconsistent) {}

  private BuildResponse response(Build build) {
    return response(build, false);
  }

  private BuildResponse response(Build build, boolean withWorkflow) {
    return response(build, withWorkflow, Build.inconsistent(build.projectId, List.of(build)));
  }

  private BuildResponse response(Build build, boolean withWorkflow, Set<Long> inconsistent) {
    boolean admin = identity.hasRole("admin");
    return new BuildResponse(
        build.id,
        build.number,
        build.projectId,
        admin ? build.requestedBy : null,
        build.status,
        build.revision,
        build.startedAt,
        build.finishedAt,
        build.branch,
        build.image,
        admin && !ProjectCredentials.isStoredSecret(build.credentialRef)
            ? build.credentialRef
            : null,
        build.imageDigest,
        build.exitCode,
        build.location,
        build.builderDisplayName,
        build.failureReason,
        build.logTruncated,
        build.pinned,
        build.trigger == null ? Build.Trigger.MANUAL : build.trigger,
        build.triggerActor,
        build.pullRequestProvider,
        build.pullRequest,
        withWorkflow ? build.workflow : null,
        inconsistent.contains(build.id));
  }

  /** The project's 50 newest builds. */
  @GET
  public List<BuildResponse> list(@PathParam("projectId") Long id) {
    access.visible(id);
    List<Build> builds =
        Build.<Build>find("projectId = ?1 order by number desc", id).page(0, 50).list();
    Set<Long> inconsistent = Build.inconsistent(id, builds);
    return builds.stream().map(b -> response(b, false, inconsistent)).toList();
  }

  /** One build of the project. */
  @GET
  @Path("/{buildId}")
  public BuildResponse detail(@PathParam("projectId") Long id, @PathParam("buildId") Long buildId) {
    access.visible(id);
    Build b = Build.findById(buildId);
    if (b == null || !id.equals(b.projectId)) {
      throw new NotFoundException();
    }
    return response(b, true);
  }

  /**
   * A running build returns what is stored so far. Authenticated callers get the whole log by
   * default; {@code offset}, {@code limit} and {@code tail} allow partial reads without a cap.
   */
  @GET
  @Path("/{buildId}/log")
  @Produces("text/plain; charset=UTF-8")
  public Response log(
      @PathParam("projectId") Long id,
      @PathParam("buildId") Long buildId,
      @QueryParam("offset") Long offset,
      @QueryParam("limit") Long limit,
      @QueryParam("tail") Long tail) {
    detail(id, buildId);
    long size = logs.size(buildId);
    BuildLogs.Range range;
    try {
      range = BuildLogs.range(size, offset, limit, tail, -1);
    } catch (IllegalArgumentException e) {
      throw new BadRequestException(e.getMessage());
    }
    return LogResponses.stream(logs, buildId, size, range);
  }

  /** The build's jobs in topological execution order. */
  @GET
  @Path("/{buildId}/jobs")
  public List<BuildJobExecution.View> jobs(
      @PathParam("projectId") Long id, @PathParam("buildId") Long buildId) {
    detail(id, buildId);
    return BuildJobExecution.of(buildId).stream().map(BuildJobExecution::toView).toList();
  }

  /** Streams an individual job's log. */
  @GET
  @Path("/{buildId}/jobs/{jobId}/log")
  @Produces("text/plain; charset=UTF-8")
  public Response jobLog(
      @PathParam("projectId") Long id,
      @PathParam("buildId") Long buildId,
      @PathParam("jobId") Long jobId,
      @QueryParam("offset") Long offset,
      @QueryParam("limit") Long limit,
      @QueryParam("tail") Long tail) {
    detail(id, buildId);
    BuildJobExecution job = BuildJobExecution.findById(jobId);
    if (job == null || !buildId.equals(job.buildId)) {
      throw new NotFoundException();
    }
    long size = logs.sizeJob(jobId);
    BuildLogs.Range range;
    try {
      range = BuildLogs.range(size, offset, limit, tail, -1);
    } catch (IllegalArgumentException e) {
      throw new BadRequestException(e.getMessage());
    }
    return LogResponses.streamJob(logs, jobId, size, range);
  }

  /** Pins a build so retention cleanup keeps it. */
  @PUT
  @Path("/{buildId}/pin")
  @Transactional
  @Audited(action = AuditAction.BUILD_PIN, target = AuditTargetType.BUILD, summary = "Pin build")
  public BuildResponse pin(@PathParam("projectId") Long id, @PathParam("buildId") Long buildId) {
    return setPinned(id, buildId, true);
  }

  /** Unpins a build so retention cleanup may remove it. */
  @DELETE
  @Path("/{buildId}/pin")
  @Transactional
  @Audited(
      action = AuditAction.BUILD_UNPIN,
      target = AuditTargetType.BUILD,
      summary = "Unpin build")
  public BuildResponse unpin(@PathParam("projectId") Long id, @PathParam("buildId") Long buildId) {
    return setPinned(id, buildId, false);
  }

  /** Project LEADs and global admins may pin. */
  private BuildResponse setPinned(Long id, Long buildId, boolean pinned) {
    Project p = access.editable(id);
    Build b = Build.findById(buildId);
    if (b == null || !id.equals(b.projectId)) {
      throw new NotFoundException();
    }
    b.pinned = pinned;
    audit.success(
        pinned ? AuditAction.BUILD_PIN : AuditAction.BUILD_UNPIN,
        AuditTargetType.BUILD,
        b.id,
        "#" + b.number,
        p,
        (pinned ? "Pinned" : "Unpinned") + " build #" + b.number,
        AuditDetails.of("pinned", pinned, "branch", b.branch));
    return response(b, true);
  }

  /** Global admins, project LEADs, or a requester with a global lead role may cancel. */
  @POST
  @Path("/{buildId}/cancel")
  @Audited(
      action = AuditAction.BUILD_CANCEL,
      target = AuditTargetType.BUILD,
      summary = "Cancel build")
  public BuildResponse cancel(@PathParam("projectId") Long id, @PathParam("buildId") Long buildId) {
    Project p = access.visible(id);
    Build b = Build.findById(buildId);
    if (b == null || !id.equals(b.projectId)) {
      throw new NotFoundException();
    }
    if (!access.mayCancel(p, b)) {
      throw new ForbiddenException();
    }
    if (!runner.cancel(buildId)) {
      throw new WebApplicationException(
          jakarta.ws.rs.core.Response.status(409)
              .type(MediaType.APPLICATION_JSON)
              .entity(java.util.Map.of("error", "The build has already finished."))
              .build());
    }
    audit.bestEffortSuccess(
        AuditAction.BUILD_CANCEL,
        AuditTargetType.BUILD,
        b.id,
        "#" + b.number,
        p,
        "Cancelled build #" + b.number,
        AuditDetails.of("branch", b.branch));
    return response(
        io.quarkus.narayana.jta.QuarkusTransaction.requiringNew()
            .call(() -> Build.<Build>findById(buildId)),
        true);
  }

  /** Queues a build of a branch. Project members (any role) and global admins. */
  @POST
  @Audited(
      action = AuditAction.BUILD_START,
      target = AuditTargetType.BUILD,
      summary = "Start build")
  public BuildResponse start(@PathParam("projectId") Long id, RunRequest input) {
    Project p = access.buildable(id);
    if (input == null || !Checkout.validBranch(input.branch())) {
      throw new BadRequestException("Invalid branch");
    }
    if (input.credentialRef() != null
        && !input.credentialRef().isBlank()
        && !identity.hasRole("admin")) {
      throw new ForbiddenException();
    }
    String credentialRef = ProjectResource.credential(p.privateRepository, input.credentialRef());
    try {
      repositoryUrls.validate(RepositoryUrls.cloneUrl(p.repositoryUrl));
    } catch (IllegalArgumentException e) {
      throw new BadRequestException(e.getMessage());
    }
    if (credentialRef == null && p.privateRepository) {
      // Snapshot the reference, never the token: a team token is resolved at fetch time.
      credentialRef = credentials.snapshotRef(p);
    }
    RunRequest request = new RunRequest(input.branch(), credentialRef);
    Build build = runner.submit(id, access.subject(), p.repositoryUrl, request);
    audit.bestEffortSuccess(
        AuditAction.BUILD_START,
        AuditTargetType.BUILD,
        build.id,
        "#" + build.number,
        p,
        "Started build #" + build.number,
        AuditDetails.of(
            "branch",
            build.branch,
            "trigger",
            build.trigger.name(),
            "credential",
            build.credentialRef != null));
    return response(build);
  }

  /**
   * Queues a new manual build of a finished build's branch and commit. Project members (any role)
   * and global admins. The project's current credential is used, not the one the build had, and it
   * is snapshotted like a new build: the team token first, then the environment reference.
   */
  @POST
  @Path("/{buildId}/rerun")
  @Audited(
      action = AuditAction.BUILD_RERUN,
      target = AuditTargetType.BUILD,
      summary = "Rerun build")
  public BuildResponse rerun(@PathParam("projectId") Long id, @PathParam("buildId") Long buildId) {
    Project p = access.buildable(id);
    Build b = Build.findById(buildId);
    if (b == null || !id.equals(b.projectId)) {
      throw new NotFoundException();
    }
    String reason = notRerunnable(p, b);
    if (reason != null) {
      throw new WebApplicationException(
          Response.status(409)
              .type(MediaType.APPLICATION_JSON)
              .entity(java.util.Map.of("error", reason))
              .build());
    }
    try {
      repositoryUrls.validate(RepositoryUrls.cloneUrl(p.repositoryUrl));
    } catch (IllegalArgumentException e) {
      throw new BadRequestException(e.getMessage());
    }
    Build build =
        runner.submit(
            id,
            access.subject(),
            p.repositoryUrl,
            b.branch,
            credentials.snapshotRef(p),
            b.revision,
            Build.Trigger.MANUAL,
            null,
            null,
            null);
    audit.bestEffortSuccess(
        AuditAction.BUILD_RERUN,
        AuditTargetType.BUILD,
        build.id,
        "#" + build.number,
        p,
        "Reran build #" + b.number + " as #" + build.number,
        AuditDetails.of(
            "sourceBuildId", b.id,
            "branch", build.branch,
            "revision", build.revision,
            "credential", build.credentialRef != null));
    return response(build);
  }

  /** Why the build cannot be run again, or null when it can. */
  static String notRerunnable(Project p, Build b) {
    if (b.status == Build.Status.QUEUED || b.status == Build.Status.RUNNING) {
      return "The build has not finished yet.";
    }
    // Pull request builds run without a credential from the trusted mirror only.
    if (b.trigger == Build.Trigger.PULL_REQUEST) {
      return "Pull request builds cannot be run again.";
    }
    if (b.revision == null || b.branch == null) {
      return "The build has no commit to run again.";
    }
    if (b.repositoryUrl == null
        || !java.util.Objects.equals(
            RepositoryUrls.normalize(b.repositoryUrl), RepositoryUrls.normalize(p.repositoryUrl))) {
      return "The project's repository has changed since this build.";
    }
    return null;
  }
}
