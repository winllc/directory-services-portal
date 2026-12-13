package com.winllc.dsp.groups;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.InMemoryListenerConfig;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.SearchScope;
import com.winllc.dsp.config.DirectoryProperties;
import com.winllc.dsp.ldap.Directories;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.DirectoryEntry;
import com.winllc.dsp.service.People;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * GRP-12: the member CSV export reads its members many a search, by DN or by login (memberUid),
 * and finds the same people as reading them one by one did.
 */
class MemberLookupTest {
  static final String BASE = "dc=example,dc=com";
  static final String PEOPLE = "ou=people," + BASE;
  static final List<String> ATTRIBUTES = List.of("displayName", "cn", "uid", "mail");

  InMemoryDirectoryServer server;
  final AtomicInteger searches = new AtomicInteger();

  @BeforeEach
  void start() throws Exception {
    InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig(BASE);
    config.addAdditionalBindCredentials("cn=admin", "secret");
    config.setListenerConfigs(InMemoryListenerConfig.createLDAPConfig("ldap", InetAddress.getLoopbackAddress(), 0, null));
    config.addInMemoryOperationInterceptor(new InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(InMemoryInterceptedSearchRequest request) {
        searches.incrementAndGet();
      }
    });
    server = new InMemoryDirectoryServer(config);
    server.add("dn: " + BASE, "objectClass: top", "objectClass: domain", "dc: example");
    server.add("dn: " + PEOPLE, "objectClass: top", "objectClass: organizationalUnit", "ou: people");
    for (int i = 0; i < 300; i++) {
      server.add("dn: uid=p" + i + "," + PEOPLE, "objectClass: inetOrgPerson", "uid: p" + i, "cn: Person " + i, "sn: P",
          "mail: person" + i + "@example.com");
    }
    // Not a person by the sign-in filter (no inetOrgPerson).
    server.add("dn: uid=svc," + PEOPLE, "objectClass: account", "uid: svc");
    server.startListening();
  }

  @AfterEach
  void stop() {
    server.shutDown(true);
  }

  Directories.Directory directory(String userFilter) {
    DirectoryProperties config = new DirectoryProperties();
    config.setBaseDn(BASE);
    config.setUserSearchBase(PEOPLE);
    if (userFilter != null) config.setUserFilter(userFilter);
    LdapDirectory ldap = new LdapDirectory(new LdapDirectory.Settings("corp", List.of("ldap://127.0.0.1:" + server.getListenPort()), false,
        "cn=admin", "secret", false, true, 5000, 4));
    return new Directories.Directory(0, config, ldap, null);
  }

  /** As the export read each login before: the first person the sign-in filter finds for it. */
  static Map<String, String> oneByOne(Directories.Directory dir, List<String> logins) {
    Map<String, String> out = new HashMap<>();
    for (String v : logins) {
      List<DirectoryEntry> found = dir.ldap().search(dir.config().effectiveUserSearchBase(), SearchScope.SUB,
          People.userFilter(dir.config(), Filter.encodeValue(v)), 1, ATTRIBUTES).entries();
      if (!found.isEmpty()) out.put(v, found.get(0).dn());
    }
    return out;
  }

  static Map<String, String> dns(Map<String, DirectoryEntry> found) {
    Map<String, String> out = new HashMap<>();
    found.forEach((k, e) -> out.put(k, e.dn()));
    return out;
  }

  List<String> logins() {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < 300; i++) out.add(i % 7 == 0 ? "P" + i : "p" + i);
    for (int i = 0; i < 50; i++) out.add("gone" + i);
    out.add("svc");
    out.add("person5@example.com");
    out.add("a*b(c)\\d");
    return out;
  }

  @Test
  void loginsAreReadManyASearch() {
    Directories.Directory dir = directory(null);
    try (LdapDirectory ldap = dir.ldap()) {
      List<String> logins = logins();
      Map<String, String> expected = oneByOne(dir, logins);
      int alone = searches.getAndSet(0);
      Map<String, DirectoryEntry> found = GroupService.membersByLogin(dir, logins, ATTRIBUTES);
      System.out.printf("MemberLookupTest: %d logins, %d found: %d searches one by one, %d batched%n", logins.size(), found.size(), alone,
          searches.get());
      assertThat(dns(found)).isEqualTo(expected).hasSize(300);
      assertThat(found.get("p1").first("mail")).isEqualTo("person1@example.com");
      assertThat(searches.get()).isLessThanOrEqualTo(4);
    }
  }

  @Test
  void aSignInFilterOnOtherAttributesFindsTheSamePeople() {
    Directories.Directory dir = directory("(&(objectClass=inetOrgPerson)(|(uid={{username}})(mail={{username}})))");
    try (LdapDirectory ldap = dir.ldap()) {
      List<String> logins = logins();
      Map<String, String> expected = oneByOne(dir, logins);
      searches.set(0);
      Map<String, DirectoryEntry> found = GroupService.membersByLogin(dir, logins, ATTRIBUTES);
      assertThat(dns(found)).isEqualTo(expected).containsEntry("person5@example.com", "uid=p5," + PEOPLE).hasSize(301);
      assertThat(searches.get()).isLessThanOrEqualTo(4);
    }
  }

  @Test
  void dnsAreReadManyASearch() {
    Directories.Directory dir = directory(null);
    try (LdapDirectory ldap = dir.ldap()) {
      List<String> values = new ArrayList<>();
      for (int i = 0; i < 300; i++) values.add("uid=p" + i + "," + PEOPLE);
      values.add("uid=gone," + PEOPLE);
      values.add("uid=p1,ou=elsewhere," + BASE);
      values.add("not a dn");
      Map<String, String> expected = new HashMap<>();
      for (String v : values) {
        DirectoryEntry e = com.winllc.dsp.ldap.Dns.isValid(v) ? ldap.get(v, ATTRIBUTES) : null;
        if (e != null) expected.put(v, e.dn());
      }
      searches.set(0);
      Map<String, DirectoryEntry> found = GroupService.peopleByDn(dir, values, ATTRIBUTES);
      assertThat(dns(found)).isEqualTo(expected).hasSize(300);
      assertThat(searches.get()).isLessThanOrEqualTo(6);
    }
  }

  /** GRP-21: only people are read by DN: under the user search base, and matched by the sign-in filter. */
  @Test
  void onlyPeopleAreReadByDn() throws Exception {
    server.add("dn: ou=services," + BASE, "objectClass: top", "objectClass: organizationalUnit", "ou: services");
    server.add("dn: uid=p1,ou=services," + BASE, "objectClass: inetOrgPerson", "uid: p1", "cn: Not under the people base", "sn: S");
    Directories.Directory dir = directory(null);
    try (LdapDirectory ldap = dir.ldap()) {
      List<String> values = List.of("uid=p1," + PEOPLE, "uid=svc," + PEOPLE, "uid=p1,ou=services," + BASE, PEOPLE, BASE, "not a dn");
      Map<String, DirectoryEntry> found = GroupService.peopleByDn(dir, values, ATTRIBUTES);
      assertThat(found.keySet()).containsExactly("uid=p1," + PEOPLE);
      assertThat(found.get("uid=p1," + PEOPLE).first("cn")).isEqualTo("Person 1");
      // Nothing under the base: nothing is asked.
      searches.set(0);
      assertThat(GroupService.peopleByDn(dir, List.of("uid=p1,ou=services," + BASE, BASE), ATTRIBUTES)).isEmpty();
      assertThat(searches.get()).isZero();
    }
  }
}
