/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@QuarkusTest
class WorkflowValidationResourceTest {
  @Inject CredentialCipher cipher;
  @Inject WorkflowValidationResource resource;
  @TempDir Path repository;

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = @Claim(key = "sub", value = "workflow-lead"))
  void checksTheSelectedBranchAndReturnsItsCommit() throws Exception {
    try (Git git = init()) {
      commit(git, "main has no workflow");
      git.checkout().setCreateBranch(true).setName("feature/workflow").call();
      String revision = workflow(git, WorkflowTest.VALID);
      long id = project(false, false);

      validate(id, "feature/workflow")
          .statusCode(200)
          .body("revision", equalTo(revision))
          .body("valid", equalTo(true))
          .body("diagnostic", nullValue());
      assertNoBuilds(id);
    }
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = @Claim(key = "sub", value = "workflow-lead"))
  void reportsInvalidYamlAndTheParserLocation() throws Exception {
    try (Git git = init()) {
      String revision = workflow(git, "name: CI\njobs: [\n");
      long id = project(false, false);

      validate(id, "main")
          .statusCode(200)
          .body("revision", equalTo(revision))
          .body("valid", equalTo(false))
          .body("diagnostic", containsString("line"))
          .body("line", greaterThan(0))
          .body("column", greaterThan(0));
      assertNoBuilds(id);
    }
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = @Claim(key = "sub", value = "workflow-lead"))
  void reportsTheMissingWorkflowAtTheCheckedCommit() throws Exception {
    try (Git git = init()) {
      String revision = commit(git, "no workflow");
      long id = project(false, false);

      validate(id, "main")
          .statusCode(200)
          .body("revision", equalTo(revision))
          .body("valid", equalTo(false))
          .body("diagnostic", equalTo("The branch has no " + Workflow.PATH))
          .body("line", nullValue())
          .body("column", nullValue());
      assertNoBuilds(id);
    }
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = @Claim(key = "sub", value = "workflow-lead"))
  void checksAPrivateProjectUsingItsStoredCredential() throws Exception {
    try (Git git = init()) {
      String revision = workflow(git, WorkflowTest.VALID);
      long id = project(true, true);

      validate(id, "main")
          .statusCode(200)
          .body("revision", equalTo(revision))
          .body("valid", equalTo(true));
      QuarkusTransaction.requiringNew().run(() -> Project.<Project>findById(id).teamId = null);
      validate(id, "main")
          .statusCode(400)
          .body("error", containsString("Configure a Git credential"));
      assertNoBuilds(id);
    }
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "outside-project"))
  void deniesCallersWithoutBuildPermission() {
    long id = project(true, true);
    validate(id, "main").statusCode(404);
    QuarkusTransaction.requiringNew()
        .run(() -> Project.<Project>findById(id).privateRepository = false);
    validate(id, "main").statusCode(403);
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = @Claim(key = "sub", value = "workflow-lead"))
  void rejectsOverlappingValidationAndReleasesTheSlotAfterCheckoutFailure() throws Exception {
    try (Git git = init()) {
      String revision = workflow(git, WorkflowTest.VALID);
      long id = project(false, false);
      var slots = ClientProxy.unwrap(resource).validationSlots;
      assertTrue(slots.tryAcquire());
      try {
        validate(id, "main").statusCode(429);
      } finally {
        slots.release();
      }

      validate(id, "missing-branch").statusCode(502);
      validate(id, "main")
          .statusCode(200)
          .body("revision", equalTo(revision))
          .body("valid", equalTo(true));
      assertNoBuilds(id);
    }
  }

  private Git init() throws Exception {
    return Git.init().setDirectory(repository.toFile()).setInitialBranch("main").call();
  }

  private String workflow(Git git, String yaml) throws Exception {
    Path file = repository.resolve(Workflow.PATH);
    Files.createDirectories(file.getParent());
    Files.writeString(file, yaml);
    git.add().addFilepattern(Workflow.PATH).call();
    return commit(git, "add workflow");
  }

  private static String commit(Git git, String message) throws Exception {
    PersonIdent author = new PersonIdent("Cisys Test", "test@cisys.test");
    return git.commit()
        .setAuthor(author)
        .setCommitter(author)
        .setMessage(message)
        .setAllowEmpty(true)
        .call()
        .name();
  }

  private long project(boolean privateRepository, boolean withToken) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          String suffix = UUID.randomUUID().toString();
          Project project = new Project();
          project.name = "workflow-project-" + suffix;
          project.ownerSubject = "workflow-lead";
          project.repositoryUrl = repository.toUri().toString();
          project.privateRepository = privateRepository;
          if (withToken) {
            Team team = new Team();
            team.name = "workflow-team-" + suffix;
            team.ownerSubject = project.ownerSubject;
            team.createdAt = Instant.now();
            team.persistAndFlush();
            team.tokenSecret = cipher.encrypt("test-token", team.id);
            project.teamId = team.id;
          }
          project.persist();

          ProjectMember member = new ProjectMember();
          member.projectId = project.id;
          member.subject = project.ownerSubject;
          member.role = ProjectMember.TeamRole.LEAD;
          member.createdAt = Instant.now();
          member.persist();
          return project.id;
        });
  }

  private static ValidatableResponse validate(long id, String branch) {
    return given()
        .contentType("application/json")
        .body(Map.of("branch", branch))
        .post("/api/projects/" + id + "/workflows/validate")
        .then();
  }

  private static void assertNoBuilds(long id) {
    assertEquals(
        0L, QuarkusTransaction.requiringNew().call(() -> Build.count("projectId = ?1", id)));
  }
}
