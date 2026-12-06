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
import java.util.List;

/**
 * A value a workflow reads with {@code secret: NAME}, encrypted with {@link CredentialCipher} and
 * bound to the project and name. The value is never returned by the API.
 */
@Entity
public class ProjectSecret extends PanacheEntity {
  @Column(nullable = false)
  public Long projectId;

  @Column(nullable = false, length = 100)
  public String name;

  @Column(nullable = false, columnDefinition = "bytea")
  public byte[] value;

  @Column(nullable = false)
  public Instant updatedAt;

  /** The context the value is encrypted for. */
  static String context(Long projectId, String name) {
    return "project-secret:" + projectId + ":" + name;
  }

  /** The project's secrets, by name. */
  public static List<ProjectSecret> of(Long projectId) {
    return list("projectId = ?1 order by name", projectId);
  }
}
