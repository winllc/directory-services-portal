package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.DirectoryDefinition;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Batch F (3.3): analyses keep what their findings need, not every value they read (ANA-01,
 * ANA-02), and finished runs don't pile up in memory (JOB-02): a saved analysis's run keeps its
 * summary (the findings are in the stored result), and a new unsaved run replaces the user's
 * earlier one. The findings themselves are the same as before.
 */
class AnalysisMemoryTest extends ApiTestSupport {
  static final String GROUPS = "ou=groups," + B;
  static final String GHOST = "uid=ghost,ou=people," + B;
  static final String PHANTOM = "uid=phantom,ou=people," + B;

  @Autowired LdapDirectory directory;

  private void group(String cn, String... members) {
    Map<String, List<String>> a = new LinkedHashMap<>();
    a.put("objectClass", List.of("top", "groupOfNames"));
    a.put("cn", List.of(cn));
    a.put("member", List.of(members));
    directory.add("cn=" + cn + "," + GROUPS, a);
  }

  private static Map<String, Object> membersExist() {
    return Map.of("name", "Members exist", "type", "quality", "sources", List.of(Map.of("definitionId", "def-groups")),
        "quality", Map.of("rules", List.of(Map.of("id", "r-members", "attribute", "member", "type", "dnExists"))));
  }

  private static long violations(JsonNode quality, String rule) {
    for (JsonNode r : quality.get("rules")) if (r.get("id").asString().equals(rule)) return r.get("violations").asLong();
    throw new AssertionError("no rule " + rule);
  }

  @Test
  void everyEntryReferringToAMissingEntryIsNamed() throws Exception {
    // Two groups refer to the same missing entry; one also to another. A reference written in
    // another case and spacing still finds its entry.
    group("drift-a", ALICE, GHOST);
    group("drift-b", "UID=Alice, OU=People, DC=example, DC=com", GHOST, PHANTOM);
    Client admin = login("admin");
    MvcResult r = admin.post("/api/admin/analysis/run", membersExist());
    JsonNode q = awaitResult(admin, r).get("quality");
    assertThat(violations(q, "r-members")).isEqualTo(3);
    String job = body(r).get("job").get("id").asString();
    JsonNode items = body(admin.get("/api/admin/analysis/results/" + job + "/findings?rule=r-members&pageSize=500")).get("items");
    List<String> found = new ArrayList<>();
    items.forEach(i -> found.add(i.get("dn").asString() + " | " + i.get("values").get(0).asString() + " | " + i.get("message").asString()));
    assertThat(found).containsExactlyInAnyOrder(
        "cn=drift-a," + GROUPS + " | " + GHOST + " | \"" + GHOST + "\" does not exist",
        "cn=drift-b," + GROUPS + " | " + GHOST + " | \"" + GHOST + "\" does not exist",
        "cn=drift-b," + GROUPS + " | " + PHANTOM + " | \"" + PHANTOM + "\" does not exist");
    items.forEach(i -> assertThat(i.get("title").asString()).startsWith("drift-"));
    assertThat(q.get("summary").get("entriesWithIssues").asLong()).isEqualTo(2);
  }

  /** Two copies of a few people, to compare: "left" and "right". */
  private void sides(Map<String, List<List<String>>> mailByUid) {
    for (String side : List.of("left", "right")) {
      String ou = "ou=" + side + "," + B;
      directory.add(ou, Map.of("objectClass", List.of("top", "organizationalUnit"), "ou", List.of(side)));
      int s = side.equals("left") ? 0 : 1;
      for (Map.Entry<String, List<List<String>>> p : mailByUid.entrySet()) {
        Map<String, List<String>> a = new LinkedHashMap<>();
        a.put("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"));
        a.put("uid", List.of(p.getKey()));
        a.put("cn", List.of(p.getKey()));
        a.put("sn", List.of(p.getKey()));
        a.put("mail", p.getValue().get(s));
        directory.add("uid=" + p.getKey() + "," + ou, a);
      }
    }
    store.update(d -> {
      DirectoryDefinition staff = d.definitions.stream().filter(x -> x.id().equals("def-staff")).findFirst().orElseThrow();
      for (String side : List.of("left", "right")) {
        d.definitions.add(new DirectoryDefinition("def-" + side, side, side, null, staff.formId(), "ou=" + side + "," + B, "one",
            "(objectClass=inetOrgPerson)", "readonly", false, staff.listAttributes(), staff.searchAttributes(), staff.titleAttribute(),
            List.of(), staff.selfMatch(), null, staff.createdAt(), staff.updatedAt()));
      }
      return null;
    });
  }

  private static List<String> mails(String prefix, int n) {
    List<String> out = new ArrayList<>();
    for (int i = 1; i <= n; i++) out.add(prefix + i + "@example.com");
    return out;
  }

  @Test
  void aComparisonSeesADifferenceBeyondTheValuesItShows() throws Exception {
    List<String> many = mails("m", 15);
    List<String> lastDiffers = new ArrayList<>(many.subList(0, 14));
    lastDiffers.add("other@example.com");
    Map<String, List<List<String>>> people = new LinkedHashMap<>();
    people.put("many", List.of(many, lastDiffers));
    people.put("same", List.of(many, many));
    people.put("order", List.of(List.of("a@example.com", "b@example.com"), List.of("b@example.com", "a@example.com")));
    people.put("case", List.of(List.of("Case@Example.com"), List.of("case@example.com")));
    people.put("text", List.of(List.of("x@example.com"), List.of("y@example.com")));
    sides(people);

    Map<String, Object> options = new HashMap<>();
    options.put("attributes", List.of(Map.of("label", "E-mail", "attributes", List.of("mail"))));
    options.put("ignoreCase", true);
    options.put("ignoreOrder", true);
    Map<String, Object> analysis = Map.of("name", "Left vs right", "type", "compare",
        "sources", List.of(Map.of("definitionId", "def-left", "keyAttribute", "uid"), Map.of("definitionId", "def-right", "keyAttribute", "uid")),
        "compare", options);
    Client admin = login("admin");
    MvcResult r = admin.post("/api/admin/analysis/run", analysis);
    JsonNode c = awaitResult(admin, r).get("compare");
    assertThat(c.get("summary").get("keys").asLong()).isEqualTo(5);
    assertThat(c.get("summary").get("identical").asLong()).isEqualTo(3);
    assertThat(c.get("summary").get("different").asLong()).isEqualTo(2);

    String job = body(r).get("job").get("id").asString();
    JsonNode rows = body(admin.get("/api/admin/analysis/results/" + job + "/findings?pageSize=500")).get("items");
    Map<String, JsonNode> byKey = new HashMap<>();
    rows.forEach(row -> byKey.put(row.get("key").asString(), row));
    assertThat(byKey).containsOnlyKeys("many", "text");
    // The 15th value differs; each side shows its first ten, and how many more it has.
    JsonNode values = byKey.get("many").get("differences").get(0).get("values");
    for (JsonNode side : values) {
      assertThat(side).hasSize(11);
      assertThat(side.get(0).asString()).isEqualTo("m1@example.com");
      assertThat(side.get(10).asString()).isEqualTo("… 5 more");
    }
    assertThat(byKey.get("text").get("differences").get(0).get("values").get(1).get(0).asString()).isEqualTo("y@example.com");
  }

  @Test
  void aSavedRunsJobKeepsItsSummaryAndItsFindingsComeFromTheStoredResult() throws Exception {
    group("drift", ALICE, GHOST);
    Client admin = login("admin");
    String id = body(admin.post("/api/admin/analysis", membersExist())).get("id").asString();

    MvcResult first = admin.post("/api/admin/analysis/" + id + "/run", null);
    JsonNode q = awaitResult(admin, first).get("quality");
    String firstJob = body(first).get("job").get("id").asString();
    JsonNode page = body(admin.get("/api/admin/analysis/results/" + firstJob + "/findings"));
    assertThat(page.get("total").asLong()).isEqualTo(q.get("summary").get("issues").asLong()).isEqualTo(1);
    assertThat(page.get("items").get(0).get("dn").asString()).isEqualTo("cn=drift," + GROUPS);

    // A later run replaces the stored findings: the first run's are no longer anywhere, and it
    // says so instead of showing the later run's as its own.
    MvcResult second = admin.post("/api/admin/analysis/" + id + "/run", null);
    awaitResult(admin, second);
    MvcResult gone = admin.get("/api/admin/analysis/results/" + firstJob + "/findings");
    assertThat(status(gone)).isEqualTo(404);
    assertThat(gone.getResponse().getContentAsString()).contains("replaced by a later run");
    String secondJob = body(second).get("job").get("id").asString();
    assertThat(body(admin.get("/api/admin/analysis/results/" + secondJob + "/findings")).get("total").asLong()).isEqualTo(1);
    assertThat(body(admin.get("/api/admin/analysis/" + id + "/findings")).get("total").asLong()).isEqualTo(1);
  }

  @Test
  void aNewUnsavedRunReplacesTheUsersEarlierOne() throws Exception {
    group("drift", ALICE, GHOST);
    Client admin = login("admin");
    MvcResult first = admin.post("/api/admin/analysis/run", membersExist());
    awaitResult(admin, first);
    String firstJob = body(first).get("job").get("id").asString();
    assertThat(body(admin.get("/api/admin/analysis/results/" + firstJob + "/findings")).get("total").asLong()).isEqualTo(1);

    MvcResult second = admin.post("/api/admin/analysis/run", membersExist());
    awaitResult(admin, second);
    String secondJob = body(second).get("job").get("id").asString();
    List<String> listed = new ArrayList<>();
    body(admin.get("/api/jobs")).forEach(j -> listed.add(j.get("id").asString()));
    assertThat(listed).contains(secondJob).doesNotContain(firstJob);
    assertThat(status(admin.get("/api/jobs/" + firstJob + "/result"))).isEqualTo(404);
    assertThat(status(admin.get("/api/admin/analysis/results/" + firstJob + "/findings"))).isEqualTo(404);
    assertThat(body(admin.get("/api/admin/analysis/results/" + secondJob + "/findings")).get("total").asLong()).isEqualTo(1);
  }
}
