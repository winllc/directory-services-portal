package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.winllc.dsp.cluster.Cluster;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Converting the original audit files is a startup task, not part of making the audit log (AUD-13):
 * until it is done the audit log is not ready and stores nothing, so the converted events come
 * first in the chain.
 */
class AuditPreparationTest {
  static final JsonMapper MAPPER = JsonMapper.builder().build();

  @TempDir Path dir;

  private static String legacyLine(String id, String at, String action) {
    return "{\"id\":\"audit-" + id + "\",\"at\":\"" + at + "\",\"action\":\"" + action + "\",\"outcome\":\"success\","
        + "\"actor\":{\"username\":\"admin\",\"dn\":\"uid=admin,dc=x\"}}\n";
  }

  @Test
  void theOriginalFilesAreConvertedByTheStartupTaskAndNothingIsStoredBefore() throws Exception {
    Path auditDir = dir.resolve("audit");
    Files.createDirectories(auditDir);
    // Two months, the second in two files, each file out of order.
    Files.writeString(auditDir.resolve("audit-2026-09.jsonl"),
        legacyLine("3b241101-e2bb-4255-8caf-4136c566a962", "2026-09-20T10:00:00Z", "entry.update")
            + legacyLine("0b7e7b63-6c7e-4bb4-8c43-7a0c3f1b6b2c", "2026-09-02T10:00:00Z", "entry.create"));
    Files.writeString(auditDir.resolve("audit-2026-10.jsonl"),
        legacyLine("9c0f5f8e-0d61-4c0e-9a55-1f7d6b1e2a3b", "2026-10-05T10:00:00Z", "entry.delete"));
    // A copy left in legacy/ by an earlier start that moved a file of the same name.
    Files.createDirectories(auditDir.resolve("legacy"));
    Files.writeString(auditDir.resolve("legacy/audit-2026-10.jsonl.1"),
        legacyLine("1c0f5f8e-0d61-4c0e-9a55-1f7d6b1e2a3b", "2026-10-01T10:00:00Z", "group.update"));

    AuditLog log = AuditChainTest.unpreparedLog(auditDir, Cluster.standalone());
    // Nothing converted yet: the log is made at once, whatever the history.
    assertThat(auditDir.resolve("legacy/MIGRATED")).doesNotExist();
    assertThat(auditDir.resolve("audit-2026-09.jsonl")).exists();
    assertThat(log.unavailable()).contains("Converting the original audit files").contains("once this is done");
    assertThatThrownBy(log::requireWritable).isInstanceOf(AuditUnavailableException.class);
    // A system event meanwhile is not stored (it would come before the history); a security event is refused.
    assertThat(log.event("system.started").system().success()).isNull();
    assertThatThrownBy(() -> log.event("entry.update").system().success()).isInstanceOf(AuditUnavailableException.class);

    log.prepare();
    assertThat(log.unavailable()).isNull();
    assertThat(auditDir.resolve("legacy/MIGRATED")).content().startsWith("Migrated 4 event(s)");
    log.event("system.started").system().success();

    List<String> order = new ArrayList<>();
    for (AuditStore.Stored s : log.store().readAfter(0, 100)) {
      JsonNode n = MAPPER.readTree(s.line());
      order.add(n.get("action").asString());
    }
    assertThat(order).containsExactly("entry.create", "entry.update", "group.update", "entry.delete", "system.started");
    assertThat(log.store().verify().intact()).isTrue();

    // A second start has nothing to do: ready at once.
    assertThat(AuditChainTest.unpreparedLog(auditDir, Cluster.standalone()).unavailable()).isNull();
  }
}
