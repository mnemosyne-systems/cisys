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
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Objects;

/**
 * Resolves the Git token of a project in one place through {@link CredentialProvider} beans. The
 * order is: an administrator's per-build reference, then the project's team token, then the
 * project's {@code credentialRef}. Only private projects have a token: a public project never
 * resolves its team's token.
 *
 * <p>A stored secret is fail-closed: when it exists but cannot be decrypted, resolution fails
 * instead of silently falling back to a different credential.
 */
@ApplicationScoped
public class ProjectCredentials {
  /** The prefix for a build reference bound to one team's stored token. */
  static final String STORED_SECRET_PREFIX = "@team-secret:";

  @Inject Instance<CredentialProvider> providers;

  private final List<CredentialProvider> explicitProviders;

  /** CDI constructor. */
  public ProjectCredentials() {
    this.explicitProviders = null;
  }

  /** Package-private constructor for unit tests exercising provider selection without CDI. */
  ProjectCredentials(List<CredentialProvider> providers) {
    this.explicitProviders = List.copyOf(providers);
  }

  /** True when a private project has a team token or a configured credential reference. */
  public boolean configured(Project project) {
    if (project == null || !project.privateRepository) {
      return false;
    }
    if (teamSecret(project) != null) {
      return true;
    }
    if (project.credentialRef == null) {
      return false;
    }
    CredentialProvider provider = providerFor(project.credentialRef);
    return provider != null && provider.isConfigured();
  }

  /** The reference a new build should snapshot; the token itself is never copied. */
  public String snapshotRef(Project project) {
    if (project == null || !project.privateRepository) {
      return null;
    }
    Team team = team(project);
    return team != null && team.tokenSecret != null ? storedSecret(team.id) : project.credentialRef;
  }

  /** The project's token: the stored secret first, then its credential reference. */
  public SecretValue token(Project project) {
    if (project == null || !project.privateRepository) {
      return null;
    }
    return token(project, null, project.repositoryUrl);
  }

  /**
   * The token for a build: an administrator's reference wins, then the project's team token, then
   * its credential reference. A build snapshots a team-bound reference when the secret existed at
   * submit time, so rotating the secret applies to queued builds only while the project still uses
   * that team and repository URL.
   */
  public SecretValue token(Project project, String reference) {
    return token(project, reference, project == null ? null : project.repositoryUrl);
  }

  /**
   * Validates queued binding rules without decrypting or reading external secrets. Used before
   * checking a local mirror so a team or repository change fails closed even when no remote clone
   * is needed.
   */
  void validateBinding(Project project, String reference, String buildRepositoryUrl) {
    if (project == null || !project.privateRepository) {
      return;
    }
    if (reference == null || isStoredSecret(reference)) {
      if (!Objects.equals(
          RepositoryUrls.normalize(buildRepositoryUrl),
          RepositoryUrls.normalize(project.repositoryUrl))) {
        throw new IllegalStateException("Missing Git credential");
      }
      if (isStoredSecret(reference) && !Objects.equals(storedTeamId(reference), project.teamId)) {
        throw new IllegalStateException("The team changed since the build was queued");
      }
    }
  }

  /**
   * Resolves a build credential. A null reference or the team-token sentinel means that the build
   * is asking for the project's current credential, so its queued repository URL must still be this
   * project's current repository. Explicit references are build snapshots (or administrator
   * per-build references) and are intentionally not tied to the project row.
   */
  public SecretValue token(Project project, String reference, String buildRepositoryUrl) {
    if (project == null) {
      return resolveReference(null, reference, buildRepositoryUrl);
    }
    if (!project.privateRepository) {
      return null;
    }
    if (reference == null || isStoredSecret(reference)) {
      validateBinding(project, reference, buildRepositoryUrl);
      if (teamSecret(project) != null) {
        return resolveTeamSecret(project, buildRepositoryUrl);
      }
      if (project.credentialRef != null) {
        return resolveReference(project, project.credentialRef, buildRepositoryUrl);
      }
      if (isStoredSecret(reference)) {
        // The build snapshotted a secret that has since been cleared and the project has no
        // credential reference to fall back to.
        throw new IllegalStateException("Missing Git credential");
      }
      return null;
    }
    return resolveReference(project, reference, buildRepositoryUrl);
  }

  private SecretValue resolveTeamSecret(Project project, String buildRepositoryUrl) {
    String ref = storedSecret(project.teamId);
    CredentialProvider provider = providerFor(ref);
    if (provider == null) {
      throw new IllegalStateException("Missing Git credential");
    }
    return provider.resolve(new CredentialContext(project, ref, buildRepositoryUrl));
  }

  private SecretValue resolveReference(
      Project project, String reference, String buildRepositoryUrl) {
    if (reference == null) {
      return null;
    }
    if (isStoredSecret(reference)) {
      throw new IllegalStateException("The team changed since the build was queued");
    }
    CredentialProvider provider = providerFor(reference);
    if (provider == null) {
      throw new IllegalStateException("Missing Git credential");
    }
    return provider.resolve(new CredentialContext(project, reference, buildRepositoryUrl));
  }

  /** Selects the first {@link CredentialProvider} supporting {@code reference}, or {@code null}. */
  CredentialProvider providerFor(String reference) {
    if (reference == null) {
      return null;
    }
    Iterable<CredentialProvider> candidates =
        explicitProviders != null ? explicitProviders : providers;
    if (candidates == null) {
      return null;
    }
    for (CredentialProvider candidate : candidates) {
      if (candidate.supports(reference)) {
        return candidate;
      }
    }
    return null;
  }

  /**
   * Finds the project's current team. Protected so tests can substitute a fake without a DB. The
   * lookup joins the caller's transaction or starts its own, because a build resolves its token on
   * an executor thread that has neither a transaction nor a request context.
   */
  protected Team team(Project project) {
    if (project == null || project.teamId == null) {
      return null;
    }
    return QuarkusTransaction.joiningExisting().call(() -> Team.<Team>findById(project.teamId));
  }

  private byte[] teamSecret(Project project) {
    Team team = team(project);
    return team == null ? null : team.tokenSecret;
  }

  static String storedSecret(Long teamId) {
    if (teamId == null) {
      throw new IllegalArgumentException("team id is required");
    }
    return STORED_SECRET_PREFIX + teamId;
  }

  static boolean isStoredSecret(String reference) {
    return reference != null && reference.startsWith(STORED_SECRET_PREFIX);
  }

  private static Long storedTeamId(String reference) {
    if (!isStoredSecret(reference)) {
      return null;
    }
    try {
      return Long.valueOf(reference.substring(STORED_SECRET_PREFIX.length()));
    } catch (NumberFormatException e) {
      throw new IllegalStateException("The team changed since the build was queued");
    }
  }
}
