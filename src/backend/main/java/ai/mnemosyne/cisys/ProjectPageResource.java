/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.panache.common.Parameters;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotAuthorizedException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The page of a single project, addressed by its name (for example /cisys/ in the UI). Public
 * projects are readable by anyone, including visitors who are not signed in. Private projects are
 * only readable by their owner and admins; everyone else gets a 404, so the existence of a private
 * project is not revealed.
 */
@Path("/api/project-pages/{name}")
@Produces(MediaType.APPLICATION_JSON)
@PermitAll
@PublicRateLimited
public class ProjectPageResource {
  private static final int BUILD_PAGE_SIZE = 50;

  @Inject ProjectAccess access;
  @Inject BuildLogs logs;
  @Inject SecurityIdentity identity;
  @Inject UserDirectory directory;
  @Inject BuildArtifacts artifacts;

  /** Anonymous callers may read at most this many bytes of one log in one response. */
  @ConfigProperty(name = "cisys.public.log-max-bytes", defaultValue = "2097152")
  long publicLogMaxBytes;

  /** The project, as the page shows it. */
  public record ProjectInfo(
      Long id, String name, String repositoryUrl, boolean privateRepository) {}

  /**
   * Leaves out who requested the build and any credential reference, as the page may be anonymous.
   */
  public record PageBuild(
      Long id,
      Long number,
      Long projectId,
      Build.Status status,
      String revision,
      String branch,
      Build.Trigger trigger,
      @com.fasterxml.jackson.annotation.JsonInclude(
              com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
          String triggerActor,
      String image,
      Instant startedAt,
      Instant finishedAt,
      String imageDigest,
      Integer exitCode,
      Build.Location location,
      @com.fasterxml.jackson.annotation.JsonInclude(
              com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
          String builderDisplayName,
      @com.fasterxml.jackson.annotation.JsonInclude(
              com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
          String failureReason,
      boolean logTruncated,
      boolean pinned,
      boolean canPin,
      boolean canCancel,
      boolean canRerun,
      boolean canComment,
      @com.fasterxml.jackson.annotation.JsonInclude(
              com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
          String pullRequestProvider,
      @com.fasterxml.jackson.annotation.JsonInclude(
              com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
          Integer pullRequest,
      @com.fasterxml.jackson.annotation.JsonInclude(
              com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
          String workflow,
      @com.fasterxml.jackson.annotation.JsonInclude(
              com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
          String dockerfile,
      boolean inconsistent) {}

  /** A project, one page of its builds, and the exclusive cursor for any older results. */
  public record ProjectPage(ProjectInfo project, List<PageBuild> builds, Long nextBefore) {}

  /** Up to 50 matching builds, ordered newest build number first. */
  @GET
  public ProjectPage page(
      @PathParam("name") String name,
      @QueryParam("branch") String branch,
      @QueryParam("before") Long before,
      @QueryParam("from") String from,
      @QueryParam("to") String to,
      @QueryParam("timeZone") String timeZone) {
    Project p = access.visible(name);
    if (before != null && before <= 0) {
      throw new BadRequestException("before must be a positive build number");
    }
    String branchFilter = branch == null ? "" : branch.trim();
    String filter = "projectId = :projectId";
    Parameters parameters = Parameters.with("projectId", p.id);
    if (!branchFilter.isEmpty()) {
      filter += " and branch = :branch";
      parameters.and("branch", branchFilter);
    }
    if (before != null) {
      filter += " and number < :before";
      parameters.and("before", before);
    }
    DateRange range = dateRange(from, to, timeZone);
    if (range.start() != null) {
      filter += " and coalesce(requestedAt, startedAt) >= :from";
      parameters.and("from", range.start());
    }
    if (range.end() != null) {
      filter += " and coalesce(requestedAt, startedAt) < :until";
      parameters.and("until", range.end());
    }
    List<Build> rows =
        Build.<Build>find(filter + " order by number desc", parameters)
            .page(0, BUILD_PAGE_SIZE + 1)
            .list();
    Long nextBefore = null;
    if (rows.size() > BUILD_PAGE_SIZE) {
      rows = rows.subList(0, BUILD_PAGE_SIZE);
      nextBefore = rows.getLast().number;
    }
    // Pin/unpin authority: Project LEAD and Global ADMIN, whatever the caller may see.
    boolean canPin = access.canPin(p);
    Set<Long> inconsistent = Build.inconsistent(p.id, rows);
    List<PageBuild> builds =
        rows.stream()
            .map(b ->
                pageBuild(
                    b,
                    canPin,
                    access.canCancel(p, b),
                    false,
                    false,
                    false,
                    inconsistent.contains(b.id)))
            .toList();
    return new ProjectPage(
        new ProjectInfo(p.id, p.name, p.repositoryUrl, p.privateRepository), builds, nextBefore);
  }

  private record DateRange(Instant start, Instant end) {}

  private static DateRange dateRange(String from, String to, String timeZone) {
    if (from == null && to == null) {
      return new DateRange(null, null);
    }
    try {
      LocalDate first = historyDate(from, "from");
      LocalDate last = historyDate(to, "to");
      if (first != null && last != null && first.isAfter(last)) {
        throw new BadRequestException("from must be on or before to");
      }
      ZoneId zone = timeZone == null ? ZoneOffset.UTC : ZoneId.of(timeZone);
      return new DateRange(
          first == null ? null : first.atStartOfDay(zone).toInstant(),
          last == null ? null : last.plusDays(1).atStartOfDay(zone).toInstant());
    } catch (DateTimeException ex) {
      throw new BadRequestException("Invalid build history date or time zone", ex);
    }
  }

  private static LocalDate historyDate(String value, String name) {
    if (value == null) {
      return null;
    }
    LocalDate date = LocalDate.parse(value);
    if (date.getYear() < 1 || date.getYear() > 9999) {
      throw new BadRequestException(name + " must be between the years 1 and 9999");
    }
    return date;
  }

  /**
   * One build of a project, for the dedicated build page. Visibility matches the project page and
   * the log.
   */
  @GET
  @Path("/builds/{buildId}")
  public PageBuild build(@PathParam("name") String name, @PathParam("buildId") Long buildId) {
    Project p = access.visible(name);
    Build b = Build.findById(buildId);
    if (b == null || !p.id.equals(b.projectId)) {
      throw new NotFoundException();
    }
    return pageBuild(
        b,
        access.canPin(p),
        access.canCancel(p, b),
        access.canRerun(p, b),
        access.canComment(p),
        true,
        Build.inconsistent(p.id, List.of(b)).contains(b.id));
  }

  /** The build's comments, newest first. Visibility matches the build page. */
  @GET
  @Path("/builds/{buildId}/comments")
  public List<BuildCommentResource.View> comments(
      @PathParam("name") String name, @PathParam("buildId") Long buildId) {
    Project p = access.visible(name);
    Build b = Build.findById(buildId);
    if (b == null || !p.id.equals(b.projectId)) {
      throw new NotFoundException();
    }
    return BuildCommentResource.views(
        BuildComment.of(buildId),
        access.subjectOrNull(),
        access.canComment(p),
        access.canManage(p, ProjectMember.TeamRole.LEAD),
        directory);
  }

  /** One stored report of a build; see {@link ReportType}. */
  public record PageReport(
      String type, String name, ReportType.Format format, String content, boolean truncated) {}

  /** The build's reports, in workflow order, for whoever can see the build. */
  @GET
  @Path("/builds/{buildId}/reports")
  public List<PageReport> reports(
      @PathParam("name") String name, @PathParam("buildId") Long buildId) {
    Project p = access.visible(name);
    Build b = Build.findById(buildId);
    if (b == null || !p.id.equals(b.projectId)) {
      throw new NotFoundException();
    }
    return BuildReport.of(buildId).stream()
        .map(r -> new PageReport(r.type, r.name, r.format, r.content, r.truncated))
        .toList();
  }

  /** A build's artifacts; {@code truncated} when a limit cut them or the archive was damaged. */
  public record PageArtifacts(boolean truncated, List<BuildArtifacts.Info> files) {}

  /** The build's artifacts, by path. Downloads need a signed-in caller who can see the build. */
  @GET
  @Path("/builds/{buildId}/artifacts")
  public PageArtifacts artifacts(
      @PathParam("name") String name, @PathParam("buildId") Long buildId) {
    Build b = signedInBuild(name, buildId);
    return new PageArtifacts(artifacts.truncated(b.id), artifacts.list(b.id));
  }

  /** One artifact, always as a download, so the browser never renders it on this origin. */
  @GET
  @Path("/builds/{buildId}/artifacts/{artifactId}")
  @Produces(MediaType.APPLICATION_OCTET_STREAM)
  public Response artifact(
      @PathParam("name") String name,
      @PathParam("buildId") Long buildId,
      @PathParam("artifactId") Long artifactId) {
    Build b = signedInBuild(name, buildId);
    BuildArtifacts.Info i = artifactId == null ? null : artifacts.find(b.id, artifactId);
    if (i == null) {
      throw new NotFoundException();
    }
    String file = i.path().substring(i.path().lastIndexOf('/') + 1);
    return download(
            out -> artifacts.streamTo(i.id(), out), MediaType.APPLICATION_OCTET_STREAM, file)
        .build();
  }

  /** Every artifact of the build as one ZIP archive. */
  @GET
  @Path("/builds/{buildId}/artifacts.zip")
  @Produces("application/zip")
  public Response artifactsZip(@PathParam("name") String name, @PathParam("buildId") Long buildId) {
    Build b = signedInBuild(name, buildId);
    return download(
            out -> artifacts.zipTo(b.id, out),
            "application/zip",
            name + "-" + (b.number == null ? b.id : b.number) + "-artifacts.zip")
        .build();
  }

  private Build signedInBuild(String name, Long buildId) {
    if (identity.isAnonymous()) {
      throw new NotAuthorizedException("Bearer");
    }
    Project p = access.visible(name);
    Build b = Build.findById(buildId);
    if (b == null || !p.id.equals(b.projectId)) {
      throw new NotFoundException();
    }
    return b;
  }

  private static Response.ResponseBuilder download(StreamingOutput body, String type, String file) {
    String ascii = file.replaceAll("[^A-Za-z0-9._-]", "_");
    String encoded = URLEncoder.encode(file, StandardCharsets.UTF_8).replace("+", "%20");
    return Response.ok(body)
        .type(type)
        .header(
            "Content-Disposition",
            "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded)
        .header("X-Content-Type-Options", "nosniff")
        .header("Content-Security-Policy", "sandbox");
  }

  /**
   * The workflow file and the generated Dockerfile are sent for a single build only, as they can be
   * large.
   */
  private PageBuild pageBuild(
      Build b,
      boolean canPin,
      boolean canCancel,
      boolean canRerun,
      boolean canComment,
      boolean withWorkflow,
      boolean inconsistent) {
    return new PageBuild(
        b.id,
        b.number,
        b.projectId,
        b.status,
        b.revision,
        b.branch,
        b.trigger == null ? Build.Trigger.MANUAL : b.trigger,
        b.triggerActor,
        b.image,
        b.startedAt,
        b.finishedAt,
        b.imageDigest,
        b.exitCode,
        b.location,
        identity.isAnonymous() ? null : b.builderDisplayName,
        identity.isAnonymous() ? FailureReasons.publicReason(b.failureReason) : b.failureReason,
        b.logTruncated,
        b.pinned,
        canPin,
        canCancel,
        canRerun,
        canComment,
        b.pullRequestProvider,
        b.pullRequest,
        withWorkflow ? b.workflow : null,
        withWorkflow ? b.dockerfile : null,
        inconsistent);
  }

  /**
   * Streams a public build log. Anonymous callers are capped at {@code cisys.public.log-max-bytes}
   * per response; use {@code offset}, {@code limit} or {@code tail} to page through a larger log.
   * The headers expose the total size and the returned range so a client can continue.
   */
  @GET
  @Path("/builds/{buildId}/log")
  @Produces("text/plain; charset=UTF-8")
  public Response log(
      @PathParam("name") String name,
      @PathParam("buildId") Long buildId,
      @QueryParam("offset") Long offset,
      @QueryParam("limit") Long limit,
      @QueryParam("tail") Long tail) {
    Project p = access.visible(name);
    Build b = Build.findById(buildId);
    if (b == null || !p.id.equals(b.projectId)) {
      throw new NotFoundException();
    }
    long size = logs.size(buildId);
    // The size and range are a snapshot; a running build may append while this response streams.
    // Signed-in visitors, including the owner on a private project, still get the whole log.
    long maxBytes = identity.isAnonymous() ? publicLogMaxBytes : -1;
    BuildLogs.Range range;
    try {
      range = BuildLogs.range(size, offset, limit, tail, maxBytes);
    } catch (IllegalArgumentException e) {
      throw new BadRequestException(e.getMessage());
    }
    return LogResponses.stream(logs, buildId, size, range);
  }

  /** The build's jobs in topological execution order. */
  @GET
  @Path("/builds/{buildId}/jobs")
  public List<BuildJobExecution.View> jobs(
      @PathParam("name") String name, @PathParam("buildId") Long buildId) {
    Project p = access.visible(name);
    Build b = Build.findById(buildId);
    if (b == null || !p.id.equals(b.projectId)) {
      throw new NotFoundException();
    }
    return BuildJobExecution.of(buildId).stream().map(BuildJobExecution::toView).toList();
  }

  /**
   * Streams an individual job's log. Anonymous callers are capped at {@code
   * cisys.public.log-max-bytes} per response, matching the build log endpoint.
   */
  @GET
  @Path("/builds/{buildId}/jobs/{jobId}/log")
  @Produces("text/plain; charset=UTF-8")
  public Response jobLog(
      @PathParam("name") String name,
      @PathParam("buildId") Long buildId,
      @PathParam("jobId") Long jobId,
      @QueryParam("offset") Long offset,
      @QueryParam("limit") Long limit,
      @QueryParam("tail") Long tail) {
    Project p = access.visible(name);
    Build b = Build.findById(buildId);
    if (b == null || !p.id.equals(b.projectId)) {
      throw new NotFoundException();
    }
    BuildJobExecution job = BuildJobExecution.findById(jobId);
    if (job == null || !buildId.equals(job.buildId)) {
      throw new NotFoundException();
    }
    long size = logs.sizeJob(jobId);
    long maxBytes = identity.isAnonymous() ? publicLogMaxBytes : -1;
    BuildLogs.Range range;
    try {
      range = BuildLogs.range(size, offset, limit, tail, maxBytes);
    } catch (IllegalArgumentException e) {
      throw new BadRequestException(e.getMessage());
    }
    return LogResponses.streamJob(logs, jobId, size, range);
  }
}
