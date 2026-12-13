package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.x509;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.ldap.LdapDirectory;
import jakarta.servlet.http.Cookie;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

class X509AuthTest extends ApiTestSupport {
  static final String PROXY_SECRET = "3f1c9a0e5b7d2c4f8a6e1b0d9c7f5a3e2d4b6c8a0f1e3d5c7b9a2e4f6d8c0b1a";
  static TestCertificates.Ca ca;
  static TestCertificates.Ca rogueCa;
  static Path caFile;

  @Autowired PortalProperties props;
  @Autowired LdapDirectory directory;

  @BeforeAll
  static void createCas() throws Exception {
    ca = TestCertificates.ca("CN=Example Users CA,O=Example Corp");
    rogueCa = TestCertificates.ca("CN=Rogue CA");
    caFile = Files.createTempFile("trusted-ca", ".pem");
    Files.writeString(caFile, TestCertificates.pem(ca.cert()));
  }

  @BeforeEach
  void enableX509() {
    PortalProperties.X509 x = props.getX509();
    x.setEnabled(true);
    x.setSource("servlet");
    x.setTrustedCaFile(caFile.toString());
    x.setMapping("filter");
    x.setUserFilter("(&(objectClass=inetOrgPerson)(uid={{cn}}))");
    x.setRequireCertificateMatch(false);
    x.setAutoLogin(false);
    x.setTrustedProxies("127.0.0.1/32;::1/128");
    x.setProxySecret(PROXY_SECRET);
    x.setProxySecretFile("");
    props.setPasswordLoginEnabled(true);
  }

  @AfterEach
  void restoreDefaults() {
    PortalProperties.X509 x = props.getX509();
    x.setEnabled(false);
    x.setTrustedCaFile("");
    x.setSource("servlet");
    x.setAutoLogin(false);
    x.setRequireCertificateMatch(false);
    x.setHeader("X-SSL-Client-Cert");
    x.setProxySecret("");
    x.setProxySecretFile("");
    props.setPasswordLoginEnabled(true);
  }

  private static X509Certificate cert(String subject) {
    return TestCertificates.client(subject).issuedBy(ca);
  }

  private MvcResult certLogin(X509Certificate cert) throws Exception {
    MockHttpServletRequestBuilder req = post("/api/auth/x509").header("X-DSP-Request", "1");
    if (cert != null) req = req.with(x509(cert));
    return mvc.perform(req).andReturn();
  }

  private String error(MvcResult r) throws Exception {
    return body(r).get("error").asString();
  }

  @Test
  void signsInWithACertificateFromTheTrustedCa() throws Exception {
    MvcResult r = certLogin(cert("CN=alice,OU=Engineering,O=Example Corp"));
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
    JsonNode user = body(r).get("user");
    assertThat(user.get("username").asString()).isEqualTo("alice");
    assertThat(user.get("dn").asString()).isEqualTo(ALICE);
    assertThat(user.get("authMethod").asString()).isEqualTo("x509");
    assertThat(user.get("certificateSubject").asString()).isEqualTo("CN=alice,OU=Engineering,O=Example Corp");
    assertThat(texts(user.get("groups"))).contains("cn=engineering,ou=groups," + B);

    MockHttpSession session = (MockHttpSession) r.getRequest().getSession(false);
    assertThat(status(mvc.perform(get("/api/definitions").session(session)).andReturn())).isEqualTo(200);
  }

  @Test
  void administratorsKeepTheirRoleWithCertificates() throws Exception {
    MvcResult r = certLogin(cert("CN=admin,O=Example Corp"));
    assertThat(body(r).get("user").get("isAdmin").asBoolean()).isTrue();
    MockHttpSession session = (MockHttpSession) r.getRequest().getSession(false);
    assertThat(status(mvc.perform(get("/api/admin/forms").session(session)).andReturn())).isEqualTo(200);
  }

  @Test
  void recordsCertificateSignInsAndRejectionsInTheAuditLog() throws Exception {
    assertThat(status(certLogin(cert("CN=alice,OU=Audited,O=Example Corp")))).isEqualTo(200);
    assertThat(status(certLogin(cert("CN=nobody,OU=Audited,O=Example Corp")))).isEqualTo(401);

    MockHttpSession admin = (MockHttpSession) certLogin(cert("CN=admin,O=Example Corp")).getRequest().getSession(false);
    JsonNode events = body(mvc.perform(get("/api/admin/audit?action=auth.login&q=Audited").session(admin)).andReturn()).get("events");
    assertThat(events).hasSize(2);
    JsonNode rejected = events.get(0);
    assertThat(rejected.get("outcome").asString()).isEqualTo("failure");
    assertThat(rejected.get("severity").asString()).isEqualTo("warning");
    assertThat(rejected.get("actor").get("type").asString()).isEqualTo("anonymous");
    assertThat(rejected.get("actor").get("id").asString()).isEqualTo("nobody");
    assertThat(rejected.get("target").get("id").asString()).isEqualTo("CN=nobody,OU=Audited,O=Example Corp");
    assertThat(rejected.get("reason").asString()).isEqualTo("No directory account matches this certificate");
    assertThat(rejected.get("details").get("method").asString()).isEqualTo("x509");
    assertThat(rejected.get("details").get("certificateSerial").asString()).isNotBlank();
    JsonNode signedIn = events.get(1);
    assertThat(signedIn.get("outcome").asString()).isEqualTo("success");
    assertThat(signedIn.get("actor").get("id").asString()).isEqualTo("alice");
    assertThat(signedIn.get("details").get("actorDn").asString()).isEqualTo(ALICE);
    assertThat(signedIn.get("details").get("method").asString()).isEqualTo("x509");
    assertThat(signedIn.get("details").get("authMethod").asString()).isEqualTo("x509");
  }

  @Test
  void rejectsMissingUntrustedExpiredAndWrongPurposeCertificates() throws Exception {
    MvcResult none = certLogin(null);
    assertThat(status(none)).isEqualTo(401);
    assertThat(error(none)).isEqualTo("No client certificate was presented");

    MvcResult rogue = certLogin(TestCertificates.client("CN=alice").issuedBy(rogueCa));
    assertThat(status(rogue)).isEqualTo(401);
    assertThat(error(rogue)).contains("not issued by a trusted certificate authority");

    MvcResult expired = certLogin(TestCertificates.client("CN=alice").expired().issuedBy(ca));
    assertThat(status(expired)).isEqualTo(401);
    assertThat(error(expired)).contains("expired");

    MvcResult serverCert = certLogin(TestCertificates.client("CN=alice").eku(KeyPurposeId.id_kp_serverAuth).issuedBy(ca));
    assertThat(status(serverCert)).isEqualTo(401);
    assertThat(error(serverCert)).contains("client authentication");

    MvcResult unknown = certLogin(cert("CN=nobody"));
    assertThat(status(unknown)).isEqualTo(401);
    assertThat(error(unknown)).isEqualTo("No directory account matches this certificate");
  }

  @Test
  void isRefusedWhenDisabled() throws Exception {
    props.getX509().setEnabled(false);
    MvcResult r = certLogin(cert("CN=alice"));
    assertThat(status(r)).isEqualTo(401);
    assertThat(error(r)).isEqualTo("Certificate sign-in is not enabled");
  }

  @Test
  void isRefusedWhenTheLicenseLeavesOutSmartCardSignIn() throws Exception {
    TestLicensing.use(TestLicenses.license().without("smart-card-sign-in").sign());
    MvcResult r = certLogin(cert("CN=alice"));
    assertThat(status(r)).isEqualTo(401);
    assertThat(error(r)).isEqualTo(
        "Smart-card (certificate) sign-in is not included in this portal's license. Sign in with your user name and password.");
    // The login page doesn't offer it; password sign-in stays.
    assertThat(body(anonymous(get("/api/info"))).get("auth").get("x509").asBoolean()).isFalse();
    assertThat(body(anonymous(get("/api/info"))).get("auth").get("password").asBoolean()).isTrue();
    login("alice");

    TestLicensing.use(TestLicenses.full());
    assertThat(body(anonymous(get("/api/info"))).get("auth").get("x509").asBoolean()).isTrue();
    assertThat(status(certLogin(cert("CN=alice")))).isEqualTo(200);
  }

  @Test
  void stillLetsAdministratorsInWhenUnlicensed() throws Exception {
    // Without any license, certificate sign-in keeps working so an administrator can reach the
    // license screen; everything but the license endpoints answers license_required.
    TestLicensing.remove();
    MvcResult r = certLogin(cert("CN=admin,O=Example Corp"));
    assertThat(status(r)).isEqualTo(200);
    MockHttpSession session = (MockHttpSession) r.getRequest().getSession(false);
    assertThat(status(mvc.perform(get("/api/license").session(session)).andReturn())).isEqualTo(200);
    assertThat(body(mvc.perform(get("/api/definitions").session(session)).andReturn()).get("code").asString()).isEqualTo("license_required");
  }

  @Test
  void mapsByEmailAndUpnSubjectAlternativeNames() throws Exception {
    props.getX509().setUserFilter("(&(objectClass=inetOrgPerson)(mail={{email}}))");
    MvcResult byEmail = certLogin(TestCertificates.client("CN=Alice Anderson").email("alice@example.com").issuedBy(ca));
    assertThat(body(byEmail).get("user").get("username").asString()).isEqualTo("alice");

    MvcResult noEmail = certLogin(cert("CN=Alice Anderson"));
    assertThat(status(noEmail)).isEqualTo(401);
    assertThat(error(noEmail)).contains("has no email value");

    // Smart-card style: the Microsoft UPN otherName identifies the user.
    props.getX509().setUserFilter("(&(objectClass=inetOrgPerson)(mail={{upn}}))");
    MvcResult byUpn = certLogin(TestCertificates.client("CN=BAKER.BOB.1234567890").upn("bob@example.com").issuedBy(ca));
    assertThat(status(byUpn)).as(byUpn.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(body(byUpn).get("user").get("username").asString()).isEqualTo("bob");
  }

  @Test
  void mapsBySubjectDn() throws Exception {
    props.getX509().setMapping("subject-dn");
    MvcResult ok = certLogin(cert("UID=carol,OU=people,DC=example,DC=com"));
    assertThat(status(ok)).as(ok.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(body(ok).get("user").get("username").asString()).isEqualTo("carol");

    MvcResult outside = certLogin(cert("CN=portal,OU=system,DC=example,DC=com"));
    assertThat(status(outside)).isEqualTo(401);
  }

  @Test
  void canRequireTheCertificateToBePublishedOnTheAccount() throws Exception {
    props.getX509().setRequireCertificateMatch(true);
    X509Certificate aliceCert = cert("CN=alice");
    MvcResult before = certLogin(aliceCert);
    assertThat(status(before)).isEqualTo(401);
    assertThat(error(before)).contains("not registered");

    directory.modify(ALICE, List.of(new Modification(ModificationType.ADD, "userCertificate;binary", aliceCert.getEncoded())));
    assertThat(status(certLogin(aliceCert))).isEqualTo(200);
    // A different (valid) certificate for the same user is still refused.
    assertThat(status(certLogin(cert("CN=alice")))).isEqualTo(401);
  }

  /** A request as the portal's web tier sends it: the certificate header and the proxy secret. */
  private static MockHttpServletRequestBuilder viaProxy(MockHttpServletRequestBuilder req, String header, String value) {
    return req.header("X-DSP-Request", "1").header(header, value).header("X-DSP-Proxy-Secret", PROXY_SECRET);
  }

  private static String nginxHeader(X509Certificate c) {
    return URLEncoder.encode(TestCertificates.pem(c), StandardCharsets.UTF_8).replace("+", "%20");
  }

  @Test
  void acceptsCertificatesFromTrustedProxiesOnly() throws Exception {
    props.getX509().setSource("header");
    X509Certificate c = cert("CN=alice");
    String nginx = nginxHeader(c);

    MvcResult trusted = mvc.perform(viaProxy(post("/api/auth/x509"), "X-SSL-Client-Cert", nginx)).andReturn();
    assertThat(status(trusted)).as(trusted.getResponse().getContentAsString()).isEqualTo(200);

    // The right secret from an address outside X509_TRUSTED_PROXIES is still refused.
    MvcResult spoofed = mvc.perform(viaProxy(post("/api/auth/x509"), "X-SSL-Client-Cert", nginx).with(r -> {
      r.setRemoteAddr("203.0.113.9");
      return r;
    })).andReturn();
    assertThat(status(spoofed)).isEqualTo(401);
    assertThat(error(spoofed)).isEqualTo("The client certificate was not forwarded by the portal's proxy");

    // X-Forwarded-For must not influence the proxy trust decision: the connecting peer decides.
    MvcResult forgedFor = mvc.perform(viaProxy(post("/api/auth/x509"), "X-SSL-Client-Cert", nginx)
        .header("X-Forwarded-For", "127.0.0.1").with(r -> {
          r.setRemoteAddr("203.0.113.9");
          return r;
        })).andReturn();
    assertThat(status(forgedFor)).isEqualTo(401);
    MvcResult viaForwarding = mvc.perform(viaProxy(post("/api/auth/x509"), "X-SSL-Client-Cert", nginx)
        .header("X-Forwarded-For", "198.51.100.7")).andReturn();
    assertThat(status(viaForwarding)).as(viaForwarding.getResponse().getContentAsString()).isEqualTo(200);

    // Envoy's x-forwarded-client-cert format.
    props.getX509().setHeader("x-forwarded-client-cert");
    String xfcc = "By=spiffe://portal;Hash=abc;Cert=\"" + URLEncoder.encode(TestCertificates.pem(c), StandardCharsets.UTF_8) + "\";Subject=\"CN=alice\"";
    MvcResult envoy = mvc.perform(viaProxy(post("/api/auth/x509"), "x-forwarded-client-cert", xfcc)).andReturn();
    assertThat(status(envoy)).as(envoy.getResponse().getContentAsString()).isEqualTo(200);
  }

  @Test
  void ignoresCertificateHeadersWithoutTheProxySecret() throws Exception {
    // Anyone who can reach the API from a trusted address (another pod, a local process) and
    // knows a user's public certificate: without the web tier's secret the header is refused.
    props.getX509().setSource("header");
    String header = nginxHeader(cert("CN=admin,OU=Spoofed,O=Example Corp"));

    MvcResult missing = mvc.perform(post("/api/auth/x509").header("X-DSP-Request", "1").header("X-SSL-Client-Cert", header)).andReturn();
    assertThat(status(missing)).isEqualTo(401);
    assertThat(error(missing)).isEqualTo("The client certificate was not forwarded by the portal's proxy");

    for (String wrong : new String[] {"", "wrong", PROXY_SECRET.substring(1), PROXY_SECRET + "0", PROXY_SECRET.toUpperCase(Locale.ROOT)}) {
      MvcResult r = mvc.perform(post("/api/auth/x509").header("X-DSP-Request", "1").header("X-SSL-Client-Cert", header)
          .header("X-DSP-Proxy-Secret", wrong)).andReturn();
      assertThat(status(r)).as(wrong).isEqualTo(401);
      assertThat(error(r)).as(wrong).isEqualTo("The client certificate was not forwarded by the portal's proxy");
    }

    // Auto sign-in ignores it too.
    props.getX509().setAutoLogin(true);
    MvcResult me = mvc.perform(get("/api/auth/me").header("X-DSP-Request", "1").header("X-SSL-Client-Cert", header)
        .header("X-DSP-Proxy-Secret", "wrong")).andReturn();
    assertThat(status(me)).isEqualTo(200);
    assertThat(body(me).get("user").isNull()).isTrue();

    // No secret configured on the API: nothing is accepted, whatever is sent.
    props.getX509().setProxySecret("");
    MvcResult unconfigured = mvc.perform(viaProxy(post("/api/auth/x509"), "X-SSL-Client-Cert", header)).andReturn();
    assertThat(status(unconfigured)).isEqualTo(401);
    props.getX509().setProxySecret(PROXY_SECRET);

    // Each attempt is in the audit log, with the address that actually connected.
    props.getX509().setSource("servlet");
    MockHttpSession admin = (MockHttpSession) certLogin(cert("CN=admin,O=Example Corp")).getRequest().getSession(false);
    JsonNode events = body(mvc.perform(get("/api/admin/audit?action=auth.login&outcome=failure").session(admin)).andReturn()).get("events");
    List<JsonNode> refused = new java.util.ArrayList<>();
    events.forEach(e -> {
      if (e.get("details").has("reasonCode") && e.get("details").get("reasonCode").asString().equals("untrusted_certificate_header")) refused.add(e);
    });
    assertThat(refused).hasSizeGreaterThanOrEqualTo(8);
    JsonNode first = refused.get(0);
    assertThat(first.get("reason").asString()).isEqualTo("The client certificate was not forwarded by the portal's proxy");
    assertThat(first.get("details").get("method").asString()).isEqualTo("x509");
    assertThat(first.get("details").get("peerAddress").asString()).isEqualTo("127.0.0.1");
  }

  @Test
  void acceptsTheProxySecretFromAFile() throws Exception {
    props.getX509().setSource("header");
    Path secretFile = Files.createTempFile("proxy-secret", "");
    Files.writeString(secretFile, PROXY_SECRET + "\n");
    props.getX509().setProxySecret("not-the-one-sent-by-the-proxy-0123456789");
    props.getX509().setProxySecretFile(secretFile.toString());
    String header = nginxHeader(cert("CN=alice"));

    MvcResult ok = mvc.perform(viaProxy(post("/api/auth/x509"), "X-SSL-Client-Cert", header)).andReturn();
    assertThat(status(ok)).as(ok.getResponse().getContentAsString()).isEqualTo(200);

    // An unreadable file fails closed.
    Files.delete(secretFile);
    assertThat(status(mvc.perform(viaProxy(post("/api/auth/x509"), "X-SSL-Client-Cert", header)).andReturn())).isEqualTo(401);
  }

  @Test
  void refusesForwardedCertificatesWithoutTrustedCas() throws Exception {
    // Startup refuses this configuration; changed at runtime, the validator refuses it too.
    props.getX509().setSource("header");
    props.getX509().setTrustedCaFile("");
    MvcResult r = mvc.perform(viaProxy(post("/api/auth/x509"), "X-SSL-Client-Cert", nginxHeader(TestCertificates.client("CN=alice").issuedBy(rogueCa)))).andReturn();
    assertThat(status(r)).isEqualTo(401);
    assertThat(error(r)).isEqualTo("Certificate sign-in through a proxy needs X509_TRUSTED_CA_FILE");
  }

  @Test
  void autoLoginSignsInTransparentlyAndRespectsLogout() throws Exception {
    props.getX509().setAutoLogin(true);
    X509Certificate c = cert("CN=alice");

    MvcResult me = mvc.perform(get("/api/auth/me").header("X-DSP-Request", "1").with(x509(c))).andReturn();
    assertThat(body(me).get("user").get("username").asString()).isEqualTo("alice");
    MockHttpSession session = (MockHttpSession) me.getRequest().getSession(false);

    MvcResult logout = mvc.perform(post("/api/auth/logout").header("X-DSP-Request", "1").session(session)).andReturn();
    Cookie suppress = logout.getResponse().getCookie("DSP_X509_SIGNED_OUT");
    assertThat(suppress).isNotNull();

    MvcResult afterLogout = mvc.perform(get("/api/auth/me").header("X-DSP-Request", "1").with(x509(c)).cookie(suppress)).andReturn();
    assertThat(body(afterLogout).get("user").isNull()).isTrue();

    MvcResult explicit = mvc.perform(post("/api/auth/x509").header("X-DSP-Request", "1").with(x509(c)).cookie(suppress)).andReturn();
    assertThat(status(explicit)).isEqualTo(200);
    assertThat(explicit.getResponse().getCookie("DSP_X509_SIGNED_OUT").getMaxAge()).isZero();
  }

  @Test
  void anotherSitesPageCannotSignInWithTheCertificate() throws Exception {
    props.getX509().setAutoLogin(true);
    X509Certificate c = cert("CN=alice");
    // An image or link on another site: the browser sends the certificate, but no session starts.
    MvcResult crossSite = mvc.perform(get("/api/auth/me").header("Sec-Fetch-Site", "cross-site").with(x509(c))).andReturn();
    assertThat(status(crossSite)).isEqualTo(200);
    assertThat(body(crossSite).get("user").isNull()).isTrue();
    assertThat(crossSite.getRequest().getSession(false)).isNull();
    // Nor with a browser that doesn't say where the request comes from.
    assertThat(body(mvc.perform(get("/api/auth/me").with(x509(c))).andReturn()).get("user").isNull()).isTrue();
    // The portal's own page: by the browser's word, or the web client's header.
    MvcResult own = mvc.perform(get("/api/auth/me").header("Sec-Fetch-Site", "same-origin").with(x509(c))).andReturn();
    assertThat(body(own).get("user").get("username").asString()).isEqualTo("alice");
  }

  @Test
  void autoLoginOverTheSignInLimitSaysWhyInsteadOfSigningIn() throws Exception {
    props.getX509().setAutoLogin(true);
    props.getLogin().setRateLimitPerMinute(1);
    try {
      X509Certificate c = cert("CN=alice");
      MvcResult first = mvc.perform(get("/api/auth/me").header("X-DSP-Request", "1").with(x509(c)).with(r -> {
        r.setRemoteAddr("10.67.1.1");
        return r;
      })).andReturn();
      assertThat(body(first).get("user").get("username").asString()).isEqualTo("alice");
      // A new browser from the same address: over the limit, no sign-in and no failure; the page says why.
      MvcResult second = mvc.perform(get("/api/auth/me").header("X-DSP-Request", "1").with(x509(c)).with(r -> {
        r.setRemoteAddr("10.67.1.1");
        return r;
      })).andReturn();
      assertThat(status(second)).isEqualTo(200);
      assertThat(body(second).get("user").isNull()).isTrue();
      assertThat(body(second).get("certificateError").asString()).startsWith("Too many sign-in attempts from this address");
    } finally {
      props.getLogin().setRateLimitPerMinute(0);
    }
  }

  @Test
  void passwordSignInCanBeDisabled() throws Exception {
    props.setPasswordLoginEnabled(false);
    MvcResult pw = anonymous(json(post("/api/auth/login"), Map.of("username", "alice", "password", "password")));
    assertThat(status(pw)).isEqualTo(403);
    JsonNode auth = body(anonymous(get("/api/info"))).get("auth");
    assertThat(auth.get("password").asBoolean()).isFalse();
    assertThat(auth.get("x509").asBoolean()).isTrue();
    assertThat(status(certLogin(cert("CN=alice")))).isEqualTo(200);
  }

  private static List<String> texts(JsonNode array) {
    List<String> out = new java.util.ArrayList<>();
    array.forEach(n -> out.add(n.asString()));
    return out;
  }
}
