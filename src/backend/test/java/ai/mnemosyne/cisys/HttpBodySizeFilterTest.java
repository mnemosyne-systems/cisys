/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE PUBLIC LICENSE
 *   ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION OF THE PROGRAM CONSTITUTES
 *   RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import java.io.ByteArrayInputStream;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The default body cap applies outside the builder API even though the global limit is raised. */
@QuarkusTest
class HttpBodySizeFilterTest {
  @TestHTTPResource URL baseUrl;

  @Test
  void anOversizedNonBuilderBodyIsRejectedBeforeParsing() {
    given()
        .contentType("text/plain")
        .body("x".repeat(2 * 1024 * 1024 + 1))
        .post("/api/body-size-probe")
        .then()
        .statusCode(413);
  }

  @Test
  void aSmallNonBuilderBodyStillWorks() {
    given()
        .contentType("text/plain")
        .body("small")
        .post("/api/body-size-probe")
        .then()
        .statusCode(200);
  }

  @Test
  void aBodylessPostWithoutContentLengthIsAccepted() throws Exception {
    // A raw socket is the only way to send a POST with neither Content-Length nor
    // Transfer-Encoding, which is how curl and some clients express a bodyless action.
    URI uri = URI.create(baseUrl.toString());
    String host = uri.getHost();
    int port = uri.getPort() == -1 ? 80 : uri.getPort();
    try (Socket socket = new Socket(host, port)) {
      socket.setSoTimeout(10_000);
      String request =
          "POST /api/body-size-probe HTTP/1.1\r\n"
              + "Host: "
              + host
              + ":"
              + port
              + "\r\n"
              + "Connection: close\r\n"
              + "\r\n";
      socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      String response =
          new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
      assertTrue(response.startsWith("HTTP/1.1 200"), response);
    }
  }

  @Test
  void aSmallChunkedNonBuilderBodyWithoutContentLengthIsAccepted() throws Exception {
    HttpResponse<String> response = postStreaming("small");
    assertEquals(200, response.statusCode());
  }

  @Test
  void anOversizedChunkedNonBuilderBodyWithoutContentLengthIsRejected() throws Exception {
    HttpResponse<String> response = postStreaming("x".repeat(2 * 1024 * 1024 + 1));
    assertEquals(413, response.statusCode());
  }

  private HttpResponse<String> postStreaming(String body) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(baseUrl.toString() + "api/body-size-probe"))
            .header("Content-Type", "text/plain")
            .POST(
                HttpRequest.BodyPublishers.ofInputStream(
                    () -> new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))))
            .build();
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
  }
}
