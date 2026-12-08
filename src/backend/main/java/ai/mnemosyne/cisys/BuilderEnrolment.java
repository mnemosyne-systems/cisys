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
import java.time.Instant;

/** A single-use token that exchanges for a builder credential. Only the SHA-256 hash is stored. */
@Entity
public class BuilderEnrolment extends PanacheEntity {
  @Column(nullable = false)
  public Long builderId;

  @Column(nullable = false, length = 64)
  public String tokenHash;

  @Column(nullable = false)
  public Instant expiresAt;

  public Instant usedAt;

  @Column(nullable = false)
  public Instant createdAt;
}
