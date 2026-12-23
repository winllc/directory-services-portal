package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** When the PostgreSQL tests run, are skipped, or fail the build (P2-TEST-01). */
class SharedDatabaseConditionTest {
  @Test
  void aNamedServerOrDockerRunsTheTests() {
    assertThat(SharedDatabaseTest.Condition.decide(true, () -> {
      throw new AssertionError("Docker is not asked when a server is named");
    }, true).isDisabled()).isFalse();
    assertThat(SharedDatabaseTest.Condition.decide(false, () -> true, false).isDisabled()).isFalse();
  }

  @Test
  void withoutEitherTheTestsAreSkippedOnADevelopersMachine() {
    assertThat(SharedDatabaseTest.Condition.decide(false, () -> false, false).isDisabled()).isTrue();
  }

  @Test
  void withoutEitherTheClassFailsWhereTheTestsAreRequired() {
    assertThatThrownBy(() -> SharedDatabaseTest.Condition.decide(false, () -> false, true))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("DSP_TEST_DATABASE_REQUIRED");
  }
}
