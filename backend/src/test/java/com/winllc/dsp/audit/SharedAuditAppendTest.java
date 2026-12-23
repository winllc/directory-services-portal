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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
 * Audit events written to the shared database: while the chain's lock is held (another replica
 * writing, or one that stopped answering), this replica's writers wait in turn in memory, holding
 * one database connection between them, not one each; and a lock held too long fails the write in
 * seconds instead of holding the request (AUD-08). An event written in a caller's transaction goes
 * to the outputs once that commits, and not if it rolls back (AUD-20).
 */
@SharedDatabaseTest
class SharedAuditAppendTest {
  static final int POOL = 4;

  @TempDir Path dir;
  HikariDataSource ds;
  JdbcAuditStore store;
  TransactionTemplate tx;
  ExecutorService pool;

  @BeforeEach
  void setUp() {
    ds = new HikariDataSource();
    ds.setJdbcUrl(SharedDatabaseSupport.newDatabase());
    ds.setUsername(SharedDatabaseSupport.username());
    ds.setPassword(SharedDatabaseSupport.password());
    ds.setMaximumPoolSize(POOL);
    Flyway.configure().dataSource(ds).load().migrate();
    JdbcTemplate jdbc = new JdbcTemplate(ds);
    tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("jdbc", jdbc, "tx", tx, "docs", new SharedDocuments(jdbc, tx)));
    Cluster cluster = new Cluster(beans.getBeanProvider(JdbcTemplate.class), beans.getBeanProvider(TransactionTemplate.class),
        beans.getBeanProvider(SharedDocuments.class), beans.getBeanProvider(net.javacrumbs.shedlock.core.LockProvider.class));
    store = new JdbcAuditStore(cluster, dir.resolve("audit"));
    pool = Executors.newFixedThreadPool(12, r -> {
      Thread t = new Thread(r, "audit-writer");
      t.setDaemon(true);
      writers.add(t);
      return t;
    });
  }

  private final List<Thread> writers = new java.util.concurrent.CopyOnWriteArrayList<>();

  /**
   * Waits until {@code n} writers are where the test wants them: one waiting for the chain's lock
   * in the database, the others parked in memory behind it.
   */
  private void awaitWritersWaiting(int n) throws Exception {
    String sql = "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock' AND wait_event = 'advisory'";
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
    // Not from the pool, whose connections the test counts.
    try (Connection watch = java.sql.DriverManager.getConnection(ds.getJdbcUrl(), ds.getUsername(), ds.getPassword());
        PreparedStatement s = watch.prepareStatement(sql)) {
      while (true) {
        long parked = writers.stream().filter(t -> switch (t.getState()) {
          case WAITING, TIMED_WAITING, BLOCKED -> true;
          default -> false;
        }).count();
        long inDatabase;
        try (java.sql.ResultSet rs = s.executeQuery()) {
          rs.next();
          inDatabase = rs.getLong(1);
        }
        if (writers.size() == n && inDatabase == 1 && parked == n - 1) return;
        if (System.nanoTime() > deadline) {
          throw new AssertionError("writers started " + writers.size() + ", waiting in the database " + inDatabase + ", parked " + parked);
        }
        Thread.sleep(20);
      }
    }
  }

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
    ds.close();
  }

  /** Another replica's session holding the chain's lock, as during its own write. */
  private Connection holdLock() throws Exception {
    // Not from the pool: another replica's connection.
    Connection other = java.sql.DriverManager.getConnection(ds.getJdbcUrl(), ds.getUsername(), ds.getPassword());
    other.setAutoCommit(false);
    try (PreparedStatement s = other.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
      s.setString(1, JdbcAuditStore.LOCK);
      s.execute();
    }
    return other;
  }

  private Future<AuditStore.Stored> write(int i) {
    return pool.submit(() -> store.append(AuditChainTest.event("system.started", "2026-01-01T00:00:0" + (i % 10) + ".000Z"), null));
  }

  @Test
  void writersWaitingForTheLockHoldOneConnectionBetweenThem() throws Exception {
    store.append(AuditChainTest.event("system.started", "2026-01-01T00:00:00.000Z"), null);
    List<Future<AuditStore.Stored>> writes = new ArrayList<>();
    try (Connection other = holdLock()) {
      for (int i = 0; i < 10; i++) writes.add(write(i));
      awaitWritersWaiting(10);
      // One writer waits for the lock in the database; the others wait in memory. The rest of the
      // pool stays free for requests.
      assertThat(ds.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
      assertThat(writes).noneMatch(Future::isDone);
      other.commit();
    }
    for (Future<AuditStore.Stored> w : writes) w.get(20, TimeUnit.SECONDS);
    assertThat(store.headSeq()).isEqualTo(11);
    assertThat(store.verify().intact()).isTrue();
  }

  @Test
  void aLockHeldTooLongFailsTheWriteInSeconds() throws Exception {
    store.append(AuditChainTest.event("system.started", "2026-01-01T00:00:00.000Z"), null);
    try (Connection other = holdLock()) {
      long started = System.nanoTime();
      assertThatThrownBy(() -> store.append(AuditChainTest.event("system.started", "2026-01-01T00:00:01.000Z"), null))
          .isInstanceOf(IOException.class).hasMessageContaining("lock timeout");
      long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      assertThat(tookMillis).isBetween(4000L, 15000L);
      other.rollback();
    }
    // Writes go on once the lock is free; the chain is whole.
    store.append(AuditChainTest.event("system.started", "2026-01-01T00:00:02.000Z"), null);
    assertThat(store.headSeq()).isEqualTo(2);
    assertThat(store.verify().intact()).isTrue();
  }

  @Test
  void anEventInACallersTransactionGoesToTheOutputsOnlyOnceItCommits() throws Exception {
    List<Long> emitted = new java.util.concurrent.CopyOnWriteArrayList<>();
    tx.executeWithoutResult(status -> {
      try {
        store.append(AuditChainTest.event("system.started", "2026-01-01T00:00:00.000Z"), s -> emitted.add(s.seq()));
      } catch (IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
      assertThat(emitted).as("not before the transaction commits").isEmpty();
      status.setRollbackOnly();
    });
    assertThat(emitted).as("rolled back: never stored, never sent").isEmpty();
    assertThat(store.headSeq()).isZero();

    tx.executeWithoutResult(status -> {
      try {
        store.append(AuditChainTest.event("system.started", "2026-01-01T00:00:01.000Z"), s -> emitted.add(s.seq()));
      } catch (IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
      assertThat(emitted).isEmpty();
    });
    assertThat(emitted).containsExactly(1L);
    // Outside a transaction: sent once stored, as before.
    store.append(AuditChainTest.event("system.started", "2026-01-01T00:00:02.000Z"), s -> emitted.add(s.seq()));
    assertThat(emitted).containsExactly(1L, 2L);
  }

  /** P2-AUD-02: a search that was cut short goes on below the last seq it read, in the table too. */
  @Test
  void aScanCanStartBelowAnySeq() throws Exception {
    for (int i = 0; i < 25; i++) store.append(AuditChainTest.event("system.started", "2026-01-01T00:00:00.000Z"), null);
    List<Long> all = new ArrayList<>();
    store.scanNewestFirst(null, s -> all.add(s.seq()));
    assertThat(all).hasSize(25).isSortedAccordingTo(java.util.Comparator.reverseOrder());
    long middle = all.get(10);
    List<Long> below = new ArrayList<>();
    store.scanNewestFirst(null, middle, s -> below.add(s.seq()));
    assertThat(below).as("only the events before it, newest first").isEqualTo(all.subList(11, 25));
    List<Long> none = new ArrayList<>();
    store.scanNewestFirst(null, all.get(24), s -> none.add(s.seq()));
    assertThat(none).isEmpty();
    List<Long> everything = new ArrayList<>();
    store.scanNewestFirst(null, Long.MAX_VALUE, s -> everything.add(s.seq()));
    assertThat(everything).isEqualTo(all);
  }
}
