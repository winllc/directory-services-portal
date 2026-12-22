package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.winllc.dsp.config.EnsProperties;
import com.winllc.dsp.service.SessionService;
import com.winllc.dsp.sso.SsoProperties;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * OpenID Connect sign-in against a test provider: authorization code with PKCE, the asserted
 * claim mapped to one directory entry, administrator rights from provider groups only through the
 * configured mapping, every outcome audited, the banner enforced.
 */
class SsoOidcTest extends ApiTestSupport {
  static final TestOidcProvider IDP;

  static {
    try {
      IDP = new TestOidcProvider();
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  @DynamicPropertySource
  static void oidc(DynamicPropertyRegistry registry) {
    registry.add("portal.sso.oidc.issuer-uri", () -> IDP.issuer);
    registry.add("portal.sso.oidc.client-id", () -> "portal");
    registry.add("portal.sso.oidc.client-secret", () -> "test-secret");
    registry.add("portal.sso.oidc.admin-groups", () -> "portal-admins");
    registry.add("portal.sso.oidc.label", () -> "Sign in with Example ID");
  }

  @AfterAll
  static void stop() {
    IDP.close();
  }

  @Autowired EnsProperties ens;
  @Autowired SsoProperties ssoProps;

  @AfterEach
  void bannerOff() {
    ens.getConsentBanner().setEnabled(false);
  }

  /** The browser's side of a sign-on: start, then come back from the provider with a code. */
  record Started(Cookie sso, String state, String nonce, String challenge, MockHttpSession session) {}

  Started start(MockHttpSession session) throws Exception {
    var req = get("/api/auth/sso/authorize/oidc");
    if (session != null) req.session(session);
    MvcResult r = mvc.perform(req).andReturn();
    assertThat(status(r)).isEqualTo(302);
    URI location = URI.create(r.getResponse().getRedirectedUrl());
    assertThat(location.toString()).startsWith(IDP.issuer + "/authorize");
    Map<String, String> q = query(location);
    assertThat(q).containsEntry("response_type", "code").containsEntry("client_id", "portal").containsEntry("code_challenge_method", "S256")
        .containsEntry("redirect_uri", "http://localhost/api/auth/sso/callback/oidc");
    assertThat(q.get("scope")).contains("openid");
    Cookie sso = r.getResponse().getCookie("DSP_SSO");
    assertThat(sso).isNotNull();
    assertThat(sso.isHttpOnly()).isTrue();
    assertThat(r.getResponse().getHeaders("Set-Cookie")).anySatisfy(h -> assertThat(h).contains("DSP_SSO=").contains("SameSite=Lax"));
    return new Started(sso, q.get("state"), q.get("nonce"), q.get("code_challenge"), session);
  }

  /** The provider's answer for {@code s}, issuing {@code claims}. */
  MvcResult callback(Started s, String code, Map<String, Object> claims) throws Exception {
    IDP.codes.put(code, new TestOidcProvider.Grant(s.nonce(), s.challenge(), claims, null, null));
    return mvc.perform(get("/api/auth/sso/callback/oidc").param("code", code).param("state", s.state()).cookie(s.sso())).andReturn();
  }

  static Map<String, String> query(URI uri) {
    Map<String, String> out = new HashMap<>();
    for (String p : uri.getRawQuery().split("&")) {
      int eq = p.indexOf('=');
      out.put(p.substring(0, eq), URLDecoder.decode(p.substring(eq + 1), StandardCharsets.UTF_8));
    }
    return out;
  }

  JsonNode me(MvcResult signedIn) throws Exception {
    MockHttpSession session = (MockHttpSession) signedIn.getRequest().getSession(false);
    assertThat(session).isNotNull();
    return body(mvc.perform(get("/api/auth/me").session(session)).andReturn()).get("user");
  }

  /** The recent auth.login events that contain every one of {@code texts}. */
  long auditCount(String... texts) throws Exception {
    Client admin = login("admin");
    JsonNode events = body(admin.get("/api/admin/audit?pageSize=100&action=auth.login")).get("events");
    long n = 0;
    for (JsonNode e : events) {
      String line = e.toString();
      if (java.util.Arrays.stream(texts).allMatch(line::contains)) n++;
    }
    return n;
  }

  @Test
  void theLoginPageOffersTheProvider() throws Exception {
    JsonNode sso = body(anonymous(get("/api/info"))).get("auth").get("sso");
    assertThat(sso).hasSize(1);
    assertThat(sso.get(0).get("label").asString()).isEqualTo("Sign in with Example ID");
    assertThat(sso.get(0).get("url").asString()).isEqualTo("/api/auth/sso/authorize/oidc");
  }

  MvcResult logout(MockHttpSession session) throws Exception {
    return mvc.perform(post("/api/auth/logout").session(session).header("X-DSP-Request", "1")).andReturn();
  }

  @Test
  void signingOutLeavesTheProviderUnlessProviderLogoutIsOn() throws Exception {
    // Off (the default, so an upgrade signs out as before): the portal's session only.
    MvcResult in = callback(start(null), "code-lo1", Map.of("preferred_username", "alice"));
    MvcResult out = logout((MockHttpSession) in.getRequest().getSession(false));
    assertThat(status(out)).isEqualTo(200);
    assertThat(body(out).has("redirect")).isFalse();

    ssoProps.getOidc().setProviderLogout(true);
    ssoProps.setPublicUrl("http://localhost");
    try {
      in = callback(start(null), "code-lo2", Map.of("preferred_username", "alice"));
      MockHttpSession session = (MockHttpSession) in.getRequest().getSession(false);
      out = logout(session);
      assertThat(status(out)).isEqualTo(200);
      // On to the provider's end_session_endpoint, with client_id (no token is kept to send as a
      // hint) and the pinned address to come back to; the portal's session is over already.
      URI next = URI.create(body(out).get("redirect").asString());
      assertThat(next.toString()).startsWith(IDP.issuer + "/logout?");
      assertThat(query(next)).containsEntry("client_id", "portal").containsEntry("post_logout_redirect_uri", "http://localhost/login?signed_out");
      assertThat(session.isInvalid()).isTrue();
      // A password sign-in signs out here only.
      Client alice = login("alice");
      MvcResult local = alice.post("/api/auth/logout", Map.of());
      assertThat(body(local).has("redirect")).isFalse();
    } finally {
      ssoProps.getOidc().setProviderLogout(false);
      ssoProps.setPublicUrl("");
    }
  }

  @Test
  void signsInTheMappedDirectoryUserWithPkce() throws Exception {
    Started s = start(null);
    MvcResult r = callback(s, "code-alice", Map.of("preferred_username", "alice"));
    assertThat(status(r)).isEqualTo(302);
    assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/");
    JsonNode user = me(r);
    assertThat(user.get("username").asString()).isEqualTo("alice");
    assertThat(user.get("dn").asString()).isEqualTo(ALICE);
    assertThat(user.get("authMethod").asString()).isEqualTo("oidc");
    assertThat(user.get("isAdmin").asBoolean()).isFalse();
    // The code was redeemed with the PKCE verifier and the client's credentials.
    Map<String, String> token = IDP.tokenRequests.get(IDP.tokenRequests.size() - 1);
    assertThat(token).containsKey("code_verifier").containsEntry("grant_type", "authorization_code");
    assertThat(auditCount("\"method\":\"oidc\"")).isPositive();
  }

  @Test
  void eachSignInRequestIsUsedOnce() throws Exception {
    Started s = start(null);
    assertThat(status(callback(s, "code-1", Map.of("preferred_username", "alice")))).isEqualTo(302);
    MvcResult again = callback(s, "code-2", Map.of("preferred_username", "alice"));
    assertThat(again.getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=failed");
    // Without the browser's DSP_SSO cookie, a valid state and code are refused too.
    Started other = start(null);
    IDP.codes.put("code-3", new TestOidcProvider.Grant(other.nonce(), other.challenge(), Map.of("preferred_username", "alice"), null, null));
    MvcResult stolen = mvc.perform(get("/api/auth/sso/callback/oidc").param("code", "code-3").param("state", other.state())).andReturn();
    assertThat(stolen.getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=failed");
  }

  @Test
  void refusesTokensThatDoNotCheckOut() throws Exception {
    // Another nonce than the one sent (a token from another sign-in).
    Started s = start(null);
    IDP.codes.put("code-n", new TestOidcProvider.Grant("other-nonce", s.challenge(), Map.of("preferred_username", "alice"), null, null));
    MvcResult r = mvc.perform(get("/api/auth/sso/callback/oidc").param("code", "code-n").param("state", s.state()).cookie(s.sso())).andReturn();
    assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=failed");
    // Another audience.
    Started a = start(null);
    IDP.codes.put("code-a", new TestOidcProvider.Grant(a.nonce(), a.challenge(), Map.of("preferred_username", "alice"), null, "someone-else"));
    r = mvc.perform(get("/api/auth/sso/callback/oidc").param("code", "code-a").param("state", a.state()).cookie(a.sso())).andReturn();
    assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=failed");
    // Another issuer.
    Started i = start(null);
    IDP.codes.put("code-i", new TestOidcProvider.Grant(i.nonce(), i.challenge(), Map.of("preferred_username", "alice"), "https://evil.example", null));
    r = mvc.perform(get("/api/auth/sso/callback/oidc").param("code", "code-i").param("state", i.state()).cookie(i.sso())).andReturn();
    assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=failed");
    assertThat(r.getRequest().getSession(false) == null
        || body(mvc.perform(get("/api/auth/me").session((MockHttpSession) r.getRequest().getSession(false))).andReturn()).get("user").isNull())
        .isTrue();
  }

  @Test
  void refusesAnIdentityWithoutADirectoryEntryAndAuditsIt() throws Exception {
    MvcResult r = callback(start(null), "code-x", Map.of("preferred_username", "nobody"));
    assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=no_account");
    assertThat(auditCount("\"reasonCode\":\"no_account\"")).isPositive();
    // A claim that would widen the filter is escaped, not interpreted.
    r = callback(start(null), "code-y", Map.of("preferred_username", "*"));
    assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=no_account");
  }

  @Test
  void providerGroupsGrantAdministratorOnlyThroughTheMapping() throws Exception {
    MvcResult mapped = callback(start(null), "code-g1", Map.of("preferred_username", "alice", "groups", List.of("staff", "portal-admins")));
    assertThat(me(mapped).get("isAdmin").asBoolean()).isTrue();
    MockHttpSession session = (MockHttpSession) mapped.getRequest().getSession(false);
    assertThat(session.getAttribute(SessionService.IDP_ADMIN)).isEqualTo(Boolean.TRUE);
    // Still an administrator after groups are read again from the directory.
    session.setAttribute(SessionService.GROUPS_RESOLVED_AT, System.currentTimeMillis() - Duration.ofHours(1).toMillis());
    assertThat(status(mvc.perform(get("/api/admin/audit?pageSize=1").session(session)).andReturn())).isEqualTo(200);
    // But no audit API token: it would outlive rights that are only checked at the provider's sign-in.
    MvcResult token = mvc.perform(post("/api/admin/audit/tokens").session(session).header("X-DSP-Request", "1")
        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"name\":\"siem\"}")).andReturn();
    assertThat(status(token)).isEqualTo(403);

    MvcResult unmapped = callback(start(null), "code-g2", Map.of("preferred_username", "bob", "groups", List.of("admins", "Domain Admins")));
    assertThat(me(unmapped).get("isAdmin").asBoolean()).isFalse();
  }

  @Test
  void aSignInInTheSameBrowserStartsACleanSession() throws Exception {
    // Alice signs on with provider groups that make her an administrator, and walks away.
    MvcResult mapped = callback(start(null), "code-c1", Map.of("preferred_username", "alice", "groups", List.of("portal-admins")));
    MockHttpSession before = (MockHttpSession) mapped.getRequest().getSession(false);
    assertThat(before.getAttribute(SessionService.IDP_ADMIN)).isEqualTo(Boolean.TRUE);
    before.setAttribute("leftover", "alice's");

    // Bob signs in with his password in the same browser, without signing her out.
    MvcResult bob = mvc.perform(json(post("/api/auth/login"), Map.of("username", "bob", "password", "password")).session(before)).andReturn();
    assertThat(status(bob)).isEqualTo(200);
    MockHttpSession session = (MockHttpSession) bob.getRequest().getSession(false);
    assertThat(session).isNotSameAs(before);
    assertThat(before.isInvalid()).isTrue();
    assertThat(session.getAttribute(SessionService.IDP_ADMIN)).isNull();
    assertThat(session.getAttribute("leftover")).isNull();
    // Not an administrator, before or after his groups are read again.
    assertThat(status(mvc.perform(get("/api/admin/audit?pageSize=1").session(session)).andReturn())).isEqualTo(403);
    session.setAttribute(SessionService.GROUPS_RESOLVED_AT, System.currentTimeMillis() - Duration.ofHours(1).toMillis());
    assertThat(status(mvc.perform(get("/api/admin/audit?pageSize=1").session(session)).andReturn())).isEqualTo(403);
    // Alice's session ended, on the record.
    JsonNode ended = body(login("admin").get("/api/admin/audit?pageSize=20&action=auth.session-expired")).get("events");
    assertThat(ended.toString()).contains("replaced-by-sign-in").contains("alice");
  }

  @Test
  void administratorRightsFromProviderGroupsEndWithTheirLifetime() throws Exception {
    MvcResult mapped = callback(start(null), "code-l1", Map.of("preferred_username", "alice", "groups", List.of("portal-admins")));
    MockHttpSession session = (MockHttpSession) mapped.getRequest().getSession(false);
    // SSO_IDP_ADMIN_SESSION_LIFETIME (1h) after sign-in, the session ends: the provider is asked again.
    session.setAttribute(SessionService.SIGNED_IN_AT, System.currentTimeMillis() - Duration.ofMinutes(61).toMillis());
    MvcResult r = mvc.perform(get("/api/admin/audit?pageSize=1").session(session)).andReturn();
    assertThat(status(r)).isEqualTo(401);
    assertThat(body(r).get("code").asString()).isEqualTo("session_expired");

    // A directory administrator signing in through the provider keeps the usual lifetime.
    MvcResult admin = callback(start(null), "code-l2", Map.of("preferred_username", "admin", "groups", List.of("portal-admins")));
    MockHttpSession adminSession = (MockHttpSession) admin.getRequest().getSession(false);
    assertThat(adminSession.getAttribute(SessionService.IDP_ADMIN)).isNull();
    adminSession.setAttribute(SessionService.SIGNED_IN_AT, System.currentTimeMillis() - Duration.ofMinutes(61).toMillis());
    assertThat(status(mvc.perform(get("/api/admin/audit?pageSize=1").session(adminSession)).andReturn())).isEqualTo(200);
  }

  MvcResult startFrom(String address) throws Exception {
    return mvc.perform(get("/api/auth/sso/authorize/oidc").with(r -> {
      r.setRemoteAddr(address);
      return r;
    })).andReturn();
  }

  @Test
  void limitsAnonymousSignOnStartsPerClientAddress() throws Exception {
    int limit = ssoProps.getStartLimitPerMinute();
    ssoProps.setStartLimitPerMinute(3);
    try {
      for (int i = 0; i < 3; i++) assertThat(startFrom("192.0.2.10").getResponse().getRedirectedUrl()).startsWith(IDP.issuer + "/authorize");
      // The fourth in the minute keeps no sign-in request: back to the login page, told to wait.
      MvcResult refused = startFrom("192.0.2.10");
      assertThat(refused.getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=busy");
      assertThat(refused.getResponse().getHeader("Retry-After")).isNotBlank();
      assertThat(refused.getResponse().getCookie("DSP_SSO")).isNull();
      // Other clients are not affected.
      assertThat(startFrom("192.0.2.11").getResponse().getRedirectedUrl()).startsWith(IDP.issuer + "/authorize");
    } finally {
      ssoProps.setStartLimitPerMinute(limit);
    }
  }

  /** The auth.login events of single sign-on from {@code network} with {@code reasonCode}, oldest first. */
  List<JsonNode> refusals(String network, String reasonCode) throws Exception {
    Client admin = login("admin");
    List<JsonNode> out = new java.util.ArrayList<>();
    for (JsonNode e : body(admin.get("/api/admin/audit?pageSize=100&action=auth.login")).get("events")) {
      JsonNode d = e.get("details");
      if (d != null && d.has("network") && network.equals(d.get("network").asString()) && d.has("reasonCode")
          && reasonCode.equals(d.get("reasonCode").asString())) {
        out.add(0, e);
      }
    }
    return out;
  }

  MvcResult returnFrom(String address, String state) throws Exception {
    return mvc.perform(get("/api/auth/sso/callback/oidc").param("code", "x").param("state", state).with(r -> {
      r.setRemoteAddr(address);
      return r;
    })).andReturn();
  }

  /** P2-SEC-03: each made-up return from the provider, and each start without the banner, wrote an audit event. */
  @Test
  void refusalsAnyoneCanCauseAreRecordedOncePerNetworkAndCounted() throws Exception {
    for (int i = 0; i < 300; i++) {
      assertThat(returnFrom("198.51.100." + (i % 200), "made-up-" + i).getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=failed");
    }
    List<JsonNode> failed = refusals("198.51.100.0/24", "failed");
    assertThat(failed).hasSize(1);
    assertThat(failed.get(0).get("outcome").asString()).isEqualTo("failure");
    assertThat(failed.get(0).get("details").get("method").asString()).isEqualTo("oidc");
    assertThat(failed.get(0).get("details").get("count").asInt()).isEqualTo(1);

    // A sign-in from another address in the middle of it works, and is recorded on its own.
    String[] signedOn = {"\"outcome\":\"success\"", "\"method\":\"oidc\""};
    long before = auditCount(signedOn);
    MvcResult ok = callback(start(null), "code-flood", Map.of("preferred_username", "alice"));
    assertThat(ok.getResponse().getRedirectedUrl()).isEqualTo("/");
    assertThat(auditCount(signedOn)).isEqualTo(before + 1);
    // So is a failure that names an identity: the provider answered a sign-on this browser started.
    long noAccount = auditCount("\"reasonCode\":\"no_account\"");
    callback(start(null), "code-flood-2", Map.of("preferred_username", "nobody"));
    callback(start(null), "code-flood-3", Map.of("preferred_username", "nobody"));
    assertThat(auditCount("\"reasonCode\":\"no_account\"")).isEqualTo(noAccount + 2);

    ens.getConsentBanner().setEnabled(true);
    for (int i = 0; i < 300; i++) {
      assertThat(startFrom("198.51.100.7").getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=consent");
    }
    ens.getConsentBanner().setEnabled(false);
    List<JsonNode> consent = refusals("198.51.100.0/24", "consent_required");
    assertThat(consent).hasSize(1);
    assertThat(consent.get(0).get("outcome").asString()).isEqualTo("denied");
  }

  /** P2-SEC-03: nothing limited what one address could send to the return path, or to a start without the banner. */
  @Test
  void theLimitComesBeforeTheBannerAndCoversTheReturnFromTheProvider() throws Exception {
    int limit = ssoProps.getStartLimitPerMinute();
    ssoProps.setStartLimitPerMinute(3);
    try {
      for (int i = 0; i < 3; i++) assertThat(returnFrom("203.0.113.20", "s" + i).getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=failed");
      MvcResult refused = returnFrom("203.0.113.20", "s3");
      assertThat(refused.getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=busy");
      assertThat(refused.getResponse().getHeader("Retry-After")).isNotBlank();
      for (int i = 0; i < 20; i++) returnFrom("203.0.113.20", "t" + i);
      List<JsonNode> busy = refusals("203.0.113.0/24", "busy");
      assertThat(busy).hasSize(1);
      assertThat(busy.get(0).get("outcome").asString()).isEqualTo("failure");
      // Returns have their own allowance: this address can still start a sign-on, and others return.
      assertThat(startFrom("203.0.113.20").getResponse().getRedirectedUrl()).startsWith(IDP.issuer + "/authorize");
      assertThat(returnFrom("203.0.114.20", "u").getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=failed");

      ens.getConsentBanner().setEnabled(true);
      for (int i = 0; i < 3; i++) assertThat(startFrom("203.0.113.40").getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=consent");
      assertThat(startFrom("203.0.113.40").getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=busy");
    } finally {
      ssoProps.setStartLimitPerMinute(limit);
    }
  }

  @Test
  void theBannerComesFirst() throws Exception {
    ens.getConsentBanner().setEnabled(true);
    MvcResult refused = mvc.perform(get("/api/auth/sso/authorize/oidc")).andReturn();
    assertThat(refused.getResponse().getRedirectedUrl()).isEqualTo("/login?sso_error=consent");
    // P2-SEC-02: on an encoded path too; it went straight to the sign-on redirect, past the gate and its limiter.
    for (String path : List.of("/%61pi/auth/sso/authorize/oidc", "/api/auth/sso/%61uthorize/oidc", "/a%70i/%61uth/sso/authorize/oidc")) {
      MvcResult encoded = mvc.perform(get(java.net.URI.create(path))).andReturn();
      assertThat(encoded.getResponse().getRedirectedUrl()).as(path).isEqualTo("/login?sso_error=consent");
    }

    MvcResult ack = mvc.perform(post("/api/auth/consent").header("X-DSP-Request", "1")).andReturn();
    MockHttpSession session = (MockHttpSession) ack.getRequest().getSession(false);
    MvcResult r = callback(start(session), "code-c", Map.of("preferred_username", "alice"));
    assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/");
    JsonNode me = body(mvc.perform(get("/api/auth/me").session((MockHttpSession) r.getRequest().getSession(false))).andReturn());
    assertThat(me.get("user").get("username").asString()).isEqualTo("alice");
  }
}
