/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Builds and serves the source archive a remote builder downloads before it executes a build. The
 * archive is a tar of the checked-out revision, so it is produced with the same fetch, size and
 * symlink rules as a local build. Every file is scanned for the secrets the server holds, git
 * configuration that could carry a credential is stripped, and the tar is only streamed once it has
 * been written and hashed in full. Archives live outside {@code java.io.tmpdir}, expire, are
 * dropped on any terminal transition, and are reconciled from disk at startup and periodically so a
 * restart or a failed cleanup cannot leak them.
 */
@ApplicationScoped
class SourceArchiveService {
  private static final Logger LOG = Logger.getLogger(SourceArchiveService.class);
  private static final int BLOCK = 512;
  private static final int NAME = 100;
  private static final int PREFIX = 155;
  private static final String WORK_PREFIX = "work-";
  private static final String ARCHIVE_PREFIX = "archive-";

  @ConfigProperty(name = "cisys.builders.enabled", defaultValue = "false")
  boolean enabled;

  @ConfigProperty(name = "cisys.builders.source-archive-dir", defaultValue = "")
  String configuredDir;

  @ConfigProperty(name = "cisys.builders.source-archive-ttl-seconds", defaultValue = "3600")
  long ttlSeconds;

  @ConfigProperty(name = "cisys.builders.source-archive-max-concurrent", defaultValue = "2")
  int maxConcurrent;

  /** Extra strings, such as a canary, that must never appear in an archived source file. */
  @ConfigProperty(name = "cisys.builders.source-canaries")
  Optional<String> sourceCanaries;

  @Inject BuildRunner runner;
  @Inject NotificationService notifications;

  @Inject TransactionSynchronizationRegistry transactionSync;

  private Path root;
  private Semaphore slots;
  private final Map<Long, Archive> archives = new ConcurrentHashMap<>();

  /** Test seam: blocks after a creation slot is taken, to exercise the concurrency cap. */
  volatile Runnable archiveStartedHook;

  /** Test seam: when set, archive writing fails as if the filesystem were full. */
  volatile IOException writeFailure;

  /** Test seam: the next cleanup fails as if the filesystem refused the delete. */
  volatile IOException deleteFailure;

  /** A ready archive and the manifest the agent checks before extraction. */
  record Archive(
      Path path, long size, String sha256, String revision, int entries, Instant expiresAt) {
    boolean expired(Instant now) {
      return !now.isBefore(expiresAt);
    }
  }

  /** The build is not this builder's running remote build. */
  static final class NotFound extends RuntimeException {}

  /** The stored archive has expired; the agent must ask again. */
  static final class Expired extends RuntimeException {}

  /** Too many archives are being prepared at once. */
  static final class Busy extends RuntimeException {
    final long retryAfterSeconds;

    Busy(long retryAfterSeconds) {
      this.retryAfterSeconds = retryAfterSeconds;
    }
  }

  /** The archive could not be produced; the build has been failed. */
  static final class Failed extends RuntimeException {
    Failed(String message) {
      super(message);
    }
  }

  private record Plan(
      String token,
      Path mirror,
      int maxMib,
      int maxFiles,
      String branch,
      String revision,
      String url) {}

  @PostConstruct
  void init() {
    if (!enabled) {
      return;
    }
    if (configuredDir == null || configuredDir.isBlank()) {
      throw new IllegalStateException(
          "cisys.builders.source-archive-dir is required when remote builders are enabled");
    }
    Path tmp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
    Path candidate = Path.of(configuredDir).toAbsolutePath().normalize();
    if (candidate.startsWith(tmp)) {
      throw new IllegalStateException(
          "cisys.builders.source-archive-dir must be outside " + tmp + ", got " + candidate);
    }
    if (maxConcurrent < 1) {
      throw new IllegalStateException(
          "cisys.builders.source-archive-max-concurrent must be positive");
    }
    root = candidate;
    try {
      Files.createDirectories(root);
    } catch (IOException e) {
      throw new IllegalStateException("Could not create the source archive directory " + root, e);
    }
    slots = new Semaphore(maxConcurrent);
  }

  Path root() {
    return root;
  }

  /**
   * Returns the archive for the builder's running build, creating it when needed. Throws {@link
   * NotFound} for a build the builder does not own, {@link Busy} when the creation cap is reached,
   * and {@link Failed} (after failing the build) when the archive cannot be produced.
   */
  Archive getOrBuild(Long builderId, Long buildId) {
    Plan plan =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Build build = buildId == null ? null : Build.findById(buildId);
              if (build == null
                  || !Objects.equals(build.ownerId, builderId)
                  || build.status != Build.Status.RUNNING
                  || build.location != Build.Location.REMOTE) {
                return null;
              }
              Project project = Project.findById(build.projectId);
              if (project == null) {
                return null;
              }
              String token = null;
              try {
                token = runner.tokenFor(build, project);
              } catch (RuntimeException e) {
                token = null;
              }
              return new Plan(
                  token,
                  runner.mirrorFor(build),
                  runner.maxCheckoutMib(),
                  runner.maxCheckoutFiles(),
                  build.branch,
                  build.revision,
                  build.repositoryUrl);
            });
    if (plan == null) {
      throw new NotFound();
    }
    Archive cached = archives.get(buildId);
    Instant now = Instant.now();
    if (cached != null && !cached.expired(now)) {
      return cached;
    }
    if (cached != null) {
      // The agent waited too long. Drop the file, fail the build and tell it the archive is gone.
      delete(buildId);
      failBuild(buildId, "Source archive expired");
      throw new Expired();
    }
    if (!slots.tryAcquire()) {
      throw new Busy(2);
    }
    Path work = null;
    try {
      work = Files.createTempDirectory(root, WORK_PREFIX + buildId + "-");
      Runnable started = archiveStartedHook;
      if (started != null) {
        started.run();
      }
      Archive archive = buildArchive(plan, work, buildId);
      persistRevision(buildId, archive.revision());
      Archive previous = archives.put(buildId, archive);
      if (previous != null) {
        deleteTree(previous.path().getParent());
      }
      sweepExpired(buildId);
      return archive;
    } catch (DiskFullException e) {
      failBuild(buildId, "Could not prepare the source archive: no space left on device");
      throw new Failed(e.getMessage());
    } catch (LimitException e) {
      failBuild(buildId, "Could not prepare the source archive: " + e.getMessage());
      throw new Failed(e.getMessage());
    } catch (Exception e) {
      if (isDiskFull(e)) {
        failBuild(buildId, "Could not prepare the source archive: no space left on device");
      } else {
        failBuild(buildId, "Could not prepare the source archive");
      }
      throw new Failed(e.getMessage());
    } finally {
      slots.release();
      if (work != null) {
        deleteTree(work);
      }
    }
  }

  /**
   * Drops the archive when the build reaches a terminal state. The directory name encodes the build
   * id, so this also removes dirs left behind by an earlier process or another instance, even when
   * this process never built the archive itself.
   */
  void delete(Long buildId) {
    if (buildId == null) {
      return;
    }
    archives.remove(buildId);
    deleteDirsFor(buildId);
  }

  /**
   * Schedules {@link #delete} to run after the surrounding transaction commits. Filesystem work
   * must not run inside a database transaction: a slow disk would hold row locks, and a rolled-back
   * transition must not destroy an archive of a build that is still running.
   */
  void deleteAfterCommit(Long buildId) {
    if (buildId == null) {
      return;
    }
    if (!inTransaction()) {
      delete(buildId);
      return;
    }
    transactionSync.registerInterposedSynchronization(
        new Synchronization() {
          @Override
          public void beforeCompletion() {}

          @Override
          public void afterCompletion(int status) {
            if (status == Status.STATUS_COMMITTED) {
              delete(buildId);
            }
          }
        });
  }

  private boolean inTransaction() {
    try {
      int status = transactionSync.getTransactionStatus();
      return status != Status.STATUS_NO_TRANSACTION
          && status != Status.STATUS_COMMITTED
          && status != Status.STATUS_ROLLEDBACK
          && status != Status.STATUS_UNKNOWN;
    } catch (IllegalStateException noTransaction) {
      return false;
    }
  }

  private void deleteDirsFor(long buildId) {
    if (root == null) {
      return;
    }
    try (var entries = Files.list(root)) {
      for (Path entry : entries.toList()) {
        if (Long.valueOf(buildId).equals(buildIdOf(entry.getFileName().toString()))) {
          deleteTree(entry);
        }
      }
    } catch (IOException e) {
      LOG.warnf(e, "Could not remove source archive directories for build %s", buildId);
    }
  }

  /** The build id encoded in a {@code work-<id>-…} or {@code archive-<id>-…} directory name. */
  private static Long buildIdOf(String name) {
    String prefix;
    if (name.startsWith(WORK_PREFIX)) {
      prefix = WORK_PREFIX;
    } else if (name.startsWith(ARCHIVE_PREFIX)) {
      prefix = ARCHIVE_PREFIX;
    } else {
      return null;
    }
    int dash = name.indexOf('-', prefix.length());
    if (dash <= prefix.length()) {
      return null;
    }
    try {
      return Long.parseLong(name.substring(prefix.length(), dash));
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /**
   * Removes source archives left by a previous process at startup. A directory is kept only when
   * its build is still RUNNING as a REMOTE build in the shared database, because another instance
   * may be serving that build. Every other directory whose build id can be established is
   * unreachable by any live request and is deleted. A directory whose build id cannot be
   * established (a legacy name from before ids were encoded, or anything else) is preserved: during
   * a rolling upgrade an older instance may still be using it, and ownership cannot be proven.
   */
  void reconcile(@Observes StartupEvent event) {
    sweepLeftovers("startup");
  }

  /**
   * Repeats the same reconciliation periodically. It is the retry path for a cleanup that failed or
   * for a terminal transition handled by another instance, and it must never remove the archive of
   * a build that is still RUNNING.
   */
  @Scheduled(
      every = "{cisys.builders.source-archive-sweep.every:5m}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void sweepOrphans() {
    try {
      sweepLeftovers("periodic");
    } catch (RuntimeException e) {
      LOG.warn("Could not sweep orphaned source archives; will retry", e);
    }
  }

  private void sweepLeftovers(String when) {
    if (root == null || !Files.isDirectory(root)) {
      return;
    }
    List<Path> entries;
    try (var stream = Files.list(root)) {
      entries = stream.toList();
    } catch (IOException e) {
      LOG.warnf(e, "Could not list source archive directory %s for %s reconciliation", root, when);
      return;
    }
    List<Long> ids = new ArrayList<>();
    for (Path entry : entries) {
      Long id = buildIdOf(entry.getFileName().toString());
      if (id != null) {
        ids.add(id);
      }
    }
    Set<Long> active;
    try {
      active = runningRemoteBuilds(ids);
    } catch (RuntimeException e) {
      // Without the database we cannot tell an orphan from another instance's live archive; leave
      // everything for the next attempt rather than risk breaking a running build.
      LOG.warn("Could not reconcile source archives; leaving them for the next attempt", e);
      return;
    }
    int removed = 0;
    int preserved = 0;
    for (Path entry : entries) {
      Long id = buildIdOf(entry.getFileName().toString());
      if (id == null) {
        // A legacy directory (from before ids were encoded) or any other name whose owner cannot
        // be established. Never delete it merely because it is unrecognised: during a rolling
        // upgrade an older instance may still be serving it.
        preserved++;
        continue;
      }
      if (active.contains(id)) {
        continue;
      }
      deleteTree(entry);
      removed++;
    }
    if (removed > 0) {
      LOG.infof(
          "Removed %d leftover source archive directories during %s reconciliation", removed, when);
    }
    if (preserved > 0) {
      LOG.debugf(
          "Preserved %d unrecognised source archive directories during %s reconciliation",
          preserved, when);
    }
  }

  @SuppressWarnings("unchecked")
  private static Set<Long> runningRemoteBuilds(List<Long> ids) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    // Select all running remote builds rather than an IN list: the set is tiny (bounded by builder
    // slots) and this avoids expanding a collection parameter in native SQL.
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          List<Number> rows =
              Build.getEntityManager()
                  .createNativeQuery(
                      "select id from build where location = 'REMOTE' and status = 'RUNNING'")
                  .getResultList();
          Set<Long> running = new HashSet<>();
          for (Number row : rows) {
            running.add(row.longValue());
          }
          return running;
        });
  }

  /** Removes archives whose TTL passed, except the build the current request is about. */
  private void sweepExpired(Long keep) {
    Instant now = Instant.now();
    for (Map.Entry<Long, Archive> entry : archives.entrySet()) {
      if (!entry.getKey().equals(keep) && entry.getValue().expired(now)) {
        if (archives.remove(entry.getKey(), entry.getValue())) {
          deleteTree(entry.getValue().path().getParent());
        }
      }
    }
  }

  private Archive buildArchive(Plan plan, Path work, long buildId) throws Exception {
    Path checkout = work.resolve("checkout");
    String revision =
        runner.prepareWorkspace(
            checkout,
            plan.url(),
            plan.branch(),
            plan.token(),
            plan.revision(),
            plan.mirror(),
            plan.maxMib(),
            plan.maxFiles(),
            () -> false);
    sanitizeGitConfig(checkout);
    List<String> secrets = new ArrayList<>();
    if (plan.token() != null && !plan.token().isBlank()) {
      secrets.add(plan.token());
    }
    sourceCanaries
        .map(value -> value.split(","))
        .ifPresent(values -> {
          for (String canary : values) {
            if (!canary.isBlank()) {
              secrets.add(canary.trim());
            }
          }
        });
    long maxBytes = (long) plan.maxMib() * 1024 * 1024;
    Path archiveDir = Files.createTempDirectory(root, ARCHIVE_PREFIX + buildId + "-");
    try {
      Path tar = archiveDir.resolve("source.tar");
      int entries = writeTar(checkout, tar, maxBytes, plan.maxFiles(), secrets, buildId);
      return new Archive(
          tar,
          Files.size(tar),
          sha256(tar),
          revision,
          entries,
          Instant.now().plusSeconds(ttlSeconds));
    } catch (IOException | RuntimeException e) {
      deleteTree(archiveDir);
      if (isDiskFull(e)) {
        throw new DiskFullException(e.getMessage());
      }
      throw e;
    }
  }

  /** Persists the revision the checkout actually resolved to, including for a manual build. */
  private void persistRevision(long buildId, String revision) {
    if (revision == null || revision.isBlank()) {
      return;
    }
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build build = Build.findById(buildId);
          if (build != null
              && build.status == Build.Status.RUNNING
              && !revision.equals(build.revision)) {
            build.revision = revision;
          }
        });
  }

  /** Removes anything from {@code .git/config} that could carry a credential off the host. */
  private void sanitizeGitConfig(Path checkout) throws IOException {
    Path config = checkout.resolve(".git/config");
    if (!Files.isRegularFile(config)) {
      return;
    }
    List<String> kept = new ArrayList<>();
    boolean inCredential = false;
    for (String line : Files.readAllLines(config, StandardCharsets.UTF_8)) {
      String trimmed = line.trim().toLowerCase(java.util.Locale.ROOT);
      if (trimmed.startsWith("[")) {
        inCredential = trimmed.startsWith("[credential");
      }
      boolean drop =
          inCredential
              || trimmed.startsWith("extraheader")
              || trimmed.startsWith("helper")
              || trimmed.startsWith("sshcommand")
              || trimmed.startsWith("askpass")
              || trimmed.startsWith("insteadof");
      if (!drop) {
        kept.add(line);
      }
    }
    Files.write(config, kept, StandardCharsets.UTF_8);
  }

  private int writeTar(
      Path checkout, Path tar, long maxBytes, int maxFiles, List<String> secrets, long buildId)
      throws IOException {
    IOException failure = writeFailure;
    if (failure != null) {
      throw failure;
    }
    long[] totals = {0};
    int[] files = {0};
    try (OutputStream out = Files.newOutputStream(tar)) {
      Files.walkFileTree(
          checkout,
          new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                throws IOException {
              if (!dir.equals(checkout)) {
                if (++files[0] > maxFiles) {
                  throw new LimitException("more than " + maxFiles + " files");
                }
                String name = checkout.relativize(dir).toString().replace('\\', '/') + "/";
                writeDirectory(out, name, mode(dir));
              }
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                throws IOException {
              String name = checkout.relativize(file).toString().replace('\\', '/');
              if (Files.isSymbolicLink(file)) {
                Path link = Files.readSymbolicLink(file);
                // Archive only relative links that stay in the tree; never follow one.
                if (isSafeLink(checkout, file, link)) {
                  writeSymlink(out, name, link.toString().replace('\\', '/'));
                  files[0]++;
                } else {
                  LOG.warnf(
                      "Build %d: omitted symbolic link %s with unsafe target %s",
                      buildId, name, link);
                }
                return FileVisitResult.CONTINUE;
              }
              if (!attrs.isRegularFile()) {
                return FileVisitResult.CONTINUE;
              }
              if (++files[0] > maxFiles) {
                throw new LimitException("more than " + maxFiles + " files");
              }
              long size = attrs.size();
              if (totals[0] + size > maxBytes) {
                throw new LimitException("larger than " + (maxBytes / (1024 * 1024)) + " MiB");
              }
              for (String secret : secrets) {
                if (contains(file, secret)) {
                  throw new LimitException("a secret is present in " + name);
                }
              }
              writeEntry(out, name, size, file);
              totals[0] += size;
              return FileVisitResult.CONTINUE;
            }
          });
      out.write(new byte[BLOCK * 2]);
    }
    return files[0];
  }

  private static boolean contains(Path file, String secret) throws IOException {
    byte[] needle = secret.getBytes(StandardCharsets.UTF_8);
    if (needle.length == 0) {
      return false;
    }
    byte[] buffer = new byte[64 * 1024];
    try (InputStream in = Files.newInputStream(file)) {
      int carry = 0;
      int read;
      while ((read = in.read(buffer, carry, buffer.length - carry)) > 0) {
        int total = carry + read;
        for (int i = 0; i + needle.length <= total; i++) {
          boolean match = true;
          for (int j = 0; j < needle.length; j++) {
            if (buffer[i + j] != needle[j]) {
              match = false;
              break;
            }
          }
          if (match) {
            return true;
          }
        }
        int keep = Math.min(needle.length - 1, total);
        System.arraycopy(buffer, total - keep, buffer, 0, keep);
        carry = keep;
      }
    }
    return false;
  }

  private static void writeEntry(OutputStream out, String name, long size, Path file)
      throws IOException {
    writeNamedHeader(out, name, size, '0', "", mode(file));
    try (InputStream in = Files.newInputStream(file)) {
      in.transferTo(out);
    }
    int padding = (int) ((BLOCK - size % BLOCK) % BLOCK);
    if (padding > 0) {
      out.write(new byte[padding]);
    }
  }

  private static void writeDirectory(OutputStream out, String name, int mode) throws IOException {
    writeNamedHeader(out, name, 0, '5', "", mode);
  }

  private static void writeSymlink(OutputStream out, String name, String target)
      throws IOException {
    if (target.isEmpty()) {
      return;
    }
    String stored = target;
    if (target.getBytes(StandardCharsets.UTF_8).length > NAME) {
      writeLongLink(out, target);
      stored = target.substring(target.length() - Math.min(target.length(), NAME));
    }
    writeNamedHeader(out, name, 0, '2', stored, 0777);
  }

  private static void writeLongLink(OutputStream out, String target) throws IOException {
    byte[] data = (target + "\0").getBytes(StandardCharsets.UTF_8);
    out.write(header("././@LongLink", "", data.length, 'K', "", 0644));
    out.write(data);
    int padding = (BLOCK - data.length % BLOCK) % BLOCK;
    if (padding > 0) {
      out.write(new byte[padding]);
    }
  }

  private static void writeNamedHeader(
      OutputStream out, String name, long size, char type, String link, int mode)
      throws IOException {
    byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
    String stored = name.length() > NAME ? name.substring(name.length() - NAME) : name;
    String prefix = "";
    if (nameBytes.length > NAME) {
      int slash = name.lastIndexOf('/');
      // A ustar prefix is only usable when the tail fits; otherwise use a GNU long name.
      if (slash > 0
          && name.substring(slash + 1).getBytes(StandardCharsets.UTF_8).length <= NAME
          && name.substring(0, slash).getBytes(StandardCharsets.UTF_8).length <= PREFIX) {
        stored = name.substring(slash + 1);
        prefix = name.substring(0, slash);
      } else {
        writeLongName(out, name);
        stored = name.substring(name.length() - Math.min(name.length(), NAME));
      }
    }
    out.write(header(stored, prefix, size, type, link, mode));
  }

  private static void writeLongName(OutputStream out, String name) throws IOException {
    byte[] data = (name + "\0").getBytes(StandardCharsets.UTF_8);
    out.write(header("././@LongLink", "", data.length, 'L', "", 0644));
    out.write(data);
    int padding = (BLOCK - data.length % BLOCK) % BLOCK;
    if (padding > 0) {
      out.write(new byte[padding]);
    }
  }

  private static byte[] header(
      String name, String prefix, long size, char type, String link, int mode) {
    byte[] h = new byte[BLOCK];
    put(h, 0, NAME, name);
    put(h, 100, 8, String.format("%07o ", mode));
    put(h, 108, 8, "000000 ");
    put(h, 116, 8, "000000 ");
    put(h, 124, 12, String.format("%011o ", size));
    put(h, 136, 12, String.format("%011o ", Instant.now().getEpochSecond()));
    for (int i = 148; i < 156; i++) {
      h[i] = ' ';
    }
    h[156] = (byte) type;
    put(h, 157, NAME, link);
    put(h, 257, 6, "ustar");
    h[263] = '0';
    h[264] = '0';
    put(h, 345, PREFIX, prefix);
    long sum = 0;
    for (byte b : h) {
      sum += b & 0xff;
    }
    put(h, 148, 8, String.format("%06o\0 ", sum));
    return h;
  }

  /** The permission bits to record, or 0644/0755 when the filesystem has no POSIX view. */
  private static int mode(Path file) {
    try {
      int mode = 0;
      for (var permission : Files.getPosixFilePermissions(file)) {
        mode |=
            switch (permission) {
              case OWNER_READ -> 0400;
              case OWNER_WRITE -> 0200;
              case OWNER_EXECUTE -> 0100;
              case GROUP_READ -> 0040;
              case GROUP_WRITE -> 0020;
              case GROUP_EXECUTE -> 0010;
              case OTHERS_READ -> 0004;
              case OTHERS_WRITE -> 0002;
              case OTHERS_EXECUTE -> 0001;
            };
      }
      return mode;
    } catch (IOException | UnsupportedOperationException e) {
      return file.toFile().canExecute() ? 0755 : 0644;
    }
  }

  /**
   * A relative link whose lexically normalized target stays inside the checkout; anything else is
   * omitted with a warning, never followed.
   */
  private static boolean isSafeLink(Path checkout, Path file, Path link) {
    String raw = link.toString();
    if (link.isAbsolute()
        || raw.isEmpty()
        || raw.contains("\\")
        || raw.indexOf('\0') >= 0
        || raw.matches("^[A-Za-z]:.*")) {
      return false;
    }
    Path root = checkout.toAbsolutePath().normalize();
    Path target = file.toAbsolutePath().normalize().getParent().resolve(link).normalize();
    return target.startsWith(root);
  }

  private static void put(byte[] target, int offset, int length, String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    System.arraycopy(bytes, 0, target, offset, Math.min(bytes.length, length));
  }

  private static boolean isDiskFull(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      String message = cause.getMessage();
      if (message != null && message.toLowerCase(java.util.Locale.ROOT).contains("no space left")) {
        return true;
      }
    }
    return false;
  }

  private static String sha256(Path file) throws IOException {
    try (InputStream in = Files.newInputStream(file)) {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] buffer = new byte[64 * 1024];
      int read;
      while ((read = in.read(buffer)) > 0) {
        digest.update(buffer, 0, read);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Fails a RUNNING remote build because its source archive could not be produced. The state change
   * is a conditional update, so a completion or terminal transition that won the race is never
   * overwritten. Only the transaction that actually flips the row queues the webhook and schedules
   * the after-commit archive cleanup, so repeated or concurrent failures produce one notification
   * and one cleanup.
   */
  private void failBuild(Long buildId, String reason) {
    String message =
        reason.length() > BuilderResource.MAX_FAILURE_REASON
            ? reason.substring(0, BuilderResource.MAX_FAILURE_REASON)
            : reason;
    try {
      QuarkusTransaction.requiringNew()
          .run(() -> {
            int changed =
                Build.getEntityManager()
                    .createNativeQuery(
                        "update build set status = 'FAILED', failurereason = ?1, finishedat = now()"
                            + " where id = ?2 and status = 'RUNNING' and location = 'REMOTE'")
                    .setParameter(1, message)
                    .setParameter(2, buildId)
                    .executeUpdate();
            if (changed == 1) {
              WebhookService.enqueue(buildId);
              notifications.enqueueBuildFinished(buildId);
              deleteAfterCommit(buildId);
            }
          });
    } catch (RuntimeException e) {
      // The request still fails; the ownership reaper will finish the build if this transition did
      // not commit.
    }
  }

  private void deleteTree(Path path) {
    if (path == null) {
      return;
    }
    IOException failure = deleteFailure;
    if (failure != null) {
      deleteFailure = null;
      LOG.warnf(failure, "Could not remove source archive path %s", path);
      return;
    }
    try {
      if (Files.isDirectory(path)) {
        try (var stream = Files.walk(path)) {
          for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
            Files.deleteIfExists(p);
          }
        }
      } else {
        Files.deleteIfExists(path);
      }
    } catch (IOException e) {
      // Best effort; the archive is disposable and startup reconciliation retries. Log so the
      // failure is observable rather than silently growing the directory.
      LOG.warnf(e, "Could not remove source archive path %s", path);
    }
  }

  private static final class DiskFullException extends IOException {
    DiskFullException(String message) {
      super(message);
    }
  }

  private static final class LimitException extends IOException {
    LimitException(String message) {
      super(message);
    }
  }
}
