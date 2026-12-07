/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** The ports one local build attempt uses. Implementations live on the server side. */
record BuildExecution(
    BuildPolicy policy,
    LogFactory logs,
    BuildProgress progress,
    BuildCancellation cancellation,
    WorkspaceSource workspace,
    BuildCache cache,
    SecretProvider secrets,
    ReportRunner reports,
    ArtifactCollector artifacts,
    BuildNetwork network,
    BooleanSupplier available) {
  interface LogFactory {
    BuildLog open(long buildId);
  }

  /** The project cache, or null when the build has no project or caching is off. */
  interface BuildCache {
    String name();

    void copyIn(Path context) throws Exception;

    void save(String image, Path dir, Consumer<String> log) throws Exception;
  }

  /** Resolves the project secrets a workflow asks for, by name. */
  interface SecretProvider {
    java.util.Map<String, String> resolve(java.util.Set<String> names) throws Exception;
  }

  interface ReportRunner {
    void run(Workflow workflow, Path checkout, Consumer<String> log);
  }

  interface ArtifactCollector {
    void collect(Workflow workflow, Path artifactDir, Consumer<String> log);
  }

  interface BuildNetwork {
    EgressProxy start(Path dir, NetworkAllowlist allowlist, Consumer<String> log);
  }
}
