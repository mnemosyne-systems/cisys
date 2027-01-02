/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.largeobject.LargeObject;
import org.postgresql.largeobject.LargeObjectManager;

/** Stores each build log as one PostgreSQL large object, through JDBC rather than Hibernate. */
@ApplicationScoped
public class BuildLogs {
  static final int FLUSH_BYTES = 1 << 20;
  static final int READ_BYTES = 1 << 20;

  @Inject DataSource dataSource;

  private volatile long flushIntervalMillis = 5000;
  private volatile boolean failWrites;
  private ScheduledExecutorService flusher;

  @PostConstruct
  void start() {
    flusher =
        Executors.newSingleThreadScheduledExecutor(r -> {
          Thread t = new Thread(r, "cisys-log-flusher");
          t.setDaemon(true);
          return t;
        });
  }

  @PreDestroy
  void stop() {
    flusher.shutdownNow();
  }

  /** For tests. */
  void flushInterval(long millis) {
    flushIntervalMillis = millis;
  }

  /** The advertised interval between log flushes. */
  public long flushIntervalMillis() {
    return flushIntervalMillis;
  }

  /** Appends bytes at the current end of the build's log. Returns the storage failure, or null. */
  public Throwable append(long buildId, byte[] data) {
    Writer w;
    try {
      w = open(buildId);
    } catch (RuntimeException e) {
      return e;
    }
    w.append(data, 0, data.length);
    w.close();
    return w.failure();
  }

  /** The build is not a running build owned by this builder session. */
  static final class NotOwned extends RuntimeException {}

  /** This builder owns the build, but another agent session is active for it. */
  static final class SessionMismatch extends RuntimeException {}

  /** The chunk does not start where the stored log ends. */
  static final class OffsetMismatch extends RuntimeException {
    final long expected;

    OffsetMismatch(long expected) {
      this.expected = expected;
    }
  }

  /** Appending this chunk would grow the log past the advertised total. */
  static final class LogFull extends RuntimeException {}

  /**
   * Appends one builder chunk atomically. Ownership, offset, the total cap and the write happen
   * under one transaction and one advisory lock, so two server replicas cannot both append a chunk
   * that claims the same offset. Returns the new stored size.
   */
  public long appendOwned(
      long buildId, Long builderId, String session, long offset, long maxBytes, byte[] data) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          try (Connection c = dataSource.getConnection()) {
            lockLog(c, buildId);
            Long oid;
            try (PreparedStatement s =
                c.prepareStatement(
                    "select logoid, status, ownerid, ownersession from build"
                        + " where id = ? for update")) {
              s.setLong(1, buildId);
              try (ResultSet r = s.executeQuery()) {
                if (!r.next()) {
                  throw new NotOwned();
                }
                String status = r.getString(2);
                Object owner = r.getObject(3);
                String ownerSession = r.getString(4);
                if (!"RUNNING".equals(status) || builderId == null || !builderId.equals(owner)) {
                  throw new NotOwned();
                }
                if (session == null || !session.equals(ownerSession)) {
                  throw new SessionMismatch();
                }
                long value = r.getLong(1);
                oid = r.wasNull() ? null : value;
              }
            }
            long size = 0;
            if (oid != null) {
              LargeObject lo = largeObjects(c).open(oid, LargeObjectManager.READ);
              try {
                size = lo.size64();
              } finally {
                lo.close();
              }
            }
            if (offset != size) {
              throw new OffsetMismatch(size);
            }
            if (maxBytes > 0 && size + data.length > maxBytes) {
              throw new LogFull();
            }
            if (oid == null) {
              oid = largeObjects(c).createLO(LargeObjectManager.READWRITE);
              try (PreparedStatement s =
                  c.prepareStatement("update build set logoid = cast(? as oid) where id = ?")) {
                s.setLong(1, oid);
                s.setLong(2, buildId);
                s.executeUpdate();
              }
            }
            LargeObject lo = largeObjects(c).open(oid, LargeObjectManager.READWRITE);
            try {
              lo.seek64(0, LargeObject.SEEK_END);
              lo.write(data, 0, data.length);
            } finally {
              lo.close();
            }
            return size + data.length;
          }
        });
  }

  private static void lockLog(Connection c, long buildId) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement("select pg_advisory_xact_lock(hashtext('buildlog'), ?)")) {
      s.setInt(1, (int) buildId);
      s.execute();
    }
  }

  /** For tests. */
  void failWrites(boolean fail) {
    failWrites = fail;
  }

  /** Opens the build's log for appending, creating it on first use. */
  public Writer open(long buildId) {
    return openForTable("build", buildId);
  }

  /** Opens an individual job's log for appending, creating it on first use. */
  public Writer openJob(long jobId) {
    return openForTable("buildjob", jobId);
  }

  private Writer openForTable(String table, long id) {
    String sqlSelect = selectSql(table, true);
    String sqlUpdate = updateSql(table);
    long oid =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              try (Connection c = dataSource.getConnection()) {
                Long existing = logOid(c, sqlSelect, id);
                if (existing != null) {
                  return existing;
                }
                long created = largeObjects(c).createLO(LargeObjectManager.READWRITE);
                try (PreparedStatement s = c.prepareStatement(sqlUpdate)) {
                  s.setLong(1, created);
                  s.setLong(2, id);
                  s.executeUpdate();
                }
                return created;
              }
            });
    return new Writer(oid);
  }

  /** Returns the storage failure, or null. */
  public Throwable appendLine(long buildId, String text) {
    return appendLineForTable("build", buildId, text);
  }

  /** Appends a line to an individual job's log. Returns the storage failure, or null. */
  public Throwable appendJobLine(long jobId, String text) {
    return appendLineForTable("buildjob", jobId, text);
  }

  private Throwable appendLineForTable(String table, long id, String text) {
    Writer w;
    try {
      w = openForTable(table, id);
    } catch (RuntimeException e) {
      return e;
    }
    w.line(text);
    w.close();
    return w.failure();
  }

  /** Streams the whole log. */
  public void streamTo(long buildId, OutputStream out) throws IOException {
    streamTo(buildId, out, 0, -1);
  }

  /**
   * Streams the stored bytes from {@code offset}, at most {@code limit} of them. A negative limit
   * means no limit. Used by the log endpoints to support partial and tail reads.
   */
  public void streamTo(long buildId, OutputStream out, long offset, long limit) throws IOException {
    streamTableTo("build", buildId, out, offset, limit);
  }

  /** Streams an individual job's stored bytes from {@code offset}, at most {@code limit} bytes. */
  public void streamJobTo(long jobId, OutputStream out, long offset, long limit)
      throws IOException {
    streamTableTo("buildjob", jobId, out, offset, limit);
  }

  private void streamTableTo(String table, long id, OutputStream out, long offset, long limit)
      throws IOException {
    if (offset < 0) {
      throw new IllegalArgumentException("offset must not be negative");
    }
    if (limit == 0) {
      return;
    }
    Long oid = logOid(table, id);
    if (oid == null) {
      return;
    }
    long written = 0;
    for (long at = offset; limit < 0 || written < limit; ) {
      int want = (int) Math.min(READ_BYTES, limit < 0 ? READ_BYTES : limit - written);
      byte[] part = read(oid, at, want);
      if (part.length == 0) {
        return;
      }
      out.write(part);
      out.flush();
      at += part.length;
      written += part.length;
    }
  }

  /** Total number of bytes stored for a build, or zero when it has no log yet. */
  public long size(long buildId) {
    return sizeForTable("build", buildId);
  }

  /** Total number of bytes stored for an individual job, or zero when it has no log yet. */
  public long sizeJob(long jobId) {
    return sizeForTable("buildjob", jobId);
  }

  private long sizeForTable(String table, long id) {
    Long oid = logOid(table, id);
    if (oid == null) {
      return 0;
    }
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          try (Connection c = dataSource.getConnection()) {
            LargeObject lo = largeObjects(c).open(oid, LargeObjectManager.READ);
            try {
              return lo.size64();
            } finally {
              lo.close();
            }
          }
        });
  }

  /** A resolved byte range of one log. */
  public record Range(long offset, long length) {}

  /**
   * Resolves the optional {@code offset}, {@code limit} and {@code tail} query values against the
   * stored size. {@code tail} wins over {@code offset}; {@code maxBytes} clamps the result when it
   * is not negative. A null limit means "everything that remains". A {@code tail} larger than
   * {@code maxBytes} is reduced to the maximum, so the caller still gets the end of the log.
   */
  public static Range range(long size, Long offset, Long limit, Long tail, long maxBytes) {
    if (offset != null && offset < 0) {
      throw new IllegalArgumentException("offset must not be negative");
    }
    if (limit != null && limit < 0) {
      throw new IllegalArgumentException("limit must not be negative");
    }
    if (tail != null && tail < 0) {
      throw new IllegalArgumentException("tail must not be negative");
    }
    long start;
    if (tail != null) {
      long wanted = maxBytes >= 0 ? Math.min(tail, maxBytes) : tail;
      start = Math.max(0, size - wanted);
    } else {
      start = offset == null ? 0 : offset;
    }
    long available = Math.max(0, size - start);
    long length = limit == null ? available : Math.min(limit, available);
    if (maxBytes >= 0) {
      length = Math.min(length, maxBytes);
    }
    return new Range(start, length);
  }

  /** For tests. */
  String readAll(long buildId) {
    return readAllForTable("build", buildId);
  }

  /** For tests. */
  String readAllJob(long jobId) {
    return readAllForTable("buildjob", jobId);
  }

  private String readAllForTable(String table, long id) {
    try (ByteArrayOutputStream all = new ByteArrayOutputStream()) {
      streamTableTo(table, id, all, 0, -1);
      return all.toString(StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  Long logOid(long buildId) {
    return logOid("build", buildId);
  }

  private Long logOid(String table, long id) {
    String sql = selectSql(table, false);
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          try (Connection c = dataSource.getConnection()) {
            return logOid(c, sql, id);
          }
        });
  }

  private static String selectSql(String table, boolean lock) {
    String suffix = lock ? " for update" : "";
    return switch (table) {
      case "build" -> "select logoid from build where id = ?" + suffix;
      case "buildjob" -> "select logoid from buildjob where id = ?" + suffix;
      default -> throw new IllegalArgumentException("Unsupported log table: " + table);
    };
  }

  private static String updateSql(String table) {
    return switch (table) {
      case "build" -> "update build set logoid = cast(? as oid) where id = ?";
      case "buildjob" -> "update buildjob set logoid = cast(? as oid) where id = ?";
      default -> throw new IllegalArgumentException("Unsupported log table: " + table);
    };
  }

  private static Long logOid(Connection c, String sql, long id) throws SQLException {
    try (PreparedStatement s = c.prepareStatement(sql)) {
      s.setLong(1, id);
      try (ResultSet r = s.executeQuery()) {
        if (!r.next()) {
          throw new IllegalArgumentException("No log row " + id);
        }
        long oid = r.getLong(1);
        return r.wasNull() ? null : oid;
      }
    }
  }

  private static LargeObjectManager largeObjects(Connection c) throws SQLException {
    return c.unwrap(PGConnection.class).getLargeObjectAPI();
  }

  private byte[] read(long oid, long offset, int length) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          try (Connection c = dataSource.getConnection()) {
            LargeObject lo = largeObjects(c).open(oid, LargeObjectManager.READ);
            try {
              lo.seek64(offset, LargeObject.SEEK_SET);
              return lo.read(length);
            } finally {
              lo.close();
            }
          }
        });
  }

  private void writeAtEnd(long oid, byte[] data, int length) {
    if (failWrites) {
      throw new IllegalStateException("Log writes disabled for testing");
    }
    QuarkusTransaction.requiringNew()
        .call(() -> {
          try (Connection c = dataSource.getConnection()) {
            LargeObject lo = largeObjects(c).open(oid, LargeObjectManager.READWRITE);
            try {
              lo.seek64(0, LargeObject.SEEK_END);
              lo.write(data, 0, length);
            } finally {
              lo.close();
            }
          }
          return null;
        });
  }

  /** What a masked value is stored as. */
  static final String MASK = "***";

  static final int MIN_MASK = ProjectSecretResource.MIN_VALUE;

  /** {@code data} with every occurrence of {@code masks}, longest first, as {@link #MASK}. */
  static byte[] masked(byte[] data, byte[][] masks) {
    if (masks.length == 0) {
      return data;
    }
    byte[] mask = MASK.getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
    int i = 0;
    outer:
    while (i < data.length) {
      for (byte[] m : masks) {
        if (data[i] == m[0]
            && i + m.length <= data.length
            && java.util.Arrays.equals(data, i, i + m.length, m, 0, m.length)) {
          out.write(mask, 0, mask.length);
          i += m.length;
          continue outer;
        }
      }
      out.write(data[i++]);
    }
    return out.toByteArray();
  }

  /** The length of the longest start of one of {@code masks} that {@code data} ends with. */
  static int cutOff(byte[] data, byte[][] masks) {
    int longest = 0;
    for (byte[] m : masks) {
      for (int n = Math.min(m.length - 1, data.length); n > longest; n--) {
        if (java.util.Arrays.equals(data, data.length - n, data.length, m, 0, n)) {
          longest = n;
          break;
        }
      }
    }
    return longest;
  }

  /**
   * Never throws: a storage failure is recorded and later output is dropped, so the build is never
   * blocked.
   */
  public final class Writer implements BuildLog, AutoCloseable {
    private final long oid;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private boolean closed;
    private boolean failed;
    private Throwable failure;
    private final ScheduledFuture<?> task;

    /** The values to store as {@link #MASK}, longest first. */
    private byte[][] masks = new byte[0][];

    /** Bytes kept back from a flush, so a value split across two writes is still found. */
    private int hold;

    private Writer(long oid) {
      this.oid = oid;
      long interval = flushIntervalMillis;
      this.task =
          flusher.scheduleWithFixedDelay(
              this::periodicFlush, interval, interval, TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void append(byte[] bytes, int off, int len) {
      while (len > 0 && !closed && !failed) {
        int n = Math.min(len, FLUSH_BYTES - buffer.size());
        buffer.write(bytes, off, n);
        off += n;
        len -= n;
        if (buffer.size() >= FLUSH_BYTES) {
          flush();
        }
      }
    }

    /**
     * Stores every later occurrence of the values, and of each of their lines, as {@link #MASK}.
     * Lines shorter than {@link #MIN_MASK} are left, as they would hide ordinary output.
     */
    public synchronized void mask(java.util.Collection<String> values) {
      java.util.Set<String> all = new java.util.HashSet<>();
      for (String v : values) {
        if (v == null) {
          continue;
        }
        all.add(v);
        v.lines().forEach(all::add);
      }
      masks =
          all.stream()
              .filter(v -> v.length() >= MIN_MASK)
              .map(v -> v.getBytes(StandardCharsets.UTF_8))
              .sorted((a, b) -> b.length - a.length)
              .toArray(byte[][]::new);
      hold = masks.length == 0 ? 0 : masks[0].length - 1;
    }

    /**
     * Ends the output of a process: a value cut off at the end, by the log limit, a timeout or a
     * kill, is stored as {@link #MASK}, as the rest of it will not come.
     */
    public synchronized void endOutput() {
      if (masks.length == 0 || failed || buffer.size() == 0) {
        return;
      }
      byte[] data = masked(buffer.toByteArray(), masks);
      int cut = cutOff(data, masks);
      buffer.reset();
      buffer.write(data, 0, data.length - cut);
      if (cut > 0) {
        byte[] mask = MASK.getBytes(StandardCharsets.UTF_8);
        buffer.write(mask, 0, mask.length);
      }
    }

    /** Appends {@code text} and a newline. */
    public synchronized void line(String text) {
      byte[] b = (text + "\n").getBytes(StandardCharsets.UTF_8);
      append(b, 0, b.length);
    }

    /** The storage failure, or null. */
    public synchronized Throwable failure() {
      return failure;
    }

    /** For tests. */
    synchronized int buffered() {
      return buffer.size();
    }

    private synchronized void periodicFlush() {
      if (!closed) {
        flush();
      }
    }

    private void flush() {
      flush(false);
    }

    private void flush(boolean all) {
      if (failed || buffer.size() == 0) {
        return;
      }
      try {
        byte[] data = masked(buffer.toByteArray(), masks);
        // A value cut off at the end is masked once the rest of it arrives.
        int keep = all ? 0 : Math.min(hold, data.length);
        int length = data.length - keep;
        if (length > 0) {
          writeAtEnd(oid, data, length);
        }
        buffer.reset();
        buffer.write(data, length, keep);
      } catch (Throwable e) {
        failure = e;
        failed = true;
        buffer.reset();
      }
    }

    @Override
    public void close() {
      task.cancel(false);
      synchronized (this) {
        if (closed) {
          return;
        }
        endOutput();
        flush(true);
        closed = true;
      }
    }
  }
}
