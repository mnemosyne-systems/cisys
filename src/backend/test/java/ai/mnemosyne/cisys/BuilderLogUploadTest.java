/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Chunked build-log upload: ordering, checksums, rate limit and completion comparison. */
@QuarkusTest
class BuilderLogUploadTest {
  private static final String CREDENTIAL = "builder-log-credential";
  private static final String SESSION = "session-a";

  @Inject BuilderControlPlane control;
  @Inject BuilderLogUploads uploads;
  @Inject BuildLogs logs;
  @Inject DataSource dataSource;

  Long builder;
  Long project;
  Long build;

  @BeforeEach
  void setup() {
    control = io.quarkus.arc.ClientProxy.unwrap(control);
    uploads = io.quarkus.arc.ClientProxy.unwrap(uploads);
    logs = io.quarkus.arc.ClientProxy.unwrap(logs);
    uploads.minIntervalMillis = 0;
    uploads.reset();
    QuarkusTransaction.requiringNew()
        .run(() -> {
          AuditEvent.deleteAll();
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
    builder =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Builder b = new Builder();
              b.name = "builder-" + java.util.UUID.randomUUID().toString().substring(0, 8);
              b.slots = 1;
              b.status = Builder.Status.ONLINE;
              b.credentialHash = BuilderTokens.hash(CREDENTIAL);
              b.createdAt = Instant.now();
              b.persistAndFlush();
              return b.id;
            });
    project =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = "project-" + java.util.UUID.randomUUID();
              p.ownerSubject = "owner";
              p.repositoryUrl = "https://github.com/example/" + java.util.UUID.randomUUID();
              p.privateRepository = false;
              p.persistAndFlush();
              return p.id;
            });
    build =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Build b = new Build();
              b.projectId = project;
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
    QuarkusTransaction.requiringNew()
        .call(() -> control.claim(builder, SESSION, 1, List.of(), true));
  }

  @AfterEach
  void cleanup() {
    uploads.minIntervalMillis = 0;
    uploads.maxChunkBytes = 1_048_576;
    uploads.maxBytesPerSecond = 0;
    uploads.logMaxBytes = 1_073_741_824;
    uploads.reset();
    QuarkusTransaction.requiringNew()
        .run(() -> {
          AuditEvent.deleteAll();
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
  }

  private byte[] utf8(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private Response upload(long offset, String sha, byte[] body, String session) {
    return given()
        .header("Authorization", "Bearer " + CREDENTIAL)
        .header("X-Cisys-Session", session)
        .header("X-Cisys-Log-Offset", Long.toString(offset))
        .header("X-Cisys-Log-Sha256", sha)
        .contentType("application/octet-stream")
        .body(body)
        .post("/api/builder/builds/" + build + "/log");
  }

  @Test
  void appendsAnOrderedChunkAndAdvertisesTheInterval() {
    byte[] data = utf8("hello\n");
    Response response = upload(0, BuilderLogUploads.hex(data), data, SESSION);
    assertEquals(200, response.statusCode());
    assertEquals(6L, ((Number) response.path("offset")).longValue());
    assertTrue(response.header("X-Cisys-Log-Min-Interval-Ms") != null);
    assertEquals("hello\n", logs.readAll(build));

    byte[] more = utf8("world\n");
    Response second = upload(6, BuilderLogUploads.hex(more), more, SESSION);
    assertEquals(200, second.statusCode());
    assertEquals("hello\nworld\n", logs.readAll(build));
  }

  @Test
  void anOutOfOrderChunkReturnsTheExpectedOffset() {
    Response response = upload(5, BuilderLogUploads.hex(utf8("x")), utf8("x"), SESSION);
    assertEquals(409, response.statusCode());
    assertEquals(0L, ((Number) response.path("expectedOffset")).longValue());
    assertEquals("", logs.readAll(build));
  }

  @Test
  void aChecksumMismatchWritesNothing() {
    byte[] data = utf8("hello\n");
    Response response = upload(0, "0".repeat(64), data, SESSION);
    assertEquals(400, response.statusCode());
    assertEquals("", logs.readAll(build));
  }

  @Test
  void uploadingFasterThanTheIntervalIsRejected() {
    uploads.minIntervalMillis = 60_000;
    byte[] first = utf8("a");
    assertEquals(200, upload(0, BuilderLogUploads.hex(first), first, SESSION).statusCode());
    byte[] second = utf8("b");
    Response fast = upload(1, BuilderLogUploads.hex(second), second, SESSION);
    assertEquals(429, fast.statusCode());
    assertTrue(Long.parseLong(fast.header("Retry-After")) >= 1);
  }

  @Test
  void theWrongSessionOrAnotherBuildersBuildIsNotFound() {
    byte[] data = utf8("x");
    assertEquals(404, upload(0, BuilderLogUploads.hex(data), data, "other-session").statusCode());
  }

  @Test
  void completionFlagsAnIncompleteLogButKeepsTheResult() {
    byte[] data = utf8("hello\n");
    upload(0, BuilderLogUploads.hex(data), data, SESSION);
    given()
        .header("Authorization", "Bearer " + CREDENTIAL)
        .contentType("application/json")
        .body(
            java.util.Map.of(
                "sessionId", SESSION, "status", "PASSED", "exitCode", 0, "logBytes", 6))
        .post("/api/builder/builds/" + build + "/complete")
        .then()
        .statusCode(200);
    Build stored = QuarkusTransaction.requiringNew().call(() -> Build.findById(build));
    assertEquals(Build.Status.PASSED, stored.status);
    assertFalse(stored.logIncomplete);
    assertFalse(
        logs.readAll(build).contains("uploaded log is incomplete"),
        "a matching byte count must not warn");
    assertEquals(
        0L,
        ((Number)
                Build.getEntityManager()
                    .createNativeQuery(
                        "select count(*) from auditevent where action = 'builder.log.incomplete'")
                    .getSingleResult())
            .longValue(),
        "a matching byte count must not write an integrity audit event");
  }

  @Test
  void aByteCountMismatchKeepsTheStatusAndFlagsTheLog() {
    byte[] data = utf8("hello\n");
    upload(0, BuilderLogUploads.hex(data), data, SESSION);
    given()
        .header("Authorization", "Bearer " + CREDENTIAL)
        .contentType("application/json")
        .body(
            java.util.Map.of(
                "sessionId", SESSION, "status", "FAILED", "exitCode", 1, "logBytes", 99))
        .post("/api/builder/builds/" + build + "/complete")
        .then()
        .statusCode(200);
    Build stored = QuarkusTransaction.requiringNew().call(() -> Build.findById(build));
    assertEquals(Build.Status.FAILED, stored.status);
    assertTrue(stored.logIncomplete);
    assertTrue(logs.readAll(build).contains("uploaded log is incomplete"));
    assertEquals(
        1L,
        ((Number)
                Build.getEntityManager()
                    .createNativeQuery(
                        "select count(*) from auditevent where action = 'builder.log.incomplete'")
                    .getSingleResult())
            .longValue());
  }

  @Test
  void aLogOverTheConfiguredTotalIsRejectedWith413() {
    uploads.maxChunkBytes = 1_048_576;
    uploads.logMaxBytes = 4;
    byte[] data = utf8("hello\n");
    Response response = upload(0, BuilderLogUploads.hex(data), data, SESSION);
    assertEquals(413, response.statusCode());
    assertEquals("", logs.readAll(build));
  }

  @Test
  void aChunkLargerThanTheLimitIsRejectedWith413() {
    uploads.maxChunkBytes = 4;
    byte[] data = utf8("hello");
    Response response = upload(0, BuilderLogUploads.hex(data), data, SESSION);
    assertEquals(413, response.statusCode());
    assertEquals("", logs.readAll(build));
  }

  @Test
  void thePerSecondByteCapReturns429() {
    uploads.maxBytesPerSecond = 4;
    byte[] tooMuch = utf8("abcde");
    Response fast = upload(0, BuilderLogUploads.hex(tooMuch), tooMuch, SESSION);
    assertEquals(429, fast.statusCode());
    assertTrue(Long.parseLong(fast.header("Retry-After")) >= 1);
    assertEquals("", logs.readAll(build));
  }

  @Test
  void anotherReplicaSharesTheMinimumInterval() {
    uploads.minIntervalMillis = 60_000;
    BuilderLogUploads replica = replica();
    byte[] first = utf8("a");
    assertEquals(
        1L,
        uploads.upload(builder, build, SESSION, 0, BuilderLogUploads.hex(first), first).offset());
    byte[] second = utf8("b");
    assertThrows(
        BuilderLogUploads.TooFast.class,
        () -> replica.upload(builder, build, SESSION, 1, BuilderLogUploads.hex(second), second));
    assertEquals("a", logs.readAll(build));
  }

  @Test
  void anotherReplicaSharesThePerSecondByteWindow() {
    uploads.minIntervalMillis = 0;
    uploads.maxBytesPerSecond = 4;
    BuilderLogUploads replica = replica();
    byte[] four = utf8("abcd");
    assertEquals(
        4L, uploads.upload(builder, build, SESSION, 0, BuilderLogUploads.hex(four), four).offset());
    byte[] one = utf8("e");
    assertThrows(
        BuilderLogUploads.TooFast.class,
        () -> replica.upload(builder, build, SESSION, 4, BuilderLogUploads.hex(one), one));
    assertEquals("abcd", logs.readAll(build));
  }

  @Test
  void concurrentReplicasCannotBothAppendOneOffset() throws Exception {
    uploads.minIntervalMillis = 0;
    uploads.maxBytesPerSecond = 0;
    BuilderLogUploads first = replica();
    BuilderLogUploads second = replica();
    byte[] a = utf8("first\n");
    byte[] b = utf8("second\n");
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<BuilderLogUploads.Uploaded> one =
          pool.submit(() -> {
            start.await();
            return first.upload(builder, build, SESSION, 0, BuilderLogUploads.hex(a), a);
          });
      Future<BuilderLogUploads.Uploaded> two =
          pool.submit(() -> {
            start.await();
            return second.upload(builder, build, SESSION, 0, BuilderLogUploads.hex(b), b);
          });
      start.countDown();
      int appended = 0;
      int gaps = 0;
      for (Future<BuilderLogUploads.Uploaded> result : List.of(one, two)) {
        try {
          result.get();
          appended++;
        } catch (ExecutionException e) {
          if (e.getCause() instanceof BuilderLogUploads.Gap) {
            gaps++;
          } else {
            throw e;
          }
        }
      }
      assertEquals(1, appended, "only one replica may append a chunk for an offset");
      assertEquals(1, gaps, "the losing replica must be told the new offset");
      String log = logs.readAll(build);
      assertTrue(log.equals("first\n") || log.equals("second\n"), "log was corrupted: " + log);
    } finally {
      pool.shutdownNow();
    }
  }

  private BuilderLogUploads replica() {
    BuilderLogUploads other = new BuilderLogUploads();
    other.logs = logs;
    other.dataSource = dataSource;
    other.minIntervalMillis = uploads.minIntervalMillis;
    other.maxChunkBytes = uploads.maxChunkBytes;
    other.maxBytesPerSecond = uploads.maxBytesPerSecond;
    other.logMaxBytes = uploads.logMaxBytes;
    return other;
  }

  @Test
  void theIncompleteLogWarningNeverEchoesBuilderText() {
    byte[] data = utf8("hello\n");
    upload(0, BuilderLogUploads.hex(data), data, SESSION);
    String marker = "<script>builder-supplied</script>";
    given()
        .header("Authorization", "Bearer " + CREDENTIAL)
        .contentType("application/json")
        .body(
            java.util.Map.of(
                "sessionId",
                SESSION,
                "status",
                "FAILED",
                "exitCode",
                1,
                "logBytes",
                99,
                "failureReason",
                marker))
        .post("/api/builder/builds/" + build + "/complete")
        .then()
        .statusCode(200);
    assertTrue(logs.readAll(build).contains("uploaded log is incomplete"));
    assertFalse(logs.readAll(build).contains(marker), logs.readAll(build));
  }

  @Test
  void aReplayedClaimCarriesTheStoredLogOffset() {
    byte[] data = utf8("hello\n");
    upload(0, BuilderLogUploads.hex(data), data, SESSION);
    BuilderControlPlane.ClaimResult replay =
        QuarkusTransaction.requiringNew()
            .call(() -> control.claim(builder, SESSION, 1, List.of(), true));
    assertFalse(replay.jobs().isEmpty());
    assertEquals(6L, replay.jobs().get(0).logOffset());
  }
}
