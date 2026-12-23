package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.Control;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.controls.AssertionRequestControl;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.DirectoryEntry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Two people changing the same entry (ENT-11, GRP-15, ENT-23): a save made from an older read is
 * refused rather than putting back the values its editor saw; a change made between the portal's
 * read and its write is not overwritten; two owners removing each other leave the group an owner;
 * a change of values that would take the entry out of its directory is refused like any update.
 */
class ConcurrentEditsTest extends ApiTestSupport {
  static final String ENGINEERING = "cn=engineering,ou=groups," + B;
  static final String ADMIN = "uid=admin,ou=people," + B;
  static final String CAROL = "uid=carol,ou=people," + B;
  static final String BOB = "uid=bob,ou=people," + B;
  static final String FATIMA = "uid=fatima,ou=people," + B;

  @Autowired LdapDirectory directory;

  private MvcResult put(Client c, String url, Object body, String ifMatch) throws Exception {
    var req = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(java.net.URI.create(url));
    if (ifMatch != null) req.header("If-Match", ifMatch);
    return c.send(json(req, body));
  }

  private DirectoryEntry read(String dn) {
    return directory.get(dn, List.of("*"));
  }

  /** Runs {@code concurrently} (once) when the portal is about to write {@code dn}, as if someone else got there first. */
  private void beforeTheWriteOf(String dn, Runnable concurrently) {
    AtomicBoolean done = new AtomicBoolean();
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processModifyRequest(InMemoryInterceptedModifyRequest request) {
        if (request.getRequest().getDN().equalsIgnoreCase(dn) && done.compareAndSet(false, true)) concurrently.run();
      }
    });
  }

  private void changeDefinition(String id, Consumer<ObjectNode> change) {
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
  void aSaveFromAnOlderReadIsRefusedInsteadOfPuttingBackWhatItsEditorSaw() throws Exception {
    Client erin = login("erin"); // hr: write on Staff
    Client admin = login("admin");
    String url = "/api/directories/staff/entry" + q(ALICE);

    // Erin opens Alice's entry: its version is in the body and the ETag.
    MvcResult opened = erin.get(url);
    assertThat(status(opened)).isEqualTo(200);
    String erinsVersion = body(opened).get("version").asString();
    assertThat(erinsVersion).isNotBlank();
    assertThat(opened.getResponse().getHeader("ETag")).isEqualTo("\"" + erinsVersion + "\"");

    // The administrator changes the title meanwhile.
    MvcResult adminSaved = put(admin, url, Map.of("values", Map.of("title", "Principal Engineer")), "\"" + erinsVersion + "\"");
    assertThat(status(adminSaved)).as(error(adminSaved)).isEqualTo(200);
    String now = body(adminSaved).get("version").asString();
    assertThat(now).isNotEqualTo(erinsVersion);
    assertThat(adminSaved.getResponse().getHeader("ETag")).isEqualTo("\"" + now + "\"");

    // Erin saves her form, which still holds the old title: refused, and the title stays.
    MvcResult stale = put(erin, url, Map.of("values", Map.of("title", "Senior Software Engineer", "telephoneNumber", List.of("+1 555 0100"))),
        "\"" + erinsVersion + "\"");
    assertThat(status(stale)).as(error(stale)).isEqualTo(412);
    assertThat(body(stale).get("code").asString()).isEqualTo("entry_changed");
    assertThat(read(ALICE).values("title")).containsExactly("Principal Engineer");
    assertThat(read(ALICE).values("telephoneNumber")).doesNotContain("+1 555 0100");

    // With the current version (also given weak, as a compressing proxy sends it back), it is saved.
    assertThat(status(put(erin, url, Map.of("values", Map.of("telephoneNumber", List.of("+1 555 0100"))), "W/\"" + now + "\""))).isEqualTo(200);
    // Clients that don't send If-Match (imports, older scripts) save as before.
    assertThat(status(put(erin, url, Map.of("values", Map.of("title", "Staff Engineer")), null))).isEqualTo(200);
    assertThat(status(put(erin, url, Map.of("values", Map.of("title", "Staff Engineer II")), "*"))).isEqualTo(200);
    assertThat(status(put(erin, url, Map.of("values", Map.of("title", "x")), "\"a\", \"b\""))).isEqualTo(400);

    // Self service: the user's own entries carry their version, and a stale save is refused the same way.
    Client alice = login("alice");
    JsonNode staff = null;
    for (JsonNode r : body(alice.get("/api/me/entries"))) {
      if (r.get("definition").get("id").asString().equals("def-staff")) staff = r;
    }
    assertThat(staff).isNotNull();
    String mine = staff.get("entries").get(0).get("version").asString();
    assertThat(status(put(admin, url, Map.of("values", Map.of("title", "Staff Engineer III")), null))).isEqualTo(200);
    MvcResult selfStale = put(alice, "/api/me/def-staff/entry" + q(ALICE), Map.of("values", Map.of("mobile", List.of("+1 555 0199"))), "\"" + mine + "\"");
    assertThat(status(selfStale)).as(error(selfStale)).isEqualTo(412);
    assertThat(read(ALICE).values("mobile")).doesNotContain("+1 555 0199");
  }

  /**
   * P2-TEST-13: the test above puts the two saves one after the other, and the tests below slip
   * the second change in at the one point they chose. Here two saves made from the same read are
   * sent at the same moment from two threads, twenty times over: each time one is saved and the
   * other refused, and the entry holds what the saved one sent. Two that both answered 200 would
   * be a change lost without a word.
   */
  @Test
  void twoSavesFromTheSameReadSentAtTheSameMomentAreSavedOnceAndRefusedOnce() throws Exception {
    Client erin = login("erin"); // hr: write on Staff
    Client admin = login("admin");
    String url = "/api/directories/staff/entry" + q(ALICE);
    List<String> titleBefore = read(ALICE).values("title");
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    Map<Integer, Integer> refusals = new java.util.TreeMap<>();
    try {
      for (int round = 0; round < 20; round++) {
        String version = body(admin.get(url)).get("version").asString();
        String ifMatch = "\"" + version + "\"";
        String erins = "Erin's title " + round;
        String admins = "The administrator's title " + round;
        java.util.concurrent.CyclicBarrier together = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.Future<MvcResult> first = pool.submit(() -> {
          together.await(10, java.util.concurrent.TimeUnit.SECONDS);
          return put(erin, url, Map.of("values", Map.of("title", erins)), ifMatch);
        });
        java.util.concurrent.Future<MvcResult> second = pool.submit(() -> {
          together.await(10, java.util.concurrent.TimeUnit.SECONDS);
          return put(admin, url, Map.of("values", Map.of("title", admins)), ifMatch);
        });
        MvcResult erinsAnswer = first.get(30, java.util.concurrent.TimeUnit.SECONDS);
        MvcResult adminsAnswer = second.get(30, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(List.of(status(erinsAnswer), status(adminsAnswer))).as("round %d: %s / %s", round, error(erinsAnswer), error(adminsAnswer))
            .containsOnlyOnce(200);
        // The other is refused in one of the two ways there are: its version was already old when
        // it was looked at (412), or the entry changed between that look and the write (409).
        MvcResult refused = status(erinsAnswer) == 200 ? adminsAnswer : erinsAnswer;
        assertThat(status(refused)).as("round %d: %s", round, error(refused)).isIn(409, 412);
        assertThat(body(refused).get("code").asString()).isEqualTo(status(refused) == 412 ? "entry_changed" : "CHANGED");
        refusals.merge(status(refused), 1, Integer::sum);
        assertThat(read(ALICE).values("title")).as("round %d", round).containsExactly(status(erinsAnswer) == 200 ? erins : admins);
      }
      System.out.println("ConcurrentEditsTest: 20 pairs of saves sent at once, refusals by status: " + refusals);
    } finally {
      pool.shutdownNow();
      directory.modify(ALICE, List.of(titleBefore.isEmpty() ? new Modification(ModificationType.REPLACE, "title")
          : new Modification(ModificationType.REPLACE, "title", titleBefore.toArray(String[]::new))));
    }
  }

  /** An attribute's values in an entry as the API returned it (attribute names in any case). */
  private static List<String> values(JsonNode entry, String attribute) {
    for (var e : entry.get("attributes").properties()) {
      if (e.getKey().equalsIgnoreCase(attribute)) return e.getValue().valueStream().map(JsonNode::asString).toList();
    }
    return List.of();
  }

  @Test
  void theFormsSaveOverAFieldSomeoneElseChangedIsRefusedNamingItAndOtherFieldsSave() throws Exception {
    Client erin = login("erin");
    Client admin = login("admin");
    String url = "/api/directories/staff/entry" + q(ALICE);
    // Erin's form opens with Alice's title and phone numbers.
    JsonNode opened = body(erin.get(url));
    List<String> title = values(opened, "title");
    List<String> phones = values(opened, "telephoneNumber");
    assertThat(title).containsExactly("Senior Software Engineer");

    // The administrator changes the title meanwhile.
    assertThat(status(put(admin, url, Map.of("values", Map.of("title", "Principal Engineer")), null))).isEqualTo(200);

    // Erin's change of the title is refused, naming the field: hers was made from the old title.
    MvcResult r = put(erin, url, Map.of("values", Map.of("title", "Staff Engineer"), "expected", Map.of("title", title)), null);
    assertThat(status(r)).as(error(r)).isEqualTo(412);
    assertThat(body(r).get("code").asString()).isEqualTo("entry_changed");
    assertThat(body(r).get("error").asString()).contains("Job title");
    assertThat(body(r).get("details").has("title")).isTrue();
    assertThat(read(ALICE).values("title")).containsExactly("Principal Engineer");

    // A change of a field nobody else touched is saved, and keeps the administrator's title.
    List<String> newPhones = new java.util.ArrayList<>(phones);
    newPhones.add("+1 555 0100");
    MvcResult saved = put(erin, url, Map.of("values", Map.of("telephoneNumber", newPhones), "expected", Map.of("telephoneNumber", phones)), null);
    assertThat(status(saved)).as(error(saved)).isEqualTo(200);
    assertThat(read(ALICE).values("telephoneNumber")).contains("+1 555 0100");
    assertThat(read(ALICE).values("title")).containsExactly("Principal Engineer");

    // Self service: the same, on the user's own entry.
    Client alice = login("alice");
    String mine = "/api/me/def-staff/entry" + q(ALICE);
    List<String> mobiles = read(ALICE).values("mobile");
    assertThat(status(put(admin, url, Map.of("values", Map.of("mobile", List.of("+1 555 0177"))), null))).isEqualTo(200);
    MvcResult self = put(alice, mine, Map.of("values", Map.of("mobile", List.of("+1 555 0199")), "expected", Map.of("mobile", mobiles)), null);
    assertThat(status(self)).as(error(self)).isEqualTo(412);
    assertThat(read(ALICE).values("mobile")).containsExactly("+1 555 0177");
  }

  @Test
  void membersSomeoneElseAddedOrRemovedWhileTheFormWasOpenStayAsTheyLeftThem() throws Exception {
    Client admin = login("admin");
    String url = "/api/directories/groups/entry" + q(ENGINEERING);
    List<String> opened = values(body(admin.get(url)), "member");
    assertThat(opened).contains(ALICE, CAROL, FATIMA);

    // Meanwhile someone adds Bob and removes Carol.
    directory.modify(ENGINEERING, List.of(new Modification(ModificationType.ADD, "member", BOB), new Modification(ModificationType.DELETE, "member", CAROL)));

    // The form removes Fatima: it sends the list it shows, without her, and the list it opened with.
    List<String> edited = opened.stream().filter(m -> !m.equalsIgnoreCase(FATIMA)).toList();
    MvcResult r = put(admin, url, Map.of("values", Map.of("member", edited), "expected", Map.of("member", opened)), null);

    // Before: Bob was removed again and Carol put back.
    assertThat(status(r)).as(error(r)).isEqualTo(200);
    assertThat(read(ENGINEERING).values("member")).containsExactlyInAnyOrder(ALICE, BOB);
  }

  @Test
  void aChangeMadeBetweenThePortalsReadAndItsWriteIsNotOverwritten() throws Exception {
    assertThat(directory.supportsAssertions()).isTrue();
    beforeTheWriteOf(ALICE, () -> directory.modify(ALICE, List.of(new Modification(ModificationType.REPLACE, "title", "Changed meanwhile"))));

    MvcResult r = put(login("erin"), "/api/directories/staff/entry" + q(ALICE), Map.of("values", Map.of("title", "Staff Engineer")), null);

    // Before: the portal replaced the title it had read, and the other change was lost.
    assertThat(status(r)).as(error(r)).isEqualTo(409);
    assertThat(body(r).get("code").asString()).isEqualTo("CHANGED");
    assertThat(read(ALICE).values("title")).containsExactly("Changed meanwhile");
  }

  @Test
  void anAssertionTheDirectoryDoesntMatchIsRetriedOnTheDirectoryAloneWhenNothingChanged() throws Exception {
    // A directory whose matching rules disagree with a value as it returned it: the first,
    // value-asserting write is refused although nobody changed anything.
    List<String> assertions = new CopyOnWriteArrayList<>();
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processModifyRequest(InMemoryInterceptedModifyRequest request) throws LDAPException {
        if (!request.getRequest().getDN().equalsIgnoreCase(ALICE)) return;
        for (Control c : request.getRequest().getControls()) {
          if (c.getOID().equals("1.3.6.1.1.12")) assertions.add(new AssertionRequestControl(c).getFilter().toString());
        }
        if (assertions.size() == 1) throw new LDAPException(ResultCode.ASSERTION_FAILED);
      }
    });

    MvcResult r = put(login("erin"), "/api/directories/staff/entry" + q(ALICE), Map.of("values", Map.of("title", "Staff Engineer")), null);

    assertThat(status(r)).as(error(r)).isEqualTo(200);
    assertThat(read(ALICE).values("title")).containsExactly("Staff Engineer");
    assertThat(assertions).hasSize(2);
    assertThat(assertions.get(0)).contains("(title=Senior Software Engineer)");
    assertThat(assertions.get(1)).doesNotContain("title");
  }

  @Test
  void twoOwnersRemovingEachOtherAtOnceLeaveTheGroupWithAnOwner() throws Exception {
    changeDefinition("def-groups", tree -> tree.withObject("groups").put("ownersManageOwners", true));
    // The administrator removes Carol just as Carol's removal of the administrator reaches the directory.
    beforeTheWriteOf(ENGINEERING, () -> directory.modify(ENGINEERING, List.of(new Modification(ModificationType.DELETE, "owner", CAROL))));

    MvcResult r = login("carol").post("/api/groups/def-groups/owners" + q(ENGINEERING), Map.of("add", List.of(), "remove", List.of(ADMIN)));

    // Before: both removals were made, and the group had no owner left.
    assertThat(status(r)).as(error(r)).isEqualTo(400);
    assertThat(r.getResponse().getContentAsString()).contains("at least one value");
    assertThat(read(ENGINEERING).values("owner")).containsExactly(ADMIN);
  }

  @Test
  void ownersStillRemoveEachOtherOneAtATime() throws Exception {
    changeDefinition("def-groups", tree -> tree.withObject("groups").put("ownersManageOwners", true));
    MvcResult r = login("carol").post("/api/groups/def-groups/owners" + q(ENGINEERING), Map.of("add", List.of(), "remove", List.of(ADMIN)));
    assertThat(status(r)).as(error(r)).isEqualTo(200);
    assertThat(read(ENGINEERING).values("owner")).containsExactly(CAROL);
    // Another removal arriving meanwhile that leaves an owner is no reason to refuse.
    MvcResult add = login("carol").post("/api/groups/def-groups/owners" + q(ENGINEERING), Map.of("add", List.of(ADMIN, FATIMA), "remove", List.of()));
    assertThat(status(add)).as(error(add)).isEqualTo(200);
    beforeTheWriteOf(ENGINEERING, () -> directory.modify(ENGINEERING, List.of(new Modification(ModificationType.DELETE, "owner", FATIMA))));
    MvcResult again = login("carol").post("/api/groups/def-groups/owners" + q(ENGINEERING), Map.of("add", List.of(), "remove", List.of(ADMIN)));
    assertThat(status(again)).as(error(again)).isEqualTo(200);
    assertThat(read(ENGINEERING).values("owner")).containsExactly(CAROL);
  }

  @Test
  void addingValuesThatWouldTakeAnEntryOutOfItsDirectoryIsRefused() throws Exception {
    changeDefinition("def-groups", tree -> tree.put("filter", "(&(objectClass=groupOfNames)(!(member=" + BOB + ")))"));
    Client carol = login("carol"); // owns engineering

    MvcResult r = carol.post("/api/groups/def-groups/members" + q(ENGINEERING), Map.of("add", List.of(BOB), "remove", List.of()));

    // Before: the member was added, and the group left the Groups directory.
    assertThat(status(r)).as(error(r)).isEqualTo(400);
    assertThat(body(r).get("error").asString()).contains("no longer belong");
    assertThat(read(ENGINEERING).values("member")).doesNotContain(BOB);
    // Changes that keep it in the directory are made as before.
    MvcResult removed = carol.post("/api/groups/def-groups/members" + q(ENGINEERING), Map.of("add", List.of(), "remove", List.of(FATIMA)));
    assertThat(status(removed)).as(error(removed)).isEqualTo(200);
    assertThat(read(ENGINEERING).values("member")).doesNotContain(FATIMA);
  }

  private static String error(MvcResult r) throws Exception {
    return r.getResponse().getContentAsString();
  }
}
