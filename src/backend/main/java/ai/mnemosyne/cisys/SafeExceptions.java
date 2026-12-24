/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Formats exceptions for logs, build output, and delivery error columns while scrubbing URL
 * credentials, query strings, fragments, and token/password-style values.
 */
final class SafeExceptions {
  static final int MAX_MESSAGE_LENGTH = 300;

  private static final Pattern URL_USERINFO =
      Pattern.compile("([a-zA-Z][a-zA-Z0-9+.-]*://)[^\\s/@?#]+@");
  private static final Pattern URL_QUERY_FRAGMENT =
      Pattern.compile(
          "([a-zA-Z][a-zA-Z0-9+.-]*://[^\\s?#]+)[?#](?:[^\\s)'\"}\\]>.,;:]|[.,;:](?!\\s|$))*");
  private static final Pattern AUTH_HEADER =
      Pattern.compile(
          "(?i)\\b(authorization)(\\s*[:=]\\s*)"
              + "(?:\"[^\"]*\"|'[^']*'|(?:bearer|basic|token)\\s+[^\\s,;)'\"\\]]+"
              + "|[^\\s,;)'\"\\]]+)");
  private static final Pattern BEARER_AUTH =
      Pattern.compile("(?i)\\b(bearer|basic)(\\s+)[^\\s,;)'\"\\]]+");
  private static final Pattern KEY_VALUE_SECRET =
      Pattern.compile(
          "(?i)\\b([a-z0-9_-]*(?:token|password|passwd|secret|api[_-]?key))"
              + "(\\s*[:=]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s,;)'\"\\]]+)");
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  private SafeExceptions() {}

  /**
   * Returns {@code fixedMessage} plus the exception class name and scrubbed message. Only the
   * exception's own message is used unless it is empty, in which case the root cause's scrubbed
   * message is used.
   */
  static String format(String fixedMessage, Throwable error) {
    String prefix = fixedMessage == null ? "" : fixedMessage;
    if (error == null) {
      return prefix;
    }
    String name = className(error);
    String message = scrubbedMessage(error);
    if (message.isEmpty()) {
      Throwable root = rootCause(error);
      if (root != error) {
        message = scrubbedMessage(root);
      }
    }
    String detail = message.isEmpty() ? name : name + ": " + message;
    return prefix.isEmpty() ? detail : prefix + " (" + detail + ")";
  }

  /**
   * Scrubs sensitive URL components and credential values, collapses whitespace, and caps length.
   */
  static String scrub(String message) {
    if (message == null) {
      return "";
    }
    String cleaned = URL_USERINFO.matcher(message).replaceAll("$1");
    cleaned = URL_QUERY_FRAGMENT.matcher(cleaned).replaceAll("$1");
    cleaned = AUTH_HEADER.matcher(cleaned).replaceAll("$1$2***");
    cleaned = BEARER_AUTH.matcher(cleaned).replaceAll("$1$2***");
    cleaned = KEY_VALUE_SECRET.matcher(cleaned).replaceAll("$1$2***");
    cleaned = WHITESPACE.matcher(cleaned).replaceAll(" ").trim();
    if (cleaned.length() > MAX_MESSAGE_LENGTH) {
      return cleaned.substring(0, MAX_MESSAGE_LENGTH - 1) + "…";
    }
    return cleaned;
  }

  private static String scrubbedMessage(Throwable error) {
    return error == null ? "" : scrub(error.getMessage());
  }

  private static Throwable rootCause(Throwable error) {
    Throwable current = error;
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    while (current.getCause() != null && seen.add(current)) {
      current = current.getCause();
    }
    return current;
  }

  private static String className(Throwable error) {
    Class<?> type = error.getClass();
    String name = type.getSimpleName();
    if (name.isEmpty() && type.getSuperclass() != null) {
      name = type.getSuperclass().getSimpleName();
    }
    if (name.isEmpty()) {
      name = type.getName();
    }
    return name;
  }
}
