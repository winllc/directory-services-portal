package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.winllc.dsp.ldap.LdapDirectory;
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
 * ENT-08 (quick win): paging through the entry list reuses the search page 1 made, instead of
 * reading up to 1000 entries again for every page, and a change through the portal is seen at once.
 */
class EntryListPagingTest extends ApiTestSupport {
  static final String ALICE = "uid=alice,ou=people," + B;
  static final String LIST = "/api/directories/def-staff/entries?pageSize=3&sort=title";

  @Autowired MeterRegistry meters;
  @Autowired LdapDirectory directory;
  long searches() {
    return meters.find("ens.dsp.ldap.operation").tag("operation", "search").timers().stream().mapToLong(Timer::count).sum();
  }

  List<String> page(Client c, int page, String extra) throws Exception {
    MvcResult r = c.get(LIST + "&page=" + page + extra);
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
    List<String> dns = new ArrayList<>();
    body(r).get("entries").forEach(e -> dns.add(e.get("dn").asString()));
    return dns;
  }

  @Test
  void laterPagesReuseTheSearchOfPageOne() throws Exception {
    Client alice = login("alice");
    long before = searches();
    List<String> all = new ArrayList<>(page(alice, 1, ""));
    assertThat(searches() - before).isEqualTo(1);
    JsonNode first = body(alice.get(LIST + "&page=1"));
    int total = first.get("total").asInt();
    assertThat(total).isGreaterThan(6);
    before = searches();
    for (int p = 2; (p - 1) * 3 < total; p++) all.addAll(page(alice, p, ""));
    // Every later page came from page 1's search, and together they are the whole sorted list.
    assertThat(searches() - before).isZero();
    assertThat(all).hasSize(total).doesNotHaveDuplicates();
    List<String> whole = new ArrayList<>();
    body(alice.get("/api/directories/def-staff/entries?pageSize=200&sort=title")).get("entries").forEach(e -> whole.add(e.get("dn").asString()));
    assertThat(all).isEqualTo(whole);

    // Another sort order, or another user, searches for itself.
    Client admin = login("admin");
    before = searches();
    page(alice, 2, "&order=desc");
    page(admin, 2, "");
    assertThat(searches() - before).isEqualTo(2);
  }

  @Test
  void aChangeThroughThePortalIsSeenOnTheNextPage() throws Exception {
    Client alice = login("alice");
    page(alice, 1, "");
    long before = searches();
    page(alice, 2, "");
    assertThat(searches() - before).isZero();

    MvcResult saved = login("erin").put("/api/directories/def-staff/entry" + q(ALICE), Map.of("values", Map.of("title", "Aardvark keeper")));
    assertThat(status(saved)).as(saved.getResponse().getContentAsString()).isEqualTo(200);
    before = searches();
    page(alice, 2, "");
    assertThat(searches() - before).isEqualTo(1);
    // Sorted by title, alice now comes first.
    assertThat(page(alice, 1, "").get(0)).isEqualTo(ALICE);
  }

  @Test
  void pageOneAlwaysShowsTheDirectoryAsItIs() throws Exception {
    Client alice = login("alice");
    page(alice, 1, "");
    // Changed behind the portal's back: page 1 searches again and shows it.
    directory.modify(ALICE, List.of(new Modification(ModificationType.REPLACE, "title", "Aardvark keeper")));
    long before = searches();
    assertThat(page(alice, 1, "").get(0)).isEqualTo(ALICE);
    assertThat(searches() - before).isEqualTo(1);
  }
}
