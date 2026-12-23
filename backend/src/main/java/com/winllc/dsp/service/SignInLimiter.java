package com.winllc.dsp.service;

import com.winllc.dsp.audit.AccessDenials;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.config.RequestClient;
import com.winllc.dsp.integration.ApiRateLimiter;
import com.winllc.dsp.util.LogSafe;
import com.winllc.dsp.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.function.Consumer;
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
   * Takes one attempt from the client's bucket: 0 when it may go ahead, otherwise the seconds to
   * wait (the refusal is audited). {@code method}: password or x509, or consent.
   */
  public long admit(HttpServletRequest request, String method) {
    int perMinute = props.getLogin().getRateLimitPerMinute();
    if (perMinute <= 0) return 0;
    boolean consent = "consent".equals(method);
    return admit(request, consent ? "consent" : "sign-in", perMinute, r -> {
      if (consent) denials.denied(r, "rate_limited", MESSAGE);
      else denials.signInRefused(r, method, MESSAGE);
    });
  }

  /**
   * The one way a request is counted against its client ({@link RequestClient#limitKey}): takes one
   * of {@code perMinute} a minute from the client's bucket of {@code kind}, across replicas with the
   * shared database. 0 when the request may go ahead; otherwise the seconds to wait, after
   * {@code refused} has put the refusal in the audit trail.
   *
   * <p>Every limit on what a client can send without signing in goes through here, so that none
   * counts by a different key or refuses without a record, as the single sign-on endpoints and the
   * invalid-token limit once did (P2-SEC-03, P2-SEC-06). {@code refused} is required for that
   * reason: record through {@link AccessDenials}, which collapses a flood into a bounded number of
   * events.
   */
  public long admit(HttpServletRequest request, String kind, int perMinute, Consumer<HttpServletRequest> refused) {
    Objects.requireNonNull(refused, "how the refusal is audited");
    long wait = limiter.acquireShared(kind + ":" + RequestClient.limitKey(request), perMinute);
    if (wait > 0) {
      refused.accept(request);
      warnIfProxy(RequestClient.address(request), kind, perMinute);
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
   * A private or loopback address reaching a limit is most likely a proxy in front of the web
   * tier that it doesn't see past: then every user shares that proxy's bucket. Warned about at most
   * once an hour.
   */
  private void warnIfProxy(String address, String kind, int perMinute) {
    Instant now = Instant.now();
    if (Duration.between(lastProxyWarning, now).compareTo(Duration.ofHours(1)) < 0 || !RequestClient.privateAddress(address)) return;
    lastProxyWarning = now;
    log.warn("Requests from {} reached the per-address limit of {} a minute ({}: {}). That is a private"
        + " address: if it is a proxy in front of the web tier (an ingress controller, a load balancer), every user behind it"
        + " shares the limit. Set WEB_TRUSTED_PROXIES (Helm: web.trustedProxies) to its address so the web tier takes the"
        + " client's address from X-Forwarded-For.", LogSafe.of(address), perMinute, kind, setting(kind));
  }

  /** The setting that holds the limit of a kind, for the warning. */
  private static String setting(String kind) {
    return switch (kind) {
      case "bad-token" -> "API_FAILED_TOKEN_LIMIT_PER_MINUTE";
      case "sso-start", "sso-return" -> "SSO_START_LIMIT_PER_MINUTE";
      default -> "LOGIN_RATE_LIMIT_PER_MINUTE";
    };
  }
}
