package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.unboundid.ldap.sdk.controls.SimplePagedResultsControl;
import com.winllc.dsp.ldap.LdapDirectory;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * MET-07, MET-04, MET-05: one widget's data can't fail a dashboard, identical widgets are computed
 * once, and evaluations that need the same result at the same time share one scan.
 */
class MetricsEngineTest extends ApiTestSupport {
  @Autowired LdapDirectory directory;

  static Map<String, Object> widget(String id, String kind, Object... extra) {
    Map<String, Object> w = new HashMap<>(Map.of("id", id, "title", id, "definitionId", "def-staff", "kind", kind, "chart", "table"));
    for (int i = 0; i < extra.length; i += 2) w.put((String) extra[i], extra[i + 1]);
    return w;
  }

  JsonNode evaluate(Client c, Object... widgets) throws Exception {
    return awaitResult(c, c.post("/api/metrics/evaluate", Map.of("widgets", List.of(widgets), "refresh", true)));
  }

  @Test
  void aNumericRangePastLongMaxRendersAndTheOtherWidgetsToo() throws Exception {
    // As Active Directory's accountExpires: 0, and "never".
    directory.modify(ALICE, List.of(new Modification(ModificationType.REPLACE, "acmeBadgeNumber", "0")));
    directory.modify("uid=carol,ou=people," + B, List.of(new Modification(ModificationType.REPLACE, "acmeBadgeNumber", "9223372036854775807")));
    JsonNode r = evaluate(login("admin"), widget("badges", "numeric", "attribute", "acmeBadgeNumber"), widget("count", "count"));
    JsonNode badges = r.get("badges").get("result");
    assertThat(badges.get("rows")).hasSize(10);
    assertThat(badges.get("stats").get("count").asLong()).isEqualTo(2);
    assertThat(r.get("count").get("result").get("total").asLong()).isEqualTo(8);
  }

  /** MET-17: a configuration change (here the schema's) starts new cache keys; numbers aren't kept for a minute after it. */
  @Test
  void aConfigurationChangeIsNotAnsweredFromTheCache() throws Exception {
    Client admin = login("admin");
    // A filter no other test uses, so that no other test's result is cached under it.
    Object chart = widget("met17", "count", "filter", "(description=met17*)");
    java.util.function.Function<Client, Long> count = c -> {
      try {
        JsonNode r = awaitResult(c, c.post("/api/metrics/evaluate", Map.of("widgets", List.of(chart))));
        return r.get("met17").get("result").get("total").asLong();
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    };
    try {
      assertThat(count.apply(admin)).isZero();
      directory.modify(ALICE, List.of(new Modification(ModificationType.REPLACE, "description", "met17 marker")));
      // A change of the directory's data: answered from the cache, as designed (60 s here).
      assertThat(count.apply(admin)).isZero();
      // A change of the configuration: computed again, not answered from the cache.
      assertThat(status(admin.put("/api/admin/schema/attribute-types", Map.of("definition", Map.of("oid", "1.3.6.1.4.1.99999.17.1",
          "names", List.of("met17Marker"), "singleValue", true, "noUserModification", false, "desc", "MET-17 test"))))).isEqualTo(200);
      assertThat(count.apply(admin)).isEqualTo(1);
    } finally {
      admin.del("/api/admin/schema/attribute-types/1.3.6.1.4.1.99999.17.1");
      directory.modify(ALICE, List.of(new Modification(ModificationType.DELETE, "description")));
    }
  }

  @Test
  void identicalWidgetsShareOneResult() throws Exception {
    JsonNode r = evaluate(login("admin"), widget("a", "distribution", "attribute", "departmentNumber"),
        widget("b", "distribution", "attribute", "departmentNumber", "chart", "bar", "title", "Same, drawn as bars"));
    assertThat(r.get("a").get("result")).isEqualTo(r.get("b").get("result"));
    assertThat(r.get("a").get("result").get("rows").size()).isPositive();
  }

  /**
   * MET-17: a directory's schema read for the first time (into an empty cache) is not a change, so
   * results computed before it stay valid; reading it again on request is one.
   */
  @Test
  void aFirstSchemaReadIsNotAConfigurationChange(@Autowired com.winllc.dsp.store.ConfigStore store,
      @Autowired com.winllc.dsp.schema.SchemaService schema) {
    store.update(d -> {
      d.schemaCache = null;
      return null;
    });
    long before = store.generation();
    assertThat(schema.serverSchema()).isNotNull();
    assertThat(store.snapshot().schemaCache).isNotNull();
    assertThat(store.generation()).isEqualTo(before);
    schema.refresh();
    assertThat(store.generation()).isEqualTo(before + 1);
  }

  /** B-6 (MET-05): two people recounting the same chart while the directory is slow cause one scan. */
  @Test
  void concurrentRecountsOfTheSameChartShareOneScan() throws Exception {
    AtomicInteger scans = new AtomicInteger();
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(InMemoryInterceptedSearchRequest request) {
        if (request.getRequest().getControl(SimplePagedResultsControl.PAGED_RESULTS_OID) == null) return;
        scans.incrementAndGet();
        try {
          Thread.sleep(1_500);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    });
    Client admin = login("admin");
    Client alice = login("alice");
    ExecutorService two = Executors.newFixedThreadPool(2);
    try {
      Object chart = widget("dept", "distribution", "attribute", "departmentNumber");
      Future<JsonNode> first = two.submit(() -> evaluate(admin, chart));
      Thread.sleep(300);
      Future<JsonNode> second = two.submit(() -> evaluate(alice, chart));
      JsonNode a = first.get(30, TimeUnit.SECONDS);
      JsonNode b = second.get(30, TimeUnit.SECONDS);
      System.out.printf("MetricsEngineTest: two concurrent recounts made %d scans%n", scans.get());
      assertThat(a.get("dept").get("result").get("rows")).isEqualTo(b.get("dept").get("result").get("rows"));
      assertThat(scans.get()).isEqualTo(1);
    } finally {
      two.shutdownNow();
    }
    // Once it is done, a recount scans again.
    evaluate(admin, widget("dept", "distribution", "attribute", "departmentNumber"));
    assertThat(scans.get()).isEqualTo(2);
  }
  /** MET-16: once every widget of a scan has failed, the scan stops instead of reading the rest for none. */
  @Test
  void aScanStopsOnceEveryWidgetHasFailed() throws Exception {
    // 1,500 more people (3 pages of 500), each with a value the widget's pattern can't match in time.
    for (int i = 0; i < 1500; i++) {
      directory.add("uid=bulk" + i + ",ou=people," + B, Map.of("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"),
          "uid", List.of("bulk" + i), "cn", List.of("Bulk " + i), "sn", List.of("Bulk"), "description", List.of("a".repeat(44))));
    }
    AtomicInteger sent = new AtomicInteger();
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processSearchEntry(com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchEntry entry) {
        if (entry.getRequest().getControl(SimplePagedResultsControl.PAGED_RESULTS_OID) != null) sent.incrementAndGet();
      }
    });
    JsonNode r = evaluate(login("admin"), widget("slow", "distribution", "attribute", "description", "transform", "regex", "transformArg", "(.*a){12}x"));
    System.out.printf("MetricsEngineTest: a failed widget's scan sent %d entries%n", sent.get());
    assertThat(r.get("slow").get("result")).as(r.toString()).isNull();
    assertThat(r.get("slow").get("error").asString()).isNotBlank();
    // Before: every one of the 1,508 people was read for a widget that had already failed.
    assertThat(sent.get()).isLessThanOrEqualTo(1000);
  }
  /** MET-10: the sizes kept to show a scan's progress are bounded, however many filters widgets use. */
  @Test
  void theSizesKeptForProgressAreBounded(@Autowired com.winllc.dsp.service.DataSources sources, @Autowired com.winllc.dsp.service.EntryService entries)
      throws Exception {
    var def = store.snapshot().definitions.stream().filter(d -> d.id().equals("def-staff")).findFirst().orElseThrow();
    var form = entries.form(def);
    var field = com.winllc.dsp.service.DataSources.class.getDeclaredField("sizes");
    field.setAccessible(true);
    Map<?, ?> sizes = (Map<?, ?>) field.get(sources);
    int max = 1000; // DataSources.MAX_SIZES
    for (int i = 0; i <= max + 50; i++) {
      var filter = com.unboundid.ldap.sdk.Filter.createEqualityFilter("uid", "nobody-" + i);
      sources.scan(new com.winllc.dsp.service.DataSources.Source(def, form, filter, null), List.of("uid"), 10, e -> {});
    }
    // Before: one for every filter, for as long as the server ran.
    assertThat(sizes.size()).isEqualTo(max);
  }
}
