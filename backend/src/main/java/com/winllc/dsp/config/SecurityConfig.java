package com.winllc.dsp.config;

import com.winllc.dsp.audit.AccessDenials;
import com.winllc.dsp.integration.ApiRateLimiter;
import com.winllc.dsp.integration.ApiTokenFilter;
import com.winllc.dsp.integration.ApiTokenOwners;
import com.winllc.dsp.integration.ApiTokens;
import com.winllc.dsp.integration.IntegrationApi;
import com.winllc.dsp.integration.IntegrationProperties;
import com.winllc.dsp.service.SessionService;
import com.winllc.dsp.service.SignInLimiter;
import com.winllc.dsp.sso.SsoSecurity;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;

/**
 * Session-based security. Authentication happens in {@code AuthController} (LDAP bind); the
 * resulting {@code SessionUser} is stored in the HTTP session. Administrators get ROLE_ADMIN.
 *
 * <p>The SIEM pull API ({@code /api/audit/**}) has its own chain: no session, no CSRF header; its
 * controller checks the {@code Authorization: Bearer} audit token. So has the integration API
 * ({@code /api/v1/**}): only an API token authenticates there ({@link ApiTokenFilter}), never a
 * session cookie, which is why it needs no CSRF header. Every 403 is audited ({@link AccessDenials}).
 *
 * <p>Both chains send the ENS baseline security headers. The web tier (nginx) sends the same set
 * for the client's pages and replaces these on {@code /api} responses.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {
  /** The ENS baseline policy. The API serves no scripts or pages of its own, so it needs no nonce. */
  public static final String CONTENT_SECURITY_POLICY = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
      + "img-src 'self' data:; font-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'self'; "
      + "form-action 'self'; object-src 'none'";
  public static final String PERMISSIONS_POLICY = "camera=(), microphone=(), geolocation=(), payment=()";
  static final long HSTS_MAX_AGE_SECONDS = 31_536_000;

  /**
   * CSP (report-only with ENS_CSP_REPORT_ONLY), HSTS on secure requests (direct TLS, or
   * X-Forwarded-Proto with the framework forward-headers strategy), nosniff, DENY framing, the
   * referrer and permissions policies.
   */
  static Customizer<HeadersConfigurer<HttpSecurity>> baselineHeaders(EnsProperties ens) {
    return h -> {
      h.frameOptions(f -> f.deny())
          .contentTypeOptions(Customizer.withDefaults())
          .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
          .httpStrictTransportSecurity(hsts -> hsts.includeSubDomains(true).maxAgeInSeconds(HSTS_MAX_AGE_SECONDS))
          .addHeaderWriter(new StaticHeadersWriter("Permissions-Policy", PERMISSIONS_POLICY))
          .addHeaderWriter((request, response) -> response.setHeader(
              ens.getCsp().isReportOnly() ? "Content-Security-Policy-Report-Only" : "Content-Security-Policy", CONTENT_SECURITY_POLICY));
    };
  }

  @Bean
  SecurityContextRepository securityContextRepository() {
    return new HttpSessionSecurityContextRepository();
  }

  /** The integration API: API tokens only, stateless; its OpenAPI document is public. */
  @Bean
  @Order(0)
  SecurityFilterChain integrationApiFilterChain(HttpSecurity http, EnsProperties ens, ApiTokens tokens, ApiTokenOwners owners,
      ApiRateLimiter limiter, IntegrationProperties props, AccessDenials denials, SignInLimiter clients) throws Exception {
    http
        .securityMatcher(IntegrationApi.BASE + "/**")
        .csrf(AbstractHttpConfigurer::disable)
        .formLogin(AbstractHttpConfigurer::disable)
        .httpBasic(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable)
        .requestCache(AbstractHttpConfigurer::disable)
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .securityContext(sc -> sc.securityContextRepository(new NullSecurityContextRepository()))
        .addFilterAfter(new ApiTokenFilter(tokens, owners, limiter, props, denials, clients), SecurityContextHolderFilter.class)
        .authorizeHttpRequests(auth -> auth
            .requestMatchers(HttpMethod.GET, IntegrationApi.OPENAPI_PATH, IntegrationApi.OPENAPI_PATH + ".yaml").permitAll()
            .anyRequest().hasAuthority(ApiTokenFilter.ROLE))
        .exceptionHandling(e -> e
            .authenticationEntryPoint((req, res, ex) -> JsonErrors.write(res, 401, "API token required", "token_required"))
            .accessDeniedHandler((req, res, ex) -> {
              denials.denied(req, "forbidden", "Access denied");
              JsonErrors.write(res, 403, "Access denied");
            }))
        .headers(baselineHeaders(ens));
    return http.build();
  }

  @Bean
  @Order(1)
  SecurityFilterChain auditApiFilterChain(HttpSecurity http, EnsProperties ens) throws Exception {
    http
        .securityMatcher("/api/audit/**")
        .csrf(AbstractHttpConfigurer::disable)
        .formLogin(AbstractHttpConfigurer::disable)
        .httpBasic(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable)
        .requestCache(AbstractHttpConfigurer::disable)
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .securityContext(sc -> sc.securityContextRepository(new NullSecurityContextRepository()))
        // The pull itself checks its bearer token. Nothing else under /api/audit is let through:
        // an endpoint added there later would otherwise be public (SEC-18).
        .authorizeHttpRequests(auth -> auth
            .requestMatchers(org.springframework.http.HttpMethod.GET, "/api/audit/events").permitAll()
            .requestMatchers(org.springframework.http.HttpMethod.HEAD, "/api/audit/events").permitAll()
            .anyRequest().denyAll())
        .headers(baselineHeaders(ens));
    return http.build();
  }

  @Bean
  @Order(2)
  SecurityFilterChain securityFilterChain(HttpSecurity http, SecurityContextRepository contexts, AccessDenials denials, EnsProperties ens,
      SessionService sessions, SsoSecurity sso) throws Exception {
    http
        // Replaced by RequestHeaderCsrfFilter (custom header + SameSite=Strict cookie).
        .csrf(AbstractHttpConfigurer::disable)
        .formLogin(AbstractHttpConfigurer::disable)
        .httpBasic(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable)
        .securityContext(sc -> sc.securityContextRepository(contexts))
        // The client is a single-page app: nothing resumes a saved request after sign-in, so none
        // is kept in the session.
        .requestCache(AbstractHttpConfigurer::disable)
        .addFilterAfter(new RequestHeaderCsrfFilter(denials), SecurityContextHolderFilter.class)
        // Idle and absolute timeouts, concurrent sessions and group refresh, before authorization.
        .addFilterAfter(new SessionControlFilter(sessions), RequestHeaderCsrfFilter.class)
        .authorizeHttpRequests(auth -> auth
            .requestMatchers(HttpMethod.POST, "/api/auth/login", "/api/auth/x509", "/api/auth/logout", "/api/auth/consent").permitAll()
            .requestMatchers(HttpMethod.GET, "/api/auth/me", "/api/info", "/api/health").permitAll()
            // Single sign-on: starting it, the provider's answer and the SAML metadata.
            .requestMatchers("/api/auth/sso/**").permitAll()
            .requestMatchers("/api/admin/**").hasRole("ADMIN")
            .requestMatchers("/api/**").authenticated()
            .anyRequest().permitAll())
        .exceptionHandling(e -> e
            .authenticationEntryPoint((req, res, ex) -> JsonErrors.write(res, 401, "Authentication required"))
            .accessDeniedHandler((req, res, ex) -> {
              denials.denied(req, "role_required", "Administrator access required");
              JsonErrors.write(res, 403, "Administrator access required");
            }))
        .headers(baselineHeaders(ens));
    // OIDC and SAML sign-in when configured (nothing otherwise).
    sso.apply(http);
    return http.build();
  }
}
