/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

/**
 * Inputs passed to a {@link CredentialProvider} when resolving a repository credential.
 *
 * @param project the project requesting a credential, or {@code null} for standalone build refs
 * @param reference the credential reference to resolve
 * @param buildRepositoryUrl the repository URL snapshotted on the build, when resolving for a build
 */
public record CredentialContext(Project project, String reference, String buildRepositoryUrl) {}
