package com.winllc.dsp.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.audit.AuditEvent;
import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.service.EntryChanged;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * HOOK-01: the members a change added and removed are worked out in linear time, with exactly the
 * answers of the former comparison of each value with every other.
 */
class WebhookMemberDiffTest {
  /** The former implementation, kept here as the reference. */
  static List<String> reference(List<String> values, List<String> others, boolean dn) {
    return values.stream().filter(v -> others.stream().noneMatch(o -> dn ? Dns.equal(o, v) || o.equalsIgnoreCase(v) : o.equalsIgnoreCase(v)))
        .toList();
  }

  /** A member value written one of several ways: case, spaces, escapes, or not a DN at all. */
  static String spelling(Random r, int person) {
    String uid = "user" + person;
    return switch (r.nextInt(7)) {
      case 0 -> "uid=" + uid + ",ou=people,dc=example,dc=com";
      case 1 -> "UID=" + uid.toUpperCase(Locale.ROOT) + ",OU=People,DC=Example,DC=com";
      case 2 -> "uid=" + uid + ", ou=people, dc=example, dc=com";
      case 3 -> "uid=" + uid + ",ou=people,dc=example,dc=org";
      case 4 -> uid;
      case 5 -> uid.toUpperCase(Locale.ROOT);
      default -> "cn=" + uid + "\\, jr,ou=people,dc=example,dc=com";
    };
  }

  @Test
  void answersAsTheFormerComparisonDidOnRandomMembers() {
    Random r = new Random(42);
    for (int trial = 0; trial < 300; trial++) {
      List<String> before = new ArrayList<>();
      List<String> after = new ArrayList<>();
      int people = 1 + r.nextInt(40);
      for (int i = 0, n = r.nextInt(60); i < n; i++) before.add(spelling(r, r.nextInt(people)));
      for (int i = 0, n = r.nextInt(60); i < n; i++) after.add(spelling(r, r.nextInt(people)));
      for (boolean dn : new boolean[] {true, false}) {
        assertThat(WebhookService.notIn(after, before, dn)).as("added, trial %d", trial).isEqualTo(reference(after, before, dn));
        assertThat(WebhookService.notIn(before, after, dn)).as("removed, trial %d", trial).isEqualTo(reference(before, after, dn));
      }
    }
  }

  @Test
  void tenThousandAgainstTenThousandMembersTakesLittleTime() {
    List<String> before = new ArrayList<>();
    List<String> after = new ArrayList<>();
    for (int i = 0; i < 10_000; i++) before.add("uid=user" + i + ",ou=people,dc=example,dc=com");
    // Half the same people written differently, half new ones.
    for (int i = 5_000; i < 15_000; i++) after.add("UID=user" + i + ", OU=People, DC=example, DC=com");
    EntryChanged change = new EntryChanged(EntryChanged.UPDATE, "def-groups", "form-group", "cn=big,ou=groups,dc=example,dc=com", null, "big",
        List.of(new AuditEvent.Change("member", before, after)), false, new EntryChanged.Actor("admin", "password", null), "default");
    long best = Long.MAX_VALUE;
    List<Map.Entry<String, Map<String, Object>>> events = null;
    for (int run = 0; run < 3; run++) {
      long start = System.nanoTime();
      events = WebhookService.events(change);
      best = Math.min(best, System.nanoTime() - start);
    }
    Map<String, Object> membership = events.stream().filter(e -> e.getKey().equals("group.membership_changed")).findFirst().orElseThrow()
        .getValue();
    assertThat((List<?>) membership.get("added")).hasSize(WebhookService.MAX_MEMBERS);
    assertThat(membership.get("truncated")).isEqualTo(true);
    assertThat(WebhookService.notIn(after, before, true)).hasSize(5_000);
    assertThat(WebhookService.notIn(before, after, true)).hasSize(5_000);
    // Under 200 ms on a developer machine; the bound leaves room for a slow CI runner. The former
    // comparison made 100 million DN comparisons here, each parsing two DNs: minutes.
    System.out.printf("HOOK-01 diff, 10k vs 10k members: %d ms%n", best / 1_000_000);
    assertThat(best / 1_000_000).isLessThan(2_000);
  }
}
