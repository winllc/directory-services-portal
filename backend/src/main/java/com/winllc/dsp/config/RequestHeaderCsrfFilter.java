package com.winllc.dsp.config;

import com.winllc.dsp.audit.AccessDenials;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * CSRF defence: state-changing API requests must carry {@code X-DSP-Request: 1}. Browsers
 * cannot add custom headers to cross-site requests without a CORS preflight (which this API
 * never approves), and the session cookie is SameSite=Strict as a second layer.
 */
public class RequestHeaderCsrfFilter extends OncePerRequestFilter {
  public static final String HEADER = "X-DSP-Request";
  private static final Set<String> SAFE = Set.of("GET", "HEAD", "OPTIONS", "TRACE");
  /** The SAML assertion consumer service of a registration, {@code .../acs/{registrationId}}. */
  private static final org.springframework.security.web.util.matcher.RequestMatcher SAML_ACS =
      ApiPaths.matcher(com.winllc.dsp.sso.SsoSecurity.SAML_ACS + "*");

  private final AccessDenials denials;

  public RequestHeaderCsrfFilter(AccessDenials denials) {
    this.denials = denials;
  }

  /**
   * The SAML IdP's response is a cross-site form post (it can't carry the header); it is bound to
   * this browser's sign-in request instead (its InResponseTo, RelayState and the DSP_SSO cookie).
   * Paths are read as the authorization rules read them ({@link ApiPaths}): the header is required
   * on {@code /%61pi/...} as on {@code /api/...}.
   */
  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !ApiPaths.api(request) || SAFE.contains(request.getMethod()) || SAML_ACS.matches(request);
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    if (!"1".equals(request.getHeader(HEADER))) {
      if (denials != null) denials.denied(request, "csrf", "Missing request verification header");
      JsonErrors.write(response, HttpServletResponse.SC_FORBIDDEN, "Missing request verification header");
      return;
    }
    chain.doFilter(request, response);
  }
}
