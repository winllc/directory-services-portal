package com.winllc.dsp.ldap;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.sdk.ResultCode;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Which results of a password bind say the directory failed, and which say it refused the account:
 * sign-in counts only the second kind as a failed attempt.
 */
class BindFaultTest {
  @Test
  void whatTheDirectorySaysOfTheAccountIsNoFault() {
    for (ResultCode refusal : List.of(ResultCode.INVALID_CREDENTIALS, ResultCode.CONSTRAINT_VIOLATION, ResultCode.UNWILLING_TO_PERFORM,
        ResultCode.INSUFFICIENT_ACCESS_RIGHTS, ResultCode.INAPPROPRIATE_AUTHENTICATION, ResultCode.AUTH_METHOD_NOT_SUPPORTED,
        ResultCode.STRONG_AUTH_REQUIRED, ResultCode.CONFIDENTIALITY_REQUIRED, ResultCode.NO_SUCH_OBJECT, ResultCode.INVALID_DN_SYNTAX)) {
      assertThat(LdapDirectory.bindFault(refusal)).as("%s", refusal).isFalse();
    }
  }

  @Test
  void theDirectorysOwnTroubleAndABrokenExchangeAreFaults() {
    for (ResultCode fault : List.of(ResultCode.OPERATIONS_ERROR, ResultCode.PROTOCOL_ERROR, ResultCode.TIME_LIMIT_EXCEEDED,
        ResultCode.SIZE_LIMIT_EXCEEDED, ResultCode.ADMIN_LIMIT_EXCEEDED, ResultCode.BUSY, ResultCode.UNAVAILABLE, ResultCode.LOOP_DETECT,
        ResultCode.OTHER, ResultCode.SERVER_DOWN, ResultCode.LOCAL_ERROR, ResultCode.ENCODING_ERROR, ResultCode.DECODING_ERROR,
        ResultCode.TIMEOUT, ResultCode.NO_MEMORY, ResultCode.CONNECT_ERROR)) {
      assertThat(LdapDirectory.bindFault(fault)).as("%s", fault).isTrue();
    }
  }
}
