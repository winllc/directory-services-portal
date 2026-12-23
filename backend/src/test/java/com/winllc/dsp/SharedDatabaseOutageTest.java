package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.winllc.dsp.cluster.ClusterLeader;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;

/**
 * P2-TEST-13 (gap 4): the database drops every session of a running API, as a restart or a
 * failover of PostgreSQL does. The API carries on without a restart: requests are answered again
 * at once (each dropped connection can cost one request at most), a signed-in user is still
 * signed in, writes work, and the replica takes the leadership back.
 */
@SharedDatabaseTest
class SharedDatabaseOutageTest extends ApiTestSupport {
  @DynamicPropertySource
  static void sharedDatabase(DynamicPropertyRegistry registry) {
    SharedDatabaseSupport.register(registry);
  }

  @Autowired JdbcTemplate jdbc;
  @Autowired HikariDataSource pool;
  @Autowired ClusterLeader leader;

  /** Sessions of this database that hold the leadership lock (one, while this replica leads). */
  long leadershipLocks() {
    return jdbc.queryForObject("SELECT count(*) FROM pg_locks l JOIN pg_database d ON d.oid = l.database "
        + "WHERE l.locktype = 'advisory' AND l.granted AND d.datname = current_database()", Long.class);
  }

  /** The server processes of this database's sessions. */
  List<Integer> databaseSessions() {
    return jdbc.queryForList("SELECT pid FROM pg_stat_activity WHERE datname = current_database()", Integer.class);
  }

  void awaitLeadership(String when) throws Exception {
    long deadline = System.nanoTime() + 40_000_000_000L;
    while (System.nanoTime() < deadline) {
      try {
        if (leader.isLeader() && leadershipLocks() == 1) return;
      } catch (DataAccessException e) {
        // a connection the outage left behind: the next try gets another
      }
      Thread.sleep(200);
    }
    throw new AssertionError("This replica does not lead " + when);
  }

  /** The user a request with this client's session is answered for, or why it was not answered. */
  String me(Client c) {
    try {
      MvcResult r = c.get("/api/auth/me");
      if (status(r) != 200) return "status " + status(r);
      return body(r).get("user").isNull() ? "signed out" : body(r).get("user").get("username").asString();
    } catch (Exception | AssertionError e) {
      return "failed: " + e;
    }
  }

  @Test
  void requestsAreAnsweredAgainAfterTheDatabaseDroppedEverySession() throws Exception {
    Client alice = login("alice");
    assertThat(me(alice)).isEqualTo("alice");
    awaitLeadership("before the outage");
    List<Integer> before = databaseSessions();
    assertThat(before).as("the pool's sessions and the leader's own").hasSizeGreaterThanOrEqualTo(2);

    // Every other session of this database first, then the one that asked.
    jdbc.queryForList("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()");
    assertThatThrownBy(() -> jdbc.queryForList("SELECT pg_terminate_backend(pg_backend_pid())")).isInstanceOf(DataAccessException.class);

    // Requests at once, without waiting for the pool to notice by itself.
    List<String> answers = new ArrayList<>();
    long deadline = System.nanoTime() + 20_000_000_000L;
    int inARow = 0;
    while (inARow < 20 && System.nanoTime() < deadline) {
      String answer = me(alice);
      answers.add(answer);
      inARow = answer.equals("alice") ? inARow + 1 : 0;
    }
    assertThat(inARow).as("answered again, twenty times in a row: %s", answers).isEqualTo(20);
    // A dropped connection is found out by the request that uses it, and replaced: it costs one
    // request at most, so no more requests fail than the pool had connections.
    long failed = answers.stream().filter(a -> !a.equals("alice")).count();
    assertThat(failed).as("requests that failed: %s", answers).isLessThanOrEqualTo(pool.getMaximumPoolSize());
    assertThat(answers).as("the session is in the database and outlives its connections").doesNotContain("signed out");

    // Writes work: a new session, and the first one ended.
    Client bob = login("bob");
    assertThat(me(bob)).isEqualTo("bob");
    assertThat(status(alice.post("/api/auth/logout", null))).isEqualTo(200);
    assertThat(me(alice)).isEqualTo("signed out");

    // The leader's connection is outside the pool and went too: the lock is taken again.
    awaitLeadership("again after the outage");
    assertThat(databaseSessions()).as("every session the API has now was opened after the outage").isNotEmpty().doesNotContainAnyElementsOf(before);
  }
}
