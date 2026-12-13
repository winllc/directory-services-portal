package com.winllc.dsp.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** HOOK-07: a retry waits its back-off step plus up to a fifth of it, at random; never less. */
class WebhookRetryTest {
  static final Instant AT = Instant.parse("2026-12-13T10:00:00Z");

  @Test
  void aRetryWaitsItsStepPlusARandomShare() {
    assertThat(WebhookService.retryAt(AT, 1, 0)).isEqualTo(AT.plusSeconds(30));
    assertThat(WebhookService.retryAt(AT, 1, 0.5)).isEqualTo(AT.plusSeconds(33));
    assertThat(WebhookService.retryAt(AT, 1, 0.999999)).isBefore(AT.plusSeconds(36)).isAfterOrEqualTo(AT.plusMillis(35_999));
    assertThat(WebhookService.retryAt(AT, 2, 0)).isEqualTo(AT.plus(Duration.ofMinutes(2)));
    // Past the last step, the last one (6 h, up to 7 h 12 min).
    assertThat(WebhookService.retryAt(AT, 50, 0)).isEqualTo(AT.plus(Duration.ofHours(6)));
    assertThat(WebhookService.retryAt(AT, 50, 0.999999)).isBefore(AT.plus(Duration.ofMinutes(432)));
    // Out-of-range draws are clamped, never shortening the step.
    assertThat(WebhookService.retryAt(AT, 1, -1)).isEqualTo(AT.plusSeconds(30));
    assertThat(WebhookService.retryAt(AT, 0, 0)).isEqualTo(AT.plusSeconds(30));
  }
}
