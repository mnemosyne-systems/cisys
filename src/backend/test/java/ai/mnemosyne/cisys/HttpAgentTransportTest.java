/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HttpAgentTransportTest {
  @TempDir Path temp;

  private static String sha(byte[] data) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
  }

  private static HttpServer server(Handler handler) throws Exception {
    return server("/api/builder/builds/1/source", handler);
  }

  private static HttpServer server(String path, Handler handler) throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        path,
        exchange -> {
          try {
            handler.handle(exchange);
          } catch (Exception e) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
          }
        });
    server.start();
    return server;
  }

  private static HttpAgentTransport transport(HttpServer server) throws Exception {
    return new HttpAgentTransport(
        URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "cred", true);
  }

  private interface Handler {
    void handle(com.sun.net.httpserver.HttpExchange exchange) throws Exception;
  }

  @Test
  void retries503WithRetryAfterThenDownloadsTheSource() throws Exception {
    byte[] body = "source-archive".getBytes(StandardCharsets.UTF_8);
    String digest = sha(body);
    AtomicInteger requests = new AtomicInteger();
    HttpServer server =
        server(exchange -> {
          if (requests.incrementAndGet() <= 2) {
            exchange.getResponseHeaders().add("Retry-After", "0");
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
            return;
          }
          exchange.getResponseHeaders().add("X-Cisys-Source-Size", Integer.toString(body.length));
          exchange.getResponseHeaders().add("X-Cisys-Source-Sha256", digest);
          exchange.getResponseHeaders().add("X-Cisys-Revision", "rev-from-server");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    try {
      HttpAgentTransport transport =
          new HttpAgentTransport(
              URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "cred", true);
      Path target = temp.resolve("source.tar");
      AgentTransport.Source source = transport.downloadSource(1, target);
      assertEquals(3, requests.get());
      assertEquals(body.length, source.size());
      assertEquals(digest, source.sha256());
      assertEquals("rev-from-server", source.revision());
      assertArrayEquals(body, Files.readAllBytes(target));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void persistent503StopsAfterBoundedAttempts() throws Exception {
    AtomicInteger requests = new AtomicInteger();
    HttpServer server =
        server(exchange -> {
          requests.incrementAndGet();
          exchange.getResponseHeaders().add("Retry-After", "0");
          exchange.sendResponseHeaders(503, -1);
          exchange.close();
        });
    try {
      HttpAgentTransport transport =
          new HttpAgentTransport(
              URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "cred", true);
      IOException failure =
          assertThrows(
              IOException.class, () -> transport.downloadSource(1, temp.resolve("source.tar")));
      assertEquals(HttpAgentTransport.SOURCE_MAX_ATTEMPTS, requests.get());
      assertTrue(failure.getMessage().contains("503"), failure.getMessage());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void non503DownloadFailureIsNotRetried() throws Exception {
    AtomicInteger requests = new AtomicInteger();
    HttpServer server =
        server(exchange -> {
          requests.incrementAndGet();
          exchange.sendResponseHeaders(410, -1);
          exchange.close();
        });
    try {
      HttpAgentTransport transport =
          new HttpAgentTransport(
              URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "cred", true);
      IOException failure =
          assertThrows(
              IOException.class, () -> transport.downloadSource(1, temp.resolve("source.tar")));
      assertEquals(1, requests.get());
      assertTrue(failure.getMessage().contains("410"), failure.getMessage());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void fatalSourceStatusesAreTerminalAndNotRetried() throws Exception {
    for (int status : new int[] {401, 403, 404, 409}) {
      AtomicInteger requests = new AtomicInteger();
      HttpServer server =
          server(exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
          });
      try {
        AgentTransport.Fatal fatal =
            assertThrows(
                AgentTransport.Fatal.class,
                () ->
                    transport(server).downloadSource(1, temp.resolve("source-" + status + ".tar")));
        assertEquals(status, fatal.status);
        assertEquals(1, requests.get(), "a fatal source status must not be retried");
      } finally {
        server.stop(0);
      }
    }
  }

  @Test
  void fatalLogStatusesCancelThroughFatalAndPreserveGap409() throws Exception {
    for (int status : new int[] {401, 403, 404}) {
      HttpServer server =
          server(
              "/api/builder/builds/1/log",
              exchange -> {
                exchange.sendResponseHeaders(status, -1);
                exchange.close();
              });
      try {
        AgentTransport.Fatal fatal =
            assertThrows(
                AgentTransport.Fatal.class,
                () ->
                    transport(server)
                        .uploadLog(1, "session", 0, sha(new byte[] {1}), new byte[] {1}));
        assertEquals(status, fatal.status);
      } finally {
        server.stop(0);
      }
    }

    HttpServer conflict =
        server(
            "/api/builder/builds/1/log",
            exchange -> {
              byte[] body = "{\"code\":\"SESSION_MISMATCH\"}".getBytes(StandardCharsets.UTF_8);
              exchange.sendResponseHeaders(409, body.length);
              exchange.getResponseBody().write(body);
              exchange.close();
            });
    try {
      AgentTransport.Fatal fatal =
          assertThrows(
              AgentTransport.Fatal.class,
              () ->
                  transport(conflict)
                      .uploadLog(1, "session", 0, sha(new byte[] {1}), new byte[] {1}));
      assertEquals(409, fatal.status);
    } finally {
      conflict.stop(0);
    }

    HttpServer gap =
        server(
            "/api/builder/builds/1/log",
            exchange -> {
              byte[] body = "{\"expectedOffset\":12}".getBytes(StandardCharsets.UTF_8);
              exchange.sendResponseHeaders(409, body.length);
              exchange.getResponseBody().write(body);
              exchange.close();
            });
    try {
      AgentTransport.Gap expected =
          assertThrows(
              AgentTransport.Gap.class,
              () -> transport(gap).uploadLog(1, "session", 0, sha(new byte[] {1}), new byte[] {1}));
      assertEquals(12, expected.expectedOffset);
    } finally {
      gap.stop(0);
    }
  }

  @Test
  void fatalArtifactStatusesBecomeFatal() throws Exception {
    Path archive = temp.resolve("artifacts.tar");
    Files.writeString(archive, "tar");
    for (int status : new int[] {401, 403, 404, 409}) {
      HttpServer server =
          server(
              "/api/builder/builds/1/artifacts",
              exchange -> {
                exchange.sendResponseHeaders(status, -1);
                exchange.close();
              });
      try {
        AgentTransport.Fatal fatal =
            assertThrows(
                AgentTransport.Fatal.class,
                () -> transport(server).uploadArtifacts(1, "session", archive, List.of()));
        assertEquals(status, fatal.status);
      } finally {
        server.stop(0);
      }
    }
  }

  @Test
  void retryAfterIsParsedSafelyAndCapped() {
    assertEquals(1, HttpAgentTransport.retryAfterSeconds(null, 1));
    assertEquals(0, HttpAgentTransport.retryAfterSeconds("0", 1));
    assertEquals(2, HttpAgentTransport.retryAfterSeconds(" 2 ", 1));
    assertEquals(1, HttpAgentTransport.retryAfterSeconds("-5", 1));
    assertEquals(1, HttpAgentTransport.retryAfterSeconds("not-a-number", 1));
    assertEquals(1, HttpAgentTransport.retryAfterSeconds("2.5", 1));
    assertEquals(
        HttpAgentTransport.SOURCE_MAX_RETRY_SECONDS,
        HttpAgentTransport.retryAfterSeconds("999999", 1));
  }
}
