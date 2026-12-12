package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.EntryListFixtures.Person;
import com.winllc.dsp.ldap.LdapDirectory;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * ENT-08 (2.4): with a directory that sorts and pages itself (the embedded one offers server-side
 * sort and the virtual list view), every page of the entry list is its slice of the whole sorted
 * search, past 1,000 matches too, with the count of every match, in one directory search a page.
 */
class EntryListSortTest extends ApiTestSupport {
  @Autowired LdapDirectory directory;
  @Autowired MeterRegistry meters;

  long operations(String operation) {
    return meters.find("ens.dsp.ldap.operation").tag("operation", operation).timers().stream().mapToLong(Timer::count).sum();
  }

  double pages(String sortedBy) {
    return meters.find("ens.dsp.entry.list.pages").tag("sorted", sortedBy).counters().stream().mapToDouble(Counter::count).sum();
  }

  record Page(List<String> dns, int total, boolean truncated) {}

  static Page page(Client c, String url) throws Exception {
    MvcResult r = c.get(url);
    assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
    JsonNode b = new tools.jackson.databind.json.JsonMapper().readTree(r.getResponse().getContentAsString());
    List<String> dns = new ArrayList<>();
    b.get("entries").forEach(e -> dns.add(e.get("dn").asString()));
    return new Page(dns, b.get("total").asInt(), b.get("truncated").asBoolean());
  }

  @Test
  void page50IsItsSliceOfTheWholeSortedList() throws Exception {
    List<Person> people = EntryListFixtures.addPeople(directory, 3000);
    EntryListFixtures.define(store, "def-bulk", EntryListFixtures.BULK, "one");
    Client admin = login("admin");
    String list = "/api/directories/def-bulk/entries?pageSize=25";

    for (String order : List.of("asc", "desc")) {
      List<String> bySn = EntryListFixtures.sorted(people, Person::sn, order.equals("desc"));
      long searches = operations("search");
      long scans = operations("scan");
      double sortedByDirectory = pages("directory");
      Page p50 = page(admin, list + "&sort=sn&order=" + order + "&page=50");
      // One search, of the page only, sorted by the directory.
      assertThat(operations("search") - searches).isEqualTo(1);
      assertThat(operations("scan") - scans).isZero();
      assertThat(pages("directory") - sortedByDirectory).isEqualTo(1);
      assertThat(p50.total()).isEqualTo(3000);
      assertThat(p50.truncated()).isFalse();
      assertThat(p50.dns()).isEqualTo(bySn.subList(1225, 1250));
      // The first and the last page; nothing after it.
      assertThat(page(admin, list + "&sort=sn&order=" + order + "&page=1").dns()).isEqualTo(bySn.subList(0, 25));
      assertThat(page(admin, list + "&sort=sn&order=" + order + "&page=120").dns()).isEqualTo(bySn.subList(2975, 3000));
      Page after = page(admin, list + "&sort=sn&order=" + order + "&page=121");
      assertThat(after.dns()).isEmpty();
      assertThat(after.total()).isEqualTo(3000);
    }

    // Default sort: the title attribute (cn). A search narrows the whole list.
    assertThat(page(admin, list + "&page=40").dns()).isEqualTo(EntryListFixtures.sorted(people, Person::cn, false).subList(975, 1000));
    List<Person> kept = people.stream().filter(Person::keep).toList();
    Page keep = page(admin, list + "&q=keep&sort=sn&page=3");
    assertThat(keep.total()).isEqualTo(kept.size());
    assertThat(keep.dns()).isEqualTo(EntryListFixtures.sorted(kept, Person::sn, false).subList(50, 75));

    // Entries without a title are placed last by this directory, either way.
    List<String> noTitle = people.stream().filter(p -> p.title() == null).map(Person::dn).toList();
    for (String order : List.of("asc", "desc")) {
      List<String> tail = new ArrayList<>();
      for (int p = 120; tail.size() < noTitle.size(); p--) tail.addAll(0, page(admin, list + "&sort=title&order=" + order + "&page=" + p).dns());
      assertThat(tail.subList(tail.size() - noTitle.size(), tail.size())).containsExactlyInAnyOrderElementsOf(noTitle);
      List<String> withTitle = EntryListFixtures.sorted(people.stream().filter(p -> p.title() != null).toList(), Person::title, order.equals("desc"));
      assertThat(page(admin, list + "&sort=title&order=" + order + "&page=2").dns()).isEqualTo(withTitle.subList(25, 50));
    }
  }

  @Test
  void anAttributeTheListDoesNotShowSortsByTheTitle() throws Exception {
    List<Person> people = EntryListFixtures.addPeople(directory, 300);
    EntryListFixtures.define(store, "def-bulk", EntryListFixtures.BULK, "one");
    Client admin = login("admin");
    String list = "/api/directories/def-bulk/entries?pageSize=50&page=2";
    List<String> byCn = EntryListFixtures.sorted(people, Person::cn, false).subList(50, 100);
    // A secret (its order would tell something about its values), or an attribute that is neither
    // shown nor on the form.
    for (String sort : List.of("userPassword", "USERPASSWORD", "2.5.4.35", "carLicense")) {
      assertThat(page(admin, list + "&sort=" + sort).dns()).as(sort).isEqualTo(byCn);
    }
    // On the form (not a column): sorts.
    assertThat(page(admin, list + "&sort=uid").dns()).isEqualTo(EntryListFixtures.sorted(people, Person::uid, false).subList(50, 100));
  }

  @Test
  void aSubtreeSearchIsSortedByTheDirectoryUnlessItAlsoMatchesItsBase() throws Exception {
    List<Person> people = EntryListFixtures.addPeople(directory, 200);
    EntryListFixtures.define(store, "def-bulk", EntryListFixtures.BULK, "sub");
    Client admin = login("admin");
    // The base (an organizational unit) doesn't match: checked once, then one search a page.
    double sortedByDirectory = pages("directory");
    long searches = operations("search");
    Page first = page(admin, "/api/directories/def-bulk/entries?pageSize=25&sort=sn&page=1");
    assertThat(operations("search") - searches).isEqualTo(2);
    searches = operations("search");
    Page second = page(admin, "/api/directories/def-bulk/entries?pageSize=25&sort=sn&page=2");
    assertThat(operations("search") - searches).isEqualTo(1);
    assertThat(pages("directory") - sortedByDirectory).isEqualTo(2);
    List<String> bySn = EntryListFixtures.sorted(people, Person::sn, false);
    assertThat(first.dns()).isEqualTo(bySn.subList(0, 25));
    assertThat(second.dns()).isEqualTo(bySn.subList(25, 50));

    // A base that matches the search itself (a person with people under it) is left out of the
    // list: the portal sorts that search.
    String lead = people.get(0).dn();
    for (int i = 0; i < 30; i++) {
      directory.add("uid=r" + i + "," + lead, Map.of("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"),
          "uid", List.of("r" + i), "cn", List.of("Report " + (29 - i)), "sn", List.of("R")));
    }
    EntryListFixtures.define(store, "def-lead", lead, "sub");
    double sortedByPortal = pages("portal");
    List<String> all = new ArrayList<>();
    for (int p = 1; p <= 3; p++) {
      Page page = page(admin, "/api/directories/def-lead/entries?pageSize=12&page=" + p);
      assertThat(page.total()).isEqualTo(30);
      all.addAll(page.dns());
    }
    assertThat(pages("portal") - sortedByPortal).isEqualTo(3);
    assertThat(all).hasSize(30).doesNotContain(lead);
    List<String> expected = new ArrayList<>();
    for (int i = 29; i >= 0; i--) expected.add("uid=r" + i + "," + lead);
    // By cn ("Report 0" ... "Report 9"), as text.
    expected.sort(java.util.Comparator.comparing(dn -> "report " + (29 - Integer.parseInt(dn.substring(5, dn.indexOf(','))))));
    assertThat(all).isEqualTo(expected);
  }
}
