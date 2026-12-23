package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.FormDefinition;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * ENT-02: self service that finds a user's entry by an attribute (here mail) must not trust a
 * value the user can change on their own entry through an ordinary write grant elsewhere.
 * Erin (HR) may write the staff directory, her own entry included; "HR records" over the partners
 * matches entries to users by mail, and Erin has no grant on it.
 *
 * <p>P2-ENT-02: nor a value somebody else who is not an administrator can change: Carol, who may
 * write the partners, can set a partner's mail to her own; Erin can set another account's mail to
 * a partner's. Matching by mail is therefore refused for everyone while those forms let their
 * writers change mail, unless the installation accepts it (SELF_MATCH_TRUST_WRITERS).
 */
class SelfMatchTakeoverTest extends ApiTestSupport {
  static final String ERIN = "uid=erin,ou=people," + B;
  static final String FRANK = "uid=frank,ou=partners," + B;
  static final String HANA = "uid=hana,ou=partners," + B;

  @Autowired LdapDirectory directory;
  @Autowired com.winllc.dsp.config.PortalProperties props;
  @Autowired com.winllc.dsp.config.SelfMatchNotices notices;

  @AfterEach
  void theDefault() {
    props.setSelfMatchTrustWriters(false);
  }

  @BeforeEach
  void hrRecordsMatchedByMail() {
    store.update(d -> {
      DirectoryDefinition partners = d.definitions.stream().filter(def -> def.id().equals("def-partners")).findFirst().orElseThrow();
      ObjectNode tree = mapper.valueToTree(partners);
      tree.put("id", "def-hr").put("name", "HR records").put("slug", "hr-records");
      tree.putObject("selfMatch").put("type", "attribute").put("entryAttribute", "mail").put("userAttribute", "mail");
      d.definitions.add(mapper.treeToValue(tree, DirectoryDefinition.class));
      // Users can't edit the matched entries' mail in self service there (else matching would be off for everyone).
      d.forms.replaceAll(form -> {
        if (!form.id().equals("form-partner")) return form;
        ObjectNode f = mapper.valueToTree(form);
        for (JsonNode field : (ArrayNode) f.get("fields")) {
          if (field.get("attribute").asString().equals("mail")) ((ObjectNode) field).put("selfEditable", false);
        }
        return mapper.treeToValue(f, FormDefinition.class);
      });
      return null;
    });
  }

  private JsonNode hrRecords(Client c) throws Exception {
    for (JsonNode r : body(c.get("/api/me/entries"))) {
      if (r.get("definition").get("id").asString().equals("def-hr")) return r;
    }
    throw new AssertionError("no HR records in self service");
  }

  /** "HR records" gets a form of its own, with one self-editable field the partners' form lacks. */
  private void hrRecordsHaveTheirOwnForm() {
    store.update(d -> {
      FormDefinition partner = d.forms.stream().filter(f -> f.id().equals("form-partner")).findFirst().orElseThrow();
      ObjectNode f = mapper.valueToTree(partner);
      f.put("id", "form-hr").put("name", "HR record");
      ArrayNode fields = (ArrayNode) f.get("fields");
      ObjectNode notes = null;
      for (JsonNode field : fields) {
        if (field.get("attribute").asString().equals("title")) notes = ((ObjectNode) field).deepCopy();
      }
      notes.put("id", "f-notes").put("attribute", "description").put("label", "Notes").put("selfEditable", true);
      fields.add(notes);
      d.forms.add(mapper.treeToValue(f, FormDefinition.class));
      d.definitions.replaceAll(def -> {
        if (!def.id().equals("def-hr")) return def;
        ObjectNode tree = mapper.valueToTree(def);
        tree.put("formId", "form-hr");
        return mapper.treeToValue(tree, DirectoryDefinition.class);
      });
      return null;
    });
  }

  /** P2-ENT-02, entry side: a writer of the matched entries sets one's mail to her own. */
  @Test
  void aWriterCannotMakeAnotherEntryHerOwn() throws Exception {
    hrRecordsHaveTheirOwnForm();
    // Only the partners' writers can change mail: the accounts' form no longer lets theirs.
    mailIsReadOnlyIn("form-person");
    String carolMail = directory.get("uid=carol,ou=people," + B, List.of("mail")).first("mail");
    Client carol = login("carol");
    MvcResult set = carol.put("/api/directories/partners/entry" + q(HANA), Map.of("values", Map.of("mail", carolMail)));
    assertThat(status(set)).as(set.getResponse().getContentAsString()).isEqualTo(200);

    // Before, Hana's HR record was Carol's own: she saw it through the HR form and could change its notes.
    JsonNode hr = hrRecords(carol);
    assertThat(hr.get("entries")).isEmpty();
    assertThat(hr.get("error").asString()).contains("people with write access to \"Partners\" can change \"mail\"");
    MvcResult takeover = carol.put("/api/me/def-hr/entry" + q(HANA), Map.of("values", Map.of("description", List.of("mine now"))));
    assertThat(status(takeover)).isEqualTo(403);
    assertThat(directory.get(HANA, List.of("description")).values("description")).doesNotContain("mine now");

    // An installation that accepts it keeps the earlier behaviour.
    props.setSelfMatchTrustWriters(true);
    assertThat(hrRecords(carol).get("entries")).hasSize(1);
  }

  /** P2-ENT-02, user side: a writer of the accounts sets another account's mail to a partner's. */
  @Test
  void anAccountAWriterSetUpIsNotMatched() throws Exception {
    hrRecordsHaveTheirOwnForm();
    Client erin = login("erin");
    // Erin changes Dave's mail while only the accounts' writers can: afterwards the partners' can't.
    MvcResult set = erin.put("/api/directories/staff/entry" + q("uid=dave,ou=people," + B), Map.of("values", Map.of("mail", "frank@partner.example.net")));
    assertThat(status(set)).as(set.getResponse().getContentAsString()).isEqualTo(200);

    mailIsReadOnlyIn("form-partner", "form-hr");
    // Dave has no write grant, so nothing about him says the mail is not his: before, Frank's record was his.
    Client dave = login("dave");
    JsonNode hr = hrRecords(dave);
    assertThat(hr.get("entries")).isEmpty();
    assertThat(hr.get("error").asString()).contains("people with write access to \"Staff Directory\" can change \"mail\"");
    MvcResult takeover = dave.put("/api/me/def-hr/entry" + q(FRANK), Map.of("values", Map.of("description", List.of("mine now"))));
    assertThat(status(takeover)).isEqualTo(403);
    assertThat(directory.get(FRANK, List.of("description")).values("description")).doesNotContain("mine now");
  }

  /** Writers of the definitions that use these forms can no longer change mail. */
  private void mailIsReadOnlyIn(String... formIds) {
    store.update(d -> {
      d.forms.replaceAll(form -> {
        if (!List.of(formIds).contains(form.id())) return form;
        ObjectNode f = mapper.valueToTree(form);
        for (JsonNode field : (ArrayNode) f.get("fields")) {
          if (field.get("attribute").asString().equals("mail")) ((ObjectNode) field).put("readOnly", true);
        }
        return mapper.treeToValue(f, FormDefinition.class);
      });
      return null;
    });
  }

  /** Matching by an attribute nobody but an administrator can change stays on. */
  @Test
  void matchingByAnAttributeNoWriterCanChangeStaysOn() throws Exception {
    mailIsReadOnlyIn("form-partner", "form-person");
    String carolMail = directory.get("uid=carol,ou=people," + B, List.of("mail")).first("mail");
    directory.modify(HANA, List.of(new Modification(ModificationType.REPLACE, "mail", carolMail)));
    JsonNode hr = hrRecords(login("carol"));
    assertThat(hr.path("error").isNull() || hr.path("error").isMissingNode()).as(hr.toString()).isTrue();
    assertThat(hr.get("entries")).hasSize(1);
    assertThat(notices.notices(store.snapshot())).isEmpty();
  }

  /** The form editor and the startup log say what turns matching off. */
  @Test
  void theFormEditorAndTheStartupLogSayWhy() throws Exception {
    Client admin = login("admin");
    FormDefinition f = store.snapshot().forms.stream().filter(form -> form.id().equals("form-partner")).findFirst().orElseThrow();
    Map<String, Object> input = Map.of("name", f.name(), "objectClasses", f.objectClasses(), "rdnAttribute", f.rdnAttribute(), "fields", f.fields());
    JsonNode lint = body(admin.post("/api/admin/forms/lint?id=form-partner", input));
    assertThat(lint.get("warnings").toString())
        .contains("People with write access to \\\"Partners\\\" can change \\\"mail\\\" with this form, but \\\"HR records\\\" finds a user's own entry by it");
    assertThat(notices.notices(store.snapshot())).singleElement().asString()
        .contains("Self service in \"HR records\" is REFUSED").contains("SELF_MATCH_TRUST_WRITERS=true");

    props.setSelfMatchTrustWriters(true);
    assertThat(body(admin.post("/api/admin/forms/lint?id=form-partner", input)).get("warnings").toString()).doesNotContain("HR records");
    assertThat(notices.notices(store.snapshot())).singleElement().asString().contains("relies on SELF_MATCH_TRUST_WRITERS=true");
  }

  @Test
  void aUserWhoCanChangeTheMatchedAttributeElsewhereIsNotMatchedByIt() throws Exception {
    // The second line of defence, which holds also where the installation trusts its writers.
    props.setSelfMatchTrustWriters(true);
    Client erin = login("erin");
    // Erin sets her own mail to Frank's, through her write grant on the staff directory.
    MvcResult own = erin.put("/api/directories/staff/entry" + q(ERIN), Map.of("values", Map.of("mail", "frank@partner.example.net")));
    assertThat(status(own)).as(own.getResponse().getContentAsString()).isEqualTo(200);

    // Before, Frank's HR record was listed as hers, and she could edit it.
    JsonNode hr = hrRecords(erin);
    assertThat(hr.get("entries")).isEmpty();
    assertThat(hr.get("error").asString()).contains("which you can change on your own entry in \"Staff");
    MvcResult takeover = erin.put("/api/me/def-hr/entry" + q(FRANK), Map.of("values", Map.of("telephoneNumber", List.of("+1 555 0000"))));
    assertThat(status(takeover)).isEqualTo(403);
    assertThat(directory.get(FRANK, List.of("telephoneNumber")).values("telephoneNumber")).doesNotContain("+1 555 0000");
  }

  @Test
  void whereWritersAreTrustedAUserWhoCannotChangeItStillHasSelfService() throws Exception {
    props.setSelfMatchTrustWriters(true);
    // Carol writes the partners directory, which doesn't hold her own entry: her mail is hers.
    String carolMail = directory.get("uid=carol,ou=people," + B, List.of("mail")).first("mail");
    directory.modify(HANA, List.of(new Modification(ModificationType.REPLACE, "mail", carolMail)));
    Client carol = login("carol");
    JsonNode hr = hrRecords(carol);
    assertThat(hr.path("error").isNull() || hr.path("error").isMissingNode()).as(hr.toString()).isTrue();
    assertThat(hr.get("entries")).hasSize(1);
    MvcResult ok = carol.put("/api/me/def-hr/entry" + q(HANA), Map.of("values", Map.of("telephoneNumber", List.of("+1 555 0001"))));
    assertThat(status(ok)).as(ok.getResponse().getContentAsString()).isEqualTo(200);
  }

  /**
   * ENT-17: the overview read the user's own entry once for each definition matched by an
   * attribute; it reads it once, with every attribute they match by.
   */
  @Test
  void theOverviewReadsTheUsersOwnEntryOnce() throws Exception {
    props.setSelfMatchTrustWriters(true);
    String carolDn = "uid=carol,ou=people," + B;
    String carolMail = directory.get(carolDn, List.of("mail")).first("mail");
    directory.modify(HANA, List.of(new Modification(ModificationType.REPLACE, "mail", carolMail)));
    // Two more definitions matched by an attribute: one by mail again, one by uid.
    store.update(d -> {
      DirectoryDefinition hr = d.definitions.stream().filter(def -> def.id().equals("def-hr")).findFirst().orElseThrow();
      ObjectNode byMail = mapper.valueToTree(hr);
      byMail.put("id", "def-hr2").put("name", "HR records 2").put("slug", "hr-records-2");
      d.definitions.add(mapper.treeToValue(byMail, DirectoryDefinition.class));
      ObjectNode byUid = mapper.valueToTree(hr);
      byUid.put("id", "def-hr3").put("name", "HR records 3").put("slug", "hr-records-3");
      byUid.putObject("selfMatch").put("type", "attribute").put("entryAttribute", "uid").put("userAttribute", "uid");
      d.definitions.add(mapper.treeToValue(byUid, DirectoryDefinition.class));
      return null;
    });
    Client carol = login("carol");
    AtomicInteger ownReads = new AtomicInteger();
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(InMemoryInterceptedSearchRequest request) {
        var r = request.getRequest();
        // The reads for matching (not the reads of her entry in definitions matched by DN, which ask for the whole form).
        if (r.getBaseDN().equalsIgnoreCase(carolDn) && r.getAttributeList().stream().noneMatch("objectClass"::equalsIgnoreCase)
            && r.getAttributeList().stream().anyMatch(a -> a.equalsIgnoreCase("mail") || a.equalsIgnoreCase("uid"))) {
          ownReads.incrementAndGet();
        }
      }
    });
    JsonNode overview;
    try {
      overview = body(carol.get("/api/me/entries"));
    } finally {
      embedded.intercept(null);
    }
    // Before: 3 (one per definition).
    assertThat(ownReads.get()).isEqualTo(1);
    // Each still finds Hana's record by Carol's mail, or nothing by uid (no partner has hers).
    for (JsonNode r : overview) {
      String id = r.get("definition").get("id").asString();
      if (!id.startsWith("def-hr")) continue;
      assertThat(r.path("error").isNull() || r.path("error").isMissingNode()).as(r.toString()).isTrue();
      assertThat(r.get("entries")).as(id).hasSize(id.equals("def-hr3") ? 0 : 1);
    }
  }
}
