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
import java.time.Instant;

/**
 * Per-user notification preferences for one delivery channel, keyed by Keycloak subject and channel
 * identifier. Missing rows mean every preference is off.
 */
@Entity
public class NotificationPreference extends PanacheEntity {
  @Column(nullable = false, length = 255)
  public String subject;

  @Column(nullable = false, length = 32)
  public String channel;

  /** Whether to notify this user when one of their manual builds passes or fails. */
  @Column(nullable = false)
  public boolean myBuilds;

  /** Whether to notify this user when they comment on a build they started or commented on. */
  @Column(nullable = false)
  public boolean buildComments;

  /** Whether to notify this user when any other build in one of their projects passes or fails. */
  @Column(nullable = false)
  public boolean otherBuilds;

  @Column(nullable = false)
  public Instant updatedAt = Instant.now();

  /** The stored preference for {@code subject} and {@code channel}, or null when never saved. */
  static NotificationPreference findFor(String subject, String channel) {
    if (subject == null || subject.isBlank() || channel == null || channel.isBlank()) {
      return null;
    }
    return find("subject = ?1 and channel = ?2", subject, channel).firstResult();
  }

  /** Whether {@code subject} opted into manual-build notifications on {@code channel}. */
  static boolean wantsMyBuilds(String subject, String channel) {
    if (subject == null || subject.isBlank() || channel == null || channel.isBlank()) {
      return false;
    }
    return count("subject = ?1 and channel = ?2 and myBuilds = true", subject, channel) > 0;
  }

  /** Whether {@code subject} opted into build-comment notifications on {@code channel}. */
  static boolean wantsBuildComments(String subject, String channel) {
    if (subject == null || subject.isBlank() || channel == null || channel.isBlank()) {
      return false;
    }
    return count("subject = ?1 and channel = ?2 and buildComments = true", subject, channel) > 0;
  }

  /** Whether {@code subject} opted into notifications for other builds in their projects. */
  static boolean wantsOtherBuilds(String subject, String channel) {
    if (subject == null || subject.isBlank() || channel == null || channel.isBlank()) {
      return false;
    }
    return count("subject = ?1 and channel = ?2 and otherBuilds = true", subject, channel) > 0;
  }
}
