package com.winllc.dsp.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.cluster.Cluster;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** The in-memory failure counts stay bounded, and names are compared as directories compare them (SEC-01, SEC-03). */
class LoginThrottleTest {
  private static final long HOUR = 3_600_000;

  @Test
  void aFloodOfDistinctNamesKeepsTheMemoryBounded() {
    LoginThrottle throttle = new LoginThrottle(Cluster.standalone());
    throttle.maxKeys = 100;
    for (int i = 0; i < 10_000; i++) {
      throttle.recordFailure("10.0.0.1|default|name" + i, HOUR);
      assertThat(throttle.size()).isLessThanOrEqualTo(100);
    }
  }

  @Test
  void countsWhoseWindowHasPassedGoFirst() throws InterruptedException {
    LoginThrottle throttle = new LoginThrottle(Cluster.standalone());
    throttle.maxKeys = 10;
    for (int i = 0; i < 9; i++) throttle.recordFailure("old" + i, HOUR);
    for (int i = 0; i < 3; i++) throttle.recordFailure("target", HOUR);
    Thread.sleep(30);
    // With a 20 ms window every count but these is over: making room drops them, not "target"...
    for (int i = 0; i < 3; i++) throttle.recordFailure("target", 20);
    // ...whose own window had passed too, so it started again.
    throttle.recordFailure("new", 20);
    assertThat(throttle.size()).isEqualTo(2);
    // Its three failures were kept: this is the fourth.
    assertThat(throttle.recordFailure("target", HOUR)).isEqualTo(4);
  }

  @Test
  void keysAreNotKeptAsGiven() {
    LoginThrottle throttle = new LoginThrottle(Cluster.standalone());
    String key = "10.0.0.1|default|" + "x".repeat(10_000);
    throttle.recordFailure(key, HOUR);
    assertThat(throttle.recordFailure(key, HOUR)).isEqualTo(2);
    throttle.clear(key);
    assertThat(throttle.recordFailure(key, HOUR)).isEqualTo(1);
  }

  @Test
  void namesAreComparedWithoutTheServersLocale() {
    Locale before = Locale.getDefault();
    try {
      Locale.setDefault(Locale.forLanguageTag("tr-TR"));
      // Turkish lower-cases I to a dotless i: TITLE and title would be two names.
      assertThat(AuthService.throttleName("TITLE")).isEqualTo("title");
      assertThat(AuthService.throttleName("ＴＩＴＬＥ")).isEqualTo("title");
    } finally {
      Locale.setDefault(before);
    }
  }

  @Test
  void privateAddressesAreRecognizedWithoutALookup() {
    assertThat(SignInLimiter.privateAddress("10.1.2.3")).isTrue();
    assertThat(SignInLimiter.privateAddress("192.168.0.9")).isTrue();
    assertThat(SignInLimiter.privateAddress("127.0.0.1")).isTrue();
    assertThat(SignInLimiter.privateAddress("fd00::1")).isTrue();
    assertThat(SignInLimiter.privateAddress("203.0.113.5")).isFalse();
    assertThat(SignInLimiter.privateAddress("2001:db8::1")).isFalse();
    assertThat(SignInLimiter.privateAddress("localhost")).isFalse();
    assertThat(SignInLimiter.clientKey("2001:db8:1:2:3:4:5:6")).isEqualTo(SignInLimiter.clientKey("2001:db8:1:2::9"));
    assertThat(SignInLimiter.clientKey("10.1.2.3")).isEqualTo("10.1.2.3");
  }
}
