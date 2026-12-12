package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.model.SessionUser;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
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
}
