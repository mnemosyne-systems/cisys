/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.mailer.Mail;
import io.quarkus.mailer.Mailer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Email notification channel backed by Quarkus Mailer. Private projects include only metadata and
 * the link back to cisys, never logs, workflow text, revisions or exit codes.
 */
@ApplicationScoped
public class EmailNotificationChannel implements NotificationChannel {
  /** Stable channel identifier stored in preferences and deliveries. */
  public static final String ID = "email";

  private final Mailer mailer;
  private final boolean mock;
  private final Optional<String> from;
  private final Optional<String> smtpHost;

  /** Creates the CDI-managed email channel from Quarkus Mailer configuration. */
  @Inject
  public EmailNotificationChannel(
      Mailer mailer,
      @ConfigProperty(name = "quarkus.mailer.mock", defaultValue = "false") boolean mock,
      @ConfigProperty(name = "quarkus.mailer.from") Optional<String> from,
      @ConfigProperty(name = "cisys.mail.host") Optional<String> smtpHost) {
    this.mailer = mailer;
    this.mock = mock;
    this.from = from;
    this.smtpHost = smtpHost;
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public boolean isConfigured() {
    if (!hasText(from)) {
      return false;
    }
    return mock || hasText(smtpHost);
  }

  @Override
  public void send(Message message) throws DeliveryException {
    if (message == null || message.recipient() == null || !hasText(message.recipient().email())) {
      throw DeliveryException.permanentFailure("Recipient has no email address", null);
    }
    String email = message.recipient().email().strip();
    if (email.contains("\r") || email.contains("\n")) {
      throw DeliveryException.permanentFailure("Recipient email contains line breaks", null);
    }
    try {
      mailer.send(Mail.withText(email, subject(message), body(message)));
    } catch (IllegalArgumentException e) {
      throw DeliveryException.permanentFailure("Invalid email address or message", e);
    } catch (RuntimeException e) {
      String detail = e.getMessage();
      throw DeliveryException.transientFailure(
          e.getClass().getSimpleName() + (detail == null || detail.isBlank() ? "" : ": " + detail),
          e);
    }
  }

  /** Maximum comment characters included in a public project notification email. */
  static final int MAX_COMMENT_EXCERPT = 500;

  /** Plain-text subject line, stripped of CR/LF to prevent header injection. */
  static String subject(Message message) {
    String suffix =
        switch (message.event()) {
          case BUILD_PASSED -> "passed";
          case BUILD_FAILED -> "failed";
          case BUILD_COMMENT -> "new comment";
        };
    return sanitizeHeader(
        "[cisys] " + message.project().name() + " #" + message.build().number() + " " + suffix);
  }

  /**
   * Plain-text body. Private projects include only metadata and the link; public projects also
   * include the short commit SHA and exit code for build results, or an excerpt for build comments.
   */
  static String body(Message message) {
    StringBuilder text = new StringBuilder();
    text.append("Project: ").append(message.project().name()).append('\n');
    text.append("Build: #").append(message.build().number()).append('\n');
    if (message.event() == NotificationDelivery.Event.BUILD_COMMENT) {
      if (hasText(message.build().branch())) {
        text.append("Branch: ").append(message.build().branch()).append('\n');
      }
      CommentInfo comment = message.comment();
      if (comment != null && hasText(comment.author())) {
        text.append("Comment by: ").append(sanitizeHeader(comment.author())).append('\n');
      }
      if (!message.project().privateRepository() && comment != null && hasText(comment.body())) {
        text.append('\n').append(excerpt(comment.body())).append('\n');
      }
    } else {
      String outcome =
          message.event() == NotificationDelivery.Event.BUILD_PASSED ? "PASSED" : "FAILED";
      text.append("Status: ").append(outcome).append('\n');
      if (hasText(message.build().branch())) {
        text.append("Branch: ").append(message.build().branch()).append('\n');
      }
      if (NotificationService.SERVER_RESTART.equals(message.reason())) {
        text.append("Reason: Server restarted during build\n");
      }
      if (!message.project().privateRepository()) {
        String revision = message.build().revision();
        if (hasText(revision)) {
          text.append("Revision: ")
              .append(revision.length() > 7 ? revision.substring(0, 7) : revision)
              .append('\n');
        }
        if (message.build().exitCode() != null) {
          text.append("Exit code: ").append(message.build().exitCode()).append('\n');
        }
      }
    }
    if (hasText(message.buildUrl())) {
      text.append('\n').append("View build: ").append(message.buildUrl()).append('\n');
    }
    return text.toString();
  }

  static String excerpt(String body) {
    String normalized = body.replace("\r\n", "\n").replace('\r', '\n').strip();
    if (normalized.length() <= MAX_COMMENT_EXCERPT) {
      return normalized;
    }
    int end = MAX_COMMENT_EXCERPT;
    if (Character.isHighSurrogate(normalized.charAt(end - 1))) {
      end--;
    }
    return normalized.substring(0, end) + "…";
  }

  static String sanitizeHeader(String value) {
    if (value == null) {
      return "";
    }
    return value.replaceAll("[\\r\\n]+", " ").strip();
  }

  private static boolean hasText(Optional<String> value) {
    return value != null && value.isPresent() && hasText(value.get());
  }

  private static boolean hasText(String value) {
    return value != null && !value.isBlank();
  }
}
