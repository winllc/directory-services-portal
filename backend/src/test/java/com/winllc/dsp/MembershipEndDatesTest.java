package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyResult;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.LDAPResult;
import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.unboundid.ldap.sdk.ResultCode;
import com.winllc.dsp.groups.AccessRequests;
import com.winllc.dsp.groups.GroupAccessJobs;
import com.winllc.dsp.groups.MembershipExpiries;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.service.LoginThrottle;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The end dates of group memberships stay with the memberships they were set for (GRP-06, GRP-07,
 * GRP-08, GRP-23): whichever way a member is removed or renamed, whatever becomes of the group, and
 * when the directory's answer to a change is lost.
 */
class MembershipEndDatesTest extends ApiTestSupport {
  static final String ENGINEERING = "cn=engineering,ou=groups," + B;
  static final String GEORGE = "uid=george,ou=people," + B;
  static final String BOB = "uid=bob,ou=people," + B;
  static final String DAVE = "uid=dave,ou=people," + B;
  static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

  @Autowired AccessRequests requests;
  @Autowired GroupAccessJobs jobs;
  @Autowired MembershipExpiries expiries;
  @Autowired LdapDirectory directory;
  @Autowired LoginThrottle throttle;

  @BeforeEach
  void fresh() {
    requests.clear();
    expiries.clearAll();
    throttle.sweep(-1);
  }

  static Instant at(LocalDate day, int hour) {
    return day.atTime(hour, 30).toInstant(ZoneOffset.UTC);
  }

  boolean member(String group, String dn) {
    return directory.get(group, List.of("member")).values("member").stream().anyMatch(m -> m.equalsIgnoreCase(dn));
  }

  /** The end date the group's owners see for {@code value} (null: none). */
  String until(String group, String value) throws Exception {
    for (JsonNode m : body(login("carol").get("/api/groups/def-groups/members" + q(group))).get("items")) {
      if (m.get("value").asString().equalsIgnoreCase(value)) return m.get("until").isNull() ? null : m.get("until").asString();
    }
    return null;
  }

  /** Carol, an owner, adds {@code who} to engineering until {@code day}. */
  void addUntil(String who, LocalDate day) throws Exception {
    MvcResult r = login("carol").post("/api/groups/def-groups/members" + q(ENGINEERING), Map.of("add", List.of(who), "remove", List.of(),
        "until", day.toString()));
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(until(ENGINEERING, who)).isEqualTo(day.toString());
  }

  void changeDefinition(String id, Consumer<ObjectNode> change) {
    store.update(d -> {
      d.definitions.replaceAll(def -> {
        if (!def.id().equals(id)) return def;
        ObjectNode tree = mapper.valueToTree(def);
        change.accept(tree);
        return mapper.treeToValue(tree, DirectoryDefinition.class);
      });
      return null;
    });
  }

  @Test
  void aMemberRemovedElsewhereAndAddedAgainDoesNotInheritTheOldEndDate() throws Exception {
    addUntil(GEORGE, TODAY.plusDays(3));
    Client admin = login("admin");
    // Removed and added again with the bulk tool, before the daily run.
    MvcResult removed = admin.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("add", List.of(), "remove", List.of(GEORGE)));
    assertThat(status(removed)).as(removed.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(expiries.all()).isEmpty();
    assertThat(status(admin.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("add", List.of(GEORGE), "remove", List.of()))))
        .isEqualTo(200);

    // Before: the old end date still applied, and the run removed him again.
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(10), 0))).isZero();
    assertThat(member(ENGINEERING, GEORGE)).isTrue();
  }

  @Test
  void endDatesFollowARenamedGroupAndARenamedMember() throws Exception {
    addUntil(GEORGE, TODAY.plusDays(3));
    Client admin = login("admin");

    // The group is renamed in the editor: its end dates go with it.
    MvcResult renamed = admin.put("/api/directories/groups/entry" + q(ENGINEERING), Map.of("values", Map.of("cn", List.of("engineering-team"))));
    assertThat(status(renamed)).as(renamed.getResponse().getContentAsString()).isEqualTo(200);
    String team = body(renamed).get("dn").asString();
    assertThat(until(team, GEORGE)).isEqualTo(TODAY.plusDays(3).toString());

    // George is renamed; the directory rewrites the groups' references to him (as Active Directory
    // and OpenLDAP's refint do).
    MvcResult george = admin.put("/api/directories/staff/entry" + q(GEORGE), Map.of("values", Map.of("uid", List.of("george.g"))));
    assertThat(status(george)).as(george.getResponse().getContentAsString()).isEqualTo(200);
    String newGeorge = body(george).get("dn").asString();
    directory.modify(team, List.of(new Modification(ModificationType.DELETE, "member", GEORGE), new Modification(ModificationType.ADD, "member", newGeorge)));

    // Before: the end dates were dropped (the group "gone", then George "removed"), and he stayed for good.
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(4), 0))).isEqualTo(1);
    assertThat(member(team, newGeorge)).isFalse();
    assertThat(expiries.all()).isEmpty();
  }

  @Test
  void aGroupTheDefinitionNoLongerShowsKeepsItsEndDatesWhileAGroupDeletedLosesThemOnRecord() throws Exception {
    addUntil(GEORGE, TODAY.plusDays(3));
    String filter = store.snapshot().definitions.stream().filter(d -> d.id().equals("def-groups")).findFirst().orElseThrow().filter();
    // The directory's filter is changed for a while, and leaves engineering out.
    changeDefinition("def-groups", t -> t.put("filter", "(&" + (filter == null ? "(objectClass=groupOfNames)" : filter) + "(!(cn=engineering)))"));
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(10), 0))).isZero();
    // Before: the end date was dropped there and then, unrecorded, and George stayed for good.
    assertThat(expiries.all()).hasSize(1);
    changeDefinition("def-groups", t -> t.put("filter", filter));
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(10), 0))).isEqualTo(1);
    assertThat(member(ENGINEERING, GEORGE)).isFalse();

    // A group deleted in the directory: its end dates are dropped, each recorded.
    addUntil(DAVE, TODAY.plusDays(3));
    directory.delete(ENGINEERING);
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(1), 0))).isZero();
    assertThat(expiries.all()).isEmpty();
    JsonNode dropped = body(login("admin").get("/api/admin/audit?action=group.membership-end-date")).get("events").get(0);
    assertThat(dropped.get("actor").get("type").asString()).isEqualTo("system");
    assertThat(dropped.get("details").get("member").asString()).isEqualTo(DAVE);
    assertThat(dropped.get("details").get("why").asString()).isEqualTo("group deleted");
    assertThat(dropped.get("details").get("until.old").asString()).isEqualTo(TODAY.plusDays(3).toString());
  }

  @Test
  void anApprovalTheDirectoryMadeKeepsItsEndDateThoughItsAnswerWasLost() throws Exception {
    // Bob, not Dave: the membership-expired events are counted per member by GroupsTest, in the same context.
    MvcResult asked = login("bob").post("/api/groups/def-groups/requests" + q(ENGINEERING), Map.of("reason", "On call", "until",
        TODAY.plusDays(5).toString()));
    assertThat(status(asked)).isEqualTo(201);
    String id = body(asked).get("id").asString();
    // The directory adds Bob, but its answer doesn't arrive.
    AtomicBoolean lose = new AtomicBoolean(true);
    java.util.concurrent.atomic.AtomicInteger lost = new java.util.concurrent.atomic.AtomicInteger();
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processModifyResult(InMemoryInterceptedModifyResult result) {
        if (lose.get() && result.getRequest().getDN().equalsIgnoreCase(ENGINEERING)) {
          lost.incrementAndGet();
          result.setResult(new LDAPResult(result.getMessageID(), ResultCode.OTHER, "The connection was reset", null, (String[]) null, (com.unboundid.ldap.sdk.Control[]) null));
        }
      }
    });

    MvcResult approved = login("carol").post("/api/groups/requests/" + id + "/approve", Map.of());
    lose.set(false);
    assertThat(lost.get()).as("answers lost").isPositive();

    // Before: the request was opened again, the end date taken back, and Bob was a member for good.
    assertThat(status(approved)).as(approved.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(requests.find(id).status()).isEqualTo(AccessRequests.APPROVED);
    assertThat(member(ENGINEERING, BOB)).isTrue();
    assertThat(until(ENGINEERING, BOB)).isEqualTo(TODAY.plusDays(5).toString());
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(6), 0))).isEqualTo(1);
    assertThat(member(ENGINEERING, BOB)).isFalse();
  }

  @Test
  void approvingARequestOfSomeoneAddedSinceLeavesTheirMembershipAsItIs() throws Exception {
    Client admin = login("admin");
    // George asks for five days; an owner then adds him for twenty: approving the old request keeps the twenty (GRP-16).
    String first = body(login("george").post("/api/groups/def-groups/requests" + q(ENGINEERING), Map.of("reason", "On call", "until",
        TODAY.plusDays(5).toString()))).get("id").asString();
    addUntil(GEORGE, TODAY.plusDays(20));
    MvcResult approved = login("carol").post("/api/groups/requests/" + first + "/approve", Map.of());
    assertThat(status(approved)).as(approved.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(requests.find(first).status()).isEqualTo(AccessRequests.APPROVED);
    assertThat(until(ENGINEERING, GEORGE)).isEqualTo(TODAY.plusDays(20).toString());

    // Removed, he asks again for five days; an editor then adds him for good: the approval gives him no end date.
    assertThat(status(admin.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("add", List.of(), "remove", List.of(GEORGE)))))
        .isEqualTo(200);
    String second = body(login("george").post("/api/groups/def-groups/requests" + q(ENGINEERING), Map.of("reason", "On call", "until",
        TODAY.plusDays(5).toString()))).get("id").asString();
    assertThat(status(admin.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("add", List.of(GEORGE), "remove", List.of()))))
        .isEqualTo(200);
    assertThat(status(login("carol").post("/api/groups/requests/" + second + "/approve", Map.of()))).isEqualTo(200);
    assertThat(until(ENGINEERING, GEORGE)).isNull();
    // Before, the run five days on removed him.
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(6), 0))).isZero();
    assertThat(member(ENGINEERING, GEORGE)).isTrue();
    // Removed again, for the other tests.
    admin.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("add", List.of(), "remove", List.of(GEORGE)));
  }

  @Test
  void anApprovalTheDirectoryRefusedIsOpenAgainWithoutAnEndDate() throws Exception {
    String id = body(login("dave").post("/api/groups/def-groups/requests" + q(ENGINEERING), Map.of("reason", "On call", "until",
        TODAY.plusDays(5).toString()))).get("id").asString();
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processModifyRequest(InMemoryInterceptedModifyRequest request) throws LDAPException {
        if (request.getRequest().getDN().equalsIgnoreCase(ENGINEERING)) throw new LDAPException(ResultCode.UNWILLING_TO_PERFORM, "Not now");
      }
    });

    MvcResult approved = login("carol").post("/api/groups/requests/" + id + "/approve", Map.of());

    assertThat(status(approved)).isNotEqualTo(200);
    assertThat(requests.find(id).pending()).isTrue();
    assertThat(member(ENGINEERING, DAVE)).isFalse();
    assertThat(expiries.all()).isEmpty();
  }

  @Test
  void oneRecordThatCantBeReadDoesNotStopTheRun() throws Exception {
    directory.modify(ENGINEERING, List.of(new Modification(ModificationType.ADD, "member", GEORGE)));
    String at = Instant.now().toString();
    List<MembershipExpiries.Expiry> records = new ArrayList<>();
    // A record damaged by hand (a date that isn't one), ahead of one that is due.
    records.add(new MembershipExpiries.Expiry("def-groups", ENGINEERING, "engineering", ALICE, "the end of the month", "carol", at, null));
    records.add(new MembershipExpiries.Expiry("def-groups", ENGINEERING, "engineering", GEORGE, TODAY.plusDays(1).toString(), "carol", at, null));
    expiries.set(records);

    // Before: the damaged record stopped the run, and nobody's membership ended.
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(2), 0))).isEqualTo(1);
    assertThat(member(ENGINEERING, GEORGE)).isFalse();
    assertThat(member(ENGINEERING, ALICE)).isTrue();
  }
}
