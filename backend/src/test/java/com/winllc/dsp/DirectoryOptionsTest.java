package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.DropdownSource;
import com.winllc.dsp.model.FormDefinition;
import com.winllc.dsp.model.FormField;
import com.winllc.dsp.service.DirectoryOptions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/** Tuning of drop downs backed by a directory search. */
class DirectoryOptionsTest extends ApiTestSupport {
  static final String PEOPLE = "ou=people," + B;

  @Autowired LdapDirectory directory;
  @Autowired DirectoryOptions options;

  static Map<String, Object> source(Object... extra) {
    Map<String, Object> s = new LinkedHashMap<>(Map.of("type", "ldap", "baseDn", PEOPLE, "scope", "one",
        "filter", "(objectClass=inetOrgPerson)", "valueAttribute", "dn", "labelAttribute", "cn"));
    for (int i = 0; i < extra.length; i += 2) s.put((String) extra[i], extra[i + 1]);
    return s;
  }

  JsonNode preview(Client admin, Map<String, Object> src, String q) throws Exception {
    Map<String, Object> body = new HashMap<>();
    body.put("source", src);
    if (q != null) body.put("q", q);
    MvcResult r = admin.post("/api/admin/forms/preview-options", body);
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
    return body(r);
  }

  static List<String> labels(JsonNode page) {
    List<String> out = new ArrayList<>();
    page.get("options").forEach(o -> out.add(o.get("label").asString()));
    return out;
  }

  @Test
  void matchingCanBeTunedPerAttributeAndMode() throws Exception {
    Client admin = login("admin");
    // Contains (the default), on the label by default.
    assertThat(labels(preview(admin, source("mode", "search", "minChars", 1), "anders"))).containsExactly("Alice Anderson");
    // Starts with: "car" matches Carol, "arol" does not.
    assertThat(labels(preview(admin, source("mode", "search", "match", "startsWith", "minChars", 1), "car"))).containsExactly("Carol Chen");
    assertThat(labels(preview(admin, source("mode", "search", "match", "startsWith", "minChars", 1), "arol"))).isEmpty();
    // Exact: only whole values.
    assertThat(labels(preview(admin, source("mode", "search", "match", "exact", "searchAttributes", List.of("uid"), "minChars", 1), "bob")))
        .containsExactly("Bob Baker");
    // Other attributes: search by e-mail; every typed word must match one of them.
    JsonNode byMail = preview(admin, source("mode", "search", "searchAttributes", List.of("cn", "mail"), "minChars", 1), "erin@example");
    assertThat(labels(byMail)).containsExactly("Erin Evans");
    assertThat(byMail.get("filter").asString()).contains("(mail=*erin@example*)").contains("(objectClass=inetOrgPerson)");
    assertThat(labels(preview(admin, source("mode", "search", "searchAttributes", List.of("cn", "title"), "minChars", 1), "engineer manager")))
        .containsExactly("Carol Chen");
    // Too few characters: nothing yet.
    assertThat(labels(preview(admin, source("mode", "search"), "a"))).isEmpty();
  }

  @Test
  void labelsDescriptionsSortingAndLimitsCanBeTuned() throws Exception {
    Client admin = login("admin");
    JsonNode page = preview(admin, source("labelTemplate", "{cn} ({acmePronouns})", "descriptionAttribute", "title", "sortAttribute", "uid",
        "limit", 3), null);
    // Sorted by uid: admin, alice, bob; three of eight, so truncated.
    assertThat(labels(page)).containsExactly("Ada Admin (she/her)", "Alice Anderson (she/her)", "Bob Baker");
    assertThat(page.get("options").get(1).get("description").asString()).isEqualTo("Senior Software Engineer");
    assertThat(page.get("truncated").asBoolean()).isTrue();
    // Bad settings are reported, not thrown.
    JsonNode bad = preview(admin, source("baseDn", "ou=nowhere," + B), null);
    assertThat(bad.get("error").asString()).isNotBlank();
    assertThat(status(login("alice").post("/api/admin/forms/preview-options", Map.of("source", source())))).isEqualTo(403);
  }

  @Test
  void valuesBeyondTheLimitAreValidatedByLookup() throws Exception {
    // 30 more people, and a manager drop down that lists only 5: any of them must still be accepted.
    for (int i = 0; i < 30; i++) {
      Map<String, List<String>> a = new LinkedHashMap<>();
      a.put("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"));
      a.put("uid", List.of("p" + i));
      a.put("cn", List.of("Person " + i));
      a.put("sn", List.of("P" + i));
      directory.add("uid=p" + i + "," + PEOPLE, a);
    }
    store.update(d -> {
      d.forms.replaceAll(f -> !f.id().equals("form-person") ? f : withManagerSource(f,
          new DropdownSource.Ldap(PEOPLE, "one", "(objectClass=inetOrgPerson)", "dn", "cn", "list", null, null, null, 5, null, null, null, 0)));
      return null;
    });
    Client admin = login("admin");
    JsonNode listed = body(admin.get("/api/directories/staff/options/f-manager"));
    assertThat(listed.get("options")).hasSize(5);
    assertThat(listed.get("truncated").asBoolean()).isTrue();
    // Typing narrows a long list on the server.
    assertThat(labels(body(admin.get("/api/directories/staff/options/f-manager?q=Person%2027")))).containsExactly("Person 27");

    MvcResult ok = admin.put("/api/directories/staff/entry" + q(ALICE), Map.of("values", Map.of("manager", "uid=p27," + PEOPLE)));
    assertThat(status(ok)).as(ok.getResponse().getContentAsString()).isEqualTo(200);
    MvcResult bad = admin.put("/api/directories/staff/entry" + q(ALICE), Map.of("values", Map.of("manager", "uid=nobody," + PEOPLE)));
    assertThat(status(bad)).isEqualTo(400);
    assertThat(body(bad).get("details").get("manager").asString()).contains("not an allowed value");
    // Outside the drop down's search base is not an option either.
    MvcResult outside = admin.put("/api/directories/staff/entry" + q(ALICE), Map.of("values", Map.of("manager", "cn=LT-0001,ou=devices," + B)));
    assertThat(status(outside)).isEqualTo(400);
  }

  @Test
  void valuesManyEntriesShareAreStillFoundByLookup() throws Exception {
    // 30 people in Sales, then one in Legal: one search for both values is cut short by the Sales entries.
    for (int i = 0; i < 30; i++) addPerson("d" + (10 + i), "Sales");
    addPerson("z-legal", "Legal");
    DropdownSource.Ldap src = new DropdownSource.Ldap(PEOPLE, "one", "(objectClass=inetOrgPerson)", "departmentNumber", "departmentNumber", "list",
        null, null, null, 5, null, null, null, 0);
    List<String> found = options.lookup(directory, src, List.of("legal", "Sales", "Nowhere")).stream().map(o -> o.value()).toList();
    // As submitted (the directory matches case-insensitively), and only the values that are options.
    assertThat(found).containsExactly("legal", "Sales");
  }

  void addPerson(String uid, String department) {
    Map<String, List<String>> a = new LinkedHashMap<>();
    a.put("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"));
    a.put("uid", List.of(uid));
    a.put("cn", List.of("Person " + uid));
    a.put("sn", List.of("P" + uid));
    a.put("departmentNumber", List.of(department));
    directory.add("uid=" + uid + "," + PEOPLE, a);
  }

  static FormDefinition withManagerSource(FormDefinition f, DropdownSource source) {
    List<FormField> fields = f.fields().stream().map(x -> !x.id().equals("f-manager") ? x
        : new FormField(x.id(), x.attribute(), x.label(), x.helpText(), x.widget(), x.multiValued(), x.required(), x.readOnly(), x.selfEditable(),
            x.format(), x.pattern(), x.maxLength(), x.placeholder(), source, x.allowCustomValues(), x.section(), x.defaultValues())).toList();
    return new FormDefinition(f.id(), f.name(), f.description(), f.objectClasses(), f.rdnAttribute(), fields, f.createdAt(), f.updatedAt());
  }

  @Test
  void onlyThoseWhoCanSetAFieldListOrSearchItsDirectoryOptions() throws Exception {
    // Alice can read the staff directory (engineering), not change it, and manager is not hers to edit.
    Client alice = login("alice");
    assertThat(status(alice.get("/api/directories/staff/options/f-manager"))).isEqualTo(403);
    assertThat(status(alice.get("/api/directories/staff/options/f-manager?q=a"))).isEqualTo(403);
    // The labels of values she is shown still come back.
    JsonNode named = body(alice.get("/api/directories/staff/options/f-manager?value=" + java.net.URLEncoder.encode("uid=bob," + PEOPLE,
        java.nio.charset.StandardCharsets.UTF_8)));
    assertThat(labels(named)).containsExactly("Bob Baker");
    // Options listed in the form itself are no secret.
    assertThat(status(alice.get("/api/directories/staff/options/f-departmentnumber"))).isEqualTo(200);
    // Erin (hr) changes staff entries: she lists and searches.
    Client erin = login("erin");
    assertThat(status(erin.get("/api/directories/staff/options/f-manager"))).isEqualTo(200);
    assertThat(labels(body(erin.get("/api/directories/staff/options/f-manager?q=Bob")))).contains("Bob Baker");
  }

  @Test
  void passwordAttributesCantBeListedOrSearched() throws Exception {
    Client admin = login("admin");
    FormDefinition person = store.snapshot().forms.stream().filter(f -> f.id().equals("form-person")).findFirst().orElseThrow();
    for (DropdownSource.Ldap src : List.of(
        new DropdownSource.Ldap(PEOPLE, "one", null, "dn", "cn", "search", List.of("cn", "userPassword;x"), null, null, null, null, null, null, null),
        new DropdownSource.Ldap(PEOPLE, "one", null, "dn", "cn", "list", null, null, null, null, null, null, "{cn} {2.5.4.35}", null),
        new DropdownSource.Ldap(PEOPLE, "one", null, "userPassword", "cn", "list", null, null, null, null, null, null, null, null))) {
      FormDefinition f = withManagerSource(person, src);
      JsonNode lint = body(admin.post("/api/admin/forms/lint", Map.of("name", f.name(), "objectClasses", f.objectClasses(),
          "rdnAttribute", f.rdnAttribute(), "fields", f.fields())));
      assertThat(lint.get("errors").toString()).as(src.toString()).contains("password attribute");
    }
    // A drop down saved before forms refused it: typed text never searches the password attribute.
    store.update(d -> {
      d.forms.replaceAll(f -> !f.id().equals("form-person") ? f : withManagerSource(f,
          new DropdownSource.Ldap(PEOPLE, "one", "(objectClass=inetOrgPerson)", "dn", "cn", "search", List.of("userPassword"), null, null, null,
              null, null, null, 0)));
      return null;
    });
    assertThat(body(admin.get("/api/directories/staff/options/f-manager?q=e")).get("options")).isEmpty();
    assertThat(DirectoryOptions_searchFilter("e")).doesNotContain("userPassword");

    // Nor a directory's list, search or title attribute.
    Map<String, Object> def = new HashMap<>(Map.of("name", "Leaky", "slug", "leaky", "formId", "form-person", "baseDn", PEOPLE, "scope", "one",
        "mode", "readonly", "listAttributes", List.of("cn"), "searchAttributes", List.of("cn", "userPassword"), "titleAttribute", "cn",
        "createContainers", List.of()));
    def.put("selfMatch", Map.of("type", "none"));
    def.put("everyoneCanRead", false);
    MvcResult refused = admin.post("/api/admin/definitions", def);
    assertThat(status(refused)).as(refused.getResponse().getContentAsString()).isEqualTo(400);
    assertThat(body(refused).get("details").get("searchAttributes").asString()).contains("password");
  }

  /**
   * P2-ENT-09: nor may a stored filter test a password attribute, by its name, an alias, an OID, an
   * attribute option, inside a NOT, or through a match on every attribute. The list a filter
   * produces answers questions about the values even though they are never shown.
   */
  @Test
  void passwordAttributesCantBeTestedByAStoredFilter() throws Exception {
    Client admin = login("admin");
    FormDefinition person = store.snapshot().forms.stream().filter(f -> f.id().equals("form-person")).findFirst().orElseThrow();

    // A drop-down's filter.
    for (String filter : List.of("(userPassword=x)", "(2.5.4.35=x)", "(&(objectClass=person)(!(userPassword;x>=a)))", "(:caseExactMatch:=secret)")) {
      FormDefinition f = withManagerSource(person,
          new DropdownSource.Ldap(PEOPLE, "one", filter, "dn", "cn", "list", null, null, null, null, null, null, null, null));
      Map<String, Object> input = Map.of("name", f.name(), "objectClasses", f.objectClasses(), "rdnAttribute", f.rdnAttribute(), "fields", f.fields());
      assertThat(body(admin.post("/api/admin/forms/lint", input)).get("errors").toString()).as(filter).contains("can't be used in a filter");
      MvcResult saved = admin.put("/api/admin/forms/form-person", input);
      assertThat(status(saved)).as(filter + ": " + saved.getResponse().getContentAsString()).isEqualTo(400);
    }
    // A filter on other attributes is saved as before.
    FormDefinition fine = withManagerSource(person,
        new DropdownSource.Ldap(PEOPLE, "one", "(&(objectClass=inetOrgPerson)(!(title=x)))", "dn", "cn", "list", null, null, null, null, null, null, null, null));
    assertThat(body(admin.post("/api/admin/forms/lint", Map.of("name", fine.name(), "objectClasses", fine.objectClasses(), "rdnAttribute",
        fine.rdnAttribute(), "fields", fine.fields()))).get("errors").toString()).doesNotContain("filter");

    // A directory's filter, and the two filters of its group access.
    Map<String, Object> def = new HashMap<>(Map.of("name", "Leaky", "slug", "leaky-filter", "formId", "form-person", "baseDn", PEOPLE, "scope", "one",
        "mode", "readonly", "listAttributes", List.of("cn"), "searchAttributes", List.of("cn"), "titleAttribute", "cn",
        "createContainers", List.of()));
    def.put("selfMatch", Map.of("type", "none"));
    def.put("everyoneCanRead", false);
    for (String filter : List.of("(userPassword=x)", "(2.5.4.35=x)", "(|(cn=a)(userPassword;binary=*))", "(:dn:caseIgnoreMatch:=people)")) {
      def.put("filter", filter);
      MvcResult refused = admin.post("/api/admin/definitions", def);
      assertThat(status(refused)).as(filter + ": " + refused.getResponse().getContentAsString()).isEqualTo(400);
      assertThat(body(refused).get("details").get("filter").asString()).contains("Password attributes");
    }
    // Spaces around the name and "OID." before a numeric OID, which some servers accept, hide nothing.
    for (String filter : List.of("(userPassword =a*)", "( userPassword=a)", "(OID.2.5.4.35=a)", "(oid.2.5.4.35 =a)", "(userPassword ;binary=*)")) {
      assertThat(com.winllc.dsp.ldap.Filters.attributes(filter)).as(filter).isNotEmpty().allMatch(a -> a.equals(a.strip()) && !a.contains(" "));
      def.put("filter", filter);
      MvcResult refused = admin.post("/api/admin/definitions", def);
      assertThat(status(refused)).as(filter + ": " + refused.getResponse().getContentAsString()).isEqualTo(400);
      assertThat(refused.getResponse().getContentAsString()).as(filter).contains("\"filter\":\"Password attributes");
    }
    def.put("filter", "(objectClass=inetOrgPerson)");
    // The two filters of its group access, each on its own.
    for (String which : List.of("requestFilter", "openFilter")) {
      for (String filter : List.of("(userPassword=x)", "(!(2.5.4.35=x))", "(:caseExactMatch:=secret)")) {
        Map<String, Object> groups = new HashMap<>(Map.of("enabled", true, "memberAttribute", "member", "ownerAttribute", "owner",
            "requireReason", false, "allowLeave", true));
        groups.put(which, filter);
        def.put("groups", groups);
        MvcResult refused = admin.post("/api/admin/definitions", def);
        assertThat(status(refused)).as(which + " " + filter + ": " + refused.getResponse().getContentAsString()).isEqualTo(400);
        assertThat(refused.getResponse().getContentAsString()).contains("\"groups." + which + "\":\"Password attributes")
            .doesNotContain("\"filter\":");
      }
    }
    def.remove("groups");
    MvcResult saved = admin.post("/api/admin/definitions", def);
    assertThat(status(saved)).as(saved.getResponse().getContentAsString()).isEqualTo(201);
    admin.del("/api/admin/definitions/" + body(saved).get("id").asString());
  }

  static String DirectoryOptions_searchFilter(String q) {
    return com.winllc.dsp.service.DirectoryOptions.searchFilter(
        new DropdownSource.Ldap(PEOPLE, "one", null, "dn", "cn", "search", List.of("userPassword", "unicodePwd;x"), null, null, null, null, null,
            null, null), q).toString();
  }

  @Test
  void lintsSearchSettings() throws Exception {
    Client admin = login("admin");
    FormDefinition person = store.snapshot().forms.stream().filter(f -> f.id().equals("form-person")).findFirst().orElseThrow();
    FormDefinition broken = withManagerSource(person, new DropdownSource.Ldap(PEOPLE, "one", null, "dn", "cn", "search",
        List.of("cn"), null, null, null, null, null, "{cn} ({not an attribute})", null));
    Map<String, Object> input = Map.of("name", broken.name(), "objectClasses", broken.objectClasses(), "rdnAttribute", broken.rdnAttribute(),
        "fields", broken.fields());
    JsonNode lint = body(admin.post("/api/admin/forms/lint", input));
    List<String> errors = new ArrayList<>();
    lint.get("errors").forEach(e -> errors.add(e.asString()));
    assertThat(errors).anyMatch(e -> e.contains("label template"));
  }
}
