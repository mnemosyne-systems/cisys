/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Resolves encrypted team Git tokens stored in {@link Team#tokenSecret}. */
@ApplicationScoped
public class TeamSecretCredentialProvider implements CredentialProvider {
  static final String SCHEME = "team-secret";

  @Inject CredentialCipher cipher;

  @Override
  public String scheme() {
    return SCHEME;
  }

  @Override
  public boolean isConfigured() {
    return true;
  }

  @Override
  public boolean supports(String reference) {
    return ProjectCredentials.isStoredSecret(reference);
  }

  @Override
  public SecretValue resolve(CredentialContext context) {
    Project project = context == null ? null : context.project();
    Team team =
        project == null || project.teamId == null
            ? null
            : QuarkusTransaction.joiningExisting().call(() -> Team.<Team>findById(project.teamId));
    if (team == null || team.tokenSecret == null) {
      throw new CredentialCipher.CredentialException(
          "The stored team credential cannot be decrypted");
    }
    return SecretValue.of(cipher.decrypt(team.tokenSecret, team.id));
  }
}
