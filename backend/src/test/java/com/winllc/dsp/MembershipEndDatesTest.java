package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyResult;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.LDAPResult;
import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.unboundid.ldap.sdk.RDN;
import com.unboundid.ldap.sdk.ResultCode;
import com.winllc.dsp.groups.AccessRequests;
import com.winllc.dsp.groups.GroupAccessJobs;
import com.winllc.dsp.groups.MembershipExpiries;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.FormDefinition;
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
 * when the directory's answer to a change is lost. And they follow a member or a group whose DN
 * changes: renamed outside the portal, or below an entry renamed in it (P2-GRP-05).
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

  /** The newest {@code group.membership-end-date} events, as an administrator sees them. */
  JsonNode endDateEvents() throws Exception {
    return body(login("admin").get("/api/admin/audit?action=group.membership-end-date")).get("events");
  }

  /** Those of them since {@code start} that record an end date dropped or moved by the system (they say why). */
  List<String> systemEndDateEventsSince(Instant start) throws Exception {
    List<String> out = new ArrayList<>();
    for (JsonNode event : endDateEvents()) {
      if (event.get("details").has("why") && !Instant.parse(event.get("time").asString()).isBefore(start)) out.add(event.toString());
    }
    return out;
  }

  /** P2-GRP-05: a move between organizational units outside the portal (a change of department) no longer ends the end date. */
  @Test
  void anEndDateFollowsAMemberRenamedOutsideThePortal() throws Exception {
    addUntil(GEORGE, TODAY.plusDays(3));
    // The record carries the member's stable id (the embedded directory gives entryUUID).
    assertThat(expiries.find("def-groups", ENGINEERING, GEORGE).memberId()).startsWith("entryUUID=");

    // George is renamed with another tool; the directory rewrites the group's reference to him (referential integrity).
    String renamed = directory.rename(GEORGE, new RDN("uid", "george.g"));
    directory.modify(ENGINEERING, List.of(new Modification(ModificationType.DELETE, "member", GEORGE), new Modification(ModificationType.ADD, "member", renamed)));

    // Before: the hourly run found "uid=george" gone from the group and forgot the end date, without a word; he stayed for good.
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(1), 0))).isZero();
    assertThat(expiries.find("def-groups", ENGINEERING, GEORGE)).isNull();
    assertThat(until(ENGINEERING, renamed)).isEqualTo(TODAY.plusDays(3).toString());
    JsonNode moved = endDateEvents().get(0);
    assertThat(moved.get("actor").get("type").asString()).isEqualTo("system");
    assertThat(moved.get("details").get("member").asString()).isEqualTo(renamed);
    assertThat(moved.get("details").get("previousMember").asString()).isEqualTo(GEORGE);
    assertThat(moved.get("details").get("why").asString()).isEqualTo("member renamed in the directory");

    // And the membership ends on its day, under the new DN.
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(4), 0))).isEqualTo(1);
    assertThat(member(ENGINEERING, renamed)).isFalse();
    assertThat(expiries.all()).isEmpty();
  }

  /** P2-GRP-05: an end date that is forgotten because the member left another way is on record. */
  @Test
  void anEndDateDroppedBecauseTheMemberLeftElsewhereIsAudited() throws Exception {
    addUntil(GEORGE, TODAY.plusDays(3));
    directory.modify(ENGINEERING, List.of(new Modification(ModificationType.DELETE, "member", GEORGE)));

    assertThat(jobs.expireMemberships(at(TODAY.plusDays(1), 0))).isZero();
    assertThat(expiries.all()).isEmpty();
    JsonNode dropped = endDateEvents().get(0);
    assertThat(dropped.get("actor").get("type").asString()).isEqualTo("system");
    assertThat(dropped.get("details").get("member").asString()).isEqualTo(GEORGE);
    assertThat(dropped.get("details").get("why").asString()).isEqualTo("member no longer in the group");
    assertThat(dropped.get("details").get("until.old").asString()).isEqualTo(TODAY.plusDays(3).toString());
  }

  /** A rename in the portal leaves the end date under both DNs for a while: letting go of the old one is not a drop. */
  @Test
  void theOldHalfOfARenameInThePortalGoesWithoutADropOnRecord() throws Exception {
    Instant start = Instant.now().minusMillis(1);
    addUntil(GEORGE, TODAY.plusDays(3));
    MvcResult george = login("admin").put("/api/directories/staff/entry" + q(GEORGE), Map.of("values", Map.of("uid", List.of("george.g"))));
    assertThat(status(george)).as(george.getResponse().getContentAsString()).isEqualTo(200);
    String renamed = body(george).get("dn").asString();
    directory.modify(ENGINEERING, List.of(new Modification(ModificationType.DELETE, "member", GEORGE), new Modification(ModificationType.ADD, "member", renamed)));

    assertThat(jobs.expireMemberships(at(TODAY.plusDays(1), 0))).isZero();
    assertThat(expiries.all()).extracting(MembershipExpiries.Expiry::member).containsExactly(renamed);
    assertThat(systemEndDateEventsSince(start)).isEmpty();
  }

  /**
   * Found in review of P2-GRP-05: after a rename in the portal the end date is kept under both DNs.
   * Clearing it (or removing the member) forgot only the record named, and the hourly run then
   * "followed" the other half to the member's current DN: the end date came back, and the member
   * was removed on a day the owner had taken away.
   */
  @Test
  void anEndDateClearedAfterARenameInThePortalStaysCleared() throws Exception {
    Instant start = Instant.now().minusMillis(1);
    addUntil(GEORGE, TODAY.plusDays(3));
    addUntil(BOB, TODAY.plusDays(3));
    Client admin = login("admin");
    String george = body(admin.put("/api/directories/staff/entry" + q(GEORGE), Map.of("values", Map.of("uid", List.of("george.g"))))).get("dn").asString();
    String bob = body(admin.put("/api/directories/staff/entry" + q(BOB), Map.of("values", Map.of("uid", List.of("bob.b"))))).get("dn").asString();
    directory.modify(ENGINEERING, List.of(new Modification(ModificationType.DELETE, "member", GEORGE), new Modification(ModificationType.ADD, "member", george),
        new Modification(ModificationType.DELETE, "member", BOB), new Modification(ModificationType.ADD, "member", bob)));
    assertThat(expiries.all()).hasSize(4);

    // The owner clears George's end date, and takes Bob out and puts him back without one.
    Client carol = login("carol");
    assertThat(status(carol.post("/api/groups/def-groups/members/until" + q(ENGINEERING), Map.of("member", george)))).isEqualTo(200);
    String members = "/api/groups/def-groups/members" + q(ENGINEERING);
    assertThat(status(carol.post(members, Map.of("add", List.of(), "remove", List.of(bob))))).isEqualTo(200);
    assertThat(status(carol.post(members, Map.of("add", List.of(bob), "remove", List.of())))).isEqualTo(200);
    assertThat(expiries.all()).isEmpty();

    assertThat(jobs.expireMemberships(at(TODAY.plusDays(1), 0))).isZero();
    assertThat(until(ENGINEERING, george)).isNull();
    assertThat(until(ENGINEERING, bob)).isNull();
    assertThat(systemEndDateEventsSince(start)).isEmpty();
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(4), 0))).isZero();
    assertThat(member(ENGINEERING, george)).isTrue();
    assertThat(member(ENGINEERING, bob)).isTrue();
  }

  /**
   * Found in review of P2-GRP-05: when the search for the member's stable id failed (a time-out, a
   * limit), that counted as "the member is gone" and the end date was dropped: the membership the
   * end date was for then never ended. It is kept and looked at again at the next run.
   */
  @Test
  void anEndDateIsKeptWhileTheDirectoryCannotSayWhereTheMemberWent() throws Exception {
    Instant start = Instant.now().minusMillis(1);
    addUntil(GEORGE, TODAY.plusDays(3));
    String renamed = directory.rename(GEORGE, new RDN("uid", "george.g"));
    directory.modify(ENGINEERING, List.of(new Modification(ModificationType.DELETE, "member", GEORGE), new Modification(ModificationType.ADD, "member", renamed)));
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest request) throws LDAPException {
        if (request.getRequest().getFilter().toString().contains("entryUUID=")) throw new LDAPException(ResultCode.BUSY, "try again later");
      }
    });
    try {
      assertThat(jobs.expireMemberships(at(TODAY.plusDays(1), 0))).isZero();
      MembershipExpiries.Expiry kept = expiries.find("def-groups", ENGINEERING, GEORGE);
      assertThat(kept).as("the end date, while the directory cannot be asked").isNotNull();
      assertThat(kept.until()).isEqualTo(TODAY.plusDays(3).toString());
      assertThat(systemEndDateEventsSince(start)).isEmpty();
    } finally {
      embedded.intercept(null);
    }
    // The directory answers again: the end date follows him, and ends his membership on its day.
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(1), 1))).isZero();
    assertThat(until(ENGINEERING, renamed)).isEqualTo(TODAY.plusDays(3).toString());
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(4), 0))).isEqualTo(1);
    assertThat(member(ENGINEERING, renamed)).isFalse();
  }

  /**
   * P2-GRP-08: a removal that failed because the directory did not answer said nothing about the
   * membership, yet it was held against the record like a refusal: the member stayed for another
   * 24 hours although the job runs every hour. And the group's other due members each waited for
   * the same time-out in turn. Now the run leaves the group, and the next run removes them all.
   */
  @Test
  void aRemovalTheDirectoryDidNotAnswerIsTriedAgainAtTheNextRun() throws Exception {
    addUntil(GEORGE, TODAY.plusDays(1));
    addUntil(DAVE, TODAY.plusDays(1));
    List<String> asked = new ArrayList<>();
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processModifyRequest(InMemoryInterceptedModifyRequest request) throws LDAPException {
        for (Modification m : request.getRequest().getModifications()) asked.addAll(List.of(m.getValues()));
        throw new LDAPException(ResultCode.UNAVAILABLE, "shutting down");
      }
    });
    try {
      assertThat(jobs.expireMemberships(at(TODAY.plusDays(2), 0))).isZero();
    } finally {
      embedded.intercept(null);
    }
    assertThat(asked.stream().map(String::toLowerCase).distinct()).as("the run left the group at the first member it could not remove").hasSize(1);
    assertThat(expiries.find("def-groups", ENGINEERING, GEORGE).lastAttempt()).isNull();
    assertThat(expiries.find("def-groups", ENGINEERING, DAVE).lastAttempt()).isNull();

    // An hour later the directory answers: both are removed. Before, both waited a day.
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(2), 1))).isEqualTo(2);
    assertThat(member(ENGINEERING, GEORGE)).isFalse();
    assertThat(member(ENGINEERING, DAVE)).isFalse();
  }

  /** P2-GRP-08, the other half: what the directory refuses would be refused again an hour later, and still waits a day. */
  @Test
  void aRemovalTheDirectoryRefusesIsNotTriedEveryHour() throws Exception {
    addUntil(GEORGE, TODAY.plusDays(1));
    AtomicBoolean refuse = new AtomicBoolean(true);
    List<String> asked = new ArrayList<>();
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processModifyRequest(InMemoryInterceptedModifyRequest request) throws LDAPException {
        asked.add(request.getRequest().getDN());
        if (refuse.get()) throw new LDAPException(ResultCode.CONSTRAINT_VIOLATION, "refused");
      }
    });
    try {
      assertThat(jobs.expireMemberships(at(TODAY.plusDays(2), 0))).isZero();
      assertThat(expiries.find("def-groups", ENGINEERING, GEORGE).lastAttempt()).isNotNull();
      int before = asked.size();
      refuse.set(false);
      assertThat(jobs.expireMemberships(at(TODAY.plusDays(2), 1))).isZero();
      assertThat(asked).hasSize(before);
      assertThat(jobs.expireMemberships(at(TODAY.plusDays(3), 1))).isEqualTo(1);
    } finally {
      embedded.intercept(null);
    }
    assertThat(member(ENGINEERING, GEORGE)).isFalse();
  }

  /**
   * P2-GRP-05: an organizational unit renamed in the portal takes its groups' end dates and open
   * requests along. Before, only a renamed group's own records moved: these stayed under DNs that
   * no longer exist, the end dates were dropped as "group deleted" and the requests waited for good.
   */
  @Test
  void endDatesAndRequestsFollowAGroupBelowARenamedUnit() throws Exception {
    Instant start = Instant.now().minusMillis(1);
    String projects = "ou=projects,ou=groups," + B;
    String apollo = "cn=apollo," + projects;
    directory.add(projects, Map.of("objectClass", List.of("top", "organizationalUnit"), "ou", List.of("projects")));
    directory.add(apollo, Map.of("objectClass", List.of("top", "groupOfNames"), "cn", List.of("apollo"), "member", List.of(BOB),
        "owner", List.of("uid=carol,ou=people," + B)));
    // Groups are shown in the units below ou=groups too, and the units themselves can be edited.
    changeDefinition("def-groups", t -> t.put("scope", "sub"));
    store.update(d -> {
      ObjectNode form = mapper.valueToTree(d.forms.stream().filter(f -> f.id().equals("form-group")).findFirst().orElseThrow());
      form.put("id", "form-unit").put("name", "Unit").put("rdnAttribute", "ou");
      form.putArray("objectClasses").add("top").add("organizationalUnit");
      ObjectNode ou = (ObjectNode) form.get("fields").get(0).deepCopy();
      ou.put("id", "f-ou").put("attribute", "ou").put("label", "Unit");
      form.putArray("fields").add(ou);
      d.forms.add(mapper.treeToValue(form, FormDefinition.class));
      ObjectNode def = mapper.valueToTree(d.definitions.stream().filter(x -> x.id().equals("def-groups")).findFirst().orElseThrow());
      def.put("id", "def-units").put("name", "Units").put("slug", "units").put("formId", "form-unit").put("scope", "one")
          .put("titleAttribute", "ou").put("filter", "(objectClass=organizationalUnit)");
      def.remove("groups");
      def.remove("selfMatch");
      def.putArray("listAttributes").add("ou");
      def.putArray("searchAttributes").add("ou");
      d.definitions.add(mapper.treeToValue(def, DirectoryDefinition.class));
      return null;
    });
    MvcResult added = login("carol").post("/api/groups/def-groups/members" + q(apollo), Map.of("add", List.of(GEORGE), "remove", List.of(),
        "until", TODAY.plusDays(3).toString()));
    assertThat(status(added)).as(added.getResponse().getContentAsString()).isEqualTo(200);
    MvcResult asked = login("dave").post("/api/groups/def-groups/requests" + q(apollo), Map.of("reason", "please"));
    assertThat(status(asked)).as(asked.getResponse().getContentAsString()).isEqualTo(201);

    MvcResult renamed = login("admin").put("/api/directories/units/entry" + q(projects), Map.of("values", Map.of("ou", List.of("programs"))));
    assertThat(status(renamed)).as(renamed.getResponse().getContentAsString()).isEqualTo(200);
    String programs = body(renamed).get("dn").asString();
    String moved = "cn=apollo," + programs;
    assertThat(member(moved, GEORGE)).isTrue();

    assertThat(expiries.all()).extracting(MembershipExpiries.Expiry::groupDn).containsExactly(moved);
    assertThat(requests.pendingIn("def-groups", moved)).hasSize(1);
    assertThat(requests.pendingIn("def-groups", apollo)).isEmpty();
    // And the end date still ends the membership.
    assertThat(jobs.expireMemberships(at(TODAY.plusDays(4), 0))).isEqualTo(1);
    assertThat(member(moved, GEORGE)).isFalse();
    assertThat(systemEndDateEventsSince(start)).isEmpty();
  }

  /** P2-GRP-05: approving the request of someone renamed since adds them under the DN they have now. */
  @Test
  void aRequestOfSomeoneRenamedSinceAddsThemUnderTheirNewDn() throws Exception {
    MvcResult asked = login("dave").post("/api/groups/def-groups/requests" + q(ENGINEERING), Map.of("reason", "please"));
    assertThat(status(asked)).as(asked.getResponse().getContentAsString()).isEqualTo(201);
    String id = body(asked).get("id").asString();
    assertThat(requests.find(id).member()).isEqualTo(DAVE);
    MvcResult dave = login("admin").put("/api/directories/staff/entry" + q(DAVE), Map.of("values", Map.of("uid", List.of("dave.d"))));
    assertThat(status(dave)).as(dave.getResponse().getContentAsString()).isEqualTo(200);
    String renamed = body(dave).get("dn").asString();
    // Before: the request kept "uid=dave", and approving it tried to add a DN that no longer exists.
    assertThat(requests.find(id).member()).isEqualTo(renamed);
    assertThat(requests.find(id).requesterDn()).isEqualTo(renamed);
    MvcResult approved = login("carol").post("/api/groups/requests/" + id + "/approve", Map.of());
    assertThat(status(approved)).as(approved.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(member(ENGINEERING, renamed)).isTrue();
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
