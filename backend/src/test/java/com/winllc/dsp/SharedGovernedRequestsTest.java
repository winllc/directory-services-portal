package com.winllc.dsp;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The governed request tests again, with the shared database (PostgreSQL): access requests are rows of
 * {@code dsp_access_request} (V15) and end dates rows of {@code dsp_group_membership_expiry} (V13).
 */
@SharedDatabaseTest
class SharedGovernedRequestsTest extends GovernedRequestsTest {
  @DynamicPropertySource
  static void sharedDatabase(DynamicPropertyRegistry registry) {
    SharedDatabaseSupport.register(registry);
  }
}
