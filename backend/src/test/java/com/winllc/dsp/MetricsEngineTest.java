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

  @Test
  void identicalWidgetsShareOneResult() throws Exception {
    JsonNode r = evaluate(login("admin"), widget("a", "distribution", "attribute", "departmentNumber"),
        widget("b", "distribution", "attribute", "departmentNumber", "chart", "bar", "title", "Same, drawn as bars"));
    assertThat(r.get("a").get("result")).isEqualTo(r.get("b").get("result"));
    assertThat(r.get("a").get("result").get("rows").size()).isPositive();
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
}
