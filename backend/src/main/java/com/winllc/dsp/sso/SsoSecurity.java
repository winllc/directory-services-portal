package com.winllc.dsp.sso;

import com.winllc.dsp.integration.ApiRateLimiter;
import com.winllc.dsp.service.ConsentService;
import com.winllc.dsp.service.SignInLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.opensaml.saml.saml2.core.Assertion;
import org.opensaml.saml.saml2.core.SubjectConfirmation;
import org.opensaml.saml.saml2.core.SubjectConfirmationData;
import org.opensaml.saml.saml2.assertion.SAML2AssertionValidationParameters;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.saml2.provider.service.web.authentication.Saml2WebSsoAuthenticationFilter;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.OidcUserInfo;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.saml2.core.Saml2Error;
import org.springframework.security.saml2.core.Saml2ErrorCodes;
import org.springframework.security.saml2.core.Saml2ResponseValidatorResult;
import org.springframework.security.saml2.provider.service.authentication.OpenSaml5AuthenticationProvider;
import org.springframework.security.saml2.provider.service.authentication.Saml2AuthenticatedPrincipal;
import org.springframework.security.saml2.provider.service.authentication.Saml2Authentication;
import org.springframework.security.saml2.provider.service.authentication.Saml2AuthenticationException;
import org.springframework.security.saml2.provider.service.authentication.Saml2AuthenticationToken;
import org.springframework.security.saml2.provider.service.registration.RelyingPartyRegistration;
import org.springframework.security.saml2.provider.service.authentication.Saml2ResponseAssertionAccessor;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Adds the configured single sign-on to the API's security chain (nothing when none is):
 *
 * <ul>
 *   <li>OIDC: {@code GET /api/auth/sso/authorize/oidc} redirects to the provider (authorization
 *       code with PKCE, state and nonce); the provider returns to
 *       {@code /api/auth/sso/callback/oidc}. The ID token's signature (the provider's JWKS),
 *       issuer, audience, expiry (60 s skew) and nonce are checked by Spring Security.
 *   <li>SAML: {@code GET /api/auth/sso/saml/authenticate/saml} sends an AuthnRequest; the IdP posts
 *       its response to {@code /api/auth/sso/saml/acs/saml}; this SP's metadata is at
 *       {@code /api/auth/sso/saml/metadata}. The response or every assertion must be signed by the
 *       IdP's metadata key; issuer, audience, recipient, validity (SSO_SAML_CLOCK_SKEW) and
 *       InResponseTo are checked, IdP-initiated responses are refused and each assertion is
 *       accepted once.
 * </ul>
 *
 * Neither starts while the notice-and-consent banner is unacknowledged. Tokens from the provider
 * are not kept: the session holds only the portal user, as for password sign-in.
 */
@Component
public class SsoSecurity {
  public static final String OIDC_START = "/api/auth/sso/authorize/";
  /** Where the OIDC provider sends the browser back, plus the registration id. */
  public static final String OIDC_CALLBACK = "/api/auth/sso/callback/";
  public static final String SAML_START = "/api/auth/sso/saml/authenticate/";
  public static final String SAML_ACS = "/api/auth/sso/saml/acs/";
  /** This SP's SingleLogoutService: where the IdP returns the browser after single logout. */
  public static final String SAML_LOGOUT = "/api/auth/sso/saml/logout";
  /** {@link #SAML_LOGOUT} below {@code /api/auth}. */
  public static final String SAML_LOGOUT_PATH = "/sso/saml/logout";
  /** Where the browser lands after signing out at the provider. */
  public static final String SIGNED_OUT = "/login?signed_out";

  private final SsoProperties props;
  private final SsoRequests requests;
  private final SsoSignIn signIn;
  private final SsoStateStore state;
  private final ConsentService consent;
  private final ApiRateLimiter limiter;
  private final ClientRegistrationRepository oidcClients;
  private final SsoRegistrations.Saml samlParties;

  public SsoSecurity(SsoProperties props, SsoRequests requests, SsoSignIn signIn, SsoStateStore state, ConsentService consent,
      ApiRateLimiter limiter) {
    this.props = props;
    this.requests = requests;
    this.signIn = signIn;
    this.state = state;
    this.consent = consent;
    this.limiter = limiter;
    this.oidcClients = new SsoRegistrations.Oidc(props);
    this.samlParties = new SsoRegistrations.Saml(props);
  }

  /** The sign-in buttons for the login page: id, label and where the browser goes. */
  public record Option(String id, String label, String url) {}

  public List<Option> options() {
    List<Option> out = new ArrayList<>();
    if (props.getOidc().enabled()) {
      out.add(new Option("oidc", label(props.getOidc(), "Sign in with single sign-on"), OIDC_START + SsoRegistrations.OIDC));
    }
    if (props.getSaml().enabled()) {
      out.add(new Option("saml", label(props.getSaml(), "Sign in with SAML single sign-on"), SAML_START + SsoRegistrations.SAML));
    }
    return out;
  }

  private static String label(SsoProperties.Provider p, String fallback) {
    return p.getLabel() == null || p.getLabel().isBlank() ? fallback : p.getLabel().trim();
  }

  /** Adds the configured providers to the chain. */
  public void apply(HttpSecurity http) throws Exception {
    if (!props.enabled()) return;
    http.addFilterAfter(new ConsentGate(), SecurityContextHolderFilter.class);
    if (props.getOidc().enabled()) {
      DefaultOAuth2AuthorizationRequestResolver resolver = new DefaultOAuth2AuthorizationRequestResolver(oidcClients, "/api/auth/sso/authorize");
      // PKCE for confidential clients too (public clients get it anyway).
      resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
      http.oauth2Login(o -> o
          .clientRegistrationRepository(oidcClients)
          .authorizedClientRepository(NO_AUTHORIZED_CLIENTS)
          .loginPage("/login")
          .authorizationEndpoint(a -> a.authorizationRequestResolver(resolver).authorizationRequestRepository(requests.oidc))
          .redirectionEndpoint(r -> r.baseUri(OIDC_CALLBACK + "*"))
          .userInfoEndpoint(u -> u.oidcUserService(this::loadOidcUser))
          // The provider's token is not kept; the success handler signs in the portal user.
          .securityContextRepository(new RequestAttributeSecurityContextRepository())
          .successHandler(signIn.success)
          .failureHandler(signIn.failure));
    }
    if (props.getSaml().enabled()) {
      AuthenticationProvider provider = retryingSignature(samlProvider(), samlParties);
      http.saml2Login(s -> s
          .relyingPartyRegistrationRepository(samlParties)
          .authenticationManager(new ProviderManager(provider))
          .loginPage("/login")
          .authenticationRequestUri(SAML_START + "{registrationId}")
          .loginProcessingUrl(SAML_ACS + "{registrationId}")
          // The SAML token is not kept; the success handler signs in the portal user.
          .withObjectPostProcessor(new ObjectPostProcessor<Saml2WebSsoAuthenticationFilter>() {
            @Override
            public <O extends Saml2WebSsoAuthenticationFilter> O postProcess(O filter) {
              filter.setSecurityContextRepository(new RequestAttributeSecurityContextRepository());
              return filter;
            }
          })
          .successHandler(signIn.success)
          .failureHandler(signIn.failure));
      http.saml2Metadata(m -> m.metadataUrl("/api/auth/sso/saml/metadata"));
    }
  }

  /**
   * The IdP returns the browser here after single logout (a LogoutResponse). The portal's session
   * ended before the browser left, so there is nothing to change: the browser goes on to the
   * login page. A LogoutRequest from the IdP (IdP-initiated logout) is not acted upon either.
   */
  public void singleLogoutReturn(HttpServletRequest request, HttpServletResponse response) throws IOException {
    if (!samlParties.singleLogout()) {
      response.sendError(HttpServletResponse.SC_NOT_FOUND);
      return;
    }
    SsoSignIn.redirect(request, response, SIGNED_OUT);
  }

  // ---------------------------------------------------------------------------
  // OIDC
  // ---------------------------------------------------------------------------

  private final OidcUserService oidcUsers = new OidcUserService();

  private OidcUser loadOidcUser(OidcUserRequest request) {
    OidcUser user = oidcUsers.loadUser(request);
    SsoProperties.Oidc cfg = props.getOidc();
    Object value = user.getAttributes().get(cfg.getUsernameClaim());
    if ("email".equals(cfg.getUsernameClaim()) && !Boolean.TRUE.equals(user.getEmailVerified())) {
      // An unverified address is whatever the user typed at the provider: never an identity.
      throw new SsoSignIn.MappingException("unverified_email", value == null ? null : value.toString(),
          "The provider did not mark the email address as verified (email_verified)");
    }
    Collection<String> groups = strings(user.getAttributes().get(cfg.getGroupsClaim()));
    SsoSignIn.Identity identity = signIn.map("oidc", cfg, value == null ? null : value.toString(), groups);
    return new MappedOidcUser(user, identity);
  }

  /** The provider's user with the portal user it maps to. */
  record MappedOidcUser(OidcUser user, SsoSignIn.Identity identity) implements OidcUser, SsoSignIn.HasIdentity {
    @Override
    public Map<String, Object> getClaims() {
      return user.getClaims();
    }

    @Override
    public OidcUserInfo getUserInfo() {
      return user.getUserInfo();
    }

    @Override
    public OidcIdToken getIdToken() {
      return user.getIdToken();
    }

    @Override
    public Map<String, Object> getAttributes() {
      return user.getAttributes();
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
      return AuthorityUtils.NO_AUTHORITIES;
    }

    @Override
    public String getName() {
      return identity.user().username();
    }
  }

  /** Access and refresh tokens are not needed after sign-in, so none are stored. */
  private static final OAuth2AuthorizedClientRepository NO_AUTHORIZED_CLIENTS = new OAuth2AuthorizedClientRepository() {
    @Override
    public <T extends org.springframework.security.oauth2.client.OAuth2AuthorizedClient> T loadAuthorizedClient(String id,
        org.springframework.security.core.Authentication principal, HttpServletRequest request) {
      return null;
    }

    @Override
    public void saveAuthorizedClient(org.springframework.security.oauth2.client.OAuth2AuthorizedClient client,
        org.springframework.security.core.Authentication principal, HttpServletRequest request, HttpServletResponse response) {}

    @Override
    public void removeAuthorizedClient(String id, org.springframework.security.core.Authentication principal, HttpServletRequest request,
        HttpServletResponse response) {}
  };

  // ---------------------------------------------------------------------------
  // SAML
  // ---------------------------------------------------------------------------

  /**
   * A response whose signature does not check out is checked once more when the IdP's metadata,
   * read again (at most once a minute), has other signing certificates: the IdP rolled its
   * certificate since the metadata was read.
   */
  static AuthenticationProvider retryingSignature(AuthenticationProvider provider, SsoRegistrations.Saml parties) {
    return new AuthenticationProvider() {
      @Override
      public Authentication authenticate(Authentication authentication) {
        try {
          return provider.authenticate(authentication);
        } catch (Saml2AuthenticationException e) {
          if (!(authentication instanceof Saml2AuthenticationToken token) || e.getSaml2Error() == null
              || !Saml2ErrorCodes.INVALID_SIGNATURE.equals(e.getSaml2Error().getErrorCode())) {
            throw e;
          }
          RelyingPartyRegistration fresh = parties.reloadAfterSignatureFailure();
          if (fresh == null) throw e;
          return provider.authenticate(new Saml2AuthenticationToken(fresh, token.getSaml2Response(), token.getAuthenticationRequest()));
        }
      }

      @Override
      public boolean supports(Class<?> authentication) {
        return provider.supports(authentication);
      }
    };
  }

  OpenSaml5AuthenticationProvider samlProvider() {
    SsoProperties.Saml cfg = props.getSaml();
    OpenSaml5AuthenticationProvider provider = new OpenSaml5AuthenticationProvider();
    provider.setAssertionValidator(OpenSaml5AuthenticationProvider.createDefaultAssertionValidatorWithParameters(
        p -> p.put(SAML2AssertionValidationParameters.CLOCK_SKEW, cfg.getClockSkew())));
    var defaults = OpenSaml5AuthenticationProvider.createDefaultResponseValidator();
    provider.setResponseValidator(token -> {
      Saml2ResponseValidatorResult result = defaults.convert(token);
      if (token.getResponse().getInResponseTo() == null) {
        // IdP-initiated (unsolicited) responses are refused: nothing ties them to this browser.
        result = result.concat(new Saml2Error(Saml2ErrorCodes.INVALID_IN_RESPONSE_TO,
            "The response answers no sign-in request of this portal (IdP-initiated sign-in is not accepted)"));
      }
      return result;
    });
    var convert = OpenSaml5AuthenticationProvider.createDefaultResponseAuthenticationConverter();
    provider.setResponseAuthenticationConverter(token -> {
      Saml2Authentication converted = convert.convert(token);
      // Single logout needs the identifiers of the IdP session this assertion belongs to.
      boolean singleLogout = samlParties.singleLogout();
      for (Assertion a : token.getResponse().getAssertions()) {
        if (a.getID() == null || !state.firstUse(a.getID(), expiry(a))) {
          throw new Saml2AuthenticationException(new Saml2Error(Saml2ErrorCodes.INVALID_ASSERTION, "The assertion was already used (replay)"));
        }
      }
      Saml2AuthenticatedPrincipal principal = (Saml2AuthenticatedPrincipal) converted.getPrincipal();
      String value = cfg.getUsernameAttribute().isBlank() ? principal.getName() : principal.getFirstAttribute(cfg.getUsernameAttribute()) instanceof Object o ? o.toString() : null;
      Collection<String> groups = cfg.getGroupsAttribute().isBlank() ? List.of() : strings(principal.getAttribute(cfg.getGroupsAttribute()));
      SamlLogout logout = null;
      if (singleLogout) {
        String nameId = converted.getCredentials() instanceof Saml2ResponseAssertionAccessor a ? a.getNameId() : principal.getName();
        List<String> indexes = converted.getCredentials() instanceof Saml2ResponseAssertionAccessor a ? a.getSessionIndexes()
            : principal.getSessionIndexes();
        String format = null;
        for (Assertion a : token.getResponse().getAssertions()) {
          if (a.getSubject() != null && a.getSubject().getNameID() != null) {
            format = a.getSubject().getNameID().getFormat();
            break;
          }
        }
        logout = new SamlLogout(nameId, format, indexes);
      }
      return new SamlAuthentication(signIn.map("saml", cfg, value, groups), logout);
    });
    return provider;
  }

  // ---------------------------------------------------------------------------
  // Signing out at the provider
  // ---------------------------------------------------------------------------

  /**
   * Where the browser goes next when {@code user} signs out of the portal, to sign out at the
   * provider too: the OIDC provider's end_session_endpoint (SSO_OIDC_PROVIDER_LOGOUT) or the
   * SAML IdP's SingleLogoutService with a signed LogoutRequest (SSO_SAML_SINGLE_LOGOUT). Null
   * when the user didn't sign in through one, it isn't configured, or the provider offers none.
   * Built from the configuration and the provider's metadata only, never from the request. Call
   * before the session ends (SAML needs what it holds).
   */
  public String signOutUrl(com.winllc.dsp.model.SessionUser user, HttpServletRequest request) {
    if (user == null) return null;
    try {
      if ("oidc".equals(user.authMethod()) && props.getOidc().enabled() && props.getOidc().isProviderLogout()) return oidcSignOut();
      if ("saml".equals(user.authMethod()) && samlParties.singleLogout()) {
        jakarta.servlet.http.HttpSession session = request.getSession(false);
        if (session != null && session.getAttribute(SamlLogout.ATTRIBUTE) instanceof SamlLogout logout) return samlSignOut(request, logout);
      }
    } catch (RuntimeException e) {
      org.slf4j.LoggerFactory.getLogger(SsoSecurity.class).warn("Single sign-on: could not prepare signing out at the provider: {}",
          com.winllc.dsp.util.LogSafe.of(e.getMessage()));
    }
    return null;
  }

  private String oidcSignOut() {
    org.springframework.security.oauth2.client.registration.ClientRegistration r = oidcClients.findByRegistrationId(SsoRegistrations.OIDC);
    if (r == null) return null;
    Object endpoint = r.getProviderDetails().getConfigurationMetadata().get("end_session_endpoint");
    if (!(endpoint instanceof String url) || !SsoProperties.secureUrl(url)) return null;
    // client_id rather than id_token_hint: the portal keeps no token from the provider.
    StringBuilder out = new StringBuilder(url).append(url.contains("?") ? '&' : '?').append("client_id=").append(encode(r.getClientId()));
    if (!props.getPublicUrl().isBlank()) out.append("&post_logout_redirect_uri=").append(encode(props.getPublicUrl() + SIGNED_OUT));
    return out.toString();
  }

  private String samlSignOut(HttpServletRequest request, SamlLogout logout) {
    org.springframework.security.saml2.provider.service.authentication.DefaultSaml2AuthenticatedPrincipal principal =
        new org.springframework.security.saml2.provider.service.authentication.DefaultSaml2AuthenticatedPrincipal(logout.nameId(), Map.of(),
            logout.sessionIndexes());
    principal.setRelyingPartyRegistrationId(SsoRegistrations.SAML);
    var resolver = new org.springframework.security.saml2.provider.service.web.authentication.logout.OpenSaml5LogoutRequestResolver(samlParties);
    if (logout.nameIdFormat() != null) resolver.setParametersConsumer(p -> p.getLogoutRequest().getNameID().setFormat(logout.nameIdFormat()));
    var lr = resolver.resolve(request,
        org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(principal, null, AuthorityUtils.NO_AUTHORITIES));
    if (lr == null || lr.getBinding() != org.springframework.security.saml2.provider.service.registration.Saml2MessageBinding.REDIRECT) return null;
    String location = lr.getLocation();
    return location + (location.contains("?") ? "&" : "?") + lr.getParametersQuery();
  }

  private static String encode(String value) {
    return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
  }

  /** How long an assertion id must be remembered: until the assertion could no longer be accepted. */
  private Instant expiry(Assertion a) {
    Instant latest = null;
    if (a.getConditions() != null && a.getConditions().getNotOnOrAfter() != null) latest = a.getConditions().getNotOnOrAfter();
    if (a.getSubject() != null) {
      for (SubjectConfirmation c : a.getSubject().getSubjectConfirmations()) {
        SubjectConfirmationData d = c.getSubjectConfirmationData();
        if (d != null && d.getNotOnOrAfter() != null && (latest == null || d.getNotOnOrAfter().isAfter(latest))) latest = d.getNotOnOrAfter();
      }
    }
    Instant base = latest != null ? latest : Instant.now().plus(java.time.Duration.ofHours(1));
    return base.plus(props.getSaml().getClockSkew());
  }

  static Collection<String> strings(Object claim) {
    if (claim == null) return List.of();
    if (claim instanceof Collection<?> c) return c.stream().filter(java.util.Objects::nonNull).map(Object::toString).toList();
    return List.of(claim.toString());
  }

  /** A SAML sign-in mapped to a portal user (and, with single logout, what it needs). */
  static final class SamlAuthentication extends AbstractAuthenticationToken implements SsoSignIn.HasIdentity {
    private final SsoSignIn.Identity identity;
    private final SamlLogout logout;

    SamlAuthentication(SsoSignIn.Identity identity, SamlLogout logout) {
      super(AuthorityUtils.NO_AUTHORITIES);
      this.identity = identity;
      this.logout = logout;
      setAuthenticated(true);
    }

    /** Null unless single logout is on. */
    SamlLogout logout() {
      return logout;
    }

    @Override
    public SsoSignIn.Identity identity() {
      return identity;
    }

    @Override
    public Object getCredentials() {
      return "";
    }

    @Override
    public Object getPrincipal() {
      return identity.user();
    }
  }

  // ---------------------------------------------------------------------------
  // Consent
  // ---------------------------------------------------------------------------

  /**
   * What reaches the sign-on filters. A client (its address, or its /64 for IPv6) may start at most
   * SSO_START_LIMIT_PER_MINUTE sign-ons a minute and return from the provider as often (across
   * replicas with the shared database): starts are anonymous and each keeps a sign-in request for
   * 5 minutes, and a return, which anyone can make up, costs a look-up of its request. More are
   * sent back to the login page with {@code sso_error=busy} and Retry-After, keeping nothing. The
   * limit comes first, so nothing a client can repeat without it is recorded each time. Then no
   * sign-on starts until the notice-and-consent banner is acknowledged. Both refusals are audited,
   * collapsed per client network ({@link SsoSignIn#refused}). When the store of requests is full,
   * the store makes room from the client holding the most ({@link SsoStateStore#put}); no one else
   * is refused.
   */
  final class ConsentGate extends OncePerRequestFilter {
    /** As the filters behind the gate match them, percent-escapes read ({@link com.winllc.dsp.config.ApiPaths}). */
    private static final org.springframework.security.web.util.matcher.RequestMatcher OIDC =
        com.winllc.dsp.config.ApiPaths.matcher(OIDC_START + "**");
    private static final org.springframework.security.web.util.matcher.RequestMatcher SAML =
        com.winllc.dsp.config.ApiPaths.matcher(SAML_START + "**");
    private static final org.springframework.security.web.util.matcher.RequestMatcher OIDC_RETURN =
        com.winllc.dsp.config.ApiPaths.matcher(OIDC_CALLBACK + "*");
    private static final org.springframework.security.web.util.matcher.RequestMatcher SAML_RETURN =
        com.winllc.dsp.config.ApiPaths.matcher(SAML_ACS + "*");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
      return !OIDC.matches(request) && !SAML.matches(request) && !OIDC_RETURN.matches(request) && !SAML_RETURN.matches(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
      boolean start = OIDC.matches(request) || SAML.matches(request);
      String method = SAML.matches(request) || SAML_RETURN.matches(request) ? "saml" : "oidc";
      long wait = limiter.acquireShared((start ? "sso-start:" : "sso-return:") + SignInLimiter.clientKey(request.getRemoteAddr()),
          props.getStartLimitPerMinute());
      if (wait > 0) {
        signIn.refused(request, method, "busy", "Too many single sign-on requests from this address", false);
        response.setHeader("Retry-After", Long.toString(wait));
        SsoSignIn.redirect(request, response, "/login?sso_error=busy");
        return;
      }
      if (start && consent.required(request)) {
        signIn.refused(request, method, ConsentService.CONSENT_REQUIRED, "The notice and consent banner has not been acknowledged", true);
        SsoSignIn.redirect(request, response, "/login?sso_error=consent");
        return;
      }
      chain.doFilter(request, response);
    }
  }
}
