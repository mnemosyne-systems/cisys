/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.vertx.core.http.HttpServerRequest;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Guards every {@code /api/builder/*} endpoint. The feature is hidden as a 404 while builders are
 * disabled; requests must use TLS unless they come from loopback (or insecure mode is explicitly
 * enabled); the bearer credential is hashed and resolved to a builder; and oversized bodies are
 * rejected before they are deserialized. The unauthenticated enrol exchange only skips the bearer
 * check, not the transport or body checks.
 */
@Provider
@Priority(Priorities.AUTHENTICATION)
public class BuilderAuthFilter implements ContainerRequestFilter {
  @ConfigProperty(name = "cisys.builders.enabled", defaultValue = "false")
  boolean enabled;

  @ConfigProperty(name = "cisys.builders.require-tls", defaultValue = "true")
  boolean requireTls;

  @ConfigProperty(name = "cisys.builders.allow-insecure", defaultValue = "false")
  boolean allowInsecure;

  @ConfigProperty(name = "cisys.builders.trusted-proxies")
  java.util.Optional<String> trustedProxies;

  @ConfigProperty(name = "cisys.builders.max-body-bytes", defaultValue = "2097152")
  long maxBodyBytes;

  @ConfigProperty(name = "cisys.builders.max-artifact-body-bytes", defaultValue = "104857600")
  long maxArtifactBodyBytes;

  @Inject BuilderEnrolmentService service;
  @Inject BuildRunner runner;
  @Inject BuilderRequestContext builderContext;
  @Context HttpServerRequest http;

  @Override
  public void filter(ContainerRequestContext context) {
    String path = context.getUriInfo().getPath();
    if (!path.startsWith("/")) {
      path = "/" + path;
    }
    if (!(path.equals("/api/builder") || path.startsWith("/api/builder/"))) {
      return;
    }
    if (!enabled) {
      context.abortWith(
          Response.status(404)
              .type(MediaType.APPLICATION_JSON)
              .entity(Map.of("error", "Remote builders are disabled"))
              .build());
      return;
    }
    if (!transportAllowed(context)) {
      context.abortWith(
          Response.status(403)
              .type(MediaType.APPLICATION_JSON)
              .entity(Map.of("error", "The builder API requires TLS"))
              .build());
      return;
    }
    if (hasBody(context.getMethod())) {
      long length = context.getLength();
      long cap = path.endsWith("/artifacts") ? artifactCap() : maxBodyBytes;
      if (length > cap) {
        context.abortWith(
            Response.status(413)
                .type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", "The request body is too large"))
                .build());
        return;
      }
      if (length < 0) {
        // Without a Content-Length a chunked body could exceed the cap before it is parsed, so the
        // size check cannot be enforced. The agent always sends a fixed-length JSON body.
        context.abortWith(
            Response.status(411)
                .type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", "A Content-Length header is required"))
                .build());
        return;
      }
    }
    if (path.equals("/api/builder/enrol")) {
      return;
    }
    String credential = bearer(context.getHeaderString(HttpHeaders.AUTHORIZATION));
    Builder builder = service.authenticated(credential);
    if (builder == null) {
      context.abortWith(
          Response.status(401)
              .type(MediaType.APPLICATION_JSON)
              .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
              .entity(Map.of("error", "A valid builder credential is required"))
              .build());
      return;
    }
    builderContext.set(builder);
  }

  /**
   * The artifact limit plus one MiB of tar overhead, derived from the effective local {@code
   * maxArtifactMib}. The fixed property is only a fallback when the settings cannot be read.
   */
  private long artifactCap() {
    try {
      int mib =
          io.quarkus.narayana.jta.QuarkusTransaction.requiringNew()
              .call(() -> runner.maxArtifactMib());
      return artifactBodyCap(mib);
    } catch (RuntimeException e) {
      return maxArtifactBodyBytes;
    }
  }

  /**
   * The body cap for an artifact archive of at most {@code mib} MiB plus one MiB of tar headers.
   */
  static long artifactBodyCap(int mib) {
    return Math.max(0, mib) * 1024L * 1024L + 1024L * 1024L;
  }

  private static boolean hasBody(String method) {
    return "POST".equalsIgnoreCase(method)
        || "PUT".equalsIgnoreCase(method)
        || "PATCH".equalsIgnoreCase(method);
  }

  private boolean transportAllowed(ContainerRequestContext context) {
    return BuilderProxyPolicy.transportAllowed(
        requireTls,
        allowInsecure,
        context.getUriInfo().getRequestUri().getScheme(),
        remoteAddress(),
        context.getHeaderString("X-Forwarded-Proto"),
        trustedProxies.orElse(""));
  }

  private String remoteAddress() {
    try {
      var address = http.remoteAddress();
      return address == null ? null : address.hostAddress();
    } catch (RuntimeException e) {
      return null;
    }
  }

  static String bearer(String header) {
    if (header == null) {
      return null;
    }
    String prefix = "Bearer ";
    if (!header.regionMatches(true, 0, prefix, 0, prefix.length())) {
      return null;
    }
    String token = header.substring(prefix.length()).trim();
    return token.isEmpty() ? null : token;
  }
}
