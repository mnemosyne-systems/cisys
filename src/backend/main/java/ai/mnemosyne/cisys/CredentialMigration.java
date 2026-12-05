/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.util.List;
import org.jboss.logging.Logger;

/**
 * Re-encrypts team tokens and webhook secrets written with the former {@code CISYS_SECRET_KEY} with
 * the master key at startup. The plaintext is kept, so webhook receivers keep their signing secret.
 * A row changed since it was read is left alone.
 */
@ApplicationScoped
public class CredentialMigration {
  private static final Logger LOG = Logger.getLogger(CredentialMigration.class);

  @Inject CredentialCipher cipher;
  @Inject EntityManager em;

  void onStart(@Observes StartupEvent event) {
    migrate();
  }

  /** Returns the number of values re-encrypted. */
  int migrate() {
    List<Object[]> tokens =
        legacy("select t.id, t.tokenSecret, t.id from Team t where t.tokenSecret is not null");
    List<Object[]> webhooks =
        legacy("select w.id, w.encryptedSecret, w.projectId from ProjectWebhook w");
    int total = tokens.size() + webhooks.size();
    if (total == 0) {
      return 0;
    }
    if (!cipher.hasLegacyKey()) {
      LOG.warnf("%d stored credentials need CISYS_SECRET_KEY to be re-encrypted", total);
      return 0;
    }
    try {
      cipher.checkKey();
    } catch (CredentialCipher.CredentialException e) {
      LOG.warnf("%d stored credentials need the master key file to be re-encrypted", total);
      return 0;
    }
    int done =
        update(tokens, "update Team set tokenSecret = ?1 where id = ?2 and tokenSecret = ?3")
            + update(
                webhooks,
                "update ProjectWebhook set encryptedSecret = ?1 where id = ?2"
                    + " and encryptedSecret = ?3");
    if (done > 0) {
      LOG.infof("Re-encrypted %d stored credentials with the master key", done);
    }
    if (done < total) {
      LOG.warnf(
          "%d stored credentials could not be re-encrypted; check CISYS_SECRET_KEY", total - done);
    }
    return done;
  }

  private List<Object[]> legacy(String query) {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            em.createQuery(query, Object[].class).getResultList().stream()
                .filter(row -> CredentialCipher.isLegacy((byte[]) row[1]))
                .toList());
  }

  /** Each row is {@code [id, stored value, associated id]}. */
  private int update(List<Object[]> rows, String statement) {
    int done = 0;
    for (Object[] row : rows) {
      byte[] stored = (byte[]) row[1];
      byte[] next;
      try {
        next = cipher.reencrypt(stored, (Long) row[2]);
      } catch (CredentialCipher.CredentialException e) {
        continue;
      }
      done +=
          QuarkusTransaction.requiringNew()
              .call(() ->
                  em.createQuery(statement)
                      .setParameter(1, next)
                      .setParameter(2, row[0])
                      .setParameter(3, stored)
                      .executeUpdate());
    }
    return done;
  }
}
