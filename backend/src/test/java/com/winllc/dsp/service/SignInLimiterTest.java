package com.winllc.dsp.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.integration.ApiRateLimiter;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Every per-client limit counts a request in one way (architecture risks A-2 and A-3): by the
 * client's network whatever form its address arrives in, with the refusal handed to the audit
 * trail, and with the warning about a proxy that hides its clients (P2-SEC-06, P2-SEC-07).
 */
class SignInLimiterTest {
  private final Logger logger = (Logger) LoggerFactory.getLogger(SignInLimiter.class);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

  @BeforeEach
  void capture() {
    logged.start();
    logger.addAppender(logged);
  }

  @AfterEach
  void release() {
    logger.detachAppender(logged);
  }

  private static SignInLimiter limiter() {
    return new SignInLimiter(new ApiRateLimiter(Cluster.standalone()), new PortalProperties(), null);
  }

  private static MockHttpServletRequest from(String address) {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/login");
    request.setRemoteAddr(address);
    return request;
  }

  @Test
  void addressesOfOneIpv6NetworkAreOneClientInBracketsOrNot() {
    SignInLimiter limiter = limiter();
    List<String> refused = new ArrayList<>();
    for (String address : List.of("2001:db8:5:6::1", "[2001:db8:5:6::2]", "2001:db8:5:6:ffff::3", "[2001:db8:5:6::4]")) {
      limiter.admit(from(address), "bad-token", 2, r -> refused.add(r.getRemoteAddr()));
    }
    assertThat(refused).containsExactly("2001:db8:5:6:ffff::3", "[2001:db8:5:6::4]");
    // Another network, and another kind of limit for the same network, have their own count.
    assertThat(limiter.admit(from("2001:db8:5:7::1"), "bad-token", 2, r -> refused.add("other network"))).isZero();
    assertThat(limiter.admit(from("2001:db8:5:6::1"), "sso-start", 2, r -> refused.add("other kind"))).isZero();
    assertThat(refused).hasSize(2);
  }

  /** P2-SEC-07: a forwarded IPv6 address comes in brackets; the warning about a proxy must see past them. */
  @Test
  void aPrivateIpv6AddressInBracketsReachingALimitIsWarnedAboutOnce() {
    SignInLimiter limiter = limiter();
    int[] refusals = {0};
    for (int i = 0; i < 8; i++) limiter.admit(from("[fd00::7]"), "sign-in", 3, r -> refusals[0]++);
    assertThat(refusals[0]).isEqualTo(5);
    List<String> warnings = logged.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    assertThat(warnings).hasSize(1);
    assertThat(warnings.get(0)).contains("[fd00::7]").contains("WEB_TRUSTED_PROXIES").contains("LOGIN_RATE_LIMIT_PER_MINUTE");
  }

  @Test
  void theWarningNamesTheSettingOfTheLimitThatWasReached() {
    SignInLimiter limiter = limiter();
    for (int i = 0; i < 3; i++) limiter.admit(from("10.9.8.7"), "bad-token", 1, r -> { });
    assertThat(logged.list).hasSize(1);
    assertThat(logged.list.get(0).getFormattedMessage()).contains("API_FAILED_TOKEN_LIMIT_PER_MINUTE").contains("10.9.8.7");
  }

  @Test
  void aPublicAddressReachingALimitIsNotWarnedAbout() {
    SignInLimiter limiter = limiter();
    for (int i = 0; i < 3; i++) limiter.admit(from("[2001:db8::1]"), "sign-in", 1, r -> { });
    for (int i = 0; i < 3; i++) limiter.admit(from("203.0.113.4"), "sign-in", 1, r -> { });
    assertThat(logged.list).isEmpty();
  }

  /** A limit cannot be added that refuses without a record: the caller must say how the refusal is audited. */
  @Test
  void aLimitWithoutAnAuditedRefusalIsNotAccepted() {
    assertThatThrownBy(() -> limiter().admit(from("10.0.0.1"), "new-kind", 5, null)).isInstanceOf(NullPointerException.class)
        .hasMessageContaining("audited");
  }
}
