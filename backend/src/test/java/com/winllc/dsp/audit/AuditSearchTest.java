package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.winllc.dsp.web.ApiException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;

/**
 * Searching the audit log (AUD-02, AUD-06): the newest pages cost the same however long the history
 * is, the cheap line filter never drops a match, an entry's history follows its renames, and
 * searches have a time budget and a limit on how many run at once.
 */
class AuditSearchTest {
  static final JsonMapper MAPPER = JsonMapper.builder().build();
  static final String TIME = "2026-03-04T05:06:07.000Z";

  @TempDir Path dir;

  @Test
  void anEstimatedTotalStopsCountingAFewPagesAhead() throws Exception {
    AuditLog log = AuditChainTest.newLog(dir);
    List<AuditEvent> events = new ArrayList<>();
    for (int i = 0; i < 5_000; i++) events.add(event("auth.login", "authentication", "success", "info", "uid=u" + i + ",dc=x", null, Map.of()));
    ((FileAuditStore) log.store()).appendAll(events);
    AuditSearch search = new AuditSearch(log, new AuditProperties(), MAPPER);

    AuditSearch.Page exact = search.page(AuditSearch.Query.none(), 1, 50);
    assertThat(exact.total()).isEqualTo(5_000);
    assertThat(exact.totalExact()).isTrue();
    assertThat(exact.scanned()).isEqualTo(5_000);

    AuditSearch.Page first = search.page(AuditSearch.Query.none(), 1, 50, false);
    assertThat(first.events()).hasSize(50);
    assertThat(first.events().get(0).get("seq").asLong()).isEqualTo(5_000);
    assertThat(first.total()).as("ten pages ahead, plus one to know there is more").isEqualTo(501);
    assertThat(first.totalExact()).isFalse();
    assertThat(first.scanned()).as("the rest of the history is not read").isEqualTo(501);

    AuditSearch.Page third = search.page(AuditSearch.Query.none(), 3, 50, false);
    assertThat(third.events().get(0).get("seq").asLong()).isEqualTo(4_900);
    assertThat(third.total()).isEqualTo(601);

    // Fewer matches than that: the count is exact anyway.
    AuditSearch.Query few = query(null, null, null, null, "uid=u7,dc=x", null, null);
    AuditSearch.Page small = search.page(few, 1, 50, false);
    assertThat(small.total()).isEqualTo(1);
    assertThat(small.totalExact()).isTrue();
  }

  @Test
  void theLineFilterNeverDropsAMatch() throws Exception {
    AuditLog log = AuditChainTest.newLog(dir);
    Random random = new Random(7);
    String[] actions = {"auth.login", "auth.login.failed", "auth.logout", "entry.update", "entry.updated", "group.member.add", "access.denied"};
    String[] outcomes = {"success", "failure", "denied"};
    String[] severities = {"info", "notice", "warning", "alert"};
    String[] definitions = {"people", "groups", "people-2", "def one", "d\"q", "Ünï"};
    List<AuditEvent> events = new ArrayList<>();
    for (int i = 0; i < 2_000; i++) {
      String action = actions[random.nextInt(actions.length)];
      Map<String, Object> details = new LinkedHashMap<>();
      if (random.nextBoolean()) details.put("definitionId", definitions[random.nextInt(definitions.length)]);
      if (random.nextInt(5) == 0) details.put("note", "category \"action\":\"auth\" Mixed Case " + i);
      events.add(event(action, AuditCatalog.category(action), outcomes[random.nextInt(outcomes.length)],
          severities[random.nextInt(severities.length)], "uid=u" + random.nextInt(50) + ",dc=x", null, details));
    }
    ((FileAuditStore) log.store()).appendAll(events);
    List<String> lines = new ArrayList<>();
    log.store().scanOldestFirst(s -> lines.add(s.line()));
    assertThat(lines).hasSize(events.size());
    AuditSearch search = new AuditSearch(log, new AuditProperties(), MAPPER);

    List<AuditSearch.Query> queries = new ArrayList<>();
    for (String a : new String[] {null, "auth", "auth.login", "entry.update", "group"}) {
      for (String o : new String[] {null, "success", "failed", "denied"}) {
        for (String d : new String[] {null, "people", "def one", "d\"q", "Ünï"}) {
          queries.add(query(a, o, null, d, null, null, null));
        }
      }
    }
    for (String sev : severities) queries.add(query(null, null, sev, null, null, null, null));
    for (String c : new String[] {"authentication", "authorization", "entry", "group"}) queries.add(new AuditSearch.Query(null, null, c, null,
        null, null, null, null, null, null, null));
    for (String q : new String[] {"mixed case", "AUTH", "\"action\":\"auth", "uid=u4"}) {
      queries.add(query(null, null, null, null, null, q, null));
      queries.add(query("auth", "success", null, "people", null, q, null));
    }

    for (AuditSearch.Query q : queries) {
      Predicate<String> rough = AuditSearch.prefilter(q);
      long expected = 0;
      for (int i = 0; i < events.size(); i++) {
        if (!expected(q, events.get(i), lines.get(i))) continue;
        expected++;
        assertThat(rough.test(lines.get(i))).as(q + " keeps seq " + (i + 1)).isTrue();
      }
      assertThat(search.page(q, 1, 10).total()).as(q.toString()).isEqualTo(expected);
    }
  }

  @Test
  void anEntrysHistoryFollowsItsRenamesBothWaysWhateverTheirNumber() throws Exception {
    AuditLog log = AuditChainTest.newLog(dir);
    List<AuditEvent> events = new ArrayList<>();
    events.add(event("entry.create", "entry", "success", "info", "uid=a,ou=people,dc=x", null, Map.of()));
    events.add(event("entry.rename", "entry", "success", "info", "uid=b,ou=people,dc=x", null, Map.of("previousDn", "uid=a,ou=people,dc=x")));
    events.add(event("entry.update", "entry", "success", "info", "uid=other,ou=people,dc=x", null, Map.of()));
    events.add(event("entry.rename", "entry", "success", "info", "uid=c,ou=people,dc=x", null, Map.of("previousDn", "UID=B, OU=People,DC=X")));
    events.add(event("entry.update", "entry", "success", "info", "uid=c,ou=people,dc=x", null, Map.of()));
    // A long, unrelated chain of renames: following them was quadratic per pass (AUD-06).
    int chain = 3_000;
    for (int i = 0; i < chain; i++) {
      events.add(event("entry.rename", "entry", "success", "info", "uid=r" + (i + 1) + ",dc=x", null, Map.of("previousDn", "uid=r" + i + ",dc=x")));
    }
    ((FileAuditStore) log.store()).appendAll(events);
    AuditSearch search = new AuditSearch(log, new AuditProperties(), MAPPER);

    AuditSearch.Page b = search.page(query(null, null, null, null, "Uid=B,ou=PEOPLE,dc=x", null, null), 1, 50);
    assertThat(b.events()).extracting(n -> n.get("seq").asLong()).containsExactly(5L, 4L, 2L, 1L);

    long started = System.nanoTime();
    AuditSearch.Page last = search.page(query(null, null, null, null, "uid=r0,dc=x", null, null), 1, 50);
    long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    assertThat(last.total()).isEqualTo(chain);
    assertThat(last.events().get(0).get("target").get("id").asString()).isEqualTo("uid=r" + chain + ",dc=x");
    assertThat(millis).as("a chain of " + chain + " renames is followed in linear time").isLessThan(5_000);
  }

  @Test
  void aSearchThatRunsOutOfTimeSaysSo() throws Exception {
    AuditLog log = AuditChainTest.newLog(dir);
    List<AuditEvent> events = new ArrayList<>();
    for (int i = 0; i < 3_000; i++) events.add(event("auth.login", "authentication", "success", "info", "uid=u,dc=x", null, Map.of()));
    ((FileAuditStore) log.store()).appendAll(events);
    AuditSearch search = new AuditSearch(log, new AuditProperties(), MAPPER);
    search.budgetNanos = 0;

    AuditSearch.Page page = search.page(AuditSearch.Query.none(), 1, 50);
    assertThat(page.truncated()).isTrue();
    assertThat(page.totalExact()).isFalse();
    assertThat(page.scanned()).isLessThan(3_000);
    AuditSearch.Matches m = search.matches(AuditSearch.Query.none(), 10_000);
    assertThat(m.truncated()).isTrue();
    assertThat(m.events().size()).isLessThan(3_000);
  }

  @Test
  void aThirdSearchAtOnceIsToldToTryAgain() throws Exception {
    CountDownLatch inside = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    AuditStore.Stored one = AuditChainTest.newLog(dir).event("test.event").system().success();
    AuditStore store = org.mockito.Mockito.mock(AuditStore.class);
    org.mockito.Mockito.doAnswer(call -> {
      inside.countDown();
      release.await(10, TimeUnit.SECONDS);
      ((AuditStore.Visitor) call.getArgument(1)).visit(one);
      return null;
    }).when(store).scanNewestFirst(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    AuditLog log = org.mockito.Mockito.mock(AuditLog.class);
    org.mockito.Mockito.when(log.store()).thenReturn(store);
    AuditSearch search = new AuditSearch(log, new AuditProperties(), MAPPER);
    search.busyWaitMillis = 200;
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<AuditSearch.Page> a = pool.submit(() -> search.page(AuditSearch.Query.none(), 1, 50, false));
      Future<AuditSearch.Page> b = pool.submit(() -> search.page(AuditSearch.Query.none(), 1, 50, false));
      assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();
      assertThatThrownBy(() -> search.page(AuditSearch.Query.none(), 1, 50, false))
          .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
      release.countDown();
      assertThat(a.get(10, TimeUnit.SECONDS).total()).isEqualTo(1);
      assertThat(b.get(10, TimeUnit.SECONDS).total()).isEqualTo(1);
      assertThat(search.page(AuditSearch.Query.none(), 1, 50, false).total()).as("free again").isEqualTo(1);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  /** The reference: what each filter means, applied to the event itself. */
  private static boolean expected(AuditSearch.Query q, AuditEvent e, String line) {
    if (q.category() != null && !q.category().equals(e.category())) return false;
    if (q.action() != null && !(e.action().equals(q.action()) || e.action().startsWith(q.action() + "."))) return false;
    if (q.outcome() != null && !("failed".equals(q.outcome()) ? AuditEvent.FAILURE : q.outcome()).equals(e.outcome())) return false;
    if (q.severity() != null && !q.severity().equals(e.severity())) return false;
    if (q.definitionId() != null && !q.definitionId().equals(e.details().get("definitionId"))) return false;
    // Free text is looked for in the whole stored line, in any case.
    return q.q() == null || line.toLowerCase(java.util.Locale.ROOT).contains(q.q().toLowerCase(java.util.Locale.ROOT));
  }

  private static AuditSearch.Query query(String action, String outcome, String severity, String definitionId, String target, String q,
      String actor) {
    return new AuditSearch.Query(null, null, null, action, outcome, severity, actor, target, null, q, definitionId);
  }

  static AuditEvent event(String action, String category, String outcome, String severity, String targetId, String actorId,
      Map<String, Object> details) {
    return new AuditEvent(java.util.UUID.randomUUID().toString(), 0, TIME, "test", "dev", "h", null, category, action, outcome, severity,
        actorId == null ? AuditEvent.Actor.SYSTEM : new AuditEvent.Actor("user", actorId, actorId, List.of()), null,
        new AuditEvent.Target("entry", targetId, targetId), null, new LinkedHashMap<>(details), null, null, null, null);
  }
}
