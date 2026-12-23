package com.winllc.dsp.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.audit.AuditLog;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

/** P2-AUD-11: readiness says when audit lines were dropped from stdout or the file, and stays up. */
class AuditHealthTest {
  @Test
  void droppedOutputLinesAreSaidAndLeaveTheServerReady() {
    Health quiet = Observability.auditHealth(null, new AuditLog.OutputQueue(0, 3, null));
    assertThat(quiet.getStatus()).isEqualTo(Status.UP);
    assertThat(quiet.getDetails()).isEmpty();

    // Before: nothing but a counter and one log line said so.
    Health dropped = Observability.auditHealth(null, new AuditLog.OutputQueue(12, 10_000, Instant.parse("2026-12-23T10:00:00Z")));
    assertThat(dropped.getStatus()).isEqualTo(Status.UP);
    assertThat(dropped.getDetails()).containsEntry("outputDropped", 12L);
    assertThat(dropped.getDetails().get("warning").toString()).contains("12 audit event(s)").contains("They are stored");

    // The store itself not writable is what takes the server out of rotation, as before.
    Health down = Observability.auditHealth("The audit store is not writable", new AuditLog.OutputQueue(12, 0, null));
    assertThat(down.getStatus()).isEqualTo(Status.DOWN);
    assertThat(down.getDetails()).containsOnlyKeys("error");
  }
}
