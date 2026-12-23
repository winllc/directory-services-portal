package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.sdk.DN;
import com.winllc.dsp.audit.AuditJson;
import com.winllc.dsp.groups.AccessRequests;
import com.winllc.dsp.groups.MembershipExpiries;
import com.winllc.dsp.webhooks.Deliveries;
import com.winllc.dsp.webhooks.WebhookService;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * A database the release before this one filled, started by this one (P2-TEST-13): the migrations
 * added since run on tables that hold rows, as they do in an upgrade, and the rows are read
 * through the stores. Every other PostgreSQL test applies all migrations to an empty database,
 * where a migration that fails on existing rows, or a reader that cannot take what the last
 * release wrote, passes.
 *
 * <p>{@link #RELEASED} is the last migration of the release before: raise it when a release ships,
 * and add rows here for the tables its migrations created.
 */
@SharedDatabaseTest
class UpgradedDatabaseTest extends ApiTestSupport {
  /** v0.0.15 ended at V16 (V17 and V18 came after it). */
  static final String RELEASED = "16";

  static final String DEFINITION = "def-upgraded";
  static final String GROUP = "CN=Engineering,OU=Groups," + B;
  static final String BOB = "uid=bob,ou=people," + B;
  static final String HOOK = "0b0e7b1c-1111-4222-8333-444455556666";
  static final Instant THEN = Instant.parse("2026-12-01T09:00:00Z");
  static final LocalDate UNTIL = LocalDate.parse("2027-06-30");

  @Autowired MembershipExpiries expiries;
  @Autowired AccessRequests requests;
  @Autowired WebhookService webhooks;
  @Autowired com.winllc.dsp.cluster.Cluster cluster;

  static String sha(String text) {
    return AuditJson.sha256Hex(text);
  }

  static String normal(String dn) {
    try {
      return new DN(dn).toNormalizedString();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @DynamicPropertySource
  static void aDatabaseTheLastReleaseFilled(DynamicPropertyRegistry registry) {
    String url = SharedDatabaseSupport.newDatabase();
    try (HikariDataSource ds = new HikariDataSource()) {
      ds.setJdbcUrl(url);
      ds.setUsername(SharedDatabaseSupport.username());
      ds.setPassword(SharedDatabaseSupport.password());
      Flyway.configure().dataSource(ds).target(MigrationVersion.fromVersion(RELEASED)).load().migrate();
      fill(new JdbcTemplate(ds));
    }
    SharedDatabaseSupport.register(registry, url);
  }

  /** Rows as v0.0.15 wrote them (its INSERT statements and JSON), in the schema it had. */
  static void fill(JdbcTemplate old) {
    Timestamp then = Timestamp.from(THEN);
    // An end date of a membership: no member_id column yet (V17).
    old.update("INSERT INTO dsp_group_membership_expiry (id, group_key, member_key, definition_id, group_dn, group_name, member, expires_on, "
        + "granted_by, granted_at, last_attempt) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        sha(DEFINITION + "\n" + normal(GROUP) + "\n" + normal(BOB)), sha(DEFINITION + "\n" + normal(GROUP)), sha(DEFINITION + "\n" + normal(BOB)),
        DEFINITION, GROUP, "Engineering", BOB, java.sql.Date.valueOf(UNTIL), "alice", then, null);
    // Deliveries of a webhook: one waiting for its next attempt (far off, so nothing is sent here), one delivered.
    String delivery = "INSERT INTO dsp_webhook_delivery (id, webhook_id, event_id, event_type, payload, status, attempts, next_attempt_at, "
        + "created_at, last_attempt_at, last_status, last_error, delivered_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    old.update(delivery, "11111111-aaaa-4bbb-8ccc-000000000001", HOOK, "evt-1", "entry.changed", "{\"id\":\"evt-1\"}", "pending", 2,
        Timestamp.from(Instant.parse("2099-01-01T00:00:00Z")), then, then, 503, "HTTP 503", null);
    old.update(delivery, "11111111-aaaa-4bbb-8ccc-000000000002", HOOK, "evt-2", "entry.changed", "{\"id\":\"evt-2\"}", "delivered", 1, then,
        Timestamp.from(THEN.minusSeconds(60)), then, 200, null, then);
    // Access requests: one open, one decided.
    String request = "INSERT INTO dsp_access_request (id, definition_id, group_key, group_dn, group_name, requester, requester_dn, "
        + "requester_name, member, reason, status, created_at, decided_at, decided_by, decided_by_name, note, expired_after_days, until, "
        + "granted_until, governance_id, governance_state) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    old.update(request, "req-open", DEFINITION, sha(normal(GROUP)), GROUP, "Engineering", "bob", BOB, "Bob Builder", BOB, "for the project",
        "pending", then, null, null, null, null, null, UNTIL.toString(), null, null, null);
    old.update(request, "req-done", DEFINITION, sha(normal(GROUP)), GROUP, "Engineering", "erin", null, "Erin", null, "audit", "approved",
        Timestamp.from(THEN.minusSeconds(3600)), then, "alice", "Alice", "ok", null, null, UNTIL.toString(), null, null);
    // A single sign-on request on its way.
    old.update("INSERT INTO dsp_sso_request (id, payload, expires_at, owner_key) VALUES (?, ?, ?, ?)", sha("handle"),
        "state".getBytes(StandardCharsets.UTF_8), Timestamp.from(Instant.parse("2099-01-01T00:00:00Z")), "203.0.113.7");
    // A finished background job, its view as v0.0.15 wrote it: no "asAdmin" yet.
    old.update("INSERT INTO dsp_job (id, owner, replica, view_json, result_json, status, background, created_at, finished_at) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", "job-old", "alice", "replica-of-v0.0.15",
        "{\"id\":\"job-old\",\"kind\":\"analysis\",\"title\":\"Stale accounts\",\"status\":\"SUCCEEDED\",\"target\":{\"type\":\"analysis\","
            + "\"id\":\"an-1\"},\"link\":\"/analysis/an-1\",\"entries\":42,\"createdAt\":\"2026-12-01T09:00:00Z\",\"startedAt\":"
            + "\"2026-12-01T09:00:01Z\",\"finishedAt\":\"2026-12-01T09:00:05Z\",\"seen\":false,\"reads\":[\"def-staff\"]}",
        "{\"findings\":[]}", "SUCCEEDED", true, then, then);
  }

  @Test
  void theMigrationsSinceTheLastReleaseRanOnTheFilledTables() {
    JdbcTemplate jdbc = cluster.jdbc();
    List<String> versions = jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class);
    assertThat(versions).contains(RELEASED).last().isNotEqualTo(RELEASED);
    assertThat(versions.indexOf(RELEASED)).as("migrations applied on top of the filled database").isLessThan(versions.size() - 1);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE indexname = 'dsp_webhook_delivery_claim'", Integer.class)).isEqualTo(1);
  }

  @Test
  void anEndDateOfTheLastReleaseIsReadAndCanBeGivenItsMemberId() {
    MembershipExpiries.Expiry found = expiries.find(DEFINITION, GROUP, BOB);
    assertThat(found).isNotNull();
    assertThat(found.until()).isEqualTo(UNTIL.toString());
    assertThat(found.grantedBy()).isEqualTo("alice");
    assertThat(found.memberId()).as("no id recorded by the last release").isNull();
    assertThat(expiries.ofGroup(DEFINITION, GROUP)).hasSize(1);

    expiries.identify(Map.of(found, "entry-uuid-of-bob"));
    assertThat(expiries.find(DEFINITION, GROUP, BOB).memberId()).isEqualTo("entry-uuid-of-bob");
  }

  @Test
  void deliveriesOfTheLastReleaseAreListedAndTheWaitingOneStillWaits() {
    List<Deliveries.Delivery> recent = webhooks.deliveries().recent(HOOK, 10);
    assertThat(recent).extracting(Deliveries.Delivery::eventId).containsExactlyInAnyOrder("evt-1", "evt-2");
    Deliveries.Delivery waiting = recent.stream().filter(d -> d.eventId().equals("evt-1")).findFirst().orElseThrow();
    assertThat(waiting.status()).isEqualTo(Deliveries.PENDING);
    assertThat(waiting.attempts()).isEqualTo(2);
    assertThat(waiting.lastStatus()).isEqualTo(503);
  }

  @Test
  void accessRequestsOfTheLastReleaseAreRead() {
    assertThat(requests.pending()).extracting(AccessRequests.Request::id).contains("req-open");
    AccessRequests.Request open = requests.find("req-open");
    assertThat(open.requester()).isEqualTo("bob");
    assertThat(open.until()).isEqualTo(UNTIL.toString());
    assertThat(requests.pendingIn(DEFINITION, GROUP)).hasSize(1);
    AccessRequests.Request done = requests.find("req-done");
    assertThat(done.status()).isEqualTo("approved");
    assertThat(done.grantedUntil()).isEqualTo(UNTIL.toString());
  }

  @Test
  void aSignOnRequestAndAJobOfTheLastReleaseAreStillThere() throws Exception {
    assertThat(cluster.jdbc().queryForObject("SELECT owner_key FROM dsp_sso_request WHERE id = ?", String.class, sha("handle")))
        .isEqualTo("203.0.113.7");
    // The job's owner sees it in their list: its stored view has none of the fields added since.
    JsonNode jobs = body(login("alice").get("/api/jobs"));
    assertThat(jobs.toString()).contains("job-old").contains("Stale accounts");
  }
}
