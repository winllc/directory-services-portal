package com.winllc.dsp.groups;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.groups.AccessRequests.Request;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the file store keeps of closed requests (P2-GRP-11), without a database: the same rules
 * {@code SharedAccessRequestsTest} checks for both stores, which runs only where PostgreSQL does.
 */
class AccessRequestRetentionTest {
  static final String B = "dc=example,dc=com";
  static final String ENGINEERING = "cn=engineering,ou=groups," + B;
  static final String SALES = "cn=sales,ou=groups," + B;

  @TempDir Path dir;
  AccessRequests store;

  @BeforeEach
  void aStore() {
    PortalProperties props = new PortalProperties();
    props.setDataDir(dir.toString());
    store = new AccessRequests(props, JsonMapper.builder().build(), Cluster.standalone());
  }

  @AfterEach
  void limits() {
    store.defaultLimits();
  }

  private Request ask(String uid, String group) {
    String person = "uid=" + uid + ",ou=people," + B;
    return store.add("def-groups", group, group.substring(3, group.indexOf(',')), "default:" + uid, person, uid, person, "please", 5);
  }

  private Request withdrawn(String uid, String group) {
    Request r = ask(uid, group);
    return store.close(r.id(), AccessRequests.CANCELLED, "default:" + uid, uid, null);
  }

  @Test
  void withdrawnRequestsDoNotPushDecisionsOut() {
    store.limits(30, 3, 8);
    Request approved = store.close(ask("erin", SALES).id(), AccessRequests.APPROVED, "default:carol", "Carol Chen", null);
    List<String> daves = new ArrayList<>();
    for (int i = 0; i < 40; i++) daves.add(withdrawn("dave", ENGINEERING).id());

    assertThat(store.find(approved.id())).isNotNull();
    assertThat(store.list(Request::withdrawn)).extracting(Request::id).containsExactly(daves.get(39), daves.get(38), daves.get(37));
  }

  @Test
  void oneRequestersManyWithdrawalsDoNotRemoveTheOthers() {
    store.limits(30, 2, 4);
    List<String> others = new ArrayList<>();
    for (String uid : List.of("erin", "bob", "carol")) others.add(withdrawn(uid, SALES).id());
    List<String> daves = new ArrayList<>();
    for (int i = 0; i < 12; i++) daves.add(withdrawn("dave", ENGINEERING).id());

    assertThat(store.list(Request::withdrawn)).extracting(Request::id)
        .containsExactly(daves.get(11), daves.get(10), others.get(2), others.get(1));
  }

  @Test
  void decisionsKeepTheirOwnLimitAndTheOldestGoFirst() {
    store.limits(5, 3, 8);
    List<String> decided = new ArrayList<>();
    for (int i = 0; i < 9; i++) decided.add(store.close(ask("asker" + i, SALES).id(), AccessRequests.REJECTED, "default:carol", "Carol Chen", "No").id());
    Request kept = withdrawn("dave", ENGINEERING);

    assertThat(store.list(r -> !r.pending() && !r.withdrawn())).extracting(Request::id)
        .containsExactlyInAnyOrderElementsOf(decided.subList(4, 9));
    assertThat(store.find(kept.id())).isNotNull();
  }

  /** The portal's own key and name are its alone: a user who has both is recorded under the login. */
  @Test
  void aUserWithThePortalsNameIsNotTakenForThePortal() {
    Request byUser = store.close(ask("erin", SALES).id(), AccessRequests.REJECTED, AccessRequests.PORTAL_KEY, AccessRequests.PORTAL_NAME, "No");
    assertThat(byUser.byPortal()).isFalse();
    assertThat(byUser.decidedBy()).isEqualTo(AccessRequests.PORTAL_KEY);
    assertThat(store.decided(AccessRequests.PORTAL_KEY)).extracting(Request::id).containsExactly(byUser.id());

    Request byPortal = store.closeByPortal(ask("bob", SALES).id(), AccessRequests.REJECTED, "The group is gone");
    assertThat(byPortal.byPortal()).isTrue();
    assertThat(store.decided(AccessRequests.PORTAL_KEY)).extracting(Request::id).containsExactly(byUser.id());
  }
}
