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
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class BuildQueueResourceTest {
  final List<Long> projects = new ArrayList<>();

  @AfterEach
  void cleanup() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          for (Long id : projects) {
            Build.delete("projectId = ?1", id);
            Project.deleteById(id);
          }
        });
  }

  private Long project() {
    Long id =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              String n = UUID.randomUUID().toString();
              p.name = "queue-" + n;
              p.repositoryUrl = "https://github.com/example/queue-" + n + ".git";
              p.ownerSubject = "owner-id";
              p.persist();
              return p.id;
            });
    projects.add(id);
    return id;
  }

  /** {@code age} seconds ago: requested for a queued build, started for a running one. */
  private static Long build(Long project, Build.Status status, long age) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = project;
          b.number = Build.nextNumber(project);
          b.requestedBy = "owner-id";
          b.status = status;
          b.branch = "main";
          b.requestedAt = Instant.now().minusSeconds(age + 1000);
          if (status == Build.Status.RUNNING) {
            b.startedAt = Instant.now().minusSeconds(age);
          } else {
            b.requestedAt = Instant.now().minusSeconds(age);
          }
          b.persist();
          return b.id;
        });
  }

  private static Build stored(Long id) {
    return QuarkusTransaction.requiringNew().call(() -> Build.findById(id));
  }

  /** One row of {@code GET /api/queue}: id, projectId, status and position. */
  record Row(Long id, Long projectId, String status, Integer position) {}

  private static List<Row> queue() {
    List<java.util.Map<String, Object>> rows =
        given().get("/api/queue").then().statusCode(200).extract().jsonPath().getList("$");
    return rows.stream()
        .map(r ->
            new Row(
                ((Number) r.get("id")).longValue(),
                ((Number) r.get("projectId")).longValue(),
                (String) r.get("status"),
                r.get("position") == null ? null : ((Number) r.get("position")).intValue()))
        .toList();
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = @Claim(key = "sub", value = "lead-id"))
  void nonAdminIsForbidden() {
    Long p = project();
    Long queued = build(p, Build.Status.QUEUED, 10);
    given().get("/api/queue").then().statusCode(403);
    given().post("/api/queue/projects/" + p + "/cancel").then().statusCode(403);
    assertEquals(Build.Status.QUEUED, stored(queued).status);
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = @Claim(key = "sub", value = "admin-id"))
  void listsRunningFirstThenQueuedInClaimOrder() {
    Long p = project();
    Long newer = build(p, Build.Status.QUEUED, 10);
    Long running = build(p, Build.Status.RUNNING, 5);
    Long older = build(p, Build.Status.QUEUED, 60);
    build(p, Build.Status.PASSED, 0);

    List<Row> all = queue();
    List<Long> ids = all.stream().filter(r -> p.equals(r.projectId())).map(Row::id).toList();
    assertEquals(List.of(running, older, newer), ids);

    int firstQueued = all.size();
    for (int i = 0; i < all.size(); i++) {
      Row r = all.get(i);
      if ("QUEUED".equals(r.status())) {
        if (firstQueued == all.size()) {
          firstQueued = i;
        }
        assertEquals(i - firstQueued + 1, r.position());
      } else {
        assertEquals("RUNNING", r.status());
        assertEquals(all.size(), firstQueued, "a running build after a queued one");
        assertNull(r.position());
      }
    }
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = @Claim(key = "sub", value = "admin-id"))
  void bulkCancelOnlyTouchesTheProjectsQueuedBuilds() {
    Long p = project();
    Long other = project();
    Long running = build(p, Build.Status.RUNNING, 5);
    Long first = build(p, Build.Status.QUEUED, 30);
    Long second = build(p, Build.Status.QUEUED, 20);
    Long otherQueued = build(other, Build.Status.QUEUED, 10);

    given()
        .post("/api/queue/projects/" + p + "/cancel")
        .then()
        .statusCode(200)
        .body("cancelled", equalTo(2));

    assertEquals(Build.Status.RUNNING, stored(running).status);
    assertEquals(Build.Status.CANCELLED, stored(first).status);
    assertEquals(Build.Status.CANCELLED, stored(second).status);
    assertTrue(stored(first).cancelRequested);
    assertNotNull(stored(first).finishedAt);
    assertNotNull(stored(second).finishedAt);
    assertEquals(Build.Status.QUEUED, stored(otherQueued).status);

    for (Long id : List.of(first, second)) {
      long events =
          QuarkusTransaction.requiringNew()
              .call(() ->
                  AuditEvent.count(
                      "action = ?1 and targetId = ?2 and outcome = ?3",
                      "build.cancel",
                      String.valueOf(id),
                      AuditOutcome.SUCCESS));
      assertEquals(1, events);
    }
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = @Claim(key = "sub", value = "admin-id"))
  void exposesLocationAndAssignedBuilder() {
    Long p = project();
    Long running = build(p, Build.Status.RUNNING, 5);
    Long queued = build(p, Build.Status.QUEUED, 10);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build remoteRunning = Build.findById(running);
          remoteRunning.location = Build.Location.REMOTE;
          remoteRunning.builderDisplayName = "builder-a";
          Build remoteQueued = Build.findById(queued);
          remoteQueued.location = Build.Location.REMOTE;
        });

    given()
        .get("/api/queue")
        .then()
        .statusCode(200)
        .body(
            "find { it.id == " + running + " }.location",
            equalTo("REMOTE"),
            "find { it.id == " + running + " }.builderDisplayName",
            equalTo("builder-a"),
            "find { it.id == " + queued + " }.location",
            equalTo("REMOTE"),
            "find { it.id == " + queued + " }.builderDisplayName",
            nullValue());
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = @Claim(key = "sub", value = "admin-id"))
  void bulkCancelOfUnknownProjectIsNotFound() {
    given().post("/api/queue/projects/999999999/cancel").then().statusCode(404);
  }
}
