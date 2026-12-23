package com.winllc.dsp.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.ldap.DirectoryException;
import com.winllc.dsp.model.SessionUser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * P2-SEC-04: a directory error on a request nobody is signed in for (sign-in by password,
 * certificate or single sign-on) is answered without the directory's own words, which name its host
 * and port, the LDAP library and the state of accounts. A signed-in user gets them as before.
 */
class ApiErrorHandlerTest {
  private static final String DOWN = "Directory server unavailable: An error occurred while attempting to connect to server"
      + " ds1.internal.example:636: IOException(LDAPException(resultCode=91 (connect error), ldapSDKVersion=7.0.5))";
  private final ApiErrorHandler handler = new ApiErrorHandler(null);
  private final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/x509");

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void withNoOneSignedInTheDirectorysWordsStayOnTheServer() {
    ResponseEntity<Map<String, Object>> down = handler.directory(new DirectoryException(DirectoryException.Code.UNAVAILABLE, DOWN), request);
    assertThat(down.getStatusCode().value()).isEqualTo(503);
    assertThat(down.getBody().get("error")).isEqualTo(ApiErrorHandler.DIRECTORY_UNAVAILABLE);
    assertThat(down.getBody().get("code")).isEqualTo("UNAVAILABLE");

    ResponseEntity<Map<String, Object>> other = handler.directory(
        new DirectoryException(DirectoryException.Code.OTHER, "Account inactivated. Contact system administrator."), request);
    assertThat(other.getStatusCode().value()).isEqualTo(502);
    assertThat(other.getBody().get("error")).isEqualTo(ApiErrorHandler.DIRECTORY_FAILED);
    assertThat(other.getBody().toString()).doesNotContain("inactivated");
  }

  @Test
  void aSignedInUserIsToldWhatTheDirectorySaid() {
    SessionUser user = new SessionUser("alice", "uid=alice,dc=example,dc=com", "Alice", null, List.of(), false, "password", null);
    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(user, null, List.of()));
    ResponseEntity<Map<String, Object>> schema = handler.directory(
        new DirectoryException(DirectoryException.Code.SCHEMA_VIOLATION, "attribute mail is single-valued"), request);
    assertThat(schema.getStatusCode().value()).isEqualTo(400);
    assertThat(schema.getBody().get("error")).isEqualTo("attribute mail is single-valued");
  }
}
