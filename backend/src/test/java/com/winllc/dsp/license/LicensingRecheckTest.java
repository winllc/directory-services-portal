package com.winllc.dsp.license;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.enssolutions.license.LicenseCheck;
import com.enssolutions.license.LicenseManager;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The license is checked at most every {@code ENS_LICENSE_RECHECK}, by one background check at a
 * time: requests don't each take the license library's lock (which it holds while it reads the
 * license file and, with the shared database, queries it), so a slow check holds up no request
 * (LIC-02, LIC-03).
 */
class LicensingRecheckTest {
  final LicenseManager manager = mock(LicenseManager.class);
  final LicenseCheck first = mock(LicenseCheck.class);
  final LicenseCheck second = mock(LicenseCheck.class);
  final CountDownLatch release = new CountDownLatch(1);
  Licensing licensing;

  @AfterEach
  void stop() {
    release.countDown();
    if (licensing != null) licensing.destroy();
  }

  @Test
  void aCheckIsReusedWithinTheInterval() {
    when(manager.current()).thenReturn(first);
    licensing = new Licensing(manager, Duration.ofHours(1));
    for (int i = 0; i < 1000; i++) assertThat(licensing.current()).isSameAs(first);
    verify(manager, times(1)).current();
  }

  @Test
  void aSlowCheckRunsOnceInTheBackgroundWhileRequestsGetTheLastAnswer() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    CountDownLatch slowStarted = new CountDownLatch(1);
    when(manager.current()).thenAnswer(inv -> {
      if (calls.incrementAndGet() == 1) return first;
      slowStarted.countDown();
      release.await(10, TimeUnit.SECONDS);
      return second;
    });
    licensing = new Licensing(manager, Duration.ofMillis(50));
    assertThat(licensing.current()).isSameAs(first);
    Thread.sleep(80);

    // Stale: the first request starts a background check; every request meanwhile gets the last answer.
    for (int i = 0; i < 200; i++) assertThat(assertTimeoutPreemptively(Duration.ofSeconds(1), () -> licensing.current())).isSameAs(first);
    assertThat(slowStarted.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(calls.get()).as("one check at a time").isEqualTo(2);

    release.countDown();
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (licensing.current() != second && System.nanoTime() < deadline) Thread.sleep(10);
    assertThat(licensing.current()).isSameAs(second);
  }

  @Test
  void aFailedCheckIsReportedAndNotRepeatedOnEveryRequest() {
    when(manager.current()).thenThrow(new IllegalStateException("license state unreadable"));
    licensing = new Licensing(manager, Duration.ofHours(1));
    for (int i = 0; i < 3; i++) {
      assertThatThrownBy(() -> licensing.current()).isInstanceOf(IllegalStateException.class).hasMessageContaining("unreadable");
    }
    verify(manager, times(1)).current();
  }

  @Test
  void anUploadIsInForceAtOnce() {
    when(manager.current()).thenReturn(first, second);
    licensing = new Licensing(manager, Duration.ofHours(1));
    assertThat(licensing.current()).isSameAs(first);
    assertThat(licensing.refresh()).isSameAs(second);
    assertThat(licensing.current()).isSameAs(second);
  }

  @Test
  void withNoIntervalEveryRequestChecks() {
    when(manager.current()).thenReturn(first, second);
    licensing = new Licensing(manager, Duration.ZERO);
    assertThat(licensing.current()).isSameAs(first);
    assertThat(licensing.current()).isSameAs(second);
  }
}
