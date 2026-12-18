/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.function.Function;
import org.jboss.logging.Logger;

/**
 * Re-encrypts team tokens, webhook secrets and project secrets written with the legacy {@code
 * CISYS_SECRET_KEY} (v1), the unkeyed v2 format, or a retired master key into format version 3
 * under the active master key at startup. Plaintexts stay unchanged. Concurrent updates detected by
 * the CAS update are skipped silently.
 */
@ApplicationScoped
public class CredentialMigration {
  private static final Logger LOG = Logger.getLogger(CredentialMigration.class);
  private static final int BATCH_SIZE = 100;
  private static final int MIN_V3_BYTES =
      1
          + CredentialCipher.KEY_ID_BYTES
          + CredentialCipher.NONCE_BYTES
          + CredentialCipher.TAG_BITS / 8;

  @Inject CredentialCipher cipher;
  @Inject EntityManager em;

  private Runnable beforeUpdate = () -> {};

  /** Registers a hook run between re-encryption and CAS update (for concurrency tests). */
  void beforeUpdate(Runnable hook) {
    this.beforeUpdate = hook == null ? () -> {} : hook;
  }

  void onStart(@Observes StartupEvent event) {
    migrate();
  }

  /** Returns the number of values re-encrypted. */
  int migrate() {
    byte[] activeKeyId;
    try {
      cipher.checkKey();
      activeKeyId = cipher.activeKeyId();
    } catch (CredentialCipher.CredentialException e) {
      long pending = countPendingWithoutActiveKey();
      if (pending > 0) {
        LOG.warnf("%d stored credentials need the master key file to be re-encrypted", pending);
      }
      return 0;
    }

    Result total =
        migrateRows(
                "select id, tokensecret, id from team where id > ?1 and tokensecret is not null"
                    + needsUpgradeClause("tokensecret"),
                "update Team set tokenSecret = ?1 where id = ?2 and tokenSecret = ?3",
                activeKeyId,
                row -> ((Number) row[2]).toString())
            .plus(
                migrateRows(
                    "select id, encryptedsecret, projectid from projectwebhook"
                        + " where id > ?1 and encryptedsecret is not null"
                        + needsUpgradeClause("encryptedsecret"),
                    "update ProjectWebhook set encryptedSecret = ?1 where id = ?2"
                        + " and encryptedSecret = ?3",
                    activeKeyId,
                    row -> ((Number) row[2]).toString()))
            .plus(
                migrateRows(
                    "select id, value, projectid, name from projectsecret"
                        + " where id > ?1 and value is not null"
                        + needsUpgradeClause("value"),
                    "update ProjectSecret set value = ?1 where id = ?2 and value = ?3",
                    activeKeyId,
                    row -> ProjectSecret.context(((Number) row[2]).longValue(), (String) row[3])));

    if (total.done() > 0) {
      LOG.infof("Re-encrypted %d stored credentials with the active master key", total.done());
    }
    if (total.missingLegacy() > 0) {
      LOG.warnf(
          "%d stored credentials need CISYS_SECRET_KEY to be re-encrypted", total.missingLegacy());
    }
    if (total.failed() > 0) {
      LOG.warnf(
          "%d stored credentials could not be re-encrypted; check the configured keys",
          total.failed());
    }
    return total.done();
  }

  private static String needsUpgradeClause(String column) {
    return " and (octet_length("
        + column
        + ") < "
        + MIN_V3_BYTES
        + " or get_byte("
        + column
        + ", 0) <> "
        + CredentialCipher.VERSION
        + " or substring("
        + column
        + " from 2 for "
        + CredentialCipher.KEY_ID_BYTES
        + ") <> ?2) order by id limit "
        + BATCH_SIZE;
  }

  private record Result(int done, int missingLegacy, int failed) {
    Result plus(Result other) {
      return new Result(
          done + other.done, missingLegacy + other.missingLegacy, failed + other.failed);
    }
  }

  @SuppressWarnings("unchecked")
  private Result migrateRows(
      String selectSql,
      String updateHql,
      byte[] activeKeyId,
      Function<Object[], String> contextFn) {
    int done = 0;
    int missingLegacy = 0;
    int failed = 0;
    long lastId = 0;
    while (true) {
      long cursor = lastId;
      List<Object[]> batch =
          QuarkusTransaction.requiringNew()
              .call(() ->
                  em.createNativeQuery(selectSql)
                      .setParameter(1, cursor)
                      .setParameter(2, activeKeyId)
                      .getResultList());
      if (batch.isEmpty()) {
        break;
      }
      for (Object[] row : batch) {
        long id = ((Number) row[0]).longValue();
        lastId = id;
        byte[] stored = (byte[]) row[1];
        if (!cipher.needsReencryption(stored)) {
          continue;
        }
        if (CredentialCipher.isLegacy(stored) && !cipher.hasLegacyKey()) {
          missingLegacy++;
          continue;
        }
        byte[] next;
        try {
          next = cipher.reencrypt(stored, contextFn.apply(row));
        } catch (CredentialCipher.CredentialException e) {
          failed++;
          continue;
        }
        beforeUpdate.run();
        done +=
            QuarkusTransaction.requiringNew()
                .call(() ->
                    em.createQuery(updateHql)
                        .setParameter(1, next)
                        .setParameter(2, id)
                        .setParameter(3, stored)
                        .executeUpdate());
      }
      if (batch.size() < BATCH_SIZE) {
        break;
      }
    }
    return new Result(done, missingLegacy, failed);
  }

  private long countPendingWithoutActiveKey() {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            Team.count("tokenSecret is not null") + ProjectWebhook.count() + ProjectSecret.count());
  }
}
