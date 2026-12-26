/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.util.Set;
import java.util.function.Supplier;

/**
 * The limits and rules a build attempt runs under. The server reads them when the executor first
 * asks, so a setting changed during checkout applies like it did before the extraction.
 */
final class BuildPolicy {
  private final Supplier<int[]> limits;
  private final java.util.function.LongSupplier logMaxBytes;
  private final Supplier<NetworkAllowlist> allowlist;
  private final Supplier<Set<String>> allowedImages;

  private int[] resolvedLimits;
  private Long resolvedLogMaxBytes;
  private NetworkAllowlist resolvedAllowlist;
  private Set<String> resolvedAllowedImages;

  BuildPolicy(
      Supplier<int[]> limits,
      java.util.function.LongSupplier logMaxBytes,
      Supplier<NetworkAllowlist> allowlist,
      Supplier<Set<String>> allowedImages) {
    this.limits = limits;
    this.logMaxBytes = logMaxBytes;
    this.allowlist = allowlist;
    this.allowedImages = allowedImages;
  }

  int checkoutMib() {
    return limits()[0];
  }

  int checkoutFiles() {
    return limits()[1];
  }

  int memoryMib() {
    return limits()[2];
  }

  int cpus() {
    return limits()[3];
  }

  int pids() {
    return limits()[4];
  }

  int timeoutMinutes() {
    return limits()[5];
  }

  long logMaxBytes() {
    if (resolvedLogMaxBytes == null) {
      resolvedLogMaxBytes = logMaxBytes.getAsLong();
    }
    return resolvedLogMaxBytes;
  }

  NetworkAllowlist allowlist() {
    if (resolvedAllowlist == null) {
      resolvedAllowlist = allowlist.get();
    }
    return resolvedAllowlist;
  }

  Set<String> allowedImages() {
    if (resolvedAllowedImages == null) {
      resolvedAllowedImages = allowedImages.get();
    }
    return resolvedAllowedImages;
  }

  private int[] limits() {
    if (resolvedLimits == null) {
      resolvedLimits = limits.get();
    }
    return resolvedLimits;
  }
}
