package com.winllc.dsp.ldap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.InMemoryListenerConfig;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchEntry;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSimpleBindRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.Control;
import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchRequest;
import com.unboundid.ldap.sdk.SearchScope;
import com.unboundid.ldap.sdk.controls.SimplePagedResultsControl;
import com.winllc.dsp.model.DirectoryEntry;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ENT-06 / MET-14: the service account's connection pool against an in-memory server that counts
 * binds (one per connection opened) and sees every paged search request.
 */
class LdapPoolTest {
  static final String BASE = "dc=example,dc=com";
  static final String PEOPLE = "ou=people," + BASE;

  InMemoryDirectoryServer server;
  final AtomicInteger binds = new AtomicInteger();
  /** Page sizes of the paged search requests the server received, in order. */
  final List<Integer> pageSizes = new CopyOnWriteArrayList<>();
  /** Delay added to every search, so concurrent callers really overlap. */
  volatile long searchDelayMillis;
  /**
   * Count the size limit over the whole paged search, as OpenLDAP does, instead of per request (the
   * in-memory server's own way): a request may return the limit less what earlier pages returned.
   */
  volatile boolean sizeLimitOverWholeSearch;
  /** Entries the current paged search returned so far (one search at a time). */
  final AtomicInteger returnedInSearch = new AtomicInteger();

  @BeforeEach
  void start() throws Exception {
    InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig(BASE);
    config.addAdditionalBindCredentials("cn=admin", "secret");
    config.setListenerConfigs(InMemoryListenerConfig.createLDAPConfig("ldap", InetAddress.getLoopbackAddress(), 0, null));
    config.addInMemoryOperationInterceptor(new InMemoryOperationInterceptor() {
      @Override
      public void processSimpleBindRequest(InMemoryInterceptedSimpleBindRequest request) {
        if ("cn=admin".equalsIgnoreCase(request.getRequest().getBindDN())) binds.incrementAndGet();
      }

      @Override
      public void processSearchRequest(InMemoryInterceptedSearchRequest request) throws LDAPException {
        Control c = request.getRequest().getControl(SimplePagedResultsControl.PAGED_RESULTS_OID);
        if (c != null) {
          SimplePagedResultsControl paged;
          try {
            paged = new SimplePagedResultsControl(c.getOID(), c.isCritical(), c.getValue());
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
          pageSizes.add(paged.getSize());
          if (sizeLimitOverWholeSearch && request.getRequest().getSizeLimit() > 0) {
            if (paged.getCookie() == null || paged.getCookie().getValueLength() == 0) returnedInSearch.set(0);
            int left = request.getRequest().getSizeLimit() - returnedInSearch.get();
            if (left <= 0) throw new LDAPException(ResultCode.SIZE_LIMIT_EXCEEDED, "size limit of the paged search reached");
            SearchRequest limited = request.getRequest().duplicate();
            limited.setSizeLimit(left);
            request.setRequest(limited);
          }
        }
        long delay = searchDelayMillis;
        if (delay > 0) {
          try {
            Thread.sleep(delay);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
      }

      @Override
      public void processSearchEntry(InMemoryInterceptedSearchEntry entry) {
        returnedInSearch.incrementAndGet();
      }
    });
    server = new InMemoryDirectoryServer(config);
    server.add("dn: " + BASE, "objectClass: top", "objectClass: domain", "dc: example");
    server.add("dn: " + PEOPLE, "objectClass: top", "objectClass: organizationalUnit", "ou: people");
    for (int i = 0; i < 1200; i++) {
      server.add("dn: uid=u" + i + "," + PEOPLE, "objectClass: inetOrgPerson", "uid: u" + i, "cn: User " + i, "sn: U");
    }
    server.startListening();
  }

  @AfterEach
  void stop() {
    server.shutDown(true);
  }

  LdapDirectory directory(int poolSize) {
    return directory(poolSize, 5000);
  }

  LdapDirectory directory(int poolSize, int timeoutMs) {
    return new LdapDirectory(new LdapDirectory.Settings("corp", List.of("ldap://127.0.0.1:" + server.getListenPort()), false, "cn=admin", "secret",
        false, true, timeoutMs, poolSize));
  }

  /** A scan that reads one person and then waits in its consumer until {@code hold} opens. */
  static Runnable heldScan(LdapDirectory d, boolean now, AtomicInteger running, CountDownLatch hold) {
    return () -> {
      java.util.function.Consumer<DirectoryEntry> wait = e -> {
        if (!e.dn().startsWith("uid=")) return;
        running.incrementAndGet();
        try {
          hold.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
        }
        running.decrementAndGet();
      };
      if (now) d.scanNow(PEOPLE, SearchScope.ONE, Filter.createPresenceFilter("uid"), List.of("uid"), 1, wait);
      else d.scan(PEOPLE, SearchScope.ONE, Filter.createPresenceFilter("uid"), List.of("uid"), 1, wait);
    };
  }

  static void awaitRunning(AtomicInteger running, int n) throws InterruptedException {
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (running.get() < n && System.nanoTime() < until) Thread.sleep(10);
    assertThat(running.get()).isEqualTo(n);
  }

  /**
   * P2-ENT-03: the first page of a list the portal sorts, and a user's sponsored entries, are
   * scans. With every scan permit held by metrics, analysis and export reads they waited six times
   * the LDAP time-out (a minute by default) on a request thread and then failed.
   */
  @Test
  void aScanSomeoneWaitsForIsNotQueuedBehindLongReads() throws Exception {
    assertThat(LdapDirectory.promptPermits(1)).isZero();
    assertThat(LdapDirectory.promptPermits(2)).isZero();
    assertThat(LdapDirectory.promptPermits(3)).isEqualTo(1);
    assertThat(LdapDirectory.promptPermits(10)).isEqualTo(1);
    ExecutorService threads = Executors.newFixedThreadPool(12);
    CountDownLatch longReads = new CountDownLatch(1);
    CountDownLatch oneLongRead = new CountDownLatch(1);
    CountDownLatch promptRead = new CountDownLatch(1);
    AtomicInteger running = new AtomicInteger();
    // A time-out of one second: the long reads wait six for a permit, the prompt ones one.
    try (LdapDirectory d = directory(10, 1000)) {
      List<Future<?>> held = new ArrayList<>();
      for (int i = 0; i < 7; i++) held.add(threads.submit(heldScan(d, false, running, longReads)));
      held.add(threads.submit(heldScan(d, false, running, oneLongRead)));
      awaitRunning(running, 8);

      // Every permit of the long reads is taken: a prompt scan runs at once all the same.
      AtomicInteger read = new AtomicInteger();
      long start = System.nanoTime();
      d.scanNow(PEOPLE, SearchScope.ONE, Filter.createPresenceFilter("uid"), List.of("uid"), 50, e -> read.incrementAndGet());
      assertThat(read.get()).isEqualTo(50);
      assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(900);

      // Its own permit taken too: the next one fails after the time-out, not after six of them,
      // and a read of one entry still gets the connection no scan may take.
      held.add(threads.submit(heldScan(d, true, running, promptRead)));
      awaitRunning(running, 9);
      long refusedAt = System.nanoTime();
      assertThatThrownBy(() -> d.scanNow(PEOPLE, SearchScope.ONE, Filter.createPresenceFilter("uid"), List.of("uid"), 50, e -> {}))
          .isInstanceOfSatisfying(DirectoryException.class, e -> assertThat(e.code()).isEqualTo(DirectoryException.Code.UNAVAILABLE));
      assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - refusedAt)).isBetween(900L, 3000L);
      long single = System.nanoTime();
      assertThat(d.get(BASE, List.of("dc"))).isNotNull();
      assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - single)).isLessThan(900);

      // A long read that ends while a prompt scan waits gives it its permit.
      Future<?> waiting = threads.submit(() -> d.scanNow(PEOPLE, SearchScope.ONE, Filter.createPresenceFilter("uid"), List.of("uid"), 50, e -> {}));
      Thread.sleep(200);
      oneLongRead.countDown();
      waiting.get(5, TimeUnit.SECONDS);

      longReads.countDown();
      promptRead.countDown();
      for (Future<?> f : held) f.get(60, TimeUnit.SECONDS);
      assertThat(binds.get()).isLessThanOrEqualTo(10);
    } finally {
      longReads.countDown();
      oneLongRead.countDown();
      promptRead.countDown();
      threads.shutdownNow();
    }
  }

  /** A pool of two keeps nothing back to give: a prompt scan waits for the one permit, but only the time-out. */
  @Test
  void withASmallPoolAPromptScanStillFailsFast() throws Exception {
    ExecutorService threads = Executors.newFixedThreadPool(2);
    CountDownLatch hold = new CountDownLatch(1);
    AtomicInteger running = new AtomicInteger();
    try (LdapDirectory d = directory(2, 1000)) {
      Future<?> longRead = threads.submit(heldScan(d, false, running, hold));
      awaitRunning(running, 1);
      long start = System.nanoTime();
      assertThatThrownBy(() -> d.scanNow(PEOPLE, SearchScope.ONE, Filter.createPresenceFilter("uid"), List.of("uid"), 50, e -> {}))
          .isInstanceOf(DirectoryException.class);
      assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isBetween(900L, 3000L);
      assertThat(d.get(BASE, List.of("dc"))).isNotNull();
      hold.countDown();
      longRead.get(30, TimeUnit.SECONDS);
      // With the long read gone it runs.
      d.scanNow(PEOPLE, SearchScope.ONE, Filter.createPresenceFilter("uid"), List.of("uid"), 50, e -> {});
    } finally {
      hold.countDown();
      threads.shutdownNow();
    }
  }

  @Test
  void concurrentCallersShareThePoolInsteadOfOpeningExtraConnections() throws Exception {
    searchDelayMillis = 5;
    ExecutorService threads = Executors.newFixedThreadPool(16);
    try (LdapDirectory d = directory(2)) {
      List<Future<Integer>> work = new ArrayList<>();
      for (int t = 0; t < 16; t++) {
        work.add(threads.submit(() -> {
          int found = 0;
          for (int i = 0; i < 20; i++) {
            found += d.search(PEOPLE, SearchScope.ONE, Filter.createEqualityFilter("uid", "u" + i), 5, List.of("cn")).entries().size();
          }
          return found;
        }));
      }
      for (Future<Integer> f : work) assertThat(f.get(60, TimeUnit.SECONDS)).isEqualTo(20);
      // 320 searches, 16 at a time: two connections, opened once. Before, each search that found
      // both busy opened, bound and closed one of its own.
      assertThat(binds.get()).isEqualTo(2);
    } finally {
      threads.shutdownNow();
    }
  }

  @Test
  void aScanThatStopsEarlyReleasesTheServersPagingState() {
    try (LdapDirectory d = directory(2)) {
      AtomicInteger delivered = new AtomicInteger();
      assertThatThrownBy(() -> d.scan(PEOPLE, SearchScope.ONE, Filter.createPresenceFilter("uid"), List.of("uid"), 5000, e -> {
        delivered.incrementAndGet();
        throw new IllegalStateException("stop");
      })).hasMessage("stop");
      assertThat(delivered.get()).isEqualTo(1);
      // The first page (500 of 1200), then a request of size 0 with the cookie: the server forgets the search.
      assertThat(pageSizes).containsExactly(500, 0);

      // A scan that reads everything needs no such request.
      pageSizes.clear();
      AtomicInteger all = new AtomicInteger();
      LdapDirectory.ScanResult r = d.scan(PEOPLE, SearchScope.ONE, Filter.createPresenceFilter("uid"), List.of("uid"), 5000,
          e -> all.incrementAndGet());
      assertThat(r.entries()).isEqualTo(1200);
      assertThat(all.get()).isEqualTo(1200);
      assertThat(pageSizes).containsExactly(500, 500, 500);
    }
  }

  /**
   * A directory that counts the size limit over the whole paged search (OpenLDAP) still gives a
   * scan all it may read. Asking each page for the limit less what was read already made such a
   * directory stop at about half: 501 of 1000 here, 5001 of 10000 against OpenLDAP 2.6.
   */
  @Test
  void aScanReadsAllItMayFromADirectoryThatCountsTheSizeLimitOverTheWholeSearch() {
    sizeLimitOverWholeSearch = true;
    try (LdapDirectory d = directory(2)) {
      for (int max : new int[] {1000, 1199, 1200, 5000}) {
        AtomicInteger delivered = new AtomicInteger();
        LdapDirectory.ScanResult r = d.scan(PEOPLE, SearchScope.ONE, Filter.createPresenceFilter("uid"), List.of("uid"), max,
            e -> delivered.incrementAndGet());
        int expected = Math.min(max, 1200);
        assertThat(r.entries()).as("max " + max).isEqualTo(expected);
        assertThat(delivered.get()).as("max " + max).isEqualTo(expected);
        assertThat(r.truncated()).as("max " + max).isEqualTo(max < 1200);
      }
    }
  }

  @Test
  void aScanAfterTheServerDroppedIdleConnectionsStillWorks() {
    try (LdapDirectory d = directory(2)) {
      d.ping();
      // The server (or a load balancer) closes idle connections without notice.
      server.closeAllConnections(false);
      AtomicInteger seen = new AtomicInteger();
      LdapDirectory.ScanResult r = d.scan(PEOPLE, SearchScope.ONE, Filter.createPresenceFilter("uid"), List.of("uid"), 100,
          e -> seen.incrementAndGet());
      assertThat(r.entries()).isEqualTo(100);
      assertThat(seen.get()).isEqualTo(100);
    }
  }

  @Test
  void longScansLeaveConnectionsForEverythingElse() throws Exception {
    assertThat(LdapDirectory.scanPermits(1)).isEqualTo(1);
    assertThat(LdapDirectory.scanPermits(2)).isEqualTo(1);
    assertThat(LdapDirectory.scanPermits(4)).isEqualTo(2);
    assertThat(LdapDirectory.scanPermits(10)).isEqualTo(8);
    ExecutorService threads = Executors.newFixedThreadPool(4);
    CountDownLatch hold = new CountDownLatch(1);
    AtomicInteger running = new AtomicInteger();
    AtomicInteger most = new AtomicInteger();
    try (LdapDirectory d = directory(4)) {
      List<Future<?>> scans = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        scans.add(threads.submit(() -> d.scan(PEOPLE, SearchScope.ONE, Filter.createPresenceFilter("uid"), List.of("uid"), 3, e -> {
          if (e.dn().startsWith("uid=")) {
            int now = running.incrementAndGet();
            most.accumulateAndGet(now, Math::max);
            try {
              hold.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
              Thread.currentThread().interrupt();
            }
            running.decrementAndGet();
          }
        })));
      }
      // Two scans hold two connections and the other two wait; a page view still gets one at once.
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (running.get() < 2 && System.nanoTime() < until) Thread.sleep(10);
      long start = System.nanoTime();
      assertThat(d.get(BASE, List.of("dc"))).isNotNull();
      assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(2000);
      assertThat(running.get()).isEqualTo(2);
      hold.countDown();
      for (Future<?> f : scans) f.get(60, TimeUnit.SECONDS);
      assertThat(most.get()).isEqualTo(2);
      // Never more connections than the pool holds.
      assertThat(binds.get()).isLessThanOrEqualTo(4);
    } finally {
      hold.countDown();
      threads.shutdownNow();
    }
  }
}
