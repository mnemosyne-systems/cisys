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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class VaultCredentialProviderTest {
  @TempDir Path tempDir;

  private HttpServer vault;
  private final AtomicInteger status = new AtomicInteger(200);
  private final AtomicReference<String> body =
      new AtomicReference<>("{\"data\":{\"data\":{\"token\":\"vault-secret-value\"}}}");
  private final AtomicReference<String> seenToken = new AtomicReference<>();
  private final AtomicReference<String> seenPath = new AtomicReference<>();
  private final AtomicReference<String> seenNamespaceHeader = new AtomicReference<>();
  private final AtomicInteger delayMillis = new AtomicInteger(0);

  @BeforeEach
  void start() throws IOException {
    vault = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    vault.createContext(
        "/",
        exchange -> {
          int delay = delayMillis.get();
          if (delay > 0) {
            try {
              Thread.sleep(delay);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          seenPath.set(exchange.getRequestURI().getPath());
          seenToken.set(exchange.getRequestHeaders().getFirst("X-Vault-Token"));
          seenNamespaceHeader.set(exchange.getRequestHeaders().getFirst("X-Vault-Namespace"));
          byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status.get(), bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    vault.start();
  }

  @AfterEach
  void stop() {
    vault.stop(0);
  }

  private VaultCredentialProvider provider(List<String> prefixes, Duration timeout) {
    return new VaultCredentialProvider(
        "http://127.0.0.1:" + vault.getAddress().getPort(),
        "hvs.vault-auth-token",
        null,
        prefixes,
        timeout,
        new ObjectMapper());
  }

  @Test
  void resolvesKvV2SecretAndReadsTokenFromFile() throws Exception {
    VaultCredentialProvider p = provider(List.of("secret/cisys"), Duration.ofSeconds(2));
    assertTrue(p.isConfigured());
    try (SecretValue resolved =
        p.resolve(new CredentialContext(null, "vault:secret/cisys/repo#token", null))) {
      assertTrue(resolved.contentEquals("vault-secret-value"));
    }
    assertEquals("/v1/secret/data/cisys/repo", seenPath.get());
    assertEquals("hvs.vault-auth-token", seenToken.get());
    assertNull(seenNamespaceHeader.get());

    Path tokenFile = tempDir.resolve("vault.token");
    Files.writeString(tokenFile, "hvs.file-token\n", StandardCharsets.UTF_8);
    VaultCredentialProvider fromFile =
        new VaultCredentialProvider(
            "http://127.0.0.1:" + vault.getAddress().getPort(),
            null,
            tokenFile,
            List.of(),
            Duration.ofSeconds(2),
            new ObjectMapper());
    assertTrue(fromFile.isConfigured());
    try (SecretValue resolved =
        fromFile.resolve(new CredentialContext(null, "vault:secret/cisys/repo#token", null))) {
      assertTrue(resolved.contentEquals("vault-secret-value"));
    }
    assertEquals("hvs.file-token", seenToken.get());
  }

  @Test
  void errorResponsesAndTimeoutsMapToFixedMessageWithoutLeakingSecretOrBody() {
    VaultCredentialProvider p = provider(List.of(), Duration.ofMillis(150));
    String leakedMarker = "SENSITIVE_BODY_MARKER";

    for (int code : new int[] {403, 404}) {
      status.set(code);
      body.set("{\"errors\":[\"" + leakedMarker + "\"]}");
      CredentialCipher.CredentialException ex =
          assertThrows(
              CredentialCipher.CredentialException.class,
              () -> p.resolve(new CredentialContext(null, "vault:secret/cisys/repo#token", null)));
      assertEquals("Vault credential could not be resolved", ex.getMessage());
      assertFalse(ex.getMessage().contains(leakedMarker));
      assertFalse(ex.getMessage().contains("hvs.vault-auth-token"));
    }

    // Malformed JSON
    status.set(200);
    body.set("{not-json " + leakedMarker);
    CredentialCipher.CredentialException malformed =
        assertThrows(
            CredentialCipher.CredentialException.class,
            () -> p.resolve(new CredentialContext(null, "vault:secret/cisys/repo#token", null)));
    assertEquals("Vault credential could not be resolved", malformed.getMessage());

    // Missing field
    body.set("{\"data\":{\"data\":{\"other\":\"val\"}}}");
    CredentialCipher.CredentialException missing =
        assertThrows(
            CredentialCipher.CredentialException.class,
            () -> p.resolve(new CredentialContext(null, "vault:secret/cisys/repo#token", null)));
    assertEquals("Vault credential could not be resolved", missing.getMessage());

    // Timeout
    delayMillis.set(500);
    body.set("{\"data\":{\"data\":{\"token\":\"vault-secret-value\"}}}");
    CredentialCipher.CredentialException timedOut =
        assertThrows(
            CredentialCipher.CredentialException.class,
            () -> p.resolve(new CredentialContext(null, "vault:secret/cisys/repo#token", null)));
    assertEquals("Vault credential could not be resolved", timedOut.getMessage());
  }

  @Test
  void validatesSyntaxTraversalAndAllowedPrefixes() {
    VaultCredentialProvider p = provider(List.of("secret/cisys"), Duration.ofSeconds(2));

    p.validate("vault:secret/cisys/app#token");
    p.validate("vault:secret/cisys#token");

    for (String bad :
        new String[] {
          "vault:secret/cisys/../other#token",
          "vault:secret/cisys/./app#token",
          "vault:secret/cisys/app?raw=1#token",
          "vault:secret/cisys/app#token#extra",
          "vault:secret/cisys/app#",
          "vault:secret/cisys/app",
          "vault:secret/cisys/app\n#token",
          "vault:/secret/cisys/app#token",
          "vault:secret//cisys/app#token",
          "vault:mountonly#token",
          "vault:secret/other/app#token",
          "vault:secret/cisys-other/app#token"
        }) {
      assertThrows(
          IllegalArgumentException.class, () -> p.validate(bad), "Expected reject: " + bad);
    }

    assertThrows(
        jakarta.ws.rs.WebApplicationException.class,
        () -> ProjectResource.credential(false, "vault:secret/cisys/app#token", p));
  }

  @Test
  void disabledByDefaultWhenAddressOrTokenMissing() {
    VaultCredentialProvider disabled =
        new VaultCredentialProvider(
            "", "", null, List.of(), Duration.ofSeconds(2), new ObjectMapper());
    assertFalse(disabled.isConfigured());
    CredentialCipher.CredentialException ex =
        assertThrows(
            CredentialCipher.CredentialException.class,
            () ->
                disabled.resolve(
                    new CredentialContext(null, "vault:secret/cisys/repo#token", null)));
    assertEquals("Vault credential provider is not configured", ex.getMessage());
  }
}
