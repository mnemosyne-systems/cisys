/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.hibernate.orm.panache.PanacheEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import java.time.Instant;

/** A trusted remote builder that claims REMOTE builds. */
@Entity
public class Builder extends PanacheEntity {
  /** Lifecycle of a builder: newly created, healthy, missing, draining, or permanently revoked. */
  public enum Status {
    PENDING,
    ONLINE,
    OFFLINE,
    DRAINING,
    REVOKED
  }

  @Column(nullable = false, length = 100, unique = true)
  public String name;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  public Status status = Status.PENDING;

  /** SHA-256 hex of the bearer credential; null until enrolment and after revocation. */
  @Column(length = 64)
  public String credentialHash;

  @Column(length = 50)
  public String version;

  @Column(nullable = false)
  public int slots = 1;

  public Instant lastSeenAt;

  @Column(nullable = false)
  public Instant createdAt;

  public Instant revokedAt;

  /** The process session that currently owns this builder, if any. */
  @Column(length = 64)
  public String activeSession;

  /** Last heartbeat of {@link #activeSession}; null when no session is active. */
  public Instant sessionHeartbeatAt;
}
