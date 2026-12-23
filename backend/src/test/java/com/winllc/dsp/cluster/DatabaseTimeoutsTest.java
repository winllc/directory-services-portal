package com.winllc.dsp.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.winllc.dsp.SharedDatabaseSupport;
import com.winllc.dsp.SharedDatabaseTest;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * DB-01 / CLU-03: every connection to the shared database has a statement timeout, an idle
 * transaction timeout, a limit on how long the driver waits for an answer and server-side
 * keepalives; a setting in the URL wins; the cluster leader's connection is its own, with the same
 * settings, and stopping does not wait for a database that stopped answering.
 */
@SharedDatabaseTest
class DatabaseTimeoutsTest {
  private final List<AutoCloseable> closing = new ArrayList<>();

  @AfterEach
  void close() throws Exception {
    for (AutoCloseable c : closing.reversed()) c.close();
  }

  static DatabaseProperties props(String url, Duration statementTimeout) {
    DatabaseProperties p = new DatabaseProperties();
    p.setUrl(url);
    p.setUsername(SharedDatabaseSupport.username());
    p.setPassword(SharedDatabaseSupport.password());
    p.setPoolSize(4);
    if (statementTimeout != null) p.setStatementTimeout(statementTimeout);
    return p;
  }

  HikariDataSource pool(DatabaseProperties p) {
    HikariDataSource ds = new SharedDatabase().dataSource(p, DatabaseConnections.of(p));
    closing.add(ds);
    return ds;
  }

  BlackHoleProxy proxy(String url) throws Exception {
    URI server = URI.create(url.substring("jdbc:".length()));
    BlackHoleProxy proxy = new BlackHoleProxy(server.getHost(), server.getPort());
    closing.add(proxy);
    return proxy;
  }

  static String through(String url, BlackHoleProxy proxy) {
    return url.replaceFirst("//[^/]+/", "//127.0.0.1:" + proxy.port() + "/");
  }

  static String show(Connection c, String setting) throws SQLException {
    try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SHOW " + setting)) {
      rs.next();
      return rs.getString(1);
    }
  }

  @Test
  void everyConnectionHasTheTimeoutsAndKeepalives() throws Exception {
    HikariDataSource ds = pool(props(SharedDatabaseSupport.newDatabase(), null));
    try (Connection c = ds.getConnection()) {
      assertThat(show(c, "statement_timeout")).isEqualTo("30s");
      assertThat(show(c, "idle_in_transaction_session_timeout")).isEqualTo("1min");
      assertThat(show(c, "tcp_keepalives_idle")).isEqualTo("30");
      assertThat(show(c, "tcp_keepalives_interval")).isEqualTo("10");
      assertThat(show(c, "tcp_keepalives_count")).isEqualTo("3");
      assertThat(show(c, "tcp_user_timeout")).isEqualTo("60000");
      // How long the driver waits for an answer: 30 s + 15 s.
      assertThat(c.getNetworkTimeout()).isEqualTo(45_000);
    }
    assertThat(ds.getLeakDetectionThreshold()).isEqualTo(60_000);
  }

  /**
   * pg_locks lists the whole server's locks, and other test contexts on the same server hold their
   * own leader lock in their own database: only this test's database counts.
   */
  private static final String THIS_DATABASE = "l.database = (SELECT oid FROM pg_database WHERE datname = current_database())";

  /** {@code url} with more parameters: CI's Testcontainers URL already has a query string. */
  private static String withParameters(String url, String parameters) {
    return url + (url.contains("?") ? "&" : "?") + parameters;
  }

  @Test
  void settingsInTheUrlWin() throws Exception {
    String url = withParameters(SharedDatabaseSupport.newDatabase(), "socketTimeout=7&options=-c%20statement_timeout%3D4000%20-c%20tcp_keepalives_idle%3D99");
    HikariDataSource ds = pool(props(url, null));
    try (Connection c = ds.getConnection()) {
      assertThat(c.getNetworkTimeout()).isEqualTo(7_000);
      assertThat(show(c, "statement_timeout")).isEqualTo("4s");
      assertThat(show(c, "tcp_keepalives_idle")).isEqualTo("99");
      // The ones the URL doesn't name keep the defaults.
      assertThat(show(c, "idle_in_transaction_session_timeout")).isEqualTo("1min");
    }
  }

  @Test
  void zeroTurnsTheTimeoutsOff() throws Exception {
    HikariDataSource ds = pool(props(SharedDatabaseSupport.newDatabase(), Duration.ZERO));
    try (Connection c = ds.getConnection()) {
      assertThat(show(c, "statement_timeout")).isEqualTo("0");
      assertThat(show(c, "idle_in_transaction_session_timeout")).isEqualTo("0");
      assertThat(c.getNetworkTimeout()).isZero();
      // The keepalives stay: they only drop clients that are gone.
      assertThat(show(c, "tcp_keepalives_idle")).isEqualTo("30");
    }
  }

  @Test
  void aStatementPastTheTimeoutIsCancelledAndTheConnectionReused() {
    HikariDataSource ds = pool(props(SharedDatabaseSupport.newDatabase(), Duration.ofSeconds(1)));
    JdbcTemplate jdbc = new JdbcTemplate(ds);
    long start = System.nanoTime();
    assertThatThrownBy(() -> jdbc.queryForObject("SELECT pg_sleep(10)", Object.class))
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining("statement timeout");
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
  }

  @Test
  void aTransactionLeftIdleIsEnded() throws Exception {
    HikariDataSource ds = pool(props(SharedDatabaseSupport.newDatabase(), Duration.ofSeconds(1)));
    try (Connection c = ds.getConnection()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("SELECT 1");
      }
      Thread.sleep(3_500);
      assertThatThrownBy(() -> {
        try (Statement s = c.createStatement()) {
          s.execute("SELECT 1");
        }
      }).isInstanceOf(SQLException.class);
    }
    // The pool hands out a working connection again.
    assertThat(new JdbcTemplate(ds).queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
  }

  @Test
  void aDatabaseThatStopsAnsweringFailsTheRequestInsteadOfHoldingItsThread() throws Exception {
    String url = SharedDatabaseSupport.newDatabase();
    BlackHoleProxy proxy = proxy(url);
    // Statement timeout 1 s: the driver waits 16 s for an answer.
    HikariDataSource ds = pool(props(through(url, proxy), Duration.ofSeconds(1)));
    try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
      s.execute("SELECT 1");
      // Cut off in the middle of a request (in a transaction, say): the next statement's answer never comes.
      proxy.swallow();
      long start = System.nanoTime();
      assertTimeoutPreemptively(Duration.ofSeconds(40), () -> {
        assertThatThrownBy(() -> s.execute("SELECT 1")).isInstanceOf(SQLException.class);
      });
      Duration took = Duration.ofNanos(System.nanoTime() - start);
      System.out.println("DB-01: the statement failed after " + took.toMillis() + " ms");
      assertThat(took).isGreaterThanOrEqualTo(Duration.ofSeconds(14)).isLessThan(Duration.ofSeconds(30));
    }
  }

  @Test
  void theLeaderUsesItsOwnConnectionWithTheSameSettings() throws Exception {
    DatabaseProperties p = props(SharedDatabaseSupport.newDatabase(), null);
    HikariDataSource ds = pool(p);
    DatabaseConnections connections = DatabaseConnections.of(p);
    StaticListableBeanFactory beans = new StaticListableBeanFactory();
    beans.addBean("connections", connections);
    ClusterLeader leader = new ClusterLeader(beans.getBeanProvider(DatabaseConnections.class), Cluster.standalone());
    try {
      leader.check();
      assertThat(leader.isLeader()).isTrue();
      // Not a pooled connection: the pool has every connection to lend.
      assertThat(ds.getHikariPoolMXBean().getActiveConnections()).isZero();
      // The session holding the lock has the keepalives that free it once its replica is gone.
      String sql = "SELECT a.pid FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid WHERE l.locktype = 'advisory' AND l.granted AND " + THIS_DATABASE;
      Integer pid = new JdbcTemplate(ds).queryForObject(sql, Integer.class);
      try (Connection c = connections.open()) {
        assertThat(show(c, "tcp_keepalives_idle")).isEqualTo("30");
        assertThat(show(c, "tcp_user_timeout")).isEqualTo("60000");
        assertThat(c.getNetworkTimeout()).isEqualTo(45_000);
      }
      assertThat(pid).isNotNull();
    } finally {
      leader.stop();
    }
    // Stopped: the session, and the lock with it, is gone. The server ends a session a moment
    // after its client closed the connection, so this asks until it has (asked once, at once, the
    // lock was still listed on a busy machine).
    String left = "SELECT count(*) FROM pg_locks l WHERE l.locktype = 'advisory' AND " + THIS_DATABASE;
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
    Integer locks = new JdbcTemplate(ds).queryForObject(left, Integer.class);
    while (locks != null && locks != 0 && System.nanoTime() < deadline) {
      Thread.sleep(20);
      locks = new JdbcTemplate(ds).queryForObject(left, Integer.class);
    }
    assertThat(locks).isZero();
  }

  /**
   * P2-CLU-08: a migration waited without limit for a lock on its table, and while it waited
   * every other statement on the table queued behind it.
   */
  @Test
  void aMigrationThatCantGetItsLockFailsTheStartInsteadOfWaiting() throws Exception {
    String url = SharedDatabaseSupport.newDatabase();
    DatabaseProperties p = props(url, null);
    DatabaseConnections connections = DatabaseConnections.of(p);
    // The schema as the release before V16 left it; V16 builds two indexes on dsp_job.
    org.flywaydb.core.Flyway.configure().dataSource(url, SharedDatabaseSupport.username(), SharedDatabaseSupport.password())
        .locations("classpath:db/migration").target("15").load().migrate();
    try (Connection holder = connections.open()) {
      holder.setAutoCommit(false);
      try (Statement st = holder.createStatement()) {
        st.execute("LOCK TABLE dsp_job IN ACCESS EXCLUSIVE MODE");
      }
      long start = System.nanoTime();
      assertThatThrownBy(() -> SharedDatabase.migrate(connections, Duration.ofSeconds(2)))
          .hasStackTraceContaining("lock timeout");
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
      holder.rollback();
    }
    // The lock gone, the same start succeeds, with the limits the migration connection is given.
    assertThat(SharedDatabase.migrate(connections, SharedDatabase.MIGRATION_LOCK_TIMEOUT).success).isTrue();
    assertThat(new JdbcTemplate(pool(p)).queryForObject("SELECT count(*) FROM pg_indexes WHERE tablename = 'dsp_job'", Integer.class)).isGreaterThan(1);
  }

  /**
   * P2-CLU-04: the leader asked only whether its connection was alive. A session that lost the
   * lock while it lived (behind a pooler in transaction mode: the lock is on another session, or
   * that session was closed) went on leading beside the replica that took the lock.
   */
  @Test
  void aLeaderWhoseSessionLostTheLockStepsDown() throws Exception {
    String url = SharedDatabaseSupport.newDatabase();
    DatabaseProperties p = props(url, null);
    pool(p); // migrates the new database
    DatabaseConnections connections = DatabaseConnections.of(p);
    StaticListableBeanFactory beans = new StaticListableBeanFactory();
    beans.addBean("connections", connections);
    ClusterLeader leader = new ClusterLeader(beans.getBeanProvider(DatabaseConnections.class), Cluster.standalone());
    java.util.List<Boolean> told = new java.util.concurrent.CopyOnWriteArrayList<>();
    leader.watch(told::add);
    try {
      leader.check();
      assertThat(leader.isLeader()).isTrue();
      // Still held: nothing changes at the next check.
      leader.check();
      assertThat(leader.isLeader()).isTrue();
      assertThat(told).containsExactly(true);
      // The session lets go of the lock and lives on; another session takes it.
      java.lang.reflect.Field held = ClusterLeader.class.getDeclaredField("connection");
      held.setAccessible(true);
      Connection session = (Connection) held.get(leader);
      try (java.sql.Statement st = session.createStatement()) {
        st.execute("SELECT pg_advisory_unlock_all()");
      }
      assertThat(session.isValid(3)).isTrue();
      try (Connection other = connections.open(); java.sql.Statement st = other.createStatement()) {
        try (java.sql.ResultSet rs = st.executeQuery("SELECT pg_try_advisory_lock(hashtextextended('dsp-leader', 0))")) {
          assertThat(rs.next() && rs.getBoolean(1)).isTrue();
        }
        leader.check();
        assertThat(leader.isLeader()).isFalse();
        assertThat(told).containsExactly(true, false);
        // While the other session leads, this replica does not.
        leader.check();
        assertThat(leader.isLeader()).isFalse();
      }
      // The other session is gone: this replica leads again.
      leader.check();
      assertThat(leader.isLeader()).isTrue();
      assertThat(told).containsExactly(true, false, true);
    } finally {
      leader.stop();
    }
  }

  @Test
  void stoppingTheLeaderDoesNotWaitForADatabaseThatStoppedAnswering() throws Exception {
    String url = SharedDatabaseSupport.newDatabase();
    pool(props(url, null)); // migrates the new database
    BlackHoleProxy proxy = proxy(url);
    DatabaseConnections connections = DatabaseConnections.of(props(through(url, proxy), null));
    StaticListableBeanFactory beans = new StaticListableBeanFactory();
    beans.addBean("connections", connections);
    ClusterLeader leader = new ClusterLeader(beans.getBeanProvider(DatabaseConnections.class), Cluster.standalone());
    AtomicBoolean told = new AtomicBoolean(true);
    leader.watch(told::set);
    leader.check();
    assertThat(leader.isLeader()).isTrue();
    proxy.swallow();
    long start = System.nanoTime();
    assertTimeoutPreemptively(Duration.ofSeconds(20), () -> leader.stop());
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    assertThat(leader.isLeader()).isFalse();
    assertThat(told).isFalse();
  }

  @Test
  void aWarningWhenTheServerIsNotVerified() {
    assertThat(new DatabaseConnections("jdbc:postgresql://db.example:5432/dsp", "", "", Duration.ZERO).transportWarning())
        .contains("no sslmode").contains("sslmode=verify-full");
    assertThat(new DatabaseConnections("jdbc:postgresql://db.example:5432/dsp?sslmode=require", "", "", Duration.ZERO).transportWarning())
        .contains("sslmode=require").contains("not checked");
    assertThat(new DatabaseConnections("jdbc:postgresql://db1.example,db2.example:5433/dsp?ApplicationName=x&sslmode=verify-ca", "", "", Duration.ZERO)
        .transportWarning()).contains("verify-ca");
    assertThat(new DatabaseConnections("jdbc:postgresql://db.example/dsp?sslmode=verify-full&sslrootcert=/ca.pem", "", "", Duration.ZERO)
        .transportWarning()).isNull();
    // On this machine: nothing to warn about.
    assertThat(new DatabaseConnections("jdbc:postgresql://localhost:5432/dsp", "", "", Duration.ZERO).transportWarning()).isNull();
    assertThat(new DatabaseConnections("jdbc:postgresql://127.0.0.1/dsp", "", "", Duration.ZERO).transportWarning()).isNull();
    assertThat(new DatabaseConnections("jdbc:postgresql://[::1]:5432/dsp", "", "", Duration.ZERO).transportWarning()).isNull();
    assertThat(new DatabaseConnections("jdbc:postgresql:dsp", "", "", Duration.ZERO).transportWarning()).isNull();
    assertThat(new DatabaseConnections("jdbc:postgresql://localhost,db.example/dsp", "", "", Duration.ZERO).transportWarning()).isNotNull();
  }
}
