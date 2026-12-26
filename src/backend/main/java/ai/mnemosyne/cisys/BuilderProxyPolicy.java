/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Interprets the transport headers of a builder request behind an explicitly configured reverse
 * proxy. Nothing here trusts {@code X-Forwarded-*} unless the socket address is in {@code
 * cisys.builders.trusted-proxies}; a direct plain-HTTP request from a non-loopback address is still
 * rejected, and a spoofed header from an untrusted address is ignored.
 */
final class BuilderProxyPolicy {
  private BuilderProxyPolicy() {}

  /**
   * True when the request may use a transport that the builder API allows. A direct TLS request and
   * a loopback request are always accepted. A trusted proxy may terminate TLS and forward HTTPS
   * when it sets {@code X-Forwarded-Proto: https}; a forwarded {@code http} value does not count.
   */
  static boolean transportAllowed(
      boolean requireTls,
      boolean allowInsecure,
      String scheme,
      String remoteAddress,
      String forwardedProto,
      String trustedProxies) {
    if (!requireTls || allowInsecure) {
      return true;
    }
    if ("https".equalsIgnoreCase(scheme)) {
      return true;
    }
    if (isLoopback(remoteAddress)) {
      return true;
    }
    return isTrusted(trustedProxies, remoteAddress) && forwardedHttps(forwardedProto);
  }

  /**
   * The address used as the rate-limit key. The socket address is used unless it belongs to a
   * trusted proxy, in which case the rightmost forwarded address that the proxy does not own is
   * used. Earlier entries can be client-supplied and are never trusted; an unparseable value falls
   * back to the socket address.
   */
  static String clientAddress(String remoteAddress, String forwardedFor, String trustedProxies) {
    if (!isTrusted(trustedProxies, remoteAddress) || forwardedFor == null) {
      return remoteAddress;
    }
    String[] entries = forwardedFor.split(",");
    for (int i = entries.length - 1; i >= 0; i--) {
      String candidate = normalize(entries[i].trim());
      if (candidate != null && !isTrusted(trustedProxies, candidate)) {
        return candidate;
      }
    }
    return remoteAddress;
  }

  /** True when {@code address} is covered by the comma-separated IP/CIDR list. */
  static boolean isTrusted(String trustedProxies, String address) {
    InetAddress remote = literal(address);
    if (remote == null || trustedProxies == null || trustedProxies.isBlank()) {
      return false;
    }
    for (String entry : trustedProxies.split(",")) {
      entry = entry.trim();
      if (entry.isEmpty()) {
        continue;
      }
      int slash = entry.indexOf('/');
      String networkPart = slash < 0 ? entry : entry.substring(0, slash);
      InetAddress network = literal(networkPart);
      if (network == null || network.getAddress().length != remote.getAddress().length) {
        continue;
      }
      int bits = network.getAddress().length * 8;
      int prefix = bits;
      if (slash >= 0) {
        try {
          prefix = Integer.parseInt(entry.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
          continue;
        }
      }
      if (prefix >= 0 && prefix <= bits && contains(network, prefix, remote)) {
        return true;
      }
    }
    return false;
  }

  private static boolean contains(InetAddress network, int prefix, InetAddress address) {
    byte[] left = network.getAddress();
    byte[] right = address.getAddress();
    int fullBytes = prefix / 8;
    for (int i = 0; i < fullBytes; i++) {
      if (left[i] != right[i]) {
        return false;
      }
    }
    int remaining = prefix % 8;
    if (remaining == 0) {
      return true;
    }
    int mask = 0xff << (8 - remaining);
    return (left[fullBytes] & mask) == (right[fullBytes] & mask);
  }

  private static boolean forwardedHttps(String forwardedProto) {
    if (forwardedProto == null) {
      return false;
    }
    // The proxy appends its own value after any client-supplied one, so the rightmost wins.
    String[] values = forwardedProto.split(",");
    return "https".equalsIgnoreCase(values[values.length - 1].trim());
  }

  private static boolean isLoopback(String address) {
    InetAddress parsed = literal(address);
    return parsed != null && parsed.isLoopbackAddress();
  }

  private static String normalize(String candidate) {
    InetAddress parsed = literal(candidate);
    return parsed == null ? null : parsed.getHostAddress();
  }

  /** Parses an IP literal without ever asking DNS for a host name. */
  private static InetAddress literal(String value) {
    if (value == null || value.isEmpty()) {
      return null;
    }
    if (!isIpLiteral(value)) {
      return null;
    }
    try {
      return InetAddress.getByName(value);
    } catch (UnknownHostException e) {
      return null;
    }
  }

  private static boolean isIpLiteral(String value) {
    boolean hasColon = false;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == ':') {
        hasColon = true;
      } else if (!(c >= '0' && c <= '9')
          && !(c >= 'a' && c <= 'f')
          && !(c >= 'A' && c <= 'F')
          && c != '.'
          && c != '%') {
        return false;
      }
    }
    // A host name always has a letter outside the IPv6 hex range; letters a-f are only valid in an
    // address that also has a colon. This rejects "localhost" and DNS names before getByName.
    return hasColon || value.chars().allMatch(c -> c >= '0' && c <= '9' || c == '.');
  }
}
