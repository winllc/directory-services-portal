package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.winllc.dsp.analysis.AnalysisResultStore;
import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.FormDefinition;
import com.winllc.dsp.model.FormField;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Batch P2-D (R2-3.4). P2-JOB-07, P2-CLU-07: an analysis deleted while it ran got its result
 * stored afterwards, under an id nothing lists, for good. P2-JOB-08: a check whose pattern is slow
 * on every value ran for 50 ms times all values, with nothing to stop it.
 */
@TestPropertySource(properties = "portal.metrics.analysis-pattern-seconds=1")
class AnalysisRunsTest extends ApiTestSupport {
  @Autowired AnalysisResultStore results;
  @Autowired LdapDirectory directory;

  @AfterEach
  void release() {
    embedded.intercept(null);
  }

  /** Holds the first search under {@code baseDn} that asks for {@code attribute} (the analysis's scan) until released. */
  private final class Gate {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);

    Gate(String baseDn, String attribute) {
      AtomicBoolean once = new AtomicBoolean();
      embedded.intercept(new InMemoryOperationInterceptor() {
        @Override
        public void processSearchRequest(InMemoryInterceptedSearchRequest request) {
          var search = request.getRequest();
          if (!Dns.equal(search.getBaseDN(), baseDn) || search.getAttributeList().stream().noneMatch(attribute::equalsIgnoreCase)) return;
          if (!once.compareAndSet(false, true)) return;
          entered.countDown();
          try {
            release.await(20, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
      });
    }
  }

  private String groupsBase() {
    return store.snapshot().definitions.stream().filter(d -> d.id().equals("def-groups")).findFirst().orElseThrow().baseDn();
  }

  private String savedAnalysis(Client admin) throws Exception {
    Map<String, Object> body = Map.of("name", "Groups have owners", "type", "quality", "sources", List.of(Map.of("definitionId", "def-groups")),
        "quality", Map.of("rules", List.of(Map.of("attribute", "owner", "type", "required"))));
    MvcResult created = admin.post("/api/admin/analysis", body);
    assertThat(status(created)).isEqualTo(201);
    return body(created).get("id").asString();
  }

  /** The job once it has ended, however it ended. */
  private JsonNode ended(Client c, String jobId) throws Exception {
    for (int i = 0; i < 400; i++) {
      JsonNode job = body(c.get("/api/jobs/" + jobId));
      if (List.of("succeeded", "failed", "cancelled").contains(job.get("status").asString())) return job;
      Thread.sleep(50);
    }
    throw new AssertionError("the job did not end");
  }

  @Test
  void deletingAnAnalysisStopsItsRunAndKeepsNoResult() throws Exception {
    Client admin = login("admin");
    String id = savedAnalysis(admin);
    Gate gate = new Gate(groupsBase(), "owner");
    MvcResult run = admin.post("/api/admin/analysis/" + id + "/run", null);
    assertThat(status(run)).isEqualTo(202);
    String jobId = body(run).get("job").get("id").asString();
    assertThat(gate.entered.await(10, TimeUnit.SECONDS)).as("the run reads the directory").isTrue();

    assertThat(status(admin.del("/api/admin/analysis/" + id))).isEqualTo(204);
    gate.release.countDown();

    // Before: "succeeded", and the result stored again under the deleted id.
    assertThat(ended(admin, jobId).get("status").asString()).isEqualTo("cancelled");
    assertThat(results.load(id)).isNull();
    admin.del("/api/jobs/" + jobId);
  }

  @Test
  void aRunWhoseAnalysisWasDeletedElsewhereKeepsNoResult() throws Exception {
    Client admin = login("admin");
    String id = savedAnalysis(admin);
    Gate gate = new Gate(groupsBase(), "owner");
    MvcResult run = admin.post("/api/admin/analysis/" + id + "/run", null);
    assertThat(status(run)).isEqualTo(202);
    String jobId = body(run).get("job").get("id").asString();
    assertThat(gate.entered.await(10, TimeUnit.SECONDS)).as("the run reads the directory").isTrue();

    // As a replica that knows nothing of the run deletes it (one on an earlier release, say): the
    // definition, then its stored result. Nothing cancels the run.
    store.update(s -> {
      s.analyses.removeIf(a -> a.id().equals(id));
      return null;
    });
    results.delete(id);
    gate.release.countDown();

    // Before: "succeeded", and the result stored after the delete, with nothing left to remove it.
    JsonNode job = ended(admin, jobId);
    assertThat(job.get("status").asString()).isEqualTo("failed");
    assertThat(job.get("error").asString()).contains("was deleted while it ran");
    assertThat(results.load(id)).isNull();
    admin.del("/api/jobs/" + jobId);
  }

  /**
   * Found in review: once a form field's pattern had used up its time, entries were skipped whole,
   * also those without a value. They have nothing to match, but "is required" was no longer
   * reported for them, and they were not among the entries counted as not checked either.
   */
  @Test
  void aRequiredFieldIsStillReportedMissingOnceItsPatternUsedUpItsTime() throws Exception {
    store.update(d -> {
      d.forms.replaceAll(f -> !f.id().equals("form-person") ? f : withRequiredSlowTitle(f));
      return null;
    });
    // 40 values that take the pattern to its 50 ms limit use up the second it has; these sort after them.
    int slow = 40;
    for (int i = 0; i < slow; i++) person("slow" + i, "a".repeat(44));
    for (int i = 0; i < 5; i++) person("zlate" + i, null);
    Client admin = login("admin");
    Map<String, Object> draft = Map.of("name", "Forms", "type", "quality", "sources", List.of(Map.of("definitionId", "def-staff")),
        "quality", Map.of("formRules", true, "rules", List.of()));
    MvcResult run = admin.post("/api/admin/analysis/run", draft);
    JsonNode result = awaitResult(admin, run);
    String job = body(run).get("job").get("id").asString();

    List<String> warnings = new ArrayList<>();
    if (result.has("warnings")) result.get("warnings").forEach(w -> warnings.add(w.asString()));
    assertThat(warnings).as("the pattern's time was used up").anyMatch(w -> w.contains("was not checked on"));
    JsonNode late = body(admin.get("/api/admin/analysis/results/" + job + "/findings?q=zlate&pageSize=500")).get("items");
    List<String> missing = new ArrayList<>();
    for (JsonNode f : late) {
      if (f.get("ruleId").asString().endsWith(":f-title") && f.get("message").asString().contains("is required")) missing.add(f.get("dn").asString());
    }
    // Before: none of them, when the pattern's time had run out before the scan reached them.
    assertThat(missing).as(late.toString()).hasSize(5);
    for (JsonNode j : body(admin.get("/api/jobs"))) admin.del("/api/jobs/" + j.get("id").asString());
  }

  private void person(String uid, String title) {
    Map<String, List<String>> a = new LinkedHashMap<>();
    a.put("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"));
    a.put("uid", List.of(uid));
    a.put("cn", List.of("Person " + uid));
    a.put("sn", List.of("Person"));
    if (title != null) a.put("title", List.of(title));
    directory.add("uid=" + uid + ",ou=people," + B, a);
  }

  private static FormDefinition withRequiredSlowTitle(FormDefinition f) {
    List<FormField> fields = f.fields().stream().map(x -> !x.id().equals("f-title") ? x
        : new FormField(x.id(), x.attribute(), x.label(), x.helpText(), x.widget(), x.multiValued(), true, x.readOnly(), x.selfEditable(),
            x.format(), "(.*a){12}x", x.maxLength(), x.placeholder(), x.dropdown(), x.allowCustomValues(), x.section(), x.defaultValues())).toList();
    return new FormDefinition(f.id(), f.name(), f.description(), f.objectClasses(), f.rdnAttribute(), fields, f.createdAt(), f.updatedAt());
  }

  @Test
  void aCheckWhosePatternIsSlowOnEveryValueStopsAtItsTimeAndSaysSo() throws Exception {
    // Each of these takes the pattern below to its 50 ms limit: 40 of them, 2 s in all.
    int slow = 40;
    for (int i = 0; i < slow; i++) {
      Map<String, List<String>> a = new LinkedHashMap<>();
      a.put("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"));
      a.put("uid", List.of("slow" + i));
      a.put("cn", List.of("Slow " + i));
      a.put("sn", List.of("Slow"));
      a.put("title", List.of("a".repeat(44)));
      directory.add("uid=slow" + i + ",ou=people," + B, a);
    }
    Client admin = login("admin");
    Map<String, Object> draft = Map.of("name", "Titles", "type", "quality", "sources", List.of(Map.of("definitionId", "def-staff")),
        "quality", Map.of("rules", List.of(Map.of("id", "r-title", "attribute", "title", "type", "pattern", "pattern", "(.*a){12}x"))));
    long started = System.nanoTime();
    JsonNode result = awaitResult(admin, admin.post("/api/admin/analysis/run", draft));
    long millis = (System.nanoTime() - started) / 1_000_000;

    List<String> warnings = new ArrayList<>();
    if (result.has("warnings")) result.get("warnings").forEach(w -> warnings.add(w.asString()));
    // Before: no warning; every value was tried, 50 ms each.
    assertThat(warnings).as("warnings after %d ms", millis).anyMatch(w -> w.matches(".*was not checked on \\d+ entries: its pattern used up.*\\(1 s for the whole run\\).*"));
    String warning = warnings.stream().filter(w -> w.contains("was not checked on")).findFirst().orElseThrow();
    long skipped = Long.parseLong(warning.replaceAll(".*was not checked on (\\d+) entr.*", "$1"));
    assertThat(skipped).isBetween(5L, (long) slow - 5);
    // The values it did get to are findings, as before; the entries after are counted, not listed.
    JsonNode rule = result.get("quality").get("rules").get(0);
    assertThat(rule.get("violations").asLong()).isGreaterThan(0).isLessThan(slow + 8L);
    for (JsonNode j : body(admin.get("/api/jobs"))) admin.del("/api/jobs/" + j.get("id").asString());
  }
}
