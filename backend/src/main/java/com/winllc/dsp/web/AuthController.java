package com.winllc.dsp.web;

import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.config.EnsProperties;
import com.winllc.dsp.config.RequestClient;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.service.AuthService;
import com.winllc.dsp.service.ConsentService;
import com.winllc.dsp.service.SessionService;
import com.winllc.dsp.service.SignInLimiter;
import com.winllc.dsp.sso.SsoSecurity;
import com.winllc.dsp.web.dto.LoginRequest;
import com.winllc.dsp.x509.CertificateRejectedException;
import com.winllc.dsp.x509.X509AuthService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
  /** Set on logout so certificate auto-login doesn't immediately sign the user back in. */
  static final String SUPPRESS_AUTO_LOGIN_COOKIE = "DSP_X509_SIGNED_OUT";

  private final AuthService auth;
  private final X509AuthService x509;
  private final SecurityContextRepository contexts;
  private final AuditLog audit;
  private final EnsProperties ens;
  private final ConsentService consent;
  private final SessionService sessions;
  private final SsoSecurity sso;
  private final SignInLimiter signIn;

  public AuthController(AuthService auth, X509AuthService x509, SecurityContextRepository contexts, AuditLog audit, EnsProperties ens,
      ConsentService consent, SessionService sessions, SsoSecurity sso, SignInLimiter signIn) {
    this.sso = sso;
    this.signIn = signIn;
    this.auth = auth;
    this.x509 = x509;
    this.contexts = contexts;
    this.audit = audit;
    this.ens = ens;
    this.consent = consent;
    this.sessions = sessions;
  }

  /**
   * Acknowledge the notice-and-consent banner for this browser session (needed before any sign-in).
   * Each call may start a session, so calls are limited per client ({@link SignInLimiter}).
   */
  @PostMapping("/consent")
  public Map<String, Boolean> acknowledgeConsent(HttpServletRequest request, HttpServletResponse response) {
    signIn.require(request, response, "consent");
    consent.acknowledge(request);
    return Map.of("consentRequired", consent.required(request));
  }

  @PostMapping("/login")
  public Map<String, SessionUser> login(@Valid @RequestBody LoginRequest body, HttpServletRequest request, HttpServletResponse response) {
    // Before anything is recorded or the directory is asked.
    signIn.require(request, response, "password");
    String attempted = body.username().trim();
    consent.requireAcknowledged(request, audit.event("auth.login").anonymous(attempted)
        .target("user", attempted.length() > 128 ? attempted.substring(0, 128) : attempted, null).detail("method", "password"));
    SessionUser user = auth.login(body.directory(), attempted, body.password(), RequestClient.limitKey(request));
    establishSession(user, request, response);
    return Map.of("user", user);
  }

  /** Sign in with the client certificate presented on this request. */
  @PostMapping("/x509")
  public Map<String, SessionUser> loginWithCertificate(HttpServletRequest request, HttpServletResponse response) {
    signIn.require(request, response, "x509");
    consent.requireAcknowledged(request, audit.event("auth.login").anonymous(null).detail("method", "x509"));
    SessionUser user = x509.authenticate(request);
    establishSession(user, request, response);
    setSuppressCookie(request, response, false);
    return Map.of("user", user);
  }

  /**
   * {@code consentRequired}: the banner must be acknowledged again before the next sign-in.
   * {@code redirect}: after a single sign-on with provider sign-out configured, where the browser
   * goes next to sign out at the provider too (the portal's own session has ended already).
   */
  @PostMapping("/logout")
  public Map<String, Object> logout(@AuthenticationPrincipal SessionUser user, HttpServletRequest request, HttpServletResponse response) {
    // Worked out while the session still holds what single logout needs.
    String redirect = sso.signOutUrl(user, request);
    if (user != null) {
      audit.event("auth.logout").by(user).directory(user.directory()).target("user", user.dn(), user.displayName())
          .detail("providerLogout", redirect != null).success();
    }
    HttpSession session = request.getSession(false);
    if (session != null) {
      sessions.signingOut(session);
      session.invalidate();
    }
    SecurityContextHolder.clearContext();
    if (x509.enabled()) setSuppressCookie(request, response, true);
    Map<String, Object> body = new HashMap<>();
    body.put("ok", true);
    body.put("consentRequired", consent.enabled());
    if (redirect != null) body.put("redirect", redirect);
    return body;
  }

  /** SAML single logout: the IdP returns the browser here; it goes on to the login page. */
  @GetMapping(SsoSecurity.SAML_LOGOUT_PATH)
  public void samlLogoutReturn(HttpServletRequest request, HttpServletResponse response) throws java.io.IOException {
    sso.singleLogoutReturn(request, response);
  }

  /**
   * Current session; {@code user} is null when signed out. With certificate auto-login enabled,
   * a browser presenting a valid certificate is signed in here transparently, once the
   * notice-and-consent banner (if enabled) has been acknowledged, and only when the portal's own
   * page asks ({@link #ownPage}). {@code consentRequired}: the banner must be acknowledged before
   * signing in.
   */
  @GetMapping("/me")
  public Map<String, Object> me(@AuthenticationPrincipal SessionUser user, HttpServletRequest request, HttpServletResponse response) {
    Map<String, Object> body = new HashMap<>();
    SessionUser current = user;
    boolean consentRequired = current == null && consent.required(request);
    if (current == null && !consentRequired && ownPage(request) && x509.available() && autoLoginAllowed(request) && x509.hasCertificate(request)) {
      // Counted as a certificate sign-in; over the limit the page shows why, instead of failing.
      long wait = signIn.admit(request, "x509");
      if (wait > 0) {
        body.put("certificateError", SignInLimiter.refusal(wait));
      } else {
        try {
          current = x509.authenticate(request);
          establishSession(current, request, response);
        } catch (CertificateRejectedException e) {
          body.put("certificateError", e.getMessage());
        }
      }
    }
    body.put("user", current);
    body.put("consentRequired", consentRequired);
    return body;
  }

  /**
   * Whether a GET of {@code /me} comes from the portal's own page: only then may it sign in with a
   * certificate. A request another site's page makes (an image, a link, a form) must not start a
   * session, which would also end the user's real one under the per-user session limit. The web
   * client marks its requests with {@code X-DSP-Request}, which another site can't add without a
   * CORS preflight the portal never grants; browsers also say {@code Sec-Fetch-Site: same-origin}.
   */
  static boolean ownPage(HttpServletRequest request) {
    return "1".equals(request.getHeader("X-DSP-Request")) || "same-origin".equals(request.getHeader("Sec-Fetch-Site"));
  }

  private boolean autoLoginAllowed(HttpServletRequest request) {
    if (!x509Props().isAutoLogin()) return false;
    Cookie[] cookies = request.getCookies();
    if (cookies == null) return true;
    for (Cookie c : cookies) if (SUPPRESS_AUTO_LOGIN_COOKIE.equals(c.getName())) return false;
    return true;
  }

  private com.winllc.dsp.config.PortalProperties.X509 x509Props() {
    return x509.properties();
  }

  private void setSuppressCookie(HttpServletRequest request, HttpServletResponse response, boolean suppress) {
    ResponseCookie cookie = ResponseCookie.from(SUPPRESS_AUTO_LOGIN_COOKIE, suppress ? "1" : "")
        .path("/")
        .httpOnly(true)
        .sameSite("Strict")
        // As the session cookie: Secure over TLS, or always with ENS_COOKIE_SECURE.
        .secure(request.isSecure() || ens.getCookie().isSecure())
        .maxAge(suppress ? -1 : 0)
        .build();
    response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
  }

  private void establishSession(SessionUser user, HttpServletRequest request, HttpServletResponse response) {
    // A fresh session id, the security context, then idle and absolute timeouts, the
    // concurrent-session limit and group refresh.
    sessions.establish(user, request, response);
  }
}
