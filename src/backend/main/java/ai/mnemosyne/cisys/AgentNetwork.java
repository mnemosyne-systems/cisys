/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Starts the same per-build egress proxy the local executor uses. The proxy is configured with the
 * job's allowlist and always denies the agent's own addresses and loopback, so a build can never
 * use the proxy to reach the builder host. If the proxy cannot start the job fails; it never falls
 * back to unrestricted networking.
 */
final class AgentNetwork implements BuildExecution.BuildNetwork {
  private final String runtime;
  private final List<Integer> ports;

  AgentNetwork(String runtime) {
    this(runtime, List.of(443));
  }

  AgentNetwork(String runtime, List<Integer> ports) {
    this.runtime = runtime;
    this.ports = ports == null ? List.of(443) : List.copyOf(ports);
  }

  @Override
  public EgressProxy start(Path dir, NetworkAllowlist allowlist, Consumer<String> log) {
    if (allowlist.isEmpty()) {
      return null;
    }
    if (!"podman".equals(runtime)) {
      throw new IllegalArgumentException("Network access is not supported with " + runtime);
    }
    try {
      Set<Integer> allowedPorts = new HashSet<>(ports);
      if (EgressProxy.allowLoopbackForTests && EgressProxy.loopbackTestPort > 0) {
        allowedPorts.add(EgressProxy.loopbackTestPort);
      }
      EgressProxy.Policy policy =
          new EgressProxy.Policy(allowlist, allowedPorts, Set.of(), localAddresses());
      log.accept(
          "==> Network: HTTPS through the proxy to "
              + String.join(", ", allowlist.entries())
              + " on port"
              + (allowedPorts.size() == 1 ? " " : "s ")
              + allowedPorts.stream()
                  .sorted()
                  .map(String::valueOf)
                  .collect(java.util.stream.Collectors.joining(", ")));
      return EgressProxy.start(
          dir.resolve("proxy"), policy, new SystemHostResolver(), EgressProxy.TCP, log);
    } catch (Exception e) {
      throw new IllegalArgumentException("Network access could not be set up", e);
    }
  }

  private static Set<InetAddress> localAddresses() throws Exception {
    Set<InetAddress> addresses = new HashSet<>();
    for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
      addresses.addAll(Collections.list(nic.getInetAddresses()));
    }
    if (!EgressProxy.allowLoopbackForTests) {
      addresses.add(InetAddress.getLoopbackAddress());
    }
    return addresses;
  }
}
