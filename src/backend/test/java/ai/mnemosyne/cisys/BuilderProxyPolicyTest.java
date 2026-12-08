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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The builder API only trusts forwarded transport headers from an explicitly configured proxy. */
class BuilderProxyPolicyTest {
  private static final String PROXY = "192.0.2.10";
  private static final String REMOTE = "198.51.100.20";

  @Test
  void plainHttpFromANonLoopbackAddressIsRejected() {
    assertFalse(
        BuilderProxyPolicy.transportAllowed(true, false, "http", REMOTE, null, PROXY),
        "a direct plain-HTTP request from a remote address must not be accepted");
  }

  @Test
  void forwardedHttpsFromAConfiguredProxyIsAccepted() {
    assertTrue(
        BuilderProxyPolicy.transportAllowed(true, false, "http", PROXY, "https", PROXY),
        "a TLS-terminating proxy may forward HTTPS over its private hop");
  }

  @Test
  void forwardedHttpsFromAnUntrustedAddressIsIgnored() {
    assertFalse(
        BuilderProxyPolicy.transportAllowed(true, false, "http", REMOTE, "https", PROXY),
        "a spoofed X-Forwarded-Proto must not bypass the TLS requirement");
    assertFalse(
        BuilderProxyPolicy.transportAllowed(true, false, "http", REMOTE, "https", ""),
        "forwarded headers are not trusted without a configured proxy");
  }

  @Test
  void forwardedHttpFromAConfiguredProxyIsStillRejected() {
    assertFalse(BuilderProxyPolicy.transportAllowed(true, false, "http", PROXY, "http", PROXY));
  }

  @Test
  void aClientSuppliedForwardedProtoCannotOverrideTheProxysValue() {
    // A client can send X-Forwarded-Proto; the trusted proxy appends its own value on the right.
    assertFalse(
        BuilderProxyPolicy.transportAllowed(true, false, "http", PROXY, "https, http", PROXY),
        "the proxy appended http, so the hop is plain HTTP despite the client's https prefix");
    assertTrue(
        BuilderProxyPolicy.transportAllowed(true, false, "http", PROXY, "http, https", PROXY),
        "the proxy appended https, so the hop is HTTPS");
  }

  @Test
  void loopbackAndDirectHttpsAreAccepted() {
    assertTrue(BuilderProxyPolicy.transportAllowed(true, false, "http", "127.0.0.1", null, ""));
    assertTrue(BuilderProxyPolicy.transportAllowed(true, false, "http", "::1", null, ""));
    assertTrue(BuilderProxyPolicy.transportAllowed(true, false, "https", REMOTE, null, ""));
  }

  @Test
  void insecureModeAndDisabledTlsAcceptEverything() {
    assertTrue(BuilderProxyPolicy.transportAllowed(false, false, "http", REMOTE, null, ""));
    assertTrue(BuilderProxyPolicy.transportAllowed(true, true, "http", REMOTE, null, ""));
  }

  @Test
  void trustedProxiesAcceptExactAddressesAndCidrRanges() {
    assertTrue(BuilderProxyPolicy.isTrusted(PROXY, PROXY));
    assertTrue(BuilderProxyPolicy.isTrusted("192.0.2.0/24", PROXY));
    assertFalse(BuilderProxyPolicy.isTrusted("192.0.2.0/24", REMOTE));
    assertTrue(BuilderProxyPolicy.isTrusted("2001:db8::/32", "2001:db8::5"));
    assertFalse(BuilderProxyPolicy.isTrusted("2001:db8::/32", "2001:db9::5"));
    assertFalse(BuilderProxyPolicy.isTrusted("not-a-proxy", PROXY));
  }

  @Test
  void clientAddressUsesTheForwardedClientOnlyFromATrustedProxy() {
    assertEquals(
        "203.0.113.7",
        BuilderProxyPolicy.clientAddress(PROXY, "203.0.113.7", PROXY),
        "the proxy's forwarded client address is the rate-limit key");
    assertEquals(
        REMOTE,
        BuilderProxyPolicy.clientAddress(REMOTE, "203.0.113.7", PROXY),
        "an untrusted caller cannot choose its rate-limit bucket");
  }

  @Test
  void clientAddressIgnoresSpoofedEntriesAndProxyAddresses() {
    assertEquals(
        "203.0.113.7",
        BuilderProxyPolicy.clientAddress(PROXY, "203.0.113.7, " + PROXY, PROXY),
        "walk from the right; the last address before the proxy is the client");
    assertEquals(
        PROXY,
        BuilderProxyPolicy.clientAddress(PROXY, "not-an-ip, " + PROXY, PROXY),
        "unparseable values fall back to the socket address");
  }
}
