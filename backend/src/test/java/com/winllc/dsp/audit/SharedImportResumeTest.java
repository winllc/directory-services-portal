package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.winllc.dsp.SharedDatabaseSupport;
import com.winllc.dsp.SharedDatabaseTest;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.SharedDocuments;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The first start of an instance on the shared database copies its audit files in a chunk at a
 * time, carries on where an interrupted copy stopped, and no replica appends meanwhile (AUD-13).
 * Before, the copy was one transaction inside startup: a long one outlasted the startup probe, was
 * rolled back and started over on every restart.
 */
@SharedDatabaseTest
class SharedImportResumeTest {
  @TempDir Path data;
  HikariDataSource ds;
  Cluster cluster;
  JdbcTemplate jdbc;

  @BeforeEach
  void database() {
    ds = new HikariDataSource();
    ds.setJdbcUrl(SharedDatabaseSupport.newDatabase());
    ds.setUsername(SharedDatabaseSupport.username());
    ds.setPassword(SharedDatabaseSupport.password());
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = new JdbcTemplate(ds);
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("jdbc", jdbc, "tx", tx, "docs", new SharedDocuments(jdbc, tx)));
    cluster = new Cluster(beans.getBeanProvider(JdbcTemplate.class), beans.getBeanProvider(TransactionTemplate.class),
        beans.getBeanProvider(SharedDocuments.class), beans.getBeanProvider(net.javacrumbs.shedlock.core.LockProvider.class));
  }

  @AfterEach
  void close() {
    if (ds != null) ds.close();
  }

  /** {@code n} events in the audit files of a single instance (written at once, as a migration does). */
  private FileAuditStore files(Path dir, int n) throws IOException {
    AuditLog log = AuditChainTest.newLog(dir);
    List<AuditEvent> events = new ArrayList<>(n);
    for (int i = 0; i < n; i++) events.add(log.event("test.event").system().detail("i", i).build(AuditEvent.SUCCESS, null));
    FileAuditStore files = new FileAuditStore(dir);
    files.appendAll(events);
    return new FileAuditStore(dir);
  }

  /** As an import interrupted after copying the events up to {@code seq}: those rows, and the marker of a copy under way. */
  private void interruptedAfter(FileAuditStore files, long seq) {
    List<Object[]> rows = new ArrayList<>();
    files.scanOldestFirst(s -> {
      if (s.seq() > seq) return false;
      rows.add(new Object[] {s.seq(), JdbcAuditStore.monthOf(s.time()), s.line()});
      return true;
    });
    jdbc.batchUpdate("INSERT INTO dsp_audit_event (seq, event_month, line) VALUES (?, ?, ?)", rows);
    jdbc.update("INSERT INTO dsp_document (name, version, content) VALUES (?, 1, ?)", JdbcAuditStore.IMPORT_MARKER,
        JdbcAuditStore.IMPORTING + files.headSeq() + ":" + files.headHash());
  }

  @Test
  void anInterruptedImportCarriesOnWhereItStopped() throws Exception {
    FileAuditStore files = files(data.resolve("audit"), 25_000);
    interruptedAfter(files, 12_345);

    JdbcAuditStore shared = new JdbcAuditStore(cluster, data.resolve("audit"));
    assertThat(shared.importPending(files)).isTrue();
    assertThat(shared.importFrom(files)).as("only what was left").isEqualTo(25_000 - 12_345);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_audit_event", Long.class)).isEqualTo(25_000);
    assertThat(shared.headHash()).isEqualTo(files.headHash());
    assertThat(shared.verify().intact()).isTrue();
    assertThat(jdbc.queryForObject("SELECT content FROM dsp_document WHERE name = ?", String.class, JdbcAuditStore.IMPORT_MARKER))
        .isEqualTo(files.headSeq() + ":" + files.headHash());
    // Done: the next start has nothing to do.
    assertThat(new JdbcAuditStore(cluster, data.resolve("audit")).importPending(new FileAuditStore(data.resolve("audit")))).isFalse();
  }

  @Test
  void noReplicaAppendsWhileACopyIsUnderWay() throws Exception {
    FileAuditStore files = files(data.resolve("audit"), 3_000);
    interruptedAfter(files, 1_000);
    AuditLog other = AuditChainTest.newLog(data.resolve("other"));
    JdbcAuditStore replica = new JdbcAuditStore(cluster, data.resolve("other"));

    assertThat(replica.writable()).isFalse();
    assertThatThrownBy(() -> replica.append(other.event("test.other").system().build(AuditEvent.SUCCESS, null), null, null))
        .isInstanceOf(IOException.class).hasMessageContaining("being imported");
    assertThat(jdbc.queryForObject("SELECT max(seq) FROM dsp_audit_event", Long.class)).isEqualTo(1_000);

    new JdbcAuditStore(cluster, data.resolve("audit")).importFrom(files);
    assertThat(replica.writable()).isTrue();
    AuditStore.Stored next = replica.append(other.event("test.other").system().build(AuditEvent.SUCCESS, null), null, null);
    assertThat(next.seq()).isEqualTo(3_001);
    assertThat(replica.verify().intact()).isTrue();
  }

  @Test
  void aCopyOfOtherFilesIsNotCarriedOn() throws Exception {
    // The rows copied so far are another chain's: the files changed since. Refused, not mixed.
    FileAuditStore before = files(data.resolve("before"), 500);
    interruptedAfter(before, 200);
    FileAuditStore files = files(data.resolve("audit"), 500);
    jdbc.update("UPDATE dsp_document SET content = ? WHERE name = ?", JdbcAuditStore.IMPORTING + files.headSeq() + ":" + files.headHash(),
        JdbcAuditStore.IMPORT_MARKER);
    assertThatThrownBy(() -> new JdbcAuditStore(cluster, data.resolve("audit")).importFrom(files))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("are not the ones in");
  }

  @Test
  void theAuditLogIsReadyOnlyOnceItsFilesAreImported() throws Exception {
    files(data.resolve("audit"), 2_500);
    AuditLog log = AuditChainTest.unpreparedLog(data.resolve("audit"), cluster);
    assertThat(log.unavailable()).contains("Importing this instance's audit events");
    assertThat(log.event("system.started").system().success()).isNull();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_audit_event", Long.class)).isZero();

    log.prepare();
    assertThat(log.unavailable()).isNull();
    assertThat(log.event("system.started").system().success().seq()).isEqualTo(2_501);
    assertThat(log.store().verify().intact()).isTrue();
  }

  @Test
  void anInstanceWithFilesNeverImportedStillRefusesToStart() throws Exception {
    files(data.resolve("first"), 10);
    AuditChainTest.unpreparedLog(data.resolve("first"), cluster).prepare();
    files(data.resolve("second"), 10);
    // Known when the audit log is made (nothing to convert first): the start stops, as before.
    assertThatThrownBy(() -> AuditChainTest.unpreparedLog(data.resolve("second"), cluster))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("Refusing to start").hasMessageContaining("not the ones imported");
  }
}
