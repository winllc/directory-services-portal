package com.winllc.dsp;

import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.store.ConfigStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;

/**
 * Many people under {@code ou=bulk} for the entry list tests (ENT-08, 2.4), and the order a
 * case-insensitive sort gives them.
 */
final class EntryListFixtures {
  static final String BULK = "ou=bulk," + ApiTestSupport.B;

  /** One person: uid, surname (distinct), title (distinct, or null), and whether "keep" is in its cn. */
  record Person(String uid, String sn, String title, boolean keep) {
    String dn() {
      return "uid=" + uid + "," + BULK;
    }

    String cn() {
      return (keep ? "Keep " : "Bulk ") + uid;
    }
  }

  private EntryListFixtures() {}

  /** Adds {@code n} people under {@link #BULK}; every third has "Keep" in its cn, every seventh has no title. */
  static List<Person> addPeople(LdapDirectory directory, int n) {
    directory.add(BULK, Map.of("objectClass", List.of("top", "organizationalUnit"), "ou", List.of("bulk")));
    Random random = new Random(2026);
    List<Person> people = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      String uid = String.format(Locale.ROOT, "b%05d", i);
      String sn = (char) ('A' + random.nextInt(26)) + Integer.toString(random.nextInt(1_000_000), 36) + "x" + i;
      if (random.nextBoolean()) sn = sn.toLowerCase(Locale.ROOT);
      String title = i % 7 == 0 ? null : "T" + Integer.toString(random.nextInt(1_000_000), 36) + "-" + i;
      Person p = new Person(uid, sn, title, i % 3 == 0);
      Map<String, List<String>> a = new LinkedHashMap<>();
      a.put("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"));
      a.put("uid", List.of(uid));
      a.put("cn", List.of(p.cn()));
      a.put("sn", List.of(sn));
      if (title != null) a.put("title", List.of(title));
      // A secret whose order is the reverse of the surnames': sorting on it must not show it.
      a.put("userPassword", List.of("pw-" + (n - i)));
      directory.add(p.dn(), a);
      people.add(p);
    }
    return people;
  }

  /** A definition like the staff directory's, over {@code baseDn}. */
  static void define(ConfigStore store, String id, String baseDn, String scope) {
    store.update(d -> {
      DirectoryDefinition staff = d.definitions.stream().filter(x -> x.id().equals("def-staff")).findFirst().orElseThrow();
      d.definitions.add(new DirectoryDefinition(id, id, id, null, staff.formId(), baseDn, scope, "(objectClass=inetOrgPerson)", "readonly", false,
          staff.listAttributes(), List.of("cn"), staff.titleAttribute(), List.of(), staff.selfMatch(), null, staff.createdAt(), staff.updatedAt()));
      return null;
    });
  }

  /** The DNs in the order a case-insensitive sort on {@code key} gives: values missing last either way, ties by DN. */
  static List<String> sorted(List<Person> people, Function<Person, String> key, boolean desc) {
    Comparator<String> values = desc ? Comparator.reverseOrder() : Comparator.naturalOrder();
    return people.stream()
        .sorted(Comparator.comparing((Person p) -> key.apply(p) == null ? null : key.apply(p).toLowerCase(Locale.ROOT), Comparator.nullsLast(values))
            .thenComparing(p -> p.dn().toLowerCase(Locale.ROOT)))
        .map(Person::dn)
        .toList();
  }
}
