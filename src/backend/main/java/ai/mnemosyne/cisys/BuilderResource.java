/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.vertx.core.http.HttpServerRequest;
import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The remote-builder control plane. {@link BuilderAuthFilter} authenticates everything except the
 * enrol exchange, which proves possession of a single-use token instead.
 */
@Path("/api/builder")
@PermitAll
@Produces(MediaType.APPLICATION_JSON)
public class BuilderResource {
  static final int MAX_VERSION = 50;
  static final int MAX_SLOTS = 256;
  static final int MAX_RUNNING = 1000;
  static final int MAX_SESSION = 64;
  static final int MAX_FAILURE_REASON = 500;
  static final int MAX_REVISION = 255;
  static final int MAX_IMAGE = 255;
  static final int MIN_EXIT_CODE = 0;
  static final int MAX_EXIT_CODE = 255;

  @Inject BuilderEnrolmentService service;
  @Inject BuilderEnrolRateLimiter limiter;
  @Inject BuilderControlPlane control;
  @Inject SourceArchiveService sourceArchives;
  @Inject BuildLogs logs;
  @Inject BuilderLogUploads logUploads;
  @Inject BuildArtifacts artifacts;
  @Inject BuildRunner runner;
  @Inject BuilderRequestContext builderContext;
  @Inject AuditService audit;
  @Context HttpServerRequest http;
  @Context HttpHeaders headers;

  @ConfigProperty(name = "cisys.builders.lease-seconds", defaultValue = "30")
  long leaseSeconds;

  @ConfigProperty(name = "cisys.builders.trusted-proxies")
  java.util.Optional<String> trustedProxies;

  /** A single-use enrolment token and optional agent metadata. */
  public record EnrolRequest(String token, String name, String version, Integer slots) {}

  /** The builder id and the credential shown only once. */
  public record EnrolResponse(Long builderId, String credential) {}

  /** A claim: the session, its slot count, and the builds the agent already knows about. */
  public record ClaimRequest(String sessionId, Integer slots, List<Long> running) {}

  /** Liveness plus the same session/version/slot/run information as a claim. */
  public record HeartbeatRequest(
      String sessionId, String version, Integer slots, List<Long> running) {}

  /** A body that only carries the agent session id. */
  public record SessionRequest(String sessionId) {}

  /** The terminal result of one owned build. */
  public record CompleteRequest(
      String sessionId,
      String status,
      Integer exitCode,
      String imageDigest,
      Boolean logTruncated,
      String failureReason,
      Long logBytes,
      String revision,
      String workflow,
      String image,
      String dockerfile) {}

  /** A positive acknowledgement for idempotent builder writes. */
  public record Accepted(boolean accepted) {}

  /** Exchanges a single-use token for a builder credential. */
  @POST
  @Path("/enrol")
  @Consumes(MediaType.APPLICATION_JSON)
  @Audited(
      action = AuditAction.BUILDER_ENROL,
      target = AuditTargetType.BUILDER,
      summary = "Enrol builder")
  public Response enrol(EnrolRequest input) {
    long retryAfter = limiter.acquire(clientAddress(), System.currentTimeMillis());
    if (retryAfter > 0) {
      return Response.status(429)
          .type(MediaType.APPLICATION_JSON)
          .header("Retry-After", retryAfter)
          .entity(Map.of("error", "Too many enrolment attempts. Try again later."))
          .build();
    }
    if (input == null || input.token() == null || input.token().isBlank()) {
      throw new BadRequestException("An enrolment token is required");
    }
    if (input.version() != null && input.version().length() > MAX_VERSION) {
      throw new BadRequestException("The builder version is too long");
    }
    if (input.slots() != null && (input.slots() < 1 || input.slots() > MAX_SLOTS)) {
      throw new BadRequestException("Slots must be between 1 and " + MAX_SLOTS);
    }
    BuilderEnrolmentService.Enrolment enrolment =
        service.enrol(input.token(), input.version(), input.slots());
    if (enrolment == null) {
      return Response.status(401)
          .type(MediaType.APPLICATION_JSON)
          .entity(Map.of("error", "The enrolment token is invalid or expired"))
          .build();
    }
    audit.bestEffortSuccess(
        AuditAction.BUILDER_ENROL,
        AuditTargetType.BUILDER,
        enrolment.builderId(),
        enrolment.builderName(),
        (Long) null,
        (String) null,
        "Enrolled builder " + enrolment.builderName(),
        Map.of());
    return Response.ok(new EnrolResponse(enrolment.builderId(), enrolment.credential())).build();
  }

  /** Claims work, replays unreported unacked builds, and reports ids to kill. */
  @POST
  @Path("/claim")
  @Consumes(MediaType.APPLICATION_JSON)
  @Transactional
  @Audited(
      action = AuditAction.BUILDER_CLAIM,
      target = AuditTargetType.BUILDER,
      summary = "Claim builds")
  public Response claim(ClaimRequest input) {
    if (input == null) {
      throw new BadRequestException("A claim body is required");
    }
    String session = session(input.sessionId());
    checkSlots(input.slots());
    List<Long> running = checkRunning(input.running());
    try {
      BuilderControlPlane.ClaimResult result =
          control.claim(builderContext.id(), session, input.slots(), running, true);
      audit.bestEffortSuccess(
          AuditAction.BUILDER_CLAIM,
          AuditTargetType.BUILDER,
          builderContext.id(),
          builderContext.name(),
          (Long) null,
          (String) null,
          "Claimed " + result.jobs().size() + " builds",
          Map.of("jobs", result.jobs().size(), "kill", result.kill().size()));
      return Response.ok(result).build();
    } catch (BuilderControlPlane.SessionConflict e) {
      return conflict(e.getMessage());
    }
  }

  /** Reports liveness; the same session/takeover rules apply but no new work is claimed. */
  @POST
  @Path("/heartbeat")
  @Consumes(MediaType.APPLICATION_JSON)
  @Transactional
  public Response heartbeat(HeartbeatRequest input) {
    if (input == null) {
      throw new BadRequestException("A heartbeat body is required");
    }
    String session = session(input.sessionId());
    checkVersion(input.version());
    checkSlots(input.slots());
    List<Long> running = checkRunning(input.running());
    try {
      BuilderControlPlane.HeartbeatResult result =
          control.heartbeat(builderContext.id(), session, input.slots(), running);
      return Response.ok(result).build();
    } catch (BuilderControlPlane.SessionConflict e) {
      return conflict(e.getMessage());
    }
  }

  /** Releases the session after a graceful shutdown once no build is running. */
  @POST
  @Path("/release")
  @Consumes(MediaType.APPLICATION_JSON)
  @Transactional
  @Audited(
      action = AuditAction.BUILDER_RELEASE,
      target = AuditTargetType.BUILDER,
      summary = "Release builder session")
  public Response release(SessionRequest input) {
    String session = session(input == null ? null : input.sessionId());
    if (!control.release(builderContext.id(), session)) {
      return conflict("The session cannot be released while builds are running");
    }
    audit.bestEffortSuccess(
        AuditAction.BUILDER_RELEASE,
        AuditTargetType.BUILDER,
        builderContext.id(),
        builderContext.name(),
        (Long) null,
        (String) null,
        "Released builder session",
        Map.of());
    return Response.noContent().build();
  }

  /** Ack-before-start: the agent starts the container only after this returns 200. */
  @POST
  @Path("/builds/{id}/started")
  @Consumes(MediaType.APPLICATION_JSON)
  @Transactional
  @Audited(
      action = AuditAction.BUILDER_STARTED,
      target = AuditTargetType.BUILD,
      summary = "Acknowledge build start")
  public Response started(@PathParam("id") Long id, SessionRequest input) {
    String session = session(input == null ? null : input.sessionId());
    BuilderControlPlane.WriteResult result =
        id == null
            ? BuilderControlPlane.WriteResult.NOT_FOUND
            : control.started(id, builderContext.id(), session);
    if (result != BuilderControlPlane.WriteResult.OK) {
      return writeFailure(result);
    }
    audit.bestEffortSuccess(
        AuditAction.BUILDER_STARTED,
        AuditTargetType.BUILD,
        id,
        null,
        (Long) null,
        (String) null,
        "Acknowledged build " + id,
        Map.of());
    return Response.ok(new Accepted(true)).build();
  }

  /** Renews the lease and reports cancellation/deadline. */
  @POST
  @Path("/builds/{id}/lease")
  @Consumes(MediaType.APPLICATION_JSON)
  @Transactional
  public Response lease(@PathParam("id") Long id, SessionRequest input) {
    String session = session(input == null ? null : input.sessionId());
    BuilderControlPlane.LeaseOutcome outcome =
        id == null
            ? new BuilderControlPlane.LeaseOutcome(BuilderControlPlane.WriteResult.NOT_FOUND, null)
            : control.lease(id, builderContext.id(), session);
    if (outcome.result() != BuilderControlPlane.WriteResult.OK) {
      return writeFailure(outcome.result());
    }
    return Response.ok(outcome.lease()).build();
  }

  /** Reports the terminal result. Only PASSED, FAILED, and CANCELLED are accepted. */
  @POST
  @Path("/builds/{id}/complete")
  @Consumes(MediaType.APPLICATION_JSON)
  @Audited(
      action = AuditAction.BUILDER_COMPLETE,
      target = AuditTargetType.BUILD,
      summary = "Complete build")
  public Response complete(@PathParam("id") Long id, CompleteRequest input) {
    if (input == null) {
      throw new BadRequestException("A completion body is required");
    }
    String session = session(input.sessionId());
    Build.Status status = completionStatus(input.status());
    checkFailureReason(input.failureReason());
    checkExitCode(input.exitCode());
    if (input.logBytes() != null && input.logBytes() < 0) {
      throw new BadRequestException("The log byte count must not be negative");
    }
    if (input.imageDigest() != null && input.imageDigest().length() > 300) {
      throw new BadRequestException("The image digest is too long");
    }
    checkMetadata(input.revision(), input.workflow(), input.image(), input.dockerfile());
    BuilderControlPlane.WriteResult result =
        id == null
            ? BuilderControlPlane.WriteResult.NOT_FOUND
            : QuarkusTransaction.requiringNew()
                .call(() ->
                    control.complete(
                        id,
                        builderContext.id(),
                        session,
                        status,
                        input.exitCode(),
                        input.imageDigest(),
                        Boolean.TRUE.equals(input.logTruncated()),
                        input.failureReason(),
                        input.revision(),
                        input.workflow(),
                        input.image(),
                        input.dockerfile()));
    if (result != BuilderControlPlane.WriteResult.OK) {
      return writeFailure(result);
    }
    sourceArchives.delete(id);
    checkLogComplete(id, input.logBytes(), Boolean.TRUE.equals(input.logTruncated()));
    audit.bestEffortSuccess(
        AuditAction.BUILDER_COMPLETE,
        AuditTargetType.BUILD,
        id,
        null,
        (Long) null,
        (String) null,
        "Completed build " + id + " as " + status,
        Map.of("status", status.name()));
    return Response.ok(new Accepted(true)).build();
  }

  /**
   * Compares the agent's byte count with what arrived, unless the agent already marked the log
   * truncated. A mismatch keeps the build's result but flags the log and records an audit event.
   */
  private void checkLogComplete(Long id, Long reported, boolean truncated) {
    if (truncated || reported == null) {
      return;
    }
    long stored = logs.size(id);
    if (stored == reported) {
      return;
    }
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build build = Build.findById(id);
          if (build != null) {
            build.logIncomplete = true;
          }
        });
    logs.appendLine(
        id,
        "==> The uploaded log is incomplete: the agent reported "
            + reported
            + " bytes but "
            + stored
            + " arrived");
    audit.bestEffortSuccess(
        AuditAction.BUILDER_LOG_INCOMPLETE,
        AuditTargetType.BUILD,
        id,
        null,
        (Long) null,
        (String) null,
        "Incomplete log for build " + id,
        Map.of("reported", reported, "stored", stored));
  }

  /** Appends one chunk of the build log at the offset the server expects. */
  @POST
  @Path("/builds/{id}/log")
  @Consumes(MediaType.APPLICATION_OCTET_STREAM)
  public Response log(@PathParam("id") Long id, byte[] body) {
    String session = session(null);
    long offset = parseLogOffset(headers.getHeaderString("X-Cisys-Log-Offset"));
    String sha256 = headers.getHeaderString("X-Cisys-Log-Sha256");
    try {
      BuilderLogUploads.Uploaded uploaded =
          logUploads.upload(
              builderContext.id(), id, session, offset, sha256, body == null ? new byte[0] : body);
      return Response.ok(Map.of("accepted", true, "offset", uploaded.offset()))
          .header("X-Cisys-Log-Min-Interval-Ms", uploaded.minIntervalMillis())
          .build();
    } catch (BuilderLogUploads.NotFound e) {
      return notFound();
    } catch (BuilderLogUploads.TooLarge e) {
      return Response.status(413)
          .type(MediaType.APPLICATION_JSON)
          .entity(Map.of("error", "The log chunk is too large"))
          .build();
    } catch (BuilderLogUploads.Gap e) {
      return Response.status(409)
          .type(MediaType.APPLICATION_JSON)
          .entity(
              Map.of("error", "The log chunk is out of order", "expectedOffset", e.expectedOffset))
          .build();
    } catch (BuilderLogUploads.Checksum e) {
      return Response.status(400)
          .type(MediaType.APPLICATION_JSON)
          .entity(Map.of("error", "The log chunk checksum does not match"))
          .build();
    } catch (BuilderLogUploads.TooFast e) {
      return Response.status(429)
          .type(MediaType.APPLICATION_JSON)
          .header("Retry-After", e.retryAfterSeconds)
          .entity(Map.of("error", "The log is being uploaded too quickly"))
          .build();
    }
  }

  /** Stores the artifact archive the agent uploaded, using the local artifact limits. */
  @POST
  @Path("/builds/{id}/artifacts")
  @Consumes(MediaType.APPLICATION_OCTET_STREAM)
  public Response artifacts(@PathParam("id") Long id, InputStream body) {
    String session = session(null);
    boolean owned =
        id != null
            && QuarkusTransaction.requiringNew()
                .call(() -> {
                  Build build = Build.findById(id);
                  return build != null
                      && build.ownerId != null
                      && build.ownerId.equals(builderContext.id())
                      && session.equals(build.ownerSession)
                      && build.status == Build.Status.RUNNING;
                });
    if (!owned) {
      return notFound();
    }
    try {
      int[] limits =
          QuarkusTransaction.requiringNew()
              .call(() -> new int[] {runner.maxArtifactMib(), runner.maxArtifactFiles()});
      List<String> notes = new java.util.ArrayList<>();
      ArtifactArchive.Result result =
          artifacts.store(
              id,
              parseArtifacts(headers.getHeaderString("X-Cisys-Artifact-Map")),
              body,
              limits[0] * 1024L * 1024L,
              limits[1],
              notes::add);
      // The agent logs these, so a remote build's truncation and damage markers are exactly the
      // local executor's.
      return Response.ok(
              Map.of(
                  "files",
                  result.files(),
                  "bytes",
                  result.bytes(),
                  "truncated",
                  result.truncated(),
                  "notes",
                  notes))
          .build();
    } catch (BuildArtifacts.AlreadyStored e) {
      return Response.status(409)
          .type(MediaType.APPLICATION_JSON)
          .entity(Map.of("error", "The build already has an artifact archive"))
          .build();
    } catch (RuntimeException e) {
      // The build result never changes because an upload failed; the agent only logs it.
      return Response.status(400)
          .type(MediaType.APPLICATION_JSON)
          .entity(Map.of("error", "The artifact archive could not be stored"))
          .build();
    }
  }

  private static final tools.jackson.databind.json.JsonMapper JSON =
      new tools.jackson.databind.json.JsonMapper();

  @SuppressWarnings("unchecked")
  private static List<Workflow.Artifact> parseArtifacts(String header) {
    if (header == null || header.isBlank()) {
      return List.of();
    }
    List<java.util.Map<String, Object>> raw = JSON.readValue(header, List.class);
    List<Workflow.Artifact> out = new java.util.ArrayList<>();
    for (java.util.Map<String, Object> entry : raw) {
      out.add(
          new Workflow.Artifact(
              String.valueOf(entry.get("name")), String.valueOf(entry.get("path"))));
    }
    return out;
  }

  private static long parseLogOffset(String header) {
    if (header == null || header.isBlank()) {
      throw new BadRequestException("A log offset is required");
    }
    try {
      long value = Long.parseLong(header.trim());
      if (value < 0) {
        throw new NumberFormatException();
      }
      return value;
    } catch (NumberFormatException e) {
      throw new BadRequestException("The log offset is invalid");
    }
  }

  /** Streams the tar source archive for a build this builder owns and is still running. */
  @GET
  @Path("/builds/{id}/source")
  public Response source(@PathParam("id") Long id) {
    SourceArchiveService.Archive archive;
    try {
      archive = sourceArchives.getOrBuild(builderContext.id(), id);
    } catch (SourceArchiveService.NotFound e) {
      return notFound();
    } catch (SourceArchiveService.Expired e) {
      return Response.status(410)
          .type(MediaType.APPLICATION_JSON)
          .entity(Map.of("error", "The source archive has expired; request it again"))
          .build();
    } catch (SourceArchiveService.Busy e) {
      return Response.status(503)
          .type(MediaType.APPLICATION_JSON)
          .header("Retry-After", e.retryAfterSeconds)
          .entity(Map.of("error", "A source archive is already being prepared"))
          .build();
    } catch (SourceArchiveService.Failed e) {
      return Response.status(500)
          .type(MediaType.APPLICATION_JSON)
          .entity(Map.of("error", "The source archive could not be prepared"))
          .build();
    }
    StreamingOutput body =
        output -> {
          try (InputStream in = Files.newInputStream(archive.path())) {
            in.transferTo(output);
          }
        };
    Response.ResponseBuilder response =
        Response.ok(body)
            .type("application/x-tar")
            .header("X-Cisys-Source-Sha256", archive.sha256())
            .header("X-Cisys-Source-Size", archive.size())
            .header("X-Cisys-Source-Entries", archive.entries())
            .header("X-Cisys-Source-Expires", archive.expiresAt().toString())
            .header(HttpHeaders.CONTENT_LENGTH, archive.size());
    if (archive.revision() != null) {
      response.header("X-Cisys-Revision", archive.revision());
    }
    return response.build();
  }

  private String session(String body) {
    String header = headers == null ? null : headers.getHeaderString("X-Cisys-Session");
    String value = body != null && !body.isBlank() ? body : header;
    if (value == null || value.isBlank()) {
      throw new BadRequestException("A session id is required");
    }
    if (value.length() > MAX_SESSION) {
      throw new BadRequestException("The session id is too long");
    }
    return value;
  }

  private static void checkVersion(String version) {
    if (version != null && version.length() > MAX_VERSION) {
      throw new BadRequestException("The builder version is too long");
    }
  }

  private static void checkSlots(Integer slots) {
    if (slots != null && (slots < 1 || slots > MAX_SLOTS)) {
      throw new BadRequestException("Slots must be between 1 and " + MAX_SLOTS);
    }
  }

  private static List<Long> checkRunning(List<Long> running) {
    if (running == null) {
      return List.of();
    }
    if (running.size() > MAX_RUNNING) {
      throw new BadRequestException("Too many running builds are reported");
    }
    for (Long id : running) {
      if (id == null) {
        throw new BadRequestException("Running build ids must not be null");
      }
    }
    return running;
  }

  private static Build.Status completionStatus(String raw) {
    if (raw == null || raw.isBlank()) {
      throw new BadRequestException("A completion status is required");
    }
    Build.Status status;
    try {
      status = Build.Status.valueOf(raw.toUpperCase(java.util.Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new BadRequestException("Unknown completion status");
    }
    if (status != Build.Status.PASSED
        && status != Build.Status.FAILED
        && status != Build.Status.CANCELLED) {
      throw new BadRequestException("Completion status must be PASSED, FAILED, or CANCELLED");
    }
    return status;
  }

  private static void checkFailureReason(String reason) {
    if (reason != null && reason.length() > MAX_FAILURE_REASON) {
      throw new BadRequestException("The failure reason is too long");
    }
  }

  private static void checkMetadata(
      String revision, String workflow, String image, String dockerfile) {
    if (revision != null && revision.length() > MAX_REVISION) {
      throw new BadRequestException("The revision is too long");
    }
    if (workflow != null && workflow.length() > Workflow.MAX_BYTES) {
      throw new BadRequestException("The workflow is too long");
    }
    if (image != null && image.length() > MAX_IMAGE) {
      throw new BadRequestException("The image is too long");
    }
    if (dockerfile != null && dockerfile.length() > Build.MAX_DOCKERFILES) {
      throw new BadRequestException("The Dockerfile is too long");
    }
  }

  private static void checkExitCode(Integer exitCode) {
    if (exitCode != null && (exitCode < MIN_EXIT_CODE || exitCode > MAX_EXIT_CODE)) {
      throw new BadRequestException(
          "Exit code must be between " + MIN_EXIT_CODE + " and " + MAX_EXIT_CODE);
    }
  }

  private static Response conflict(String message) {
    return Response.status(409)
        .type(MediaType.APPLICATION_JSON)
        .entity(Map.of("error", message))
        .build();
  }

  private static Response writeFailure(BuilderControlPlane.WriteResult result) {
    if (result == BuilderControlPlane.WriteResult.SESSION_MISMATCH) {
      return Response.status(409)
          .type(MediaType.APPLICATION_JSON)
          .entity(
              Map.of(
                  "error", "The session does not own this build",
                  "code", "SESSION_MISMATCH"))
          .build();
    }
    return notFound();
  }

  private static Response notFound() {
    return Response.status(404)
        .type(MediaType.APPLICATION_JSON)
        .entity(Map.of("error", "The build is not owned by this builder session"))
        .build();
  }

  private String clientAddress() {
    String remote;
    try {
      remote = http.remoteAddress() == null ? "unknown" : http.remoteAddress().hostAddress();
    } catch (RuntimeException e) {
      remote = "unknown";
    }
    return BuilderProxyPolicy.clientAddress(
        remote, http.getHeader("X-Forwarded-For"), trustedProxies.orElse(""));
  }
}
