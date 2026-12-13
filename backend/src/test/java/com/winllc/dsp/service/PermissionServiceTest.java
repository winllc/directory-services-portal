package com.winllc.dsp.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.model.AccessLevel;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.PermissionGrant;
import com.winllc.dsp.model.SessionUser;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ENT-17: access checks compare DNs by their normalized form, parsed once and kept, instead of
 * parsing both DNs for every (group, grant) pair. The result must be the one {@link Dns#equal} gives.
 */
class PermissionServiceTest {
  static final List<String> DNS = List.of(
      "cn=Admins,ou=groups,dc=example,dc=com",
      "CN=admins,OU=Groups,DC=Example,DC=COM",
      "cn=admins, ou=groups, dc=example, dc=com",
      "cn = admins , ou = groups , dc = example , dc = com",
      "cn=Smith\\, John,ou=people,dc=example,dc=com",
      "cn=Smith\\2C John,ou=people,dc=example,dc=com",
      "cn=a+sn=b,ou=people,dc=example,dc=com",
      "sn=b+cn=a,ou=people,dc=example,dc=com",
      "cn=admins,ou=groups,dc=example,dc=org",
      "cn=#04024869,dc=example,dc=com",
      "",
      "not a dn",
      "cn=unclosed\\",
      "UID=Erin,OU=People,DC=Example,DC=Com");

  @Test
  void dnKeysCompareAsDnsEqualDoes() {
    for (String a : DNS) {
      for (String b : DNS) {
        String ka = PermissionService.dnKey(a);
        String kb = PermissionService.dnKey(b);
        boolean byKey = ka != null && ka.equals(kb);
        assertThat(byKey).as("%s vs %s", a, b).isEqualTo(Dns.equal(a, b));
      }
    }
    assertThat(PermissionService.dnKey(null)).isNull();
  }

  @Test
  void grantsMatchAsBefore() {
    String admins = "cn=admins,ou=groups,dc=example,dc=com";
    DirectoryDefinition def = new DirectoryDefinition("d", "d", "d", null, "f", "dc=example,dc=com", "sub", null, null, false,
        List.of(), List.of(), "cn", List.of(), null, null, null, null);
    SessionUser erin = new SessionUser("erin", "uid=erin,ou=people,dc=example,dc=com", "Erin", null,
        List.of("cn=staff,ou=groups,dc=example,dc=com", "CN=Admins, OU=Groups, DC=Example, DC=Com", "not a dn"), false, "password", null);
    // A group grant matches the same group written another way.
    assertThat(access(erin, def, grant("group", admins, "write"))).isEqualTo(AccessLevel.WRITE);
    // A user grant matches by name or by DN.
    assertThat(access(erin, def, grant("user", "ERIN", "read"))).isEqualTo(AccessLevel.READ);
    assertThat(access(erin, def, grant("user", "UID=Erin,OU=People,DC=Example,DC=Com", "read"))).isEqualTo(AccessLevel.READ);
    // A grant whose subject isn't a DN matches nothing, not even a group "named" the same.
    assertThat(access(erin, def, grant("group", "not a dn", "write"))).isEqualTo(AccessLevel.NONE);
    assertThat(access(erin, def, grant("group", "cn=admins,ou=groups,dc=example,dc=org", "write"))).isEqualTo(AccessLevel.NONE);
    // A user with no groups at all (null in sessions of earlier versions) gets no group grant.
    SessionUser bare = new SessionUser("bob", "uid=bob,ou=people,dc=example,dc=com", "Bob", null, null, false, "password", null);
    assertThat(access(bare, def, grant("group", admins, "write"))).isEqualTo(AccessLevel.NONE);
    // The highest of several applies.
    assertThat(PermissionService.effectiveAccess(erin, def, List.of(grant("group", admins, "read"), grant("user", "erin", "write"))))
        .isEqualTo(AccessLevel.WRITE);
  }

  @Test
  void theKeptDnsAreBounded() {
    List<String> many = new ArrayList<>();
    for (int i = 0; i < PermissionService.MAX_KEYS + 500; i++) many.add("cn=g" + i + ",ou=groups,dc=example,dc=com");
    for (String dn : many) assertThat(PermissionService.dnKey(dn)).isNotNull();
    assertThat(PermissionService.keptKeys()).isLessThanOrEqualTo(PermissionService.MAX_KEYS);
  }

  private static AccessLevel access(SessionUser user, DirectoryDefinition def, PermissionGrant grant) {
    return PermissionService.effectiveAccess(user, def, List.of(grant));
  }

  private static PermissionGrant grant(String type, String subject, String access) {
    return new PermissionGrant("g", "d", type, subject, null, access, null, null);
  }
}
