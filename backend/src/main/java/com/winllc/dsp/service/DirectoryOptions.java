package com.winllc.dsp.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.SearchScope;
import com.winllc.dsp.ldap.DirectoryException;
import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.DirectoryEntry;
import com.winllc.dsp.model.DropdownSource;
import com.winllc.dsp.model.OptionItem;
import com.winllc.dsp.web.ApiException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Options of drop downs backed by a directory search ({@link DropdownSource.Ldap}): the full list
 * (list mode), a search for typed text (search mode, or narrowing a long list), and a lookup of
 * specific values (labels for stored values, and server-side validation that a submitted value
 * really is one of the options, however many there are).
 */
@Service
public class DirectoryOptions {
  /** Most typed words used in one search. */
  static final int MAX_WORDS = 5;
  /** Most values labelled by one {@link #labels} call, and the values per directory search of a lookup. */
  static final int MAX_LOOKUP = 200;
  private static final int SEARCH_CACHE_SIZE = 500;

  private final Map<String, Cached> cache = new LinkedHashMap<>(64, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
      return size() > SEARCH_CACHE_SIZE;
    }
  };

  private record Cached(long at, Page page) {}

  /**
   * Options found. {@code truncated}: more entries matched than {@code limit}. {@code filter}:
   * the LDAP filter that was used (shown when testing the settings).
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Page(List<OptionItem> options, boolean truncated, String filter) {}

  public DirectoryOptions() {}

  private static SearchScope scope(DropdownSource.Ldap src) {
    return "one".equals(src.scope()) ? SearchScope.ONE : SearchScope.SUB;
  }

  private static Filter baseFilter(DropdownSource.Ldap src) {
    try {
      return src.filter() == null || src.filter().isBlank() ? Filter.createPresenceFilter("objectClass") : Filter.create(src.filter().trim());
    } catch (LDAPException e) {
      throw ApiException.badRequest("The drop down's filter is invalid: " + e.getMessage());
    }
  }

  /** The filter for typed text: every word must match one of the search attributes. */
  public static Filter searchFilter(DropdownSource.Ldap src, String query) {
    Filter base = baseFilter(src);
    String q = query == null ? "" : query.trim();
    if (q.isEmpty()) return base;
    // Never a password attribute (one saved before forms refused it): typed text would test its values.
    List<String> attrs = src.effectiveSearchAttributes().stream().filter(a -> !"dn".equalsIgnoreCase(a) && !EntryService.isHidden(a)).toList();
    if (attrs.isEmpty()) return Filter.createANDFilter(base, Filter.createNOTFilter(Filter.createPresenceFilter("objectClass")));
    List<Filter> parts = new ArrayList<>(List.of(base));
    for (String word : Arrays.stream(q.split("\\s+")).limit(MAX_WORDS).toList()) {
      List<Filter> any = new ArrayList<>();
      for (String a : attrs) {
        any.add(switch (src.matchOrDefault()) {
          case "exact" -> Filter.createEqualityFilter(a, word);
          case "startsWith" -> Filter.createSubstringFilter(a, word, null, null);
          default -> Filter.createSubstringFilter(a, null, new String[] {word}, null);
        });
      }
      parts.add(any.size() == 1 ? any.get(0) : Filter.createORFilter(any));
    }
    return Filter.createANDFilter(parts);
  }

  private static List<String> attributes(DropdownSource.Ldap src) {
    Set<String> out = new LinkedHashSet<>();
    out.add(src.labelAttribute());
    if (!src.valueIsDn()) out.add(src.valueAttribute());
    if (src.descriptionAttribute() != null) out.add(src.descriptionAttribute());
    if (src.sortAttribute() != null && !"dn".equalsIgnoreCase(src.sortAttribute())) out.add(src.sortAttribute());
    out.addAll(src.templateAttributes());
    out.removeIf(a -> a.isBlank() || EntryService.isHidden(a) || LdapDirectory.isBinary(a));
    return new ArrayList<>(out);
  }

  /** Most characters of a directory value a label shows; the rest is cut ("…"). */
  static final int MAX_LABEL_VALUE = 500;

  private static final java.util.regex.Pattern EMPTY_BRACKETS = java.util.regex.Pattern.compile("\\(\\s*\\)|\\[\\s*]|<\\s*>");
  private static final java.util.regex.Pattern SPACES = java.util.regex.Pattern.compile("\\s{2,}");
  private static final java.util.regex.Pattern SPACE_BEFORE_SEPARATOR = java.util.regex.Pattern.compile("\\s+([,;:])");
  private static final java.util.regex.Pattern SEPARATOR_AT_END = java.util.regex.Pattern.compile("([,;:\\-–—|/])\\s*$");
  private static final java.util.regex.Pattern SEPARATOR_AT_START = java.util.regex.Pattern.compile("^\\s*([,;:\\-–—|/])");

  /**
   * "{cn} ({mail})": placeholders replaced by the first value; empty brackets and separators dropped.
   *
   * <p>Runs of white space are made one space before the separators are tidied: "white space before
   * a separator" was tried again from every character of a run, so a value holding a long run (a
   * person can write one into their own name) cost time quadratic in its length for every option
   * built from it (P2-ENT-04). The result is the same. A value longer than
   * {@value #MAX_LABEL_VALUE} characters is cut: a label is to be read, not to carry the value.
   */
  static String applyTemplate(String template, DirectoryEntry e) {
    var m = DropdownSource.Ldap.PLACEHOLDER.matcher(template);
    StringBuilder sb = new StringBuilder();
    while (m.find()) {
      String a = m.group(1).trim();
      String v = "dn".equalsIgnoreCase(a) ? e.dn() : e.first(a);
      if (v != null && v.length() > MAX_LABEL_VALUE) {
        int cut = Character.isHighSurrogate(v.charAt(MAX_LABEL_VALUE - 1)) ? MAX_LABEL_VALUE - 1 : MAX_LABEL_VALUE;
        v = v.substring(0, cut) + "…";
      }
      m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(v == null ? "" : v));
    }
    m.appendTail(sb);
    String s = EMPTY_BRACKETS.matcher(sb).replaceAll("");
    s = SPACES.matcher(s).replaceAll(" ");
    s = SPACE_BEFORE_SEPARATOR.matcher(s).replaceAll("$1");
    s = SEPARATOR_AT_END.matcher(s).replaceAll("");
    s = SEPARATOR_AT_START.matcher(s).replaceAll("");
    return SPACES.matcher(s).replaceAll(" ").trim();
  }

  private static List<OptionItem> options(DropdownSource.Ldap src, List<DirectoryEntry> entries) {
    Map<String, OptionItem> out = new LinkedHashMap<>();
    Map<String, String> sortKeys = new LinkedHashMap<>();
    for (DirectoryEntry e : entries) {
      String label = src.labelTemplate() != null && !src.labelTemplate().isBlank() ? applyTemplate(src.labelTemplate(), e) : e.first(src.labelAttribute());
      String description = src.descriptionAttribute() == null ? null : e.first(src.descriptionAttribute());
      List<String> values = src.valueIsDn() ? List.of(e.dn()) : e.values(src.valueAttribute());
      for (String v : values) {
        OptionItem o = new OptionItem(v, label == null || label.isBlank() ? v : label, description);
        if (out.putIfAbsent(v, o) == null) {
          String key = src.sortAttribute() == null ? o.display()
              : "dn".equalsIgnoreCase(src.sortAttribute()) ? e.dn() : java.util.Objects.requireNonNullElse(e.first(src.sortAttribute()), "￿");
          sortKeys.put(v, key.toLowerCase(Locale.ROOT));
        }
      }
    }
    List<OptionItem> sorted = new ArrayList<>(out.values());
    sorted.sort(Comparator.comparing((OptionItem o) -> sortKeys.get(o.value())).thenComparing(OptionItem::display, String.CASE_INSENSITIVE_ORDER));
    return sorted;
  }

  private Page run(LdapDirectory directory, DropdownSource.Ldap src, Filter filter) {
    int limit = src.limitOrDefault();
    LdapDirectory.Result r = directory.search(src.baseDn(), scope(src), filter, limit, attributes(src));
    // The base entry itself is never an option of a sub-tree search.
    List<DirectoryEntry> entries = r.entries().stream().filter(e -> !Dns.equal(e.dn(), src.baseDn())).toList();
    return new Page(options(src, entries), r.truncated(), filter.toString());
  }

  private Page cached(String key, int seconds, java.util.function.Supplier<Page> load) {
    if (seconds > 0) {
      synchronized (cache) {
        Cached c = cache.get(key);
        if (c != null && System.currentTimeMillis() - c.at() < seconds * 1000L) return c.page();
      }
    }
    Page page = load.get();
    if (seconds > 0) {
      synchronized (cache) {
        cache.put(key, new Cached(System.currentTimeMillis(), page));
      }
    }
    return page;
  }

  /** All options (up to the limit), searched in {@code directory} (the definition's). */
  public Page list(LdapDirectory directory, DropdownSource.Ldap src) {
    return cached(directory.id() + "\u0000" + src + "\u0000", src.cacheSecondsOrDefault(), () -> run(directory, src, baseFilter(src)));
  }

  /** Options matching typed text; fewer than {@code minChars} characters gives no options. */
  public Page search(LdapDirectory directory, DropdownSource.Ldap src, String query) {
    String q = query == null ? "" : query.trim();
    if (q.isEmpty() && !src.searchMode()) return list(directory, src);
    if (q.length() < src.minCharsOrDefault()) return new Page(List.of(), false, null);
    // Searches are reused briefly (typing the same text again), at most as long as the list.
    int seconds = Math.min(src.cacheSecondsOrDefault(), 30);
    return cached(directory.id() + "\u0000" + src + "\u0000" + q.toLowerCase(Locale.ROOT), seconds, () -> run(directory, src, searchFilter(src, q)));
  }

  /** {@link #lookup} of at most the first {@value #MAX_LOOKUP} values: labels for values a user is shown. */
  public List<OptionItem> labels(LdapDirectory directory, DropdownSource.Ldap src, Collection<String> values) {
    return lookup(directory, src, values.stream().filter(v -> v != null && !v.isBlank()).distinct().limit(MAX_LOOKUP).toList());
  }

  /**
   * The options for these values, as submitted (values that aren't options are left out). Used
   * to validate input without loading every option: every value is resolved, in searches of
   * {@value #MAX_LOOKUP} values at a time.
   */
  public List<OptionItem> lookup(LdapDirectory directory, DropdownSource.Ldap src, Collection<String> values) {
    List<String> wanted = values.stream().filter(v -> v != null && !v.isBlank()).distinct().toList();
    if (wanted.isEmpty()) return List.of();
    Filter base = baseFilter(src);
    Map<String, OptionItem> found = new LinkedHashMap<>();
    if (src.valueIsDn()) {
      List<String> inside = wanted.stream().filter(v -> {
        if (!Dns.isValid(v)) return false;
        int depth = Dns.depthBelow(v, src.baseDn());
        return depth >= 1 && !("one".equals(src.scope()) && depth != 1);
      }).toList();
      // A few searches for all of them, not one read per value (ENT-03).
      Map<String, DirectoryEntry> hits = inside.isEmpty() ? Map.of() : directory.findByDn(inside, base, attributes(src));
      for (String v : inside) {
        DirectoryEntry hit = hits.get(LdapDirectory.normalDn(v));
        if (hit != null) {
          OptionItem o = options(src, List.of(hit)).get(0);
          found.put(v, new OptionItem(v, o.label(), o.description()));
        }
      }
      return new ArrayList<>(found.values());
    }
    for (int from = 0; from < wanted.size(); from += MAX_LOOKUP) {
      List<String> chunk = wanted.subList(from, Math.min(wanted.size(), from + MAX_LOOKUP));
      Filter any = Filter.createORFilter(chunk.stream().map(v -> Filter.createEqualityFilter(src.valueAttribute(), v)).toList());
      LdapDirectory.Result result = directory.search(src.baseDn(), scope(src), Filter.createANDFilter(base, any), chunk.size() * 2 + 10,
          attributes(src));
      match(src, chunk, result.entries(), found);
      if (result.truncated()) {
        // Many entries share some of these values (a department, say), so the answer was cut short
        // before every value appeared: look up each value still missing on its own; one entry is enough (ENT-18).
        for (String v : chunk) {
          if (found.containsKey(v)) continue;
          Filter one = Filter.createANDFilter(base, Filter.createEqualityFilter(src.valueAttribute(), v));
          match(src, List.of(v), directory.search(src.baseDn(), scope(src), one, 1, attributes(src)).entries(), found);
        }
      }
    }
    // As submitted, whatever order the searches found them in.
    Map<String, OptionItem> ordered = new LinkedHashMap<>();
    for (String v : wanted) {
      OptionItem o = found.get(v);
      if (o != null) ordered.put(v, o);
    }
    return new ArrayList<>(ordered.values());
  }

  /** Adds to {@code found} the values of {@code chunk} that {@code entries} hold as options. */
  private void match(DropdownSource.Ldap src, List<String> chunk, List<DirectoryEntry> entries, Map<String, OptionItem> found) {
    // The directory matched with the attribute's matching rule (usually case-insensitive).
    Map<String, OptionItem> byValue = new java.util.HashMap<>();
    for (OptionItem o : options(src, entries)) byValue.putIfAbsent(o.value().toLowerCase(Locale.ROOT), o);
    for (String v : chunk) {
      OptionItem o = byValue.get(v.toLowerCase(Locale.ROOT));
      if (o != null) found.put(v, new OptionItem(v, o.label(), o.description()));
    }
  }

  public void clearCache() {
    synchronized (cache) {
      cache.clear();
    }
  }
}
