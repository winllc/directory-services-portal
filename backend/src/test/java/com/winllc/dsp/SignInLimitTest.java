package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.winllc.dsp.config.PortalProperties;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

/**
 * Sign-in admission control (SEC-01, SEC-03): the per-address limit comes before anything is
 * recorded, names no user can have are not counted, spellings of one name share a lockout count,
 * and refusals after a lockout are recorded once. Each test uses its own addresses: the buckets
 * outlive a test.
 */
class SignInLimitTest extends ApiTestSupport {
  @Autowired PortalProperties props;
  private String since;

  @BeforeEach
  void mark() throws InterruptedException {
    since = Instant.now().toString();
    Thread.sleep(2);
  }

  @AfterEach
  void restore() {
    props.getLogin().setRateLimitPerMinute(0);
    props.getLogin().setMaxFailures(8);
    props.getLogin().setLockoutWindow(Duration.ofMinutes(15));
  }

  private MvcResult attempt(String address, String username, String password) throws Exception {
    return anonymous(from(address, json(post("/api/auth/login"), Map.of("username", username, "password", password))));
  }

  private static MockHttpServletRequestBuilder from(String address, MockHttpServletRequestBuilder req) {
    return req.with(r -> {
      r.setRemoteAddr(address);
      return r;
    });
  }

  /** The auth.login events since the test began (read with the limit off). */
  private List<JsonNode> logins() throws Exception {
    props.getLogin().setRateLimitPerMinute(0);
    Client admin = login("admin");
    List<JsonNode> out = new ArrayList<>();
    body(admin.get("/api/admin/audit?pageSize=100&action=auth.login&from=" + URLEncoder.encode(since, StandardCharsets.UTF_8)))
        .get("events").forEach(e -> {
          if (!"admin".equals(e.path("actor").path("id").asString(""))) out.add(e);
        });
    return out;
  }

  private static long withReason(List<JsonNode> events, String reason) {
    return events.stream().filter(e -> reason.equals(e.path("reason").asString(""))).count();
  }

  @Test
  void aFloodOfNamesFromOneAddressIsRefusedBeforeItIsRecorded() throws Exception {
    props.getLogin().setRateLimitPerMinute(5);
    List<Integer> statuses = new ArrayList<>();
    MvcResult refused = null;
    for (int i = 0; i < 40; i++) {
      MvcResult r = attempt("10.61.1.1", "sprayed" + i, "Winter2026!");
      statuses.add(status(r));
      if (status(r) == 429 && refused == null) refused = r;
    }
    assertThat(statuses.subList(0, 5)).containsOnly(401);
    assertThat(statuses.subList(5, 40)).containsOnly(429);
    assertThat(refused.getResponse().getHeader("Retry-After")).matches("[1-9][0-9]*");
    assertThat(body(refused).get("code").asString()).isEqualTo("rate_limited");
    assertThat(body(refused).get("error").asString()).startsWith("Too many sign-in attempts from this address");

    // Another client is not affected.
    assertThat(status(attempt("10.61.2.1", "dave", "password"))).isEqualTo(200);

    // Five failures, then one event for the refusals (the rest are counted into it when its
    // minute ends), not 35.
    List<JsonNode> events = logins();
    assertThat(withReason(events, "Unknown user")).isEqualTo(5);
    assertThat(withReason(events, "Too many sign-in attempts from this address")).isEqualTo(1);
    JsonNode collapsed = events.stream().filter(e -> e.path("reason").asString("").startsWith("Too many sign-in")).findFirst().orElseThrow();
    assertThat(collapsed.get("details").get("method").asString()).isEqualTo("password");
  }

  @Test
  void certificateSignInAndConsentAreLimitedToo() throws Exception {
    props.getLogin().setRateLimitPerMinute(2);
    assertThat(status(attempt("10.62.1.1", "nobody", "x"))).isEqualTo(401);
    assertThat(status(attempt("10.62.1.1", "nobody", "x"))).isEqualTo(401);
    // Password and certificate sign-ins share the bucket.
    MvcResult x509 = anonymous(from("10.62.1.1", post("/api/auth/x509").header("X-DSP-Request", "1")));
    assertThat(status(x509)).isEqualTo(429);
    // Acknowledging the banner (each call may start a session) has a bucket of its own.
    for (int i = 0; i < 2; i++) {
      assertThat(status(anonymous(from("10.62.1.1", post("/api/auth/consent").header("X-DSP-Request", "1"))))).isEqualTo(200);
    }
    assertThat(status(anonymous(from("10.62.1.1", post("/api/auth/consent").header("X-DSP-Request", "1"))))).isEqualTo(429);
  }

  @Test
  void anIpv6ClientIsCountedByItsSlash64() throws Exception {
    props.getLogin().setRateLimitPerMinute(2);
    assertThat(status(attempt("2001:db8:63:1::1", "nobody", "x"))).isEqualTo(401);
    assertThat(status(attempt("2001:db8:63:1::2", "nobody", "x"))).isEqualTo(401);
    assertThat(status(attempt("2001:db8:63:1:ffff:ffff:ffff:ffff", "nobody", "x"))).isEqualTo(429);
    assertThat(status(attempt("2001:db8:63:2::1", "nobody", "x"))).isEqualTo(401);
  }

  @Test
  void namesNoUserCanHaveAreNotCountedTowardsALockout() throws Exception {
    props.getLogin().setMaxFailures(2);
    // Before, the third of these was refused (429): each made-up name kept a count.
    for (int i = 0; i < 5; i++) assertThat(status(attempt("10.64.1.1", "not a name!", "x"))).isEqualTo(401);
    assertThat(status(attempt("10.64.1.1", "dave", "password"))).isEqualTo(200);
  }

  @Test
  void spellingsOfOneNameShareTheLockoutCount() throws Exception {
    props.getLogin().setMaxFailures(3);
    assertThat(status(attempt("10.65.1.1", "DAVE", "wrong"))).isEqualTo(401);
    assertThat(status(attempt("10.65.1.1", "Dave", "wrong"))).isEqualTo(401);
    // Fullwidth letters: the same name once compatibility-normalized (NFKC).
    assertThat(status(attempt("10.65.1.1", "ｄａｖｅ", "wrong"))).isEqualTo(401);
    assertThat(status(attempt("10.65.1.1", "dave", "password"))).isEqualTo(429);
  }

  @Test
  void refusalsAfterALockoutAreRecordedOnce() throws Exception {
    props.getLogin().setMaxFailures(2);
    for (int i = 0; i < 2; i++) assertThat(status(attempt("10.66.1.1", "erin", "wrong"))).isEqualTo(401);
    for (int i = 0; i < 6; i++) assertThat(status(attempt("10.66.1.1", "erin", "wrong"))).isEqualTo(429);
    List<JsonNode> events = logins();
    assertThat(withReason(events, "Wrong password")).isEqualTo(2);
    assertThat(withReason(events, "Too many failed attempts")).isEqualTo(1);
  }
}
