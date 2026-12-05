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

/**
 * Outbox row for one per-user notification on one external channel. Written in the same transaction
 * as the event and delivered asynchronously by {@link NotificationDispatcher}.
 */
@Entity
public class NotificationDelivery extends PanacheEntity {
  /** What happened that triggered this notification. */
  public enum Event {
    BUILD_PASSED,
    BUILD_FAILED,
    BUILD_COMMENT
  }

  /** PENDING until delivered, skipped on send-time checks, or given up as FAILED. */
  public enum Status {
    PENDING,
    DELIVERED,
    SKIPPED,
    FAILED
  }

  @Column(nullable = false, length = 32)
  public String channel;

  @Column(nullable = false, length = 255)
  public String recipientSubject;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 32)
  public Event event;

  @Column(nullable = false)
  public Long projectId;

  @Column(nullable = false)
  public Long buildId;

  /** Comment that triggered {@link Event#BUILD_COMMENT}; null for build-finished events. */
  public Long commentId;

  @Column(length = 32)
  public String reason;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 16)
  public Status status;

  @Column(nullable = false)
  public int attempts;

  /** When a pending delivery is due; also serves as the claim lease while sending. */
  public Instant nextAttemptAt;

  public Instant lastAttemptAt;

  @Column(length = 500)
  public String error;

  @Column(nullable = false)
  public Instant createdAt;
}
