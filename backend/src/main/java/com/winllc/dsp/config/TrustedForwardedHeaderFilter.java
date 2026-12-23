package com.winllc.dsp.config;

import com.winllc.dsp.util.LogSafe;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.web.util.matcher.IpAddressMatcher;
import org.springframework.web.filter.ForwardedHeaderFilter;

/**
 * Honours {@code Forwarded} and {@code X-Forwarded-*} only from the portal's web tier or a listed
 * proxy (P2-INF-01).
 *
 * <p>With {@code SERVER_FORWARD_HEADERS_STRATEGY=framework} Spring takes the client's address,
 * scheme and host from those headers, whoever sent them. The web tier overwrites them, so that is
 * right as long as only the web tier reaches the API; nothing in the API made sure of it. Anyone
 * who reached the API port itself (another pod in a cluster without a NetworkPolicy, a process on
 * the host of a native installation) chose the address the sign-in limits, the lockout and the
 * audit trail saw.
 *
 * <p>A request's forwarded headers are honoured when
 * <ul>
 *   <li>it carries the proxy secret ({@code X-DSP-Proxy-Secret}: the value of
 *       {@code X509_PROXY_SECRET_FILE} or {@code X509_PROXY_SECRET}, which the packaged web tier
 *       sends with every request), or
 *   <li>its peer is listed in {@code API_TRUSTED_PROXIES} (a proxy of the installation's own in
 *       front of the API that cannot send the secret), or
 *   <li>neither a secret nor a list is configured: as before (the startup log warns).
 * </ul>
 * From anyone else they are removed, and the request is seen as coming from its peer.
 */
public class TrustedForwardedHeaderFilter extends ForwardedHeaderFilter {
  private static final Logger log = LoggerFactory.getLogger(TrustedForwardedHeaderFilter.class);
  /** As ClientCertificateExtractor.PROXY_SECRET_HEADER. */
  public static final String PROXY_SECRET_HEADER = "X-DSP-Proxy-Secret";
  /** How long the secret read from its file is used before the file is read again. */
  static final long SECRET_KEPT_NANOS = TimeUnit.SECONDS.toNanos(30);
  /** A peer whose headers are ignored is logged once in this time. */
  static final long WARN_EVERY_NANOS = TimeUnit.MINUTES.toNanos(10);
  static final int MAX_WARNED = 1_000;

  /** The secret as last read: its digest, or null when none is configured; unreadable = configured but not read. */
  private record Secret(byte[] digest, boolean unreadable, long readAtNanos) {}

  /** Removes the headers without using them. */
  private static final class RemoveOnly extends ForwardedHeaderFilter {
    RemoveOnly() {
      setRemoveOnly(true);
    }

    void run(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
      doFilterInternal(request, response, chain);
    }
  }

  private final Supplier<String> secretSource;
  private final List<Proxy> proxies;
  private final RemoveOnly removeOnly = new RemoveOnly();
  private final Map<String, Long> warned = new ConcurrentHashMap<>();
  private volatile Secret secret;

  /**
   * @param secretSource the proxy secret, or null when none is configured; may throw when its file can't be read
   * @param trustedProxies addresses or CIDR ranges of other proxies whose headers are honoured
   */
  public TrustedForwardedHeaderFilter(Supplier<String> secretSource, List<String> trustedProxies) {
    this.secretSource = secretSource;
    this.proxies = trustedProxies.stream().map(range -> new Proxy(new IpAddressMatcher(range), range.indexOf(':') >= 0)).toList();
  }

  /** A listed proxy address or range, and whether it is an IPv6 one. */
  private record Proxy(IpAddressMatcher matcher, boolean v6) {}

  /** Whether anything limits whose headers are honoured (else every peer's are, as before). */
  public boolean restricted() {
    Secret s = secret();
    return s.digest() != null || s.unreadable() || !proxies.isEmpty();
  }

  private Secret secret() {
    Secret s = secret;
    long now = System.nanoTime();
    if (s != null && now - s.readAtNanos() < SECRET_KEPT_NANOS) return s;
    Secret read;
    try {
      String value = secretSource.get();
      read = new Secret(value == null || value.isBlank() ? null : sha256(value.trim()), false, now);
    } catch (RuntimeException e) {
      // Configured, but not readable now: nobody is taken for the web tier until it is.
      if (s == null || !s.unreadable()) log.warn("Cannot read the proxy secret, so forwarded headers are honoured only from API_TRUSTED_PROXIES: {}", LogSafe.of(e.getMessage()));
      read = new Secret(null, true, now);
    }
    secret = read;
    return read;
  }

  private static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The address of the connection itself, whatever wraps the request. */
  private static String peer(HttpServletRequest request) {
    ServletRequest current = request;
    while (current instanceof ServletRequestWrapper wrapper) current = wrapper.getRequest();
    return current.getRemoteAddr();
  }

  /** Whether this request's forwarded headers are honoured. */
  boolean trusted(HttpServletRequest request) {
    Secret s = secret();
    if (s.digest() == null && !s.unreadable() && proxies.isEmpty()) return true;
    String presented = request.getHeader(PROXY_SECRET_HEADER);
    // Digests of equal length, so the time taken says nothing about the expected value.
    if (s.digest() != null && presented != null && MessageDigest.isEqual(s.digest(), sha256(presented.trim()))) return true;
    String peer = peer(request);
    if (peer == null) return false;
    boolean peerV6 = peer.indexOf(':') >= 0;
    for (Proxy p : proxies) {
      // Only within one address family: the matcher compares the leading bytes of whatever it is
      // given, so an IPv6 range could match an IPv4 peer with the same first bytes, or fail on it.
      if (p.v6() != peerV6) continue;
      try {
        if (p.matcher().matches(peer)) return true;
      } catch (RuntimeException e) {
        // Not an address the range can be compared with: no match.
      }
    }
    return false;
  }

  private static boolean hasForwardedHeaders(HttpServletRequest request) {
    Enumeration<String> names = request.getHeaderNames();
    while (names != null && names.hasMoreElements()) {
      String n = names.nextElement().toLowerCase(Locale.ROOT);
      if (n.equals("forwarded") || n.startsWith("x-forwarded-")) return true;
    }
    return false;
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    if (trusted(request)) {
      super.doFilterInternal(request, response, chain);
      return;
    }
    if (hasForwardedHeaders(request)) {
      String peer = String.valueOf(peer(request));
      long now = System.nanoTime();
      if (warned.size() >= MAX_WARNED) warned.clear();
      Long last = warned.put(peer, now);
      if (last == null || now - last >= WARN_EVERY_NANOS) {
        log.warn("Ignoring Forwarded/X-Forwarded-* headers from {}: the request did not carry the proxy secret ({}) and the address is"
            + " not in API_TRUSTED_PROXIES. If this is a proxy of yours in front of the API, have it send the secret or list its address.",
            LogSafe.of(peer), PROXY_SECRET_HEADER);
      } else {
        warned.put(peer, last);
      }
    }
    removeOnly.run(request, response, chain);
  }
}
