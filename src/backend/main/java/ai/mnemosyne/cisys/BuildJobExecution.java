/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.List;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * One job execution within a {@link Build}, stored in dependency order with its own status,
 * timeout, and large-object log in {@code buildjob.logoid}.
 */
@Entity
@Table(name = "buildjob")
public class BuildJobExecution extends IdentifiedEntity {
  private static final JsonMapper JSON = new JsonMapper();

  /** Lifecycle of an individual job within a build. */
  public enum Status {
    QUEUED,
    RUNNING,
    PASSED,
    FAILED,
    CANCELLED,
    SKIPPED
  }

  /** Public representation of a job execution within a build. */
  public record View(
      Long id,
      int position,
      String name,
      List<String> needs,
      Status status,
      Integer exitCode,
      Integer timeoutMinutes,
      boolean logTruncated,
      Instant startedAt,
      Instant finishedAt) {}

  @Column(nullable = false)
  public Long buildId;

  @Column(nullable = false)
  public int position;

  @Column(nullable = false, length = Workflow.MAX_NAME)
  public String name;

  /** JSON array of job names this job depends on, or null when none. */
  @Column(columnDefinition = "text")
  public String needs;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  public Status status = Status.QUEUED;

  public Integer exitCode;

  public Integer timeoutMinutes;

  @Column(nullable = false)
  public boolean logTruncated;

  public Instant startedAt;
  public Instant finishedAt;

  /** The build's jobs in topological execution order. */
  static List<BuildJobExecution> of(Long buildId) {
    return list("buildId = ?1 order by position, id", buildId);
  }

  /** Converts a persisted job row to its API representation. */
  View toView() {
    return new View(
        id,
        position,
        name,
        decodeNeeds(needs),
        status,
        exitCode,
        timeoutMinutes,
        logTruncated,
        startedAt,
        finishedAt);
  }

  private static List<String> decodeNeeds(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    try {
      String[] parsed = JSON.readValue(raw, String[].class);
      return parsed == null ? List.of() : List.of(parsed);
    } catch (JacksonException e) {
      throw new IllegalStateException(e);
    }
  }
}
