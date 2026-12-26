/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The source archive endpoint: ownership, tar safety, .git sanitisation and canary scanning. */
@QuarkusTest
class SourceArchiveServiceTest {
  @Inject SourceArchiveService archives;
  @Inject RepositoryMirror mirrors;
  @Inject CredentialCipher cipher;

  private static final String CREDENTIAL = "builder-test-credential";
  private static final String OTHER_CREDENTIAL = "other-test-credential";

  @TestHTTPResource("/")
  URL baseUrl;

  @TempDir Path temp;

  Long builder;
  Long project;
  Long build;
  Path repo;

  @BeforeEach
  void setup() throws Exception {
    archives = io.quarkus.arc.ClientProxy.unwrap(archives);
    mirrors = io.quarkus.arc.ClientProxy.unwrap(mirrors);
    archives.archiveStartedHook = null;
    archives.writeFailure = null;
    archives.deleteFailure = null;
    QuarkusTransaction.requiringNew()
        .run(() -> {
          WebhookDelivery.deleteAll();
          ProjectWebhook.deleteAll();
          Build.deleteAll();
          BuilderEnrolment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
    builder =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Builder b = new Builder();
              b.name = "builder-" + UUID.randomUUID().toString().substring(0, 8);
              b.slots = 1;
              b.status = Builder.Status.ONLINE;
              b.credentialHash = BuilderTokens.hash(CREDENTIAL);
              b.createdAt = Instant.now();
              b.persistAndFlush();
              return b.id;
            });
    repo = temp.resolve("repo");
    Files.createDirectories(repo.resolve(".cisys/workflows"));
  }

  @AfterEach
  void cleanup() {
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

  private void hook() {
    byte[] sealed = cipher.encrypt(WebhookService.newSecret(), project);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          ProjectWebhook h = new ProjectWebhook();
          h.projectId = project;
          h.url = "https://hooks.example.com/source-archive";
          h.encryptedSecret = sealed;
          h.onFinished = true;
          h.onFailed = true;
          h.onFixed = true;
          h.createdAt = Instant.now();
          h.persist();
        });
  }

  private static List<WebhookDelivery> deliveries(Long buildId) {
    return QuarkusTransaction.requiringNew()
        .call(() -> WebhookDelivery.<WebhookDelivery>list("buildId = ?1 order by id", buildId));
  }

  private Build read(Long id) {
    return QuarkusTransaction.requiringNew().call(() -> Build.findById(id));
  }

  private Path legacyDirectory(String prefix) throws IOException {
    return Files.createDirectories(archives.root().resolve(prefix + System.nanoTime()));
  }

  private String commitRepo(Map<String, String> files, Map<String, String> symlinks)
      throws Exception {
    try (Git git = Git.init().setDirectory(repo.toFile()).setInitialBranch("main").call()) {
      for (Map.Entry<String, String> e : files.entrySet()) {
        Path path = repo.resolve(e.getKey());
        Files.createDirectories(path.getParent());
        Files.writeString(path, e.getValue());
        if (e.getKey().endsWith(".sh")) {
          Files.setPosixFilePermissions(
              path,
              java.util.Set.of(
                  java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                  java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                  java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
                  java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                  java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE,
                  java.nio.file.attribute.PosixFilePermission.OTHERS_READ,
                  java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE));
        }
      }
      for (Map.Entry<String, String> e : symlinks.entrySet()) {
        Path link = repo.resolve(e.getKey());
        Files.createDirectories(link.getParent());
        Files.createSymbolicLink(link, Path.of(e.getValue()));
      }
      git.add().addFilepattern(".").call();
      git.commit()
          .setMessage("source")
          .setAuthor("Test", "test@example.com")
          .setCommitter("Test", "test@example.com")
          .call();
      return git.getRepository().resolve("HEAD").getName();
    }
  }

  private Long remoteBuild(String revision, boolean running) throws Exception {
    Path source = temp.resolve("source-" + UUID.randomUUID());
    try (Git ignored =
        Git.cloneRepository()
            .setURI(repo.toUri().toString())
            .setDirectory(source.toFile())
            .call()) {
      // A unique clone per build keeps the project repository URL unique.
    }
    project =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = "project-" + UUID.randomUUID();
              p.ownerSubject = "owner";
              p.repositoryUrl = source.toUri().toString();
              p.privateRepository = false;
              p.persistAndFlush();
              return p.id;
            });
    Path mirror = mirrors.path(project);
    if (Files.isDirectory(mirror)) {
      deleteTree(mirror);
    }
    Files.createDirectories(mirror.getParent());
    try (Git ignored =
        Git.cloneRepository()
            .setURI(source.toUri().toString())
            .setDirectory(mirror.toFile())
            .setBare(true)
            .call()) {
      // A remote build checks out from the project's mirror, not from the network.
    }
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = project;
          b.number = System.nanoTime();
          b.status = running ? Build.Status.RUNNING : Build.Status.PASSED;
          b.location = Build.Location.REMOTE;
          b.trigger = Build.Trigger.POLL;
          b.requestedAt = Instant.now();
          b.repositoryUrl = source.toUri().toString();
          b.branch = "main";
          b.revision = revision;
          b.ownerId = builder;
          b.ownerSession = "session-a";
          b.persistAndFlush();
          return b.id;
        });
  }

  private static void deleteTree(Path path) throws Exception {
    try (var stream = Files.walk(path)) {
      for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private Map<String, byte[]> readTar(Path tar) throws Exception {
    Map<String, byte[]> files = new HashMap<>();
    try (InputStream in = Files.newInputStream(tar)) {
      ArtifactArchive.read(
          in,
          64L * 1024 * 1024,
          10000,
          path -> true,
          (path, size, data) -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            data.transferTo(out);
            files.put(path, out.toByteArray());
          },
          message -> {});
    }
    return files;
  }

  @Test
  void archivesARunningOwnedRemoteBuildAndRemovesItOnDelete() throws Exception {
    String revision =
        commitRepo(
            Map.of(
                "README.md", "hello\n",
                ".git/config", "[remote \"origin\"]\n\textraheader = SECRET\n"),
            Map.of());
    Long id = remoteBuild(revision, true);

    SourceArchiveService.Archive archive = archives.getOrBuild(builder, id);
    assertEquals(Files.size(archive.path()), archive.size());
    assertFalse(archive.sha256().isBlank());
    assertTrue(archive.entries() >= 2);

    Map<String, byte[]> files = readTar(archive.path());
    assertTrue(files.containsKey("README.md"), files.keySet().toString());
    String config = new String(files.get(".git/config"), StandardCharsets.UTF_8);
    assertFalse(config.toLowerCase().contains("extraheader"), config);

    archives.delete(id);
    assertFalse(Files.exists(archive.path()));
  }

  @Test
  void aManualBuildWithoutRevisionCapturesAndAdvertisesTheCheckedOutRevision() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long id = remoteBuild(null, true);
    boolean previousMirror =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Settings settings = Settings.findById(1L);
              if (settings == null) {
                settings = new Settings();
                settings.persist();
              }
              boolean previous = settings.mirrorManualBuilds;
              settings.mirrorManualBuilds = true;
              return previous;
            });
    QuarkusTransaction.requiringNew()
        .run(() -> Build.update("trigger = ?1 where id = ?2", Build.Trigger.MANUAL, id));
    try {
      SourceArchiveService.Archive archive = archives.getOrBuild(builder, id);
      assertEquals(revision, archive.revision());
      assertEquals(revision, read(id).revision, "the captured revision is persisted for the build");

      HttpResponse<InputStream> response = httpGet(id, CREDENTIAL);
      assertEquals(200, response.statusCode());
      assertEquals(
          revision,
          response.headers().firstValue("X-Cisys-Revision").orElseThrow(),
          "the agent must receive the revision the server actually checked out");
      response.body().close();
    } finally {
      QuarkusTransaction.requiringNew()
          .run(() -> {
            Settings settings = Settings.findById(1L);
            if (settings != null) {
              settings.mirrorManualBuilds = previousMirror;
            }
          });
    }
  }

  @Test
  void archivesNeverFollowSymlinks() throws Exception {
    Path outside = temp.resolve("outside-secret.txt");
    Files.writeString(outside, "not-in-github");
    String revision =
        commitRepo(
            Map.of("README.md", "hello\n"), Map.of("escape", outside.toAbsolutePath().toString()));
    Long id = remoteBuild(revision, true);

    Map<String, byte[]> files = readTar(archives.getOrBuild(builder, id).path());
    assertFalse(files.containsKey("escape"), "a symlink must not be archived or followed");
    assertFalse(
        new String(files.get("README.md"), StandardCharsets.UTF_8).contains("not-in-github"));
  }

  @Test
  void archivesSafeNestedSymlinksAndOmitsEscapingLinks() throws Exception {
    String revision =
        commitRepo(
            Map.of("b/x", "target\n"),
            Map.of(
                "a/safe", "../b/x",
                "a/escape", "../../outside",
                "escape", "../outside"));
    Long id = remoteBuild(revision, true);

    SourceArchiveService.Archive archive = archives.getOrBuild(builder, id);
    Path extracted = temp.resolve("nested-extracted");
    SourceExtractor.extract(
        archive.path(),
        archive.size(),
        archive.sha256(),
        SourceExtractor.Limits.fromCheckout(64, 10000),
        extracted);

    assertTrue(Files.isSymbolicLink(extracted.resolve("a/safe")));
    assertEquals("../b/x", Files.readSymbolicLink(extracted.resolve("a/safe")).toString());
    assertEquals("target\n", Files.readString(extracted.resolve("a/safe")));
    assertFalse(
        Files.exists(extracted.resolve("a/escape"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
    assertFalse(Files.exists(extracted.resolve("escape"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
  }

  @Test
  void failsTheBuildWhenACanaryIsPresentInTheSource() throws Exception {
    String revision = commitRepo(Map.of("leak.txt", "unit-canary-secret\n"), Map.of());
    Long id = remoteBuild(revision, true);

    assertThrows(SourceArchiveService.Failed.class, () -> archives.getOrBuild(builder, id));
    Build stored = QuarkusTransaction.requiringNew().call(() -> Build.findById(id));
    assertEquals(Build.Status.FAILED, stored.status);
    assertTrue(stored.failureReason.contains("secret"), stored.failureReason);
  }

  @Test
  void terminalOrUnownedBuildsAreNotFound() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long terminal = remoteBuild(revision, false);
    assertThrows(SourceArchiveService.NotFound.class, () -> archives.getOrBuild(builder, terminal));
    assertThrows(
        SourceArchiveService.NotFound.class, () -> archives.getOrBuild(builder + 1, terminal));
    assertThrows(SourceArchiveService.NotFound.class, () -> archives.getOrBuild(builder, 999999L));
  }

  @Test
  void theArchiveRoundTripsThroughTheSafeExtractor() throws Exception {
    String revision =
        commitRepo(
            Map.of("README.md", "hello\n", "run.sh", "#!/bin/sh\necho ok\n"),
            Map.of("readme-link", "README.md", "long-link", "l".repeat(120)));
    Long id = remoteBuild(revision, true);

    SourceArchiveService.Archive archive = archives.getOrBuild(builder, id);
    Path extracted = temp.resolve("extracted");
    SourceExtractor.extract(
        archive.path(),
        archive.size(),
        archive.sha256(),
        SourceExtractor.Limits.fromCheckout(64, 10000),
        extracted);

    assertEquals("hello\n", Files.readString(extracted.resolve("README.md")));
    assertTrue(Files.isSymbolicLink(extracted.resolve("readme-link")));
    assertEquals("README.md", Files.readSymbolicLink(extracted.resolve("readme-link")).toString());
    assertEquals(
        "l".repeat(120),
        Files.readSymbolicLink(extracted.resolve("long-link")).toString(),
        "a link target longer than 100 bytes must survive");
    assertTrue(
        Files.getPosixFilePermissions(extracted.resolve("run.sh"))
            .contains(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE),
        "the executable bit must survive the archive round trip");
    assertTrue(Files.isDirectory(extracted.resolve(".git")), ".git must be included");
    try (Git git = Git.open(extracted.toFile())) {
      assertTrue(git.status().call().isClean(), "the extracted .git must describe a clean tree");
    }
  }

  @Test
  void anExpiredArchiveIsGoneAndFailsTheBuild() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long id = remoteBuild(revision, true);
    SourceArchiveService.Archive archive = archives.getOrBuild(builder, id);
    Thread.sleep(2100);
    assertThrows(SourceArchiveService.Expired.class, () -> archives.getOrBuild(builder, id));
    assertFalse(Files.exists(archive.path()), "the expired archive file must be removed");
    Build stored = QuarkusTransaction.requiringNew().call(() -> Build.findById(id));
    assertEquals(Build.Status.FAILED, stored.status);
    assertEquals("Source archive expired", stored.failureReason);
  }

  @Test
  void theConcurrencyCapReturnsBusyWithARetry() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long firstBuild = remoteBuild(revision, true);
    Long secondBuild = remoteBuild(revision, true);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    archives.archiveStartedHook =
        () -> {
          entered.countDown();
          try {
            release.await(15, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        };
    try (var pool = Executors.newSingleThreadExecutor()) {
      Future<SourceArchiveService.Archive> first =
          pool.submit(() -> archives.getOrBuild(builder, firstBuild));
      assertTrue(entered.await(10, TimeUnit.SECONDS));
      SourceArchiveService.Busy busy =
          assertThrows(
              SourceArchiveService.Busy.class, () -> archives.getOrBuild(builder, secondBuild));
      assertTrue(busy.retryAfterSeconds > 0);
      release.countDown();
      first.get(30, TimeUnit.SECONDS);
    } finally {
      archives.archiveStartedHook = null;
      release.countDown();
    }
    archives.getOrBuild(builder, secondBuild);
  }

  @Test
  void diskFullFailsTheBuildWithoutLeavingFilesAndTheServerRecovers() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long broken = remoteBuild(revision, true);
    long before = countRootEntries();
    archives.writeFailure =
        new java.nio.file.FileSystemException("write", "source.tar", "No space left on device");
    try {
      assertThrows(SourceArchiveService.Failed.class, () -> archives.getOrBuild(builder, broken));
    } finally {
      archives.writeFailure = null;
    }
    Build stored = QuarkusTransaction.requiringNew().call(() -> Build.findById(broken));
    assertEquals(Build.Status.FAILED, stored.status);
    assertTrue(
        stored.failureReason.toLowerCase(java.util.Locale.ROOT).contains("no space left"),
        stored.failureReason);
    assertEquals(before, countRootEntries(), "a failed write must leave no work or archive dir");

    Long healthy = remoteBuild(revision, true);
    SourceArchiveService.Archive archive = archives.getOrBuild(builder, healthy);
    assertTrue(Files.isRegularFile(archive.path()), "the server must keep serving other builds");
  }

  private long countRootEntries() throws Exception {
    try (var stream = Files.list(archives.root())) {
      return stream.count();
    }
  }

  private String commitLargeRepo(long size) throws Exception {
    Path blob = repo.resolve("blob.bin");
    try (SeekableByteChannel channel =
        Files.newByteChannel(blob, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
      channel.position(size - 1);
      channel.write(ByteBuffer.wrap(new byte[] {0}));
    }
    try (Git git = Git.init().setDirectory(repo.toFile()).setInitialBranch("main").call()) {
      git.add().addFilepattern(".").call();
      git.commit()
          .setMessage("large")
          .setAuthor("Test", "test@example.com")
          .setCommitter("Test", "test@example.com")
          .call();
      return git.getRepository().resolve("HEAD").getName();
    }
  }

  private HttpResponse<InputStream> httpGet(Long buildId, String credential, String... headers)
      throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(baseUrl.toURI().resolve("api/builder/builds/" + buildId + "/source"))
            .header("Authorization", "Bearer " + credential);
    for (int i = 0; i + 1 < headers.length; i += 2) {
      request.header(headers[i], headers[i + 1]);
    }
    return HttpClient.newHttpClient()
        .send(request.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
  }

  private void assertNoWorkDirectories() throws Exception {
    try (var stream = Files.list(archives.root())) {
      assertTrue(
          stream.noneMatch(p -> p.getFileName().toString().startsWith("work-")),
          "no temporary work directory may remain after the request ends");
    }
  }

  @Test
  void streamsALargeArchiveOverHttpWithItsManifest() throws Exception {
    String revision = commitLargeRepo(128L * 1024 * 1024);
    Long id = remoteBuild(revision, true);
    String credential = CREDENTIAL;

    HttpResponse<InputStream> response = httpGet(id, credential);
    assertEquals(200, response.statusCode());
    String sha = response.headers().firstValue("X-Cisys-Source-Sha256").orElseThrow();
    long size = Long.parseLong(response.headers().firstValue("X-Cisys-Source-Size").orElseThrow());
    int entries =
        Integer.parseInt(response.headers().firstValue("X-Cisys-Source-Entries").orElseThrow());
    Instant expiry =
        Instant.parse(response.headers().firstValue("X-Cisys-Source-Expires").orElseThrow());
    assertTrue(entries > 0);
    assertTrue(expiry.isAfter(Instant.now()));

    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    long total = 0;
    byte[] buffer = new byte[64 * 1024];
    try (InputStream in = response.body()) {
      int read;
      while ((read = in.read(buffer)) > 0) {
        digest.update(buffer, 0, read);
        total += read;
      }
    }
    assertEquals(size, total, "the announced size must equal the streamed bytes");
    assertEquals(sha, java.util.HexFormat.of().formatHex(digest.digest()));
  }

  @Test
  void anotherBuilderCannotDownloadTheSource() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long id = remoteBuild(revision, true);
    Long other =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Builder b = new Builder();
              b.name = "other-" + UUID.randomUUID().toString().substring(0, 8);
              b.slots = 1;
              b.status = Builder.Status.ONLINE;
              b.credentialHash = BuilderTokens.hash(OTHER_CREDENTIAL);
              b.createdAt = Instant.now();
              b.persistAndFlush();
              return b.id;
            });
    String credential = OTHER_CREDENTIAL;
    HttpResponse<InputStream> response = httpGet(id, credential);
    assertEquals(404, response.statusCode());
    response.body().close();
  }

  @Test
  void aClientDisconnectLeavesNoWorkDirectoryAndReleasesTheSlot() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long large = remoteBuild(revision, true);
    String credential = CREDENTIAL;

    HttpResponse<InputStream> response = httpGet(large, credential);
    assertEquals(200, response.statusCode());
    try (InputStream in = response.body()) {
      in.readNBytes(1);
    }
    assertNoWorkDirectories();

    String smallRevision = commitRepo(Map.of("README.md", "small\n"), Map.of());
    Long small = remoteBuild(smallRevision, true);
    HttpResponse<InputStream> second = httpGet(small, credential);
    assertEquals(200, second.statusCode(), "the concurrency slot must have been released");
    second.body().close();
  }

  @Test
  void theTrustedProxyHeadersAreAcceptedForALoopbackRequest() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long id = remoteBuild(revision, true);
    String credential = CREDENTIAL;
    HttpResponse<InputStream> response =
        httpGet(id, credential, "X-Forwarded-Proto", "https", "X-Forwarded-For", "203.0.113.9");
    assertEquals(200, response.statusCode());
    response.body().close();
  }

  @Test
  void aLaterRequestSweepsAnotherBuildsExpiredArchive() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long firstBuild = remoteBuild(revision, true);
    Long secondBuild = remoteBuild(revision, true);
    SourceArchiveService.Archive first = archives.getOrBuild(builder, firstBuild);
    Thread.sleep(2100);
    archives.getOrBuild(builder, secondBuild);
    assertFalse(Files.exists(first.path()), "an expired archive must be swept by a later request");
  }

  @Test
  void anExpiredArchiveReturns410OverHttpAndFailsTheBuild() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long id = remoteBuild(revision, true);
    HttpResponse<InputStream> first = httpGet(id, CREDENTIAL);
    assertEquals(200, first.statusCode());
    first.body().close();
    Thread.sleep(2100);

    HttpResponse<InputStream> expired = httpGet(id, CREDENTIAL);
    assertEquals(410, expired.statusCode());
    expired.body().close();
    Build stored = QuarkusTransaction.requiringNew().call(() -> Build.findById(id));
    assertEquals(Build.Status.FAILED, stored.status);
    assertEquals("Source archive expired", stored.failureReason);

    Long healthy = remoteBuild(commitRepo(Map.of("README.md", "again\n"), Map.of()), true);
    HttpResponse<InputStream> next = httpGet(healthy, CREDENTIAL);
    assertEquals(200, next.statusCode(), "the slot must be released after expiry");
    next.body().close();
  }

  @Test
  void deleteRemovesArchiveAndWorkDirsEvenWithoutAnInMemoryEntry() throws Exception {
    long id = 987654321L;
    Path archive = Files.createDirectories(archives.root().resolve("archive-" + id + "-old"));
    Path work = Files.createDirectories(archives.root().resolve("work-" + id + "-old"));
    Files.writeString(archive.resolve("source.tar"), "pending");
    Files.writeString(work.resolve("checkout"), "pending");

    archives.delete(id);

    assertFalse(Files.exists(archive), "a previous process's archive dir must be deleted");
    assertFalse(Files.exists(work), "a previous process's work dir must be deleted");
  }

  @Test
  void reconcileRemovesOrphansAndPreservesAnotherInstancesRunningBuild() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long running = remoteBuild(revision, true);
    Long terminal = remoteBuild(revision, false);
    Path runningArchive =
        Files.createDirectories(archives.root().resolve("archive-" + running + "-other"));
    Path runningWork =
        Files.createDirectories(archives.root().resolve("work-" + running + "-other"));
    Path terminalArchive =
        Files.createDirectories(archives.root().resolve("archive-" + terminal + "-old"));
    Path missingBuild = Files.createDirectories(archives.root().resolve("archive-999999999-old"));
    Path unknown = Files.createDirectories(archives.root().resolve("leftover-without-an-id"));

    archives.reconcile(null);

    assertTrue(
        Files.isDirectory(runningArchive),
        "a RUNNING REMOTE build may belong to another instance and must be preserved");
    assertTrue(Files.isDirectory(runningWork), "a running build's in-progress work is preserved");
    assertFalse(Files.exists(terminalArchive), "a finished build's archive is an orphan");
    assertFalse(Files.exists(missingBuild), "a missing build's archive is an orphan");
    assertTrue(
        Files.isDirectory(unknown),
        "a directory whose build id cannot be established must be preserved");

    // Remove what this test planted so later tests see a clean root.
    deleteTree(runningArchive);
    deleteTree(runningWork);
    deleteTree(unknown);
  }

  @Test
  void legacyWorkDirectorySurvivesStartupReconciliation() throws Exception {
    Path legacy = legacyDirectory("work-");
    Files.writeString(legacy.resolve("checkout"), "old");
    try {
      archives.reconcile(null);
      assertTrue(
          Files.isDirectory(legacy),
          "an old-version work directory may still be in use and must be preserved");
    } finally {
      deleteTree(legacy);
    }
  }

  @Test
  void legacyArchiveDirectorySurvivesStartupReconciliation() throws Exception {
    Path legacy = legacyDirectory("archive-");
    Files.writeString(legacy.resolve("source.tar"), "old");
    try {
      archives.reconcile(null);
      assertTrue(
          Files.isDirectory(legacy),
          "an old-version archive directory may still be in use and must be preserved");
    } finally {
      deleteTree(legacy);
    }
  }

  @Test
  void legacyDirectoriesSurvivePeriodicReconciliationWhileNewOrphansAreRemoved() throws Exception {
    Path legacyWork = legacyDirectory("work-");
    Path legacyArchive = legacyDirectory("archive-");
    Path newOrphan = Files.createDirectories(archives.root().resolve("archive-999999998-sweep"));
    try {
      archives.sweepOrphans();
      assertTrue(Files.isDirectory(legacyWork), "a legacy work directory must be preserved");
      assertTrue(Files.isDirectory(legacyArchive), "a legacy archive directory must be preserved");
      assertFalse(
          Files.exists(newOrphan), "a new-format directory with no matching build is an orphan");
    } finally {
      deleteTree(legacyWork);
      deleteTree(legacyArchive);
    }
  }

  @Test
  void explicitDeleteRemovesKnownBuildsButNotLegacyDirectories() throws Exception {
    long id = 987654323L;
    Path archive = Files.createDirectories(archives.root().resolve("archive-" + id + "-known"));
    Path legacy = legacyDirectory("archive-");
    try {
      archives.delete(id);
      assertFalse(Files.exists(archive), "a known build's archive must still be deleted");
      assertTrue(Files.isDirectory(legacy), "explicit cleanup must not touch a legacy directory");
    } finally {
      deleteTree(legacy);
    }
  }

  @Test
  void archiveFailureFailsTheBuildOnceAndCleansUpAfterCommit() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long id = remoteBuild(revision, true);
    hook();
    Path planted = Files.createDirectories(archives.root().resolve("archive-" + id + "-planted"));
    Files.writeString(planted.resolve("source.tar"), "pending");
    archives.writeFailure =
        new java.nio.file.FileSystemException("write", "source.tar", "No space left on device");
    try {
      assertThrows(SourceArchiveService.Failed.class, () -> archives.getOrBuild(builder, id));
    } finally {
      archives.writeFailure = null;
    }

    Build stored = read(id);
    assertEquals(Build.Status.FAILED, stored.status);
    assertTrue(
        stored.failureReason.toLowerCase(java.util.Locale.ROOT).contains("no space left"),
        stored.failureReason);
    List<WebhookDelivery> deliveries = deliveries(id);
    assertEquals(1, deliveries.size(), "the winning failure must queue exactly one webhook");
    assertEquals(WebhookDelivery.Event.FAILED, deliveries.get(0).event);
    assertFalse(
        Files.exists(planted), "the winning failure must schedule after-commit archive cleanup");
  }

  @Test
  void aCompletionThatWinsIsNotOverwrittenByAnArchiveFailure() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long id = remoteBuild(revision, true);
    hook();
    Path archive = Files.createDirectories(archives.root().resolve("archive-" + id + "-keep"));
    Files.writeString(archive.resolve("source.tar"), "kept");
    archives.archiveStartedHook =
        () ->
            QuarkusTransaction.requiringNew()
                .run(() ->
                    Build.update(
                        "status = ?1 where id = ?2 and status = ?3",
                        Build.Status.PASSED,
                        id,
                        Build.Status.RUNNING));
    archives.writeFailure =
        new java.nio.file.FileSystemException("write", "source.tar", "No space left on device");
    try {
      assertThrows(SourceArchiveService.Failed.class, () -> archives.getOrBuild(builder, id));
    } finally {
      archives.archiveStartedHook = null;
      archives.writeFailure = null;
    }

    try {
      assertEquals(
          Build.Status.PASSED, read(id).status, "the winning completion must not be overwritten");
      assertEquals(0, deliveries(id).size(), "the losing failure must not emit a webhook");
      assertTrue(
          Files.isDirectory(archive),
          "the losing failure must not delete an archive owned by the winning completion");
    } finally {
      deleteTree(archive);
    }
  }

  @Test
  void repeatedFailureAttemptsDoNotDuplicateNotifications() throws Exception {
    String revision = commitRepo(Map.of("README.md", "hello\n"), Map.of());
    Long id = remoteBuild(revision, true);
    hook();
    archives.writeFailure =
        new java.nio.file.FileSystemException("write", "source.tar", "No space left on device");
    try {
      assertThrows(SourceArchiveService.Failed.class, () -> archives.getOrBuild(builder, id));
    } finally {
      archives.writeFailure = null;
    }
    assertEquals(1, deliveries(id).size());
    assertEquals(Build.Status.FAILED, read(id).status);

    // The build is terminal now, so a second request cannot reach the failure transition again.
    assertThrows(SourceArchiveService.NotFound.class, () -> archives.getOrBuild(builder, id));
    assertEquals(1, deliveries(id).size(), "a repeated attempt must not queue another webhook");
  }

  @Test
  void aRolledBackFailureDoesNotDeleteTheArchive() throws Exception {
    long id = 987654324L;
    Path archive = Files.createDirectories(archives.root().resolve("archive-" + id + "-rollback"));
    Files.writeString(archive.resolve("source.tar"), "pending");
    try {
      assertThrows(
          RuntimeException.class,
          () ->
              QuarkusTransaction.requiringNew()
                  .run(() -> {
                    archives.deleteAfterCommit(id);
                    throw new IllegalStateException("rollback");
                  }));
      assertTrue(
          Files.isDirectory(archive),
          "a rolled-back failure transition must not delete the archive");
    } finally {
      deleteTree(archive);
    }
  }

  @Test
  void aFailedCleanupIsRetriedByStartupReconciliation() throws Exception {
    long id = 987654322L;
    Path archive = Files.createDirectories(archives.root().resolve("archive-" + id + "-old"));
    Files.writeString(archive.resolve("source.tar"), "pending");

    archives.deleteFailure = new IOException("the filesystem is busy");
    try {
      archives.delete(id);
    } finally {
      archives.deleteFailure = null;
    }
    assertTrue(Files.isDirectory(archive), "a failed delete leaves the directory for a retry");

    // With no running build of that id, the next startup reconciliation must remove it.
    archives.reconcile(null);
    assertFalse(Files.exists(archive), "reconciliation retries a previously failed cleanup");
  }

  @Test
  void theArchiveRootIsOutsideTheTemporaryDirectory() {
    Path root = archives.root();
    Path tmp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
    assertFalse(root.startsWith(tmp), root + " must not be inside " + tmp);
  }
}
