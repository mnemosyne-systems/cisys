/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.logging.Log;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Claims due {@link NotificationDelivery} rows with {@code FOR UPDATE SKIP LOCKED}, rechecks user
 * state and project access at send time, delivers through the matching {@link NotificationChannel}
 * SPI bean, retries transient errors with backoff, and purges old finished rows.
 */
@ApplicationScoped
public class NotificationDispatcher {
  static final int MAX_ATTEMPTS = 5;
  static final int BATCH = 20;
  static final int PARALLEL = 4;
  static final Duration FIRST_RETRY = Duration.ofSeconds(30);
  static final Duration KEEP = Duration.ofDays(30);
  static final long KEYCLOAK_TIMEOUT_MILLIS = 5_000L;

  @Inject NotificationService notifications;
  @Inject UserDirectory directory;

  @ConfigProperty(name = "cisys.public-url")
  Optional<String> publicUrl;

  @ConfigProperty(name = "quarkus.mailer.timeout", defaultValue = "60s")
  Duration mailTimeout;

  private final ExecutorService senders =
      Executors.newFixedThreadPool(
          PARALLEL,
          r -> {
            Thread t = new Thread(r, "notification-sender");
            t.setDaemon(true);
            return t;
          });

  /** Ensures blocking mailer sends are always bounded so the claim lease holds. */
  @PostConstruct
  void validateConfig() {
    lease(mailTimeout);
  }

  @PreDestroy
  void stop() {
    senders.shutdownNow();
  }

  /**
   * Computes a claim lease longer than twice the slowest possible batch of {@link #BATCH} sends
   * across {@link #PARALLEL} threads, accounting for both Keycloak lookups and the configured
   * mailer timeout.
   */
  static Duration lease(Duration mailTimeout) {
    if (mailTimeout == null || !mailTimeout.isPositive()) {
      throw new IllegalArgumentException("quarkus.mailer.timeout must be positive");
    }
    long rounds = (BATCH + PARALLEL - 1L) / PARALLEL;
    long perAttemptMillis = mailTimeout.toMillis() + 2L * KEYCLOAK_TIMEOUT_MILLIS;
    return Duration.ofMillis(2L * rounds * perAttemptMillis + 60_000L);
  }

  Duration lease() {
    return lease(mailTimeout);
  }

  /** Immutable comment snapshot claimed from the database before resolving author usernames. */
  record CommentSnapshot(Long id, String authorSubject, String body) {}

  /** Immutable snapshot claimed from the database before any external I/O. */
  record Claim(
      Long id,
      String channel,
      String recipientSubject,
      NotificationDelivery.Event event,
      NotificationChannel.ProjectInfo project,
      NotificationChannel.BuildInfo build,
      CommentSnapshot comment,
      String reason,
      boolean dbMember) {}

  enum OutcomeKind {
    DELIVERED,
    SKIPPED,
    TRANSIENT_ERROR,
    PERMANENT_ERROR
  }

  record Outcome(OutcomeKind kind, String error) {
    static Outcome delivered() {
      return new Outcome(OutcomeKind.DELIVERED, null);
    }

    static Outcome skipped(String reason) {
      return new Outcome(OutcomeKind.SKIPPED, reason);
    }

    static Outcome transientError(String error) {
      return new Outcome(OutcomeKind.TRANSIENT_ERROR, error);
    }

    static Outcome permanentError(String error) {
      return new Outcome(OutcomeKind.PERMANENT_ERROR, error);
    }
  }

  @Scheduled(
      every = "{cisys.notifications.every:5s}",
      delayed = "10s",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void scheduled() {
    try {
      Instant now = Instant.now();
      while (dispatch(now) == BATCH) {
        now = Instant.now();
      }
      purge(Instant.now());
    } catch (RuntimeException e) {
      Log.error("Notification delivery failed", e);
    }
  }

  /** Sends one batch of due deliveries and waits for it. Returns how many rows were claimed. */
  int dispatch(Instant now) {
    List<Claim> claims = QuarkusTransaction.requiringNew().call(() -> claim(now));
    List<Future<?>> sends = new ArrayList<>();
    for (Claim c : claims) {
      sends.add(
          senders.submit(() -> {
            Outcome outcome = send(c);
            QuarkusTransaction.requiringNew().run(() -> record(c.id(), outcome, Instant.now()));
          }));
    }
    for (Future<?> f : sends) {
      try {
        f.get();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      } catch (ExecutionException e) {
        // The lease expires and the delivery is retried.
        Log.error("Could not record a notification delivery", e.getCause());
      }
    }
    return claims.size();
  }

  @SuppressWarnings("unchecked")
  private List<Claim> claim(Instant now) {
    Duration currentLease = lease();
    List<Number> ids =
        NotificationDelivery.getEntityManager()
            .createNativeQuery(
                "select id from notificationdelivery where status = 'PENDING'"
                    + " and nextattemptat <= ?1 order by nextattemptat, id limit ?2"
                    + " for update skip locked")
            .setParameter(1, now)
            .setParameter(2, BATCH)
            .getResultList();
    List<Claim> claims = new ArrayList<>();
    for (Number rawId : ids) {
      NotificationDelivery d = NotificationDelivery.findById(rawId.longValue());
      if (d == null || d.status != NotificationDelivery.Status.PENDING) {
        continue;
      }
      Build build = Build.findById(d.buildId);
      Project project = Project.findById(d.projectId);
      if (build == null || project == null) {
        skipInPlace(d, now, "Build or project no longer exists");
        continue;
      }
      // A manual build's requester has a myBuilds row; every other build row was written by the
      // otherBuilds rule, which never targets that requester.
      boolean ownBuild =
          build.trigger == Build.Trigger.MANUAL
              && build.requestedBy != null
              && build.requestedBy.equals(d.recipientSubject);
      boolean optedIn =
          switch (d.event) {
            case BUILD_COMMENT ->
                NotificationPreference.wantsBuildComments(d.recipientSubject, d.channel);
            case BUILD_PASSED, BUILD_FAILED ->
                ownBuild
                    ? NotificationPreference.wantsMyBuilds(d.recipientSubject, d.channel)
                    : NotificationPreference.wantsOtherBuilds(d.recipientSubject, d.channel);
          };
      if (!optedIn) {
        skipInPlace(d, now, "Recipient disabled this notification");
        continue;
      }
      CommentSnapshot commentSnapshot = null;
      if (d.event == NotificationDelivery.Event.BUILD_COMMENT) {
        BuildComment comment = d.commentId == null ? null : BuildComment.findById(d.commentId);
        if (comment == null || !build.id.equals(comment.buildId)) {
          skipInPlace(d, now, "Comment no longer exists");
          continue;
        }
        commentSnapshot = new CommentSnapshot(comment.id, comment.authorSubject, comment.body);
      }
      boolean dbMember = ProjectRoles.of(project, d.recipientSubject) != null;
      d.nextAttemptAt = now.plus(currentLease);
      claims.add(
          new Claim(
              d.id,
              d.channel,
              d.recipientSubject,
              d.event,
              new NotificationChannel.ProjectInfo(
                  project.id, project.name, project.privateRepository),
              new NotificationChannel.BuildInfo(
                  build.id,
                  build.number,
                  build.status,
                  build.branch,
                  build.revision,
                  build.exitCode),
              commentSnapshot,
              d.reason,
              dbMember));
    }
    return claims;
  }

  private static void skipInPlace(NotificationDelivery d, Instant now, String reason) {
    d.status = NotificationDelivery.Status.SKIPPED;
    d.nextAttemptAt = null;
    d.lastAttemptAt = now;
    d.error = AuditContext.clean(reason, 500);
  }

  Outcome send(Claim claim) {
    NotificationChannel channel = notifications.channel(claim.channel());
    if (channel == null || !NotificationService.safeIsConfigured(channel)) {
      return Outcome.skipped("Channel is not configured");
    }
    UserDirectory.User user;
    String role;
    try {
      Optional<UserDirectory.User> found = directory.find(claim.recipientSubject());
      if (found.isEmpty()) {
        return Outcome.skipped("Recipient not found");
      }
      user = found.get();
      if (!user.enabled()) {
        return Outcome.skipped("Recipient is disabled");
      }
      role = directory.effectiveRole(claim.recipientSubject());
    } catch (UserDirectory.UnavailableException e) {
      String detail = e.getMessage();
      return Outcome.transientError(
          "Keycloak unavailable" + (detail == null || detail.isBlank() ? "" : ": " + detail));
    }
    if (role == null) {
      return Outcome.skipped("Recipient has no cisys role");
    }
    if (claim.project().privateRepository() && !"admin".equals(role) && !claim.dbMember()) {
      return Outcome.skipped("Recipient cannot access private project");
    }
    NotificationChannel.CommentInfo commentInfo = null;
    if (claim.comment() != null) {
      String author;
      try {
        author =
            directory
                .find(claim.comment().authorSubject())
                .map(UserDirectory.User::username)
                .orElse("unknown");
      } catch (UserDirectory.UnavailableException e) {
        String detail = e.getMessage();
        return Outcome.transientError(
            "Keycloak unavailable" + (detail == null || detail.isBlank() ? "" : ": " + detail));
      }
      commentInfo =
          new NotificationChannel.CommentInfo(claim.comment().id(), author, claim.comment().body());
    }
    String url =
        NotificationChannel.buildUrl(
            publicUrl.orElse(null),
            claim.project().name(),
            claim.build().branch(),
            claim.build().id());
    NotificationChannel.Message message =
        new NotificationChannel.Message(
            new NotificationChannel.Recipient(user.id(), user.username(), user.email()),
            claim.event(),
            claim.project(),
            claim.build(),
            commentInfo,
            claim.reason(),
            url);
    try {
      channel.send(message);
      return Outcome.delivered();
    } catch (NotificationChannel.DeliveryException e) {
      return e.isPermanent()
          ? Outcome.permanentError(e.getMessage())
          : Outcome.transientError(e.getMessage());
    } catch (RuntimeException e) {
      String detail = e.getMessage();
      return Outcome.transientError(
          e.getClass().getSimpleName() + (detail == null || detail.isBlank() ? "" : ": " + detail));
    }
  }

  private static void record(Long id, Outcome outcome, Instant now) {
    NotificationDelivery d = NotificationDelivery.findById(id);
    if (d == null || d.status != NotificationDelivery.Status.PENDING) {
      return;
    }
    d.lastAttemptAt = now;
    d.error = outcome.error() == null ? null : AuditContext.clean(outcome.error(), 500);
    switch (outcome.kind()) {
      case DELIVERED -> {
        d.attempts++;
        d.status = NotificationDelivery.Status.DELIVERED;
        d.nextAttemptAt = null;
        d.error = null;
      }
      case SKIPPED -> {
        d.status = NotificationDelivery.Status.SKIPPED;
        d.nextAttemptAt = null;
      }
      case PERMANENT_ERROR -> {
        d.attempts++;
        d.status = NotificationDelivery.Status.FAILED;
        d.nextAttemptAt = null;
      }
      case TRANSIENT_ERROR -> {
        d.attempts++;
        if (d.attempts >= MAX_ATTEMPTS) {
          d.status = NotificationDelivery.Status.FAILED;
          d.nextAttemptAt = null;
        } else {
          d.nextAttemptAt = now.plus(backoff(d.attempts));
        }
      }
    }
  }

  /** 30 s, 2 min, 8 min, 32 min. */
  static Duration backoff(int attempts) {
    return FIRST_RETRY.multipliedBy(1L << (2 * (attempts - 1)));
  }

  /** Removes finished deliveries older than {@link #KEEP}; builds take theirs with them. */
  int purge(Instant now) {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            (int)
                NotificationDelivery.delete(
                    "status <> ?1 and createdAt < ?2",
                    NotificationDelivery.Status.PENDING,
                    now.minus(KEEP)));
  }
}
