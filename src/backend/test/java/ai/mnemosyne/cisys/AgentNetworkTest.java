/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The agent starts the same egress proxy as the local executor and never falls back to open net.
 */
class AgentNetworkTest {
  @TempDir Path temp;

  @Test
  void anEmptyAllowlistStartsNoProxy() {
    AgentNetwork network = new AgentNetwork("podman");
    assertNull(network.start(temp, NetworkAllowlist.of(List.of()), message -> {}));
  }

  @Test
  void aNonPodmanRuntimeCannotHonourTheAllowlist() {
    AgentNetwork network = new AgentNetwork("docker");
    assertThrows(
        IllegalArgumentException.class,
        () -> network.start(temp, NetworkAllowlist.of(List.of("example.com")), message -> {}));
  }

  @Test
  void aNonEmptyAllowlistStartsTheProxy() throws Exception {
    AgentNetwork network = new AgentNetwork("podman");
    EgressProxy proxy =
        network.start(temp, NetworkAllowlist.of(List.of("example.com")), message -> {});
    assertNotNull(proxy, "a network job must get a proxy, never unrestricted networking");
    assertTrue(Files.isDirectory(proxy.directory()));
    proxy.close();
  }

  @Test
  void configuredPortsAreUsedByTheProxy() throws Exception {
    AgentNetwork network = new AgentNetwork("podman", List.of(443, 8443));
    List<String> lines = new ArrayList<>();
    EgressProxy proxy =
        network.start(temp, NetworkAllowlist.of(List.of("example.com")), lines::add);
    try {
      assertTrue(
          lines.stream().anyMatch(line -> line.contains("8443")),
          "the job's network ports must reach the proxy: " + lines);
    } finally {
      proxy.close();
    }
  }
}
