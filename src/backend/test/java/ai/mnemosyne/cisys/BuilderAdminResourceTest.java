/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class BuilderAdminResourceTest {
  @Inject BuilderAdminResource resource;
  @Inject SourceArchiveService archives;
  @Inject CredentialCipher cipher;

  @BeforeEach
  void clean() {
    resource = io.quarkus.arc.ClientProxy.unwrap(resource);
    resource.setBeforeCreateHook(null);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          WebhookDelivery.deleteAll();
          ProjectWebhook.deleteAll();
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
  }

  @AfterEach
  void cleanAfter() {
    resource.setBeforeCreateHook(null);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          WebhookDelivery.deleteAll();
          ProjectWebhook.deleteAll();
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
  }

  private static String unique() {
    return "builder-" + UUID.randomUUID().toString().substring(0, 8);
  }

  private static Long create(String name) {
    return given()
        .contentType("application/json")
        .body(Map.of("name", name, "slots", 2))
        .post("/api/builders")
        .then()
        .statusCode(201)
        .body("name", is(name))
        .body("status", is("PENDING"))
        .body("slots", is(2))
        .body("enrolmentToken", notNullValue())
        .extract()
        .jsonPath()
        .getLong("id");
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void adminCreatesBuilderAndTheTokenIsShownOnceAndHashed() {
    String name = unique();
    String token =
        given()
            .contentType("application/json")
            .body(Map.of("name", name, "slots", 3))
            .post("/api/builders")
            .then()
            .statusCode(201)
            .body("enrolmentToken", notNullValue())
            .extract()
            .path("enrolmentToken");

    Builder stored =
        QuarkusTransaction.requiringNew().call(() -> Builder.find("name = ?1", name).firstResult());
    assertNotNull(stored);
    assertEquals(3, stored.slots);
    assertEquals(Builder.Status.PENDING, stored.status);
    assertNull(stored.credentialHash);
    BuilderEnrolment enrolment =
        QuarkusTransaction.requiringNew()
            .call(() ->
                BuilderEnrolment.<BuilderEnrolment>find("builderId = ?1", stored.id).firstResult());
    assertNotNull(enrolment);
    assertEquals(sha256(token), enrolment.tokenHash, "the raw token must never be stored");

    given()
        .get("/api/builders")
        .then()
        .statusCode(200)
        .body(containsString(name))
        .body(org.hamcrest.Matchers.not(containsString(token)))
        .body("find { it.name == '" + name + "' }.runningBuilds", is(0));
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void duplicateNamesAreRejectedCaseInsensitively() {
    String name = unique();
    create(name);
    given()
        .contentType("application/json")
        .body(Map.of("name", name.toUpperCase(java.util.Locale.ROOT)))
        .post("/api/builders")
        .then()
        .statusCode(409);
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void concurrentCreatesWithTheSameNameGiveOne201AndOne409() throws Exception {
    String name = unique();
    CyclicBarrier bothCheckedTheName = new CyclicBarrier(2);
    resource.setBeforeCreateHook(() -> {
      try {
        bothCheckedTheName.await(10, TimeUnit.SECONDS);
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    });
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<Integer> first =
          pool.submit(() ->
              given()
                  .contentType("application/json")
                  .body(Map.of("name", name, "slots", 1))
                  .post("/api/builders")
                  .statusCode());
      Future<Integer> second =
          pool.submit(() ->
              given()
                  .contentType("application/json")
                  .body(Map.of("name", name, "slots", 1))
                  .post("/api/builders")
                  .statusCode());
      List<Integer> statuses =
          List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
      assertEquals(
          List.of(201, 409),
          statuses.stream().sorted().toList(),
          "the unique index must turn the creation race into a 409, never a 500");
    } finally {
      resource.setBeforeCreateHook(null);
    }
    assertEquals(
        1L,
        QuarkusTransaction.requiringNew()
            .call(
                () -> Builder.count("lower(name) = ?1", name.toLowerCase(java.util.Locale.ROOT))));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  void nonAdminCannotManageBuilders() {
    given()
        .contentType("application/json")
        .body(Map.of("name", unique()))
        .post("/api/builders")
        .then()
        .statusCode(403);
    given().get("/api/builders").then().statusCode(403);
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void drainRevokeDeleteAndAudit() {
    Long id = create(unique());

    given()
        .post("/api/builders/" + id + "/drain")
        .then()
        .statusCode(200)
        .body("status", is("DRAINING"));

    given()
        .post("/api/builders/" + id + "/revoke")
        .then()
        .statusCode(200)
        .body("status", is("REVOKED"));
    Builder revoked = QuarkusTransaction.requiringNew().call(() -> Builder.findById(id));
    assertNull(revoked.credentialHash);
    assertNotNull(revoked.revokedAt);

    given().delete("/api/builders/" + id).then().statusCode(204);
    assertNull(QuarkusTransaction.requiringNew().call(() -> Builder.findById(id)));

    for (String code :
        List.of("builder.create", "builder.drain", "builder.revoke", "builder.delete")) {
      assertTrue(
          ((Number)
                      Build.getEntityManager()
                          .createNativeQuery("select count(*) from auditevent where action = ?1")
                          .setParameter(1, code)
                          .getSingleResult())
                  .longValue()
              >= 1,
          "missing audit event " + code);
    }
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void deleteRefusesWhileABuildIsRunning() {
    Long id = create(unique());
    Long build =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Build b = new Build();
              b.number = 1L;
              b.status = Build.Status.RUNNING;
              b.location = Build.Location.REMOTE;
              b.ownerId = id;
              b.ownerSession = "session-a";
              b.requestedAt = Instant.now();
              b.persist();
              return b.id;
            });

    given().delete("/api/builders/" + id).then().statusCode(409);
    given()
        .get("/api/builders")
        .then()
        .statusCode(200)
        .body("find { it.id == " + id + " }.runningBuilds", is(1));
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build b = Build.findById(build);
          b.status = Build.Status.PASSED;
        });
    given().delete("/api/builders/" + id).then().statusCode(204);
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void invalidBuilderInputIsRejected() {
    given()
        .contentType("application/json")
        .body(Map.of("name", " "))
        .post("/api/builders")
        .then()
        .statusCode(400);
    given()
        .contentType("application/json")
        .body(Map.of("name", unique(), "slots", 0))
        .post("/api/builders")
        .then()
        .statusCode(400);
    given()
        .contentType("application/json")
        .body(Map.of("name", unique(), "slots", 257))
        .post("/api/builders")
        .then()
        .statusCode(400);
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  void revokingABuilderQueuesOneWebhookPerRunningBuildAndDeletesArchives() throws Exception {
    Long builderId = create(unique());
    Long p =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project project = new Project();
              project.name = "revoke-" + UUID.randomUUID();
              project.repositoryUrl = "https://example.com/revoke-" + UUID.randomUUID() + ".git";
              project.ownerSubject = "admin";
              project.persist();
              return project.id;
            });
    byte[] sealed = cipher.encrypt(WebhookService.newSecret(), p);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          ProjectWebhook hook = new ProjectWebhook();
          hook.projectId = p;
          hook.url = "https://hooks.example.com/revoke";
          hook.encryptedSecret = sealed;
          hook.onFinished = true;
          hook.onFailed = true;
          hook.onFixed = true;
          hook.createdAt = Instant.now();
          hook.persist();
        });
    Long failed = runningRemote(p, builderId, false);
    Long cancelled = runningRemote(p, builderId, true);

    Path failedArchive =
        Files.createDirectories(archives.root().resolve("archive-" + failed + "-x"));
    Path cancelledArchive =
        Files.createDirectories(archives.root().resolve("archive-" + cancelled + "-x"));
    Files.writeString(failedArchive.resolve("source.tar"), "pending");
    Files.writeString(cancelledArchive.resolve("source.tar"), "pending");

    given().post("/api/builders/" + builderId + "/revoke").then().statusCode(200);

    Build failedRow = read(failed);
    assertEquals(Build.Status.FAILED, failedRow.status);
    assertEquals("Builder revoked", failedRow.failureReason);
    assertEquals(Build.Status.CANCELLED, read(cancelled).status);

    List<WebhookDelivery> failedDeliveries = deliveries(failed);
    assertEquals(1, failedDeliveries.size());
    assertEquals(WebhookDelivery.Event.FAILED, failedDeliveries.get(0).event);
    assertTrue(deliveries(cancelled).isEmpty(), "CANCELLED builds send no webhook");

    assertTrue(Files.notExists(failedArchive), "the revoked build's archive must be deleted");
    assertTrue(Files.notExists(cancelledArchive), "the cancelled build's archive must be deleted");

    // A second revoke is a 409 and must not enqueue duplicate notifications.
    given().post("/api/builders/" + builderId + "/revoke").then().statusCode(409);
    assertEquals(1, deliveries(failed).size());
  }

  private static Long runningRemote(Long projectId, Long builderId, boolean cancelRequested) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = projectId;
          b.number = Build.nextNumber(projectId);
          b.status = Build.Status.RUNNING;
          b.location = Build.Location.REMOTE;
          b.ownerId = builderId;
          b.ownerSession = "session-a";
          b.requestedAt = Instant.now();
          b.startedAt = Instant.now();
          b.cancelRequested = cancelRequested;
          b.persist();
          return b.id;
        });
  }

  private static Build read(Long id) {
    return QuarkusTransaction.requiringNew().call(() -> Build.findById(id));
  }

  private static List<WebhookDelivery> deliveries(Long buildId) {
    return QuarkusTransaction.requiringNew()
        .call(() -> WebhookDelivery.<WebhookDelivery>list("buildId = ?1 order by id", buildId));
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
