package com.winllc.dsp.ldap;

import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPException;
import java.util.LinkedHashSet;
import java.util.Set;

/** What an LDAP filter tests: read in one place by everything that decides whether a filter may be used. */
public final class Filters {
  /** In {@link #attributes}: an extensible match that names no attribute, which tests every attribute of an entry. */
  public static final String EVERY_ATTRIBUTE = "*";

  private Filters() {}

  /**
   * The attributes a filter tests (names, aliases or OIDs, options included), in order. As written
   * in it, but for what some servers accept around a name and take no notice of: spaces, and the
   * {@code OID.} some write before a numeric OID. Left on, {@code (userPassword =a*)} would name an
   * attribute nothing knows, and pass every check on the names.
   */
  public static Set<String> attributes(Filter filter) {
    Set<String> out = new LinkedHashSet<>();
    collect(filter, out);
    return out;
  }

  /** As {@link #attributes(Filter)}; empty for text that is blank or not a filter (its syntax is checked where it is entered). */
  public static Set<String> attributes(String filter) {
    if (filter == null || filter.isBlank()) return Set.of();
    try {
      return attributes(Filter.create(filter.trim()));
    } catch (LDAPException e) {
      return Set.of();
    }
  }

  private static void collect(Filter f, Set<String> out) {
    switch (f.getFilterType()) {
      case Filter.FILTER_TYPE_AND, Filter.FILTER_TYPE_OR -> {
        for (Filter c : f.getComponents()) collect(c, out);
      }
      case Filter.FILTER_TYPE_NOT -> collect(f.getNOTComponent(), out);
      default -> out.add(f.getAttributeName() == null ? EVERY_ATTRIBUTE : plain(f.getAttributeName()));
    }
  }

  private static String plain(String name) {
    String n = name.strip();
    if (n.regionMatches(true, 0, "OID.", 0, 4)) n = n.substring(4).strip();
    int option = n.indexOf(';');
    // Around the name itself too: "userPassword ;binary".
    return option < 0 ? n : n.substring(0, option).strip() + n.substring(option).strip();
  }
}
