package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.winllc.dsp.audit.AuditLog;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The SIEM pull API after retention removed events a client hadn't read. In a context (and audit
 * trail) of its own: it prunes, which the other tests' trail must not see.
 */
@TestPropertySource(properties = "dsp.test.context=audit-pull-pruned")
class AuditPullPrunedTest extends ApiTestSupport {
  @Autowired AuditLog audit;

  /** AUD-22: a cursor into events retention removed gets a header saying so; the body is unchanged. */
  @Test
  void aPullAfterEventsRetentionRemovedSaysSo() throws Exception {
    Client admin = login("admin");
    String token = body(admin.post("/api/admin/audit/tokens", Map.of("name", "SIEM behind"))).get("secret").asString();
    login("bob"); // a few events to read
    // A SIEM whose cursor is the oldest event kept; retention then removes it and the next two.
    long cursor = audit.store().first().seq();
    long prunedTo = cursor + 2;
    audit.store().prune(s -> s.seq() <= prunedTo);
    assertThat(audit.store().first().seq()).isGreaterThan(prunedTo);

    MvcResult behind = anonymous(get("/api/audit/events?after=" + cursor + "&limit=5").header("Authorization", "Bearer " + token));
    assertThat(status(behind)).isEqualTo(200);
    assertThat(behind.getResponse().getHeader("X-Audit-Pruned-Through")).isEqualTo(String.valueOf(prunedTo));
    String firstLine = behind.getResponse().getContentAsString().split("\n")[0];
    assertThat(mapper.readTree(firstLine).get("seq").asLong()).isGreaterThan(prunedTo);
    // Also as JSON, and from the start.
    MvcResult fromStart = anonymous(get("/api/audit/events?limit=1").header("Authorization", "Bearer " + token).accept(MediaType.APPLICATION_JSON));
    assertThat(fromStart.getResponse().getHeader("X-Audit-Pruned-Through")).isNotNull();
    assertThat(body(fromStart).get("events")).hasSize(1);

    // A cursor at or past what was removed: nothing missed, no header.
    MvcResult caughtUp = anonymous(get("/api/audit/events?after=" + prunedTo + "&limit=5").header("Authorization", "Bearer " + token));
    assertThat(caughtUp.getResponse().getHeader("X-Audit-Pruned-Through")).isNull();
    long head = audit.store().headSeq();
    MvcResult atHead = anonymous(get("/api/audit/events?after=" + (head - 1) + "&limit=5").header("Authorization", "Bearer " + token));
    assertThat(atHead.getResponse().getHeader("X-Audit-Pruned-Through")).isNull();
  }
}
