package com.winllc.dsp.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.winllc.dsp.util.SafeRegex;
import org.junit.jupiter.api.Test;

/** MET-02: a widget's regex matches share one time budget over all its entries. */
class ValueTransformBudgetTest {

  @Test
  void aWidgetsMatchesShareOneBudget() {
    ValueTransform t = ValueTransform.of("regex", "@(.+)$");
    t.regexBudgetNanos = 1;
    // Short enough to finish before the first clock check; its time still counts.
    assertThat(t.apply("alice@example.com").label()).isEqualTo("example.com");
    assertThatThrownBy(() -> t.apply("bob@example.com")).isInstanceOf(SafeRegex.TimeoutException.class).hasMessageContaining("in all");
  }

  @Test
  void theDefaultBudgetIsTwoSecondsAndEachMatchHasItsOwn() {
    ValueTransform t = ValueTransform.of("regex", "(.*a){12}x");
    assertThat(t.regexBudgetNanos).isEqualTo(2_000_000_000L);
    long start = System.nanoTime();
    assertThatThrownBy(() -> t.apply("a".repeat(44))).isInstanceOf(SafeRegex.TimeoutException.class);
    assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(1_000);
  }

  @Test
  void aValueTooLongToMatchHasNoBucket() {
    ValueTransform t = ValueTransform.of("regex", "(a)");
    assertThat(t.apply("a".repeat(SafeRegex.MAX_INPUT_LENGTH + 1))).isNull();
    assertThat(t.apply("cat").label()).isEqualTo("a");
  }
}
