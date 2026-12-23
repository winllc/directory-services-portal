package com.winllc.dsp.groups;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.LDAPException;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.config.PortalProperties;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * The end dates kept in a file are found through an index of their normalized DNs (GRP-03): it
 * must answer as the plain scan of every record did, whatever spelling a DN is given in.
 */
class MembershipExpiriesIndexTest {
  static final String B = "dc=example,dc=com";
  static final JsonMapper MAPPER = JsonMapper.builder().build();

  @TempDir Path dir;

  MembershipExpiries open() {
    PortalProperties props = new PortalProperties();
    props.setDataDir(dir.toString());
    return new MembershipExpiries(props, MAPPER, Cluster.standalone());
  }

  static MembershipExpiries.Expiry expiry(String def, String group, String member, String until) {
    return new MembershipExpiries.Expiry(def, group, "g", member, until, "admin", "2026-01-05T10:00:00Z", null);
  }

  @Test
  void aMembershipWrittenInAnotherSpellingIsTheSameRecord() {
    MembershipExpiries store = open();
    store.set(List.of(expiry("def-groups", "cn=Engineering, ou=Groups," + B, "UID=Dave,ou=people," + B, "2031-01-31")));
    store.set(List.of(expiry("def-groups", "CN=engineering,OU=groups," + B, "uid=dave, ou=People," + B, "2031-02-28")));

    assertThat(store.all()).hasSize(1);
    String group = "cn=ENGINEERING,ou=groups," + B;
    String dave = "uid=DAVE,ou=people," + B;
    assertThat(store.find("def-groups", group, dave).until()).isEqualTo("2031-02-28");
    assertThat(store.ofGroup("def-groups", group)).hasSize(1);
    assertThat(store.ofMember("def-groups", dave)).hasSize(1);
    assertThat(store.ofMemberAnywhere(dave)).hasSize(1);
    // Another definition's groups are other memberships.
    assertThat(store.find("def-other", group, dave)).isNull();
    assertThat(store.ofMember("def-other", dave)).isEmpty();
  }

  /** P2-GRP-05: the member's stable id stays with the record through a change of its end date, and survives a restart. */
  @Test
  void theMembersStableIdIsKeptWithTheRecord() {
    MembershipExpiries store = open();
    String group = "cn=sales,ou=groups," + B;
    String bob = "uid=bob,ou=people," + B;
    store.set(List.of(expiry("def-groups", group, bob, "2031-01-31").withMemberId("entryUUID=1b4e28ba-2fa1-11d2-883f-0016d3cca427")));
    // A new end date, written without the id (as the editor does when the directory didn't give it).
    store.set(List.of(expiry("def-groups", group, bob, "2031-02-28")));
    assertThat(store.find("def-groups", group, bob).memberId()).isEqualTo("entryUUID=1b4e28ba-2fa1-11d2-883f-0016d3cca427");
    assertThat(store.find("def-groups", group, bob).until()).isEqualTo("2031-02-28");

    // The hourly run gives a record its id later; one that went meanwhile is left alone.
    MembershipExpiries.Expiry dave = expiry("def-groups", group, "uid=dave,ou=people," + B, "2031-01-31");
    MembershipExpiries.Expiry gone = expiry("def-groups", group, "uid=george,ou=people," + B, "2031-01-31");
    store.set(List.of(dave));
    store.identify(java.util.Map.of(dave, "nsUniqueId=7c1b2a80-11e9-a2f3-b8e9c4d5", gone, "nsUniqueId=0"));
    assertThat(store.find("def-groups", group, dave.member()).memberId()).isEqualTo("nsUniqueId=7c1b2a80-11e9-a2f3-b8e9c4d5");
    assertThat(store.all()).hasSize(2);
    assertThat(open().find("def-groups", group, "UID=Dave,ou=people," + B).memberId()).isEqualTo("nsUniqueId=7c1b2a80-11e9-a2f3-b8e9c4d5");

    // The same end date under the member's new DN keeps it.
    assertThat(store.find("def-groups", group, bob).withMember("uid=bob.b,ou=people," + B).memberId()).startsWith("entryUUID=");
  }

  @Test
  void ofTwoRecordsForOneMembershipInOneChangeTheLastCounts() {
    MembershipExpiries store = open();
    store.set(List.of(expiry("def-groups", "cn=sales,ou=groups," + B, "uid=bob,ou=people," + B, "2031-01-31"),
        expiry("def-groups", "CN=Sales,ou=groups," + B, "UID=bob,ou=people," + B, "2031-03-31")));
    assertThat(store.all()).extracting(MembershipExpiries.Expiry::until).containsExactly("2031-03-31");
  }

  @Test
  void aRecordIsRemovedOnlyAsItWasRead() {
    MembershipExpiries store = open();
    MembershipExpiries.Expiry set = expiry("def-groups", "cn=sales,ou=groups," + B, "uid=bob,ou=people," + B, "2031-01-31");
    store.set(List.of(set));
    assertThat(store.remove(expiry("def-groups", "cn=sales,ou=groups," + B, "uid=bob,ou=people," + B, "2031-02-01"))).isFalse();
    assertThat(store.all()).hasSize(1);
    assertThat(store.remove(expiry("def-groups", "CN=Sales,ou=groups," + B, "uid=Bob,ou=people," + B, "2031-01-31"))).isTrue();
    assertThat(store.all()).isEmpty();
    assertThat(store.remove(set)).isFalse();
  }

  @Test
  void aFailedRemovalIsNotedAndKeptAfterARestart() {
    MembershipExpiries store = open();
    MembershipExpiries.Expiry set = expiry("def-groups", "cn=sales,ou=groups," + B, "uid=bob,ou=people," + B, "2031-01-31");
    store.set(List.of(set));
    store.attempted(set, Instant.parse("2031-02-01T03:00:00.123456Z"));
    assertThat(store.find("def-groups", "cn=sales,ou=groups," + B, "uid=bob,ou=people," + B).lastAttempt()).isEqualTo("2031-02-01T03:00:00.123Z");

    MembershipExpiries restarted = open();
    assertThat(restarted.find("def-groups", "CN=SALES,ou=groups," + B, "uid=bob,ou=people," + B).lastAttempt())
        .isEqualTo("2031-02-01T03:00:00.123Z");
    // Noting an attempt for a membership without an end date records nothing.
    restarted.attempted(expiry("def-groups", "cn=sales,ou=groups," + B, "uid=carol,ou=people," + B, "2031-01-31"), Instant.now());
    assertThat(restarted.all()).hasSize(1);
  }

  @Test
  void clearingMembersWithoutAnEndDateLeavesTheFileAsItIs() throws Exception {
    // Written by hand: a rewrite would change its layout.
    String byHand = """
        [ {"definitionId":"def-groups","groupDn":"cn=sales,ou=groups,dc=example,dc=com","groupName":"sales",
           "member":"uid=bob,ou=people,dc=example,dc=com","until":"2031-01-31","grantedBy":"admin","grantedAt":"2026-01-05T10:00:00Z"} ]
        """;
    Files.writeString(dir.resolve(MembershipExpiries.FILE), byHand);
    MembershipExpiries store = open();
    store.clear("def-groups", "cn=sales,ou=groups," + B, List.of("uid=carol,ou=people," + B, "uid=dave,ou=people," + B));
    assertThat(Files.readString(dir.resolve(MembershipExpiries.FILE), StandardCharsets.UTF_8)).isEqualTo(byHand);

    store.clear("def-groups", "cn=Sales,ou=groups," + B, List.of("uid=carol,ou=people," + B, "UID=BOB,ou=people," + B));
    assertThat(store.all()).isEmpty();
    assertThat(open().all()).isEmpty();
  }

  /** A membership as the plain scan compared them: the definition, and both DNs normalized. */
  static String membership(String def, String group, String member) {
    return def + "|" + normal(group) + "|" + normal(member);
  }

  static String normal(String value) {
    try {
      return new DN(value).toNormalizedString();
    } catch (LDAPException e) {
      return value.toLowerCase(Locale.ROOT);
    }
  }

  /** One of the ways a DN may be written: its case and the spaces after its commas vary. */
  static String spelled(String dn, Random random) {
    StringBuilder out = new StringBuilder();
    for (String part : dn.split(",")) {
      if (!out.isEmpty()) out.append(random.nextBoolean() ? ", " : ",");
      out.append(random.nextBoolean() ? part.toUpperCase(Locale.ROOT) : part);
    }
    return out.toString();
  }

  /**
   * Thousands of random changes, each checked against what the plain scan would hold: a model
   * keyed by membership, the last record written for each.
   */
  @Test
  void theIndexAnswersAsAPlainScanOfEveryRecord() {
    Random random = new Random(20261213);
    List<String> definitions = List.of("def-groups", "def-teams");
    List<String> groups = new ArrayList<>();
    for (int i = 0; i < 12; i++) groups.add("cn=group" + i + ",ou=groups," + B);
    List<String> members = new ArrayList<>();
    for (int i = 0; i < 40; i++) members.add("uid=user" + i + ",ou=people," + B);
    members.add("login-name-Only");

    MembershipExpiries store = open();
    Map<String, MembershipExpiries.Expiry> model = new LinkedHashMap<>();
    for (int step = 0; step < 3_000; step++) {
      String def = definitions.get(random.nextInt(definitions.size()));
      String group = groups.get(random.nextInt(groups.size()));
      switch (random.nextInt(5)) {
        case 0, 1 -> {
          List<MembershipExpiries.Expiry> batch = new ArrayList<>();
          for (int i = random.nextInt(6); i >= 0; i--) {
            String member = members.get(random.nextInt(members.size()));
            String until = "2031-0" + (1 + random.nextInt(9)) + "-1" + random.nextInt(10);
            MembershipExpiries.Expiry e = expiry(def, spelled(group, random), spelled(member, random), until);
            batch.add(e);
          }
          store.set(batch);
          for (MembershipExpiries.Expiry e : batch) {
            String key = membership(e.definitionId(), e.groupDn(), e.member());
            model.remove(key);
            model.put(key, e);
          }
        }
        case 2 -> {
          List<String> gone = new ArrayList<>();
          for (int i = random.nextInt(4); i >= 0; i--) gone.add(spelled(members.get(random.nextInt(members.size())), random));
          store.clear(def, spelled(group, random), gone);
          for (String m : gone) model.remove(membership(def, group, m));
        }
        case 3 -> {
          String member = members.get(random.nextInt(members.size()));
          MembershipExpiries.Expiry known = model.get(membership(def, group, member));
          String until = known != null && random.nextBoolean() ? known.until() : "2031-12-31";
          boolean removed = store.remove(expiry(def, spelled(group, random), spelled(member, random), until));
          assertThat(removed).isEqualTo(known != null && known.until().equals(until));
          if (removed) model.remove(membership(def, group, member));
        }
        default -> {
          String member = members.get(random.nextInt(members.size()));
          MembershipExpiries.Expiry found = store.find(def, spelled(group, random), spelled(member, random));
          assertThat(found).as("step %d", step).isEqualTo(model.get(membership(def, group, member)));
        }
      }
    }

    assertThat(new HashSet<>(store.all())).isEqualTo(new HashSet<>(model.values()));
    assertThat(store.all()).hasSize(model.size());
    for (String def : definitions) {
      for (String group : groups) {
        Set<MembershipExpiries.Expiry> expected = new HashSet<>();
        for (MembershipExpiries.Expiry e : model.values()) {
          if (e.definitionId().equals(def) && normal(e.groupDn()).equals(normal(group))) expected.add(e);
        }
        assertThat(new HashSet<>(store.ofGroup(def, spelled(group, random)))).isEqualTo(expected);
      }
      for (String member : members) {
        Set<MembershipExpiries.Expiry> expected = new HashSet<>();
        for (MembershipExpiries.Expiry e : model.values()) {
          if (e.definitionId().equals(def) && normal(e.member()).equals(normal(member))) expected.add(e);
        }
        assertThat(new HashSet<>(store.ofMember(def, spelled(member, random)))).isEqualTo(expected);
      }
    }
    for (String member : members) {
      Set<MembershipExpiries.Expiry> expected = new HashSet<>();
      for (MembershipExpiries.Expiry e : model.values()) {
        if (normal(e.member()).equals(normal(member))) expected.add(e);
      }
      assertThat(new HashSet<>(store.ofMemberAnywhere(spelled(member, random)))).isEqualTo(expected);
    }
    // What was written is what a restart reads.
    assertThat(new HashSet<>(open().all())).isEqualTo(new HashSet<>(model.values()));
  }
}
