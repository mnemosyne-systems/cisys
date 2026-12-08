/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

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
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Admin management of trusted remote builders. */
@Path("/api/builders")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
public class BuilderAdminResource {
  static final int MAX_NAME = 100;
  static final int MAX_SLOTS = 256;

  @Inject BuilderEnrolmentService service;
  @Inject SecurityIdentity identity;
  @Inject AuditService audit;

  /** Test hook: runs after the name pre-check and before the insert, to force a creation race. */
  volatile Runnable beforeCreateHook;

  void setBeforeCreateHook(Runnable hook) {
    beforeCreateHook = hook;
  }

  /** The admin's view of a builder; it never includes a credential or enrolment token. */
  public record BuilderView(
      Long id,
      String name,
      String status,
      int slots,
      String version,
      Instant lastSeenAt,
      Instant createdAt,
      Instant revokedAt,
      int runningBuilds) {
    static BuilderView of(Builder b) {
      return new BuilderView(
          b.id,
          b.name,
          b.status.name(),
          b.slots,
          b.version,
          b.lastSeenAt,
          b.createdAt,
          b.revokedAt,
          (int) Build.count("ownerId = ?1 and status = ?2", b.id, Build.Status.RUNNING));
    }
  }

  /** The create response shows the enrolment token exactly once. */
  public record CreatedBuilder(
      Long id,
      String name,
      String status,
      int slots,
      String version,
      Instant lastSeenAt,
      Instant createdAt,
      Instant revokedAt,
      String enrolmentToken) {
    static CreatedBuilder of(Builder b, String token) {
      return new CreatedBuilder(
          b.id,
          b.name,
          b.status.name(),
          b.slots,
          b.version,
          b.lastSeenAt,
          b.createdAt,
          b.revokedAt,
          token);
    }
  }

  /** A request to create a builder; the response carries its one-time enrolment token. */
  public record CreateBuilder(String name, Integer slots) {}

  /** Lists all builders. */
  @GET
  public List<BuilderView> list() {
    requireAdmin();
    return Builder.<Builder>list("order by name").stream().map(BuilderView::of).toList();
  }

  /** Creates a builder and its single-use enrolment token. */
  @POST
  @Transactional
  @Consumes(MediaType.APPLICATION_JSON)
  @Audited(
      action = AuditAction.BUILDER_CREATE,
      target = AuditTargetType.BUILDER,
      summary = "Create builder")
  public Response create(CreateBuilder input) {
    requireAdmin();
    if (input == null || input.name() == null || input.name().isBlank()) {
      throw new BadRequestException("A builder name is required");
    }
    String name = input.name().trim();
    if (name.length() > MAX_NAME) {
      throw new BadRequestException("The builder name is too long");
    }
    int slots = input.slots() == null ? 1 : input.slots();
    if (slots < 1 || slots > MAX_SLOTS) {
      throw new BadRequestException("Slots must be between 1 and " + MAX_SLOTS);
    }
    if (Builder.count("lower(name) = ?1", name.toLowerCase(java.util.Locale.ROOT)) > 0) {
      throw new WebApplicationException(
          Response.status(409)
              .type(MediaType.APPLICATION_JSON)
              .entity(Map.of("error", "A builder with this name already exists"))
              .build());
    }
    Builder builder = new Builder();
    builder.name = name;
    builder.slots = slots;
    builder.status = Builder.Status.PENDING;
    builder.createdAt = Instant.now();
    Runnable hook = beforeCreateHook;
    if (hook != null) {
      hook.run();
    }
    try {
      builder.persistAndFlush();
    } catch (jakarta.persistence.PersistenceException e) {
      // Two creates can pass the pre-check together. The unique index is the authority; turn the
      // loser into the same 409 instead of letting the database error become a 500.
      if (isUniqueNameViolation(e)) {
        throw conflict("A builder with this name already exists");
      }
      throw e;
    }

    BuilderEnrolmentService.Issued issued = service.issueToken(builder);
    audit.success(
        AuditAction.BUILDER_CREATE,
        AuditTargetType.BUILDER,
        builder.id,
        builder.name,
        (Long) null,
        (String) null,
        "Created builder " + builder.name,
        AuditDetails.of("slots", builder.slots));
    audit.success(
        AuditAction.BUILDER_ENROLMENT_CREATE,
        AuditTargetType.BUILDER,
        builder.id,
        builder.name,
        (Long) null,
        (String) null,
        "Issued an enrolment token for " + builder.name,
        Map.of());
    return Response.status(201).entity(CreatedBuilder.of(builder, issued.token())).build();
  }

  /** Stops new claims but lets running builds finish. */
  @POST
  @Path("/{id}/drain")
  @Transactional
  @Audited(
      action = AuditAction.BUILDER_DRAIN,
      target = AuditTargetType.BUILDER,
      summary = "Drain builder")
  public BuilderView drain(@PathParam("id") Long id) {
    requireAdmin();
    Builder builder = find(id);
    if (!service.drainInTransaction(id)) {
      throw conflict("The builder is already revoked");
    }
    audit.success(
        AuditAction.BUILDER_DRAIN,
        AuditTargetType.BUILDER,
        id,
        builder.name,
        (Long) null,
        (String) null,
        "Drained builder " + builder.name,
        Map.of());
    Build.getEntityManager().refresh(builder);
    return BuilderView.of(builder);
  }

  /** Revokes the credential and ends the builder's running builds. */
  @POST
  @Path("/{id}/revoke")
  @Transactional
  @Audited(
      action = AuditAction.BUILDER_REVOKE,
      target = AuditTargetType.BUILDER,
      summary = "Revoke builder")
  public BuilderView revoke(@PathParam("id") Long id) {
    requireAdmin();
    Builder builder = find(id);
    if (!service.revokeInTransaction(id).revoked()) {
      throw conflict("The builder is already revoked");
    }
    audit.success(
        AuditAction.BUILDER_REVOKE,
        AuditTargetType.BUILDER,
        id,
        builder.name,
        (Long) null,
        (String) null,
        "Revoked builder " + builder.name,
        Map.of());
    Build.getEntityManager().refresh(builder);
    return BuilderView.of(builder);
  }

  /** Deletes a builder that has no running builds. */
  @DELETE
  @Path("/{id}")
  @Transactional
  @Audited(
      action = AuditAction.BUILDER_DELETE,
      target = AuditTargetType.BUILDER,
      summary = "Delete builder")
  public Response delete(@PathParam("id") Long id) {
    requireAdmin();
    Builder builder = find(id);
    String name = builder.name;
    try {
      if (!service.deleteInTransaction(id)) {
        throw new NotFoundException();
      }
    } catch (IllegalStateException e) {
      throw conflict(e.getMessage());
    }
    audit.success(
        AuditAction.BUILDER_DELETE,
        AuditTargetType.BUILDER,
        id,
        name,
        (Long) null,
        (String) null,
        "Deleted builder " + name,
        Map.of());
    return Response.noContent().build();
  }

  private static boolean isUniqueNameViolation(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof org.hibernate.exception.ConstraintViolationException violation) {
        String state = violation.getSQLState();
        if ("23505".equals(state)) {
          return true;
        }
        String message = violation.getMessage();
        if (message != null && message.contains("builder_name")) {
          return true;
        }
      }
    }
    return false;
  }

  private Builder find(Long id) {
    Builder builder = id == null ? null : Builder.findById(id);
    if (builder == null) {
      throw new NotFoundException();
    }
    return builder;
  }

  private void requireAdmin() {
    if (!identity.hasRole("admin")) {
      throw new ForbiddenException();
    }
  }

  private static WebApplicationException conflict(String message) {
    return new WebApplicationException(
        Response.status(409)
            .type(MediaType.APPLICATION_JSON)
            .entity(Map.of("error", message))
            .build());
  }
}
