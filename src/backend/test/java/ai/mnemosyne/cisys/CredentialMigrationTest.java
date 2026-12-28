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
    String projectSecretValue = "proj-secret-" + UUID.randomUUID();
    byte[] oldProjectSecret =
        CredentialCipherTest.legacyV2(
            TestMasterKey.FILE, projectSecretValue, ProjectSecret.context(projectId, "API_KEY"));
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
              ProjectSecret ps = new ProjectSecret();
              ps.projectId = projectId;
              ps.name = "API_KEY";
              ps.value = oldProjectSecret;
              ps.updatedAt = Instant.now();
              ps.persist();
              return hook.id;
            });

    assertEquals(3, migration.migrate());

    byte[] newToken =
        QuarkusTransaction.requiringNew().call(() -> Team.<Team>findById(teamId).tokenSecret);
    byte[] newSecret =
        QuarkusTransaction.requiringNew()
            .call(() -> ProjectWebhook.<ProjectWebhook>findById(hookId).encryptedSecret);
    byte[] newProjectSecret =
        QuarkusTransaction.requiringNew()
            .call(() ->
                ProjectSecret.<ProjectSecret>find(
                        "projectId = ?1 and name = ?2", projectId, "API_KEY")
                    .firstResult()
                    .value);
    assertEquals(CredentialCipher.VERSION, newToken[0]);
    assertEquals(CredentialCipher.VERSION, newSecret[0]);
    assertEquals(CredentialCipher.VERSION, newProjectSecret[0]);
    assertEquals(token, cipher.decrypt(newToken, teamId));
    assertEquals(secret, cipher.decrypt(newSecret, projectId));
    assertEquals(
        projectSecretValue,
        cipher.decrypt(newProjectSecret, ProjectSecret.context(projectId, "API_KEY")));
    assertFalse(CredentialCipher.isLegacy(newToken));
    assertFalse(cipher.needsReencryption(newToken));
    assertFalse(cipher.needsReencryption(newProjectSecret));

    assertEquals(0, migration.migrate());
    assertArrayEquals(
        newToken,
        QuarkusTransaction.requiringNew().call(() -> Team.<Team>findById(teamId).tokenSecret));
  }

  @Test
  void concurrentUpdateIsSkippedWithoutOverwriting() throws GeneralSecurityException {
    Long teamId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Team team = new Team();
              team.name = "cas-team-" + UUID.randomUUID();
              team.ownerSubject = "lead-id";
              team.createdAt = Instant.now();
              team.tokenSecret = CredentialCipherTest.legacy("old-token", 1L);
              team.persistAndFlush();
              return team.id;
            });
    byte[] oldToken = CredentialCipherTest.legacy("old-token", teamId);
    QuarkusTransaction.requiringNew()
        .run(() -> Team.update("tokenSecret = ?1 where id = ?2", oldToken, teamId));

    byte[] concurrentToken = cipher.encrypt("concurrent-newer-token", teamId);
    migration.beforeUpdate(() -> {
      migration.beforeUpdate(null);
      QuarkusTransaction.requiringNew()
          .run(() -> Team.update("tokenSecret = ?1 where id = ?2", concurrentToken, teamId));
    });
    try {
      assertEquals(0, migration.migrate());
    } finally {
      migration.beforeUpdate(null);
    }
    byte[] stored =
        QuarkusTransaction.requiringNew().call(() -> Team.<Team>findById(teamId).tokenSecret);
    assertArrayEquals(concurrentToken, stored);
    assertEquals("concurrent-newer-token", cipher.decrypt(stored, teamId));
  }
}
