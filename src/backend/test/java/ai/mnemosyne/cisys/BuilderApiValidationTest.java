/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** HTTP-level validation of the builder control plane: bad input is a 4xx, never a 500. */
@QuarkusTest
class BuilderApiValidationTest {
  @Inject BuilderEnrolmentService service;

  @TestHTTPResource("/")
  URL baseUrl;

  Long builderId;
  String credential;
  Long projectId;

  @BeforeEach
  void setup() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
    String token =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Builder builder = new Builder();
              builder.name = "builder-" + UUID.randomUUID().toString().substring(0, 8);
              builder.slots = 2;
              builder.status = Builder.Status.PENDING;
              builder.createdAt = Instant.now();
              builder.persistAndFlush();
              builderId = builder.id;
              return service.issueToken(builder).token();
            });
    credential =
        given()
            .contentType("application/json")
            .body(Map.of("token", token))
            .post("/api/builder/enrol")
            .then()
            .statusCode(200)
            .body("credential", notNullValue())
            .extract()
            .path("credential");
    projectId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = "project-" + UUID.randomUUID();
              p.ownerSubject = "owner";
              p.repositoryUrl = "https://github.com/example/" + UUID.randomUUID() + ".git";
              p.privateRepository = false;
              p.persistAndFlush();
              return p.id;
            });
  }

  @AfterEach
  void cleanup() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
  }

  private Long queuedBuild() {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = projectId;
          b.number = System.nanoTime();
          b.status = Build.Status.QUEUED;
          b.location = Build.Location.REMOTE;
          b.trigger = Build.Trigger.MANUAL;
          b.requestedAt = Instant.now();
          b.repositoryUrl = "https://github.com/example/repo.git";
          b.branch = "main";
          b.revision = "abc" + System.nanoTime();
          b.persistAndFlush();
          return b.id;
        });
  }

  private io.restassured.response.Response claim(Object body) {
    return given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(body)
        .post("/api/builder/claim");
  }

  @Test
  void malformedJsonIsABadRequest() {
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body("{not json")
        .post("/api/builder/claim")
        .then()
        .statusCode(400);
  }

  @Test
  void missingSessionIsABadRequest() {
    claim(Map.of("slots", 1)).then().statusCode(400);
  }

  @Test
  void sessionLongerThanTheColumnIsRejectedBeforeTheDatabase() {
    claim(Map.of("sessionId", "x".repeat(65), "slots", 1)).then().statusCode(400);
  }

  @Test
  void slotBoundsAreValidated() {
    claim(Map.of("sessionId", "s", "slots", 0)).then().statusCode(400);
    claim(Map.of("sessionId", "s", "slots", 257)).then().statusCode(400);
  }

  @Test
  void oversizedRunningListIsRejected() {
    List<Long> running = LongStream.rangeClosed(1, 1001).boxed().toList();
    claim(Map.of("sessionId", "s", "slots", 1, "running", running)).then().statusCode(400);
  }

  @Test
  void oversizedBodyIsRejectedBeforeParsing() {
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body("{\"sessionId\":\"" + "x".repeat(3 * 1024 * 1024) + "\"}")
        .post("/api/builder/claim")
        .then()
        .statusCode(413);
  }

  @Test
  void pathVariantsCannotReachTheProbeWithoutTheBuilderFilter() throws Exception {
    List<String> variants =
        List.of(
            "/api/builder;x/filter-probe",
            "/api/builder/;/filter-probe",
            "//api/builder/filter-probe",
            "/api//builder/filter-probe",
            "/api/builder//filter-probe",
            "/api/builder/./filter-probe",
            "/api/builder/%2e/filter-probe",
            "/api/builder/%2E%2E/api/builder/filter-probe",
            "/api/builder%2Ffilter-probe",
            "/api/builder/filter-probe;x",
            "/api/builder/filter-probe%2F..",
            "/api;x/builder/filter-probe",
            "/api/builder/..;/builder/filter-probe",
            "/api/builder/%2e%2e/builder/filter-probe",
            "/api/%62uilder/filter-probe",
            "/api/bui%6Cder/filter-probe");
    for (String path : variants) {
      HttpResponse<String> response = rawGet(path);
      int status = response.statusCode();
      assertTrue(
          status == 401 || status == 404,
          "an unauthenticated request through "
              + path
              + " was not rejected by the builder filter: "
              + status
              + " "
              + response.body());
    }
  }

  private HttpResponse<String> rawGet(String path) throws Exception {
    URI uri = URI.create(baseUrl.toString().replaceAll("/$", "") + path);
    HttpRequest request = HttpRequest.newBuilder(uri).GET().build();
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void getRequestsDoNotNeedAContentLength() {
    given()
        .header("Authorization", "Bearer " + credential)
        .get("/api/builder/filter-probe")
        .then()
        .statusCode(200);
    given().get("/api/builder/filter-probe").then().statusCode(401);
  }

  @Test
  void chunkedBodyWithoutContentLengthIsRejected() throws Exception {
    byte[] body = "{\"sessionId\":\"s\"}".getBytes(StandardCharsets.UTF_8);
    HttpRequest request =
        HttpRequest.newBuilder(baseUrl.toURI().resolve("api/builder/claim"))
            .header("Authorization", "Bearer " + credential)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)))
            .build();
    HttpResponse<String> response =
        HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(411, response.statusCode());
  }

  @Test
  void completionStatusMustBeATerminalValue() {
    Long id = queuedBuild();
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "s", "status", "RUNNING"))
        .post("/api/builder/builds/" + id + "/complete")
        .then()
        .statusCode(400);
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "s", "status", "not-a-status"))
        .post("/api/builder/builds/" + id + "/complete")
        .then()
        .statusCode(400);
  }

  @Test
  void failureReasonOwnerSessionAndExitCodeBoundsAreValidated() {
    Long id = queuedBuild();
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "s", "status", "FAILED", "failureReason", "x".repeat(501)))
        .post("/api/builder/builds/" + id + "/complete")
        .then()
        .statusCode(400);
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "s", "status", "FAILED", "exitCode", 256))
        .post("/api/builder/builds/" + id + "/complete")
        .then()
        .statusCode(400);
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "s", "status", "FAILED", "exitCode", -1))
        .post("/api/builder/builds/" + id + "/complete")
        .then()
        .statusCode(400);
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "x".repeat(65), "status", "FAILED"))
        .post("/api/builder/builds/" + id + "/complete")
        .then()
        .statusCode(400);
  }

  @Test
  void completionMetadataLengthsAreValidated() {
    Long id = queuedBuild();
    String[] fields = {"revision", "workflow", "image", "dockerfile"};
    String[] oversized = {
      "r".repeat(BuilderResource.MAX_REVISION + 1),
      "w".repeat(Workflow.MAX_BYTES + 1),
      "i".repeat(BuilderResource.MAX_IMAGE + 1),
      "d".repeat(Build.MAX_DOCKERFILES + 1)
    };
    for (int i = 0; i < fields.length; i++) {
      given()
          .header("Authorization", "Bearer " + credential)
          .contentType("application/json")
          .body(Map.of("sessionId", "s", "status", "PASSED", fields[i], oversized[i]))
          .post("/api/builder/builds/" + id + "/complete")
          .then()
          .statusCode(400);
    }
  }

  @Test
  void terminalBuildsCannotBeCompletedTwice() {
    Long id = queuedBuild();
    claim(Map.of("sessionId", "session-a", "slots", 1)).then().statusCode(200);
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "session-a"))
        .post("/api/builder/builds/" + id + "/started")
        .then()
        .statusCode(200);
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "session-a", "status", "PASSED", "exitCode", 0))
        .post("/api/builder/builds/" + id + "/complete")
        .then()
        .statusCode(200);
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "session-a", "status", "PASSED", "exitCode", 0))
        .post("/api/builder/builds/" + id + "/complete")
        .then()
        .statusCode(404);
  }

  @Test
  void theSameBuilderWithTheWrongSessionGetsAConflict() {
    Long id = queuedBuild();
    claim(Map.of("sessionId", "session-a", "slots", 1)).then().statusCode(200);
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "session-b"))
        .post("/api/builder/builds/" + id + "/started")
        .then()
        .statusCode(409)
        .body("code", org.hamcrest.Matchers.is("SESSION_MISMATCH"));
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "session-b"))
        .post("/api/builder/builds/" + id + "/lease")
        .then()
        .statusCode(409);
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "session-b", "status", "PASSED", "exitCode", 0))
        .post("/api/builder/builds/" + id + "/complete")
        .then()
        .statusCode(409);
  }

  @Test
  void anotherBuildersBuildIsNotFound() {
    Long id = queuedBuild();
    claim(Map.of("sessionId", "session-a", "slots", 1)).then().statusCode(200);

    String otherCredential =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Builder other = new Builder();
              other.name = "other-" + UUID.randomUUID().toString().substring(0, 8);
              other.slots = 1;
              other.status = Builder.Status.ONLINE;
              other.createdAt = Instant.now();
              other.persistAndFlush();
              return service.issueToken(other).token();
            });
    String otherToken =
        given()
            .contentType("application/json")
            .body(Map.of("token", otherCredential))
            .post("/api/builder/enrol")
            .then()
            .statusCode(200)
            .extract()
            .path("credential");

    given()
        .header("Authorization", "Bearer " + otherToken)
        .contentType("application/json")
        .body(Map.of("sessionId", "session-a"))
        .post("/api/builder/builds/" + id + "/started")
        .then()
        .statusCode(404);
    given()
        .header("Authorization", "Bearer " + otherToken)
        .contentType("application/json")
        .body(Map.of("sessionId", "session-a", "status", "PASSED", "exitCode", 0))
        .post("/api/builder/builds/" + id + "/complete")
        .then()
        .statusCode(404);
  }
}
