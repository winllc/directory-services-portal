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
 */
class SelfMatchTakeoverTest extends ApiTestSupport {
  static final String ERIN = "uid=erin,ou=people," + B;
  static final String FRANK = "uid=frank,ou=partners," + B;
  static final String HANA = "uid=hana,ou=partners," + B;

  @Autowired LdapDirectory directory;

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

  @Test
  void aUserWhoCanChangeTheMatchedAttributeElsewhereIsNotMatchedByIt() throws Exception {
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
  void aUserWhoCannotChangeItStillHasSelfService() throws Exception {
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
