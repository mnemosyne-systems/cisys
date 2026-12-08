/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.hibernate.orm.panache.PanacheEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** A build. Its log is a large object in the unmapped logoid column, see {@link BuildLogs}. */
@Entity
public class Build extends PanacheEntity {
  public Long projectId;

  /** Shown to users; counts up within the project, while the id stays internal. */
  @Column(nullable = false)
  public Long number;

  public String requestedBy;

  /** Where a build is; QUEUED and RUNNING are not final. */
  public enum Status {
    QUEUED,
    RUNNING,
    PASSED,
    FAILED,
    CANCELLED
  }

  @Enumerated(EnumType.STRING)
  public Status status;

  /** How this build was started. Existing rows and manual requests are {@link Trigger#MANUAL}. */
  public enum Trigger {
    MANUAL,
    POLL,
    PULL_REQUEST,
    SCHEDULE
  }

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  public Trigger trigger = Trigger.MANUAL;

  /** The pull request or merge request number, set only for {@link Trigger#PULL_REQUEST}. */
  public Integer pullRequest;

  /** GITHUB or GITLAB, stored when the pull request build was created. */
  @Column(length = 20)
  public String pullRequestProvider;

  /** Display only. Poll builds have no actor. */
  @Column(length = 255)
  public String triggerActor;

  public Instant requestedAt;

  @Column(length = 2048)
  public String repositoryUrl;

  public String revision;
  public String branch;

  /**
   * The full name of the local image the workflow's container resolved to, once the build has read
   * it.
   */
  public String image;

  /** The text of the branch's {@value Workflow#PATH}, as the build read it. */
  @Column(length = Workflow.MAX_BYTES)
  public String workflow;

  /**
   * The Dockerfile the build generated from the workflow and ran, as it was written. Docker builds
   * have two, the preparation first; see {@link LocalBuildExecutor#dockerfiles}.
   */
  @Column(length = MAX_DOCKERFILES)
  public String dockerfile;

  static final int MAX_DOCKERFILES = 2 * Workflow.MAX_CONTAINERFILE + 1000;

  public String credentialRef;

  @Column(length = 300)
  public String imageDigest;

  public Integer exitCode;

  @Column(nullable = false)
  public boolean logTruncated;

  /** Pinned builds are kept by retention cleanup. */
  @Column(nullable = false)
  public boolean pinned;

  /**
   * Set on a running build that must stop, and on a queued build cancelled on request so a
   * system-cancelled queued pull request can be told apart from an intentional cancellation.
   */
  @Column(nullable = false)
  public boolean cancelRequested;

  /** Where a build runs: on the server itself or on a remote builder. */
  public enum Location {
    LOCAL,
    REMOTE
  }

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 10)
  public Location location = Location.LOCAL;

  /** The builder that owns a REMOTE build; null for LOCAL builds. */
  public Long ownerId;

  /** The agent process that claimed a REMOTE build; null for LOCAL builds. */
  @Column(length = 64)
  public String ownerSession;

  /** The builder name snapshotted when the build was claimed; display/history only. */
  @Column(length = 255)
  public String builderDisplayName;

  /** Set when the agent acknowledged the start; null means CLAIMED rather than EXECUTING. */
  public Instant executionAckedAt;

  /** When the owned build's lease ends, by database time. */
  public Instant leaseExpiresAt;

  /** When a REMOTE build must finish at the latest, by database time. */
  public Instant deadlineAt;

  /** Why a remote build failed, shown to users; null unless the failure has a reason. */
  @Column(length = 500)
  public String failureReason;

  /** False when the agent's log could not be verified as complete (F4 option A). */
  @Column(nullable = false)
  public boolean logIncomplete;

  public Instant startedAt;
  public Instant finishedAt;

  /**
   * Takes the project's next build number from its counter in the unmapped buildcounter column. The
   * counter row stays locked until the transaction ends, and a rollback gives the number back.
   */
  static long nextNumber(Long projectId) {
    return ((Number)
            getEntityManager()
                .createNativeQuery(
                    "update project set buildcounter = buildcounter + 1 where id = ?1"
                        + " returning buildcounter")
                .setParameter(1, projectId)
                .getSingleResult())
        .longValue();
  }

  /**
   * The builds among {@code builds} whose commit has both passed and failed builds on the same
   * branch, by id. One query for the whole list.
   */
  @SuppressWarnings("unchecked")
  static Set<Long> inconsistent(Long projectId, Collection<Build> builds) {
    Set<String> revisions = new HashSet<>();
    for (Build b : builds) {
      if (b.isFinished() && b.revision != null && b.branch != null) {
        revisions.add(b.revision);
      }
    }
    Set<Long> result = new HashSet<>();
    if (revisions.isEmpty()) {
      return result;
    }
    List<Object[]> rows =
        getEntityManager()
            .createNativeQuery(
                "select branch, revision from build where projectid = :p and revision in (:r)"
                    + " and branch is not null and status in ('PASSED', 'FAILED')"
                    + " group by branch, revision having count(distinct status) = 2")
            .setParameter("p", projectId)
            .setParameter("r", revisions)
            .getResultList();
    Set<String> keys = new HashSet<>();
    for (Object[] row : rows) {
      keys.add(row[0] + " " + row[1]);
    }
    for (Build b : builds) {
      if (b.isFinished() && keys.contains(b.branch + " " + b.revision)) {
        result.add(b.id);
      }
    }
    return result;
  }

  boolean isFinished() {
    return status == Status.PASSED || status == Status.FAILED;
  }
}
