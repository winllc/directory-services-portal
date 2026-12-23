package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSimpleBindRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.service.AuthService;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * P2-SEC-04: what the directory answers to a sign-in never reaches the caller, who is anyone. A
 * bind it refuses with another code than "wrong password" (a locked or inactivated account) is a
 * failed sign-in like any other: the same answer, counted towards the lockout, audited. While the
 * directory cannot be asked the answer is one fixed sentence, and nothing is counted. Each test
 * uses its own addresses: the counts outlive a test.
 */
class SignInDirectoryErrorsTest extends ApiTestSupport {
  @Autowired PortalProperties props;
  private String since;

  @BeforeEach
  void mark() throws InterruptedException {
    since = Instant.now().toString();
    Thread.sleep(2);
  }

  @AfterEach
  void restore() {
    embedded.intercept(null);
    props.getLogin().setMaxFailures(8);
    props.getLogin().setLockoutWindow(Duration.ofMinutes(15));
  }

  /** From now on a password bind as dave is answered with {@code code} and the directory's own words. */
  private void bindsAsDaveAreAnswered(ResultCode code, String words) {
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processSimpleBindRequest(InMemoryInterceptedSimpleBindRequest request) throws LDAPException {
        if (request.getRequest().getBindDN().startsWith("uid=dave,")) throw new LDAPException(code, words);
      }
    });
  }

  private MvcResult attempt(String address, String username, String password) throws Exception {
    return anonymous(json(post("/api/auth/login"), Map.of("username", username, "password", password)).with(r -> {
      r.setRemoteAddr(address);
      return r;
    }));
  }

  private List<JsonNode> events(String action) throws Exception {
    embedded.intercept(null);
    List<JsonNode> out = new ArrayList<>();
    body(login("admin").get("/api/admin/audit?pageSize=100&action=" + action + "&from=" + URLEncoder.encode(since, StandardCharsets.UTF_8)))
        .get("events").forEach(e -> {
          if (!"admin".equals(e.path("actor").path("id").asString(""))) out.add(e);
        });
    return out;
  }

  @Test
  void aBindTheDirectoryRefusesForAnotherReasonIsAFailedSignInLikeAnyOther() throws Exception {
    props.getLogin().setMaxFailures(3);
    bindsAsDaveAreAnswered(ResultCode.UNWILLING_TO_PERFORM, "Account inactivated. Contact system administrator.");

    for (int i = 0; i < 3; i++) {
      MvcResult refused = attempt("10.71.1.1", "dave", "password");
      // The answer a wrong password gets, word for word: nothing tells this account from another.
      assertThat(status(refused)).isEqualTo(401);
      assertThat(body(refused).get("error").asString()).isEqualTo("Invalid username or password");
      assertThat(refused.getResponse().getContentAsString()).doesNotContain("inactivated").doesNotContain("administrator");
    }
    // It was counted: the next attempt is locked out, as after three wrong passwords.
    assertThat(status(attempt("10.71.1.1", "dave", "password"))).isEqualTo(429);

    List<JsonNode> failures = events("auth.login");
    List<JsonNode> refusedBinds = failures.stream().filter(e -> e.path("reason").asString("").startsWith("Bind refused by the directory")).toList();
    assertThat(refusedBinds).hasSize(3);
    // What the directory said is in the trail, for whoever investigates.
    assertThat(refusedBinds.get(0).get("details").get("directoryAnswer").asString()).contains("Account inactivated");
    assertThat(refusedBinds.get(0).get("outcome").asString()).isEqualTo("failure");
    assertThat(events("auth.lockout")).hasSize(1);
  }

  @Test
  void whileTheDirectoryCannotBeAskedTheAnswerIsOneSentenceAndNothingIsCounted() throws Exception {
    props.getLogin().setMaxFailures(3);
    bindsAsDaveAreAnswered(ResultCode.UNAVAILABLE, "ds1.internal.example:1636 is shutting down");

    for (int i = 0; i < 6; i++) {
      MvcResult unavailable = attempt("10.71.2.1", "dave", "password");
      assertThat(status(unavailable)).isEqualTo(503);
      assertThat(body(unavailable).get("error").asString()).isEqualTo(AuthService.SIGN_IN_UNAVAILABLE);
      assertThat(body(unavailable).get("code").asString()).isEqualTo("directory_unavailable");
      // Neither the directory's host nor the LDAP library (the SDK adds its version to such messages).
      assertThat(unavailable.getResponse().getContentAsString()).doesNotContain("ds1.internal").doesNotContain("1636")
          .doesNotContain("ldapSDKVersion").doesNotContain("resultCode");
    }
    // Six attempts the directory could not answer are not six wrong passwords: no lockout.
    embedded.intercept(null);
    assertThat(status(attempt("10.71.2.1", "dave", "password"))).isEqualTo(200);

    List<JsonNode> failures = events("auth.login").stream().filter(e -> "The directory could not be asked".equals(e.path("reason").asString("")))
        .toList();
    assertThat(failures).hasSize(6);
    assertThat(failures.toString()).doesNotContain("ds1.internal");
    assertThat(events("auth.lockout")).isEmpty();
  }

  /**
   * A bind that fails with a code that says the directory, or the exchange with it, failed is not
   * a wrong password either: operationsError is what several servers answer for an internal
   * error, and the 8x and 9x codes are the LDAP library's own for an exchange that broke. They
   * were counted, so three such answers locked a user with the right password out.
   */
  @Test
  void aBindThatFailsForTheDirectorysOwnReasonsIsNotAWrongPassword() throws Exception {
    props.getLogin().setMaxFailures(3);
    List<ResultCode> faults = List.of(ResultCode.OPERATIONS_ERROR, ResultCode.PROTOCOL_ERROR, ResultCode.TIME_LIMIT_EXCEEDED,
        ResultCode.ADMIN_LIMIT_EXCEEDED, ResultCode.BUSY, ResultCode.OTHER, ResultCode.LOCAL_ERROR, ResultCode.DECODING_ERROR,
        ResultCode.NO_MEMORY);
    int n = 0;
    for (ResultCode fault : faults) {
      String address = "10.71.3." + (++n);
      bindsAsDaveAreAnswered(fault, "internal error at ds1.internal.example");
      for (int i = 0; i < 3; i++) {
        MvcResult unavailable = attempt(address, "dave", "password");
        assertThat(status(unavailable)).as("%s", fault).isEqualTo(503);
        assertThat(body(unavailable).get("error").asString()).isEqualTo(AuthService.SIGN_IN_UNAVAILABLE);
        assertThat(unavailable.getResponse().getContentAsString()).doesNotContain("ds1.internal");
      }
      embedded.intercept(null);
      assertThat(status(attempt(address, "dave", "password"))).as("the right password after %s", fault).isEqualTo(200);
    }
    assertThat(events("auth.lockout")).isEmpty();
  }
}
