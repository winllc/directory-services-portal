package com.winllc.dsp.util;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The network block a client address belongs to: its /24 for IPv4 and its /64 for IPv6, the
 * smallest block a single client can usually change addresses within. Used to key per-client
 * limits so that rotating through neighbouring addresses doesn't count as new clients.
 */
public final class AddressBlocks {
  private static final Pattern IPV4 = Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})");
  /** Characters of an IPv6 literal; anything else is not parsed, so no name is ever looked up. */
  private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]+");
  private static final int MAX_OTHER = 64;

  private AddressBlocks() {}

  /**
   * {@code 10.1.2.0/24} for {@code 10.1.2.3}, {@code 2001:db8:1:2:0:0:0:0/64} for any address in
   * that /64. A value that is not an IP address literal is returned as it is (at most 64
   * characters); null or blank gives {@code unknown}.
   */
  public static String of(String address) {
    if (address == null || address.isBlank()) return "unknown";
    String a = address.strip();
    Matcher v4 = IPV4.matcher(a);
    if (v4.matches()) return v4.group(1) + "." + v4.group(2) + "." + v4.group(3) + ".0/24";
    String literal = a.startsWith("[") && a.endsWith("]") ? a.substring(1, a.length() - 1) : a;
    int zone = literal.indexOf('%');
    if (zone >= 0) literal = literal.substring(0, zone);
    if (literal.indexOf(':') >= 0 && IPV6.matcher(literal).matches()) {
      try {
        InetAddress parsed = InetAddress.getByName(literal);
        byte[] bytes = parsed.getAddress();
        if (parsed instanceof Inet4Address) {
          return (bytes[0] & 0xff) + "." + (bytes[1] & 0xff) + "." + (bytes[2] & 0xff) + ".0/24";
        }
        for (int i = 8; i < bytes.length; i++) bytes[i] = 0;
        return InetAddress.getByAddress(bytes).getHostAddress() + "/64";
      } catch (Exception notALiteral) {
        // fall through: keep the value as given
      }
    }
    return a.length() <= MAX_OTHER ? a : a.substring(0, MAX_OTHER);
  }

  /**
   * The block of {@code address} ({@link #of}) and the networks around it that one customer may
   * hold, narrowest first: for IPv6 its /64, its /48 (what a provider usually assigns a site) and
   * its /32 (a provider's own allocation); for anything else the block alone. For limits that must
   * hold against a client with a whole routed prefix, where every request can come from a new /64.
   */
  public static List<String> widening(String address) {
    String block = of(address);
    if (!block.endsWith("/64")) return List.of(block);
    String literal = block.substring(0, block.length() - 3);
    // Only a literal is parsed (no name is looked up): of() returns other values as they came.
    if (literal.indexOf(':') < 0 || !IPV6.matcher(literal).matches()) return List.of(block);
    try {
      byte[] bytes = InetAddress.getByName(literal).getAddress();
      if (bytes.length != 16) return List.of(block);
      return List.of(block, prefix(bytes, 6) + "/48", prefix(bytes, 4) + "/32");
    } catch (Exception notALiteral) {
      return List.of(block);
    }
  }

  private static String prefix(byte[] address, int keep) throws java.net.UnknownHostException {
    byte[] bytes = address.clone();
    for (int i = keep; i < bytes.length; i++) bytes[i] = 0;
    return InetAddress.getByAddress(bytes).getHostAddress();
  }
}
