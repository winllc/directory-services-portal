package com.winllc.dsp.ldap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.InMemoryListenerConfig;
import com.unboundid.asn1.ASN1OctetString;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchResult;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSimpleBindRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.Control;
import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.LDAPResult;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchScope;
import com.unboundid.ldap.sdk.controls.ServerSideSortRequestControl;
import com.unboundid.ldap.sdk.controls.SortKey;
import com.unboundid.ldap.sdk.controls.VirtualListViewResponseControl;
import com.winllc.dsp.model.DirectoryEntry;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ENT-08 (2.4): a directory that offers server-side sort and the virtual list view returns any
 * page of a search sorted as a whole, with its count of every match; a sort it refuses is answered
 * with null (for the portal to sort) and not asked again for a while; a directory that fails for
 * other reasons still fails. A connection the directory may keep a sorted list for (it answered
 * with a context ID, as OpenLDAP does) is closed rather than pooled, so the directory lets go of it.
 */
class SortedPageTest {
  static final String BASE = "dc=example,dc=com";
  static final String PEOPLE = "ou=people," + BASE;
  static final int N = 3000;

  InMemoryDirectoryServer server;
  final AtomicInteger sortedSearches = new AtomicInteger();
  /** Refuse a sort on this attribute with this result code. */
  volatile String refuseAttribute;
  volatile ResultCode refuseWith;
  /** Answer every window with a context ID, as a directory that keeps the sorted list does. */
  volatile boolean withContext;
  /** Answer a window past the end with an error and the count, as OpenLDAP does. */
  volatile boolean pastEndAsError;
  /** Binds: one per connection the pool opens. */
  final AtomicInteger binds = new AtomicInteger();
  /** The surnames, by uid. */
  final List<String[]> people = new ArrayList<>();

  @BeforeEach
  void start() throws Exception {
    InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig(BASE);
    config.addAdditionalBindCredentials("cn=admin", "secret");
    config.setListenerConfigs(InMemoryListenerConfig.createLDAPConfig("ldap", InetAddress.getLoopbackAddress(), 0, null));
    config.addInMemoryOperationInterceptor(new InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(InMemoryInterceptedSearchRequest request) throws LDAPException {
        if (!request.getRequest().hasControl(ServerSideSortRequestControl.SERVER_SIDE_SORT_REQUEST_OID)) return;
        sortedSearches.incrementAndGet();
        String refuse = refuseAttribute;
        if (refuse == null) return;
        ServerSideSortRequestControl sort = new ServerSideSortRequestControl(
            request.getRequest().getControl(ServerSideSortRequestControl.SERVER_SIDE_SORT_REQUEST_OID));
        for (SortKey k : sort.getSortKeys()) {
          if (k.getAttributeName().equalsIgnoreCase(refuse)) throw new LDAPException(refuseWith, "no ordering for " + refuse);
        }
      }

      @Override
      public void processSearchResult(InMemoryInterceptedSearchResult result) {
        if (!withContext && !pastEndAsError) return;
        LDAPResult r = result.getResult();
        ResultCode code = r.getResultCode();
        List<Control> controls = new ArrayList<>();
        for (Control c : r.getResponseControls()) {
          if (!c.getOID().equals(VirtualListViewResponseControl.VIRTUAL_LIST_VIEW_RESPONSE_OID)) {
            controls.add(c);
            continue;
          }
          try {
            VirtualListViewResponseControl v = c instanceof VirtualListViewResponseControl x ? x
                : new VirtualListViewResponseControl(c.getOID(), c.isCritical(), c.getValue());
            ASN1OctetString context = withContext ? new ASN1OctetString("kept") : null;
            if (pastEndAsError && v.getTargetPosition() > v.getContentCount()) {
              code = ResultCode.VIRTUAL_LIST_VIEW_ERROR;
              controls.add(new VirtualListViewResponseControl(0, v.getContentCount(), ResultCode.OFFSET_RANGE_ERROR, context));
            } else {
              controls.add(new VirtualListViewResponseControl(v.getTargetPosition(), v.getContentCount(), v.getResultCode(), context));
            }
          } catch (LDAPException e) {
            throw new IllegalStateException(e);
          }
        }
        result.setResult(new LDAPResult(r.getMessageID(), code, r.getDiagnosticMessage(), r.getMatchedDN(),
            r.getReferralURLs(), controls.toArray(new Control[0])));
      }

      @Override
      public void processSimpleBindRequest(InMemoryInterceptedSimpleBindRequest request) {
        binds.incrementAndGet();
      }
    });
    server = new InMemoryDirectoryServer(config);
    server.add("dn: " + BASE, "objectClass: top", "objectClass: domain", "dc: example");
    server.add("dn: " + PEOPLE, "objectClass: top", "objectClass: organizationalUnit", "ou: people");
    Random random = new Random(24);
    for (int i = 0; i < N; i++) {
      // Distinct surnames in mixed case, so the order has no ties.
      String sn = (char) ('A' + random.nextInt(26)) + Integer.toString(random.nextInt(1_000_000), 36) + "x" + i;
      sn = random.nextBoolean() ? sn.toLowerCase(Locale.ROOT) : sn;
      people.add(new String[] {"u" + i, sn});
      server.add("dn: uid=u" + i + "," + PEOPLE, "objectClass: inetOrgPerson", "uid: u" + i, "cn: User " + i, "sn: " + sn, "mail: u" + i + "@example.com");
    }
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

  static final Filter PERSON = Filter.createEqualityFilter("objectClass", "inetOrgPerson");

  /** The uids in the order a case-insensitive sort on sn gives. */
  List<String> expected(boolean desc) {
    Comparator<String[]> bySn = Comparator.comparing(p -> p[1].toLowerCase(Locale.ROOT));
    return people.stream().sorted(desc ? bySn.reversed() : bySn).map(p -> p[0]).toList();
  }

  static List<String> uids(LdapDirectory.SortedPage page) {
    return page.entries().stream().map(e -> e.values("uid").get(0)).toList();
  }

  @Test
  void anyPageIsItsSliceOfTheWholeSortedSearch() {
    try (LdapDirectory d = directory()) {
      assertThat(d.supportsSortedPages()).isTrue();
      for (boolean desc : new boolean[] {false, true}) {
        List<String> all = expected(desc);
        // Page 50 of 25.
        LdapDirectory.SortedPage page = d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", desc, 1225, 25, List.of("uid", "sn"));
        assertThat(page.total()).isEqualTo(N);
        assertThat(uids(page)).isEqualTo(all.subList(1225, 1250));
        // The first and the last page.
        assertThat(uids(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", desc, 0, 25, List.of("uid")))).isEqualTo(all.subList(0, 25));
        assertThat(uids(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", desc, 2990, 25, List.of("uid")))).isEqualTo(all.subList(2990, N));
      }
      // Past the end: nothing, and still the count.
      LdapDirectory.SortedPage after = d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 5000, 25, List.of("uid"));
      assertThat(after.entries()).isEmpty();
      assertThat(after.total()).isEqualTo(N);
      // Only the attributes asked for.
      DirectoryEntry first = d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 0, 1, List.of("uid")).entries().get(0);
      assertThat(first.attributes().keySet()).containsExactly("uid");
    }
  }

  @Test
  void aSortTheDirectoryRefusesIsLeftToTheCallerForAWhile() {
    refuseAttribute = "mail";
    refuseWith = ResultCode.INAPPROPRIATE_MATCHING;
    try (LdapDirectory d = directory()) {
      assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "mail", false, 0, 25, List.of("uid"))).isNull();
      assertThat(sortedSearches.get()).isEqualTo(1);
      // Not asked again for the same search; asked for another search or attribute.
      assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "mail", false, 25, 25, List.of("uid"))).isNull();
      assertThat(sortedSearches.get()).isEqualTo(1);
      // No ordering rule: not asked again for another search or direction on that attribute.
      Filter other = Filter.createANDFilter(PERSON, Filter.createPresenceFilter("mail"));
      assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, other, "MAIL", true, 0, 25, List.of("uid"))).isNull();
      assertThat(sortedSearches.get()).isEqualTo(1);
      assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 0, 25, List.of("uid"))).isNotNull();
      assertThat(sortedSearches.get()).isEqualTo(2);
      // Limits and access rules of the directory are refusals too, remembered for the search only.
      for (ResultCode rc : List.of(ResultCode.UNAVAILABLE_CRITICAL_EXTENSION, ResultCode.ADMIN_LIMIT_EXCEEDED, ResultCode.UNWILLING_TO_PERFORM,
          ResultCode.INSUFFICIENT_ACCESS_RIGHTS, ResultCode.SORT_CONTROL_MISSING, ResultCode.VIRTUAL_LIST_VIEW_ERROR)) {
        refuseAttribute = "cn";
        refuseWith = rc;
        Filter f = Filter.createANDFilter(PERSON, Filter.createPresenceFilter("cn"), Filter.createEqualityFilter("description", rc.getName()));
        assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, f, "cn", false, 0, 25, List.of("uid"))).as(rc.getName()).isNull();
      }
      refuseAttribute = null;
      assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "cn", false, 0, 25, List.of("uid"))).isNotNull();
    }
  }

  @Test
  void aDirectoryThatFailsOtherwiseStillFails() {
    refuseAttribute = "sn";
    refuseWith = ResultCode.TIME_LIMIT_EXCEEDED;
    try (LdapDirectory d = directory()) {
      assertThatThrownBy(() -> d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 0, 25, List.of("uid")))
          .isInstanceOf(DirectoryException.class);
      // Not remembered as a refusal: asked again.
      refuseAttribute = null;
      assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 0, 25, List.of("uid"))).isNotNull();
      // A failure that leaves the connection unusable is tried once more on a new one (a stale
      // connection fails so), and then fails.
      refuseAttribute = "sn";
      refuseWith = ResultCode.UNAVAILABLE;
      int asked = sortedSearches.get();
      assertThatThrownBy(() -> d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 0, 25, List.of("uid")))
          .isInstanceOf(DirectoryException.class);
      assertThat(sortedSearches.get() - asked).isEqualTo(2);
      refuseAttribute = null;
      assertThatThrownBy(() -> d.sortedPage("ou=nowhere," + BASE, SearchScope.ONE, PERSON, "sn", false, 0, 25, List.of("uid")))
          .isInstanceOfSatisfying(DirectoryException.class, e -> assertThat(e.code()).isEqualTo(DirectoryException.Code.NO_SUCH_OBJECT));
    }
  }

  @Test
  void aConnectionTheDirectoryMayKeepTheListForIsClosed() {
    try (LdapDirectory d = directory()) {
      List<String> all = expected(false);
      assertThat(uids(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 0, 25, List.of("uid")))).isEqualTo(all.subList(0, 25));
      // No context ID: the connection goes back to the pool, no new one is opened.
      int opened = binds.get();
      for (int page = 1; page <= 5; page++) {
        assertThat(uids(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, page * 25, 25, List.of("uid"))))
            .isEqualTo(all.subList(page * 25, page * 25 + 25));
      }
      assertThat(binds.get()).isEqualTo(opened);
      // A context ID: each connection is closed after its page and another opened in its place.
      withContext = true;
      for (int page = 6; page <= 10; page++) {
        assertThat(uids(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, page * 25, 25, List.of("uid"))))
            .isEqualTo(all.subList(page * 25, page * 25 + 25));
      }
      assertThat(binds.get() - opened).isEqualTo(5);
    }
  }

  @Test
  void aBusyDirectoryIsLeftAloneForAMinuteAndItsConnectionClosed() {
    try (LdapDirectory d = directory()) {
      assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 0, 25, List.of("uid"))).isNotNull();
      refuseAttribute = "sn";
      refuseWith = ResultCode.BUSY;
      int asked = sortedSearches.get();
      int opened = binds.get();
      // Busy (OpenLDAP holds as many sorted lists as it allows): the caller sorts; not tried again
      // on another connection, and this one is closed, letting go of any list held for it.
      assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 25, 25, List.of("uid"))).isNull();
      assertThat(sortedSearches.get() - asked).isEqualTo(1);
      assertThat(binds.get() - opened).isEqualTo(1);
      // Remembered for the search, not the attribute.
      refuseAttribute = null;
      assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 50, 25, List.of("uid"))).isNull();
      assertThat(sortedSearches.get() - asked).isEqualTo(1);
      assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", true, 0, 25, List.of("uid"))).isNotNull();
    }
  }

  /**
   * P2-ENT-13: a refusal with a code that leaves the connection unusable (operationsError,
   * protocolError, other) was tried once more and then failed the list, on every page view.
   */
  @Test
  void aRefusalThatSaysNothingOfWhyLeavesTheSortToThePortal() {
    for (ResultCode rc : List.of(ResultCode.OTHER, ResultCode.OPERATIONS_ERROR, ResultCode.PROTOCOL_ERROR)) {
      try (LdapDirectory d = directory()) {
        refuseAttribute = "sn";
        refuseWith = rc;
        int asked = sortedSearches.get();
        // Tried on a second connection, then left to the caller.
        assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 0, 25, List.of("uid"))).as(rc.getName()).isNull();
        assertThat(sortedSearches.get() - asked).as(rc.getName()).isEqualTo(2);
        // Remembered: the next page view doesn't ask the directory again.
        assertThat(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 25, 25, List.of("uid"))).as(rc.getName()).isNull();
        assertThat(sortedSearches.get() - asked).as(rc.getName()).isEqualTo(2);
      } finally {
        refuseAttribute = null;
        refuseWith = null;
      }
    }
  }

  @Test
  void aWindowPastTheEndIsAnEmptyPageEvenWhenTheDirectoryAnswersWithAnError() {
    pastEndAsError = true;
    try (LdapDirectory d = directory()) {
      int asked = sortedSearches.get();
      LdapDirectory.SortedPage after = d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 5000, 25, List.of("uid"));
      assertThat(after.entries()).isEmpty();
      assertThat(after.total()).isEqualTo(N);
      // Not a refusal: the same search is still sorted by the directory.
      assertThat(uids(d.sortedPage(PEOPLE, SearchScope.ONE, PERSON, "sn", false, 0, 25, List.of("uid")))).isEqualTo(expected(false).subList(0, 25));
      assertThat(sortedSearches.get() - asked).isEqualTo(2);
    }
  }
}
