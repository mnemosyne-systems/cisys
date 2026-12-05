/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Service Provider Interface for per-user external notification channels (such as email).
 * Implementations are CDI beans discovered through {@code Instance<NotificationChannel>}.
 */
public interface NotificationChannel {
  /** Stable lowercase identifier stored in preferences and deliveries, such as {@code email}. */
  String id();

  /** Whether this channel has the deployment configuration required to send notifications. */
  boolean isConfigured();

  /**
   * Sends one notification. Throws {@link DeliveryException} to classify transient failures (which
   * are retried) vs permanent failures (which stop immediately).
   */
  void send(Message message) throws DeliveryException;

  /** The recipient resolved from the user directory at send time. */
  record Recipient(String subject, String username, String email) {}

  /** Project metadata snapshot taken at send time. */
  record ProjectInfo(Long id, String name, boolean privateRepository) {}

  /** Build metadata snapshot taken at send time. */
  record BuildInfo(
      Long id,
      Long number,
      Build.Status status,
      String branch,
      String revision,
      Integer exitCode) {}

  /** Build comment snapshot taken at send time, present only for {@code BUILD_COMMENT} events. */
  record CommentInfo(Long id, String author, String body) {}

  /** Everything a channel needs to render and deliver one notification. */
  record Message(
      Recipient recipient,
      NotificationDelivery.Event event,
      ProjectInfo project,
      BuildInfo build,
      CommentInfo comment,
      String reason,
      String buildUrl) {}

  /**
   * Failure reported by a {@link NotificationChannel}. Permanent failures stop retries immediately;
   * transient failures are retried with backoff until the attempt limit is reached.
   */
  class DeliveryException extends RuntimeException {
    private final boolean permanent;

    private DeliveryException(String message, Throwable cause, boolean permanent) {
      super(message, cause);
      this.permanent = permanent;
    }

    /** Whether retrying the same delivery cannot succeed. */
    public boolean isPermanent() {
      return permanent;
    }

    /** Creates a retryable delivery failure, such as a network or SMTP timeout. */
    public static DeliveryException transientFailure(String message, Throwable cause) {
      return new DeliveryException(message, cause, false);
    }

    /** Creates a non-retryable delivery failure, such as a missing or invalid address. */
    public static DeliveryException permanentFailure(String message, Throwable cause) {
      return new DeliveryException(message, cause, true);
    }
  }

  /**
   * Builds the UI link to a build page matching {@code src/frontend/src/build-format.js}, or
   * returns null when {@code baseUrl} is blank.
   */
  static String buildUrl(String baseUrl, String projectName, String branch, Long buildId) {
    if (baseUrl == null || baseUrl.isBlank() || projectName == null || buildId == null) {
      return null;
    }
    String trimmed = baseUrl.strip();
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    if (trimmed.isEmpty()) {
      return null;
    }
    String branchSegment = branch == null || branch.isEmpty() ? "~" : branch;
    return trimmed
        + "/"
        + encodeSegment(projectName)
        + "/"
        + encodeSegment(branchSegment)
        + "/build/"
        + buildId;
  }

  private static String encodeSegment(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20").replace("%7E", "~");
  }
}
