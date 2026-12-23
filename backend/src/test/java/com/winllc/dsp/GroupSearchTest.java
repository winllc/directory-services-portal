package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchEntry;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.winllc.dsp.groups.GovernanceClient;
import com.winllc.dsp.groups.GovernanceContract;
import com.winllc.dsp.ldap.LdapDirectory;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * GRP-01 and GRP-14: listing groups doesn't wait on a slow governance console, and checks
 * membership and the request and open-group filters for the groups it shows, not for up to 1,000
 * groups of each.
 */
class GroupSearchTest extends ApiTestSupport {
  @Autowired GovernanceClient governance;
  @Autowired LdapDirectory directory;

  static Map<String, JsonNode> byName(JsonNode list) {
    Map<String, JsonNode> out = new HashMap<>();
    list.get("groups").forEach(g -> out.put(g.get("name").asString(), g));
    return out;
  }

  JsonNode list(Client c, String url, Duration within) throws Exception {
    long t0 = System.nanoTime();
    MvcResult r = c.get(url);
    Duration took = Duration.ofNanos(System.nanoTime() - t0);
    System.out.printf("GroupSearchTest: GET %s took %d ms%n", url, took.toMillis());
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(took).as("GET " + url).isLessThan(within);
    return body(r);
  }

  /** B-5: a console that takes 15 s to answer; the list answers in under 3 s. */
  @Test
  void groupSearchDoesNotWaitForASlowGovernanceConsole() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger lookups = new AtomicInteger();
    ExecutorService handlers = Executors.newCachedThreadPool();
    HttpServer console = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    console.setExecutor(handlers);
    console.createContext("/api/v1/governance/", ex -> {
      lookups.incrementAndGet();
      try {
        release.await(15, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      String query = URLDecoder.decode(String.valueOf(ex.getRequestURI().getRawQuery()), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
      // The answers of the written contract (src/test/resources/governance).
      byte[] b = (query.contains("cn=sales") ? GovernanceContract.answer("lookup-requestable") : GovernanceContract.answer("lookup-rule-managed"))
          .getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    console.start();
    var props = governance.properties();
    try {
      props.setUrl("http://127.0.0.1:" + console.getAddress().getPort());
      props.setToken("sdt_portal-token");
      props.setSystems("*=sys-1");
      governance.forget();

      Client dave = login("dave");
      Map<String, JsonNode> groups = byName(list(dave, "/api/groups", Duration.ofSeconds(3)));
      // Not answered in time: not offered, as when the console can't be reached.
      assertThat(groups.get("sales").get("requestable").asBoolean()).isFalse();
      int asked = lookups.get();
      assertThat(asked).isPositive().isLessThanOrEqualTo(groups.size());

      // Once those lookups have timed out, they are remembered as failed: searches and the group's
      // page don't wait for the console at all, and ask it nothing.
      // GovernanceClient.LOOKUP_TIMEOUT (4 s) and two more: the failures are remembered for a
      // minute, so waiting longer costs nothing but the time.
      Thread.sleep(6_000);
      list(dave, "/api/groups?q=s", Duration.ofSeconds(1));
      list(dave, "/api/groups?q=sa", Duration.ofSeconds(1));
      long t0 = System.nanoTime();
      JsonNode sales = body(dave.get("/api/groups/def-groups/group" + q(GroupsTest.SALES)));
      assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(1));
      assertThat(sales.get("group").get("requestable").asBoolean()).isFalse();
      assertThat(lookups.get()).isEqualTo(asked);

      // The console answers again (and the failures are forgotten, as after a minute): offered.
      release.countDown();
      governance.forget();
      groups = byName(list(dave, "/api/groups", Duration.ofSeconds(3)));
      assertThat(groups.get("sales").get("requestable").asBoolean()).isTrue();
      assertThat(groups.get("hr").get("requestable").asBoolean()).isFalse();
    } finally {
      release.countDown();
      props.setUrl(null);
      props.setToken(null);
      props.setSystems(null);
      governance.forget();
      console.stop(0);
      handlers.shutdownNow();
    }
  }

  /** GRP-14: with 600 more groups alice belongs to, a list reads about the groups it shows. */
  @Test
  void listingGroupsReadsTheGroupsItShows() throws Exception {
    for (int i = 0; i < 600; i++) {
      directory.add(String.format(Locale.ROOT, "cn=bulk-%03d,ou=groups,%s", i, B),
          Map.of("objectClass", List.of("top", "groupOfNames"), "cn", List.of(String.format(Locale.ROOT, "bulk-%03d", i)), "member", List.of(ALICE)));
    }
    AtomicInteger searches = new AtomicInteger();
    AtomicInteger entries = new AtomicInteger();
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(InMemoryInterceptedSearchRequest request) {
        searches.incrementAndGet();
      }

      @Override
      public void processSearchEntry(InMemoryInterceptedSearchEntry entry) {
        entries.incrementAndGet();
      }
    });
    Client alice = login("alice");
    searches.set(0);
    entries.set(0);
    JsonNode all = list(alice, "/api/groups", Duration.ofSeconds(10));
    int shown = all.get("groups").size();
    System.out.printf("GroupSearchTest: GET /api/groups read %d entries in %d searches%n", entries.get(), searches.get());
    assertThat(shown).isEqualTo(100);
    assertThat(all.get("truncated").asBoolean()).isTrue();
    // The list (100), then membership, the request filter and the open-group filter of those 100.
    assertThat(entries.get()).as("entries read").isLessThanOrEqualTo(3 * shown + 1 + 10);
    assertThat(searches.get()).as("searches").isLessThanOrEqualTo(12);
    // And the same answers as before.
    all.get("groups").forEach(g -> {
      if (g.get("name").asString().startsWith("bulk-")) {
        assertThat(g.get("member").asBoolean()).as(g.get("name").asString()).isTrue();
        assertThat(g.get("requestable").asBoolean()).isTrue();
        assertThat(g.get("open").asBoolean()).isFalse();
      }
    });
    Map<String, JsonNode> some = byName(list(alice, "/api/groups?q=social", Duration.ofSeconds(5)));
    assertThat(some.get("social-club").get("open").asBoolean()).isTrue();
    assertThat(some.get("social-club").get("member").asBoolean()).isFalse();
    Map<String, JsonNode> eng = byName(list(alice, "/api/groups?q=engineering", Duration.ofSeconds(5)));
    assertThat(eng.get("engineering").get("member").asBoolean()).isTrue();
    Map<String, JsonNode> admins = byName(list(alice, "/api/groups?q=directory-admins", Duration.ofSeconds(5)));
    assertThat(admins.get("directory-admins").get("requestable").asBoolean()).isFalse();

    searches.set(0);
    entries.set(0);
    JsonNode mine = list(alice, "/api/groups/mine", Duration.ofSeconds(10));
    assertThat(mine.get("groups").size()).isEqualTo(100);
    assertThat(entries.get()).as("entries read for my groups").isLessThanOrEqualTo(2 * 100 + 1 + 10);
  }
}
