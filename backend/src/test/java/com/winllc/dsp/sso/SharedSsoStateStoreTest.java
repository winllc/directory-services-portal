package com.winllc.dsp.sso;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.SharedDatabaseSupport;
import com.winllc.dsp.SharedDatabaseTest;
import com.winllc.dsp.audit.AuditJson;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Pending sign-in requests in the shared database (PostgreSQL) are bounded as in memory: a flood
 * from one client, through any replica, displaces that client's own requests.
 */
@SharedDatabaseTest
class SharedSsoStateStoreTest {
  static final Duration LIFETIME = Duration.ofMinutes(5);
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

  private long rows() {
    return jdbc.queryForObject("SELECT count(*) FROM dsp_sso_request", Long.class);
  }

  @Test
  void aFloodThroughTwoReplicasDisplacesOnlyTheFloodersRequests() {
    SsoStateStore a = new SsoStateStore(jdbc, 50);
    SsoStateStore b = new SsoStateStore(jdbc, 50);
    a.put("alice", "198.51.100.7", "alice", LIFETIME);
    b.put("bob", "2001:db8:1:2::/64", "bob", LIFETIME);
    for (int i = 0; i < 400; i++) (i % 2 == 0 ? a : b).put("flood" + i, "203.0.113.9", "x", LIFETIME);

    assertThat(rows()).isEqualTo(50);
    assertThat(b.peek("alice")).isEqualTo("alice");
    assertThat(a.peek("bob")).isEqualTo("bob");
    assertThat(a.peek("flood399")).isEqualTo("x");
    assertThat(b.peek("flood0")).isNull();
    // Taken once, from either replica.
    assertThat(b.take("alice")).isEqualTo("alice");
    assertThat(a.take("alice")).isNull();
  }

  @Test
  void expiredRowsAndRowsFromReplicasNotYetUpgradedAreHandled() {
    SsoStateStore store = new SsoStateStore(jdbc, 3);
    // A replica still on the previous version writes no owner.
    jdbc.update("INSERT INTO dsp_sso_request (id, payload, expires_at) VALUES (?, ?, ?)", AuditJson.sha256Hex("legacy"),
        SsoStateStore.serialize("legacy"), Timestamp.from(Instant.now().plus(LIFETIME)));
    store.put("expired", "192.0.2.1", "gone", Duration.ofSeconds(-1));
    store.put("a", "192.0.2.2", "a", LIFETIME);
    store.put("b", "192.0.2.2", "b", LIFETIME);
    // Over the cap: the expired row goes first, then the oldest of the client with the most (a).
    store.put("c", "192.0.2.3", "c", LIFETIME);
    assertThat(rows()).isEqualTo(3);
    assertThat(store.peek("legacy")).isEqualTo("legacy");
    assertThat(store.peek("a")).isNull();
    assertThat(store.peek("b")).isEqualTo("b");
    assertThat(store.peek("c")).isEqualTo("c");
  }
}
