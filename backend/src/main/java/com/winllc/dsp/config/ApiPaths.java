package com.winllc.dsp.config;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * Which requests a security filter applies to, decided as the authorization rules and the router
 * decide: by the path with its percent-escapes read, segment by segment. A test of the request line
 * as it was sent ({@code getRequestURI().startsWith("/api/")}) doesn't see {@code /%61pi/auth/logout},
 * which is routed and authorized as {@code /api/auth/logout}: a filter deciding that way stands
 * aside for it.
 */
public final class ApiPaths {
  private static final RequestMatcher API = matcher("/api/**");
  private static final RequestMatcher AUTH = matcher("/api/auth/**");

  private ApiPaths() {}

  /** Matches as {@code requestMatchers(pattern)} of the authorization rules does. */
  public static RequestMatcher matcher(String pattern) {
    return PathPatternRequestMatcher.withDefaults().matcher(pattern);
  }

  /** A request of the API: everything the rules for {@code /api/**} cover. */
  public static boolean api(HttpServletRequest request) {
    return API.matches(request);
  }

  /**
   * The path as the client sent it, percent-escapes and all, for the audit record of a refusal
   * (which should show what was sent). Never to decide anything by: use a {@link #matcher}.
   */
  public static String asSent(HttpServletRequest request) {
    return request.getRequestURI();
  }

  /** A request of the sign-in endpoints, {@code /api/auth/**}. */
  public static boolean auth(HttpServletRequest request) {
    return AUTH.matches(request);
  }
}
