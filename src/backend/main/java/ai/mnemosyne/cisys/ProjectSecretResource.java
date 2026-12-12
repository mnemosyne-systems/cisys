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
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A project's build secrets, for admins and the project's LEADs. Values are write-only: the API
 * lists names, never values.
 */
@Path("/api/projects/{id}/secrets")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Authenticated
public class ProjectSecretResource {
  static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,99}");

  /** Shorter values are refused: masking them would hide ordinary log text. */
  static final int MIN_VALUE = 4;

  static final int MAX_VALUE = 32_768;
  static final int MAX_SECRETS = 100;

  @Inject ProjectAccess access;
  @Inject CredentialCipher cipher;
  @Inject AuditService audit;

  /** A secret as the API lists it, without its value. */
  public record SecretView(String name, Instant updatedAt) {}

  /** A null {@code value} keeps the stored one. */
  public record SecretInput(String name, String value) {}

  /** The full list of a project's secrets. */
  public record SecretsInput(List<SecretInput> secrets) {}

  /** The project's secret names. */
  @GET
  @Transactional
  public List<SecretView> list(@PathParam("id") Long id) {
    access.editable(id);
    return views(id);
  }

  /** Replaces the project's secrets with {@code input}: names left out are deleted. */
  @PUT
  @Transactional
  @Audited(
      action = AuditAction.PROJECT_SECRETS_UPDATE,
      target = AuditTargetType.PROJECT,
      summary = "Change project secrets")
  public List<SecretView> replace(@PathParam("id") Long id, SecretsInput input) {
    Project p = access.editable(id);
    Panache.getEntityManager().refresh(p, LockModeType.PESSIMISTIC_WRITE);
    List<SecretInput> wanted =
        input == null || input.secrets() == null ? List.of() : input.secrets();
    if (wanted.size() > MAX_SECRETS) {
      throw badRequest("A project can have at most " + MAX_SECRETS + " secrets");
    }
    Map<String, ProjectSecret> existing = new HashMap<>();
    ProjectSecret.of(id).forEach(s -> existing.put(s.name, s));
    Set<String> seen = new HashSet<>();
    List<String> added = new ArrayList<>();
    List<String> changed = new ArrayList<>();
    for (SecretInput s : wanted) {
      if (s == null || s.name() == null || !NAME.matcher(s.name()).matches()) {
        throw badRequest(
            "Secret names use letters, digits and _, do not start with a digit, and are at most"
                + " 100 characters");
      }
      if (!seen.add(s.name())) {
        throw badRequest("Secret " + s.name() + " appears more than once");
      }
      ProjectSecret current = existing.get(s.name());
      if (s.value() == null) {
        if (current == null) {
          throw badRequest("Secret " + s.name() + " needs a value");
        }
        continue;
      }
      if (s.value().length() < MIN_VALUE || s.value().length() > MAX_VALUE) {
        throw badRequest(
            "Secret " + s.name() + " must be " + MIN_VALUE + " to " + MAX_VALUE + " characters");
      }
      byte[] encrypted;
      try {
        encrypted = cipher.encrypt(s.value(), ProjectSecret.context(id, s.name()));
      } catch (CredentialCipher.CredentialException e) {
        throw new WebApplicationException(
            Response.status(503)
                .type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", e.getMessage()))
                .build());
      }
      if (current == null) {
        current = new ProjectSecret();
        current.projectId = id;
        current.name = s.name();
        added.add(s.name());
      } else {
        changed.add(s.name());
      }
      current.value = encrypted;
      current.updatedAt = Instant.now();
      current.persist();
    }
    List<String> removed = new ArrayList<>();
    for (ProjectSecret s : existing.values()) {
      if (!seen.contains(s.name)) {
        removed.add(s.name);
        s.delete();
      }
    }
    if (!added.isEmpty() || !changed.isEmpty() || !removed.isEmpty()) {
      audit.success(
          AuditAction.PROJECT_SECRETS_UPDATE,
          AuditTargetType.PROJECT,
          p.id,
          p.name,
          p,
          "Changed the project secrets",
          AuditDetails.of("added", added, "changed", changed, "removed", removed));
    }
    return views(id);
  }

  private static List<SecretView> views(Long projectId) {
    List<SecretView> views = new ArrayList<>();
    for (ProjectSecret s : ProjectSecret.of(projectId)) {
      views.add(new SecretView(s.name, s.updatedAt));
    }
    return views;
  }

  private static WebApplicationException badRequest(String message) {
    return new WebApplicationException(
        Response.status(400)
            .type(MediaType.APPLICATION_JSON)
            .entity(Map.of("error", message))
            .build());
  }
}
