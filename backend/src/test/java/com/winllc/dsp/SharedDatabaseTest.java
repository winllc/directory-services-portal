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
 * available or {@code DSP_TEST_DATABASE_URL} names a server, and is skipped otherwise.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(SharedDatabaseTest.Condition.class)
public @interface SharedDatabaseTest {
  final class Condition implements ExecutionCondition {
    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
      if (SharedDatabaseSupport.externalUrl() != null) return ConditionEvaluationResult.enabled("PostgreSQL from DSP_TEST_DATABASE_URL");
      return DockerClientFactory.instance().isDockerAvailable()
          ? ConditionEvaluationResult.enabled("PostgreSQL in Docker")
          : ConditionEvaluationResult.disabled("Needs Docker or DSP_TEST_DATABASE_URL");
    }
  }
}
