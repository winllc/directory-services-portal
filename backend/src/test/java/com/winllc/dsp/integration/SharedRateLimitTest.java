package com.winllc.dsp.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.SharedDatabaseSupport;
import com.winllc.dsp.SharedDatabaseTest;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Per-client-address limits (failed API tokens, single sign-on starts) with the shared database
 * (PostgreSQL): counted in dsp_rate_limit, so they hold across replicas.
 */
@SharedDatabaseTest
class SharedRateLimitTest {
  HikariDataSource ds;
  JdbcTemplate jdbc;

  @BeforeEach
  void database() {
    ds = new HikariDataSource();
    ds.setJdbcUrl(SharedDatabaseSupport.newDatabase());
    ds.setUsername(SharedDatabaseSupport.username());
    ds.setPassword(SharedDatabaseSupport.password());
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = new JdbcTemplate(ds);
  }

  @AfterEach
  void close() {
    ds.close();
  }

  private ApiRateLimiter replica() {
    return new ApiRateLimiter(System::nanoTime, jdbc);
  }

  @Test
  void theLimitHoldsAcrossReplicasPerKey() {
    java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
    ApiRateLimiter a = new ApiRateLimiter(clock::get, jdbc);
    ApiRateLimiter b = new ApiRateLimiter(clock::get, jdbc);
    int allowed = 0;
    for (int i = 0; i < 10; i++) {
      if ((i % 2 == 0 ? a : b).acquireShared("bad-token:192.0.2.1", 5) == 0) allowed++;
    }
    // Five in all, not five on each replica.
    assertThat(allowed).isEqualTo(5);
    long wait = a.acquireShared("bad-token:192.0.2.1", 5);
    assertThat(wait).isBetween(1L, 12L);
    // Other addresses, and the other limit for the same address, have their own buckets.
    assertThat(b.acquireShared("bad-token:192.0.2.2", 5)).isZero();
    assertThat(b.acquireShared("sso-start:192.0.2.1", 5)).isZero();

    // A minute later (the database's clock, and the replicas', which remember the refusal) the bucket is full again.
    jdbc.update("UPDATE dsp_rate_limit SET updated_at = updated_at - interval '1 minute'");
    clock.addAndGet(60_000_000_000L);
    allowed = 0;
    for (int i = 0; i < 10; i++) {
      if ((i % 2 == 0 ? a : b).acquireShared("bad-token:192.0.2.1", 5) == 0) allowed++;
    }
    assertThat(allowed).isEqualTo(5);

    // Without the database each replica counts alone (as before): five on each.
    ApiRateLimiter alone1 = new ApiRateLimiter(System::nanoTime);
    ApiRateLimiter alone2 = new ApiRateLimiter(System::nanoTime);
    allowed = 0;
    for (int i = 0; i < 10; i++) {
      if ((i % 2 == 0 ? alone1 : alone2).acquireShared("bad-token:192.0.2.1", 5) == 0) allowed++;
    }
    assertThat(allowed).isEqualTo(10);
  }

  @Test
  void concurrentRequestsOnSeveralReplicasCountOnceEach() throws Exception {
    List<ApiRateLimiter> replicas = List.of(replica(), replica(), replica());
    ExecutorService pool = Executors.newFixedThreadPool(12);
    try {
      List<Callable<Integer>> tasks = new ArrayList<>();
      for (int t = 0; t < 12; t++) {
        ApiRateLimiter r = replicas.get(t % replicas.size());
        tasks.add(() -> {
          int ok = 0;
          for (int i = 0; i < 10; i++) if (r.acquireShared("sso-start:198.51.100.7", 20) == 0) ok++;
          return ok;
        });
      }
      int allowed = 0;
      for (Future<Integer> f : pool.invokeAll(tasks)) allowed += f.get();
      // 20, and at most one more refilled while the 120 requests ran (20 a minute).
      assertThat(allowed).isBetween(20, 21);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void aRefusedKeyIsRefusedWithoutTheDatabaseUntilItHasATokenAgain() {
    // DB-03: every refused request wrote the key's row; a flood of them on one address kept writing it.
    java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
    java.util.concurrent.atomic.AtomicInteger statements = new java.util.concurrent.atomic.AtomicInteger();
    JdbcTemplate counting = new JdbcTemplate(jdbc.getDataSource()) {
      @Override
      public <T> T queryForObject(String sql, org.springframework.jdbc.core.RowMapper<T> mapper, Object... args) {
        statements.incrementAndGet();
        return super.queryForObject(sql, mapper, args);
      }
    };
    ApiRateLimiter a = new ApiRateLimiter(clock::get, counting);
    for (int i = 0; i < 6; i++) a.acquireShared("bad-token:192.0.2.20", 6);
    assertThat(statements.get()).isEqualTo(6);
    long wait = a.acquireShared("bad-token:192.0.2.20", 6);
    assertThat(wait).isBetween(1L, 10L);
    for (int i = 0; i < 1_000; i++) assertThat(a.acquireShared("bad-token:192.0.2.20", 6)).isPositive();
    assertThat(statements.get()).as("one statement for the first refusal, none for the next 1,000").isEqualTo(7);
    // Another replica learns of the refusal from the database, once.
    ApiRateLimiter b = new ApiRateLimiter(clock::get, counting);
    assertThat(b.acquireShared("bad-token:192.0.2.20", 6)).isPositive();
    assertThat(b.acquireShared("bad-token:192.0.2.20", 6)).isPositive();
    assertThat(statements.get()).isEqualTo(8);
    // A changed limit is asked of the database again.
    assertThat(a.acquireShared("bad-token:192.0.2.20", 12)).isZero();
    assertThat(statements.get()).isEqualTo(9);
    // Ten seconds on, the bucket of 6 a minute has a token again: asked, and allowed.
    jdbc.update("UPDATE dsp_rate_limit SET updated_at = updated_at - interval '10 seconds', per_minute = 6, tokens = 0");
    clock.addAndGet(10_000_000_000L);
    assertThat(a.acquireShared("bad-token:192.0.2.20", 6)).isZero();
    a.sweep();
  }

  @Test
  void aChangedLimitStartsFull() {
    ApiRateLimiter a = replica();
    for (int i = 0; i < 2; i++) assertThat(a.acquireShared("bad-token:192.0.2.9", 2)).isZero();
    assertThat(a.acquireShared("bad-token:192.0.2.9", 2)).isPositive();
    assertThat(a.acquireShared("bad-token:192.0.2.9", 4)).isZero();
  }

  @Test
  void idleBucketsAreSwept() {
    ApiRateLimiter a = replica();
    a.acquireShared("bad-token:192.0.2.3", 5);
    a.acquireShared("bad-token:192.0.2.4", 5);
    jdbc.update("UPDATE dsp_rate_limit SET updated_at = updated_at - interval '3 minutes' WHERE bucket = 'bad-token:192.0.2.3'");
    a.sweep();
    assertThat(jdbc.queryForList("SELECT bucket FROM dsp_rate_limit", String.class)).containsExactly("bad-token:192.0.2.4");
  }

  @Test
  void anUnreachableDatabaseCountsInMemoryMeanwhile() {
    DriverManagerDataSource down = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/none", "x", "y");
    ApiRateLimiter a = new ApiRateLimiter(System::nanoTime, new JdbcTemplate(down));
    assertThat(a.acquireShared("bad-token:192.0.2.5", 2)).isZero();
    assertThat(a.acquireShared("bad-token:192.0.2.5", 2)).isZero();
    assertThat(a.acquireShared("bad-token:192.0.2.5", 2)).isPositive();
  }
}
