package com.winllc.dsp;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The membership end date tests again, with the shared database (PostgreSQL): access requests are
 * rows of {@code dsp_access_request} (V15) and end dates rows of
 * {@code dsp_group_membership_expiry} (V13).
 */
@SharedDatabaseTest
class SharedMembershipEndDatesTest extends MembershipEndDatesTest {
  @DynamicPropertySource
  static void sharedDatabase(DynamicPropertyRegistry registry) {
    SharedDatabaseSupport.register(registry);
  }

  /** A record damaged by hand is a file's: the table's DATE column can't hold a date that isn't one. */
  @Override
  @Test
  @Disabled("Only a file edited by hand can hold an end date that isn't a date")
  void oneRecordThatCantBeReadDoesNotStopTheRun() {}
}
