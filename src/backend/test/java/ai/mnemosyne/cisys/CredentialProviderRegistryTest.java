/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class CredentialProviderRegistryTest {
  static final class StubEnvProvider implements CredentialProvider {
    @Override
    public String scheme() {
      return EnvCredentialProvider.SCHEME;
    }

    @Override
    public boolean isConfigured() {
      return true;
    }

    @Override
    public boolean supports(String reference) {
      return reference != null && reference.startsWith("CISYS_GIT_");
    }

    @Override
    public SecretValue resolve(CredentialContext context) {
      return SecretValue.of("stub-" + context.reference());
    }
  }

  static final class StubCustomProvider implements CredentialProvider {
    private final boolean configured;

    StubCustomProvider(boolean configured) {
      this.configured = configured;
    }

    @Override
    public String scheme() {
      return "vault";
    }

    @Override
    public boolean isConfigured() {
      return configured;
    }

    @Override
    public boolean supports(String reference) {
      return reference != null && reference.startsWith("vault:");
    }

    @Override
    public SecretValue resolve(CredentialContext context) {
      return SecretValue.of("vault-secret-for-" + context.reference());
    }
  }

  @Test
  void selectsFirstSupportingProviderByScheme() {
    ProjectCredentials credentials =
        new ProjectCredentials(
            List.of(
                new StubEnvProvider(), new EnvCredentialProvider(), new StubCustomProvider(true)));

    Project envProject = new Project();
    envProject.id = 1L;
    envProject.repositoryUrl = "https://github.com/org/repo";
    envProject.privateRepository = true;
    envProject.credentialRef = "CISYS_GIT_DEMO";

    assertTrue(credentials.configured(envProject));
    assertEquals(StubEnvProvider.class, credentials.providerFor("CISYS_GIT_DEMO").getClass());
    try (SecretValue resolved = credentials.token(envProject)) {
      assertNotNull(resolved);
      assertTrue(resolved.contentEquals("stub-CISYS_GIT_DEMO"));
    }

    Project vaultProject = new Project();
    vaultProject.id = 2L;
    vaultProject.repositoryUrl = "https://github.com/org/vault-repo";
    vaultProject.privateRepository = true;
    vaultProject.credentialRef = "vault:kv/cisys/repo#token";

    assertTrue(credentials.configured(vaultProject));
    assertEquals(
        StubCustomProvider.class, credentials.providerFor(vaultProject.credentialRef).getClass());
    try (SecretValue resolved = credentials.token(vaultProject)) {
      assertNotNull(resolved);
      assertTrue(resolved.contentEquals("vault-secret-for-vault:kv/cisys/repo#token"));
    }
  }

  @Test
  void unconfiguredProviderReportsUnconfiguredAndUnknownSchemeFailsClosed() {
    ProjectCredentials credentials =
        new ProjectCredentials(List.of(new EnvCredentialProvider(), new StubCustomProvider(false)));

    Project vaultProject = new Project();
    vaultProject.id = 3L;
    vaultProject.repositoryUrl = "https://github.com/org/repo";
    vaultProject.privateRepository = true;
    vaultProject.credentialRef = "vault:kv/cisys/repo#token";

    assertFalse(credentials.configured(vaultProject));

    Project unknownProject = new Project();
    unknownProject.id = 4L;
    unknownProject.repositoryUrl = "https://github.com/org/other";
    unknownProject.privateRepository = true;
    unknownProject.credentialRef = "unknown:foo";

    assertFalse(credentials.configured(unknownProject));
    assertThrows(IllegalStateException.class, () -> credentials.token(unknownProject));
  }

  @Test
  void envProviderReadsEnvironmentFromSurefireAndRejectsMissing() {
    EnvCredentialProvider env = new EnvCredentialProvider();
    assertTrue(env.supports("CISYS_GIT_TOKEN"));
    assertFalse(env.supports("OTHER_VAR"));
    assertThrows(
        IllegalStateException.class,
        () -> env.resolve(new CredentialContext(null, "CISYS_GIT_DEFINITELY_UNSET_12345", null)));
  }
}
