/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
@TestProfile(LegacySecretKeyProfile.class)
class CredentialMigrationTest {
  @Inject CredentialCipher cipher;
  @Inject CredentialMigration migration;

  @Test
  void reencryptsTokensAndWebhookSecretsKeepingThePlaintext() throws GeneralSecurityException {
    String token = "ghp_legacy-" + UUID.randomUUID();
    String secret = WebhookService.newSecret();
    Long teamId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Team team = new Team();
              team.name = "legacy-team-" + UUID.randomUUID();
              team.ownerSubject = "lead-id";
              team.createdAt = Instant.now();
              team.persistAndFlush();
              return team.id;
            });
    Long projectId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project project = new Project();
              project.name = "legacy-" + UUID.randomUUID();
              project.repositoryUrl =
                  "https://github.com/octocat/legacy-" + UUID.randomUUID() + ".git";
              project.ownerSubject = "lead-id";
              project.persist();
              return project.id;
            });
    byte[] oldToken = CredentialCipherTest.legacy(token, teamId);
    byte[] oldSecret = CredentialCipherTest.legacy(secret, projectId);
    Long hookId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Team.update("tokenSecret = ?1 where id = ?2", oldToken, teamId);
              ProjectWebhook hook = new ProjectWebhook();
              hook.projectId = projectId;
              hook.url = "https://hooks.example.com/legacy";
              hook.encryptedSecret = oldSecret;
              hook.onFinished = true;
              hook.createdAt = Instant.now();
              hook.persist();
              return hook.id;
            });

    assertEquals(2, migration.migrate());

    byte[] newToken =
        QuarkusTransaction.requiringNew().call(() -> Team.<Team>findById(teamId).tokenSecret);
    byte[] newSecret =
        QuarkusTransaction.requiringNew()
            .call(() -> ProjectWebhook.<ProjectWebhook>findById(hookId).encryptedSecret);
    assertEquals(CredentialCipher.VERSION, newToken[0]);
    assertEquals(CredentialCipher.VERSION, newSecret[0]);
    assertEquals(token, cipher.decrypt(newToken, teamId));
    assertEquals(secret, cipher.decrypt(newSecret, projectId));
    assertFalse(CredentialCipher.isLegacy(newToken));

    assertEquals(0, migration.migrate());
    assertArrayEquals(
        newToken,
        QuarkusTransaction.requiringNew().call(() -> Team.<Team>findById(teamId).tokenSecret));
  }
}
