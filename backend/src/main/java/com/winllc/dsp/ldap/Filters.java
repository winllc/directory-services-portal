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

  /** The attributes a filter tests, as written in it (names, aliases or OIDs, options included), in order. */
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
      default -> out.add(f.getAttributeName() == null ? EVERY_ATTRIBUTE : f.getAttributeName());
    }
  }
}
