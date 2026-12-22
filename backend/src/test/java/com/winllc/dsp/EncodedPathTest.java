package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.winllc.dsp.config.ApiPaths;
import com.winllc.dsp.config.EnsProperties;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.service.SessionService;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MvcResult;

/**
 * P2-SEC-02: the router and the authorization rules read a path with its percent-escapes decoded,
 * so {@code /%61pi/auth/logout} is {@code /api/auth/logout}. The request-header (CSRF) filter and
 * the session controls tested the request line as sent and stood aside for it.
 */
class EncodedPathTest extends ApiTestSupport {
  static final String ADMINS = "cn=directory-admins,ou=groups," + B;

  @Autowired EnsProperties ens;
  @Autowired PortalProperties props;
  @Autowired LdapDirectory directory;

  @AfterEach
  void restore() {
    ens.getSession().setAbsoluteTimeout(Duration.ofHours(12));
    props.setGroupRefreshInterval(Duration.ofMinutes(5));
  }

  private static void ago(Client c, String attribute, Duration d) {
    c.session.setAttribute(attribute, System.currentTimeMillis() - d.toMillis());
  }

  /** As a page of another origin can send it: no X-DSP-Request header, a CORS-simple content type. */
  private MvcResult plainPost(Client c, String path) throws Exception {
    return c.send(post(URI.create(path)).header("Origin", "https://other.example").contentType(MediaType.TEXT_PLAIN).content("x"));
  }

  @Test
  void theRequestHeaderIsRequiredOnAnEncodedPath() throws Exception {
    Client alice = login("alice");
    for (String path : List.of("/api/auth/logout", "/%61pi/auth/logout", "/a%70i/auth/logout", "/%61%70%69/auth/logout", "/api/%61uth/logout",
        "/%61pi/auth/x509", "/a%70i/jobs/none/cancel")) {
      MvcResult r = plainPost(alice, path);
      assertThat(status(r)).as(path).isEqualTo(403);
      assertThat(r.getResponse().getContentAsString()).as(path).contains("Missing request verification header");
    }
    // Before: 200, and the session was signed out. It is still signed in.
    assertThat(body(alice.get("/api/auth/me")).get("user").get("username").asString()).isEqualTo("alice");

    Client admin = login("admin");
    for (String path : List.of("/%61pi/admin/license", "/a%70i/admin/license/clock-reset", "/a%70i/directories/default/import?dryRun=true")) {
      MvcResult r = plainPost(admin, path);
      assertThat(status(r)).as(path).isEqualTo(403);
      assertThat(r.getResponse().getContentAsString()).as(path).contains("Missing request verification header");
    }
    // With the header an encoded path works as the plain one does.
    assertThat(status(alice.send(post(URI.create("/%61pi/auth/logout")).header("X-DSP-Request", "1")))).isEqualTo(200);
    assertThat(body(alice.get("/api/auth/me")).get("user").isNull()).isTrue();
  }

  @Test
  void aSessionPastItsAbsoluteLifetimeEndsOnAnEncodedPathToo() throws Exception {
    ens.getSession().setAbsoluteTimeout(Duration.ofHours(12));
    Client alice = login("alice");
    assertThat(status(alice.get("/%61pi/definitions"))).isEqualTo(200);
    ago(alice, SessionService.SIGNED_IN_AT, Duration.ofHours(12).plusMinutes(1));
    // Before: 200 for as long as a request came within each idle timeout.
    MvcResult r = alice.get("/%61pi/definitions");
    assertThat(status(r)).isEqualTo(401);
    assertThat(r.getResponse().getContentAsString()).contains("\"code\":\"session_expired\"");

    Client bob = login("bob");
    ago(bob, SessionService.SIGNED_IN_AT, Duration.ofHours(12).plusMinutes(1));
    // The session check carries on as signed out, on the encoded path as on the plain one.
    MvcResult me = bob.get("/%61pi/%61uth/me");
    assertThat(status(me)).isEqualTo(200);
    assertThat(body(me).get("user").isNull()).isTrue();
  }

  @Test
  void anAdministratorRemovedFromTheGroupLosesTheEncodedAdminPathsToo() throws Exception {
    props.setGroupRefreshInterval(Duration.ofMinutes(5));
    directory.modify(ADMINS, List.of(new Modification(ModificationType.ADD, "member", ALICE)));
    Client alice = login("alice");
    assertThat(status(alice.get("/%61pi/admin/forms"))).isEqualTo(200);
    directory.modify(ADMINS, List.of(new Modification(ModificationType.DELETE, "member", ALICE)));
    ago(alice, SessionService.GROUPS_RESOLVED_AT, Duration.ofMinutes(6));
    // Before: the groups were never read again on this path, and it stayed 200.
    assertThat(status(alice.get("/%61pi/admin/forms"))).isEqualTo(403);
    assertThat(status(alice.get("/a%70i/admin/%66orms"))).isEqualTo(403);
  }

  /** The matcher reads a path as the authorization rules do; the test of the request line did not. */
  @Test
  void pathsAreReadAsTheAuthorizationRulesReadThem() {
    for (String path : List.of("/api/auth/me", "/%61pi/auth/me", "/a%70i/admin/license", "/%61%70%69/x", "/api", "/api/")) {
      MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
      assertThat(ApiPaths.api(request)).as(path).isTrue();
    }
    for (String path : List.of("/", "/apix/auth/me", "/login", "/actuator/health", "/x/api/auth/me", "/API/auth/me")) {
      assertThat(ApiPaths.api(new MockHttpServletRequest("GET", path))).as(path).isFalse();
    }
    assertThat(ApiPaths.auth(new MockHttpServletRequest("GET", "/%61pi/%61uth/me"))).isTrue();
    assertThat(ApiPaths.auth(new MockHttpServletRequest("GET", "/api/authx/me"))).isFalse();
  }
}
