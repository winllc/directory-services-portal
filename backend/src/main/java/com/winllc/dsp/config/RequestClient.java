package com.winllc.dsp.config;

import com.winllc.dsp.util.AddressBlocks;
import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/**
 * Who sent a request, read in one way by everything that limits, counts or records by client.
 *
 * <p>The address is the one the servlet container reports once the forwarded-header filters have
 * run: the peer, or what a trusted web tier passed on ({@link TrustedForwardedHeaderFilter}). A
 * limit keyed by anything else (a header read directly, the address as one caller happens to
 * format it) counts the same client differently from its neighbours, which is how the invalid-token
 * limit came to miss the IPv6 grouping the sign-in limit had (P2-SEC-06). {@code RequestRulesTest}
 * keeps other classes from reading the address themselves.
 */
public final class RequestClient {
  /** Characters of an IP address literal; anything else is not parsed, so no name is ever looked up. */
  private static final Pattern LITERAL = Pattern.compile("[0-9A-Fa-f:.]+");

  private RequestClient() {}

  /** The client's address, as it is recorded in audit events. A forwarded IPv6 address comes in brackets. */
  public static String address(HttpServletRequest request) {
    return request.getRemoteAddr();
  }

  /** Whom per-client limits count this request against ({@link #limitKey(String)}). */
  public static String limitKey(HttpServletRequest request) {
    return limitKey(address(request));
  }

  /**
   * Whom per-client limits count an address against: the address for IPv4, the /64 for IPv6 (where
   * one client can usually pick any address in its /64).
   */
  public static String limitKey(String address) {
    if (address == null || address.indexOf(':') < 0) return address == null ? "unknown" : address;
    return AddressBlocks.of(address);
  }

  /** The literal without the brackets a forwarded IPv6 address comes in, and without a zone. */
  public static String bare(String address) {
    if (address == null) return null;
    String a = address.strip();
    if (a.startsWith("[") && a.endsWith("]")) a = a.substring(1, a.length() - 1);
    int zone = a.indexOf('%');
    return zone >= 0 ? a.substring(0, zone) : a;
  }

  /** Loopback, IPv4 private ranges or IPv6 unique-local; only literals are parsed (no lookup). */
  public static boolean privateAddress(String address) {
    String literal = bare(address);
    if (literal == null || literal.isEmpty() || !LITERAL.matcher(literal).matches()) return false;
    try {
      InetAddress a = InetAddress.getByName(literal);
      byte[] b = a.getAddress();
      boolean uniqueLocal = b.length == 16 && (b[0] & 0xfe) == 0xfc;
      return a.isLoopbackAddress() || a.isSiteLocalAddress() || uniqueLocal;
    } catch (UnknownHostException e) {
      return false;
    }
  }
}
