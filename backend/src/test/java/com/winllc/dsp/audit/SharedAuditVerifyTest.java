package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.SharedDatabaseSupport;
import com.winllc.dsp.SharedDatabaseTest;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.SharedDocuments;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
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
 * P2-AUD-06: the integrity check reads the shared store a page at a time, with no snapshot, and
 * any replica's retention run may delete events meanwhile. Only the first event read was judged by
 * what retention records; a gap further on was reported as "events … are missing": a false tamper
 * alert, recorded with severity alert and forwarded.
 */
@SharedDatabaseTest
class SharedAuditVerifyTest {
  @TempDir Path dir;
  HikariDataSource ds;
  JdbcTemplate jdbc;
  Cluster cluster;

  @BeforeEach
  void setUp() {
    ds = new HikariDataSource();
    ds.setJdbcUrl(SharedDatabaseSupport.newDatabase());
    ds.setUsername(SharedDatabaseSupport.username());
    ds.setPassword(SharedDatabaseSupport.password());
    ds.setMaximumPoolSize(4);
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = new JdbcTemplate(ds);
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("jdbc", jdbc, "tx", tx, "docs", new SharedDocuments(jdbc, tx)));
    cluster = new Cluster(beans.getBeanProvider(JdbcTemplate.class), beans.getBeanProvider(TransactionTemplate.class),
        beans.getBeanProvider(SharedDocuments.class), beans.getBeanProvider(net.javacrumbs.shedlock.core.LockProvider.class));
  }

  @AfterEach
  void tearDown() {
    ds.close();
  }

  /** A store that reads the chain ten events a query and runs {@code between} once, after the first ten were checked. */
  private JdbcAuditStore store(Runnable between) throws IOException {
    AtomicInteger visited = new AtomicInteger();
    JdbcAuditStore store = new JdbcAuditStore(cluster, dir.resolve("audit")) {
      @Override
      public void scanOldestFirst(Visitor visitor) {
        super.scanOldestFirst(s -> {
          boolean more = visitor.visit(s);
          // The walk of the prune itself comes through here too: only the first walk counts.
          if (visited.incrementAndGet() == 10 && between != null) between.run();
          return more;
        });
      }
    };
    store.walkPage = 10;
    return store;
  }

  private static void fill(JdbcAuditStore store, int n) throws IOException {
    for (int i = 0; i < n; i++) store.append(AuditChainTest.event("entry.update", "2026-10-16T02:10:11.000Z"), null);
  }

  @Test
  void retentionRunningDuringTheCheckIsNotReportedAsTampering() throws Exception {
    JdbcAuditStore[] holder = new JdbcAuditStore[1];
    // Another replica's retention run, between the first and the second page of the check: events 1 to 25 go.
    JdbcAuditStore store = store(() -> {
      try {
        AuditStore.Pruned pruned = holder[0].prune(s -> s.seq() <= 25);
        assertThat(pruned.count()).isEqualTo(25);
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
    });
    holder[0] = store;
    fill(store, 40);

    AuditStore.Verification v = store.verify();
    // Before: Broken at seq 11, "events 11 to 25 are missing".
    assertThat(v.problem()).isNull();
    assertThat(v.intact()).isTrue();
    assertThat(v.anchorSeq()).isEqualTo(26);
    assertThat(v.anchorIsGenesis()).isFalse();
    assertThat(v.lastSeq()).isEqualTo(40);
    assertThat(v.checked()).isEqualTo(15);
    assertThat(jdbc.queryForObject("SELECT min(seq) FROM dsp_audit_event", Long.class)).isEqualTo(26);

    // And the next check, with nothing running beside it, says the same.
    AuditStore.Verification again = store(null).verify();
    assertThat(again.intact()).isTrue();
    assertThat(again.anchorSeq()).isEqualTo(26);
  }

  @Test
  void eventsDeletedByHandDuringTheCheckAreStillReported() throws Exception {
    // Not retention: nothing records that these were pruned.
    JdbcAuditStore store = store(() -> jdbc.update("DELETE FROM dsp_audit_event WHERE seq BETWEEN 15 AND 17"));
    fill(store, 40);
    AuditStore.Verification v = store.verify();
    assertThat(v.intact()).isFalse();
    assertThat(v.brokenSeq()).isEqualTo(15);
    assertThat(v.problem()).isEqualTo("events 15 to 17 are missing");
  }

  @Test
  void eventsDeletedBeyondWhatRetentionPrunedAreStillReported() throws Exception {
    JdbcAuditStore[] holder = new JdbcAuditStore[1];
    // Retention prunes 1 to 12 meanwhile, and someone deletes 20 to 22 as well.
    JdbcAuditStore store = store(() -> {
      try {
        holder[0].prune(s -> s.seq() <= 12);
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
      jdbc.update("DELETE FROM dsp_audit_event WHERE seq BETWEEN 20 AND 22");
    });
    holder[0] = store;
    fill(store, 40);
    AuditStore.Verification v = store.verify();
    assertThat(v.intact()).isFalse();
    assertThat(v.brokenSeq()).isEqualTo(20);
    assertThat(v.problem()).isEqualTo("events 20 to 22 are missing");
  }
}
