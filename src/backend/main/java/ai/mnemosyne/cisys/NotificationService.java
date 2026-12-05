/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Discovers {@link NotificationChannel} CDI beans and writes {@link NotificationDelivery} outbox
 * rows inside the caller's transaction for opted-in users.
 */
@ApplicationScoped
public class NotificationService {
  /** Reason stored when a build failed because the server restarted while it was running. */
  static final String SERVER_RESTART = "server_restart";

  @Inject Instance<NotificationChannel> channels;

  /** Queues deliveries for a finished build; see {@link #enqueueBuildFinished(Long, String)}. */
  void enqueueBuildFinished(Long buildId) {
    enqueueBuildFinished(buildId, null);
  }

  /**
   * Queues deliveries for a finished build inside the transaction that saves the result. The
   * requester of a manual build is notified when they opted into {@code myBuilds}; every direct or
   * team member of the project who opted into {@code otherBuilds} is notified about the build,
   * whatever its trigger, except the requester of a manual build. Cancelled and unfinished builds
   * queue nothing.
   */
  void enqueueBuildFinished(Long buildId, String reason) {
    Build build = buildId == null ? null : Build.findById(buildId);
    if (build == null
        || build.projectId == null
        || (build.status != Build.Status.PASSED && build.status != Build.Status.FAILED)) {
      return;
    }
    NotificationDelivery.Event event =
        build.status == Build.Status.PASSED
            ? NotificationDelivery.Event.BUILD_PASSED
            : NotificationDelivery.Event.BUILD_FAILED;
    Instant now = Instant.now();
    for (NotificationChannel channel : channels) {
      if (!safeIsConfigured(channel)) {
        continue;
      }
      String channelId = channel.id();
      enqueueMyBuild(build, channelId, event, reason, now);
      enqueueOtherBuilds(build, channelId, event, reason, now);
    }
  }

  /** The requester's own manual build, when they opted into {@code myBuilds} on the channel. */
  private static void enqueueMyBuild(
      Build build, String channelId, NotificationDelivery.Event event, String reason, Instant now) {
    if (build.trigger != Build.Trigger.MANUAL
        || build.requestedBy == null
        || build.requestedBy.isBlank()
        || !NotificationPreference.wantsMyBuilds(build.requestedBy, channelId)) {
      return;
    }
    enqueue(channelId, build.requestedBy, event, build, null, reason, now);
  }

  /**
   * One delivery per opted-in direct or team member of the project, read in one query. The
   * requester of a manual build is left out; automatic builds have no meaningful requester to
   * compare against. No user directory call is made here.
   */
  private static void enqueueOtherBuilds(
      Build build, String channelId, NotificationDelivery.Event event, String reason, Instant now) {
    String requester = build.trigger == Build.Trigger.MANUAL ? build.requestedBy : null;
    List<String> recipients =
        NotificationPreference.getEntityManager()
            .createNativeQuery(
                "select distinct np.subject from notificationpreference np"
                    + " join project p on p.id = ?2"
                    + " left join projectmember pm"
                    + " on pm.projectid = p.id and pm.subject = np.subject"
                    + " left join teammember tm"
                    + " on tm.teamid = p.teamid and tm.subject = np.subject"
                    + " where np.channel = ?1 and np.otherbuilds = true"
                    + " and (pm.id is not null or tm.id is not null)"
                    + " and (cast(?3 as varchar) is null or np.subject <> ?3)",
                String.class)
            .setParameter(1, channelId)
            .setParameter(2, build.projectId)
            .setParameter(3, requester)
            .getResultList();
    for (String recipient : recipients) {
      enqueue(channelId, recipient, event, build, null, reason, now);
    }
  }

  /** Writes one pending delivery row in the caller's transaction. */
  private static void enqueue(
      String channelId,
      String recipient,
      NotificationDelivery.Event event,
      Build build,
      Long commentId,
      String reason,
      Instant now) {
    NotificationDelivery delivery = new NotificationDelivery();
    delivery.channel = channelId;
    delivery.recipientSubject = recipient;
    delivery.event = event;
    delivery.projectId = build.projectId;
    delivery.buildId = build.id;
    delivery.commentId = commentId;
    delivery.reason = reason;
    delivery.status = NotificationDelivery.Status.PENDING;
    delivery.attempts = 0;
    delivery.nextAttemptAt = now;
    delivery.createdAt = now;
    delivery.persist();
  }

  /**
   * Queues deliveries for a new build comment inside the caller's transaction. Notifies the build's
   * manual requester and previous commenters on the same build (never the comment's own author),
   * only for configured channels where each recipient opted into build-comment notifications.
   */
  void enqueueBuildComment(Long commentId) {
    BuildComment comment = commentId == null ? null : BuildComment.findById(commentId);
    if (comment == null || comment.buildId == null) {
      return;
    }
    Build build = Build.findById(comment.buildId);
    if (build == null || build.projectId == null) {
      return;
    }
    Set<String> recipients = new LinkedHashSet<>();
    if (build.trigger == Build.Trigger.MANUAL
        && build.requestedBy != null
        && !build.requestedBy.isBlank()) {
      recipients.add(build.requestedBy);
    }
    List<String> commenters =
        BuildComment.getEntityManager()
            .createQuery(
                "select distinct c.authorSubject from BuildComment c where c.buildId = ?1",
                String.class)
            .setParameter(1, build.id)
            .getResultList();
    for (String subject : commenters) {
      if (subject != null && !subject.isBlank()) {
        recipients.add(subject);
      }
    }
    recipients.remove(comment.authorSubject);
    if (recipients.isEmpty()) {
      return;
    }
    Instant now = Instant.now();
    for (NotificationChannel channel : channels) {
      if (!safeIsConfigured(channel)) {
        continue;
      }
      String channelId = channel.id();
      for (String recipient : recipients) {
        if (!NotificationPreference.wantsBuildComments(recipient, channelId)) {
          continue;
        }
        NotificationDelivery delivery = new NotificationDelivery();
        delivery.channel = channelId;
        delivery.recipientSubject = recipient;
        delivery.event = NotificationDelivery.Event.BUILD_COMMENT;
        delivery.projectId = build.projectId;
        delivery.buildId = build.id;
        delivery.commentId = comment.id;
        delivery.status = NotificationDelivery.Status.PENDING;
        delivery.attempts = 0;
        delivery.nextAttemptAt = now;
        delivery.createdAt = now;
        delivery.persist();
      }
    }
  }

  /** Returns the channel with {@code channelId}, or null if no bean registers it. */
  NotificationChannel channel(String channelId) {
    if (channelId == null || channelId.isBlank()) {
      return null;
    }
    for (NotificationChannel channel : channels) {
      if (channelId.equals(channel.id())) {
        return channel;
      }
    }
    return null;
  }

  /** Whether the named channel exists and reports itself configured. */
  boolean isChannelConfigured(String channelId) {
    NotificationChannel channel = channel(channelId);
    return channel != null && safeIsConfigured(channel);
  }

  /** Guards callers against a broken channel bean during event enqueue or dispatch. */
  static boolean safeIsConfigured(NotificationChannel channel) {
    try {
      return channel.isConfigured();
    } catch (RuntimeException e) {
      Log.warnf(e, "Notification channel %s failed its configuration check", channel.id());
      return false;
    }
  }
}
