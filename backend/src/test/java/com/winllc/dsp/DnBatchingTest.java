package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.DropdownSource;
import com.winllc.dsp.model.OptionItem;
import com.winllc.dsp.service.DirectoryOptions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * ENT-03 and ANA-03 (B-4): drop-down values that are DNs, and the DNs a dnExists rule checks, are
 * read many a search instead of one read each.
 */
class DnBatchingTest extends ApiTestSupport {
  static final String PEOPLE = "ou=people," + B;

  @Autowired LdapDirectory directory;
  @Autowired DirectoryOptions options;
  final AtomicInteger searches = new AtomicInteger();

  @BeforeEach
  void count() {
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(InMemoryInterceptedSearchRequest request) {
        searches.incrementAndGet();
      }
    });
  }

  void people(int n) {
    for (int i = 0; i < n; i++) {
      Map<String, List<String>> a = new LinkedHashMap<>();
      a.put("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"));
      a.put("uid", List.of("p" + i));
      a.put("cn", List.of("Person " + i));
      a.put("sn", List.of("P" + i));
      directory.add("uid=p" + i + "," + PEOPLE, a);
    }
  }

  @Test
  void dropDownValuesThatAreDnsAreLookedUpManyASearch() {
    people(600);
    DropdownSource.Ldap src = new DropdownSource.Ldap(PEOPLE, "one", "(objectClass=inetOrgPerson)", "dn", "cn", "list", null, null, null, 5, null,
        null, null, 0);
    List<String> values = new ArrayList<>();
    for (int i = 0; i < 600; i++) values.add("uid=p" + i + "," + PEOPLE);
    for (int i = 0; i < 100; i++) values.add("uid=gone" + i + "," + PEOPLE);
    values.add("cn=LT-0001,ou=devices," + B); // outside the drop down's base
    values.add("cn=directory-admins,ou=groups," + B);
    searches.set(0);
    List<OptionItem> found = options.lookup(directory, src, values);
    System.out.printf("DnBatchingTest: %d drop-down values, %d options, %d searches%n", values.size(), found.size(), searches.get());
    assertThat(found).hasSize(600);
    // As submitted, in order, with their labels.
    assertThat(found.get(0)).isEqualTo(new OptionItem("uid=p0," + PEOPLE, "Person 0", null));
    assertThat(found.get(599).label()).isEqualTo("Person 599");
    assertThat(searches.get()).isLessThanOrEqualTo(7);
    // Another spelling of a value is found under the spelling given.
    assertThat(options.lookup(directory, src, List.of("UID=P7, OU=People, DC=example, DC=com")))
        .containsExactly(new OptionItem("UID=P7, OU=People, DC=example, DC=com", "Person 7", null));
  }

  @Test
  void aDnExistsRuleChecksManyDnsASearch() throws Exception {
    people(600);
    List<String> members = new ArrayList<>();
    for (int i = 0; i < 600; i++) members.add("uid=p" + i + "," + PEOPLE);
    for (int i = 0; i < 400; i++) members.add("uid=gone" + i + "," + PEOPLE);
    directory.add("cn=everyone,ou=groups," + B, Map.of("objectClass", List.of("top", "groupOfNames"), "cn", List.of("everyone"), "member", members));
    Client admin = login("admin");
    Map<String, Object> rule = Map.of("name", "Members exist", "type", "quality", "sources", List.of(Map.of("definitionId", "def-groups")),
        "quality", Map.of("rules", List.of(Map.of("attribute", "member", "type", "dnExists"))));
    MvcResult created = admin.post("/api/admin/analysis", rule);
    assertThat(status(created)).isEqualTo(201);
    String id = body(created).get("id").asString();
    searches.set(0);
    JsonNode run = awaitResult(admin, admin.post("/api/admin/analysis/" + id + "/run", null)).get("quality");
    int used = searches.get();
    System.out.printf("DnBatchingTest: dnExists over %d member values: %d searches in the run%n", members.size(), used);
    assertThat(run.get("rules").get(0).get("violations").asLong()).isEqualTo(400);
    // The groups themselves, then the 1,000 distinct DNs (and the demo groups' own members) 100 a search.
    assertThat(used).isLessThanOrEqualTo(30);
  }
}
