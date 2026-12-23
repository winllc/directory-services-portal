package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.winllc.dsp.ldap.LdapDirectory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * P2-JOB-01, P2-JOB-02: through the API, with 2 MB for one request's charts. A chart that needs
 * more than its share fails with a message while the others finish; charts that differ only in how
 * the result is cut share what they keep; and one entry with many values of both attributes of a
 * split breakdown is counted without a cell for every combination.
 */
@TestPropertySource(properties = "portal.metrics.job-memory-mb=2")
class MetricsMemoryTest extends ApiTestSupport {
  @Autowired LdapDirectory directory;

  static Map<String, Object> widget(String id, String definition, String kind, Object... extra) {
    Map<String, Object> w = new HashMap<>(Map.of("id", id, "title", id, "definitionId", definition, "kind", kind, "chart", "table"));
    for (int i = 0; i < extra.length; i += 2) w.put((String) extra[i], extra[i + 1]);
    return w;
  }

  JsonNode evaluate(Client c, List<Object> widgets) throws Exception {
    return awaitResult(c, c.post("/api/metrics/evaluate", Map.of("widgets", widgets, "refresh", true)));
  }

  /** 6,000 more people: a breakdown by uid or by cn keeps about 1.3 MB, so one fits in 2 MB and two don't. */
  void manyPeople() {
    for (int i = 0; i < 6000; i++) {
      directory.add("uid=bulk" + i + ",ou=people," + B, Map.of("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"),
          "uid", List.of("bulk" + i), "cn", List.of("Bulk " + i), "sn", List.of("Bulk")));
    }
  }

  @Test
  void chartsThatDifferOnlyInHowTheyAreCutShareWhatTheyKeep() throws Exception {
    manyPeople();
    Client admin = login("admin");
    List<Object> widgets = new ArrayList<>();
    for (int i = 1; i <= 46; i++) widgets.add(widget("top" + i, "def-staff", "distribution", "attribute", "uid", "limit", i));
    widgets.add(widget("byLabel", "def-staff", "distribution", "attribute", "uid", "limit", 3, "sort", "label"));
    widgets.add(widget("withoutMissing", "def-staff", "distribution", "attribute", "uid", "includeMissing", false));
    assertThat(widgets).hasSize(48);
    JsonNode all = evaluate(admin, widgets);
    // Before: 48 accumulations of 1.3 MB each. Now one, within the 2 MB, and each chart cut its own way.
    for (int i = 1; i <= 46; i++) {
      JsonNode r = all.get("top" + i);
      assertThat(r.get("result")).as("top" + i + ": " + r).isNotNull();
      assertThat(r.get("result").get("rows")).as("top" + i).hasSize(i + 1); // and "Other"
      assertThat(r.get("result").get("distinctValues").asInt()).isEqualTo(6008);
    }
    assertThat(all.get("byLabel").get("result").get("rows").get(0).get("label").asString()).isEqualTo("admin");
    // The same numbers as the chart computed alone.
    JsonNode alone = evaluate(admin, List.of(widget("alone", "def-staff", "distribution", "attribute", "uid", "limit", 7)));
    assertThat(alone.get("alone").get("result").get("rows")).isEqualTo(all.get("top7").get("result").get("rows"));
  }

  @Test
  void aChartPastTheRequestsMemoryFailsAndTheOthersFinish() throws Exception {
    manyPeople();
    Client admin = login("admin");
    JsonNode r = evaluate(admin, List.of(
        widget("count", "def-staff", "count"),
        widget("byUid", "def-staff", "distribution", "attribute", "uid"),
        widget("byName", "def-staff", "distribution", "attribute", "cn"),
        widget("bySurname", "def-staff", "distribution", "attribute", "sn")));
    assertThat(r.get("count").get("result").get("total").asLong()).isEqualTo(6008);
    assertThat(r.get("bySurname").get("result")).as(r.get("bySurname").toString()).isNotNull();
    // Two breakdowns of 6,008 distinct values don't fit together: the one that asks last fails, the other finishes.
    List<JsonNode> big = List.of(r.get("byUid"), r.get("byName"));
    assertThat(big.stream().filter(x -> x.get("result") != null).count()).as(r.toString()).isEqualTo(1);
    JsonNode failed = big.stream().filter(x -> x.get("result") == null).findFirst().orElseThrow();
    assertThat(failed.get("error").asString()).contains("more distinct values than one request may keep in memory");
    // Alone, each fits.
    JsonNode alone = evaluate(admin, List.of(widget("byName", "def-staff", "distribution", "attribute", "cn")));
    assertThat(alone.get("byName").get("result").get("distinctValues").asInt()).isEqualTo(6008);
  }

  /** P2-JOB-01: 1,500 members split by 1,500 members were 2.25 million cells (about 140 MB); now well within 2 MB. */
  @Test
  void aLargeGroupSplitByItsOwnMembersIsCountedWithinTheMemory() throws Exception {
    List<String> members = new ArrayList<>();
    for (int i = 0; i < 1500; i++) members.add("uid=m" + i + ",ou=people," + B);
    directory.modify("cn=engineering,ou=groups," + B, List.of(new Modification(ModificationType.ADD, "member", members.toArray(String[]::new))));
    Client erin = login("erin");
    JsonNode r = evaluate(erin, List.of(
        widget("pairs", "def-groups", "distribution", "attribute", "member", "splitBy", "member"),
        widget("count", "def-groups", "count")));
    JsonNode pairs = r.get("pairs").get("result");
    assertThat(pairs).as(r.toString()).isNotNull();
    assertThat(pairs.get("warnings").toString()).contains("1 entry has more than 10000 combinations of values");
    assertThat(pairs.get("series").toString()).contains("\"other\":true");
    assertThat(r.get("count").get("result").get("total").asLong()).isPositive();
  }
}
