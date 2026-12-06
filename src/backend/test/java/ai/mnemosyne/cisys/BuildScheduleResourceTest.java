/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class BuildScheduleResourceTest {
  Long projectId;

  @BeforeEach
  void setUp() {
    clean();
    ScheduledBuildsTest.schedulesEnabled(true);
    projectId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = "nightly";
              p.ownerSubject = "owner-id";
              p.repositoryUrl = "https://github.com/org/nightly";
              p.persist();
              member(p.id, "lead-id", ProjectMember.TeamRole.LEAD);
              member(p.id, "member-id", ProjectMember.TeamRole.MEMBER);
              return p.id;
            });
  }

  @AfterEach
  void clean() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          AuditEvent.deleteAll();
          BuildSchedule.deleteAll();
          ProjectMember.deleteAll();
          Project.deleteAll();
          Settings.deleteAll();
        });
  }

  private static void member(Long projectId, String subject, ProjectMember.TeamRole role) {
    ProjectMember m = new ProjectMember();
    m.projectId = projectId;
    m.subject = subject;
    m.role = role;
    m.createdAt = Instant.now();
    m.persist();
  }

  private String path() {
    return "/api/projects/" + projectId + "/schedules";
  }

  private Long create(String branch, String cron, String zone) {
    return given()
        .contentType("application/json")
        .body(Map.of("branch", branch, "cron", cron, "timeZone", zone))
        .post(path())
        .then()
        .statusCode(201)
        .extract()
        .jsonPath()
        .getLong("id");
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = {@Claim(key = "sub", value = "lead-id")})
  void leadCreatesUpdatesAndDeletes() {
    Long id = create(" main ", "0  2 * * *", "Europe/Berlin");

    given()
        .get(path())
        .then()
        .statusCode(200)
        .body("enabled", equalTo(true))
        .body("schedules", hasSize(1))
        .body("schedules[0].branch", equalTo("main"))
        .body("schedules[0].cron", equalTo("0 2 * * *"))
        .body("schedules[0].timeZone", equalTo("Europe/Berlin"))
        .body("schedules[0].nextRunAt", notNullValue());

    given()
        .contentType("application/json")
        .body(Map.of("branch", "release", "cron", "30 3 * * 1-5", "timeZone", ""))
        .put(path() + "/" + id)
        .then()
        .statusCode(200)
        .body("branch", equalTo("release"))
        .body("timeZone", equalTo("UTC"));

    given().delete(path() + "/" + id).then().statusCode(204);
    given().get(path()).then().statusCode(200).body("schedules", hasSize(0));

    for (String action :
        new String[] {
          "project.schedule.create", "project.schedule.update", "project.schedule.delete"
        }) {
      assertEquals(
          1L,
          (long)
              QuarkusTransaction.requiringNew()
                  .call(() ->
                      AuditEvent.count(
                          "action = ?1 and targetType = ?2 and projectId = ?3",
                          action,
                          AuditTargetType.BUILD_SCHEDULE,
                          projectId)),
          action);
    }
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = {@Claim(key = "sub", value = "lead-id")})
  void rejectsInvalidInput() {
    for (Map<String, String> body :
        List.of(
            Map.of("branch", "", "cron", "0 2 * * *"),
            Map.of("branch", "a b", "cron", "0 2 * * *"),
            Map.of("branch", "-x", "cron", "0 2 * * *"),
            Map.of("branch", "a..b", "cron", "0 2 * * *"),
            Map.of("branch", "x".repeat(151), "cron", "0 2 * * *"),
            Map.of("branch", "main", "cron", "61 * * * *"),
            Map.of("branch", "main", "cron", "0 2 * *"),
            Map.of("branch", "main", "cron", "0 2 * * *", "timeZone", "Mars/Olympus"))) {
      given().contentType("application/json").body(body).post(path()).then().statusCode(400);
    }
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = {@Claim(key = "sub", value = "lead-id")})
  void limitsSchedulesPerProject() {
    for (int i = 0; i < BuildScheduleResource.MAX_PER_PROJECT; i++) {
      create("b" + i, "0 2 * * *", "UTC");
    }
    given()
        .contentType("application/json")
        .body(Map.of("branch", "one-more", "cron", "0 2 * * *"))
        .post(path())
        .then()
        .statusCode(400);
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = {@Claim(key = "sub", value = "lead-id")})
  void aScheduleOfAnotherProjectIsNotFound() {
    Long other =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = "other";
              p.ownerSubject = "owner-id";
              p.repositoryUrl = "https://github.com/org/other";
              p.persist();
              BuildSchedule s = new BuildSchedule();
              s.projectId = p.id;
              s.branch = "main";
              s.cron = "0 2 * * *";
              s.timeZone = "UTC";
              s.nextRunAt = Instant.now();
              s.persist();
              return s.id;
            });
    given().delete(path() + "/" + other).then().statusCode(404);
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = {@Claim(key = "sub", value = "lead-id")})
  void whileOffSchedulesCanOnlyBeListedAndRemoved() {
    Long id = create("main", "0 2 * * *", "UTC");
    ScheduledBuildsTest.schedulesEnabled(false);

    given()
        .get(path())
        .then()
        .statusCode(200)
        .body("enabled", equalTo(false))
        .body("schedules", hasSize(1));
    given()
        .contentType("application/json")
        .body(Map.of("branch", "dev", "cron", "0 2 * * *"))
        .post(path())
        .then()
        .statusCode(409);
    given()
        .contentType("application/json")
        .body(Map.of("branch", "dev", "cron", "0 2 * * *"))
        .put(path() + "/" + id)
        .then()
        .statusCode(409);
    given().delete(path() + "/" + id).then().statusCode(204);
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = {@Claim(key = "sub", value = "member-id")})
  void membersCannotManageSchedules() {
    given().get(path()).then().statusCode(403);
    given()
        .contentType("application/json")
        .body(Map.of("branch", "main", "cron", "0 2 * * *"))
        .post(path())
        .then()
        .statusCode(403);
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = {@Claim(key = "sub", value = "admin-id")})
  void adminsCanManageAnyProject() {
    create("main", "0 0 * * *", "UTC");
  }
}
