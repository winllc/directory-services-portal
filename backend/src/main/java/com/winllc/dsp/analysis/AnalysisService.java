package com.winllc.dsp.analysis;

import com.winllc.dsp.analysis.AnalysisDefinition.AttributeMapping;
import com.winllc.dsp.analysis.AnalysisDefinition.CompareOptions;
import com.winllc.dsp.analysis.AnalysisDefinition.Rule;
import com.winllc.dsp.analysis.AnalysisDefinition.Source;
import com.winllc.dsp.analysis.AnalysisResult.AttributeStats;
import com.winllc.dsp.analysis.AnalysisResult.CompareRow;
import com.winllc.dsp.analysis.AnalysisResult.CompareSummary;
import com.winllc.dsp.analysis.AnalysisResult.Difference;
import com.winllc.dsp.analysis.AnalysisResult.Issue;
import com.winllc.dsp.analysis.AnalysisResult.QualitySummary;
import com.winllc.dsp.analysis.AnalysisResult.RuleStats;
import com.winllc.dsp.analysis.AnalysisResult.SourceStats;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.jobs.JobContext;
import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.metrics.ValueTransform;
import com.winllc.dsp.model.DirectoryEntry;
import com.winllc.dsp.model.DropdownSource;
import com.winllc.dsp.model.FormField;
import com.winllc.dsp.model.OptionItem;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.schema.SchemaService;
import com.winllc.dsp.service.DataSources;
import com.winllc.dsp.service.EntryService;
import com.winllc.dsp.service.EntryValues;
import com.winllc.dsp.service.FormValidator;
import com.winllc.dsp.util.SafeRegex;
import com.winllc.dsp.web.ApiException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.stereotype.Service;

/**
 * Runs comparisons and data-quality checks. Each source is read once with a paged scan (see
 * {@link DataSources}); counts always cover every entry read, while the lists of individual
 * findings are capped at {@code portal.metrics.max-issues}.
 */
@Service
public class AnalysisService {
  /** Most distinct DNs looked up by one run's {@code dnExists} rules. */
  static final int MAX_DN_LOOKUPS = 5_000;
  /** Referenced DNs checked between two looks at whether the job was cancelled. */
  static final int DN_CHECK_CHUNK = 1_000;
  private static final int MAX_VALUES_SHOWN = 10;
  private static final int MAX_VALUE_LENGTH = 200;

  private final DataSources sources;
  private final EntryService entries;
  private final SchemaService schema;
  private final int maxEntries;
  private final int maxIssues;

  public AnalysisService(DataSources sources, EntryService entries, SchemaService schema, PortalProperties props) {
    this.sources = sources;
    this.entries = entries;
    this.schema = schema;
    this.maxEntries = Math.max(1, props.getMetrics().getMaxEntries());
    this.maxIssues = Math.max(1, props.getMetrics().getMaxIssues());
    this.regexBudgetNanos = Math.max(1, props.getMetrics().getAnalysisPatternSeconds()) * 1_000_000_000L;
  }

  /** Reject definitions that can't run; field names match the editor ({@code sources[1].keyAttribute}, ...). */
  public static void check(AnalysisDefinition a) {
    List<Source> src = a.sources() == null ? List.of() : a.sources();
    if ("compare".equals(a.type())) {
      if (src.size() < 2) throw ApiException.badRequest("A comparison needs at least two sources", Map.of("sources", "Add at least two sources"));
      for (int i = 0; i < src.size(); i++) {
        if (src.get(i).keyAttribute() == null || src.get(i).keyAttribute().isBlank()) {
          throw ApiException.badRequest("Every source needs a key attribute", Map.of("sources[" + i + "].keyAttribute", "Required"));
        }
      }
      List<AttributeMapping> maps = a.compare() == null || a.compare().attributes() == null ? List.of() : a.compare().attributes();
      for (int i = 0; i < maps.size(); i++) {
        int n = maps.get(i).attributes().size();
        if (n != 1 && n != src.size()) {
          throw ApiException.badRequest("Give one attribute for all sources, or one per source",
              Map.of("compare.attributes[" + i + "]", "Give one attribute, or one per source"));
        }
      }
    } else {
      if (src.isEmpty()) throw ApiException.badRequest("Add at least one source", Map.of("sources", "Add at least one source"));
      boolean formRules = a.quality() != null && a.quality().formRules();
      List<Rule> rules = a.quality() == null || a.quality().rules() == null ? List.of() : a.quality().rules();
      if (!formRules && rules.isEmpty()) {
        throw ApiException.badRequest("Add a rule or use the form rules", Map.of("quality.rules", "Add a rule or use the form rules"));
      }
      for (int i = 0; i < rules.size(); i++) checkRule(rules.get(i), "quality.rules[" + i + "]");
    }
  }

  private static void checkRule(Rule r, String field) {
    switch (r.type()) {
      case "pattern" -> {
        try {
          SafeRegex.compile(r.pattern(), true, r.caseInsensitive());
        } catch (IllegalArgumentException e) {
          throw ApiException.badRequest(e.getMessage(), Map.of(field + ".pattern", e.getMessage()));
        }
      }
      case "format" -> {
        if (r.format() == null) throw ApiException.badRequest("Choose a format", Map.of(field + ".format", "Required"));
      }
      case "allowedValues" -> {
        if (r.values() == null || r.values().isEmpty()) throw ApiException.badRequest("List the allowed values", Map.of(field + ".values", "Required"));
      }
      case "length" -> {
        if (r.min() == null && r.max() == null) throw ApiException.badRequest("Set a minimum or maximum length", Map.of(field + ".min", "Required"));
        if (r.min() != null && r.max() != null && r.min() > r.max()) {
          throw ApiException.badRequest("The minimum is above the maximum", Map.of(field + ".min", "Must not exceed the maximum"));
        }
      }
      default -> {}
    }
  }

  public AnalysisResult run(SessionUser user, AnalysisDefinition a) {
    check(a);
    long started = System.currentTimeMillis();
    List<DataSources.Source> resolved = new ArrayList<>();
    for (int i = 0; i < a.sources().size(); i++) {
      Source s = a.sources().get(i);
      resolved.add(sources.resolve(user, s.definitionId(), s.filter(), "sources[" + i + "].filter"));
    }
    List<String> labels = labels(a.sources(), resolved);
    // Values are compared by the first source's directory's schema (attribute names and aliases).
    EntryValues values = new EntryValues(schema.mergedIndex(resolved.isEmpty() ? null : resolved.get(0).definition().directory()));
    if ("compare".equals(a.type())) {
      AnalysisResult.Compare c = compare(a, resolved, labels, values);
      // P2-JOB-04: a comparison's result carried no warnings, whatever it left out.
      List<String> cut = new ArrayList<>();
      for (SourceStats st : c.sources()) {
        if (st.truncated()) {
          cut.add("Only the first " + st.entries() + " entries of " + st.label() + " were read (the scan limit): a key not found among them is not"
              + " reported as missing from it");
        }
      }
      long unchecked = c.summary().unchecked() == null ? 0 : c.summary().unchecked();
      if (unchecked > 0) {
        cut.add(unchecked + (unchecked == 1 ? " key was" : " keys were") + " not checked against every source, and "
            + (unchecked == 1 ? "is" : "are") + " not listed");
      }
      return new AnalysisResult("compare", Instant.now().toString(), System.currentTimeMillis() - started, c, null, cut.isEmpty() ? null : cut);
    }
    List<String> warnings = new ArrayList<>();
    AnalysisResult.Quality q = quality(a, resolved, labels, values, warnings);
    return new AnalysisResult("quality", Instant.now().toString(), System.currentTimeMillis() - started, null, q,
        warnings.isEmpty() ? null : warnings);
  }

  /** Source labels, made distinct when the same directory appears twice. */
  private static List<String> labels(List<Source> in, List<DataSources.Source> resolved) {
    List<String> out = new ArrayList<>();
    Map<String, Integer> seen = new HashMap<>();
    for (int i = 0; i < in.size(); i++) {
      String l = in.get(i).label() != null && !in.get(i).label().isBlank() ? in.get(i).label().trim() : resolved.get(i).label();
      int n = seen.merge(l.toLowerCase(Locale.ROOT), 1, Integer::sum);
      out.add(n == 1 ? l : l + " (" + n + ")");
    }
    return out;
  }

  private static List<String> shown(List<String> values) {
    List<String> out = new ArrayList<>();
    for (String v : values) {
      if (out.size() == MAX_VALUES_SHOWN) {
        out.add("… " + (values.size() - MAX_VALUES_SHOWN) + " more");
        break;
      }
      out.add(v.length() > MAX_VALUE_LENGTH ? v.substring(0, MAX_VALUE_LENGTH) + "…" : v);
    }
    return out;
  }

  // ---------------------------------------------------------------------------
  // Comparison
  // ---------------------------------------------------------------------------

  /** One entry as seen by a comparison: its DN and each compared attribute's {@link Values}. */
  private record Projection(String dn, List<Values> values) {}

  /**
   * One compared attribute of an entry, as little as the comparison needs (ANA-01): a 128-bit
   * fingerprint of its normalized values, which decides whether sources agree, and the values as
   * a finding shows them ({@link #shown}). Before, every raw value was kept until the end, for
   * every entry of every source: a group's members, for instance, all of them.
   */
  private record Values(long hi, long lo, List<String> shown) {
    boolean sameAs(Values o) {
      return hi == o.hi && lo == o.lo;
    }
  }

  private static final ThreadLocal<MessageDigest> SHA256 = ThreadLocal.withInitial(() -> {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  });

  /** The fingerprint of normalized values (SHA-256, the first 128 bits): each value length-prefixed, so lists can't run together. */
  private static Values values(List<String> raw, CompareOptions o) {
    MessageDigest md = SHA256.get();
    md.reset();
    byte[] length = new byte[4];
    for (String n : normalized(raw, o)) {
      byte[] b = n.getBytes(StandardCharsets.UTF_8);
      length[0] = (byte) (b.length >>> 24);
      length[1] = (byte) (b.length >>> 16);
      length[2] = (byte) (b.length >>> 8);
      length[3] = (byte) b.length;
      md.update(length);
      md.update(b);
    }
    ByteBuffer d = ByteBuffer.wrap(md.digest());
    return new Values(d.getLong(), d.getLong(), List.copyOf(shown(raw)));
  }

  private static final java.util.regex.Pattern WHITESPACE = java.util.regex.Pattern.compile("\\s+");
  private static final java.util.regex.Pattern INTEGER = java.util.regex.Pattern.compile("^-?\\d+$");

  /**
   * {@code s} as a normalized DN, or null when it isn't one (or is the empty DN): parsed once, where
   * it was parsed to check it and again to normalize it, for every value (ANA-07).
   */
  private static String normalDn(String s) {
    if (s == null || s.isBlank()) return null;
    try {
      com.unboundid.ldap.sdk.DN dn = new com.unboundid.ldap.sdk.DN(s);
      return dn.isNullDN() ? null : dn.toNormalizedString();
    } catch (com.unboundid.ldap.sdk.LDAPException e) {
      return null;
    }
  }

  private static String normalize(String v, CompareOptions o) {
    String s = v.trim();
    if (o.normalizeWhitespace()) s = WHITESPACE.matcher(s).replaceAll(" ");
    // DNs compare by their normalized form: "uid=Bob, ou=People" equals "uid=bob,ou=people".
    String dn = s.indexOf('=') > 0 ? normalDn(s) : null;
    if (dn != null) return dn;
    return o.ignoreCase() ? s.toLowerCase(Locale.ROOT) : s;
  }

  private static List<String> normalized(List<String> values, CompareOptions o) {
    List<String> out = new ArrayList<>();
    for (String v : values) {
      String n = normalize(v, o);
      if (!n.isEmpty()) out.add(n);
    }
    if (o.ignoreOrder()) {
      out = new ArrayList<>(new java.util.TreeSet<>(out));
    }
    return out;
  }

  private AnalysisResult.Compare compare(AnalysisDefinition a, List<DataSources.Source> resolved, List<String> labels, EntryValues values) {
    CompareOptions o = a.compare() != null ? a.compare() : new CompareOptions(List.of(), null, null, null, null);
    List<AttributeMapping> maps = o.attributes() == null ? List.of() : o.attributes();
    int n = resolved.size();
    // attrs[m][s]: attribute compared by mapping m in source s.
    String[][] attrs = new String[maps.size()][n];
    for (int m = 0; m < maps.size(); m++) {
      for (int s = 0; s < n; s++) {
        List<String> names = maps.get(m).attributes();
        attrs[m][s] = names.size() == 1 ? names.get(0) : names.get(s);
        sources.requireAttribute(resolved.get(s), attrs[m][s], "compare.attributes[" + m + "]");
      }
    }
    for (int s = 0; s < n; s++) sources.requireAttribute(resolved.get(s), a.sources().get(s).keyAttribute(), "sources[" + s + "].keyAttribute");

    List<Map<String, List<Projection>>> byKey = new ArrayList<>();
    List<SourceStats> stats = new ArrayList<>();
    // Sources larger than the scan limit: what was not read of them cannot be called missing (P2-JOB-04).
    boolean[] cutShort = new boolean[n];
    for (int s = 0; s < n; s++) {
      String keyAttr = a.sources().get(s).keyAttribute();
      Set<String> wanted = new LinkedHashSet<>();
      wanted.add(keyAttr);
      for (String[] row : attrs) wanted.add(row[s]);
      Map<String, List<Projection>> keyed = new HashMap<>();
      long[] missingKey = {0};
      final int src = s;
      LdapDirectory.ScanResult scan = sources.scan(resolved.get(s), wanted, maxEntries, e -> {
        List<String> keys = values.get(e, keyAttr);
        if (keys.isEmpty() || keys.get(0).isBlank()) {
          missingKey[0]++;
          return;
        }
        String key = keys.get(0).trim();
        String dnKey = key.indexOf('=') > 0 ? normalDn(key) : null;
        if (dnKey != null) key = dnKey;
        else if (o.keyIgnoreCase()) key = key.toLowerCase(Locale.ROOT);
        List<Values> vals = new ArrayList<>(attrs.length);
        for (String[] row : attrs) vals.add(values(values.get(e, row[src]), o));
        keyed.computeIfAbsent(key, k -> new ArrayList<>(1)).add(new Projection(e.dn(), vals));
      });
      long dup = keyed.values().stream().filter(l -> l.size() > 1).count();
      cutShort[s] = scan.truncated();
      stats.add(new SourceStats(labels.get(s), resolved.get(s).definition().id(), resolved.get(s).definition().name(), scan.entries(),
          scan.truncated(), (long) keyed.size(), missingKey[0], dup));
      byKey.add(keyed);
    }

    JobContext comparing = JobContext.current();
    comparing.phase("Comparing", null);
    TreeMap<String, Boolean> allKeys = new TreeMap<>();
    byKey.forEach(m -> m.keySet().forEach(k -> allKeys.put(k, true)));
    long inAll = 0;
    long identical = 0;
    long different = 0;
    long partial = 0;
    long unchecked = 0;
    long duplicates = 0;
    long[] onlyIn = new long[n];
    long[] attrDiffs = new long[maps.size()];
    List<CompareRow> rows = new ArrayList<>();
    long rowCount = 0;
    long compared = 0;
    for (String key : allKeys.keySet()) {
      if ((++compared & 0xfff) == 0) comparing.checkCancelled();
      List<Boolean> present = new ArrayList<>();
      List<List<String>> dns = new ArrayList<>();
      int count = 0;
      int last = -1;
      boolean dup = false;
      // Not found in a source that was read completely: missing. Not found among the entries read of
      // one that was cut short: not known.
      boolean missing = false;
      boolean unknown = false;
      for (int s = 0; s < n; s++) {
        List<Projection> p = byKey.get(s).get(key);
        // false also where the source was cut short: readers tell "not checked" from the source's
        // truncated flag, and a replica still on an earlier release reads these rows too.
        present.add(p != null);
        dns.add(p == null ? null : p.stream().map(Projection::dn).limit(MAX_VALUES_SHOWN).toList());
        if (p != null) {
          count++;
          last = s;
          if (p.size() > 1) dup = true;
        } else if (cutShort[s]) {
          unknown = true;
        } else {
          missing = true;
        }
      }
      if (dup) duplicates++;
      String status;
      List<Difference> diffs = null;
      if (count < n && !missing) {
        // Before: a finding "missing from a source", for every entry beyond that source's scan limit.
        unchecked++;
        if (!dup) continue;
        status = "duplicate";
      } else if (count < n) {
        partial++;
        if (count == 1 && !unknown) onlyIn[last]++;
        status = "missing";
      } else {
        inAll++;
        diffs = new ArrayList<>();
        for (int m = 0; m < maps.size(); m++) {
          Values first = null;
          boolean same = true;
          List<List<String>> raw = new ArrayList<>();
          for (int s = 0; s < n; s++) {
            Values v = byKey.get(s).get(key).get(0).values().get(m);
            raw.add(v.shown());
            if (first == null) first = v;
            else if (!first.sameAs(v)) same = false;
          }
          if (!same) {
            attrDiffs[m]++;
            String label = maps.get(m).label() != null && !maps.get(m).label().isBlank() ? maps.get(m).label() : String.join(" / ", new LinkedHashSet<>(List.of(attrs[m])));
            diffs.add(new Difference(label, raw));
          }
        }
        if (diffs.isEmpty()) {
          identical++;
          status = dup ? "duplicate" : "identical";
        } else {
          different++;
          status = "different";
        }
      }
      if ("identical".equals(status)) continue;
      rowCount++;
      if (rows.size() < maxIssues) {
        // Values of every compared attribute, so the row shows what is (or isn't) there.
        if ("missing".equals(status) && !maps.isEmpty()) {
          diffs = new ArrayList<>();
          for (int m = 0; m < maps.size(); m++) {
            List<List<String>> raw = new ArrayList<>();
            for (int s = 0; s < n; s++) {
              List<Projection> p = byKey.get(s).get(key);
              raw.add(p == null ? null : p.get(0).values().get(m).shown());
            }
            String label = maps.get(m).label() != null && !maps.get(m).label().isBlank() ? maps.get(m).label() : attrs[m][0];
            diffs.add(new Difference(label, raw));
          }
        }
        rows.add(new CompareRow(key, status, dup ? true : null, present, dns, diffs == null || diffs.isEmpty() ? null : diffs));
      }
    }
    List<AttributeStats> attributeStats = new ArrayList<>();
    for (int m = 0; m < maps.size(); m++) {
      String label = maps.get(m).label() != null && !maps.get(m).label().isBlank() ? maps.get(m).label() : String.join(" / ", new LinkedHashSet<>(List.of(attrs[m])));
      attributeStats.add(new AttributeStats(label, List.of(attrs[m]), attrDiffs[m]));
    }
    List<Long> only = new ArrayList<>();
    for (long v : onlyIn) only.add(v);
    return new AnalysisResult.Compare(stats,
        new CompareSummary(allKeys.size(), inAll, identical, different, partial, only, duplicates, unchecked == 0 ? null : unchecked),
        attributeStats, rows, rowCount, rowCount > rows.size());
  }

  // ---------------------------------------------------------------------------
  // Quality
  // ---------------------------------------------------------------------------

  /** A rule ready to evaluate: either an explicit rule or one form field's rules in one source. */
  private record Check(String id, String label, String attribute, String type, String severity, Integer source, Rule rule,
      FormField field, List<OptionItem> options, SafeRegex regex, Set<String> allowed) {}

  /** An entry that holds a value, remembered for the unique rule. */
  private record Holder(int source, String dn, String title, String value) {}

  private static boolean isDnExists(Check c) {
    return c.field() == null && "dnExists".equals(c.rule().type());
  }

  /**
   * dnExists, first pass: the distinct DNs that entries refer to, by directory, at most
   * {@link #MAX_DN_LOOKUPS} in all, and then which of them don't exist. The entries that refer to
   * a missing one are found by reading the sources again (ANA-02): before, every reference of
   * every entry was kept (10,000 groups of 500 members: 5 million), though at most 5,000 DNs were
   * ever looked up.
   */
  private static final class References {
    private final LdapDirectory[] bySource;
    final Map<String, LdapDirectory> directories = new LinkedHashMap<>();
    final Map<String, LinkedHashSet<String>> dns = new LinkedHashMap<>();
    private final Set<String> missing = new HashSet<>();
    private int planned;
    boolean capped;

    References(LdapDirectory[] bySource) {
      this.bySource = bySource;
    }

    void add(int source, String dn) {
      LdapDirectory ldap = bySource[source];
      LinkedHashSet<String> known = dns.get(ldap.id());
      if (known != null && known.contains(dn)) return;
      if (planned >= MAX_DN_LOOKUPS) {
        capped = true;
        return;
      }
      if (known == null) {
        known = new LinkedHashSet<>();
        dns.put(ldap.id(), known);
        directories.put(ldap.id(), ldap);
      }
      known.add(dn);
      planned++;
    }

    boolean isEmpty() {
      return planned == 0;
    }

    void missing(LdapDirectory ldap, String dn) {
      missing.add(ldap.id() + "\u0000" + dn);
    }

    boolean anyMissingIn(int source) {
      String prefix = bySource[source].id() + "\u0000";
      return missing.stream().anyMatch(k -> k.startsWith(prefix));
    }

    boolean isMissing(int source, String dn) {
      return missing.contains(bySource[source].id() + "\u0000" + dn);
    }
  }

  private List<Check> checks(AnalysisDefinition a, List<DataSources.Source> resolved, List<String> warnings) {
    List<Check> out = new ArrayList<>();
    List<Rule> rules = a.quality() == null || a.quality().rules() == null ? List.of() : a.quality().rules();
    for (int i = 0; i < rules.size(); i++) {
      Rule r = rules.get(i);
      String id = r.id() != null && !r.id().isBlank() ? r.id() : "rule-" + (i + 1);
      for (int s = 0; s < resolved.size(); s++) sources.requireAttribute(resolved.get(s), r.attribute(), "quality.rules[" + i + "].attribute");
      SafeRegex regex = "pattern".equals(r.type()) ? SafeRegex.compile(r.pattern(), true, r.caseInsensitive()) : null;
      Set<String> allowed = null;
      if ("allowedValues".equals(r.type())) {
        allowed = new LinkedHashSet<>();
        for (String v : r.values()) allowed.add(r.caseInsensitive() ? v.trim().toLowerCase(Locale.ROOT) : v.trim());
      }
      out.add(new Check(id, r.description() != null && !r.description().isBlank() ? r.description() : describe(r), r.attribute(), r.type(),
          r.severityOrDefault(), null, r, null, null, regex, allowed));
    }
    if (a.quality() != null && a.quality().formRules()) {
      for (int s = 0; s < resolved.size(); s++) {
        for (FormField f : resolved.get(s).form().fields()) {
          if (EntryService.isHidden(f.attribute()) || LdapDirectory.isBinary(f.attribute())) continue;
          List<OptionItem> options = null;
          if (f.dropdownWidget() && f.dropdown() instanceof DropdownSource.Ldap && !f.allowsCustomValues()) {
            try {
              options = entries.completeFieldOptions(resolved.get(s).definition(), f);
              if (options == null) {
                warnings.add("\"" + f.label() + "\" has more options than its limit; its values are not checked against them");
              }
            } catch (RuntimeException e) {
              warnings.add("Could not load the options of \"" + f.label() + "\": " + e.getMessage());
              continue;
            }
          }
          // The accepted drop-down values are worked out once here, not for every entry.
          out.add(new Check("form:" + resolved.get(s).definition().id() + ":" + f.id(), f.label() + " (form rules)", f.attribute(), "form",
              "error", s, null, f, options, null, FormValidator.allowedValues(f, options)));
        }
      }
    }
    return out;
  }

  static String describe(Rule r) {
    return switch (r.type()) {
      case "required" -> r.attribute() + " is required";
      case "singleValue" -> r.attribute() + " has a single value";
      case "unique" -> r.attribute() + " is unique" + ("all".equals(r.scope()) ? " across all sources" : "");
      case "pattern" -> r.attribute() + " matches " + r.pattern();
      case "format" -> r.attribute() + " is a valid " + r.format();
      case "allowedValues" -> r.attribute() + " is one of " + String.join(", ", r.values().stream().limit(5).toList())
          + (r.values().size() > 5 ? ", …" : "");
      case "length" -> r.attribute() + " has " + (r.min() != null ? r.min() : 0) + "–" + (r.max() != null ? r.max() : "∞") + " characters";
      case "dnExists" -> r.attribute() + " refers to existing entries";
      default -> r.attribute();
    };
  }

  /**
   * The time one check may spend matching its pattern over a whole run (P2-JOB-08). Each match
   * has its own limit of 50 ms, after which the value is reported as "could not be checked" and
   * the run went on to the next: 100,000 such values kept one of the two analysis threads for 83
   * minutes. Once a check has used this up it is not evaluated on the entries that follow, and the
   * result says on how many. {@code ANALYSIS_PATTERN_SECONDS}, 10 by default.
   */
  private final long regexBudgetNanos;

  /** What each check of one run has spent matching patterns, and the entries it was not evaluated on since. */
  private static final class RegexBudget {
    final long limit;
    final long[] spent;
    final long[] skipped;
    /** The job, captured on its own thread: entries may be delivered on the directory connection's. */
    final JobContext job;
    long checkedAt = System.nanoTime();

    RegexBudget(int checks, long limit, JobContext job) {
      this.limit = limit;
      this.spent = new long[checks];
      this.skipped = new long[checks];
      this.job = job;
    }

    boolean usedUp(int idx) {
      return spent[idx] >= limit;
    }

    /**
     * Counts the time since {@code since} against the check and returns now. Stops the run (by
     * throwing) when it was cancelled or is past its time limit, looked at every 100 ms: before,
     * only between entries, so one entry with thousands of slow values could not be interrupted.
     */
    long charge(int idx, long since) {
      long now = System.nanoTime();
      spent[idx] += now - since;
      if (now - checkedAt > 100_000_000L) {
        checkedAt = now;
        job.checkCancelled();
      }
      return now;
    }
  }

  private AnalysisResult.Quality quality(AnalysisDefinition a, List<DataSources.Source> resolved, List<String> labels, EntryValues values,
      List<String> warnings) {
    List<Check> checks = checks(a, resolved, warnings);
    RegexBudget budget = new RegexBudget(checks.size(), regexBudgetNanos, JobContext.current());
    long[] violations = new long[checks.size()];
    // The worst findings, not the first ones scanned (ANA-10).
    TopIssues kept = new TopIssues(maxIssues);
    long[] issueCount = {0};
    long[] severityCount = new long[2];
    // Entries with at least one finding, by "source\u0000dn".
    Set<String> flagged = new java.util.HashSet<>();
    // unique collects holders per normalized value, and is decided after all scans; dnExists, the DNs referred to.
    Map<Integer, Map<String, List<Holder>>> uniques = new HashMap<>();
    LdapDirectory[] directories = new LdapDirectory[resolved.size()];
    boolean anyDnExists = checks.stream().anyMatch(AnalysisService::isDnExists);
    for (int s = 0; anyDnExists && s < resolved.size(); s++) directories[s] = sources.ldap(resolved.get(s));
    References references = new References(directories);
    List<SourceStats> stats = new ArrayList<>();
    long entriesTotal = 0;

    IssueSink sink = (check, idx, source, dn, title, attribute, vals, message) -> {
      violations[idx]++;
      issueCount[0]++;
      severityCount["warning".equals(check.severity()) ? 1 : 0]++;
      flagged.add(source + "\u0000" + dn);
      if (kept.wants(check.severity(), source, dn)) kept.add(new Issue(check.id(), source, dn, title, attribute, shown(vals), message, check.severity()));
    };

    for (int s = 0; s < resolved.size(); s++) {
      DataSources.Source src = resolved.get(s);
      String titleAttr = src.definition().titleAttribute();
      Set<String> wanted = new LinkedHashSet<>();
      wanted.add(titleAttr);
      for (Check c : checks) if (c.source() == null || c.source() == s) wanted.add(c.attribute());
      final int sIdx = s;
      LdapDirectory.ScanResult scan = sources.scan(src, wanted, maxEntries, e -> {
        String title = values.get(e, titleAttr).stream().findFirst().orElseGet(() -> Dns.rdnValue(e.dn()));
        for (int i = 0; i < checks.size(); i++) {
          Check c = checks.get(i);
          if (c.source() != null && c.source() != sIdx) continue;
          List<String> vals = values.get(e, c.attribute());
          evaluate(c, i, sIdx, e, title, vals, sink, uniques, references, budget);
        }
      });
      entriesTotal += scan.entries();
      stats.add(new SourceStats(labels.get(s), src.definition().id(), src.definition().name(), scan.entries(), scan.truncated(), null, null, null));
      if (scan.truncated()) warnings.add("Only the first " + scan.entries() + " entries of " + labels.get(s) + " were checked");
    }
    for (int i = 0; i < checks.size(); i++) {
      long skipped = budget.skipped[i];
      if (skipped == 0) continue;
      long seconds = budget.limit / 1_000_000_000L;
      warnings.add("\"" + checks.get(i).label() + "\" was not checked on " + skipped + (skipped == 1 ? " entry" : " entries")
          + ": its pattern used up the time a check may spend matching (" + (seconds >= 1 ? seconds + " s" : budget.limit / 1_000_000L + " ms")
          + " for the whole run). Simplify the pattern");
    }

    // unique: every holder of a value someone else also holds. The others are counted (per source
    // unless across sources), and only the first three are named, so this is linear in the holders.
    JobContext uniqueJob = JobContext.current();
    for (Map.Entry<Integer, Map<String, List<Holder>>> u : uniques.entrySet()) {
      Check c = checks.get(u.getKey());
      boolean across = "all".equals(c.rule().scope());
      for (List<Holder> holders : u.getValue().values()) {
        if (holders.size() < 2) continue;
        uniqueJob.checkCancelled();
        // The first four holders of each candidate list: enough for three others besides any one holder.
        Map<Integer, List<Holder>> bySource = new HashMap<>();
        Map<Integer, Integer> perSource = new HashMap<>();
        for (Holder h : holders) {
          perSource.merge(h.source(), 1, Integer::sum);
          List<Holder> head = bySource.computeIfAbsent(h.source(), k -> new ArrayList<>(4));
          if (head.size() < 4) head.add(h);
        }
        List<Holder> allHead = holders.subList(0, Math.min(4, holders.size()));
        for (Holder h : holders) {
          int others = across ? holders.size() - 1 : perSource.get(h.source()) - 1;
          if (others == 0) continue;
          String message = "";
          if (kept.wants(c.severity(), h.source(), h.dn())) {
            List<Holder> head = across ? allHead : bySource.get(h.source());
            String names = String.join(", ", head.stream().filter(o -> o != h).limit(3)
                .map(o -> across && o.source() != h.source() ? o.dn() + " (" + labels.get(o.source()) + ")" : o.dn()).toList());
            message = "\"" + h.value() + "\" is also used by " + names + (others > 3 ? " and " + (others - 3) + " more" : "");
          }
          sink.add(c, u.getKey(), h.source(), h.dn(), h.title(), c.attribute(), List.of(h.value()), message);
        }
      }
    }

    // dnExists: look each distinct DN up once, many DNs a search (ANA-03); then report the entries
    // that refer to a missing one, reading their sources again (none when nothing is missing).
    if (!references.isEmpty()) {
      JobContext job = JobContext.current();
      job.phase("Checking referenced entries", null);
      // Looked up in the directory of the entry that refers to it (each source's definition's).
      for (Map.Entry<String, LinkedHashSet<String>> d : references.dns.entrySet()) {
        LdapDirectory ldap = references.directories.get(d.getKey());
        List<String> dns = new ArrayList<>(d.getValue());
        for (int from = 0; from < dns.size(); from += DN_CHECK_CHUNK) {
          List<String> chunk = dns.subList(from, Math.min(dns.size(), from + DN_CHECK_CHUNK));
          Set<String> found = ldap.findByDn(chunk, null, List.of("1.1")).keySet();
          for (String dn : chunk) {
            if (!found.contains(LdapDirectory.normalDn(dn))) references.missing(ldap, dn);
          }
          job.checkCancelled();
        }
      }
      if (references.capped) warnings.add("Only the first " + MAX_DN_LOOKUPS + " referenced DNs were checked");
      for (int s = 0; s < resolved.size(); s++) {
        if (!references.anyMissingIn(s)) continue;
        final int sIdx = s;
        List<Integer> applicable = new ArrayList<>();
        for (int i = 0; i < checks.size(); i++) {
          Check c = checks.get(i);
          if (isDnExists(c) && (c.source() == null || c.source() == s)) applicable.add(i);
        }
        if (applicable.isEmpty()) continue;
        DataSources.Source src = resolved.get(s);
        String titleAttr = src.definition().titleAttribute();
        Set<String> wanted = new LinkedHashSet<>();
        wanted.add(titleAttr);
        for (int i : applicable) wanted.add(checks.get(i).attribute());
        sources.scan(src, wanted, maxEntries, e -> {
          String title = null;
          for (int i : applicable) {
            Check c = checks.get(i);
            for (String v : values.get(e, c.attribute())) {
              String t = v.trim();
              String dn = normalDn(t);
              if (dn == null || !references.isMissing(sIdx, dn)) continue;
              if (title == null) title = values.get(e, titleAttr).stream().findFirst().orElseGet(() -> Dns.rdnValue(e.dn()));
              sink.add(c, i, sIdx, e.dn(), title, c.attribute(), List.of(t), "\"" + t + "\" does not exist");
            }
          }
        });
      }
    }

    List<RuleStats> ruleStats = new ArrayList<>();
    for (int i = 0; i < checks.size(); i++) {
      Check c = checks.get(i);
      ruleStats.add(new RuleStats(c.id(), c.label(), c.attribute(), c.type(), c.severity(), violations[i], c.source()));
    }
    List<Issue> issues = kept.list();
    issues.sort(java.util.Comparator.comparing(Issue::source).thenComparing(Issue::dn, String.CASE_INSENSITIVE_ORDER));
    long withIssues = flagged.size();
    QualitySummary summary = new QualitySummary(entriesTotal, withIssues, issueCount[0], severityCount[0], severityCount[1],
        entriesTotal == 0 ? 1.0 : (double) (entriesTotal - withIssues) / entriesTotal);
    return new AnalysisResult.Quality(stats, summary, ruleStats, issues, issueCount[0] > issues.size());
  }

  /**
   * The {@code max} worst findings of a scan: errors before warnings, then by source and DN, so that
   * which ones are kept doesn't depend on the order the directory returned the entries (ANA-10).
   * Kept in a heap whose head is the least bad, which a worse finding replaces.
   */
  static final class TopIssues {
    static final java.util.Comparator<Issue> WORST_FIRST = java.util.Comparator.<Issue>comparingInt(i -> rank(i.severity()))
        .thenComparingInt(Issue::source)
        .thenComparing(Issue::dn, String.CASE_INSENSITIVE_ORDER)
        .thenComparing(Issue::dn)
        .thenComparing(Issue::ruleId)
        .thenComparing(i -> i.attribute() == null ? "" : i.attribute())
        .thenComparing(i -> String.valueOf(i.values()));
    private final int max;
    private final java.util.PriorityQueue<Issue> heap;

    TopIssues(int max) {
      this.max = max;
      this.heap = new java.util.PriorityQueue<>(Math.min(max, 1024) + 1, WORST_FIRST.reversed());
    }

    static int rank(String severity) {
      return "warning".equals(severity) ? 1 : 0;
    }

    /** Whether a finding of this severity, source and DN may be kept (to skip composing what won't be). */
    boolean wants(String severity, int source, String dn) {
      if (heap.size() < max) return true;
      Issue least = heap.peek();
      int c = Integer.compare(rank(severity), rank(least.severity()));
      if (c == 0) c = Integer.compare(source, least.source());
      if (c == 0) c = String.CASE_INSENSITIVE_ORDER.compare(dn, least.dn());
      return c <= 0;
    }

    void add(Issue issue) {
      if (heap.size() < max) {
        heap.add(issue);
      } else if (WORST_FIRST.compare(issue, heap.peek()) < 0) {
        heap.poll();
        heap.add(issue);
      }
    }

    List<Issue> list() {
      return new ArrayList<>(heap);
    }
  }

  @FunctionalInterface
  private interface IssueSink {
    void add(Check check, int index, int source, String dn, String title, String attribute, List<String> values, String message);
  }

  private void evaluate(Check c, int idx, int source, DirectoryEntry e, String title, List<String> vals, IssueSink sink,
      Map<Integer, Map<String, List<Holder>>> uniques, References references, RegexBudget budget) {
    if (c.field() != null) {
      // A form field's own pattern is matched for every value too.
      boolean timed = c.field().pattern() != null && !c.field().pattern().isBlank();
      List<String> normalized = FormValidator.normalize(vals);
      // With the pattern's time used up, values are no longer checked (and counted as such). An
      // entry without a value has nothing to match: it is still checked, for "is required".
      if (timed && budget.usedUp(idx) && !normalized.isEmpty()) {
        budget.skipped[idx]++;
        return;
      }
      long since = timed ? System.nanoTime() : 0;
      String message = FormValidator.validateAgainst(c.field(), normalized, c.allowed());
      if (timed) budget.charge(idx, since);
      if (message != null) sink.add(c, idx, source, e.dn(), title, c.attribute(), vals, message);
      return;
    }
    Rule r = c.rule();
    switch (r.type()) {
      case "required" -> {
        if (vals.isEmpty()) sink.add(c, idx, source, e.dn(), title, c.attribute(), vals, c.attribute() + " is missing");
      }
      case "singleValue" -> {
        if (vals.size() > 1) sink.add(c, idx, source, e.dn(), title, c.attribute(), vals, c.attribute() + " has " + vals.size() + " values");
      }
      case "unique" -> {
        for (String v : new LinkedHashSet<>(vals)) {
          String t = v.trim();
          if (t.isEmpty()) continue;
          String dn = t.indexOf('=') > 0 ? normalDn(t) : null;
          String key = dn != null ? dn : r.caseInsensitive() ? t.toLowerCase(Locale.ROOT) : t;
          uniques.computeIfAbsent(idx, k -> new HashMap<>()).computeIfAbsent(key, k -> new ArrayList<>(1)).add(new Holder(source, e.dn(), title, t));
        }
      }
      case "pattern" -> {
        if (vals.isEmpty()) return;
        if (budget.usedUp(idx)) {
          budget.skipped[idx]++;
          return;
        }
        List<String> bad = new ArrayList<>();
        List<String> unchecked = new ArrayList<>();
        String reason = null;
        long since = System.nanoTime();
        for (int n = 0; n < vals.size(); n++) {
          String v = vals.get(n);
          try {
            if (!c.regex().matches(v)) bad.add(v);
          } catch (SafeRegex.LimitException limit) {
            unchecked.add(v);
            reason = limit.getMessage();
          }
          since = budget.charge(idx, since);
          if (budget.usedUp(idx) && n + 1 < vals.size()) {
            // The rest of this entry's values are not checked either: it counts with those that follow.
            budget.skipped[idx]++;
            break;
          }
        }
        if (!bad.isEmpty()) sink.add(c, idx, source, e.dn(), title, c.attribute(), bad, "Does not match " + r.pattern());
        if (!unchecked.isEmpty()) {
          sink.add(c, idx, source, e.dn(), title, c.attribute(), unchecked, "Could not be checked against " + r.pattern() + ": " + reason);
        }
      }
      case "format" -> {
        List<String> bad = vals.stream().filter(v -> !validFormat(r.format(), v)).toList();
        if (!bad.isEmpty()) sink.add(c, idx, source, e.dn(), title, c.attribute(), bad, "Not a valid " + r.format());
      }
      case "allowedValues" -> {
        List<String> bad = vals.stream().filter(v -> !c.allowed().contains(r.caseInsensitive() ? v.trim().toLowerCase(Locale.ROOT) : v.trim())).toList();
        if (!bad.isEmpty()) sink.add(c, idx, source, e.dn(), title, c.attribute(), bad, "Not an allowed value");
      }
      case "length" -> {
        List<String> bad = vals.stream()
            .filter(v -> (r.min() != null && v.length() < r.min()) || (r.max() != null && v.length() > r.max()))
            .toList();
        if (!bad.isEmpty()) sink.add(c, idx, source, e.dn(), title, c.attribute(), bad, "Length outside " + (r.min() != null ? r.min() : 0)
            + "–" + (r.max() != null ? r.max() : "∞") + " characters");
      }
      case "dnExists" -> {
        for (String v : vals) {
          String t = v.trim();
          String dn = normalDn(t);
          if (dn == null) {
            sink.add(c, idx, source, e.dn(), title, c.attribute(), List.of(t), "\"" + t + "\" is not a valid DN");
            continue;
          }
          references.add(source, dn);
        }
      }
      default -> {}
    }
  }

  private static boolean validFormat(String format, String v) {
    return switch (format) {
      case "integer" -> INTEGER.matcher(v.trim()).matches();
      case "date" -> ValueTransform.parseDate(v) != null;
      default -> {
        FormField probe = new FormField("probe", "probe", "value", null, "text", true, false, false, false, format, null, null, null, null,
            null, null, null);
        yield FormValidator.validateField(probe, List.of(v.trim()), null) == null;
      }
    };
  }
}
