/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProjectCredentialsTest {
  /** Substitutes environment and team lookups so the resolution order is observable. */
  static class Fake extends ProjectCredentials {
    final Map<String, String> environment;
    final Map<Long, String> secrets;
    final Map<Long, Team> teams = new HashMap<>();
    final List<String> calls;

    Fake() {
      this(new HashMap<>(), new HashMap<>(), new ArrayList<>());
    }

    private Fake(Map<String, String> environment, Map<Long, String> secrets, List<String> calls) {
      super(
          List.of(
              new CredentialProvider() {
                @Override
                public String scheme() {
                  return TeamSecretCredentialProvider.SCHEME;
                }

                @Override
                public boolean isConfigured() {
                  return true;
                }

                @Override
                public boolean supports(String reference) {
                  return isStoredSecret(reference);
                }

                @Override
                public SecretValue resolve(CredentialContext context) {
                  calls.add("secret");
                  String token = secrets.get(context.project().teamId);
                  if (token == null) {
                    throw new CredentialCipher.CredentialException(
                        "The stored team credential is missing");
                  }
                  return SecretValue.of(token);
                }
              },
              new CredentialProvider() {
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
                  return reference != null
                      && EnvCredentialProvider.PATTERN.matcher(reference).matches();
                }

                @Override
                public SecretValue resolve(CredentialContext context) {
                  String reference = context.reference();
                  calls.add("env:" + reference);
                  String token = environment.get(reference);
                  if (token == null) {
                    throw new IllegalStateException("Missing Git credential");
                  }
                  return SecretValue.of(token);
                }
              }));
      this.environment = environment;
      this.secrets = secrets;
      this.calls = calls;
    }

    @Override
    protected Team team(Project project) {
      return project == null || project.teamId == null ? null : teams.get(project.teamId);
    }
  }

  private static Project project(boolean privateRepository, String credentialRef, String secret) {
    Project p = new Project();
    p.id = 1L;
    p.repositoryUrl = "https://github.com/example/repository";
    p.privateRepository = privateRepository;
    p.credentialRef = credentialRef;
    if (secret != null) {
      p.teamId = 7L;
    }
    return p;
  }

  private static Fake credentialsWithTeam(Project project) {
    Fake credentials = new Fake();
    if (project.teamId != null) {
      Team team = new Team();
      team.id = project.teamId;
      team.tokenSecret = new byte[] {1};
      credentials.teams.put(team.id, team);
    }
    return credentials;
  }

  @Test
  void teamSecretWinsOverTheEnvironmentReference() {
    Project p = project(true, "CISYS_GIT_ENV", "stored");
    Fake credentials = credentialsWithTeam(p);
    credentials.secrets.put(7L, "stored-token");
    credentials.environment.put("CISYS_GIT_ENV", "env-token");

    assertToken("stored-token", credentials.token(p));
    assertEquals(List.of("secret"), credentials.calls);
  }

  @Test
  void environmentReferenceIsUsedWithoutATeamSecret() {
    Project p = project(true, "CISYS_GIT_ENV", null);
    Fake credentials = credentialsWithTeam(p);
    credentials.environment.put("CISYS_GIT_ENV", "env-token");

    assertToken("env-token", credentials.token(p));
  }

  @Test
  void administratorReferenceWinsOverTheTeamSecret() {
    Project p = project(true, "CISYS_GIT_ENV", "stored");
    Fake credentials = credentialsWithTeam(p);
    credentials.secrets.put(7L, "stored-token");
    credentials.environment.put("CISYS_GIT_ADMIN", "admin-token");

    assertToken("admin-token", credentials.token(p, "CISYS_GIT_ADMIN"));
    assertEquals(List.of("env:CISYS_GIT_ADMIN"), credentials.calls);
  }

  @Test
  void aClearedTeamSecretFallsBackToTheEnvironmentReference() {
    Project p = project(true, "CISYS_GIT_ENV", null);
    p.teamId = 7L;
    Fake credentials = credentialsWithTeam(p);
    credentials.teams.get(7L).tokenSecret = null;
    credentials.environment.put("CISYS_GIT_ENV", "env-token");

    assertToken("env-token", credentials.token(p, ProjectCredentials.storedSecret(7L)));
  }

  @Test
  void publicProjectsHaveNoToken() {
    Project p = project(false, "CISYS_GIT_ENV", "stored");
    Fake credentials = credentialsWithTeam(p);
    credentials.environment.put("CISYS_GIT_ENV", "env-token");

    assertNull(credentials.token(p));
    assertNull(credentials.token(p, "CISYS_GIT_ADMIN"));
    assertNull(credentials.snapshotRef(p));
  }

  @Test
  void aProjectMadePublicStopsResolvingItsTeamTokenUntilItIsPrivateAgain() {
    Project p = project(true, null, "stored");
    Fake credentials = credentialsWithTeam(p);
    credentials.secrets.put(7L, "stored-token");
    assertToken("stored-token", credentials.token(p));

    p.privateRepository = false;
    assertFalse(credentials.configured(p), "a public project has no configured credential");
    assertNull(credentials.token(p), "a public project never uses its team's token");
    assertNull(credentials.token(p, "CISYS_GIT_ADMIN"));
    assertNull(credentials.snapshotRef(p));
    assertEquals(List.of("secret"), credentials.calls, "the public project read no secret");

    p.privateRepository = true;
    assertToken("stored-token", credentials.token(p));
    assertEquals(ProjectCredentials.storedSecret(7L), credentials.snapshotRef(p));
  }

  @Test
  void snapshotUsesTheTeamSentinelAndNeverThePlaintext() {
    Project p = project(true, "CISYS_GIT_ENV", "stored");
    Fake credentials = credentialsWithTeam(p);

    assertEquals(ProjectCredentials.storedSecret(7L), credentials.snapshotRef(p));
    assertEquals("CISYS_GIT_ENV", credentials.snapshotRef(project(true, "CISYS_GIT_ENV", null)));
    assertNull(credentials.snapshotRef(project(true, null, null)));
  }

  @Test
  void aStoredTeamSecretThatCannotBeDecryptedFailsClosed() {
    Project p = project(true, "CISYS_GIT_ENV", "stored");
    Fake credentials = credentialsWithTeam(p);
    credentials.environment.put("CISYS_GIT_ENV", "env-token");

    assertThrows(CredentialCipher.CredentialException.class, () -> credentials.token(p));
    assertEquals(List.of("secret"), credentials.calls);
  }

  @Test
  void queuedTeamSecretResolutionStaysBoundToTheQueuedUrl() {
    Project p = project(true, null, "stored");
    Fake credentials = credentialsWithTeam(p);
    credentials.secrets.put(7L, "stored-token");
    Build build = new Build();
    build.trigger = Build.Trigger.MANUAL;
    build.credentialRef = ProjectCredentials.storedSecret(7L);
    build.repositoryUrl = p.repositoryUrl;

    assertToken("stored-token", credentialsRunner(credentials).tokenFor(build, p));
    p.repositoryUrl = "https://github.com/example/other-repository";
    assertThrows(
        IllegalStateException.class, () -> credentialsRunner(credentials).tokenFor(build, p));
    assertThrows(
        IllegalStateException.class,
        () -> credentials.validateBinding(p, build.credentialRef, build.repositoryUrl));
  }

  @Test
  void queuedTeamSecretFailsWhenTheProjectChangesTeams() {
    Project p = project(true, null, "stored");
    Fake credentials = credentialsWithTeam(p);
    Team other = new Team();
    other.id = 8L;
    other.tokenSecret = new byte[] {2};
    credentials.teams.put(other.id, other);
    credentials.secrets.put(7L, "team-a-token");
    credentials.secrets.put(8L, "team-b-token");
    Build build = new Build();
    build.trigger = Build.Trigger.MANUAL;
    build.credentialRef = ProjectCredentials.storedSecret(7L);
    build.repositoryUrl = p.repositoryUrl;

    p.teamId = 8L;
    IllegalStateException error =
        assertThrows(
            IllegalStateException.class, () -> credentialsRunner(credentials).tokenFor(build, p));
    assertEquals("The team changed since the build was queued", error.getMessage());
    assertThrows(
        IllegalStateException.class,
        () -> credentials.validateBinding(p, build.credentialRef, build.repositoryUrl));
    assertEquals(List.of(), credentials.calls);
  }

  @Test
  void pullRequestBuildsNeverResolveACredential() {
    BuildRunner runner = new BuildRunner();
    runner.projectCredentials = new Fake();
    Build build = new Build();
    build.trigger = Build.Trigger.PULL_REQUEST;

    assertNull(runner.tokenFor(build, project(true, "CISYS_GIT_ENV", "stored")));
  }

  @Test
  void explicitBuildReferenceWinsOverTheTeamSentinel() {
    Project p = project(true, null, "stored");
    Fake credentials = credentialsWithTeam(p);
    credentials.secrets.put(7L, "stored-token");
    credentials.environment.put("CISYS_GIT_ADMIN", "admin-token");
    Build build = new Build();
    build.trigger = Build.Trigger.MANUAL;
    build.repositoryUrl = p.repositoryUrl;
    build.credentialRef = "CISYS_GIT_ADMIN";

    assertToken("admin-token", credentialsRunner(credentials).tokenFor(build, p));
  }

  private static void assertToken(String expected, SecretValue actual) {
    try (actual) {
      org.junit.jupiter.api.Assertions.assertNotNull(actual);
      org.junit.jupiter.api.Assertions.assertTrue(actual.contentEquals(expected));
    }
  }

  private static BuildRunner credentialsRunner(ProjectCredentials credentials) {
    BuildRunner runner = new BuildRunner();
    runner.projectCredentials = credentials;
    return runner;
  }
}
