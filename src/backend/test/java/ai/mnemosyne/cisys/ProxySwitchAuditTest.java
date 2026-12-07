/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The loopback exemption exists only so a test can stand up a local TLS server. It is a static
 * field read by production code, not a configuration property, and this guard fails if any main
 * source assigns it. It cannot move to src/test without introducing a policy factory; that is why
 * it stays, and why the guard is mandatory.
 */
@QuarkusTest
class ProxySwitchAuditTest {
  @AfterEach
  void reset() {
    EgressProxy.allowLoopbackForTests = false;
    EgressProxy.loopbackTestPort = 0;
    QuarkusTransaction.requiringNew().run(() -> NetworkHost.deleteAll());
  }

  @Test
  void theDefaultRejectsLoopbackAndPrivateDestinations() {
    assertFalse(EgressProxy.allowLoopbackForTests);
    assertThrows(
        IllegalArgumentException.class,
        () -> NetworkAllowlist.of(List.of("127.0.0.1")),
        "a loopback allowlist entry must be rejected by default");
    assertThrows(
        IllegalArgumentException.class,
        () -> NetworkAllowlist.of(List.of("10.0.0.1")),
        "a private allowlist entry must be rejected by default");
    QuarkusTransaction.requiringNew()
        .run(() -> {
          NetworkHost host = new NetworkHost();
          host.name = "loopback";
          host.host = "127.0.0.1";
          host.createdBy = "audit";
          host.createdAt = Instant.now();
          host.persist();
        });
    assertThrows(
        IllegalArgumentException.class,
        () -> QuarkusTransaction.requiringNew().call(NetworkHost::allowlist));
  }

  @Test
  void theSwitchIsOnlyAssignedFromTests() throws Exception {
    List<String> offenders = new java.util.ArrayList<>();
    try (Stream<Path> files = Files.walk(Path.of("src/backend/main/java"))) {
      for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
        List<String> lines = Files.readAllLines(file);
        for (int i = 0; i < lines.size(); i++) {
          String line = lines.get(i);
          if (line.contains("allowLoopbackForTests =") || line.contains("loopbackTestPort =")) {
            offenders.add(file + ":" + (i + 1) + " " + line.strip());
          }
        }
      }
    }
    assertEquals(List.of(), offenders, "production code must never set the test-only proxy switch");
  }

  @Test
  void theSwitchCannotBeConfigured() {
    // No config property is mapped to it: the field is not annotated with @ConfigProperty and its
    // name is not in application.properties.
    try (Stream<Path> files = Files.walk(Path.of("src/backend/main/resources"))) {
      for (Path file : files.filter(Files::isRegularFile).toList()) {
        String text = Files.readString(file);
        assertFalse(
            text.contains("allow-loopback") || text.contains("loopback-test"),
            "the test-only switch must not be configurable: " + file);
      }
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
