package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.DirectoryDefinition;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Charts and analyses over sources larger than the scan limit (METRICS_MAX_ENTRIES, 5 here).
 *
 * <p>P2-JOB-06: one entry more than the limit was analysed where the source has no base entry to
 * skip, so counts and the "Only the first N" warning disagreed at the limit.
 *
 * <p>P2-JOB-04: a comparison called a key "missing from a source" when it was merely not among the
 * entries read of a source larger than the limit.
 */
@TestPropertySource(properties = "portal.metrics.max-entries=5")
class ScanLimitTest extends ApiTestSupport {
  @Autowired LdapDirectory directory;

  private int people;

  /** A one-level definition over a new unit holding one person per uid; the directory returns them in this order. */
  private void source(String id, String name, String... uids) {
    String unit = "ou=" + id + "," + B;
    directory.add(unit, Map.of("objectClass", List.of("top", "organizationalUnit"), "ou", List.of(id)));
    for (String uid : uids) person(unit, uid);
    store.update(d -> {
      DirectoryDefinition staff = d.definitions.stream().filter(x -> x.id().equals("def-staff")).findFirst().orElseThrow();
      d.definitions.add(new DirectoryDefinition("def-" + id, name, id, null, staff.formId(), unit, "one",
          "(objectClass=inetOrgPerson)", "readonly", false, staff.listAttributes(), staff.searchAttributes(), staff.titleAttribute(),
          List.of(), staff.selfMatch(), null, staff.createdAt(), staff.updatedAt()));
      return null;
    });
  }

  private void person(String unit, String uid) {
    // The embedded directory returns a unit's entries by name: numbered, so that they come in the order they were added.
    String cn = String.format("%04d %s", ++people, uid);
    Map<String, List<String>> a = new LinkedHashMap<>();
    a.put("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"));
    a.put("uid", List.of(uid));
    a.put("cn", List.of(cn));
    a.put("sn", List.of(uid));
    directory.add("cn=" + cn + "," + unit, a);
  }

  private JsonNode count(Client admin, String definitionId) throws Exception {
    MvcResult r = admin.post("/api/metrics/evaluate", Map.of("widgets", List.of(MetricsTest.widget("n", definitionId, "count")), "refresh", true));
    return awaitResult(admin, r).get("n").get("result");
  }

  private static Map<String, Object> comparison(String... definitionIds) {
    List<Map<String, Object>> sources = new ArrayList<>();
    for (String id : definitionIds) sources.add(Map.of("definitionId", id, "keyAttribute", "uid"));
    return Map.of("name", "Limit", "type", "compare", "sources", sources, "compare", Map.of("attributes", List.of(), "ignoreCase", true));
  }

  @Test
  void aSourceJustOverTheLimitIsCutAtTheLimit() throws Exception {
    // Six people in a one-level definition: one more than the limit, and no base entry among the results.
    source("six", "Six", "a1", "a2", "a3", "a4", "a5", "a6");
    Client admin = login("admin");
    JsonNode six = count(admin, "def-six");
    // Before: total 6 (every entry was counted) beside "Only the first 5 entries were analysed".
    assertThat(six.get("total").asLong()).as(six.toString()).isEqualTo(5);
    assertThat(six.get("truncated").asBoolean()).isTrue();
    assertThat(six.get("warnings").get(0).asString()).isEqualTo("Only the first 5 entries were analysed");

    person("ou=six," + B, "a7");
    JsonNode seven = count(admin, "def-six");
    assertThat(seven.get("total").asLong()).as(seven.toString()).isEqualTo(5);
    assertThat(seven.get("truncated").asBoolean()).isTrue();

    // A source of exactly the limit is read completely, and says so.
    source("five", "Five", "b1", "b2", "b3", "b4", "b5");
    JsonNode five = count(admin, "def-five");
    assertThat(five.get("total").asLong()).isEqualTo(5);
    assertThat(five.get("truncated").asBoolean()).as(five.toString()).isFalse();
  }

  @Test
  void aQualityAnalysisCountsItsFindingsOverTheEntriesItReports() throws Exception {
    source("six", "Six", "a1", "a2", "a3", "a4", "a5", "a6");
    Client admin = login("admin");
    // Nobody has a mail address: one finding per entry analysed.
    Map<String, Object> analysis = Map.of("name", "Mail", "type", "quality",
        "sources", List.of(Map.of("definitionId", "def-six")),
        "quality", Map.of("formRules", false, "rules", List.of(Map.of("id", "r-mail", "attribute", "mail", "type", "required", "severity", "error"))));
    MvcResult r = admin.post("/api/admin/analysis/run", analysis);
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(202);
    JsonNode result = awaitResult(admin, r);
    JsonNode summary = result.get("quality").get("summary");
    assertThat(summary.get("entries").asLong()).as(summary.toString()).isEqualTo(5);
    // Before: 6 entries with issues of 5 entries, and a clean share of -20%.
    assertThat(summary.get("entriesWithIssues").asLong()).isEqualTo(5);
    assertThat(summary.get("issues").asLong()).isEqualTo(5);
    assertThat(summary.get("cleanShare").asDouble()).isEqualTo(0.0);
    assertThat(result.get("warnings").toString()).contains("Only the first 5 entries of");
  }

  @Test
  void aKeyBeyondTheScanLimitIsNotReportedAsMissing() throws Exception {
    // The same eight people in two sources: nobody is missing anywhere.
    String[] uids = {"p1", "p2", "p3", "p4", "p5", "p6", "p7", "p8"};
    source("here", "Here", uids);
    source("there", "There", uids[7], uids[6], uids[5], uids[4], uids[3], uids[2], uids[1], uids[0]);
    Client admin = login("admin");
    MvcResult r = admin.post("/api/admin/analysis/run", comparison("def-here", "def-there"));
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(202);
    JsonNode result = awaitResult(admin, r);
    String job = body(r).get("job").get("id").asString();
    JsonNode c = result.get("compare");
    JsonNode summary = c.get("summary");
    assertThat(c.get("sources").get(0).get("truncated").asBoolean()).isTrue();
    assertThat(c.get("sources").get(1).get("truncated").asBoolean()).isTrue();
    assertThat(c.get("sources").get(0).get("entries").asLong()).isEqualTo(5);

    // Before: every key read from one source and not among the five read of the other was a finding
    // "missing from a source" (up to 5 per source), with no warning in the result.
    assertThat(summary.get("partial").asLong()).as(summary.toString()).isZero();
    assertThat(summary.get("onlyIn").toString()).isEqualTo("[0,0]");
    // Here returns p1 to p5, There p8 to p4: p4 and p5 were read from both.
    assertThat(summary.get("keys").asLong()).isEqualTo(8);
    assertThat(summary.get("inAll").asLong()).isEqualTo(2);
    assertThat(summary.get("identical").asLong()).isEqualTo(2);
    assertThat(summary.get("unchecked").asLong()).isEqualTo(6);
    JsonNode page = body(admin.get("/api/admin/analysis/results/" + job + "/findings?pageSize=500"));
    assertThat(page.get("items")).isEmpty();
    assertThat(c.get("rowCount").asLong()).isZero();

    List<String> warnings = new ArrayList<>();
    result.get("warnings").forEach(w -> warnings.add(w.asString()));
    assertThat(warnings).anyMatch(w -> w.startsWith("Only the first 5 entries of Here were read (the scan limit)"))
        .anyMatch(w -> w.startsWith("Only the first 5 entries of There were read (the scan limit)"));
    assertThat(warnings).contains("6 keys were not checked against every source, and are not listed");

    String csv = admin.get("/api/admin/analysis/results/" + job + "/findings.csv").getResponse()
        .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    assertThat(csv).doesNotContain("Missing from a source");
  }

  @Test
  void aKeyMissingFromASourceThatWasReadCompletelyIsStillAFinding() throws Exception {
    // "zed" is in the first source, not in the second (both small, read completely), and the third is larger than the limit.
    source("first", "First", "p1", "p2", "zed");
    source("second", "Second", "p1", "p2");
    source("third", "Third", "p1", "p2", "p3", "p4", "p5", "p6", "p7", "p8");
    Client admin = login("admin");
    MvcResult r = admin.post("/api/admin/analysis/run", comparison("def-first", "def-second", "def-third"));
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(202);
    JsonNode result = awaitResult(admin, r);
    String job = body(r).get("job").get("id").asString();
    JsonNode summary = result.get("compare").get("summary");

    Map<String, JsonNode> rows = AnalysisTest.byKey(body(admin.get("/api/admin/analysis/results/" + job + "/findings?pageSize=500")).get("items"));
    // zed: there, missing, and not known for the source that was cut short.
    JsonNode zed = rows.get("zed");
    assertThat(zed).as(rows.keySet().toString()).isNotNull();
    assertThat(zed.get("status").asString()).isEqualTo("missing");
    assertThat(zed.get("present").get(0).asBoolean()).isTrue();
    assertThat(zed.get("present").get(1).asBoolean()).isFalse();
    // Not found among the entries read of the third: false, with that source marked as cut short
    // (a replica on an earlier release reads these rows too, and cannot read "not known" here).
    assertThat(zed.get("present").get(2).isBoolean()).as(zed.toString()).isTrue();
    assertThat(zed.get("present").get(2).asBoolean()).isFalse();
    assertThat(result.get("compare").get("sources").get(1).get("truncated").asBoolean()).isFalse();
    assertThat(result.get("compare").get("sources").get(2).get("truncated").asBoolean()).isTrue();
    // Not "only in the first": the third source could hold it beyond its limit.
    assertThat(summary.get("onlyIn").get(0).asLong()).as(summary.toString()).isZero();
    // The people of the third source that the two small ones lack are missing from sources read completely.
    rows.forEach((key, row) -> {
      assertThat(row.get("status").asString()).isEqualTo("missing");
      if (!key.equals("zed")) assertThat(row.get("present").get(2).asBoolean()).as(key).isTrue();
    });
    assertThat(summary.get("partial").asLong()).isEqualTo(rows.size());

    String csv = admin.get("/api/admin/analysis/results/" + job + "/findings.csv").getResponse()
        .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    String zedLine = csv.lines().filter(l -> l.startsWith("zed,")).findFirst().orElseThrow();
    assertThat(zedLine).startsWith("zed,Missing from a source,yes,no,not checked,");
  }

  @Test
  void theStoredSummaryOfASavedComparisonSaysWhatWasNotChecked() throws Exception {
    String[] uids = {"p1", "p2", "p3", "p4", "p5", "p6", "p7", "p8"};
    source("here", "Here", uids);
    source("there", "There", uids[7], uids[6], uids[5], uids[4], uids[3], uids[2], uids[1], uids[0]);
    Client admin = login("admin");
    MvcResult saved = admin.post("/api/admin/analysis", comparison("def-here", "def-there"));
    assertThat(status(saved)).as(saved.getResponse().getContentAsString()).isIn(200, 201);
    String id = body(saved).get("id").asString();
    JsonNode result = awaitResult(admin, admin.post("/api/admin/analysis/" + id + "/run", null));
    assertThat(result.get("compare").get("summary").get("unchecked").asLong()).isEqualTo(6);
    String stored = "";
    for (JsonNode a : body(admin.get("/api/admin/analysis"))) {
      if (a.get("id").asString().equals(id)) stored = a.get("lastRun").get("summary").asString();
    }
    // Before: "8 keys: 4 identical, 0 different, 4 missing from a source".
    assertThat(stored).isEqualTo("8 keys: 2 identical, 0 different, 0 missing from a source, 6 not checked (a source is larger than the scan limit)");
  }
}
