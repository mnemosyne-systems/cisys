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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class BuilderAuthTest {
  @Inject BuilderEnrolmentService service;
  @Inject BuilderEnrolRateLimiter limiter;

  @BeforeEach
  void clean() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
        });
    limiter = io.quarkus.arc.ClientProxy.unwrap(limiter);
    limiter.reset();
  }

  @AfterEach
  void cleanAfter() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
        });
  }

  private record Setup(Long id, String token) {}

  private Setup newBuilder() {
    String name = "builder-" + UUID.randomUUID().toString().substring(0, 8);
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Builder builder = new Builder();
          builder.name = name;
          builder.slots = 1;
          builder.status = Builder.Status.PENDING;
          builder.createdAt = Instant.now();
          builder.persistAndFlush();
          return new Setup(builder.id, service.issueToken(builder).token());
        });
  }

  private static String enrol(String token) {
    return given()
        .contentType("application/json")
        .body(Map.of("token", token, "name", "agent", "version", "1.0", "slots", 2))
        .post("/api/builder/enrol")
        .then()
        .statusCode(200)
        .body("builderId", notNullValue())
        .body("credential", notNullValue())
        .extract()
        .path("credential");
  }

  @Test
  void enrolExchangesTheTokenOnceAndStoresOnlyHashes() {
    Setup setup = newBuilder();
    String credential = enrol(setup.token());
    assertTrue(credential.length() >= 32);

    Builder stored = QuarkusTransaction.requiringNew().call(() -> Builder.findById(setup.id()));
    assertEquals(Builder.Status.ONLINE, stored.status);
    assertEquals(sha256(credential), stored.credentialHash);
    assertEquals("1.0", stored.version);
    assertEquals(2, stored.slots);
    assertTrue(countAudit("builder.enrol") >= 1);

    given()
        .contentType("application/json")
        .body(Map.of("token", setup.token()))
        .post("/api/builder/enrol")
        .then()
        .statusCode(401);
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "test-session"))
        .post("/api/builder/heartbeat")
        .then()
        .statusCode(200)
        .body("serverTime", notNullValue());
  }

  @Test
  void expiredAndUnknownTokensAreRejected() {
    Setup setup = newBuilder();
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update builderenrolment set expiresat = now() - interval '1 hour'"
                        + " where builderid = ?1")
                .setParameter(1, setup.id())
                .executeUpdate());
    given()
        .contentType("application/json")
        .body(Map.of("token", setup.token()))
        .post("/api/builder/enrol")
        .then()
        .statusCode(401);
    given()
        .contentType("application/json")
        .body(Map.of("token", "not-a-real-token"))
        .post("/api/builder/enrol")
        .then()
        .statusCode(401);
    Builder stored = QuarkusTransaction.requiringNew().call(() -> Builder.findById(setup.id()));
    assertNull(stored.credentialHash);
  }

  @Test
  void revokedCredentialIsRejected() {
    Setup setup = newBuilder();
    String credential = enrol(setup.token());
    assertTrue(QuarkusTransaction.requiringNew().call(() -> service.revoke(setup.id())));
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "test-session"))
        .post("/api/builder/heartbeat")
        .then()
        .statusCode(401);
  }

  @Test
  void missingCredentialIsUnauthorized() {
    given()
        .contentType("application/json")
        .body(Map.of("sessionId", "test-session"))
        .post("/api/builder/heartbeat")
        .then()
        .statusCode(401);
    given()
        .header("Authorization", "Bearer nonsense")
        .contentType("application/json")
        .body(Map.of("sessionId", "test-session"))
        .post("/api/builder/heartbeat")
        .then()
        .statusCode(401);
    given()
        .header("Authorization", "Basic abc")
        .contentType("application/json")
        .body(Map.of("sessionId", "test-session"))
        .post("/api/builder/heartbeat")
        .then()
        .statusCode(401);
  }

  @Test
  void malformedAndInvalidBodiesAreBadRequests() {
    Setup setup = newBuilder();
    given()
        .contentType("application/json")
        .body("{not json")
        .post("/api/builder/enrol")
        .then()
        .statusCode(400);
    given()
        .contentType("application/json")
        .body(Map.of())
        .post("/api/builder/enrol")
        .then()
        .statusCode(400);
    given()
        .contentType("application/json")
        .body(Map.of("token", setup.token(), "slots", 0))
        .post("/api/builder/enrol")
        .then()
        .statusCode(400);
    given()
        .contentType("application/json")
        .body(Map.of("token", setup.token(), "slots", 257))
        .post("/api/builder/enrol")
        .then()
        .statusCode(400);
    given()
        .contentType("application/json")
        .body(Map.of("token", setup.token(), "version", "x".repeat(51)))
        .post("/api/builder/enrol")
        .then()
        .statusCode(400);
  }

  @Test
  void builderRequestsAreAuditedAsTheBuilder() {
    Setup setup = newBuilder();
    String credential = enrol(setup.token());
    Builder stored = QuarkusTransaction.requiringNew().call(() -> Builder.findById(setup.id()));
    given()
        .header("Authorization", "Bearer " + credential)
        .contentType("application/json")
        .body(Map.of("sessionId", "test-session", "slots", 1, "running", List.of()))
        .post("/api/builder/claim")
        .then()
        .statusCode(200);

    AuditEvent event =
        QuarkusTransaction.requiringNew()
            .call(() ->
                AuditEvent.<AuditEvent>find("action = ?1 order by id desc", "builder.claim")
                    .firstResult());
    assertNotNull(event, "the builder call must be audited");
    assertEquals("builder:" + setup.id(), event.actorSubject);
    assertEquals(stored.name, event.actorUsername);
    assertEquals("builder", event.actorRoles);
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void anAuthenticatedUserStillReachesProtectedEndpoints() {
    given().get("/api/builders").then().statusCode(200);
  }

  @Test
  void anonymousRequestsAreStillRejected() {
    given().get("/api/projects").then().statusCode(401);
  }

  @Test
  void aBuilderCredentialDoesNotAuthenticateTheUserApi() {
    Setup setup = newBuilder();
    String credential = enrol(setup.token());
    given()
        .header("Authorization", "Bearer " + credential)
        .get("/api/projects")
        .then()
        .statusCode(401);
  }

  @Test
  void oversizedBodyIsRejectedBeforeParsing() {
    given()
        .contentType("application/json")
        .body("{\"token\":\"" + "x".repeat(3 * 1024 * 1024) + "\"}")
        .post("/api/builder/enrol")
        .then()
        .statusCode(413);
  }

  @Test
  void enrolRateLimitReturnsRetryAfter() {
    int requests = limiter.requests;
    int windowSeconds = limiter.windowSeconds;
    int maxClients = limiter.maxClients;
    try {
      limiter.requests = 1;
      limiter.windowSeconds = 60;
      limiter.reset();
      Setup first = newBuilder();
      given()
          .contentType("application/json")
          .body(Map.of("token", first.token()))
          .post("/api/builder/enrol")
          .then()
          .statusCode(200);
      given()
          .contentType("application/json")
          .body(Map.of("token", "whatever"))
          .post("/api/builder/enrol")
          .then()
          .statusCode(429)
          .header("Retry-After", notNullValue());
    } finally {
      limiter.requests = requests;
      limiter.windowSeconds = windowSeconds;
      limiter.maxClients = maxClients;
      limiter.reset();
    }
  }

  private static long countAudit(String code) {
    return ((Number)
            Build.getEntityManager()
                .createNativeQuery("select count(*) from auditevent where action = ?1")
                .setParameter(1, code)
                .getSingleResult())
        .longValue();
  }

  private static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
