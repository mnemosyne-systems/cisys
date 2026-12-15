/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.path.json.JsonPath;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class HomeResourceTest {
  private static final String PATH = "/api/home";
  private static final String MEMBER = "member-a";
  private static final String OTHER = "other-id";
  private static final Instant BASE = Instant.parse("2026-12-01T10:00:00Z");

  @BeforeEach
  @AfterEach
  void reset() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          ProjectMember.deleteAll();
          Project.deleteAll();
          TeamMember.deleteAll();
          Team.deleteAll();
        });
  }

  /** A project owned by somebody else, optionally with {@code member} on it. */
  private static Long project(String name, boolean privateRepository, String member) {
    return project(name, privateRepository, OTHER, member);
  }

  /** A project owned by {@code owner}, optionally with {@code member} on it. */
  private static Long project(String name, boolean privateRepository, String owner, String member) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Project p = new Project();
          p.name = name;
          p.repositoryUrl = "https://github.com/octocat/" + name + ".git";
          p.ownerSubject = owner;
          p.privateRepository = privateRepository;
          p.persist();
          if (member != null) {
            ProjectMember row = new ProjectMember();
            row.projectId = p.id;
            row.subject = member;
            row.role = ProjectMember.TeamRole.MEMBER;
            row.createdAt = BASE;
            row.persist();
          }
          return p.id;
        });
  }

  /** A private project owned by somebody else, assigned to a team {@code member} is on. */
  private static Long teamProject(String name, String member) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Team team = new Team();
          team.name = "team-" + name;
          team.ownerSubject = OTHER;
          team.persist();
          TeamMember row = new TeamMember();
          row.teamId = team.id;
          row.subject = member;
          row.role = ProjectMember.TeamRole.MEMBER;
          row.createdAt = BASE;
          row.persist();
          Project p = new Project();
          p.name = name;
          p.repositoryUrl = "https://github.com/octocat/" + name + ".git";
          p.ownerSubject = OTHER;
          p.privateRepository = true;
          p.teamId = team.id;
          p.persist();
          return p.id;
        });
  }

  /** A build of {@code projectId}, requested at {@code at} so the order is deterministic. */
  private static Long build(Long projectId, Build.Status status, Instant at) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = projectId;
          b.number = Build.nextNumber(projectId);
          b.requestedBy = MEMBER;
          b.status = status;
          b.trigger = Build.Trigger.MANUAL;
          b.branch = "main";
          b.revision = "0123456789abcdef";
          b.requestedAt = at;
          b.startedAt = at;
          if (status != Build.Status.RUNNING && status != Build.Status.QUEUED) {
            b.finishedAt = at.plusSeconds(30);
          }
          b.persist();
          return b.id;
        });
  }

  @Test
  void anonymousIs401() {
    given().get(PATH).then().statusCode(401);
  }

  @Test
  @TestSecurity(user = "outsider", roles = "other")
  @JwtSecurity(claims = @Claim(key = "sub", value = "outsider-id"))
  void userWithoutCisysRoleIs403() {
    given().get(PATH).then().statusCode(403);
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = MEMBER))
  void memberSeesOwnedAssignedAndTeamProjectsOnly() {
    project("home-public", false, null);
    project("home-private-other", true, null);
    project("home-private-mine", true, MEMBER);
    project("home-owned-public", false, MEMBER, null);
    teamProject("home-team", MEMBER);
    // Owned but no longer a member: the builds endpoint answers 404, so the page must not list it.
    Long left = project("home-owned-private", true, MEMBER, null);
    build(left, Build.Status.FAILED, BASE);

    JsonPath body = given().get(PATH).then().statusCode(200).extract().jsonPath();
    List<String> names = body.getList("projects.name");
    assertEquals(3, names.size());
    assertTrue(names.contains("home-private-mine"), names.toString());
    assertTrue(names.contains("home-owned-public"), names.toString());
    assertTrue(names.contains("home-team"), names.toString());
    assertFalse(names.contains("home-public"), names.toString());
    assertFalse(names.contains("home-private-other"), names.toString());
    assertFalse(names.contains("home-owned-private"), names.toString());
    assertEquals(3, body.getInt("counts.projects"));
    // The role comes from the project membership or, for the team project, from the team.
    int teamProject = names.indexOf("home-team");
    assertEquals("MEMBER", body.getString("projects[" + teamProject + "].effectiveRole"));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = MEMBER))
  void aPrivateProjectLeftBehindIsNotListedAndItsBuildsAreNotCounted() {
    Long left = project("home-left", true, MEMBER, null);
    build(left, Build.Status.FAILED, BASE);
    Long mine = project("home-still-mine", true, MEMBER);
    build(mine, Build.Status.PASSED, BASE.plusSeconds(60));

    JsonPath body = given().get(PATH).then().statusCode(200).extract().jsonPath();
    List<String> names = body.getList("projects.name");
    assertEquals(List.of("home-still-mine"), names);
    assertEquals(1, body.getInt("counts.projects"));
    assertEquals(0, body.getInt("counts.failing"));
    assertEquals(1, body.getList("builds").size());
    assertEquals("home-still-mine", body.getString("builds[0].projectName"));
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = @Claim(key = "sub", value = "admin-id"))
  void adminSeesEveryProject() {
    project("home-public", false, null);
    project("home-private-other", true, null);

    JsonPath body = given().get(PATH).then().statusCode(200).extract().jsonPath();
    assertEquals(2, body.getList("projects.name").size());
    assertEquals("ADMIN", body.getString("projects[0].effectiveRole"));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = MEMBER))
  void newestBuildAndActiveCounts() {
    Long id = project("home-counts", true, MEMBER);
    build(id, Build.Status.PASSED, BASE);
    build(id, Build.Status.RUNNING, BASE.plusSeconds(60));
    build(id, Build.Status.QUEUED, BASE.plusSeconds(120));
    build(id, Build.Status.FAILED, BASE.plusSeconds(180));

    JsonPath body = given().get(PATH).then().statusCode(200).extract().jsonPath();
    assertEquals(1, body.getInt("counts.projects"));
    assertEquals(1, body.getInt("counts.running"));
    assertEquals(1, body.getInt("counts.queued"));
    assertEquals(1, body.getInt("counts.failing"));

    assertEquals("home-counts", body.getString("projects[0].name"));
    assertEquals("FAILED", body.getString("projects[0].lastBuild.status"));
    assertEquals(4, body.getInt("projects[0].lastBuild.number"));
    assertEquals(1, body.getInt("projects[0].running"));
    assertEquals(1, body.getInt("projects[0].queued"));
    assertEquals("MEMBER", body.getString("projects[0].effectiveRole"));

    assertEquals(4, body.getList("builds").size());
    assertEquals("home-counts", body.getString("builds[0].projectName"));
    assertEquals("FAILED", body.getString("builds[0].status"));
    assertEquals(4, body.getInt("builds[0].number"));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = MEMBER))
  void projectWithoutBuildsHasNoLastBuild() {
    project("home-empty-project", false, MEMBER);

    JsonPath body = given().get(PATH).then().statusCode(200).extract().jsonPath();
    assertEquals(1, body.getInt("counts.projects"));
    assertNull(body.get("projects[0].lastBuild"));
    assertEquals(0, body.getList("builds").size());
    assertEquals(0, body.getInt("counts.failing"));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "nobody-id"))
  void userWithoutProjectsGetsEmptyHome() {
    project("home-private-other", true, MEMBER);

    JsonPath body = given().get(PATH).then().statusCode(200).extract().jsonPath();
    assertEquals(0, body.getInt("counts.projects"));
    assertEquals(0, body.getInt("counts.running"));
    assertEquals(0, body.getList("projects").size());
    assertEquals(0, body.getList("builds").size());
  }
}
