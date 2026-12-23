package com.winllc.dsp.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.model.SessionUser;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * P2-FEP-04 (review of Batch P2-E): a newer audit search replaces the older one of the same page
 * AND person. The page's id alone must not be the key: an id is whatever a browser sends, and one
 * administrator's searches would end another's.
 */
class AuditSearchScopeTest {

  private static SessionUser user(String name, String directory) {
    return new SessionUser(name, "uid=" + name + ",ou=people,dc=example,dc=com", name, null, List.of(), true, "password", null, directory);
  }

  @Test
  void thePagesIdIsScopedToThePerson() {
    String tab = "a1b2c3d4e5f60718293a4b5c6d7e8f90";
    SessionUser alice = user("alice", null);
    SessionUser bob = user("bob", null);
    assertThat(AdminAuditController.searchScope(tab, alice)).isNotNull().isEqualTo(AdminAuditController.searchScope(tab, user("alice", null)));
    assertThat(AdminAuditController.searchScope(tab, alice)).isNotEqualTo(AdminAuditController.searchScope(tab, bob));
    // The same name in another directory is another person.
    assertThat(AdminAuditController.searchScope(tab, alice)).isNotEqualTo(AdminAuditController.searchScope(tab, user("alice", "partner")));
    // Another tab of the same person is another page.
    assertThat(AdminAuditController.searchScope(tab, alice)).isNotEqualTo(AdminAuditController.searchScope("ffffffffffffffff", alice));
  }

  @Test
  void whatIsNotAPagesIdReplacesNothing() {
    SessionUser alice = user("alice", null);
    assertThat(AdminAuditController.searchScope(null, alice)).isNull();
    assertThat(AdminAuditController.searchScope("x", alice)).isNull();
    assertThat(AdminAuditController.searchScope("not an id; drop table", alice)).isNull();
    // No separator of the key can come from the browser: one person's id can't be made to read as another's key.
    assertThat(AdminAuditController.searchScope("bob|a1b2c3d4e5f60718", alice)).isNull();
    assertThat(AdminAuditController.searchScope("a1b2c3d4e5f60718", null)).isNull();
  }
}
