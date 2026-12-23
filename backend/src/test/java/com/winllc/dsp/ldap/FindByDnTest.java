package com.winllc.dsp.ldap;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.InMemoryListenerConfig;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchScope;
import com.winllc.dsp.model.DirectoryEntry;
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
 * ENT-03, GRP-12, ANA-03 (B-4): reading many DNs takes a few one-level searches, and finds exactly
 * what reading them one by one finds.
 */
class FindByDnTest {
  static final String BASE = "dc=example,dc=com";
  static final String PEOPLE = "ou=people," + BASE;
  static final String STAFF = "ou=staff," + BASE;

  InMemoryDirectoryServer server;
  final AtomicInteger searches = new AtomicInteger();
  /** Refuse one-level searches under this parent (an access rule on the container). */
  volatile String refuseUnder;

  @BeforeEach
  void start() throws Exception {
    InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig(BASE);
    config.addAdditionalBindCredentials("cn=admin", "secret");
    config.setListenerConfigs(InMemoryListenerConfig.createLDAPConfig("ldap", InetAddress.getLoopbackAddress(), 0, null));
    config.addInMemoryOperationInterceptor(new InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(InMemoryInterceptedSearchRequest request) throws LDAPException {
        searches.incrementAndGet();
        String refuse = refuseUnder;
        if (refuse != null && request.getRequest().getScope() == SearchScope.ONE && Dns.equal(request.getRequest().getBaseDN(), refuse)) {
          throw new LDAPException(ResultCode.INSUFFICIENT_ACCESS_RIGHTS, "not here");
        }
      }
    });
    server = new InMemoryDirectoryServer(config);
    server.add("dn: " + BASE, "objectClass: top", "objectClass: domain", "dc: example");
    server.add("dn: " + PEOPLE, "objectClass: top", "objectClass: organizationalUnit", "ou: people");
    server.add("dn: " + STAFF, "objectClass: top", "objectClass: organizationalUnit", "ou: staff");
    for (int i = 0; i < 1000; i++) {
      server.add("dn: uid=u" + i + "," + PEOPLE, "objectClass: inetOrgPerson", "uid: u" + i, "cn: User " + i, "sn: U");
    }
    // Escaped characters, a multi-valued RDN, and a sibling that also holds another's RDN value.
    server.add("dn: cn=Smith\\, John," + STAFF, "objectClass: inetOrgPerson", "cn: Smith, John", "sn: Smith");
    server.add("dn: cn=Pat+sn=Lee," + STAFF, "objectClass: inetOrgPerson", "cn: Pat", "sn: Lee");
    server.add("dn: cn=Robert," + STAFF, "objectClass: inetOrgPerson", "cn: Robert", "cn: Bob", "sn: Jones");
    server.add("dn: cn=Bob," + STAFF, "objectClass: inetOrgPerson", "cn: Bob", "sn: Brown");
    server.startListening();
  }

  @AfterEach
  void stop() {
    server.shutDown(true);
  }

  LdapDirectory directory() {
    return new LdapDirectory(new LdapDirectory.Settings("corp", List.of("ldap://127.0.0.1:" + server.getListenPort()), false, "cn=admin", "secret",
        false, true, 5000, 4));
  }

  List<String> wanted() {
    List<String> dns = new ArrayList<>();
    for (int i = 0; i < 1000; i += 2) dns.add("uid=u" + i + "," + PEOPLE);
    // Other spellings of DNs that exist.
    dns.add("UID=U1,OU=People,DC=Example,DC=Com");
    dns.add("uid=u3, ou=people, dc=example, dc=com");
    for (int i = 1000; i < 1400; i++) dns.add("uid=u" + i + "," + PEOPLE); // missing
    dns.add("cn=Smith\\, John," + STAFF);
    dns.add("cn=Pat+sn=Lee," + STAFF);
    dns.add("sn=Lee+cn=Pat," + STAFF);
    dns.add("cn=Bob," + STAFF);
    dns.add("cn=Robert," + STAFF);
    dns.add("cn=Pat," + STAFF); // only part of a multi-valued RDN: no such entry
    dns.add("uid=u5,ou=missing," + BASE);
    dns.add("dc=com");
    dns.add("not a dn");
    dns.add("");
    dns.add(null);
    return dns;
  }

  /** What reading each DN alone finds, keyed as findByDn keys it. */
  static Map<String, DirectoryEntry> oneByOne(LdapDirectory d, List<String> dns, Filter filter) {
    Map<String, DirectoryEntry> out = new HashMap<>();
    for (String dn : dns) {
      if (!Dns.isValid(dn)) continue;
      try {
        List<DirectoryEntry> hit = d.search(dn, SearchScope.BASE, filter == null ? Filter.createPresenceFilter("objectClass") : filter, 1,
            List.of("cn")).entries();
        if (!hit.isEmpty()) out.put(LdapDirectory.normalDn(dn), hit.get(0));
      } catch (DirectoryException e) {
        if (e.code() != DirectoryException.Code.NO_SUCH_OBJECT) throw e;
      }
    }
    return out;
  }

  @Test
  void manyDnsTakeAFewSearchesAndFindWhatReadingEachFinds() {
    List<String> dns = wanted();
    try (LdapDirectory d = directory()) {
      Map<String, DirectoryEntry> expected = oneByOne(d, dns, null);
      int alone = searches.getAndSet(0);
      Map<String, DirectoryEntry> found = d.findByDn(dns, null, List.of("cn"));
      int batched = searches.get();
      System.out.printf("FindByDnTest: %d DNs, %d found: %d searches one by one, %d batched%n", dns.size(), found.size(), alone, batched);
      assertThat(found.keySet()).isEqualTo(expected.keySet());
      expected.forEach((k, e) -> assertThat(found.get(k).first("cn")).isEqualTo(e.first("cn")));
      assertThat(found).hasSize(502 + 4);
      // 902 DNs under ou=people, 100 a search (10), one search under ou=staff, one under the missing
      // ou, and dc=com (no parent) read alone.
      assertThat(batched).isLessThanOrEqualTo(13);
    }
  }

  /**
   * P2-ENT-14: the directory matches an RDN that names its attribute by OID with the entry; the
   * text comparison of the batched look-up did not, and reported as missing an entry a single
   * read finds.
   */
  @Test
  void aDnThatNamesItsAttributeByOidIsFoundAsASingleReadFindsIt() {
    List<String> dns = List.of("2.5.4.3=Bob," + STAFF, "cn=Robert," + STAFF, "cn=nobody," + STAFF);
    try (LdapDirectory d = directory()) {
      Map<String, DirectoryEntry> expected = oneByOne(d, dns, null);
      assertThat(expected).hasSize(2);
      searches.set(0);
      Map<String, DirectoryEntry> found = d.findByDn(dns, null, List.of("cn"));
      assertThat(found.keySet()).isEqualTo(expected.keySet());
      // One search under the parent, then the two DNs no entry was matched to, each on its own.
      assertThat(searches.get()).isEqualTo(3);
      // With every entry found matched to a DN asked for, the missing ones cost nothing more.
      searches.set(0);
      assertThat(d.findByDn(List.of("uid=u1," + PEOPLE, "uid=u5000," + PEOPLE, "uid=u5001," + PEOPLE), null, List.of("cn"))).hasSize(1);
      assertThat(searches.get()).isEqualTo(1);
    }
  }

  @Test
  void theFilterAppliesAsItDoesToOneRead() {
    List<String> dns = wanted();
    Filter filter = Filter.createSubstringFilter("cn", "User 1", null, null);
    try (LdapDirectory d = directory()) {
      Map<String, DirectoryEntry> expected = oneByOne(d, dns, filter);
      assertThat(d.findByDn(dns, filter, List.of("cn")).keySet()).isEqualTo(expected.keySet()).isNotEmpty();
    }
  }

  @Test
  void aParentThatCantBeSearchedIsReadOneByOne() {
    List<String> dns = wanted();
    try (LdapDirectory d = directory()) {
      Map<String, DirectoryEntry> expected = oneByOne(d, dns, null);
      refuseUnder = STAFF;
      assertThat(d.findByDn(dns, null, List.of("cn")).keySet()).isEqualTo(expected.keySet());
    }
  }
}
