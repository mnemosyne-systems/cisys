/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

/**
 * Service Provider Interface for resolving repository credentials. Implementations are CDI beans
 * discovered through {@code Instance<CredentialProvider>}.
 */
public interface CredentialProvider {
  /**
   * Stable lowercase scheme identifier, such as {@code env}, {@code team-secret} or {@code vault}.
   */
  String scheme();

  /** Whether this provider has the deployment configuration required to resolve credentials. */
  boolean isConfigured();

  /** Whether this provider handles {@code reference}. */
  boolean supports(String reference);

  /** Resolves the secret for {@code context}, or returns {@code null} when none is present. */
  SecretValue resolve(CredentialContext context);
}
