package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.groups.GovernanceClient;
import com.winllc.dsp.groups.AccessRequests;
import com.winllc.dsp.groups.GroupService;
import com.winllc.dsp.groups.MembershipExpiries;
import com.winllc.dsp.ldap.Directories;
import com.winllc.dsp.service.EntryService;
import com.winllc.dsp.service.Memberships;
import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import net.javacrumbs.shedlock.core.LockProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Group access with the shared database (PostgreSQL): its scheduled work happens once, whichever
 * replica runs it, and the end dates of memberships are rows every replica reads. A second
 * "replica" is simulated with components built on the same database.
 */
@SharedDatabaseTest
class SharedGroupAccessTest extends ApiTestSupport {
  static final String ENGINEERING = "cn=engineering,ou=groups," + B;
  static final String SALES = "cn=sales,ou=groups," + B;
  static final String DAVE = "uid=dave,ou=people," + B;
  static final String GEORGE = "uid=george,ou=people," + B;

  @DynamicPropertySource
  static void sharedDatabase(DynamicPropertyRegistry registry) {
    SharedDatabaseSupport.register(registry);
  }

  @Autowired ApplicationContext context;
  @Autowired JdbcTemplate jdbc;
  @Autowired PortalProperties props;
  @Autowired AccessRequests requests;
  @Autowired GroupService groups;
  @Autowired MembershipExpiries expiries;

  Cookie session;

  @BeforeEach
  void noRequests() {
    requests.clear();
    expiries.clearAll();
    jdbc.update("DELETE FROM dsp_document WHERE name = 'group-membership-expiries-imported'");
    session = null;
  }

  /** Another replica: the same database, its own id. */
  Cluster otherReplica() {
    return new Cluster(context.getBeanProvider(JdbcTemplate.class), context.getBeanProvider(TransactionTemplate.class),
        context.getBeanProvider(com.winllc.dsp.cluster.SharedDocuments.class), context.getBeanProvider(LockProvider.class));
  }

  /** The other replica's group service, on its own view of the shared requests and end dates. */
  GroupService onOtherReplica(AccessRequests otherRequests, MembershipExpiries otherExpiries) {
    return new GroupService(store, context.getBean(EntryService.class), context.getBean(Memberships.class), context.getBean(Directories.class),
        otherRequests, otherExpiries, context.getBean(AuditLog.class), context.getBean(GovernanceClient.class));
  }

  /** Sends as the signed-in administrator (the session cookie only: Spring Session, no container session). */
  MvcResult send(MockHttpServletRequestBuilder req) throws Exception {
    if (session != null) req.cookie(session);
    MvcResult r = mvc.perform(req).andReturn();
    Cookie set = r.getResponse().getCookie("DSP_SESSION");
    if (set != null) session = set.getMaxAge() == 0 ? null : set;
    return r;
  }

  /** Saves the demo Groups definition with these group access settings, as the editor does. */
  void setGroups(Map<String, Object> settings) throws Exception {
    assertThat(status(send(json(post("/api/auth/login"), Map.of("username", "admin", "password", "password"))))).isEqualTo(200);
    JsonNode d = body(send(get("/api/admin/definitions"))).valueStream().filter(x -> x.get("id").asString().equals("def-groups")).findFirst()
        .orElseThrow();
    @SuppressWarnings("unchecked")
    Map<String, Object> in = new HashMap<>(mapper.convertValue(d, Map.class));
    in.keySet().removeAll(List.of("id", "createdAt", "updatedAt"));
    Map<String, Object> g = new HashMap<>(Map.of("enabled", true, "requireReason", false, "allowLeave", true));
    g.putAll(settings);
    in.put("groups", g);
    MvcResult r = send(json(put("/api/admin/definitions/def-groups"), in));
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
  }

  long auditEvents(String action, String text) {
    return jdbc.queryForObject("SELECT count(*) FROM dsp_audit_event WHERE line LIKE ? AND line LIKE ?", Long.class,
        "%\"action\":\"" + action + "\"%", "%" + text + "%");
  }

  @Test
  void aRequestExpiresOnceWhicheverReplicaRunsTheJob() throws Exception {
    setGroups(Map.of("requestExpiryDays", 7));
    AccessRequests.Request asked = requests.add("def-groups", ENGINEERING, "engineering", "dave", DAVE, "Dave Diaz", DAVE, "On-call rotation", 25);
    AccessRequests otherRequests = new AccessRequests(props, mapper, otherReplica());
    GroupService other = onOtherReplica(otherRequests, new MembershipExpiries(props, mapper, otherReplica()));
    // The other replica sees the request, and neither expires it early.
    assertThat(otherRequests.find(asked.id()).pending()).isTrue();
    assertThat(other.expireRequests(Instant.now().plus(6, ChronoUnit.DAYS))).isZero();

    // Both replicas' jobs at the same moment (as when the cluster lock was lost): one closes it.
    Instant due = Instant.now().plus(8, ChronoUnit.DAYS);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Integer> here = pool.submit(() -> groups.expireRequests(due));
      Future<Integer> there = pool.submit(() -> other.expireRequests(due));
      assertThat(here.get() + there.get()).isEqualTo(1);
    } finally {
      pool.shutdownNow();
    }
    assertThat(requests.find(asked.id()).status()).isEqualTo(AccessRequests.EXPIRED);
    assertThat(otherRequests.find(asked.id()).expiredAfterDays()).isEqualTo(7);
    assertThat(auditEvents("group.access-expired", asked.id())).isEqualTo(1);
    assertThat(groups.expireRequests(due.plusSeconds(60)) + other.expireRequests(due.plusSeconds(60))).isZero();
  }

  @Test
  void aMembershipEndsOnceWhicheverReplicaRunsTheJob() throws Exception {
    setGroups(Map.of());
    LocalDate today = LocalDate.now(ZoneOffset.UTC);
    LocalDate last = today.plusDays(5);
    // The administrator adds george to engineering until a date: a row, not a file.
    MvcResult added = send(json(post(java.net.URI.create("/api/groups/def-groups/members" + q(ENGINEERING))),
        Map.of("add", List.of(GEORGE), "remove", List.of(), "until", last.toString())));
    assertThat(status(added)).as(added.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_group_membership_expiry", Long.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT expires_on FROM dsp_group_membership_expiry", java.sql.Date.class).toLocalDate()).isEqualTo(last);

    // Another replica reads it, by group and by member, whatever the DN's spelling.
    MembershipExpiries otherExpiries = new MembershipExpiries(props, mapper, otherReplica());
    assertThat(otherExpiries.find("def-groups", ENGINEERING.toUpperCase(Locale.ROOT), GEORGE).until()).isEqualTo(last.toString());
    assertThat(otherExpiries.ofGroup("def-groups", ENGINEERING)).hasSize(1);
    assertThat(otherExpiries.ofMember("def-groups", GEORGE)).extracting(MembershipExpiries.Expiry::groupDn).containsExactly(ENGINEERING);
    assertThat(otherExpiries.ofMember("def-groups", DAVE)).isEmpty();
    // A changed date replaces the row.
    MvcResult moved = send(json(post(java.net.URI.create("/api/groups/def-groups/members/until" + q(ENGINEERING))),
        Map.of("member", GEORGE, "until", last.plusDays(1).toString())));
    assertThat(status(moved)).isEqualTo(200);
    assertThat(otherExpiries.all()).extracting(MembershipExpiries.Expiry::until).containsExactly(last.plusDays(1).toString());
    last = last.plusDays(1);

    GroupService other = onOtherReplica(new AccessRequests(props, mapper, otherReplica()), otherExpiries);
    assertThat(other.expireMemberships(last.atTime(23, 0).toInstant(ZoneOffset.UTC))).isZero();
    Instant due = last.plusDays(1).atTime(0, 30).toInstant(ZoneOffset.UTC);
    // One replica's run removes the member; the other's finds nothing left.
    assertThat(other.expireMemberships(due) + groups.expireMemberships(due)).isEqualTo(1);
    assertThat(groups.expireMemberships(due.plusSeconds(3600)) + other.expireMemberships(due.plusSeconds(3600))).isZero();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_group_membership_expiry", Long.class)).isZero();
    assertThat(auditEvents("group.membership-expired", GEORGE)).isEqualTo(1);
    assertThat(auditEvents("entry.update", "\"via\":\"group-membership-expired\"")).isEqualTo(1);
    JsonNode members = body(send(get(java.net.URI.create("/api/groups/def-groups/members" + q(ENGINEERING)))));
    assertThat(members.get("total").asInt()).isEqualTo(3);
  }

  /**
   * The lock one replica holds while it acts on a record (P2-GRP-18): another replica is turned
   * away without waiting, what the holder writes meanwhile commits as it goes, and the lock goes
   * with the task, also when the task fails.
   */
  @Test
  void workOnOneRecordIsDoneByOneReplicaAtATime() throws Exception {
    Cluster here = context.getBean(Cluster.class);
    Cluster other = otherReplica();
    String key = "test-record-" + java.util.UUID.randomUUID();
    String row = (key.replaceAll("[^a-z0-9]", "") + "0".repeat(64)).substring(0, 64);
    java.util.concurrent.atomic.AtomicInteger ran = new java.util.concurrent.atomic.AtomicInteger();
    assertThat(here.runExclusively(key, () -> {
      // Held: the other replica does not run, and does not wait.
      long started = System.nanoTime();
      assertThat(other.runExclusively(key, ran::incrementAndGet)).isFalse();
      assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(5));
      // Another key is free, and what the holder writes is there for others at once.
      assertThat(other.runExclusively(key + "-other", ran::incrementAndGet)).isTrue();
      jdbc.update("INSERT INTO dsp_login_failure (throttle_key, failures, first_at) VALUES (?, 1, now())", row);
      assertThat(other.jdbc().queryForObject("SELECT count(*) FROM dsp_login_failure WHERE throttle_key = ?", Long.class, row)).isEqualTo(1);
    })).isTrue();
    assertThat(ran).hasValue(1);
    // Released with the task, and what it wrote stays (the lock's transaction is not the task's).
    assertThat(other.runExclusively(key, ran::incrementAndGet)).isTrue();
    assertThat(jdbc.update("DELETE FROM dsp_login_failure WHERE throttle_key = ?", row)).isEqualTo(1);
    // A task that fails gives the lock back too, and its failure is the caller's.
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> here.runExclusively(key, () -> {
      throw new IllegalStateException("failed");
    })).isInstanceOf(IllegalStateException.class).hasMessage("failed");
    assertThat(other.runExclusively(key, ran::incrementAndGet)).isTrue();
    assertThat(ran).hasValue(3);
    // No transaction of the lock's is left open on the server.
    assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND database = (SELECT oid FROM pg_database "
        + "WHERE datname = current_database()) AND objsubid = 1 AND ((classid::bigint << 32) | objid::bigint) IN (hashtextextended(?, 0), "
        + "hashtextextended(?, 0))", Long.class, key, key + "-other")).isZero();
  }

  /**
   * P2-TEST-13: the test above runs the two replicas one after the other. Here both run the job at
   * the same moment (as when the cluster lock was lost), ten times over: each time the member is
   * removed once and the end of the membership is audited once, whichever replica got there.
   */
  @Test
  void aMembershipEndsOnceWhenBothReplicasRunTheJobAtTheSameMoment() throws Exception {
    setGroups(Map.of());
    MembershipExpiries otherExpiries = new MembershipExpiries(props, mapper, otherReplica());
    GroupService other = onOtherReplica(new AccessRequests(props, mapper, otherReplica()), otherExpiries);
    LocalDate last = LocalDate.now(ZoneOffset.UTC).plusDays(5);
    Instant due = last.plusDays(1).atTime(0, 30).toInstant(ZoneOffset.UTC);
    long endedBefore = auditEvents("group.membership-expired", GEORGE);
    long updatesBefore = auditEvents("entry.update", "\"via\":\"group-membership-expired\"");
    int membersWithout = body(send(get(java.net.URI.create("/api/groups/def-groups/members" + q(ENGINEERING))))).get("total").asInt();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int round = 1; round <= 10; round++) {
        MvcResult added = send(json(post(java.net.URI.create("/api/groups/def-groups/members" + q(ENGINEERING))),
            Map.of("add", List.of(GEORGE), "remove", List.of(), "until", last.toString())));
        assertThat(status(added)).as(added.getResponse().getContentAsString()).isEqualTo(200);
        java.util.concurrent.CyclicBarrier together = new java.util.concurrent.CyclicBarrier(2);
        Future<Integer> here = pool.submit(() -> {
          together.await(10, java.util.concurrent.TimeUnit.SECONDS);
          return groups.expireMemberships(due);
        });
        Future<Integer> there = pool.submit(() -> {
          together.await(10, java.util.concurrent.TimeUnit.SECONDS);
          return other.expireMemberships(due);
        });
        assertThat(here.get(60, java.util.concurrent.TimeUnit.SECONDS) + there.get(60, java.util.concurrent.TimeUnit.SECONDS)).as("removed in round %d", round)
            .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_group_membership_expiry", Long.class)).as("end dates left in round %d", round).isZero();
        assertThat(auditEvents("group.membership-expired", GEORGE) - endedBefore).as("audited in round %d", round).isEqualTo(round);
        assertThat(auditEvents("entry.update", "\"via\":\"group-membership-expired\"") - updatesBefore).as("updates audited in round %d", round)
            .isEqualTo(round);
        assertThat(body(send(get(java.net.URI.create("/api/groups/def-groups/members" + q(ENGINEERING))))).get("total").asInt()).isEqualTo(membersWithout);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * What follows a change in the directory editor is done once the change's audit event has
   * committed, and commits itself (GRP-07, GRP-25): deleting a group there drops its end dates
   * and closes its open requests, as read back through other connections.
   */
  @Test
  void whatFollowsAChangeInTheEditorCommitsAfterItsAuditEvent() throws Exception {
    setGroups(Map.of());
    LocalDate last = LocalDate.now(ZoneOffset.UTC).plusDays(5);
    MvcResult added = send(json(post(java.net.URI.create("/api/groups/def-groups/members" + q(SALES))),
        Map.of("add", List.of(GEORGE), "remove", List.of(), "until", last.toString())));
    assertThat(status(added)).as(added.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_group_membership_expiry", Long.class)).isEqualTo(1);
    String open = requests.add("def-groups", SALES, "sales", "dave", DAVE, "Dave", DAVE, null, 25).id();

    MvcResult deleted = send(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
        java.net.URI.create("/api/directories/groups/entry" + q(SALES))).header("X-DSP-Request", "1"));
    assertThat(status(deleted)).as(deleted.getResponse().getContentAsString()).isEqualTo(204);

    assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_group_membership_expiry", Long.class)).isZero();
    AccessRequests.Request closed = new AccessRequests(props, mapper, otherReplica()).find(open);
    assertThat(closed.status()).isEqualTo(AccessRequests.REJECTED);
    assertThat(closed.note()).isEqualTo("The group was deleted.");
    assertThat(auditEvents("group.access-rejected", open)).isEqualTo(1);
    // Nothing was left holding the audit trail: the next change is recorded too.
    MvcResult next = send(json(post(java.net.URI.create("/api/groups/def-groups/members" + q(ENGINEERING))),
        Map.of("add", List.of(GEORGE), "remove", List.of())));
    assertThat(status(next)).as(next.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(auditEvents("entry.update", GEORGE)).isPositive();
  }

  @Test
  void aMemberThatCannotBeRemovedIsTriedAgainADayLater() throws Exception {
    setGroups(Map.of());
    LocalDate today = LocalDate.now(ZoneOffset.UTC);
    String erin = "uid=erin,ou=people," + B;
    String social = "cn=social-club,ou=groups," + B;
    // Erin is social-club's only member, and the form requires one: removing her fails.
    MvcResult set = send(json(post(java.net.URI.create("/api/groups/def-groups/members/until" + q(social))), Map.of("member", erin, "until", today.toString())));
    assertThat(status(set)).as(set.getResponse().getContentAsString()).isEqualTo(200);
    Instant due = today.plusDays(1).atTime(0, 30).toInstant(ZoneOffset.UTC);
    assertThat(groups.expireMemberships(due)).isZero();
    assertThat(expiries.find("def-groups", social, erin).lastAttempt()).isEqualTo(due.toString());
    assertThat(groups.expireMemberships(due.plusSeconds(3600))).isZero();
    assertThat(auditEvents("group.membership-expired", "\"outcome\":\"failure\"")).isEqualTo(1);
    assertThat(groups.expireMemberships(due.plus(25, ChronoUnit.HOURS))).isZero();
    assertThat(auditEvents("group.membership-expired", "\"outcome\":\"failure\"")).isEqualTo(2);
  }

  @Test
  void endDatesKeptInAFileAreImportedOnce() throws Exception {
    // What an installation that ran alone wrote, found by the first start with the database.
    Path dir = TestDirs.dir("dsp-expiries");
    Files.writeString(dir.resolve("group-membership-expiries.json"), """
        [{"definitionId":"def-groups","groupDn":"cn=sales,ou=groups,dc=example,dc=com","groupName":"sales",
          "member":"uid=bob,ou=people,dc=example,dc=com","until":"2031-01-31","grantedBy":"admin","grantedAt":"2026-01-05T10:00:00.000Z"}]""");
    PortalProperties moved = new PortalProperties();
    moved.setDataDir(dir.toString());
    MembershipExpiries started = new MembershipExpiries(moved, mapper, otherReplica());
    MembershipExpiries.Expiry imported = started.find("def-groups", SALES, "uid=bob,ou=people," + B);
    assertThat(imported.until()).isEqualTo("2031-01-31");
    assertThat(imported.grantedAt()).isEqualTo("2026-01-05T10:00:00Z");
    assertThat(imported.lastAttempt()).isNull();
    // The running replica sees it too, and a later start doesn't bring back what was removed since.
    assertThat(expiries.all()).hasSize(1);
    expiries.clear("def-groups", SALES, "uid=bob,ou=people," + B);
    assertThat(new MembershipExpiries(moved, mapper, otherReplica()).all()).isEmpty();
  }

  /** P2-GRP-05: the member's stable id is a column of the table: kept through a change of the end date, set later by the hourly run. */
  @Test
  void theMembersStableIdIsKeptInTheTable() {
    String at = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
    MembershipExpiries.Expiry dave = new MembershipExpiries.Expiry("def-groups", SALES, "sales", DAVE, "2031-01-31", "admin", at, null);
    expiries.set(List.of(dave.withMemberId("entryUUID=1b4e28ba-2fa1-11d2-883f-0016d3cca427")));
    expiries.set(List.of(new MembershipExpiries.Expiry("def-groups", SALES, "sales", DAVE, "2031-02-28", "admin", at, null)));
    MembershipExpiries.Expiry stored = expiries.find("def-groups", SALES, DAVE);
    assertThat(stored.until()).isEqualTo("2031-02-28");
    assertThat(stored.memberId()).isEqualTo("entryUUID=1b4e28ba-2fa1-11d2-883f-0016d3cca427");

    MembershipExpiries.Expiry george = new MembershipExpiries.Expiry("def-groups", SALES, "sales", GEORGE, "2031-01-31", "admin", at, null);
    expiries.set(List.of(george));
    assertThat(expiries.find("def-groups", SALES, GEORGE).memberId()).isNull();
    expiries.identify(Map.of(george, "objectGUID=3q2+7w=="));
    assertThat(expiries.find("def-groups", SALES, GEORGE).memberId()).isEqualTo("objectGUID=3q2+7w==");
    assertThat(expiries.ofGroup("def-groups", SALES)).extracting(MembershipExpiries.Expiry::memberId).doesNotContainNull();
  }

  @Test
  void endDatesAreWrittenTogetherOrNotAtAll() {
    String at = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
    // The last record can't be stored (no time it was granted): before, the ones ahead of it were.
    List<MembershipExpiries.Expiry> records = List.of(
        new MembershipExpiries.Expiry("def-groups", SALES, "sales", DAVE, "2031-01-31", "admin", at, null),
        new MembershipExpiries.Expiry("def-groups", SALES, "sales", GEORGE, "2031-01-31", "admin", at, null),
        new MembershipExpiries.Expiry("def-groups", SALES, "sales", "uid=bob,ou=people," + B, "2031-01-31", "admin", null, null));
    assertThatThrownBy(() -> expiries.set(records)).isInstanceOf(RuntimeException.class);
    assertThat(expiries.all()).isEmpty();
  }

  /** A DN as it may be written: its case and the spaces after its commas vary. */
  static String spelled(String dn, Random random) {
    StringBuilder out = new StringBuilder();
    for (String part : dn.split(",")) {
      if (!out.isEmpty()) out.append(random.nextBoolean() ? ", " : ",");
      out.append(random.nextBoolean() ? part.toUpperCase(Locale.ROOT) : part);
    }
    return out.toString();
  }

  @Test
  void theTableHoldsTheEndDatesAFileWouldAfterTheSameChanges() throws Exception {
    Path dir = TestDirs.dir("dsp-expiries-alone");
    PortalProperties alone = new PortalProperties();
    alone.setDataDir(dir.toString());
    MembershipExpiries file = new MembershipExpiries(alone, mapper, Cluster.standalone());
    Random random = new Random(31);
    List<String> definitions = List.of("def-groups", "def-teams");
    List<String> groupDns = List.of(ENGINEERING, SALES, "cn=hr,ou=groups," + B);
    List<String> members = List.of(DAVE, GEORGE, "uid=bob,ou=people," + B, "uid=erin,ou=people," + B, "frank");
    String at = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
    for (int step = 0; step < 400; step++) {
      String def = definitions.get(random.nextInt(definitions.size()));
      String group = spelled(groupDns.get(random.nextInt(groupDns.size())), random);
      switch (random.nextInt(4)) {
        case 0, 1 -> {
          List<MembershipExpiries.Expiry> batch = new ArrayList<>();
          for (int i = random.nextInt(4); i >= 0; i--) {
            batch.add(new MembershipExpiries.Expiry(def, group, "g", spelled(members.get(random.nextInt(members.size())), random),
                "2031-0" + (1 + random.nextInt(9)) + "-15", "admin", at, null));
          }
          expiries.set(batch);
          file.set(batch);
        }
        case 2 -> {
          List<String> gone = List.of(spelled(members.get(random.nextInt(members.size())), random),
              spelled(members.get(random.nextInt(members.size())), random));
          expiries.clear(def, group, gone);
          file.clear(def, group, gone);
        }
        default -> {
          MembershipExpiries.Expiry e = new MembershipExpiries.Expiry(def, group, "g", spelled(members.get(random.nextInt(members.size())), random),
              "2031-0" + (1 + random.nextInt(9)) + "-15", "admin", at, null);
          assertThat(expiries.remove(e)).as("step %d", step).isEqualTo(file.remove(e));
        }
      }
    }
    assertThat(new HashSet<>(expiries.all())).isEqualTo(new HashSet<>(file.all()));
    assertThat(expiries.all()).hasSameSizeAs(file.all()).isNotEmpty();
    for (String def : definitions) {
      for (String group : groupDns) {
        assertThat(new HashSet<>(expiries.ofGroup(def, spelled(group, random))))
            .isEqualTo(new HashSet<>(file.ofGroup(def, group)));
      }
      for (String member : members) {
        assertThat(new HashSet<>(expiries.ofMember(def, spelled(member, random))))
            .isEqualTo(new HashSet<>(file.ofMember(def, member)));
      }
    }
    for (String member : members) {
      assertThat(new HashSet<>(expiries.ofMemberAnywhere(spelled(member, random))))
          .isEqualTo(new HashSet<>(file.ofMemberAnywhere(member)));
    }
  }
}
