/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Objects;
import javax.sql.DataSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Accepts chunked build-log uploads from a builder. A chunk is appended only when it starts exactly
 * where the stored log ends and its checksum matches, so a resent or reordered chunk cannot corrupt
 * the log; a gap tells the agent the offset it should resume from. Uploads are rate limited per
 * builder to one per advertised interval. The append check and the rate state live in PostgreSQL,
 * so every server replica enforces the same ordering, total cap and limits.
 */
@ApplicationScoped
class BuilderLogUploads {
  @ConfigProperty(name = "cisys.builders.log-min-interval-ms", defaultValue = "1000")
  long minIntervalMillis;

  @ConfigProperty(name = "cisys.builders.log-max-chunk-bytes", defaultValue = "1048576")
  long maxChunkBytes;

  @ConfigProperty(name = "cisys.builders.log-max-bytes-per-second", defaultValue = "1048576")
  long maxBytesPerSecond;

  /** The same total the job advertises, enforced here so a builder cannot ignore it. */
  @ConfigProperty(name = "cisys.build.log-max-bytes", defaultValue = "1073741824")
  long logMaxBytes;

  @Inject BuildLogs logs;
  @Inject DataSource dataSource;

  /** The new stored size and the advertised minimum interval. */
  record Uploaded(long offset, long minIntervalMillis) {}

  /** The build is not this builder's running build. */
  static final class NotFound extends RuntimeException {}

  /** The chunk does not start where the stored log ends. */
  static final class Gap extends RuntimeException {
    final long expectedOffset;

    Gap(long expectedOffset) {
      this.expectedOffset = expectedOffset;
    }
  }

  /** The chunk checksum does not match its bytes. */
  static final class Checksum extends RuntimeException {}

  /** The chunk is larger than the server accepts. */
  static final class TooLarge extends RuntimeException {}

  /** The builder is uploading faster than the advertised interval. */
  static final class TooFast extends RuntimeException {
    final long retryAfterSeconds;

    TooFast(long retryAfterSeconds) {
      this.retryAfterSeconds = retryAfterSeconds;
    }
  }

  Uploaded upload(
      Long builderId, Long buildId, String session, long offset, String sha256, byte[] data) {
    requireOwnedRunning(builderId, buildId, session);
    if (maxChunkBytes > 0 && data.length > maxChunkBytes) {
      throw new TooLarge();
    }
    if (sha256 == null || !sha256.equalsIgnoreCase(hex(data))) {
      throw new Checksum();
    }
    consumeRate(builderId, data.length, System.currentTimeMillis());
    try {
      long size = logs.appendOwned(buildId, builderId, session, offset, logMaxBytes, data);
      return new Uploaded(size, minIntervalMillis);
    } catch (BuildLogs.NotOwned e) {
      throw new NotFound();
    } catch (BuildLogs.OffsetMismatch e) {
      throw new Gap(e.expected);
    } catch (BuildLogs.LogFull e) {
      throw new TooLarge();
    }
  }

  private void requireOwnedRunning(Long builderId, Long buildId, String session) {
    boolean owned =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Build build = buildId == null ? null : Build.<Build>findById(buildId);
              return build != null
                  && Objects.equals(build.ownerId, builderId)
                  && Objects.equals(build.ownerSession, session)
                  && build.status == Build.Status.RUNNING;
            });
    if (!owned) {
      throw new NotFound();
    }
  }

  /** For tests: forget the shared rate-limit state. */
  void reset() {
    QuarkusTransaction.requiringNew()
        .call(() -> {
          try (Connection c = dataSource.getConnection();
              PreparedStatement s = c.prepareStatement("delete from builderlograte")) {
            s.executeUpdate();
          }
          return null;
        });
  }

  /**
   * Updates the shared per-builder window in one transaction. The advisory lock serializes two
   * replicas reading and writing the same row, so the interval and byte cap cannot be bypassed by
   * spreading uploads over instances.
   */
  private void consumeRate(Long builderId, int bytes, long now) {
    if (maxBytesPerSecond <= 0 && minIntervalMillis <= 0) {
      return;
    }
    QuarkusTransaction.requiringNew()
        .call(() -> {
          try (Connection c = dataSource.getConnection()) {
            lockRate(c, builderId);
            Long lastUploadAt = null;
            long windowSecond = 0;
            long windowBytes = 0;
            try (PreparedStatement s =
                c.prepareStatement(
                    "select lastuploadat, windowsecond, windowbytes"
                        + " from builderlograte where builderid = ?")) {
              s.setLong(1, builderId);
              try (ResultSet r = s.executeQuery()) {
                if (r.next()) {
                  lastUploadAt = r.getLong(1);
                  windowSecond = r.getLong(2);
                  windowBytes = r.getLong(3);
                }
              }
            }
            if (minIntervalMillis > 0
                && lastUploadAt != null
                && now - lastUploadAt < minIntervalMillis) {
              long wait = Math.max(1, (minIntervalMillis - (now - lastUploadAt) + 999) / 1000);
              throw new TooFast(wait);
            }
            long second = now / 1000;
            long nextBytes = (windowSecond == second ? windowBytes : 0) + bytes;
            if (maxBytesPerSecond > 0 && nextBytes > maxBytesPerSecond) {
              long waitMillis = Math.max(1, (second + 1) * 1000 - now);
              throw new TooFast((waitMillis + 999) / 1000);
            }
            try (PreparedStatement s =
                c.prepareStatement(
                    "insert into builderlograte"
                        + " (builderid, lastuploadat, windowsecond, windowbytes)"
                        + " values (?, ?, ?, ?)"
                        + " on conflict (builderid) do update set"
                        + " lastuploadat = excluded.lastuploadat,"
                        + " windowsecond = excluded.windowsecond,"
                        + " windowbytes = excluded.windowbytes")) {
              s.setLong(1, builderId);
              s.setLong(2, now);
              s.setLong(3, second);
              s.setLong(4, nextBytes);
              s.executeUpdate();
            }
          }
          return null;
        });
  }

  private static void lockRate(Connection c, long builderId) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement("select pg_advisory_xact_lock(hashtext('builderlograte'), ?)")) {
      s.setInt(1, (int) builderId);
      s.execute();
    }
  }

  static String hex(byte[] data) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static byte[] utf8(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }
}
