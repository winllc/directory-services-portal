package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.model.SessionUser;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.JsonNode;

/**
 * Collapsing: a bounded number of windows, anonymous denials per network block whatever the path,
 * and wrong pull-API tokens as failed sign-ins.
 */
class AccessDenialsTest {
  @TempDir Path dir;

  static MockHttpServletRequest request(String path) {
    return request(path, "10.1.2.3");
  }

  static MockHttpServletRequest request(String path, String address) {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
    request.setRemoteAddr(address);
    request.addHeader("Authorization", "Bearer ensat_not-a-real-token");
    request.addHeader("User-Agent", "probe");
    return request;
  }

  static void signedIn(String username) {
    SessionUser user = new SessionUser(username, "uid=" + username + ",dc=example,dc=com", username, null, List.of(), false, "password",
        null);
    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(user, null, List.of()));
  }

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  static String detail(JsonNode event, String key) {
    JsonNode v = event.get("details").get(key);
    return v == null || v.isNull() ? null : v.asString();
  }

  List<JsonNode> events(AuditLog log) {
    List<JsonNode> out = new ArrayList<>();
    for (AuditStore.Stored s : log.store().readAfter(0, 1000)) out.add(AuditChainTest.MAPPER.readTree(s.line()));
    return out;
  }

  /**
   * The summary of a closed window is written by whichever request next finds it closed. It is
   * about the earlier requests: that later request's id and session stay off it (P2-AUD-12; they
   * were stamped on it, so a search by request id showed denials the request never made).
   */
  @Test
  void theSummaryOfEarlierDenialsDoesNotCarryTheRequestThatWroteIt() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    Instant[] now = {Instant.parse("2026-12-01T10:00:00Z")};
    denials.clock = new Clock() {
      @Override public ZoneId getZone() {
        return ZoneOffset.UTC;
      }

      @Override public Clock withZone(ZoneId zone) {
        return this;
      }

      @Override public Instant instant() {
        return now[0];
      }
    };
    signedIn("alice");
    try {
      for (int i = 0; i < 3; i++) {
        MockHttpServletRequest earlier = request("/api/a");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(earlier));
        denials.denied(earlier, "forbidden", "Access denied");
      }
      now[0] = now[0].plus(AccessDenials.WINDOW).plusSeconds(1);
      MockHttpServletRequest later = request("/api/a");
      later.setSession(new org.springframework.mock.web.MockHttpSession());
      RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(later));
      denials.denied(later, "forbidden", "Access denied");

      List<JsonNode> recorded = events(log);
      assertThat(recorded).hasSize(3);
      JsonNode summary = recorded.get(1);
      assertThat(summary.get("details").get("collapsed").asBoolean()).isTrue();
      assertThat(summary.get("details").get("count").asInt()).isEqualTo(2);
      assertThat(summary.get("actor").get("id").asString()).isEqualTo("alice");
      assertThat(summary.get("source").get("ip").asString()).isEqualTo("10.1.2.3");
      assertThat(summary.get("requestId").isNull()).as("the summary's request id: %s", summary.get("requestId")).isTrue();
      assertThat(summary.get("session").isNull()).as("the summary's session: %s", summary.get("session")).isTrue();
      // The later request's own denial is its own event, with its id.
      JsonNode own = recorded.get(2);
      assertThat(own.get("details").get("count").asInt()).isEqualTo(1);
      assertThat(own.get("requestId").asString()).isEqualTo(AuditLog.requestId(later));
      assertThat(own.get("session").isNull()).isFalse();
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }
  }

  @Test
  void aFullMapCollapsesAUsersNewDenialsWhateverThePath() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    denials.maxWindows = 2;
    signedIn("alice");
    for (String path : List.of("/api/a", "/api/b", "/api/c", "/api/d", "/api/e")) denials.denied(request(path), "forbidden", "Access denied");

    assertThat(denials.openWindows()).isEqualTo(3);
    List<JsonNode> recorded = events(log);
    assertThat(recorded).extracting(e -> e.get("details").get("path").asString()).containsExactly("/api/a", "/api/b", "/api/c");
    assertThat(recorded.get(2).get("details").get("anyPath").asBoolean()).isTrue();

    denials.closeWindows();
    JsonNode repeats = events(log).getLast();
    assertThat(repeats.get("details").get("count").asInt()).isEqualTo(2);
    assertThat(repeats.get("details").get("anyPath").asBoolean()).isTrue();
  }

  @Test
  void aWrongPullApiTokenIsAFailedSignInCollapsedPerAddress() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    for (int i = 0; i < 3; i++) denials.tokenRefused(request("/api/audit/events"));

    List<JsonNode> recorded = events(log);
    assertThat(recorded).hasSize(1);
    JsonNode first = recorded.get(0);
    assertThat(first.get("action").asString()).isEqualTo("auth.login");
    assertThat(first.get("outcome").asString()).isEqualTo("failure");
    assertThat(first.get("details").get("method").asString()).isEqualTo("api-token");
    assertThat(first.toString()).doesNotContain("ensat_");

    denials.closeWindows();
    JsonNode repeats = events(log).getLast();
    assertThat(repeats.get("details").get("count").asInt()).isEqualTo(2);
    assertThat(repeats.get("source").get("ip").asString()).isEqualTo("10.1.2.3");
  }

  @Test
  void aSignedInUserKeepsOneWindowPerPath() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    signedIn("alice");
    for (String path : List.of("/api/a", "/api/b", "/api/a")) denials.denied(request(path), "forbidden", "Access denied");

    assertThat(events(log)).extracting(e -> detail(e, "path")).containsExactly("/api/a", "/api/b");
    assertThat(events(log)).allSatisfy(e -> assertThat(detail(e, "network")).isNull());
  }

  /** AUD-04: an anonymous client walking distinct paths used to write one audit event per request. */
  @Test
  void anonymousDenialsAreCollapsedPerNetworkBlockWhateverThePath() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    for (int i = 0; i < 500; i++) denials.denied(request("/api/x" + i, "10.1.2." + (i % 250)), "csrf", "Access denied");

    assertThat(denials.openWindows()).isEqualTo(1);
    List<JsonNode> recorded = events(log);
    assertThat(recorded).hasSize(1);
    assertThat(detail(recorded.get(0), "path")).isEqualTo("/api/x0");
    assertThat(detail(recorded.get(0), "network")).isEqualTo("10.1.2.0/24");
    assertThat(recorded.get(0).get("details").get("count").asInt()).isEqualTo(1);

    denials.closeWindows();
    recorded = events(log);
    assertThat(recorded).hasSize(2);
    JsonNode repeats = recorded.get(1);
    assertThat(repeats.get("details").get("count").asInt()).isEqualTo(499);
    assertThat(repeats.get("details").get("collapsed").asBoolean()).isTrue();
    assertThat(repeats.get("details").get("distinctPaths").asInt()).isEqualTo(AccessDenials.MAX_DISTINCT_PATHS);
    assertThat(repeats.get("details").get("distinctPathsCapped").asBoolean()).isTrue();
    assertThat(AuditChainTest.MAPPER.readTree(detail(repeats, "paths")))
        .extracting(JsonNode::asString).containsExactly("/api/x0", "/api/x1", "/api/x2", "/api/x3", "/api/x4");
    assertThat(repeats.get("actor").get("type").asString()).isEqualTo("anonymous");
    assertThat(repeats.get("source").get("ip").asString()).isEqualTo("10.1.2.0");
  }

  @Test
  void aFewDistinctAnonymousPathsAreCountedExactly() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    for (String path : List.of("/api/a", "/api/b", "/api/a", "/api/c")) denials.denied(request(path), "csrf", "Access denied");
    denials.closeWindows();

    JsonNode repeats = events(log).getLast();
    assertThat(repeats.get("details").get("count").asInt()).isEqualTo(3);
    assertThat(repeats.get("details").get("distinctPaths").asInt()).isEqualTo(3);
    assertThat(repeats.get("details").has("distinctPathsCapped")).isFalse();
    assertThat(AuditChainTest.MAPPER.readTree(detail(repeats, "paths"))).extracting(JsonNode::asString)
        .containsExactly("/api/a", "/api/b", "/api/c");
  }

  @Test
  void otherBlocksAndReasonsGetTheirOwnWindowsUntilTheMapIsFull() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    denials.maxWindows = 3;
    denials.denied(request("/api/a", "10.1.2.3"), "csrf", "Access denied");
    denials.denied(request("/api/a", "10.1.2.3"), "forbidden", "Access denied");
    denials.denied(request("/api/a", "2001:db8:0:1::5"), "csrf", "Access denied");
    // Full: every further anonymous block shares one window per reason.
    for (int i = 0; i < 100; i++) denials.denied(request("/api/a", "172.16." + i + ".1"), "csrf", "Access denied");

    assertThat(denials.openWindows()).isEqualTo(4);
    List<JsonNode> recorded = events(log);
    assertThat(recorded).hasSize(4);
    assertThat(detail(recorded.get(2), "network")).isEqualTo("2001:db8:0:1:0:0:0:0/64");
    assertThat(recorded.get(3).get("details").get("anyAddress").asBoolean()).isTrue();

    denials.closeWindows();
    JsonNode overflow = events(log).getLast();
    assertThat(overflow.get("details").get("count").asInt()).isEqualTo(99);
    assertThat(overflow.get("details").get("anyAddress").asBoolean()).isTrue();
  }

  @Test
  void longPathsAndUserAgentsAreCut() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    MockHttpServletRequest first = request("/api/" + "p".repeat(5000));
    first.removeHeader("User-Agent");
    first.addHeader("User-Agent", "u".repeat(5000));
    denials.denied(first, "csrf", "Access denied");
    denials.denied(request("/api/" + "q".repeat(5000)), "csrf", "Access denied");
    denials.closeWindows();

    List<JsonNode> recorded = events(log);
    assertThat(detail(recorded.get(0), "path")).hasSize(AccessDenials.MAX_FIELD);
    JsonNode repeats = recorded.get(1);
    assertThat(detail(repeats, "path")).hasSize(AccessDenials.MAX_FIELD);
    assertThat(repeats.get("source").get("userAgent").asString()).hasSize(AccessDenials.MAX_FIELD);
    assertThat(detail(repeats, "paths").length()).isLessThan(1000);
  }

  @Test
  void wrongTokensFromManyBlocksCannotGrowTheMap() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    denials.maxWindows = 2;
    for (int i = 0; i < 50; i++) denials.tokenRefused(request("/api/audit/events", "10.9." + i + ".1"));

    assertThat(denials.openWindows()).isEqualTo(3);
    assertThat(events(log)).hasSize(3);
    assertThat(events(log).getLast().get("details").get("anyAddress").asBoolean()).isTrue();
  }

  /** P2-AUD-01: a signed-in user walking distinct paths wrote one audit event per path. */
  @Test
  void aUserWalkingPathsGetsAFewWindowsThenOneForTheRest() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    signedIn("alice");
    for (int i = 0; i < 12_000; i++) denials.denied(request("/api/admin/x" + i), "role_required", "Administrator access required");

    assertThat(denials.openWindows()).isEqualTo(AccessDenials.USER_PATHS + 1);
    List<JsonNode> recorded = events(log);
    assertThat(recorded).hasSize(AccessDenials.USER_PATHS + 1);
    assertThat(recorded.subList(0, AccessDenials.USER_PATHS)).allSatisfy(e -> assertThat(e.get("details").has("anyPath")).isFalse());
    JsonNode rest = recorded.getLast();
    assertThat(detail(rest, "path")).isEqualTo("/api/admin/x" + AccessDenials.USER_PATHS);
    assertThat(rest.get("details").get("anyPath").asBoolean()).isTrue();
    assertThat(rest.get("actor").get("id").asString()).contains("alice");

    // A path that has its own window is still counted there, and another user is not affected.
    denials.denied(request("/api/admin/x0"), "role_required", "Administrator access required");
    signedIn("bob");
    denials.denied(request("/api/admin/x0"), "role_required", "Administrator access required");
    assertThat(events(log)).hasSize(AccessDenials.USER_PATHS + 2);
    assertThat(events(log).getLast().get("details").has("anyPath")).isFalse();

    denials.closeWindows();
    recorded = events(log);
    // Two closing events: the repeat of x0, and everything past the first paths.
    assertThat(recorded).hasSize(AccessDenials.USER_PATHS + 4);
    JsonNode closing = recorded.stream().filter(e -> e.get("details").has("anyPath") && e.get("details").has("collapsed")).findFirst().orElseThrow();
    assertThat(closing.get("details").get("count").asInt()).isEqualTo(12_000 - AccessDenials.USER_PATHS - 1);
    assertThat(closing.get("details").get("distinctPathsCapped").asBoolean()).isTrue();
    assertThat(AuditChainTest.MAPPER.readTree(detail(closing, "paths"))).extracting(JsonNode::asString)
        .containsExactly("/api/admin/x8", "/api/admin/x9", "/api/admin/x10", "/api/admin/x11", "/api/admin/x12");
    assertThat(denials.heldWindows()).isZero();

    // The next minute starts over: a path of its own again.
    signedIn("alice");
    denials.denied(request("/api/admin/y"), "role_required", "Administrator access required");
    assertThat(events(log).getLast().get("details").has("anyPath")).isFalse();
  }

  @Test
  void aUsersReasonsAreCountedApart() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    signedIn("alice");
    for (int i = 0; i < 100; i++) denials.denied(request("/api/admin/x" + i), "role_required", "Administrator access required");
    for (int i = 0; i < 3; i++) denials.denied(request("/api/entries/e" + i), "forbidden", "Access denied");

    List<JsonNode> recorded = events(log);
    assertThat(recorded).hasSize(AccessDenials.USER_PATHS + 1 + 3);
    assertThat(recorded.subList(AccessDenials.USER_PATHS + 1, recorded.size())).allSatisfy(e -> {
      assertThat(detail(e, "reasonCode")).isEqualTo("forbidden");
      assertThat(e.get("details").has("anyPath")).isFalse();
    });
  }

  /** P2-AUD-01: every /64 of a routed IPv6 prefix had its own window, so a /48 could write 65,536 events a minute. */
  @Test
  void theBlocksOfOneIpv6SiteShareAWindowAfterTheFirstFew() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    for (int i = 0; i < 12_000; i++) {
      denials.denied(request("/api/a", "2001:db8:7:" + Integer.toHexString(i) + "::1"), "csrf", "Missing request verification header");
    }

    assertThat(denials.openWindows()).isEqualTo(AccessDenials.BLOCKS_PER_48 + 1);
    List<JsonNode> recorded = events(log);
    assertThat(recorded).hasSize(AccessDenials.BLOCKS_PER_48 + 1);
    assertThat(detail(recorded.get(0), "network")).isEqualTo("2001:db8:7:0:0:0:0:0/64");
    assertThat(detail(recorded.getLast(), "network")).isEqualTo("2001:db8:7:0:0:0:0:0/48");
    assertThat(recorded.getLast().get("details").has("anyAddress")).isFalse();

    // Another site is not affected, and a block that has its own window is still counted there.
    denials.denied(request("/api/a", "2001:db8:8:1::1"), "csrf", "Missing request verification header");
    denials.denied(request("/api/a", "2001:db8:7:0::99"), "csrf", "Missing request verification header");
    assertThat(events(log)).hasSize(AccessDenials.BLOCKS_PER_48 + 2);
    assertThat(detail(events(log).getLast(), "network")).isEqualTo("2001:db8:8:1:0:0:0:0/64");

    denials.closeWindows();
    JsonNode site = events(log).stream().filter(e -> "2001:db8:7:0:0:0:0:0/48".equals(detail(e, "network")) && e.get("details").has("collapsed"))
        .findFirst().orElseThrow();
    assertThat(site.get("details").get("count").asInt()).isEqualTo(12_000 - AccessDenials.BLOCKS_PER_48 - 1);
    assertThat(site.get("details").get("distinctNetworksCapped").asBoolean()).isTrue();
    assertThat(AuditChainTest.MAPPER.readTree(detail(site, "networks"))).hasSize(AccessDenials.NETWORK_SAMPLES)
        .first().extracting(JsonNode::asString).isEqualTo("2001:db8:7:10:0:0:0:0/64");
    assertThat(denials.heldWindows()).isZero();
  }

  @Test
  void theSitesOfOneIpv6ProviderShareAWindowToo() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    for (int i = 0; i < 12_000; i++) {
      denials.tokenRefused(request("/api/audit/events", "2001:db8:" + Integer.toHexString(i) + ":1::1"));
    }
    assertThat(denials.openWindows()).isEqualTo(AccessDenials.WINDOWS_PER_32 + 1);
    List<JsonNode> recorded = events(log);
    assertThat(recorded).hasSize(AccessDenials.WINDOWS_PER_32 + 1);
    assertThat(detail(recorded.getLast(), "network")).isEqualTo("2001:db8:0:0:0:0:0:0/32");

    // One site sending from many blocks is collapsed into the site first, inside the same bounds.
    AccessDenials other = new AccessDenials(log);
    for (int site = 0; site < 3; site++) {
      for (int block = 0; block < 40; block++) {
        other.tokenRefused(request("/api/audit/events", "2001:db9:" + site + ":" + Integer.toHexString(block) + "::1"));
      }
    }
    // 16 blocks and the site's window, three times; all inside the provider's 64.
    assertThat(other.openWindows()).isEqualTo(3 * (AccessDenials.BLOCKS_PER_48 + 1));
  }

  /** P2-AUD-01: with the map full, every other network vanished into a window that named only the first. */
  @Test
  void withTheMapFullTheSharedWindowStillNamesTheNetworks() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    denials.maxWindows = 2;
    denials.denied(request("/api/a", "10.0.1.1"), "csrf", "Access denied");
    denials.denied(request("/api/a", "10.0.2.1"), "csrf", "Access denied");
    denials.denied(request("/api/a", "10.0.3.1"), "csrf", "Access denied");
    denials.denied(request("/api/probe", "203.0.113.9"), "csrf", "Access denied");
    denials.denied(request("/api/probe", "2001:db8:5:6::1"), "csrf", "Access denied");
    denials.closeWindows();

    JsonNode shared = events(log).getLast();
    assertThat(shared.get("details").get("anyAddress").asBoolean()).isTrue();
    assertThat(shared.get("details").get("count").asInt()).isEqualTo(2);
    assertThat(shared.get("details").get("distinctNetworks").asInt()).isEqualTo(3);
    assertThat(AuditChainTest.MAPPER.readTree(detail(shared, "networks"))).extracting(JsonNode::asString)
        .containsExactly("10.0.3.0/24", "203.0.113.0/24", "2001:db8:5:6:0:0:0:0/64");
    assertThat(AuditChainTest.MAPPER.readTree(detail(shared, "paths"))).extracting(JsonNode::asString).containsExactly("/api/a", "/api/probe");
  }

  /** P2-SEC-03: a single sign-on refused before any identity was asserted wrote one event per request. */
  @Test
  void singleSignOnRefusalsWithoutAnIdentityAreCollapsed() {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    boolean first = denials.ssoRefused(request("/api/auth/sso/callback/oidc"), "oidc", "failed", "authorization_request_not_found", false);
    boolean second = false;
    for (int i = 0; i < 299; i++) {
      second |= denials.ssoRefused(request("/api/auth/sso/callback/oidc"), "oidc", "failed", "made up " + i, false);
    }
    assertThat(first).isTrue();
    assertThat(second).isFalse();
    // Another reason code, method or network has its own window.
    assertThat(denials.ssoRefused(request("/api/auth/sso/authorize/oidc"), "oidc", "consent_required", "The banner", true)).isTrue();
    assertThat(denials.ssoRefused(request("/api/auth/sso/saml/acs/saml"), "saml", "failed", "invalid_response", false)).isTrue();
    assertThat(denials.ssoRefused(request("/api/auth/sso/callback/oidc", "10.9.9.9"), "oidc", "failed", "x", false)).isTrue();

    List<JsonNode> recorded = events(log);
    assertThat(recorded).hasSize(4);
    JsonNode failed = recorded.get(0);
    assertThat(failed.get("action").asString()).isEqualTo("auth.login");
    assertThat(failed.get("outcome").asString()).isEqualTo("failure");
    assertThat(failed.get("reason").asString()).isEqualTo("authorization_request_not_found");
    assertThat(detail(failed, "method")).isEqualTo("oidc");
    assertThat(detail(failed, "reasonCode")).isEqualTo("failed");
    assertThat(detail(failed, "network")).isEqualTo("10.1.2.0/24");
    assertThat(recorded.get(1).get("outcome").asString()).isEqualTo("denied");
    assertThat(detail(recorded.get(1), "reasonCode")).isEqualTo("consent_required");

    denials.closeWindows();
    JsonNode repeats = events(log).getLast();
    assertThat(events(log)).hasSize(5);
    assertThat(repeats.get("details").get("count").asInt()).isEqualTo(299);
    assertThat(detail(repeats, "reasonCode")).isEqualTo("failed");
    assertThat(repeats.get("outcome").asString()).isEqualTo("failure");
  }

  /** Requests on every side at once: the bounds hold, and every window leaves its groups when it closes. */
  @Test
  void theBoundsHoldUnderConcurrentDenials() throws Exception {
    AuditLog log = AuditChainTest.newLog(dir);
    AccessDenials denials = new AccessDenials(log);
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
    try {
      List<java.util.concurrent.Future<?>> running = new ArrayList<>();
      for (int t = 0; t < 8; t++) {
        int thread = t;
        running.add(pool.submit(() -> {
          for (int i = 0; i < 2_000; i++) {
            denials.denied(request("/api/a", "2001:db8:7:" + Integer.toHexString(thread * 2_000 + i) + "::1"), "csrf", "Access denied");
            if (i % 250 == 0) denials.flush();
          }
        }));
      }
      for (java.util.concurrent.Future<?> f : running) f.get();
    } finally {
      pool.shutdownNow();
    }
    assertThat(denials.openWindows()).isEqualTo(AccessDenials.BLOCKS_PER_48 + 1);
    assertThat(events(log)).hasSize(AccessDenials.BLOCKS_PER_48 + 1);
    denials.closeWindows();
    assertThat(denials.heldWindows()).isZero();
    assertThat(denials.openWindows()).isZero();
  }
}
