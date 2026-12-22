/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.logging.Log;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.quarkus.security.Authenticated;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Semaphore;

/** Checks the workflow at the current tip of a project's branch. */
@jakarta.ws.rs.Path("/api/projects/{projectId}/workflows/validate")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Authenticated
@ApplicationScoped
public class WorkflowValidationResource {
  @Inject ProjectAccess access;
  @Inject ProjectCredentials credentials;
  @Inject RepositoryMirror mirrors;
  @Inject BuildRunner runner;

  /** Limits concurrent validation checkouts across all projects on this server. */
  final Semaphore validationSlots = new Semaphore(1);

  /** The branch to check. */
  public record Request(String branch) {}

  /** The commit checked and, for an invalid workflow, its diagnostic and optional location. */
  @RegisterForReflection
  public record Result(
      boolean valid, String revision, String diagnostic, Integer line, Integer column) {}

  /**
   * Uses manual-build permissions and checkout limits. Returns 429 while a check is in progress.
   */
  @POST
  public Response validate(@PathParam("projectId") Long projectId, Request input) {
    Project project = access.buildable(projectId);
    if (input == null || !Checkout.validBranch(input.branch())) {
      return error(400, "Invalid branch");
    }
    if (!validationSlots.tryAcquire()) {
      return error(429, "Workflow validation is busy. Try again shortly.");
    }
    try {
      return validateBranch(project, input.branch());
    } finally {
      validationSlots.release();
    }
  }

  private Response validateBranch(Project project, String branch) {
    String token;
    try {
      token = credentials.token(project);
    } catch (IllegalStateException | CredentialCipher.CredentialException e) {
      return error(400, e.getMessage());
    }
    if (project.privateRepository && token == null) {
      return error(400, "Configure a Git credential to validate a private repository");
    }

    Path dir = null;
    try {
      dir = Files.createTempDirectory(runner.checkoutRoot(), "cisys-workflow-");
      Path workspace = dir.resolve(Workflow.WORKSPACE);
      // Local sources are enabled only in tests, as for the poller.
      Path source =
          mirrors.local(project.repositoryUrl) ? Path.of(URI.create(project.repositoryUrl)) : null;
      String revision =
          runner.prepareWorkspace(
              workspace,
              project.repositoryUrl,
              branch,
              token,
              null,
              source,
              runner.maxCheckoutMib(),
              runner.maxCheckoutFiles(),
              () -> false);
      return Response.ok(check(workspace, revision)).build();
    } catch (Exception e) {
      // Git and filesystem exceptions can contain credentials or server paths.
      return error(502, "Unable to read the workflow from the selected repository branch");
    } finally {
      if (dir != null) {
        try {
          BuildRunner.delete(dir);
        } catch (IOException e) {
          Log.warnf("Could not clean up workflow validation checkout for project %d", project.id);
        }
      }
    }
  }

  private Result check(Path workspace, String revision) throws IOException {
    try {
      Workflow workflow = Workflow.load(workspace);
      if (workflow == null) {
        return new Result(false, revision, "The branch has no " + Workflow.PATH, null, null);
      }
      runner.validateWorkflowSupport(workflow);
      return new Result(true, revision, null, null, null);
    } catch (Workflow.InvalidWorkflowException e) {
      return new Result(false, revision, e.getMessage(), e.line(), e.column());
    }
  }

  private static Response error(int status, String message) {
    return Response.status(status).entity(Map.of("error", message)).build();
  }
}
