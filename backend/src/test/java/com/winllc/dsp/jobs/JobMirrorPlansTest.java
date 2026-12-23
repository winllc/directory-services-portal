package com.winllc.dsp.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.SharedDatabaseSupport;
import com.winllc.dsp.SharedDatabaseTest;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * DB-02, P2-TEST-13 (gap 6): the four statements every replica runs on {@code dsp_job} every two
 * seconds are answered from an index, by a condition on it. The statements are {@link JobMirror}'s
 * own constants, so a change to one is explained here as it runs; and "an index is used" is not
 * enough, because reading a whole index and filtering the rows passes that too.
 */
@SharedDatabaseTest
class JobMirrorPlansTest {
  HikariDataSource ds;
  JdbcTemplate jdbc;

  @BeforeEach
  void aDayOfJobs() {
    ds = new HikariDataSource();
    ds.setJdbcUrl(SharedDatabaseSupport.newDatabase());
    ds.setUsername(SharedDatabaseSupport.username());
    ds.setPassword(SharedDatabaseSupport.password());
    ds.setMaximumPoolSize(2);
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = new JdbcTemplate(ds);
    // 5,000 jobs that finished within the last day, 20 past their retention, 30 unfinished on
    // three replicas (10 of them with a heartbeat that stopped): what the table looks like in use.
    jdbc.update("""
        INSERT INTO dsp_job (id, owner, replica, view_json, result_json, status, background, created_at, updated_at, finished_at)
        SELECT 'done-' || n, 'user' || (n % 40), 'replica-' || (n % 3), '{}', repeat('x', 2000), 'SUCCEEDED', true,
               now() - (n % 1400) * interval '1 minute', now() - (n % 1400) * interval '1 minute', now() - (n % 1400) * interval '1 minute'
        FROM generate_series(1, 5000) n""");
    jdbc.update("""
        INSERT INTO dsp_job (id, owner, replica, view_json, status, background, created_at, updated_at, finished_at)
        SELECT 'old-' || n, 'user' || n, 'replica-0', '{}', 'FAILED', true, now() - interval '3 days', now() - interval '3 days', now() - interval '2 days'
        FROM generate_series(1, 20) n""");
    jdbc.update("""
        INSERT INTO dsp_job (id, owner, replica, view_json, status, background, cancel_requested, created_at, updated_at)
        SELECT 'open-' || n, 'user' || n, 'replica-' || (n % 3), '{}', CASE WHEN n % 2 = 0 THEN 'RUNNING' ELSE 'QUEUED' END, true, n % 7 = 0,
               now() - interval '10 minutes', CASE WHEN n % 3 = 2 THEN now() - interval '5 minutes' ELSE now() END
        FROM generate_series(1, 30) n""");
    jdbc.execute("ANALYZE dsp_job");
  }

  @AfterEach
  void close() {
    ds.close();
  }

  /** The plan of a statement with its parameters, as PostgreSQL would run it now. */
  String plan(String sql, Object... args) {
    return String.join("\n", jdbc.queryForList("EXPLAIN " + sql, String.class, args));
  }

  @Test
  void eachStatementIsAnsweredByAConditionOnItsIndex() {
    new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(status -> {
      // No sequential scans: on a table this small one could win on cost, and then a missing or
      // unusable index would only show as a slower plan nobody reads.
      jdbc.execute("SET LOCAL enable_seqscan = off");
      assertThat(plan(JobMirror.HEARTBEAT_SQL, "replica-1")).as("the heartbeat")
          .contains("dsp_job_unfinished").containsPattern("Index Cond: \\(.*replica.*=").doesNotContain("Seq Scan");
      assertThat(plan(JobMirror.CANCEL_REQUESTS_SQL, "replica-1")).as("the cancel requests")
          .contains("dsp_job_unfinished").containsPattern("Index Cond: \\(.*replica.*=").doesNotContain("Seq Scan");
      assertThat(plan(JobMirror.STOPPED_SQL, JobMirror.STOPPED_AFTER.toMillis())).as("the jobs of replicas that stopped")
          .contains("dsp_job_unfinished").containsPattern("Index Cond: \\(.*updated_at.*<").doesNotContain("Seq Scan");
      assertThat(plan(JobMirror.PAST_RETENTION_SQL, Timestamp.from(Instant.now().minus(Duration.ofDays(1))))).as("the jobs past their retention")
          .contains("dsp_job_finished").containsPattern("Index Cond: \\(.*finished_at.*<").doesNotContain("Seq Scan");
      status.setRollbackOnly();
    });
  }

  /** The statements find what they are for in that table, so the plans above are of working queries. */
  @Test
  void theStatementsFindTheirRows() {
    assertThat(jdbc.queryForList(JobMirror.CANCEL_REQUESTS_SQL, String.class, "replica-1")).containsExactlyInAnyOrder("open-7", "open-28");
    List<String> stopped = jdbc.query(JobMirror.STOPPED_SQL, (rs, i) -> rs.getString("id"), JobMirror.STOPPED_AFTER.toMillis());
    assertThat(stopped).hasSize(10).allMatch(id -> id.startsWith("open-"));
    assertThat(jdbc.update(JobMirror.HEARTBEAT_SQL, "replica-2")).isEqualTo(10);
    assertThat(jdbc.query(JobMirror.STOPPED_SQL, (rs, i) -> rs.getString("id"), JobMirror.STOPPED_AFTER.toMillis())).isEmpty();
    assertThat(jdbc.update(JobMirror.PAST_RETENTION_SQL, Timestamp.from(Instant.now().minus(Duration.ofDays(1))))).isEqualTo(20);
  }
}
