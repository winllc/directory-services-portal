package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.winllc.dsp.web.ApiException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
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
      ((AuditStore.Visitor) call.getArgument(2)).visit(one);
      return null;
    }).when(store).scanNewestFirst(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any());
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

  /**
   * Review of Batch P2-E: searches that nothing can replace (no scope: exports, an entry's
   * history, API clients) wait for a place in the order they came. Replaceable ones wait in short
   * steps to notice a newer search, and each step puts the search at the end of the line again:
   * done for every search, a busy audit page let later arrivals pass an export that had waited.
   */
  @Test
  void searchesWithoutAScopeAreServedInTheOrderTheyCame() throws Exception {
    AuditStore.Stored one = AuditChainTest.newLog(dir).event("test.event").system().success();
    CountDownLatch holding = new CountDownLatch(2);
    CountDownLatch releaseOne = new CountDownLatch(1);
    CountDownLatch releaseOther = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicInteger scans = new java.util.concurrent.atomic.AtomicInteger();
    java.util.List<String> served = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    AuditStore store = org.mockito.Mockito.mock(AuditStore.class);
    org.mockito.Mockito.doAnswer(call -> {
      int n = scans.incrementAndGet();
      if (n <= 2) {
        // The two searches that hold both places.
        holding.countDown();
        (n == 1 ? releaseOne : releaseOther).await(30, TimeUnit.SECONDS);
      } else {
        served.add(Thread.currentThread().getName());
      }
      ((AuditStore.Visitor) call.getArgument(2)).visit(one);
      return null;
    }).when(store).scanNewestFirst(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any());
    AuditLog log = org.mockito.Mockito.mock(AuditLog.class);
    org.mockito.Mockito.when(log.store()).thenReturn(store);
    AuditSearch search = new AuditSearch(log, new AuditProperties(), MAPPER);
    search.busyWaitMillis = 20_000;
    ExecutorService holders = Executors.newFixedThreadPool(2);
    java.util.List<Thread> waiters = new java.util.ArrayList<>();
    try {
      holders.submit(() -> search.page(AuditSearch.Query.none(), 1, 50, false));
      holders.submit(() -> search.page(AuditSearch.Query.none(), 1, 50, false));
      assertThat(holding.await(10, TimeUnit.SECONDS)).isTrue();
      for (int i = 1; i <= 5; i++) {
        Thread t = new Thread(() -> search.page(AuditSearch.Query.none(), 1, 50, false), "waiter-" + i);
        t.setDaemon(true);
        t.start();
        waiters.add(t);
        Thread.sleep(130);
      }
      // Long enough for several steps of a stepped wait.
      Thread.sleep(450);
      // One place comes free: the five go through it one after the other.
      releaseOne.countDown();
      for (Thread t : waiters) t.join(10_000);
      assertThat(served).containsExactly("waiter-1", "waiter-2", "waiter-3", "waiter-4", "waiter-5");
    } finally {
      releaseOne.countDown();
      releaseOther.countDown();
      holders.shutdownNow();
    }
  }

  /**
   * P2-FEP-04: a page that searches as its filters change sends each search with its own scope. A
   * newer search of the scope replaces the older, which stops reading and gives its place up: the
   * older ones used to run to their end (up to 20 s each), two of them took both places, and the
   * search the person was waiting for was answered 429.
   */
  @Test
  void aNewerSearchOfTheSamePageReplacesTheOlderOne() throws Exception {
    AuditStore.Stored one = AuditChainTest.newLog(dir).event("test.event").system().success();
    java.util.concurrent.atomic.AtomicInteger scans = new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.atomic.AtomicInteger slow = new java.util.concurrent.atomic.AtomicInteger(2);
    CountDownLatch reading = new CountDownLatch(1);
    AuditStore store = org.mockito.Mockito.mock(AuditStore.class);
    // A long history: the first two scans are given events for as long as they take them (30 s at most), later ones a single event.
    org.mockito.Mockito.doAnswer(call -> {
      scans.incrementAndGet();
      AuditStore.Visitor visitor = call.getArgument(2);
      if (slow.getAndDecrement() <= 0) {
        visitor.visit(one);
        return null;
      }
      reading.countDown();
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (System.nanoTime() < until && visitor.visit(one)) {
        if ((System.nanoTime() & 1023) == 0) Thread.onSpinWait();
      }
      return null;
    }).when(store).scanNewestFirst(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any());
    AuditLog log = org.mockito.Mockito.mock(AuditLog.class);
    org.mockito.Mockito.when(log.store()).thenReturn(store);
    AuditProperties props = new AuditProperties();
    props.setQueryMaxScan(Integer.MAX_VALUE);
    AuditSearch search = new AuditSearch(log, props, MAPPER);
    search.busyWaitMillis = 3_000;
    // Matches nothing, so the scan goes on.
    AuditSearch.Query rare = query("entry.delete", null, null, null, null, null, null);
    ExecutorService pool = Executors.newFixedThreadPool(3);
    try {
      // Three changes of a filter, one after the other, from one tab; a second tab searches too.
      Future<AuditSearch.Page> first = pool.submit(() -> search.page(rare, 1, 50, false, null, "admin|tab-1"));
      assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();
      Future<AuditSearch.Page> other = pool.submit(() -> search.page(rare, 1, 50, false, null, "admin|tab-2"));
      for (int i = 0; i < 100 && scans.get() < 2; i++) Thread.sleep(20);
      assertThat(scans.get()).isEqualTo(2);
      long t0 = System.nanoTime();
      // Both places are taken: the third waits, and takes the place of the first, which it replaces.
      AuditSearch.Page wanted = search.page(AuditSearch.Query.none(), 1, 50, false, null, "admin|tab-1");
      assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(2));
      assertThat(wanted.total()).isEqualTo(1);
      assertThatThrownBy(() -> first.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class)
          .satisfies(e -> assertThat(((ApiException) e.getCause()).code()).isEqualTo("superseded"));
      // The other tab's search was not touched, and no scope replaces nothing.
      assertThat(other.isDone()).isFalse();
      assertThat(search.page(AuditSearch.Query.none(), 1, 50, false, null, null).total()).isEqualTo(1);
      assertThat(other.isDone()).isFalse();

      // A search replaced while it still waits for its turn stops waiting.
      slow.set(1);
      Future<AuditSearch.Page> third = pool.submit(() -> search.page(rare, 1, 50, false, null, "admin|tab-1"));
      for (int i = 0; i < 100 && scans.get() < 5; i++) Thread.sleep(20);
      Future<AuditSearch.Page> waiting = pool.submit(() -> search.page(rare, 1, 50, false, null, "admin|tab-3"));
      Thread.sleep(300);
      assertThat(waiting.isDone()).isFalse();
      Future<AuditSearch.Page> newer = CompletableFuture.supplyAsync(() -> search.page(rare, 1, 50, false, null, "admin|tab-3"));
      assertThatThrownBy(() -> waiting.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class)
          .satisfies(e -> assertThat(((ApiException) e.getCause()).code()).isEqualTo("superseded"));
      // The newer one of tab 3 has nobody to replace that holds a place: it is told to try again, as before.
      assertThatThrownBy(() -> newer.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class)
          .satisfies(e -> assertThat(((ApiException) e.getCause()).status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
      assertThat(third.isDone()).isFalse();
    } finally {
      pool.shutdownNow();
    }
  }

  /** P2-AUD-02: a search cut by its budget can be continued below the last event it read, to the oldest event. */
  @Test
  void aCutSearchIsContinuedFromWhereItStopped() throws Exception {
    AuditLog log = AuditChainTest.newLog(dir);
    List<AuditEvent> events = new ArrayList<>();
    List<Long> rare = new ArrayList<>();
    for (int i = 1; i <= 2_000; i++) {
      boolean match = i % 300 == 7;
      if (match) rare.add((long) i);
      // Three months, so the continuation also crosses files.
      String time = "2026-0" + (1 + i / 700) + "-01T00:00:00.000Z";
      events.add(new AuditEvent(java.util.UUID.randomUUID().toString(), 0, time, "test", "dev", "h", null, "entry",
          match ? "entry.delete" : "entry.update", "success", "info", AuditEvent.Actor.SYSTEM, null,
          new AuditEvent.Target("entry", "uid=u" + i + ",dc=x", null), null, new LinkedHashMap<>(), null, null, null, null));
    }
    ((FileAuditStore) log.store()).appendAll(events);
    AuditProperties props = new AuditProperties();
    props.setQueryMaxScan(450);
    AuditSearch search = new AuditSearch(log, props, MAPPER);
    AuditSearch.Query deletions = query("entry.delete", null, null, null, null, null, null);

    List<Long> found = new ArrayList<>();
    Long before = null;
    int requests = 0;
    while (true) {
      AuditSearch.Page page = search.page(deletions, 1, 50, false, before);
      requests++;
      page.events().forEach(n -> found.add(n.get("seq").asLong()));
      assertThat(page.scanned()).isLessThanOrEqualTo(450);
      if (!page.truncated()) {
        assertThat(page.continueBefore()).as("nothing left to continue").isNull();
        break;
      }
      assertThat(page.continueBefore()).as("a cut page says where to go on").isNotNull();
      if (before != null) assertThat(page.continueBefore()).isLessThan(before);
      before = page.continueBefore();
      assertThat(requests).as("the continuation makes progress").isLessThan(20);
    }
    java.util.Collections.reverse(rare);
    assertThat(found).as("every match, once, newest first").containsExactlyElementsOf(rare);
    assertThat(requests).isEqualTo(5); // 2,000 events, 450 a request

    // Below a seq: only older events, whichever file they are in.
    AuditSearch.Page below = search.page(AuditSearch.Query.none(), 1, 5, false, 1_402L);
    assertThat(below.events()).extracting(n -> n.get("seq").asLong()).containsExactly(1_401L, 1_400L, 1_399L, 1_398L, 1_397L);
    assertThat(search.page(AuditSearch.Query.none(), 1, 5, false, 1L).events()).isEmpty();
  }

  /** P2-AUD-02: the time check before parsing drops only lines the full check would drop. */
  @Test
  void theCheapTimeCheckNeverDropsAMatch() {
    Random random = new Random(11);
    java.time.Instant base = java.time.Instant.parse("2026-03-04T05:06:07.500Z");
    List<String> times = new ArrayList<>(List.of("2026-03-04T05:06:07Z", "2026-03-04T05:06:07.5Z", "2026-03-04T05:06:07.500123Z",
        "not a time", "2026-03-04 05:06:07.500Z", "2026-13-04T05:06:07.500Z", "2026-02-30T05:06:07.500Z", "2026-03-04T24:00:00.000Z",
        "2026-03-04T05:60:07.500Z", "2026-03-04T23:59:60.000Z", "2026-00-04T05:06:07.500Z", "2026-03-00T05:06:07.500Z",
        "2024-02-29T05:06:07.500Z", "2025-02-29T05:06:07.500Z", "2026-03-04T05:06:07.5000", "2026-03-04T05:06:07,500Z"));
    for (int i = 0; i < 400; i++) times.add(AuditLog.TIME.format(base.plusMillis(random.nextInt(4_001) - 2_000)));
    List<java.time.Instant> bounds = new ArrayList<>();
    bounds.add(null);
    for (int i = 0; i < 60; i++) bounds.add(base.plusNanos((random.nextInt(4_001) - 2_000) * 1_000_000L + (i % 3 == 0 ? 0 : random.nextInt(1_000_000))));
    int dropped = 0;
    for (java.time.Instant from : bounds) {
      for (java.time.Instant to : bounds) {
        Predicate<String> cheap = AuditSearch.timeFilter(new AuditSearch.Query(from, to, null, null, null, null, null, null, null, null, null));
        for (String time : times) {
          String line = "{\"schema\":\"ens-audit/1\",\"id\":\"x\",\"seq\":1,\"time\":\"" + time + "\",\"product\":\"p\"}";
          java.time.Instant at;
          try {
            at = java.time.Instant.parse(time);
          } catch (RuntimeException e) {
            at = java.time.Instant.EPOCH; // as the full check reads a time it cannot parse
          }
          boolean matches = (from == null || !at.isBefore(from)) && (to == null || at.isBefore(to));
          boolean kept = cheap.test(line);
          if (matches) assertThat(kept).as("%s within [%s, %s)", time, from, to).isTrue();
          if (!kept) dropped++;
        }
      }
    }
    assertThat(dropped).as("and it does drop lines outside").isGreaterThan(100_000);
  }

  /** P2-AUD-04: an entry's History reads the renames written since the last request, not the whole store again. */
  @Test
  void theRenamesAreReadOnceAndThenOnlyWhatIsNew() throws Exception {
    AuditLog log = AuditChainTest.newLog(dir);
    FileAuditStore store = (FileAuditStore) log.store();
    List<AuditEvent> events = new ArrayList<>();
    events.add(event("entry.create", "entry", "success", "info", "uid=a,ou=people,dc=x", null, Map.of()));
    events.add(event("entry.rename", "entry", "success", "info", "uid=b,ou=people,dc=x", null, Map.of("previousDn", "uid=a,ou=people,dc=x")));
    for (int i = 0; i < 4_998; i++) events.add(event("auth.login", "authentication", "success", "info", "uid=u" + i + ",dc=x", null, Map.of()));
    store.appendAll(events);
    // The spy is a copy that counts its calls: everything from here on goes through it.
    FileAuditStore counting = org.mockito.Mockito.spy(store);
    AuditLog spied = org.mockito.Mockito.mock(AuditLog.class);
    org.mockito.Mockito.when(spied.store()).thenReturn(counting);
    AuditSearch search = new AuditSearch(spied, new AuditProperties(), MAPPER);
    AuditSearch.Query history = query(null, null, null, null, "uid=b,ou=people,dc=x", null, null);

    AuditSearch.Page first = search.page(history, 1, 50);
    assertThat(first.events()).extracting(n -> n.get("seq").asLong()).containsExactly(2L, 1L);
    assertThat(first.renamesIncomplete()).isFalse();
    int pagesForAll = readAfterCalls(counting);
    assertThat(pagesForAll).as("the first request reads the store for renames, in pages, up to the one that is not full")
        .isEqualTo(5_000 / AuditRenames.PAGE + 1);

    org.mockito.Mockito.clearInvocations(counting);
    assertThat(search.page(history, 1, 50).events()).hasSize(2);
    assertThat(readAfterCalls(counting)).as("nothing new: one empty read").isEqualTo(1);
    org.mockito.Mockito.verify(counting).readAfter(5_000, AuditRenames.PAGE);

    // A rename written since, as another replica would have written it (not through this search).
    counting.appendAll(List.of(
        event("entry.rename", "entry", "success", "info", "uid=c,ou=people,dc=x", null, Map.of("previousDn", "UID=B, OU=People,DC=X")),
        event("entry.update", "entry", "success", "info", "uid=c,ou=people,dc=x", null, Map.of())));
    org.mockito.Mockito.clearInvocations(counting);
    AuditSearch.Page later = search.page(history, 1, 50);
    assertThat(later.events()).extracting(n -> n.get("seq").asLong()).containsExactly(5_002L, 5_001L, 2L, 1L);
    assertThat(readAfterCalls(counting)).as("only the two new events are read for renames").isEqualTo(1);
    org.mockito.Mockito.verify(counting).readAfter(5_000, AuditRenames.PAGE);

    // Retention pruned: renames that are no longer stored are forgotten, as when each request read the store.
    counting.prune(s -> s.seq() <= 2);
    AuditSearch.Page pruned = search.page(history, 1, 50);
    assertThat(pruned.events()).as("the rename from a to b is gone; b to c is not").extracting(n -> n.get("seq").asLong())
        .containsExactly(5_002L, 5_001L);
    assertThat(search.page(query(null, null, null, null, "uid=a,ou=people,dc=x", null, null), 1, 50).events()).isEmpty();
  }

  /** P2-AUD-04: when the renames cannot all be read in time the page says so, and the next request goes on. */
  @Test
  void renamesThatCouldNotAllBeReadAreReportedAndReadOnTheNextRequest() throws Exception {
    AuditLog log = AuditChainTest.newLog(dir);
    List<AuditEvent> events = new ArrayList<>();
    events.add(event("entry.create", "entry", "success", "info", "uid=a,dc=x", null, Map.of()));
    for (int i = 0; i < 2 * AuditRenames.PAGE; i++) events.add(event("auth.login", "authentication", "success", "info", "uid=u,dc=x", null, Map.of()));
    events.add(event("entry.rename", "entry", "success", "info", "uid=b,dc=x", null, Map.of("previousDn", "uid=a,dc=x")));
    ((FileAuditStore) log.store()).appendAll(events);
    AuditSearch search = new AuditSearch(log, new AuditProperties(), MAPPER);
    AuditSearch.Query history = query(null, null, null, null, "uid=b,dc=x", null, null);
    search.budgetNanos = 0; // every step is cut at once: the renames are read one page a request

    AuditSearch.Page first = search.page(history, 1, 50);
    assertThat(first.renamesIncomplete()).isTrue();
    assertThat(search.matches(history, 100).renamesIncomplete()).isTrue();
    search.budgetNanos = AuditSearch.TIME_BUDGET.toNanos();
    AuditSearch.Page complete = search.page(history, 1, 50);
    assertThat(complete.renamesIncomplete()).isFalse();
    assertThat(complete.events()).extracting(n -> n.get("seq").asLong()).containsExactly(2L * AuditRenames.PAGE + 2, 1L);
    assertThat(search.page(AuditSearch.Query.none(), 1, 5).renamesIncomplete()).as("a search without a target DN reads no renames").isFalse();
  }

  /**
   * P2-AUD-04 (review): retention records how far it prunes before it deletes. A History search in
   * that window must not learn the renames that are about to go, or it keeps them until the next
   * prune and shows another entry's events under a name that was used again.
   */
  @Test
  void renamesBeingPrunedAreNotLearned() throws Exception {
    AuditLog log = AuditChainTest.newLog(dir);
    FileAuditStore store = (FileAuditStore) log.store();
    store.appendAll(List.of(
        event("entry.create", "entry", "success", "info", "uid=a,dc=x", null, Map.of()),
        event("entry.rename", "entry", "success", "info", "uid=b,dc=x", null, Map.of("previousDn", "uid=a,dc=x")),
        event("entry.create", "entry", "success", "info", "uid=a,dc=x", null, Map.of()),
        event("entry.update", "entry", "success", "info", "uid=b,dc=x", null, Map.of())));
    // The marker is written, the first two events are still in the file.
    FileAuditStore pruning = org.mockito.Mockito.spy(store);
    org.mockito.Mockito.doReturn(new AuditStore.PrunedThrough(2, "0".repeat(64))).when(pruning).prunedThrough();
    AuditLog spied = org.mockito.Mockito.mock(AuditLog.class);
    org.mockito.Mockito.when(spied.store()).thenReturn(pruning);
    AuditSearch search = new AuditSearch(spied, new AuditProperties(), MAPPER);

    AuditSearch.Page ofB = search.page(query(null, null, null, null, "uid=b,dc=x", null, null), 1, 50);
    assertThat(ofB.renamesIncomplete()).isFalse();
    assertThat(ofB.events()).as("b's own events; not those of the a it was once called, a name used again since")
        .extracting(n -> n.get("seq").asLong()).containsExactly(4L, 2L);
    org.mockito.Mockito.verify(pruning, org.mockito.Mockito.never()).readAfter(org.mockito.ArgumentMatchers.eq(0L), org.mockito.ArgumentMatchers.anyInt());
    org.mockito.Mockito.verify(pruning).readAfter(2, AuditRenames.PAGE);
  }

  /**
   * P2-AUD-04 (review): a History search that arrives while another one reads the renames does not
   * wait for the whole reading (holding one of the two search permits); it answers from what is
   * known, as incomplete. And a reading that reached the head is complete even when its time ran
   * out while the last events were read.
   */
  @Test
  void aSecondSearchDoesNotWaitForTheFirstOnesReading() throws Exception {
    AuditStore slow = org.mockito.Mockito.mock(AuditStore.class);
    java.util.concurrent.CountDownLatch reading = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    org.mockito.Mockito.when(slow.headSeq()).thenReturn(1L);
    org.mockito.Mockito.when(slow.readAfter(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt())).thenAnswer(call -> {
      reading.countDown();
      release.await();
      return List.of(new AuditStore.Stored(1, "{\"seq\":1,\"target\":{\"id\":\"uid=b,dc=x\"},\"details\":{\"previousDn\":\"uid=a,dc=x\"}}"));
    });
    AuditRenames renames = new AuditRenames();
    renames.waitNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(50);
    java.util.function.Function<String, tools.jackson.databind.JsonNode> parse = line -> MAPPER.readTree(line);
    long far = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1);
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
    try {
      // The first reader's time is over before its only page arrives.
      java.util.concurrent.Future<AuditRenames.Names> first = pool.submit(() -> renames.names(slow, "uid=b,dc=x", System.nanoTime(), parse));
      assertThat(reading.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      long started = System.nanoTime();
      AuditRenames.Names second = renames.names(slow, "uid=b,dc=x", far, parse);
      assertThat(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).as("waited a moment, not for the reading").isLessThan(5_000);
      assertThat(second.complete()).isFalse();
      assertThat(second.names()).containsExactly(AuditSearch.nameKey("uid=b,dc=x"));
      release.countDown();
      AuditRenames.Names done = first.get(10, java.util.concurrent.TimeUnit.SECONDS);
      assertThat(done.complete()).as("the head was reached").isTrue();
      assertThat(done.names()).containsExactlyInAnyOrder(AuditSearch.nameKey("uid=a,dc=x"), AuditSearch.nameKey("uid=b,dc=x"));
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  private static int readAfterCalls(AuditStore store) {
    return (int) org.mockito.Mockito.mockingDetails(store).getInvocations().stream()
        .filter(i -> i.getMethod().getName().equals("readAfter")).count();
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
