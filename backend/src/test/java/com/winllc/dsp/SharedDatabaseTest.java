package com.winllc.dsp;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.testcontainers.DockerClientFactory;

/**
 * A test class that needs PostgreSQL (see {@link SharedDatabaseSupport}): it runs when Docker is
 * available or {@code DSP_TEST_DATABASE_URL} names a server, and is skipped otherwise. Where the
 * tests must not be skipped (the release gate in CI), {@code DSP_TEST_DATABASE_REQUIRED=true} turns
 * the skip into a failure of the class (P2-TEST-01): "Docker is not available" also covers a
 * runner whose Docker no longer talks to the Testcontainers client.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(SharedDatabaseTest.Condition.class)
public @interface SharedDatabaseTest {
  final class Condition implements ExecutionCondition {
    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
      return decide(SharedDatabaseSupport.externalUrl() != null, () -> DockerClientFactory.instance().isDockerAvailable(),
          Boolean.parseBoolean(System.getenv("DSP_TEST_DATABASE_REQUIRED")));
    }

    /** Runs with a named server or with Docker; without either, skipped, or failed where the tests are required. */
    static ConditionEvaluationResult decide(boolean external, java.util.function.BooleanSupplier docker, boolean required) {
      if (external) return ConditionEvaluationResult.enabled("PostgreSQL from DSP_TEST_DATABASE_URL");
      if (docker.getAsBoolean()) return ConditionEvaluationResult.enabled("PostgreSQL in Docker");
      if (required) {
        throw new IllegalStateException("The PostgreSQL tests are required here (DSP_TEST_DATABASE_REQUIRED=true), and neither Docker"
            + " nor DSP_TEST_DATABASE_URL gives them a server");
      }
      return ConditionEvaluationResult.disabled("Needs Docker or DSP_TEST_DATABASE_URL");
    }
  }
}
