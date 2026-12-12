package com.winllc.dsp.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.audit.AuditUnavailableException;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.service.EntryService;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** No integration API token is left active without its audit record. */
class ApiTokenAuditTest {
  @TempDir Path dir;
  final AuditLog audit = mock(AuditLog.class);
  static final SessionUser ADMIN = new SessionUser("admin", "uid=admin,ou=people,dc=example,dc=com", "Admin", null, List.of(), true, "password", null);
  static final AdminApiTokensController.CreateRequest REQUEST =
      new AdminApiTokensController.CreateRequest("HR sync", List.of("entries:read"), List.of(), 30, null);

  AdminApiTokensController controller(ApiTokens tokens) {
    return new AdminApiTokensController(tokens, mock(ApiTokenOwners.class), mock(ApiRateLimiter.class), mock(EntryService.class),
        new IntegrationProperties(), audit);
  }

  ApiTokens tokens() {
    return new ApiTokens(dir.resolve("api-tokens.json"), JsonMapper.builder().build(), Cluster.standalone(), Clock.systemUTC());
  }

  @Test
  void noTokenIsMadeWhileTheAuditLogCannotBeWritten() {
    ApiTokens tokens = tokens();
    doThrow(new AuditUnavailableException("The audit log is not writable")).when(audit).requireWritable();
    assertThatThrownBy(() -> controller(tokens).create(ADMIN, REQUEST)).isInstanceOf(AuditUnavailableException.class);
    assertThat(tokens.list()).isEmpty();
  }

  @Test
  void aTokenWhoseAuditRecordFailsIsRevokedBeforeTheErrorIsReturned() {
    ApiTokens tokens = tokens();
    when(audit.event(anyString())).thenThrow(new AuditUnavailableException("The audit log went away"));
    assertThatThrownBy(() -> controller(tokens).create(ADMIN, REQUEST)).isInstanceOf(AuditUnavailableException.class);
    assertThat(tokens.list()).singleElement().satisfies(t -> {
      assertThat(t.status()).isEqualTo("revoked");
      assertThat(t.revokedBy()).isEqualTo("system");
    });
  }
}
