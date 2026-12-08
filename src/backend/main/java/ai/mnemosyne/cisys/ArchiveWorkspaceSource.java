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

/**
 * Materializes a remote build's source on the agent from the archive the server streamed. The
 * archive was verified by the transport (size and SHA-256) and is extracted with {@link
 * SourceExtractor}, so the same path, link and limit checks as the server side apply. No database,
 * CDI or HTTP is involved, so this class can move to {@code cisys-build-core}.
 */
final class ArchiveWorkspaceSource implements WorkspaceSource {
  private final Path archive;
  private final long size;
  private final String sha256;
  private final String revision;
  private final SourceExtractor.Limits limits;

  ArchiveWorkspaceSource(
      Path archive, long size, String sha256, String revision, SourceExtractor.Limits limits) {
    this.archive = archive;
    this.size = size;
    this.sha256 = sha256;
    this.revision = revision;
    this.limits = limits;
  }

  @Override
  public String materialize(Path workspace, String token, BooleanSupplier cancelled)
      throws Exception {
    SourceExtractor.extract(archive, size, sha256, limits, workspace);
    return revision;
  }
}
