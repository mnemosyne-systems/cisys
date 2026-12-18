/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.regex.Pattern;

/** Resolves environment-variable credential references matching {@code CISYS_GIT_*}. */
@ApplicationScoped
public class EnvCredentialProvider implements CredentialProvider {
  static final String SCHEME = "env";
  static final Pattern PATTERN = Pattern.compile("CISYS_GIT_[A-Z0-9_]{1,80}");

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
    return reference != null && PATTERN.matcher(reference).matches();
  }

  @Override
  public SecretValue resolve(CredentialContext context) {
    String reference = context == null ? null : context.reference();
    if (reference == null) {
      return null;
    }
    if (ProjectCredentials.isStoredSecret(reference)) {
      throw new IllegalStateException("The team changed since the build was queued");
    }
    String token = System.getenv(reference);
    if (token == null || token.isBlank()) {
      throw new IllegalStateException("Missing Git credential");
    }
    return SecretValue.of(token);
  }
}
