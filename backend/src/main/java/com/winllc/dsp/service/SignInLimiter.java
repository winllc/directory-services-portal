package com.winllc.dsp.service;

import com.winllc.dsp.audit.AccessDenials;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.integration.ApiRateLimiter;
import com.winllc.dsp.util.AddressBlocks;
import com.winllc.dsp.util.LogSafe;
import com.winllc.dsp.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Admission control for sign-in: a token bucket per client ({@link #clientKey}) of
 * {@code LOGIN_RATE_LIMIT_PER_MINUTE} attempts a minute, whatever the user name, checked before an
 * attempt writes anything (audit event, failure count) or reaches the directory. Password and
 * certificate sign-ins share one bucket; acknowledging the consent banner (which starts a session)
 * has its own. With the shared database the buckets hold across replicas ({@link ApiRateLimiter}).
 *
 * <p>A refused attempt is audited as a failed {@code auth.login}, collapsed per network block and
 * minute by {@link AccessDenials}, so a flood writes a bounded number of events.
 */
@Component
public class SignInLimiter {
  private static final Logger log = LoggerFactory.getLogger(SignInLimiter.class);
  static final String MESSAGE = "Too many sign-in attempts from this address";

  private final ApiRateLimiter limiter;
  private final PortalProperties props;
  private final AccessDenials denials;
  private volatile Instant lastProxyWarning = Instant.EPOCH;

  public SignInLimiter(ApiRateLimiter limiter, PortalProperties props, AccessDenials denials) {
    this.limiter = limiter;
    this.props = props;
    this.denials = denials;
  }

  /**
   * Whom per-client limits count a request against: the address for IPv4, the /64 for IPv6 (where
   * one client can usually pick any address in its /64).
   */
  public static String clientKey(String address) {
    if (address == null || address.indexOf(':') < 0) return address == null ? "unknown" : address;
    return AddressBlocks.of(address);
  }

  /**
   * Takes one attempt from the client's bucket: 0 when it may go ahead, otherwise the seconds to
   * wait (the refusal is audited). {@code method}: password or x509, or consent.
   */
  public long admit(HttpServletRequest request, String method) {
    int perMinute = props.getLogin().getRateLimitPerMinute();
    if (perMinute <= 0) return 0;
    String client = clientKey(request.getRemoteAddr());
    String bucket = ("consent".equals(method) ? "consent:" : "sign-in:") + client;
    long wait = limiter.acquireShared(bucket, perMinute);
    if (wait > 0) {
      if ("consent".equals(method)) denials.denied(request, "rate_limited", MESSAGE);
      else denials.signInRefused(request, method, MESSAGE);
      warnIfProxy(request.getRemoteAddr(), perMinute);
    }
    return wait;
  }

  /** As {@link #admit}, refusing with 429 (and Retry-After) when the client must wait. */
  public void require(HttpServletRequest request, HttpServletResponse response, String method) {
    long wait = admit(request, method);
    if (wait > 0) {
      response.setHeader("Retry-After", Long.toString(wait));
      throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, refusal(wait), "rate_limited");
    }
  }

  /** What to tell a client that must wait {@code seconds}. */
  public static String refusal(long seconds) {
    return MESSAGE + ". Try again in " + seconds + (seconds == 1 ? " second." : " seconds.");
  }

  /**
   * A private or loopback address reaching the limit is most likely a proxy in front of the web
   * tier that it doesn't see past: then every user shares that proxy's bucket. Warned about at most
   * once an hour.
   */
  private void warnIfProxy(String address, int perMinute) {
    Instant now = Instant.now();
    if (Duration.between(lastProxyWarning, now).compareTo(Duration.ofHours(1)) < 0 || !privateAddress(address)) return;
    lastProxyWarning = now;
    log.warn("Sign-in attempts from {} reached the limit of {} a minute (LOGIN_RATE_LIMIT_PER_MINUTE). That is a private"
        + " address: if it is a proxy in front of the web tier (an ingress controller, a load balancer), every user behind it"
        + " shares the limit. Set WEB_TRUSTED_PROXIES (Helm: web.trustedProxies) to its address so the web tier takes the"
        + " client's address from X-Forwarded-For.", LogSafe.of(address), perMinute);
  }

  /** Loopback, IPv4 private ranges or IPv6 unique-local; only literals are parsed (no lookup). */
  static boolean privateAddress(String address) {
    if (address == null || address.isEmpty() || !address.matches("[0-9A-Fa-f:.]+")) return false;
    try {
      InetAddress a = InetAddress.getByName(address);
      byte[] b = a.getAddress();
      boolean uniqueLocal = b.length == 16 && (b[0] & 0xfe) == 0xfc;
      return a.isLoopbackAddress() || a.isSiteLocalAddress() || uniqueLocal;
    } catch (UnknownHostException e) {
      return false;
    }
  }
}
