package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.winllc.dsp.EntryListFixtures.Person;
import com.winllc.dsp.EntryListSortTest.Page;
import com.winllc.dsp.ldap.LdapDirectory;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;

/**
 * ENT-08 (2.4): with a directory that doesn't sort (here: server-side sorting switched off), the
 * portal sorts up to LIST_SORT_MAX_ENTRIES matches (2,500 here) as a whole: every page is its slice
 * of that order, later pages read only their own entries, and more matches than that are reported
 * as such instead of an arbitrary subset sorted as if it were all.
 */
@TestPropertySource(properties = {"portal.entries.server-sort=false", "portal.entries.sort-max-entries=2500"})
class EntryListPortalSortTest extends ApiTestSupport {
  @Autowired LdapDirectory directory;
  @Autowired MeterRegistry meters;

  long operations(String operation) {
    return meters.find("ens.dsp.ldap.operation").tag("operation", operation).timers().stream().mapToLong(Timer::count).sum();
  }

  @Test
  void everyPageIsItsSliceOfTheWholeSortedSearch() throws Exception {
    List<Person> people = EntryListFixtures.addPeople(directory, 3000);
    EntryListFixtures.define(store, "def-bulk", EntryListFixtures.BULK, "one");
    Client admin = login("admin");
    String list = "/api/directories/def-bulk/entries?pageSize=25&q=keep";
    List<Person> kept = people.stream().filter(Person::keep).toList();

    for (String order : List.of("asc", "desc")) {
      List<String> bySn = EntryListFixtures.sorted(kept, Person::sn, order.equals("desc"));
      long scans = operations("scan");
      long searches = operations("search");
      Page first = EntryListSortTest.page(admin, list + "&sort=sn&order=" + order + "&page=1");
      // One read of every match's surname, and one search for the page's entries.
      assertThat(operations("scan") - scans).isEqualTo(1);
      assertThat(operations("search") - searches).isEqualTo(1);
      assertThat(first.total()).isEqualTo(kept.size());
      assertThat(first.truncated()).isFalse();
      assertThat(first.dns()).isEqualTo(bySn.subList(0, 25));
      // Later pages: only their own entries.
      scans = operations("scan");
      searches = operations("search");
      Page p30 = EntryListSortTest.page(admin, list + "&sort=sn&order=" + order + "&page=30");
      assertThat(operations("scan") - scans).isZero();
      assertThat(operations("search") - searches).isEqualTo(1);
      assertThat(p30.dns()).isEqualTo(bySn.subList(725, 750));
      assertThat(EntryListSortTest.page(admin, list + "&sort=sn&order=" + order + "&page=40").dns()).isEqualTo(bySn.subList(975, 1000));
      assertThat(EntryListSortTest.page(admin, list + "&sort=sn&order=" + order + "&page=41").dns()).isEmpty();
    }
    // Without a title: last either way, as a directory places them; by DN among themselves.
    for (String order : List.of("asc", "desc")) {
      List<String> byTitle = EntryListFixtures.sorted(kept, Person::title, order.equals("desc"));
      List<String> all = new ArrayList<>();
      for (int p = 1; p <= 10; p++) all.addAll(EntryListSortTest.page(admin, list.replace("25", "100") + "&sort=title&order=" + order + "&page=" + p).dns());
      assertThat(all).isEqualTo(byTitle);
    }
  }

  @Test
  void moreMatchesThanThePortalSortsAreReported() throws Exception {
    EntryListFixtures.addPeople(directory, 3000);
    EntryListFixtures.define(store, "def-bulk", EntryListFixtures.BULK, "one");
    Client admin = login("admin");
    Page first = EntryListSortTest.page(admin, "/api/directories/def-bulk/entries?pageSize=200&sort=sn&page=1");
    assertThat(first.total()).isEqualTo(2500);
    assertThat(first.truncated()).isTrue();
    // The 2,500 read are sorted among themselves, and every one can be paged to.
    List<String> all = new ArrayList<>(first.dns());
    for (int p = 2; p <= 13; p++) all.addAll(EntryListSortTest.page(admin, "/api/directories/def-bulk/entries?pageSize=200&sort=sn&page=" + p).dns());
    assertThat(all).hasSize(2500).doesNotHaveDuplicates();
  }

  /**
   * P2-ENT-08: the kept order was per user, so each user paging the same list read and sorted every
   * match again, and held a copy of the order.
   */
  @Test
  void usersPagingTheSameListShareOneOrder() throws Exception {
    List<Person> people = EntryListFixtures.addPeople(directory, 300);
    EntryListFixtures.define(store, "def-bulk", EntryListFixtures.BULK, "one");
    // Everyone may read it, so a second user can page it.
    store.update(d -> {
      d.definitions.replaceAll(x -> !x.id().equals("def-bulk") ? x : new com.winllc.dsp.model.DirectoryDefinition(x.id(), x.name(), x.slug(),
          x.description(), x.formId(), x.baseDn(), x.scope(), x.filter(), x.mode(), true, x.listAttributes(), x.searchAttributes(),
          x.titleAttribute(), x.createContainers(), x.selfMatch(), x.icon(), x.createdAt(), x.updatedAt(), x.directory(), x.groups(), x.expiry()));
      return null;
    });
    String list = "/api/directories/def-bulk/entries?pageSize=25&sort=sn";
    List<String> bySn = EntryListFixtures.sorted(people, Person::sn, false);
    Client admin = login("admin");
    Client alice = login("alice");
    assertThat(EntryListSortTest.page(admin, list + "&page=1").dns()).isEqualTo(bySn.subList(0, 25));
    long scans = operations("scan");
    assertThat(EntryListSortTest.page(alice, list + "&page=2").dns()).isEqualTo(bySn.subList(25, 50));
    assertThat(EntryListSortTest.page(admin, list + "&page=3").dns()).isEqualTo(bySn.subList(50, 75));
    assertThat(operations("scan") - scans).as("scans for the pages after the first, by either user").isZero();
    // Another search is another order.
    assertThat(EntryListSortTest.page(alice, list + "&order=desc&page=2").dns())
        .isEqualTo(EntryListFixtures.sorted(people, Person::sn, true).subList(25, 50));
    assertThat(operations("scan") - scans).isEqualTo(1);
  }

  @Test
  void laterPagesShowChangesAndKeepTheOrderUntilAChangeThroughThePortal() throws Exception {
    List<Person> people = EntryListFixtures.addPeople(directory, 100);
    EntryListFixtures.define(store, "def-bulk", EntryListFixtures.BULK, "one");
    Client admin = login("admin");
    String list = "/api/directories/def-bulk/entries?pageSize=10&sort=sn";
    List<String> bySn = EntryListFixtures.sorted(people, Person::sn, false);
    assertThat(EntryListSortTest.page(admin, list + "&page=1").dns()).isEqualTo(bySn.subList(0, 10));

    // Changed and deleted behind the portal's back: a later page shows the entries as they are
    // now, in the order read for page 1, without the deleted one.
    String changed = bySn.get(12);
    directory.modify(changed, List.of(new Modification(ModificationType.REPLACE, "sn", "zzz"),
        new Modification(ModificationType.REPLACE, "title", "Changed")));
    directory.delete(bySn.get(15));
    MvcResult r = admin.get(list + "&page=2");
    List<String> expected = new ArrayList<>(bySn.subList(10, 20));
    expected.remove(bySn.get(15));
    List<String> dns = new ArrayList<>();
    body(r).get("entries").forEach(e -> {
      dns.add(e.get("dn").asString());
      if (e.get("dn").asString().equals(changed)) assertThat(e.get("attributes").get("title").get(0).asString()).isEqualTo("Changed");
    });
    assertThat(dns).isEqualTo(expected);

    // A change through the portal to the same directory: the next page reads the order again.
    MvcResult saved = login("erin").put("/api/directories/def-staff/entry" + q(ALICE), Map.of("values", Map.of("title", "Aardvark keeper")));
    assertThat(saved.getResponse().getStatus()).as(saved.getResponse().getContentAsString()).isEqualTo(200);
    long scans = operations("scan");
    List<String> reread = EntryListSortTest.page(admin, list + "&page=2").dns();
    assertThat(operations("scan") - scans).isEqualTo(1);
    // Read again: the changed surname ("zzz") now sorts last, so page 2 moved up by one.
    List<String> now = new ArrayList<>(bySn);
    now.remove(bySn.get(15));
    now.remove(changed);
    now.add(changed);
    assertThat(reread).isEqualTo(now.subList(10, 20));
    // Page 1 always reads the order again.
    scans = operations("scan");
    Page again = EntryListSortTest.page(admin, list + "&page=1");
    assertThat(operations("scan") - scans).isEqualTo(1);
    assertThat(again.total()).isEqualTo(99);
  }
}
