/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Resolves read-only repository credentials from HashiCorp Vault / OpenBao KV v2 ({@code GET
 * /v1/<mount>/data/<path>}) for references shaped {@code vault:<mount>/<path>#<field>}. Configured
 * globally via {@code cisys.credential.vault.*} and disabled by default.
 */
@ApplicationScoped
public class VaultCredentialProvider implements CredentialProvider {
  static final String SCHEME = "vault";
  static final String PREFIX = "vault:";
  static final int MAX_REF_LENGTH = 512;
  static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

  private static final Logger LOG = Logger.getLogger(VaultCredentialProvider.class);
  private static final String RESOLVE_ERROR = "Vault credential could not be resolved";
  private static final String NOT_CONFIGURED = "Vault credential provider is not configured";

  record ParsedRef(String mount, String path, String field) {
    String fullPath() {
      return mount + "/" + path;
    }
  }

  private final String address;
  private final String configuredToken;
  private final Path tokenFile;
  private final List<String> allowedPrefixes;
  private final Duration timeout;
  private final ObjectMapper json;
  private final HttpClient client;

  @Inject
  public VaultCredentialProvider(
      @ConfigProperty(name = "cisys.credential.vault.address") Optional<String> address,
      @ConfigProperty(name = "cisys.credential.vault.token") Optional<String> token,
      @ConfigProperty(name = "cisys.credential.vault.token-file") Optional<String> tokenFile,
      @ConfigProperty(name = "cisys.credential.vault.allowed-prefixes")
          Optional<String> allowedPrefixes,
      ObjectMapper json) {
    this(
        normalizeAddress(address.orElse("")),
        blankToNull(token.orElse("")),
        blankToNull(tokenFile.orElse("")) == null ? null : Path.of(tokenFile.get().trim()),
        parsePrefixes(allowedPrefixes.orElse("")),
        DEFAULT_TIMEOUT,
        json);
  }

  VaultCredentialProvider(
      String address,
      String configuredToken,
      Path tokenFile,
      List<String> allowedPrefixes,
      Duration timeout,
      ObjectMapper json) {
    this.address = normalizeAddress(address);
    this.configuredToken = blankToNull(configuredToken);
    this.tokenFile = tokenFile;
    this.allowedPrefixes = List.copyOf(allowedPrefixes);
    this.timeout = timeout;
    this.json = json;
    this.client = HttpClient.newBuilder().connectTimeout(timeout).build();
  }

  @Override
  public String scheme() {
    return SCHEME;
  }

  @Override
  public boolean isConfigured() {
    return address != null && readToken() != null;
  }

  @Override
  public boolean supports(String reference) {
    return reference != null && reference.startsWith(PREFIX);
  }

  /**
   * Validates syntax and {@code cisys.credential.vault.allowed-prefixes} for a {@code vault:}
   * reference; throws {@link IllegalArgumentException} with a caller-safe message on failure.
   */
  ParsedRef validate(String reference) {
    ParsedRef parsed = validateSyntax(reference);
    if (!allowedPrefixes.isEmpty()) {
      String fullPath = parsed.fullPath();
      boolean matched =
          allowedPrefixes.stream()
              .anyMatch(prefix -> fullPath.equals(prefix) || fullPath.startsWith(prefix + "/"));
      if (!matched) {
        throw new IllegalArgumentException(
            "Vault credential reference is outside allowed prefixes");
      }
    }
    return parsed;
  }

  /**
   * Validates {@code vault:<mount>/<path>#<field>} syntax without requiring runtime configuration.
   */
  static ParsedRef validateSyntax(String reference) {
    if (reference == null || !reference.startsWith(PREFIX) || reference.length() > MAX_REF_LENGTH) {
      throw new IllegalArgumentException("Invalid credential reference");
    }
    for (int i = 0; i < reference.length(); i++) {
      char c = reference.charAt(i);
      if (c <= 0x1F || c == 0x7F || Character.isWhitespace(c) || c == '?' || c == '\\') {
        throw new IllegalArgumentException("Invalid credential reference");
      }
    }
    String body = reference.substring(PREFIX.length());
    int hash = body.indexOf('#');
    if (hash <= 0 || hash != body.lastIndexOf('#')) {
      throw new IllegalArgumentException("Vault credential reference must end with #<field>");
    }
    String fullPath = body.substring(0, hash);
    String field = body.substring(hash + 1);
    if (field.isEmpty() || field.contains("/") || field.contains("..")) {
      throw new IllegalArgumentException("Vault credential reference must specify a valid field");
    }
    if (fullPath.startsWith("/") || fullPath.endsWith("/") || fullPath.contains("//")) {
      throw new IllegalArgumentException("Invalid Vault secret path");
    }
    if (fullPath.contains("..")) {
      throw new IllegalArgumentException("Invalid Vault secret path");
    }
    String[] segments = fullPath.split("/");
    if (segments.length < 2) {
      throw new IllegalArgumentException(
          "Vault credential reference must use <mount>/<path>#<field>");
    }
    for (String segment : segments) {
      if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
        throw new IllegalArgumentException("Invalid Vault secret path");
      }
    }
    String mount = segments[0];
    String path = fullPath.substring(mount.length() + 1);
    return new ParsedRef(mount, path, field);
  }

  @Override
  public SecretValue resolve(CredentialContext context) {
    String token = readToken();
    if (address == null || token == null) {
      throw new CredentialCipher.CredentialException(NOT_CONFIGURED);
    }
    ParsedRef parsed;
    try {
      parsed = validate(context == null ? null : context.reference());
    } catch (IllegalArgumentException e) {
      throw new CredentialCipher.CredentialException("Invalid Vault credential reference");
    }
    URI uri =
        URI.create(
            address
                + "/v1/"
                + encodeSegment(parsed.mount())
                + "/data/"
                + encodePath(parsed.path()));
    HttpRequest request =
        HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .header("X-Vault-Token", token)
            .header("Accept", "application/json")
            .GET()
            .build();
    try {
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        LOG.warnf("Vault credential request returned HTTP %d", response.statusCode());
        throw new CredentialCipher.CredentialException(RESOLVE_ERROR);
      }
      String body = response.body();
      if (body == null || body.isBlank()) {
        throw new CredentialCipher.CredentialException(RESOLVE_ERROR);
      }
      JsonNode root = json.readTree(body);
      JsonNode fieldNode = root.path("data").path("data").get(parsed.field());
      if (fieldNode == null || !fieldNode.isString()) {
        throw new CredentialCipher.CredentialException(RESOLVE_ERROR);
      }
      String secret = fieldNode.asString();
      if (secret == null || secret.isBlank()) {
        throw new CredentialCipher.CredentialException(RESOLVE_ERROR);
      }
      return SecretValue.of(secret);
    } catch (CredentialCipher.CredentialException e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CredentialCipher.CredentialException(RESOLVE_ERROR);
    } catch (IOException | RuntimeException e) {
      LOG.warn(SafeExceptions.format("Vault credential lookup failed", e));
      throw new CredentialCipher.CredentialException(RESOLVE_ERROR);
    }
  }

  private String readToken() {
    if (configuredToken != null) {
      return configuredToken;
    }
    if (tokenFile == null) {
      return null;
    }
    try {
      return blankToNull(Files.readString(tokenFile, StandardCharsets.UTF_8));
    } catch (IOException e) {
      LOG.warn(SafeExceptions.format("Vault token file could not be read", e));
      return null;
    }
  }

  static List<String> parsePrefixes(String value) {
    if (value == null || value.isBlank()) {
      return List.of();
    }
    List<String> prefixes = new ArrayList<>();
    for (String entry : value.split(",")) {
      String trimmed = entry.trim();
      while (trimmed.startsWith("/")) {
        trimmed = trimmed.substring(1);
      }
      while (trimmed.endsWith("/")) {
        trimmed = trimmed.substring(0, trimmed.length() - 1);
      }
      if (!trimmed.isEmpty()) {
        prefixes.add(trimmed);
      }
    }
    return List.copyOf(prefixes);
  }

  private static String normalizeAddress(String value) {
    String trimmed = blankToNull(value);
    if (trimmed == null) {
      return null;
    }
    try {
      URI uri = URI.create(trimmed);
      String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
      if ((!"http".equals(scheme) && !"https".equals(scheme))
          || uri.getHost() == null
          || uri.getUserInfo() != null
          || uri.getQuery() != null
          || uri.getFragment() != null) {
        return null;
      }
      while (trimmed.endsWith("/")) {
        trimmed = trimmed.substring(0, trimmed.length() - 1);
      }
      return trimmed;
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static String blankToNull(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return value.trim();
  }

  private static String encodePath(String path) {
    String[] parts = path.split("/");
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < parts.length; i++) {
      if (i > 0) {
        out.append('/');
      }
      out.append(encodeSegment(parts[i]));
    }
    return out.toString();
  }

  private static String encodeSegment(String segment) {
    return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
  }
}
