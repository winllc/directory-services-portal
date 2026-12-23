package com.winllc.dsp.service;

import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.unboundid.ldap.sdk.RDN;
import com.unboundid.ldap.sdk.SearchScope;
import com.winllc.dsp.audit.AuditDetails;
import com.winllc.dsp.audit.AuditEvent;
import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.audit.AuditUnavailableException;
import com.winllc.dsp.ldap.DirectoryException;
import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.ldap.Directories;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.license.LicensedFeature;
import com.winllc.dsp.license.Licensing;
import com.winllc.dsp.model.AccessLevel;
import com.winllc.dsp.model.DefinitionSummary;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.DirectoryEntry;
import com.winllc.dsp.model.DropdownSource;
import com.winllc.dsp.model.EntryListResponse;
import com.winllc.dsp.model.FormDefinition;
import com.winllc.dsp.model.FormField;
import com.winllc.dsp.model.ObjectClassDef;
import com.winllc.dsp.model.OptionItem;
import com.winllc.dsp.model.SelfEntryResult;
import com.winllc.dsp.model.SelfMatch;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.schema.SchemaIndex;
import com.winllc.dsp.schema.SchemaService;
import com.winllc.dsp.schema.SelfMatchCheck;
import com.winllc.dsp.store.ConfigStore;
import com.winllc.dsp.web.ApiException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Directory entry operations through a definition. Every operation is confined to the
 * definition's namespace (base DN + scope + filter), checked against the user's effective
 * access, and validated against the definition's form.
 */
@Service
public class EntryService {
  /** Attributes that are never returned to clients, by name and by their standard OIDs. */
  private static final Set<String> HIDDEN = Set.of("userpassword", "unicodepwd", "sambantpassword", "sambalmpassword", "krbprincipalkey",
      "2.5.4.35", "1.2.840.113556.1.4.90", "1.3.6.1.4.1.7165.2.1.25", "1.3.6.1.4.1.7165.2.1.24", "2.16.840.1.113719.1.301.4.9.1");
  /** The order of list searches the portal sorted itself, so paging through them doesn't search again. */
  private final EntryListCache lists;
  private final SelfMatchWriters selfMatchWriters;
  /** Whether a directory that offers server-side sort and virtual list view sorts and cuts lists (LIST_SERVER_SORT). */
  private final boolean serverSort;
  /** Most matches the portal reads to sort a list itself (LIST_SORT_MAX_ENTRIES). */
  private final int sortMax;
  private static final java.util.regex.Pattern SPACES = java.util.regex.Pattern.compile("\\s+");
  /** Most new values of one directory-backed drop down a save looks up (each may be a directory search). */
  static final int MAX_NEW_VALUES = 5_000;
  /** Group member attributes: changed value by value, never replaced as a whole (see {@link #changeValues}). */
  public static final Set<String> MEMBER_ATTRIBUTES = Set.of("member", "uniquemember", "memberuid");
  private static final String REDACTED = AuditDetails.REDACTED;

  private final Directories directories;
  private final ConfigStore store;
  private final SchemaService schema;
  private final AuditLog audit;
  private final DirectoryOptions options;
  private final Licensing licensing;
  private final MeterRegistry meters;
  private final ApplicationEventPublisher events;

  public record ListQuery(String q, Integer page, Integer pageSize, String sort, String order) {}

  public EntryService(Directories directories, ConfigStore store, SchemaService schema, AuditLog audit, DirectoryOptions options,
      Licensing licensing, MeterRegistry meters, ApplicationEventPublisher events, EntryListCache lists, SelfMatchWriters selfMatchWriters,
      @Value("${portal.entries.server-sort:true}") boolean serverSort,
      @Value("${portal.entries.sort-max-entries:10000}") int sortMax) {
    this.lists = lists;
    this.selfMatchWriters = selfMatchWriters;
    this.serverSort = serverSort;
    this.sortMax = Math.max(1, sortMax);
    this.directories = directories;
    this.events = events;
    this.meters = meters;
    this.licensing = licensing;
    this.options = options;
    this.store = store;
    this.schema = schema;
    this.audit = audit;
  }

  // ---------------------------------------------------------------------------
  // Lookups & access
  // ---------------------------------------------------------------------------

  /** Password-like attributes that are never returned, aggregated or searched on. */
  public static boolean isHidden(String attribute) {
    String a = attribute.toLowerCase(Locale.ROOT);
    int semi = a.indexOf(';');
    return HIDDEN.contains(a) || (semi > 0 && HIDDEN.contains(a.substring(0, semi)));
  }

  /**
   * {@link #isHidden(String)}, also for any other name or OID the schema gives a hidden attribute
   * (an alias or an OID a request may use instead of the name).
   */
  public static boolean isHidden(String attribute, SchemaIndex index) {
    if (isHidden(attribute)) return true;
    int semi = attribute.indexOf(';');
    return isHidden(index.primaryAttributeName(semi > 0 ? attribute.substring(0, semi) : attribute));
  }

  /**
   * The first thing in a filter that would test password values: a hidden attribute (by name, alias
   * or OID with {@code index}; by name alone without one), or {@link com.winllc.dsp.ldap.Filters#EVERY_ATTRIBUTE}
   * for a match on every attribute. Null when there is none. A search with such a filter is an
   * oracle on the values even when they are never returned (ENT-14), so every filter that is stored
   * or run for a user is asked this (P2-ENT-09).
   */
  public static String hiddenIn(String filter, SchemaIndex index) {
    for (String a : com.winllc.dsp.ldap.Filters.attributes(filter)) {
      if (com.winllc.dsp.ldap.Filters.EVERY_ATTRIBUTE.equals(a) || (index != null ? isHidden(a, index) : isHidden(a))) return a;
    }
    return null;
  }

  /** The entry without its hidden attributes (see {@link #isHidden(String, SchemaIndex)}). */
  public static DirectoryEntry withoutHidden(DirectoryEntry e, SchemaIndex index) {
    if (e.attributes().keySet().stream().noneMatch(k -> isHidden(k, index))) return e;
    Map<String, List<String>> attrs = new LinkedHashMap<>();
    e.attributes().forEach((k, v) -> {
      if (!isHidden(k, index)) attrs.put(k, v);
    });
    return new DirectoryEntry(e.dn(), attrs);
  }

  public static SearchScope searchScope(DirectoryDefinition def) {
    return scope(def.scope());
  }

  /** The attributes a reader of the definition can see on its entries (form fields, list columns, title). */
  public static List<String> readableAttributes(DirectoryDefinition def, FormDefinition form) {
    return returnAttributes(def, form);
  }

  public DirectoryDefinition definition(String idOrSlug) {
    return store.snapshot().definitions.stream()
        .filter(d -> d.id().equals(idOrSlug) || d.slug().equals(idOrSlug))
        .findFirst()
        .orElseThrow(() -> ApiException.notFound("Directory definition not found"));
  }

  /** Whether the directory's schema gives {@code attribute} the Generalized Time syntax (dates are then written as one). */
  public boolean isGeneralizedTime(DirectoryDefinition def, String attribute) {
    try {
      return Dates.GENERALIZED_TIME_SYNTAX.equals(schema.mergedIndex(def.directory()).syntax(attribute));
    } catch (RuntimeException e) {
      return false; // no schema: the current value's form decides
    }
  }

  public FormDefinition form(DirectoryDefinition def) {
    return store.snapshot().forms.stream()
        .filter(f -> f.id().equals(def.formId()))
        .findFirst()
        .orElseThrow(() -> new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "Definition \"" + def.name() + "\" references a missing form"));
  }

  /** Whether the object classes of the definition's form require the attribute (MUST, inherited ones included). */
  public boolean requiredByClasses(DirectoryDefinition def, FormDefinition form, String attribute) {
    SchemaIndex index = schema.mergedIndex(def.directory());
    String primary = index.primaryAttributeName(attribute);
    return index.classAttributes(form.objectClasses()).must().stream().anyMatch(a -> a.equalsIgnoreCase(primary));
  }

  /** Whether they allow it (MUST or MAY), as far as the schema says. */
  public boolean allowedByClasses(DirectoryDefinition def, FormDefinition form, String attribute) {
    SchemaIndex index = schema.mergedIndex(def.directory());
    String primary = index.primaryAttributeName(attribute);
    SchemaIndex.ClassAttributes attributes = index.classAttributes(form.objectClasses());
    return java.util.stream.Stream.concat(attributes.must().stream(), attributes.may().stream()).anyMatch(a -> a.equalsIgnoreCase(primary));
  }

  /**
   * The user's effective access. Read-only access for someone who is not an administrator
   * (everyone-can-read definitions, read grants, white-pages definitions) is the licensed
   * "white pages" feature: without it they keep only the directories they may edit.
   */
  public AccessLevel access(SessionUser user, DirectoryDefinition def) {
    // A definition whose directory is not configured, or not enabled by the license, can't be used.
    if (!directories.available(def.directory())) return AccessLevel.NONE;
    AccessLevel access = PermissionService.effectiveAccess(user, def, store.snapshot().grants, directories::same);
    if (access == AccessLevel.READ && !user.isAdmin() && !licensing.allows(LicensedFeature.WHITE_PAGES)) return AccessLevel.NONE;
    return access;
  }

  public DefinitionSummary summarize(SessionUser user, DirectoryDefinition def) {
    String formName = store.snapshot().forms.stream().filter(f -> f.id().equals(def.formId())).map(FormDefinition::name).findFirst().orElse(null);
    return new DefinitionSummary(def, access(user, def), formName);
  }

  public void require(SessionUser user, DirectoryDefinition def, AccessLevel level) {
    if (access(user, def).atLeast(level)) return;
    // Says why when it's the directory, not the user's rights (unknown: 404; not licensed: 403).
    directories.forDefinition(def);
    if (level == AccessLevel.WRITE && def.readOnly()) throw ApiException.forbidden("This directory is read only");
    throw ApiException.forbidden(level == AccessLevel.WRITE
        ? "You do not have write access to this directory"
        : "You do not have access to this directory");
  }

  private static SearchScope scope(String s) {
    return "one".equals(s) ? SearchScope.ONE : SearchScope.SUB;
  }

  /** The directory a definition works in (see {@link Directories#forDefinition}). */
  public Directories.Directory directoryOf(DirectoryDefinition def) {
    return directories.forDefinition(def);
  }

  private LdapDirectory ldap(DirectoryDefinition def) {
    return directories.forDefinition(def).ldap();
  }

  /** The canonical id of the definition's directory (for audit records and webhook payloads). */
  public String directoryId(DirectoryDefinition def) {
    return directories.canonicalId(def.directory());
  }

  /** The filter selecting entries that belong to a definition. */
  public Filter baseFilter(DirectoryDefinition def, FormDefinition form) {
    try {
      if (def.filter() != null && !def.filter().isBlank()) return Filter.create(def.filter().trim());
    } catch (LDAPException e) {
      throw ApiException.badRequest("The directory definition has an invalid filter");
    }
    SchemaIndex index = schema.mergedIndex(def.directory());
    // Auxiliary classes are optional on existing entries; select by structural/abstract classes.
    List<Filter> parts = form.objectClasses().stream()
        .filter(c -> !c.equalsIgnoreCase("top"))
        .filter(c -> {
          ObjectClassDef oc = index.objectClass(c);
          return oc == null || !"AUXILIARY".equals(oc.kind());
        })
        .map(c -> Filter.createEqualityFilter("objectClass", c))
        .toList();
    if (parts.isEmpty()) return Filter.createPresenceFilter("objectClass");
    return parts.size() == 1 ? parts.get(0) : Filter.createANDFilter(parts);
  }

  private void assertInNamespace(DirectoryDefinition def, String dn) {
    if (!Dns.isValid(dn)) throw ApiException.badRequest("Invalid DN");
    int depth = Dns.depthBelow(dn, def.baseDn());
    if (depth < 1 || ("one".equals(def.scope()) && depth != 1)) throw ApiException.notFound("Entry is outside of this directory");
  }

  private static List<String> returnAttributes(DirectoryDefinition def, FormDefinition form) {
    Map<String, String> set = new LinkedHashMap<>();
    List<String> all = new ArrayList<>(List.of("objectClass", def.titleAttribute()));
    all.addAll(def.listAttributes());
    form.fields().forEach(f -> all.add(f.attribute()));
    for (String a : all) if (a != null) set.putIfAbsent(a.toLowerCase(Locale.ROOT), a);
    return new ArrayList<>(set.values());
  }

  private static DirectoryEntry sanitize(DirectoryEntry e) {
    Map<String, List<String>> attrs = new LinkedHashMap<>();
    e.attributes().forEach((k, v) -> {
      // isHidden: also with an attribute option (userPassword;x), which a directory may return.
      if (!isHidden(k)) attrs.put(k.toLowerCase(Locale.ROOT), v);
    });
    return new DirectoryEntry(e.dn(), attrs);
  }

  /** Read an entry that belongs to the definition (namespace + filter), without access checks. */
  private DirectoryEntry loadEntry(DirectoryDefinition def, FormDefinition form, String dn) {
    return sanitize(findEntry(def, form, dn, returnAttributes(def, form)));
  }

  /**
   * Reads an entry just written, checked against the namespace only: the write happened, so it is
   * never answered with a 404 (the definition's filter was checked before it, see
   * {@link #requireStillInDefinition}).
   */
  private DirectoryEntry loadWritten(DirectoryDefinition def, FormDefinition form, String dn) {
    assertInNamespace(def, dn);
    DirectoryEntry e = ldap(def).get(dn, returnAttributes(def, form));
    if (e == null) throw ApiException.notFound("Entry not found");
    return sanitize(e);
  }

  /**
   * Refuses (400) a write after which the entry would no longer match the definition's filter,
   * judged by the attributes the write sets ({@code written}). What the filter tests beyond those,
   * or can't be judged here (ordering and extensible matches), is left to the directory.
   */
  private void requireStillInDefinition(DirectoryDefinition def, FormDefinition form, SchemaIndex index, Map<String, List<String>> written,
      String message) {
    if (def.filter() == null || def.filter().isBlank()) return;
    Map<String, List<String>> known = new HashMap<>();
    written.forEach((k, v) -> known.put(index.primaryAttributeName(k).toLowerCase(java.util.Locale.ROOT), v));
    if (Boolean.FALSE.equals(matches(baseFilter(def, form), known, index))) {
      throw ApiException.badRequest(message + " (it would not match the directory's filter " + def.filter().trim() + ")");
    }
  }

  /** Whether the known attributes (by lower-case primary name) match {@code f}: null when they don't decide it. */
  static Boolean matches(Filter f, Map<String, List<String>> known, SchemaIndex index) {
    switch (f.getFilterType()) {
      case Filter.FILTER_TYPE_AND, Filter.FILTER_TYPE_OR -> {
        boolean and = f.getFilterType() == Filter.FILTER_TYPE_AND;
        boolean undecided = false;
        for (Filter c : f.getComponents()) {
          Boolean r = matches(c, known, index);
          if (r == null) undecided = true;
          else if (r != and) return r;
        }
        return undecided ? null : and;
      }
      case Filter.FILTER_TYPE_NOT -> {
        Boolean r = matches(f.getNOTComponent(), known, index);
        return r == null ? null : !r;
      }
      case Filter.FILTER_TYPE_EQUALITY, Filter.FILTER_TYPE_SUBSTRING, Filter.FILTER_TYPE_PRESENCE -> {
        String name = f.getAttributeName();
        if (name.indexOf(';') >= 0) return null;
        List<String> values = known.get(index.primaryAttributeName(name).toLowerCase(java.util.Locale.ROOT));
        if (values == null) return null;
        try {
          com.unboundid.ldap.sdk.Entry e = new com.unboundid.ldap.sdk.Entry("cn=x");
          if (!values.isEmpty()) e.addAttribute(name, values.toArray(String[]::new));
          return f.matchesEntry(e);
        } catch (LDAPException e) {
          return null;
        }
      }
      default -> {
        return null;
      }
    }
  }

  /**
   * Every attribute an entry of the definition holds (all user attributes, plus the form's and the
   * definition's own, which may be operational), secrets included: for the record a delete keeps,
   * which redacts them ({@link #change}). Never returned to clients.
   */
  private DirectoryEntry loadEverything(DirectoryDefinition def, FormDefinition form, String dn) {
    List<String> attributes = new ArrayList<>(List.of("*"));
    attributes.addAll(returnAttributes(def, form));
    return findEntry(def, form, dn, attributes);
  }

  private DirectoryEntry findEntry(DirectoryDefinition def, FormDefinition form, String dn, List<String> attributes) {
    assertInNamespace(def, dn);
    try {
      List<DirectoryEntry> found = ldap(def).search(dn, SearchScope.BASE, baseFilter(def, form), 1, attributes).entries();
      if (found.isEmpty()) throw ApiException.notFound("Entry not found in this directory");
      return found.get(0);
    } catch (DirectoryException e) {
      if (e.code() == DirectoryException.Code.NO_SUCH_OBJECT) throw ApiException.notFound("Entry not found");
      throw e;
    }
  }

  // ---------------------------------------------------------------------------
  // Read
  // ---------------------------------------------------------------------------

  /** The definition's entries matching the search text {@code q} (as the directory page searches). */
  public Filter searchFilter(DirectoryDefinition def, FormDefinition form, String query) {
    Filter filter = baseFilter(def, form);
    String q = query == null ? "" : query.trim();
    if (q.isEmpty()) return filter;
    // Never a password attribute (one saved before definitions refused it): the search would test its values.
    List<String> attrs = (def.searchAttributes().isEmpty() ? List.of(def.titleAttribute()) : def.searchAttributes()).stream()
        .filter(a -> !isHidden(a)).toList();
    // Nothing to search: no match (not the empty OR filter, which not every directory accepts).
    if (attrs.isEmpty()) return Filter.createANDFilter(filter, Filter.createNOTFilter(Filter.createPresenceFilter("objectClass")));
    List<Filter> terms = new ArrayList<>(List.of(filter));
    // Every term must match at least one searchable attribute (substring match).
    for (String term : Arrays.stream(q.split("\\s+")).limit(5).toList()) {
      terms.add(Filter.createORFilter(attrs.stream()
          .map(a -> Filter.createSubstringFilter(a, null, new String[] {term}, null))
          .toList()));
    }
    return Filter.createANDFilter(terms);
  }

  /**
   * Streams the entries a reader of the definition may see that match {@code q}, with the
   * attributes they may see (never secrets), up to {@code max}; for exports. Returns true when more
   * entries matched than {@code max}.
   */
  public boolean scan(SessionUser user, DirectoryDefinition def, String q, int max, java.util.function.Consumer<DirectoryEntry> consumer) {
    require(user, def, AccessLevel.READ);
    FormDefinition form = form(def);
    List<String> attrs = returnAttributes(def, form).stream().filter(a -> !isHidden(a)).toList();
    return ldap(def).scan(def.baseDn(), scope(def.scope()), searchFilter(def, form, q), attrs, max, e -> {
      if (!Dns.equal(e.dn(), def.baseDn())) consumer.accept(sanitize(e));
    }).truncated();
  }

  /**
   * One page of the definition's entries matching {@code q}, sorted (ENT-08). A directory that
   * offers server-side sort and the virtual list view sorts the whole search and returns only the
   * page, with its count of every match as the total. Otherwise (or when the directory refuses the
   * sort for this search, or the search also matches the base entry) the portal reads the sort
   * attribute of up to {@link #sortMax} matches, sorts them, keeps that order for the pages after
   * the first ({@link EntryListCache}), and reads each page's entries; {@code truncated} then says
   * that more entries matched than were sorted.
   *
   * <p>Only the attributes the definition shows or its form holds (never a secret) and {@code dn}
   * sort; any other sort attribute sorts by the title attribute.
   */
  public EntryListResponse list(SessionUser user, DirectoryDefinition def, ListQuery query) {
    require(user, def, AccessLevel.READ);
    FormDefinition form = form(def);
    Filter filter = searchFilter(def, form, query.q());
    String sortAttr = sortAttribute(def, form, query.sort());
    boolean desc = "desc".equals(query.order());
    int pageSize = Math.min(Math.max(query.pageSize() == null ? 25 : query.pageSize(), 1), 200);
    int page = Math.max(query.page() == null ? 1 : query.page(), 1);
    int from = (int) Math.min(Integer.MAX_VALUE - 200L, (page - 1L) * pageSize);
    Set<String> attrs = new LinkedHashSet<>(List.of("objectClass", def.titleAttribute()));
    attrs.addAll(def.listAttributes());
    List<String> wanted = new ArrayList<>(attrs);
    LdapDirectory ldap = ldap(def);
    SearchScope scope = scope(def.scope());

    // A search the portal sorted keeps its order for the pages after the first.
    // Not per user: the order depends on the search alone, and access was checked above (P2-ENT-08).
    EntryListCache.Key cacheKey = new EntryListCache.Key(def, filter.toString(), sortAttr, desc ? "desc" : "asc");
    EntryListCache.Sorted kept = page > 1 ? lists.get(cacheKey) : null;
    if (kept == null && serverSort && !"dn".equals(sortAttr) && ldap.supportsSortedPages() && baseOutside(ldap, def, scope, filter)) {
      LdapDirectory.SortedPage sorted = ldap.sortedPage(def.baseDn(), scope, filter, sortAttr, desc, from, pageSize, wanted);
      if (sorted != null) {
        listed("directory");
        return new EntryListResponse(sorted.entries().stream().map(EntryService::sanitize).toList(), sorted.total(), page, pageSize, false);
      }
    }
    if (kept == null) {
      kept = sortHere(ldap, def, scope, filter, sortAttr, desc);
      lists.put(cacheKey, kept.dns(), kept.truncated(), directoryId(def));
    }
    listed("portal");
    List<String> order = kept.dns();
    List<String> window = order.subList(Math.min(from, order.size()), Math.min(from + pageSize, order.size()));
    Map<String, DirectoryEntry> found = window.isEmpty() ? Map.of() : ldap.findByDn(window, filter, wanted);
    List<DirectoryEntry> entries = new ArrayList<>(window.size());
    for (String dn : window) {
      // An entry deleted or changed out of the search since the order was read is left out.
      DirectoryEntry e = found.get(LdapDirectory.normalDn(dn));
      if (e != null) entries.add(sanitize(e));
    }
    return new EntryListResponse(entries, order.size(), page, pageSize, kept.truncated());
  }

  private void listed(String sortedBy) {
    if (meters != null) {
      Counter.builder("ens.dsp.entry.list.pages").description("Entry list pages, by who sorted them (directory or portal)")
          .tag("sorted", sortedBy).register(meters).increment();
    }
  }

  /**
   * The attribute a list sorts on (lower case): the requested one when the definition shows it or
   * its form holds it and it isn't secret, or {@code dn}; otherwise the title attribute. Sorting on
   * any other attribute would let a reader learn the order of values the list doesn't show.
   */
  private static String sortAttribute(DirectoryDefinition def, FormDefinition form, String requested) {
    String title = def.titleAttribute().toLowerCase(Locale.ROOT);
    if (requested == null || requested.isBlank()) return title;
    String wanted = requested.toLowerCase(Locale.ROOT);
    if ("dn".equals(wanted)) return wanted;
    for (String a : returnAttributes(def, form)) {
      if (a.toLowerCase(Locale.ROOT).equals(wanted) && !isHidden(a)) return wanted;
    }
    return title;
  }

  /**
   * Whether the search cannot return its base entry (which the list leaves out), so that a window
   * the directory cuts holds only entries of the list: always for a one-level search, otherwise
   * checked (and remembered for a minute).
   */
  private boolean baseOutside(LdapDirectory ldap, DirectoryDefinition def, SearchScope scope, Filter filter) {
    if (scope == SearchScope.ONE) return true;
    EntryListCache.Search search = new EntryListCache.Search(def, filter.toString());
    if (lists.baseOutside(search)) return true;
    boolean outside = ldap.search(def.baseDn(), SearchScope.BASE, filter, 1, List.of("1.1")).entries().isEmpty();
    if (outside) lists.markBaseOutside(search);
    return outside;
  }

  /**
   * The DNs of up to {@link #sortMax} matches, sorted on {@code sortAttr} as a directory's
   * case-insensitive ordering does: by the smallest value ascending and the largest descending,
   * entries without a value last either way, ties by DN.
   */
  private EntryListCache.Sorted sortHere(LdapDirectory ldap, DirectoryDefinition def, SearchScope scope, Filter filter, String sortAttr, boolean desc) {
    record Keyed(String dn, String key, String tie) {}
    boolean byDn = "dn".equals(sortAttr);
    // Only a subtree search can return its base.
    boolean subtree = scope != SearchScope.ONE;
    List<Keyed> keyed = new ArrayList<>();
    // The scan may call back on the connection's reader thread.
    // Someone is waiting for the page: not in line behind metrics, analysis and export reads (P2-ENT-03).
    boolean truncated = ldap.scanNow(def.baseDn(), scope, filter, List.of(byDn ? "1.1" : sortAttr), sortMax, e -> {
      if (subtree && Dns.equal(e.dn(), def.baseDn())) return;
      String tie = e.dn().toLowerCase(Locale.ROOT);
      Keyed k = new Keyed(e.dn(), byDn ? tie : sortKey(e.values(sortAttr), desc), tie);
      synchronized (keyed) {
        keyed.add(k);
      }
    }).truncated();
    List<Keyed> all;
    synchronized (keyed) {
      all = new ArrayList<>(keyed);
    }
    Comparator<String> values = desc ? Comparator.reverseOrder() : Comparator.naturalOrder();
    all.sort(Comparator.comparing(Keyed::key, Comparator.nullsLast(values)).thenComparing(Keyed::tie));
    return new EntryListCache.Sorted(all.stream().map(Keyed::dn).toList(), truncated, System.nanoTime(), directoryId(def));
  }

  /** The value an entry sorts by: its smallest (ascending) or largest (descending), case and spacing ignored; null without one. */
  static String sortKey(List<String> values, boolean desc) {
    String best = null;
    for (String v : values) {
      String k = SPACES.matcher(v.strip()).replaceAll(" ").toLowerCase(Locale.ROOT);
      if (best == null || (desc ? k.compareTo(best) > 0 : k.compareTo(best) < 0)) best = k;
    }
    return best;
  }

  /**
   * An entry of the definition with the given attributes (never secrets), without checking the
   * user's access: for callers that apply rules of their own (group access). The namespace and
   * the definition's filter still apply.
   */
  public DirectoryEntry readInNamespace(DirectoryDefinition def, String dn, List<String> attributes) {
    return sanitize(findEntry(def, form(def), dn, attributes.stream().filter(a -> !isHidden(a)).toList()));
  }

  /**
   * Whether the entry belongs to the definition and matches {@code extra} (e.g. "the user is a
   * member"), without checking the user's access: for group access. Missing entries don't match.
   */
  public boolean matchesInNamespace(DirectoryDefinition def, String dn, Filter extra) {
    assertInNamespace(def, dn);
    try {
      return !ldap(def).search(dn, SearchScope.BASE, Filter.createANDFilter(baseFilter(def, form(def)), extra), 1, List.of("1.1")).entries().isEmpty();
    } catch (DirectoryException e) {
      if (e.code() == DirectoryException.Code.NO_SUCH_OBJECT) return false;
      throw e;
    }
  }

  /**
   * Of {@code dns}, those ({@link LdapDirectory#normalDn normalized}) that belong to the definition
   * and match {@code extra}, as {@link #matchesInNamespace} decides for one, in a few searches
   * ({@link LdapDirectory#findByDn}). DNs outside the definition, invalid or missing don't match.
   */
  public Set<String> matchingInNamespace(DirectoryDefinition def, Collection<String> dns, Filter extra) {
    List<String> inside = dns.stream().filter(dn -> {
      if (!Dns.isValid(dn)) return false;
      int depth = Dns.depthBelow(dn, def.baseDn());
      return depth >= 1 && !("one".equals(def.scope()) && depth != 1);
    }).toList();
    if (inside.isEmpty()) return Set.of();
    Filter f = extra == null ? baseFilter(def, form(def)) : Filter.createANDFilter(baseFilter(def, form(def)), extra);
    return ldap(def).findByDn(inside, f, List.of("1.1")).keySet();
  }

  /**
   * Those of {@code dns} that are entries of the definition, with {@code attributes}, keyed by
   * {@link LdapDirectory#normalDn}: what {@link #readInNamespace} reads for one, in a few searches
   * ({@link LdapDirectory#findByDn}; P2-GRP-01). DNs outside the definition, invalid or missing
   * are left out.
   */
  public Map<String, DirectoryEntry> readManyInNamespace(DirectoryDefinition def, Collection<String> dns, List<String> attributes) {
    List<String> inside = dns.stream().filter(dn -> {
      if (!Dns.isValid(dn)) return false;
      int depth = Dns.depthBelow(dn, def.baseDn());
      return depth >= 1 && !("one".equals(def.scope()) && depth != 1);
    }).toList();
    if (inside.isEmpty()) return Map.of();
    List<String> wanted = attributes.stream().filter(a -> !isHidden(a)).toList();
    Map<String, DirectoryEntry> out = new LinkedHashMap<>();
    ldap(def).findByDn(inside, baseFilter(def, form(def)), wanted.isEmpty() ? List.of("1.1") : wanted)
        .forEach((key, e) -> out.put(key, sanitize(e)));
    return out;
  }

  /**
   * Entries of the definition matching {@code q} (as the directory's search box) and {@code extra},
   * without checking the user's access: for callers that apply rules of their own (group access).
   */
  public LdapDirectory.Result searchInNamespace(DirectoryDefinition def, String q, Filter extra, int limit, List<String> attributes) {
    Filter filter = searchFilter(def, form(def), q);
    if (extra != null) filter = Filter.createANDFilter(filter, extra);
    LdapDirectory.Result r = ldap(def).search(def.baseDn(), scope(def.scope()), filter, limit, attributes.stream().filter(a -> !isHidden(a)).toList());
    return new LdapDirectory.Result(r.entries().stream().filter(e -> !Dns.equal(e.dn(), def.baseDn())).map(EntryService::sanitize).toList(),
        r.truncated());
  }

  /**
   * As {@link #searchInNamespace}, without {@code q}, streaming every match to {@code consumer} in
   * pages, so a directory that answers at most so many entries at a time (Active Directory's
   * MaxPageSize, OpenLDAP's sizelimit) is read whole, up to {@code max} (ENT-04).
   */
  public LdapDirectory.ScanResult scanInNamespace(DirectoryDefinition def, Filter extra, int max, List<String> attributes,
      java.util.function.Consumer<DirectoryEntry> consumer) {
    Filter filter = searchFilter(def, form(def), null);
    if (extra != null) filter = Filter.createANDFilter(filter, extra);
    return ldap(def).scan(def.baseDn(), scope(def.scope()), filter, attributes.stream().filter(a -> !isHidden(a)).toList(), max, e -> {
      if (!Dns.equal(e.dn(), def.baseDn())) consumer.accept(sanitize(e));
    });
  }

  /**
   * What {@link #scanInNamespace} reads, for a caller a person is waiting for and that expects few
   * matches: one plain search, which needs no scan permit, and the paged scan (with a permit kept
   * for prompt scans) only when the directory cut that search short (P2-ENT-03).
   */
  public List<DirectoryEntry> fewInNamespace(DirectoryDefinition def, Filter extra, int max, List<String> attributes) {
    Filter filter = searchFilter(def, form(def), null);
    if (extra != null) filter = Filter.createANDFilter(filter, extra);
    List<String> wanted = attributes.stream().filter(a -> !isHidden(a)).toList();
    List<DirectoryEntry> out = new ArrayList<>();
    LdapDirectory.Result plain = ldap(def).search(def.baseDn(), scope(def.scope()), filter, max, wanted);
    if (!plain.truncated()) {
      for (DirectoryEntry e : plain.entries()) if (!Dns.equal(e.dn(), def.baseDn())) out.add(sanitize(e));
      return out;
    }
    ldap(def).scanNow(def.baseDn(), scope(def.scope()), filter, wanted, max, e -> {
      if (Dns.equal(e.dn(), def.baseDn())) return;
      synchronized (out) {
        out.add(sanitize(e));
      }
    });
    synchronized (out) {
      return new ArrayList<>(out);
    }
  }

  public DirectoryEntry get(SessionUser user, DirectoryDefinition def, String dn) {
    require(user, def, AccessLevel.READ);
    FormDefinition form = form(def);
    return shown(form, versioned(loadEntry(def, form, dn)));
  }

  /**
   * The entry as a form shows it: a field finds its values under its own attribute name, also
   * when the directory returned them under the other spelling of a binary attribute
   * ({@code userCertificate;binary} for {@code userCertificate} or the reverse, see
   * {@link DirectoryEntry#keyOf}). The version stays that of the entry as read (P2-ENT-12).
   */
  static DirectoryEntry shown(FormDefinition form, DirectoryEntry e) {
    if (e == null || form == null) return e;
    Map<String, List<String>> added = null;
    for (FormField f : form.fields()) {
      String key = f.attribute().toLowerCase(Locale.ROOT);
      String held = e.keyOf(key);
      if (held == null || held.equals(key)) continue;
      if (added == null) added = new LinkedHashMap<>(e.attributes());
      added.put(key, e.attributes().get(held));
    }
    return added == null ? e : new DirectoryEntry(e.dn(), added, e.version());
  }

  /**
   * The entry's version: a digest of the values the portal reads for it (as {@link #loadEntry}
   * returns them, so the attributes of the definition's form and list, without passwords). It
   * changes whenever one of those values does, and not when the directory updates an attribute the
   * portal doesn't show (a last-logon time). Sent as the entry's {@code ETag}; a save naming it in
   * {@code If-Match} is refused when the entry has changed since (ENT-11).
   */
  public static String version(DirectoryEntry e) {
    java.security.MessageDigest digest;
    try {
      digest = java.security.MessageDigest.getInstance("SHA-256");
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
    new java.util.TreeMap<>(e.attributes()).forEach((name, values) -> {
      feed(digest, name);
      values.stream().sorted().forEach(v -> feed(digest, "\u0001" + v));
      feed(digest, "\u0002");
    });
    return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(digest.digest(), 18));
  }

  /** Adds {@code s} to the digest, length first, so that no two lists of values hash alike. */
  private static void feed(java.security.MessageDigest digest, String s) {
    byte[] b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    digest.update(java.nio.ByteBuffer.allocate(4).putInt(b.length).array());
    digest.update(b);
  }

  static DirectoryEntry versioned(DirectoryEntry e) {
    return e == null ? null : e.withVersion(version(e));
  }

  // ---------------------------------------------------------------------------
  // Drop-down options
  // ---------------------------------------------------------------------------

  /** All options of a drop down (directory searches, in the definition's directory: up to their limit, see {@link #optionPage}). */
  public List<OptionItem> fieldOptions(DirectoryDefinition def, FormField field) {
    if (field.dropdown() == null) return List.of();
    if (field.dropdown() instanceof DropdownSource.Static s) return s.options();
    return options.list(ldap(def), (DropdownSource.Ldap) field.dropdown()).options();
  }

  /** The full option list, or null when a directory search has more options than its limit. */
  public List<OptionItem> completeFieldOptions(DirectoryDefinition def, FormField field) {
    if (field.dropdown() instanceof DropdownSource.Ldap src) {
      DirectoryOptions.Page page = options.list(ldap(def), src);
      return page.truncated() ? null : page.options();
    }
    return fieldOptions(def, field);
  }

  /** Options for a user: typed text {@code q} searches, {@code values} resolves stored values. */
  public DirectoryOptions.Page optionPage(SessionUser user, DirectoryDefinition def, String fieldId, String q, List<String> values) {
    FormDefinition form = form(def);
    boolean canRead = access(user, def).atLeast(AccessLevel.READ);
    // Self service: users without read access see their own entry (My profile) and nothing else.
    List<DirectoryEntry> own = canRead || def.selfMatch() == null || def.selfMatch() instanceof SelfMatch.None ? List.of() : findSelf(user, def, form);
    if (!canRead && own.isEmpty()) throw ApiException.forbidden("You do not have access to this directory");
    FormField field = form.fields().stream()
        .filter(f -> f.id().equals(fieldId))
        .findFirst()
        .orElseThrow(() -> ApiException.notFound("Field not found"));
    if (!canRead && (def.readOnly() || !FormValidator.isWritable(form, field, FormValidator.Mode.SELF))) {
      // A field they can't edit: only labels for the values their own entry holds.
      if (values == null || values.isEmpty()) throw ApiException.forbidden("You can't change this field");
      Set<String> held = new java.util.HashSet<>();
      own.forEach(e -> held.addAll(e.values(field.attribute())));
      values = values.stream().filter(held::contains).toList();
      if (values.isEmpty()) return new DirectoryOptions.Page(List.of(), false, null);
    } else if (canRead && (values == null || values.isEmpty()) && field.dropdown() instanceof DropdownSource.Ldap && !mayChoose(user, def, form, field)) {
      // Reading the directory is not choosing a value: listing or searching a directory source
      // (possibly over a subtree outside the definition) is for those who can set the field.
      throw ApiException.forbidden("You can't change this field");
    }
    return fieldOptionPage(def, field, q, values);
  }

  /**
   * Whether the user may set the field, and so list and search its options: write access and a
   * field writable on create or update, or self service on their own entry and a self-editable
   * field. Others with read access only get the labels of given values.
   */
  private boolean mayChoose(SessionUser user, DirectoryDefinition def, FormDefinition form, FormField field) {
    if (def.readOnly()) return false;
    if (access(user, def).atLeast(AccessLevel.WRITE)
        && (FormValidator.isWritable(form, field, FormValidator.Mode.CREATE) || FormValidator.isWritable(form, field, FormValidator.Mode.UPDATE))) {
      return true;
    }
    return FormValidator.isWritable(form, field, FormValidator.Mode.SELF) && def.selfMatch() != null && !(def.selfMatch() instanceof SelfMatch.None)
        && !findSelf(user, def, form).isEmpty();
  }

  /**
   * A drop down's options without checking the user's access: for callers that apply rules of
   * their own (group access: the owner of an organizational unit filling in a new group's form).
   */
  public DirectoryOptions.Page optionPageInNamespace(DirectoryDefinition def, String fieldId, String q, List<String> values) {
    FormField field = form(def).fields().stream().filter(f -> f.id().equals(fieldId)).findFirst().orElseThrow(() -> ApiException.notFound("Field not found"));
    return fieldOptionPage(def, field, q, values);
  }

  private DirectoryOptions.Page fieldOptionPage(DirectoryDefinition def, FormField field, String q, List<String> values) {
    if (field.dropdown() instanceof DropdownSource.Static s) return new DirectoryOptions.Page(s.options(), false, null);
    if (!(field.dropdown() instanceof DropdownSource.Ldap src)) return new DirectoryOptions.Page(List.of(), false, null);
    LdapDirectory dir = ldap(def);
    if (values != null && !values.isEmpty()) return new DirectoryOptions.Page(options.labels(dir, src, values), false, null);
    DirectoryOptions.Page page = q == null || q.isBlank() ? (src.searchMode() ? options.search(dir, src, "") : options.list(dir, src))
        : options.search(dir, src, q);
    // The effective filter is for administrators testing the settings, not for every user.
    return new DirectoryOptions.Page(page.options(), page.truncated(), null);
  }

  /**
   * For each directory-backed drop down among the submitted values: the options matching those
   * values (looked up directly, so validation works however many options there are). On an update
   * ({@code current} set), members the group already has are kept as they are: only the added
   * ones are looked up, as {@link #changeValues} does.
   */
  private Map<String, List<OptionItem>> resolveOptions(DirectoryDefinition def, FormDefinition form, Map<String, Object> input, DirectoryEntry current) {
    Map<String, List<OptionItem>> out = new HashMap<>();
    Map<String, Object> byAttr = new HashMap<>();
    if (input != null) input.forEach((k, v) -> byAttr.put(k.toLowerCase(Locale.ROOT), v));
    for (FormField f : form.fields()) {
      if (!f.dropdownWidget() || !(f.dropdown() instanceof DropdownSource.Ldap src) || f.allowsCustomValues()) continue;
      String key = f.attribute().toLowerCase(Locale.ROOT);
      List<String> submitted = FormValidator.normalize(byAttr.get(key));
      List<OptionItem> resolved = new ArrayList<>();
      List<String> lookUp = submitted;
      if (current != null && MEMBER_ATTRIBUTES.contains(key)) {
        boolean dnValued = !key.equals("memberuid");
        Set<String> held = new java.util.HashSet<>();
        for (String v : current.values(key)) held.add(valueKey(v, dnValued));
        lookUp = new ArrayList<>();
        for (String v : submitted) {
          if (held.contains(valueKey(v, dnValued))) resolved.add(new OptionItem(v, v, null));
          else lookUp.add(v);
        }
      }
      if (lookUp.size() > MAX_NEW_VALUES) {
        throw ApiException.badRequest("Some fields are invalid", Map.of(key, f.label() + ": at most " + MAX_NEW_VALUES + " new values can be saved at once"));
      }
      if (!lookUp.isEmpty()) resolved.addAll(options.lookup(ldap(def), src, lookUp));
      out.put(f.id(), resolved);
    }
    return out;
  }

  /**
   * A value compared as members are: a DN by its normalized form (an invalid one, and any value
   * of a non-DN attribute, case-insensitively).
   */
  static String valueKey(String value, boolean dnValued) {
    if (dnValued) {
      try {
        return "dn:" + new com.unboundid.ldap.sdk.DN(value).toNormalizedString();
      } catch (LDAPException e) {
        // Not a DN: compared as text below.
      }
    }
    return value.toLowerCase(java.util.Locale.ROOT);
  }

  private static Set<String> valueKeys(List<String> values, boolean dnValued) {
    Set<String> out = new java.util.HashSet<>();
    for (String v : values) out.add(valueKey(v, dnValued));
    return out;
  }

  private Map<String, List<String>> validate(DirectoryDefinition def, FormDefinition form, Map<String, Object> values, FormValidator.Mode mode,
      DirectoryEntry current) {
    FormValidator.Result result = FormValidator.validate(form, values, mode, resolveOptions(def, form, values, current));
    if (!result.errors().isEmpty()) throw ApiException.badRequest("Some fields are invalid", result.errors());
    Map<String, List<String>> out = new LinkedHashMap<>(result.values());
    Map<String, String> errors = new LinkedHashMap<>();
    for (FormField f : form.fields()) {
      String key = f.attribute().toLowerCase(Locale.ROOT);
      if (!out.containsKey(key) || !LdapDirectory.isBinary(f.attribute())) continue;
      try {
        out.put(key, binaryValues(f, out.get(key)));
      } catch (ApiException e) {
        errors.put(key, f.label() + " must be base64-encoded");
      }
    }
    if (!errors.isEmpty()) throw ApiException.badRequest("Some fields are invalid", errors);
    return out;
  }

  /**
   * A binary field's values (base64, as entries are read) in the form the directory returns them,
   * so an unchanged value compares equal and the directory is given the bytes they encode
   * ({@link LdapDirectory#add}); other fields' values as they are.
   *
   * @throws ApiException (400) when a value is not base64
   */
  static List<String> binaryValues(FormField field, List<String> values) {
    if (values == null || values.isEmpty() || !LdapDirectory.isBinary(field.attribute())) return values;
    List<String> out = new ArrayList<>(values.size());
    for (String v : values) {
      try {
        out.add(Base64.getEncoder().encodeToString(LdapDirectory.decodeValue(field.attribute(), v)));
      } catch (IllegalArgumentException e) {
        throw ApiException.badRequest("Some fields are invalid", Map.of(field.attribute().toLowerCase(Locale.ROOT), field.label() + " must be base64-encoded"));
      }
    }
    return out;
  }

  // ---------------------------------------------------------------------------
  // Write
  // ---------------------------------------------------------------------------

  /** What a write would do, without doing it (an import's dry run). */
  public record Preview(String operation, String dn, List<String> attributes) {}

  /** Filled in by a write run as a preview: it then checks everything and stops before the directory. */
  private static final class PreviewHolder {
    Preview result;
  }

  public DirectoryEntry create(SessionUser user, DirectoryDefinition def, String parentDn, Map<String, Object> input) {
    return create(user, def, parentDn, input, null, Map.of());
  }

  /**
   * As above, for a create the caller has already authorized ({@code reason} non-null: the owner of
   * an organizational unit creating a group in it): the user's write access to the definition isn't
   * required, and {@code parentDn} is the container the caller authorized, in the definition's
   * create containers or not. The namespace, the form's validation, the definition's filter and the
   * webhook apply, and the audit event says why ({@code details.via}). {@code extra}: attributes
   * the caller sets where the form's values leave them out (the creator as the group's owner when
   * the form has no owner field); the caller sees to it that the object classes allow them.
   */
  public DirectoryEntry create(SessionUser user, DirectoryDefinition def, String parentDn, Map<String, Object> input, String reason,
      Map<String, List<String>> extra) {
    AuditLog.Draft event = audit.event("entry.create").by(user).definition(def.id()).directory(directoryId(def)).target("entry", parentDn, null);
    if (reason != null) event.detail("via", reason);
    return audited("create", event, () -> doCreate(event, user, def, parentDn, input, null, reason, extra));
  }

  /** Checks a create as {@link #create} would (permission, container, validation, existing entry), writing nothing. */
  public Preview previewCreate(SessionUser user, DirectoryDefinition def, String parentDn, Map<String, Object> input) {
    PreviewHolder p = new PreviewHolder();
    doCreate(audit.event("entry.create"), user, def, parentDn, input, p, null, Map.of());
    return p.result;
  }

  /** Checks an update as {@link #update} would, writing nothing; operation "unchanged" when it would change nothing. */
  public Preview previewUpdate(SessionUser user, DirectoryDefinition def, String dn, Map<String, Object> input) {
    PreviewHolder p = new PreviewHolder();
    doUpdate(audit.event("entry.update"), user, def, dn, input, false, p, null, null);
    return p.result;
  }

  /** True when the entry exists in the definition (namespace and filter); no permission check. */
  public boolean exists(DirectoryDefinition def, String dn) {
    try {
      loadEntry(def, form(def), dn);
      return true;
    } catch (ApiException e) {
      if (e.status() == HttpStatus.NOT_FOUND) return false;
      throw e;
    }
  }

  private DirectoryEntry doCreate(AuditLog.Draft event, SessionUser user, DirectoryDefinition def, String parentDn, Map<String, Object> input,
      PreviewHolder preview, String reason, Map<String, List<String>> extra) {
    FormDefinition form = form(def);
    String parent;
    if (reason == null) {
      require(user, def, AccessLevel.WRITE);
      List<String> allowed = def.createContainers().isEmpty() ? List.of(def.baseDn()) : def.createContainers();
      parent = parentDn != null && !parentDn.isBlank() ? parentDn.trim() : allowed.get(0);
      if (allowed.stream().noneMatch(c -> Dns.equal(c, parent))) throw ApiException.badRequest("New entries cannot be created in that container");
    } else {
      if (def.readOnly()) throw ApiException.forbidden("This directory is read only");
      if (parentDn == null || !Dns.isValid(parentDn)) throw ApiException.badRequest("Container is outside of this directory");
      parent = parentDn.trim();
    }
    if (!Dns.isUnder(parent, def.baseDn(), false)) throw ApiException.badRequest("Container is outside of this directory");
    if ("one".equals(def.scope()) && !Dns.equal(parent, def.baseDn())) {
      throw ApiException.badRequest("This directory only contains direct children of its base DN");
    }

    Map<String, List<String>> values = validate(def, form, input, FormValidator.Mode.CREATE, null);
    String rdnKey = form.rdnAttribute().toLowerCase(Locale.ROOT);
    List<String> rdnValues = values.getOrDefault(rdnKey, List.of());
    if (rdnValues.isEmpty()) throw ApiException.badRequest("Missing naming attribute", Map.of(rdnKey, "Required"));

    String dn = Dns.build(form.rdnAttribute(), rdnValues.get(0), parent);
    Map<String, List<String>> attributes = new LinkedHashMap<>();
    attributes.put("objectClass", form.objectClasses());
    for (FormField f : form.fields()) {
      List<String> v = values.get(f.attribute().toLowerCase(Locale.ROOT));
      if (v != null && !v.isEmpty()) attributes.put(f.attribute(), v);
    }
    extra.forEach((attribute, v) -> {
      if (!v.isEmpty() && attributes.keySet().stream().noneMatch(a -> a.equalsIgnoreCase(attribute))) attributes.put(attribute, v);
    });
    List<String> titles = values.getOrDefault(def.titleAttribute().toLowerCase(Locale.ROOT), List.of());
    event.target("entry", dn, titles.isEmpty() ? rdnValues.get(0) : titles.get(0));
    event.changes(attributes.entrySet().stream().map(e -> change(e.getKey(), List.of(), e.getValue())).toList());
    requireStillInDefinition(def, form, schema.mergedIndex(def.directory()), attributes, "The new entry would not belong to this directory");
    if (preview != null) {
      if (ldap(def).get(dn, List.of("1.1")) != null) throw ApiException.conflict("An entry named " + dn + " already exists");
      preview.result = new Preview(EntryChanged.CREATE, dn, attributes.keySet().stream().filter(a -> !a.equalsIgnoreCase("objectClass")).toList());
      return null;
    }
    // Never change the directory unaudited: a full or unwritable audit disk refuses the write (503).
    audit.requireWritable();
    ldap(def).add(dn, attributes);
    // Recorded as soon as the directory accepts it: reading the entry back can still fail.
    List<AuditEvent.Change> created = attributes.entrySet().stream().map(e -> change(e.getKey(), List.of(), e.getValue())).toList();
    event.alongside(changed(user, EntryChanged.CREATE, def, form, dn, null, titles.isEmpty() ? rdnValues.get(0) : titles.get(0), created, false))
        .success();
    return shown(form, versioned(loadWritten(def, form, dn)));
  }

  private static boolean sameSet(List<String> a, List<String> b) {
    return a.size() == b.size() && new java.util.HashSet<>(a).containsAll(b);
  }

  public DirectoryEntry update(SessionUser user, DirectoryDefinition def, String dn, Map<String, Object> input, boolean self) {
    return update(user, def, dn, input, self, null);
  }

  /**
   * As above; with {@code expectedVersion} (the {@code If-Match} of the request: the
   * {@link #version} of the entry as the editor read it), the save is refused with 412 when the
   * entry has changed since, instead of putting back the values the editor saw (ENT-11).
   */
  public DirectoryEntry update(SessionUser user, DirectoryDefinition def, String dn, Map<String, Object> input, boolean self,
      String expectedVersion) {
    return update(user, def, dn, input, self, expectedVersion, null);
  }

  /**
   * As above; {@code openedWith}, optional, holds for attributes of {@code input} the values they
   * had when the editor opened the entry (the portal's own form sends them). A save over an
   * attribute someone else changed since is refused with 412, naming it, while changes to other
   * attributes are kept; a member list is changed by the editor's own additions and removals
   * only, so members someone else added or removed meanwhile stay as they made them (ENT-11).
   */
  public DirectoryEntry update(SessionUser user, DirectoryDefinition def, String dn, Map<String, Object> input, boolean self,
      String expectedVersion, Map<String, List<String>> openedWith) {
    AuditLog.Draft event = audit.event(self ? "entry.self_update" : "entry.update").by(user).definition(def.id()).directory(directoryId(def)).target("entry", dn, null);
    return audited("update", event, () -> doUpdate(event, user, def, dn, input, self, null, expectedVersion, openedWith));
  }

  /** The answer to a save whose {@code If-Match} names a version the entry no longer has. */
  public static ApiException changedSinceRead() {
    return new ApiException(HttpStatus.PRECONDITION_FAILED, "This entry was changed by someone else after you opened it, so your changes were not saved. "
        + "Open the entry again to see the current values, then make your changes again.", "entry_changed");
  }

  /** The answer to a save over fields someone else changed after the editor opened the entry. */
  private static ApiException fieldsChangedSinceRead(FormDefinition form, Collection<String> keys) {
    Map<String, String> details = new LinkedHashMap<>();
    List<String> labels = new ArrayList<>();
    for (String key : keys) {
      String label = form.fields().stream().filter(f -> f.attribute().equalsIgnoreCase(key)).map(FormField::label).findFirst().orElse(key);
      labels.add(label);
      details.put(key, "Changed by someone else after you opened the entry");
    }
    return new ApiException(HttpStatus.PRECONDITION_FAILED, "Someone else changed " + String.join(", ", labels)
        + " after you opened this entry, so your changes were not saved. Load the current entry and make your changes again.", details, "entry_changed");
  }

  /** {@code openedWith} for the attributes being saved, keyed as {@code values} is (lower case). */
  private static Map<String, List<String>> openedWith(Map<String, List<String>> openedWith, Map<String, List<String>> values) {
    if (openedWith == null || openedWith.isEmpty()) return Map.of();
    Map<String, List<String>> out = new HashMap<>();
    openedWith.forEach((k, v) -> {
      String key = k == null ? null : k.toLowerCase(Locale.ROOT);
      if (key != null && values.containsKey(key)) out.put(key, v == null ? List.of() : v.stream().filter(Objects::nonNull).toList());
    });
    return out;
  }

  private DirectoryEntry doUpdate(AuditLog.Draft event, SessionUser user, DirectoryDefinition def, String dn, Map<String, Object> input, boolean self,
      PreviewHolder preview, String expectedVersion, Map<String, List<String>> openedWith) {
    if (def.readOnly()) throw ApiException.forbidden("This directory is read only");
    if (!self) require(user, def, AccessLevel.WRITE);
    FormDefinition form = form(def);
    DirectoryEntry current = loadEntry(def, form, dn);
    event.target("entry", current.dn(), title(def, current));
    if (self) assertSelf(user, def, form, current.dn());
    if (expectedVersion != null && !expectedVersion.equals(version(current))) throw changedSinceRead();

    Map<String, List<String>> values = validate(def, form, input, self ? FormValidator.Mode.SELF : FormValidator.Mode.UPDATE, current);
    // What the editor's form started from: an attribute changed since is not saved over (members
    // are merged instead, below).
    Map<String, List<String>> opened = openedWith(openedWith, values);
    List<String> changedSince = values.keySet().stream()
        .filter(k -> opened.containsKey(k) && !MEMBER_ATTRIBUTES.contains(k) && !sameSet(opened.get(k), current.values(k))).toList();
    if (!changedSince.isEmpty()) throw fieldsChangedSinceRead(form, changedSince);
    SchemaIndex index = schema.mergedIndex(def.directory());

    // A new value of the naming attribute renames the entry: done last, after the other changes,
    // so a refused change never leaves the entry renamed (see the end of this method).
    String targetDn = current.dn();
    String rdnKey = form.rdnAttribute().toLowerCase(Locale.ROOT);
    RDN currentRdn = Dns.parse(current.dn()).getRDN();
    String rdnPrimary = index.primaryAttributeName(form.rdnAttribute());
    String[] rdnNames = currentRdn.getAttributeNames();
    int rdnPos = -1;
    for (int i = 0; i < rdnNames.length; i++) {
      if (index.primaryAttributeName(rdnNames[i]).equalsIgnoreCase(rdnPrimary)) rdnPos = i;
    }
    List<String> newRdnValues = values.get(rdnKey);
    RDN newRdn = null;
    if (rdnPos >= 0 && newRdnValues != null) {
      String currentValue = currentRdn.getAttributeValues()[rdnPos];
      if (newRdnValues.stream().noneMatch(v -> v.equalsIgnoreCase(currentValue))) {
        if (rdnNames.length > 1) throw ApiException.badRequest("Entries with multi-valued RDNs cannot be renamed here");
        newRdn = new RDN(rdnNames[0], newRdnValues.get(0));
        targetDn = Dns.build(rdnNames[0], newRdnValues.get(0), Dns.parse(current.dn()).getParentString());
      }
    }

    List<Modification> changes = new ArrayList<>();
    List<AuditEvent.Change> recorded = new ArrayList<>();
    // What the write assumes of the entry: in the definition, and each attribute it replaces or
    // clears still as read. The directory checks it when it makes the change (ENT-11).
    List<Filter> asRead = new ArrayList<>();
    // Ensure the entry carries the form's object classes (e.g. auxiliary extensions).
    Set<String> currentClasses = new LinkedHashSet<>();
    current.values("objectClass").forEach(c -> currentClasses.add(c.toLowerCase(Locale.ROOT)));
    List<String> missingClasses = form.objectClasses().stream().filter(c -> !currentClasses.contains(c.toLowerCase(Locale.ROOT))).toList();
    boolean writesSomething = values.entrySet().stream().anyMatch(e -> !sameSet(e.getValue(), current.values(e.getKey())));
    // The entry as it will be, for the attributes this update writes (checked against the definition's filter).
    Map<String, List<String>> written = new LinkedHashMap<>(values);
    if (!missingClasses.isEmpty() && writesSomething) {
      changes.add(new Modification(ModificationType.ADD, "objectClass", missingClasses.toArray(String[]::new)));
      List<String> after = new ArrayList<>(current.values("objectClass"));
      after.addAll(missingClasses);
      recorded.add(change("objectClass", current.values("objectClass"), after));
      written.put("objectclass", after);
    }
    // The naming attribute, when renaming: its change and its values beyond the new RDN value.
    AuditEvent.Change renameChange = null;
    List<Modification> afterRename = new ArrayList<>();
    for (Map.Entry<String, List<String>> e : values.entrySet()) {
      String key = e.getKey();
      List<String> next = e.getValue();
      List<String> prev = current.values(key);
      FormField field = form.fields().stream().filter(f -> f.attribute().equalsIgnoreCase(key)).findFirst().orElseThrow();
      String attr = field.attribute();
      if (newRdn != null && key.equals(rdnKey)) {
        // The rename sets the new value and removes the old one; anything more is set after it.
        renameChange = change(attr, prev, next);
        if (next.size() > 1) afterRename.add(LdapDirectory.modification(ModificationType.REPLACE, attr, next));
        continue;
      }
      if (MEMBER_ATTRIBUTES.contains(key)) {
        // Members: only the difference, as value-level ADD and DELETE, so a concurrent change to
        // other members is kept. A group the directory returned in ranges (Active Directory, over
        // 1,500 members) can't be edited as a whole list: its full list was never read.
        if (current.attributes().keySet().stream().anyMatch(k -> k.startsWith(key + ";range="))) {
          throw new ApiException(HttpStatus.CONFLICT, field.label() + " has too many values to edit as a list (the directory returns them in "
              + "parts); add and remove them with \"Change members in bulk\" or the API", "ranged_values");
        }
        boolean dnValued = !key.equals("memberuid");
        Set<String> prevKeys = valueKeys(prev, dnValued);
        Set<String> nextKeys = valueKeys(next, dnValued);
        // The editor's own changes are measured from the list their form started from, when known:
        // a member someone else added or removed since is neither removed nor put back.
        Set<String> baseKeys = opened.containsKey(key) ? valueKeys(opened.get(key), dnValued) : prevKeys;
        List<String> added = next.stream().filter(v -> !baseKeys.contains(valueKey(v, dnValued)) && !prevKeys.contains(valueKey(v, dnValued))).toList();
        List<String> removed = prev.stream().filter(p -> baseKeys.contains(valueKey(p, dnValued)) && !nextKeys.contains(valueKey(p, dnValued))).toList();
        if (added.isEmpty() && removed.isEmpty()) continue;
        Set<String> removedKeys = valueKeys(removed, dnValued);
        List<String> after = new ArrayList<>(prev.stream().filter(p -> !removedKeys.contains(valueKey(p, dnValued))).toList());
        after.addAll(added);
        written.put(key, after);
        recorded.add(change(attr, prev, after));
        if (!added.isEmpty()) changes.add(new Modification(ModificationType.ADD, attr, added.toArray(String[]::new)));
        if (!removed.isEmpty()) changes.add(new Modification(ModificationType.DELETE, attr, removed.toArray(String[]::new)));
        continue;
      }
      if (current.attributes().keySet().stream().anyMatch(k -> k.startsWith(key + ";range="))) {
        // Any other attribute the directory returned in ranges (Active Directory, more values than
        // its range limit): its values were not read, so it looks empty here, and a REPLACE would
        // put what the form sends in place of them all (P2-ENT-11). Sent back as empty, as the
        // form showed it, it is not a change.
        if (next.isEmpty()) continue;
        throw new ApiException(HttpStatus.CONFLICT, field.label() + " has too many values to edit as a list (the directory returns them in "
            + "parts)", "ranged_values");
      }
      if (sameSet(prev, next)) continue;
      recorded.add(change(attr, prev, next));
      asRead.add(asRead(index, attr, prev));
      // Under the name the directory returned it with (userCertificate;binary where it requires
      // the binary transfer): it refuses the other spelling (P2-ENT-12).
      String writeAs = current.nameAsRead(attr);
      if (next.isEmpty()) {
        if (!prev.isEmpty()) changes.add(new Modification(ModificationType.DELETE, writeAs));
      } else {
        // A binary attribute's base64 values are written as the bytes they encode.
        changes.add(LdapDirectory.modification(ModificationType.REPLACE, writeAs, next));
      }
    }
    if (!recorded.isEmpty() || newRdn != null) requireStillInDefinition(def, form, index, written, "The entry would no longer belong to this directory");
    List<AuditEvent.Change> all = new ArrayList<>(recorded);
    if (renameChange != null) all.add(renameChange);
    // The naming attribute's change is added to the event once the rename is done (or failed whole).
    event.changes(recorded);
    if (preview != null) {
      List<String> attrs = all.stream().map(AuditEvent.Change::attribute).toList();
      preview.result = new Preview(attrs.isEmpty() && Dns.equal(targetDn, current.dn()) ? "unchanged" : EntryChanged.UPDATE, targetDn, attrs);
      return null;
    }
    if (!changes.isEmpty() || newRdn != null) audit.requireWritable();
    try {
      // Permissive: value-level member changes skip values another change already added or removed.
      writeAsRead(def, form, current, changes, asRead);
    } catch (DirectoryException e) {
      if (renameChange != null) event.changes(List.of(renameChange));
      throw e;
    }
    if (newRdn != null) {
      boolean renamed = false;
      try {
        targetDn = ldap(def).rename(current.dn(), newRdn);
        renamed = true;
        event.detail("previousDn", current.dn()).target("entry", targetDn, title(def, current));
        ldap(def).modifyValues(targetDn, afterRename);
        event.changes(List.of(renameChange));
      } catch (DirectoryException e) {
        if (recorded.isEmpty() && !renamed) {
          event.changes(List.of(renameChange));
          throw e;
        }
        // The other changes were made (and perhaps the rename): record and pass on what was, and say
        // where the entry is now.
        String nowAt = renamed ? targetDn : current.dn();
        List<AuditEvent.Change> applied = new ArrayList<>(recorded);
        if (renamed) {
          AuditEvent.Change renamedTo = change(form.rdnAttribute(), current.values(rdnKey), List.of(newRdnValues.get(0)));
          applied.add(renamedTo);
          event.changes(List.of(renamedTo));
        }
        // No answer from the directory, and reading the entry did not settle it: the rename (or the
        // values set after it) may have been made. Saying "not renamed" sent people to the old name.
        boolean unknown = e.unconfirmed();
        if (unknown) event.detail("outcome", "unconfirmed");
        event.detail("partial", (renamed ? (unknown ? "renamed, but whether its other values were set is not known: "
            : "renamed, but its other values were not set: ") : (unknown ? "whether it was renamed is not known: " : "not renamed: "))
            + e.getMessage());
        recordUpdate(event, user, def, form, current, values, nowAt, applied, self);
        String what = renamed ? (unknown ? "whether all values of " + form.rdnAttribute() + " were set is not known" : "not all values of "
            + form.rdnAttribute()) : (unknown ? "whether the entry was renamed is not known" : "the entry was not renamed");
        String where = unknown && !renamed ? ". The entry is " + current.dn() + ", or " + targetDn + " if the rename arrived."
            : ". The entry is now " + nowAt + ".";
        throw new ApiException(e.status(), "The other changes were saved, but " + what + ": " + e.getMessage() + where, "partially_saved");
      }
    }
    recordUpdate(event, user, def, form, current, values, targetDn, all, self);
    return shown(form, versioned(loadWritten(def, form, targetDn)));
  }

  /** Most values of one attribute asserted by value; beyond that, or longer values, only presence is. */
  private static final int MAX_ASSERTED_VALUES = 32;
  private static final int MAX_ASSERTED_LENGTH = 512;

  /**
   * A filter true while {@code attribute} still has the values {@code read}: absent when it had
   * none; each value, by the attribute's equality rule, when it has one and the values are short
   * and few; otherwise present. Values added meanwhile are not detected.
   */
  static Filter asRead(SchemaIndex index, String attribute, List<String> read) {
    if (read.isEmpty()) return Filter.createNOTFilter(Filter.createPresenceFilter(attribute));
    if (LdapDirectory.isBinary(attribute) || read.size() > MAX_ASSERTED_VALUES || read.stream().anyMatch(v -> v.length() > MAX_ASSERTED_LENGTH)
        || !hasEquality(index, attribute)) {
      return Filter.createPresenceFilter(attribute);
    }
    List<Filter> each = read.stream().map(v -> Filter.createEqualityFilter(attribute, v)).toList();
    return each.size() == 1 ? each.get(0) : Filter.createANDFilter(each);
  }

  /** Whether the schema gives the attribute (or one it inherits from) an equality matching rule. */
  static boolean hasEquality(SchemaIndex index, String attribute) {
    String name = attribute;
    for (int depth = 0; name != null && depth < 10; depth++) {
      com.winllc.dsp.model.AttributeTypeDef t = index.attribute(name);
      if (t == null) return false;
      if (t.equality() != null && !t.equality().isBlank()) return true;
      name = t.sup();
    }
    return false;
  }

  /**
   * Writes {@code changes} on condition that the entry is still in the definition and still has the
   * values {@code asRead} describes. A refusal is checked by reading the entry again: if the values
   * the portal reads are as before, the directory's matching rules disagreed with a value assertion
   * (no one changed anything), and the change is made on condition of the definition alone.
   * Otherwise the save is refused (409, {@link DirectoryException.Code#CHANGED}).
   */
  private void writeAsRead(DirectoryDefinition def, FormDefinition form, DirectoryEntry current, List<Modification> changes, List<Filter> asRead) {
    if (changes.isEmpty()) return;
    Filter inDefinition = baseFilter(def, form);
    List<Filter> all = new ArrayList<>(List.of(inDefinition));
    all.addAll(asRead);
    try {
      ldap(def).modifyValues(current.dn(), changes, Filter.createANDFilter(all));
    } catch (DirectoryException e) {
      if (e.code() != DirectoryException.Code.CHANGED || asRead.isEmpty()) throw e;
      DirectoryEntry now = loadEntry(def, form, current.dn());
      if (!version(now).equals(version(current))) throw e;
      ldap(def).modifyValues(current.dn(), changes, inDefinition);
    }
  }

  /** Records (audit and webhook) an update that changed the entry; a save that changed nothing is not worth a line. */
  private void recordUpdate(AuditLog.Draft event, SessionUser user, DirectoryDefinition def, FormDefinition form, DirectoryEntry current,
      Map<String, List<String>> values, String targetDn, List<AuditEvent.Change> recorded, boolean self) {
    if (recorded.isEmpty()) return;
    List<String> titles = values.getOrDefault(def.titleAttribute().toLowerCase(Locale.ROOT), current.values(def.titleAttribute()));
    String name = titles.isEmpty() ? Dns.rdnValue(targetDn) : titles.get(0);
    event.target("entry", targetDn, name)
        .alongside(changed(user, EntryChanged.UPDATE, def, form, targetDn, Dns.equal(targetDn, current.dn()) ? null : current.dn(), name,
            recorded, self))
        .success();
    // A password set through a form: the user's own change, or an administrator's reset.
    List<String> secrets = recorded.stream().map(AuditEvent.Change::attribute).filter(a -> HIDDEN.contains(a.toLowerCase(Locale.ROOT))).toList();
    if (!secrets.isEmpty()) {
      audit.event(self ? "auth.password-changed" : "auth.password-reset").by(user).definition(def.id()).directory(directoryId(def)).target("user", targetDn, name)
          .detail("attributes", String.join(",", secrets)).success();
    }
  }

  /** The outcome of {@link #changeValues}; {@code partial}: the server returned the values in ranges. */
  public record ValueChange(String dn, String attribute, List<String> added, List<String> removed, boolean partial) {}

  /**
   * Adds and removes values of one multi-valued field (group members) as value-level ADD and DELETE
   * modifications, never a REPLACE of the whole attribute: a concurrent change to other values is
   * kept, and so are the values of a group the server returned only in part (Active Directory's
   * ranged retrieval of more than 1,500 members), which a read-modify-replace would wipe. Same
   * permission, namespace, validation (of the added values) and audit as {@link #update}; the audit
   * event records the removed values as {@code <attribute>.old} and the added ones as
   * {@code <attribute>.new}, with {@code details.change = values}.
   */
  public ValueChange changeValues(SessionUser user, DirectoryDefinition def, String dn, FormField field, List<String> add, List<String> remove,
      boolean dnValued) {
    return changeValues(user, def, dn, field, add, remove, dnValued, null);
  }

  /**
   * As above, for a change the caller has already authorized ({@code reason} non-null: a group's
   * owner approving an access request, a member leaving a group): the user's write access to the
   * definition isn't required, the rest applies, and the audit event says why
   * ({@code details.via}). {@code user} is null for a change the portal makes itself (a membership
   * whose end date has passed): the event's actor is then the system.
   */
  public ValueChange changeValues(SessionUser user, DirectoryDefinition def, String dn, FormField field, List<String> add, List<String> remove,
      boolean dnValued, String reason) {
    return changeValues(user, def, dn, field, add, remove, dnValued, reason, false);
  }

  /**
   * As above; with {@code keepOne} the attribute must keep at least one value (a group's owners),
   * also against a concurrent removal: the directory removes values only while one of those this
   * change keeps is still there (GRP-15).
   */
  public ValueChange changeValues(SessionUser user, DirectoryDefinition def, String dn, FormField field, List<String> add, List<String> remove,
      boolean dnValued, String reason, boolean keepOne) {
    return changeValues(user, def, dn, field, add, remove, dnValued, reason, keepOne, false);
  }

  /**
   * Makes {@code values} the field's values, on condition that the attribute still has the values
   * read here when the directory makes the change (409 otherwise): for a value that is swapped for
   * another, such as an end date a sponsor extends. As value-level changes, two swaps from the same
   * value both took effect and left two values (P2-ENT-10).
   */
  public ValueChange replaceValues(SessionUser user, DirectoryDefinition def, String dn, FormField field, List<String> values, String reason) {
    return changeValues(user, def, dn, field, values, List.of(), false, reason, false, true);
  }

  private ValueChange changeValues(SessionUser user, DirectoryDefinition def, String dn, FormField field, List<String> add, List<String> remove,
      boolean dnValued, String reason, boolean keepOne, boolean swap) {
    AuditLog.Draft event = audit.event("entry.update").by(user).definition(def.id()).directory(directoryId(def)).target("entry", dn, null);
    if (reason != null) event.detail("via", reason);
    // Without a user the portal itself makes the change (a scheduled job).
    if (reason != null && user == null) event.system();
    return audited("update", event, () -> {
      if (def.readOnly()) throw ApiException.forbidden("This directory is read only");
      if (reason == null) require(user, def, AccessLevel.WRITE);
      FormDefinition form = form(def);
      if (!FormValidator.isWritable(form, field, FormValidator.Mode.UPDATE)) throw ApiException.forbidden(field.label() + " can't be changed");
      DirectoryEntry current = loadEntry(def, form, dn);
      String name = title(def, current);
      event.target("entry", current.dn(), name);
      String attr = field.attribute();
      String key = attr.toLowerCase(Locale.ROOT);
      // Binary values as the directory returns them, so they compare with the present ones.
      List<String> adding = binaryValues(field, add);
      List<String> removing = binaryValues(field, remove);
      boolean partial = current.attributes().keySet().stream().anyMatch(k -> k.startsWith(key + ";range="));
      if (swap && partial) {
        throw new ApiException(HttpStatus.CONFLICT, field.label() + " has more values than the directory returns at once; it can't be replaced here");
      }
      List<String> present = current.values(attr);
      // Each present value's key, worked out once: a DN is parsed for it, and a group's members
      // were parsed three times on every change (GRP-11).
      List<String> presentKeyList = present.stream().map(v -> valueKey(v, dnValued)).toList();
      Set<String> presentKeys = new java.util.HashSet<>(presentKeyList);
      Set<String> removeKeys = valueKeys(removing, dnValued);
      List<String> toAdd = partial ? List.copyOf(adding) : adding.stream().filter(v -> !presentKeys.contains(valueKey(v, dnValued))).toList();
      Set<String> addKeys = valueKeys(toAdd, dnValued);
      List<String> toRemove;
      if (partial) {
        toRemove = removing.stream().filter(v -> !addKeys.contains(valueKey(v, dnValued))).toList();
      } else if (swap) {
        // Everything but the values given goes.
        Set<String> wanted = valueKeys(adding, dnValued);
        toRemove = new ArrayList<>();
        for (int i = 0; i < present.size(); i++) if (!wanted.contains(presentKeyList.get(i))) toRemove.add(present.get(i));
      } else {
        toRemove = new ArrayList<>();
        for (int i = 0; i < present.size(); i++) {
          String k = presentKeyList.get(i);
          if (removeKeys.contains(k) && !addKeys.contains(k)) toRemove.add(present.get(i));
        }
      }
      if (!toAdd.isEmpty()) {
        List<OptionItem> resolved = field.dropdownWidget() && field.dropdown() instanceof DropdownSource.Ldap src && !field.allowsCustomValues()
            ? options.lookup(ldap(def), src, toAdd) : null;
        String error = FormValidator.validateField(field, toAdd, resolved);
        if (error != null) throw ApiException.badRequest("Some fields are invalid", Map.of(key, error));
      }
      if (!partial && field.required() && present.size() - toRemove.size() + toAdd.size() <= 0) {
        throw ApiException.badRequest("Some fields are invalid", Map.of(key, field.label() + " is required"));
      }
      if (toAdd.isEmpty() && toRemove.isEmpty()) return new ValueChange(current.dn(), attr, List.of(), List.of(), partial);
      SchemaIndex index = schema.mergedIndex(def.directory());
      // The values after the change, checked against the definition's filter as an update is (ENT-23).
      // A ranged read doesn't give them all, so it is left to the directory.
      Set<String> removedKeys = valueKeys(toRemove, dnValued);
      List<String> kept = new ArrayList<>();
      for (int i = 0; i < present.size(); i++) if (!removedKeys.contains(presentKeyList.get(i))) kept.add(present.get(i));
      if (!partial) {
        List<String> after = new ArrayList<>(kept);
        after.addAll(toAdd);
        requireStillInDefinition(def, form, index, Map.of(key, after), "The entry would no longer belong to this directory");
      }
      // Removing values only: one of those kept must still be there when the directory removes them.
      Filter keeping = (keepOne || field.required()) && toAdd.isEmpty() && !toRemove.isEmpty() && !partial ? oneOf(index, attr, kept) : null;
      List<Modification> changes = new ArrayList<>();
      if (swap) {
        List<String> after = new ArrayList<>(kept);
        after.addAll(toAdd);
        changes.add(LdapDirectory.modification(ModificationType.REPLACE, attr, after));
      } else {
        // Additions first: a list that must keep a value (a group's members) is never empty on the way.
        if (!toAdd.isEmpty()) changes.add(LdapDirectory.modification(ModificationType.ADD, attr, toAdd));
        if (!toRemove.isEmpty()) changes.add(LdapDirectory.modification(ModificationType.DELETE, attr, toRemove));
      }
      AuditEvent.Change recorded = change(attr, toRemove, toAdd);
      event.changes(List.of(recorded)).detail("change", "values");
      audit.requireWritable();
      if (swap) writeAsRead(def, form, current, changes, List.of(asRead(index, attr, present)));
      else writeKeeping(def, form, current.dn(), attr, dnValued, changes, keeping, toRemove, field);
      event.alongside(changed(user, EntryChanged.UPDATE, def, form, current.dn(), null, name, List.of(recorded), false)).success();
      return new ValueChange(current.dn(), attr, toAdd, toRemove, partial);
    });
  }

  /** Most kept values one {@link #oneOf} names: with more, a concurrent removal of them all is not guarded against. */
  private static final int MAX_KEPT_ASSERTED = 100;

  /** True while {@code attribute} has one of {@code values}; null when that can't be asserted. */
  private static Filter oneOf(SchemaIndex index, String attribute, List<String> values) {
    if (values.isEmpty() || values.size() > MAX_KEPT_ASSERTED || LdapDirectory.isBinary(attribute) || !hasEquality(index, attribute)
        || values.stream().anyMatch(v -> v.length() > MAX_ASSERTED_LENGTH)) {
      return null;
    }
    List<Filter> each = values.stream().map(v -> Filter.createEqualityFilter(attribute, v)).toList();
    return each.size() == 1 ? each.get(0) : Filter.createORFilter(each);
  }

  /**
   * Writes a value change on condition that the entry is still in the definition and, with
   * {@code keeping}, still has one of the values the change keeps. Refused, the entry is read again:
   * when the removal would now leave no value, the change is refused (400); otherwise the condition
   * is recomputed from what is there now and the change made once more.
   */
  private void writeKeeping(DirectoryDefinition def, FormDefinition form, String dn, String attr, boolean dnValued, List<Modification> changes,
      Filter keeping, List<String> toRemove, FormField field) {
    Filter inDefinition = baseFilter(def, form);
    try {
      ldap(def).modifyValues(dn, changes, keeping == null ? inDefinition : Filter.createANDFilter(inDefinition, keeping));
    } catch (DirectoryException e) {
      if (e.code() != DirectoryException.Code.CHANGED || keeping == null) throw e;
      Set<String> removing = valueKeys(toRemove, dnValued);
      List<String> left = loadEntry(def, form, dn).values(attr).stream().filter(v -> !removing.contains(valueKey(v, dnValued))).toList();
      if (left.isEmpty()) {
        throw ApiException.badRequest("Some fields are invalid", Map.of(attr.toLowerCase(Locale.ROOT), field.label() + " must keep at least one value: "
            + "someone else removed the others meanwhile"));
      }
      Filter now = oneOf(schema.mergedIndex(def.directory()), attr, left);
      ldap(def).modifyValues(dn, changes, now == null ? inDefinition : Filter.createANDFilter(inDefinition, now));
    }
  }

  public void remove(SessionUser user, DirectoryDefinition def, String dn) {
    remove(user, def, dn, null);
  }

  /**
   * As above, for a delete the caller has already authorized ({@code reason} non-null: the owner of
   * an organizational unit deleting a group in it): the user's write access to the definition isn't
   * required, the rest applies, and the audit event says why ({@code details.via}).
   */
  public void remove(SessionUser user, DirectoryDefinition def, String dn, String reason) {
    AuditLog.Draft event = audit.event("entry.delete").by(user).definition(def.id()).directory(directoryId(def)).target("entry", dn, null);
    if (reason != null) event.detail("via", reason);
    audited("delete", event, () -> {
      if (reason == null) require(user, def, AccessLevel.WRITE);
      else if (def.readOnly()) throw ApiException.forbidden("This directory is read only");
      FormDefinition form = form(def);
      DirectoryEntry current = loadEverything(def, form, dn);
      // Everything the entry held, on its form or not (secrets redacted), so a mistaken delete can
      // be put back by hand. The webhook's entry.changed names the same attributes.
      List<AuditEvent.Change> held = current.attributes().entrySet().stream().map(e -> change(e.getKey(), e.getValue(), List.of())).toList();
      String name = title(def, current);
      event.target("entry", current.dn(), name).changes(held);
      audit.requireWritable();
      ldap(def).delete(current.dn());
      event.alongside(changed(user, EntryChanged.DELETE, def, form, current.dn(), null, name, held, false)).success();
      return null;
    });
  }

  // ---------------------------------------------------------------------------
  // Audit
  // ---------------------------------------------------------------------------

  /**
   * Run a write, recording it as denied when the portal refuses it and failed when the
   * directory does (or the audit log can't be written). The operation records its own success.
   * Input that fails validation (400) or names an entry outside the directory (404) is not
   * recorded: nothing was attempted. Counted in {@code ens_dsp_entry_writes_total{operation,outcome}}.
   */
  private <T> T audited(String operation, AuditLog.Draft event, Supplier<T> write) {
    try {
      T result = write.get();
      count(operation, "success");
      return result;
    } catch (ApiException e) {
      if (e.status() == HttpStatus.FORBIDDEN) {
        event.denied(e.getMessage());
        count(operation, "denied");
      }
      throw e;
    } catch (DirectoryException e) {
      // No answer from the directory and nothing to read the outcome from: the event says so, since
      // "failure" alone would read as "not made" (P2-ENT-01).
      if (e.unconfirmed()) event.detail("outcome", "unconfirmed");
      event.failed(e.getMessage());
      count(operation, "failure");
      throw e;
    } catch (AuditUnavailableException e) {
      count(operation, "failure");
      throw e;
    }
  }

  /**
   * Tells listeners (webhooks) about a change, run with its audit event's storage
   * ({@link AuditLog.Draft#alongside}): with the shared database inside the event's transaction, so
   * the webhook outbox rows commit with the audit event or not at all. A listener's failure never
   * fails the change.
   */
  private Runnable changed(SessionUser user, String operation, DirectoryDefinition def, FormDefinition form, String dn, String previousDn,
      String name, List<AuditEvent.Change> changes, boolean self) {
    String apiClient = null;
    if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a
        && a.getRequest().getAttribute(AuditLog.API_CLIENT) instanceof AuditLog.ApiClient c) {
      apiClient = c.id();
    }
    EntryChanged change = new EntryChanged(operation, def.id(), form.id(), dn, previousDn, name, List.copyOf(changes), self,
        EntryChanged.Actor.of(user, apiClient), directoryId(def));
    return () -> {
      try {
        events.publishEvent(change);
      } catch (RuntimeException e) {
        org.slf4j.LoggerFactory.getLogger(EntryService.class).error("Could not pass on the change of {}: {}",
            com.winllc.dsp.util.LogSafe.of(dn), com.winllc.dsp.util.LogSafe.of(e.getMessage()));
      }
    };
  }

  private void count(String operation, String outcome) {
    Counter.builder("ens.dsp.entry.writes").description("Directory entry writes through the portal")
        .tag("operation", operation).tag("outcome", outcome).register(meters).increment();
  }

  private static AuditEvent.Change change(String attribute, List<String> before, List<String> after) {
    return new AuditEvent.Change(attribute, redact(attribute, before), redact(attribute, after));
  }

  private static List<String> redact(String attribute, List<String> values) {
    return values.isEmpty() || !(isHidden(attribute) || AuditDetails.isSecret(attribute)) ? List.copyOf(values) : List.of(REDACTED);
  }

  private static String title(DirectoryDefinition def, DirectoryEntry entry) {
    String t = entry.first(def.titleAttribute());
    return t != null ? t : Dns.rdnValue(entry.dn());
  }

  // ---------------------------------------------------------------------------
  // Self service
  // ---------------------------------------------------------------------------

  private List<String> userAttributeValues(SessionUser user, String attribute) {
    if ("dn".equalsIgnoreCase(attribute)) return List.of(user.dn());
    DirectoryEntry entry = directories.forUser(user).ldap().get(user.dn(), List.of(attribute));
    return entry == null ? List.of() : entry.values(attribute);
  }

  /**
   * Entries in a definition that represent the given user. Matching by an attribute is refused
   * while users can edit either side of it in self service, or people with a write grant on another
   * definition can change it on other people's entries ({@link SelfMatchCheck}), and, unless it
   * matches by the user's DN (entries that name the user, such as their devices), must find exactly
   * one entry: several mean the value doesn't identify the user.
   */
  public List<DirectoryEntry> findSelf(SessionUser user, DirectoryDefinition def, FormDefinition form) {
    return findSelf(user, def, form, attribute -> userAttributeValues(user, attribute));
  }

  /** As above, with the user's own values of an attribute from {@code ownValues}. */
  private List<DirectoryEntry> findSelf(SessionUser user, DirectoryDefinition def, FormDefinition form,
      java.util.function.Function<String, List<String>> ownValues) {
    SelfMatch match = def.selfMatch();
    if (match == null || match instanceof SelfMatch.None) return List.of();
    // A user's own entries are in the directory they signed in to: a definition of another directory
    // never holds them, whatever its entries' DNs or attribute values.
    if (!directories.same(def.directory(), user.directory())) return List.of();
    if (match instanceof SelfMatch.Dn) {
      if (Dns.depthBelow(user.dn(), def.baseDn()) < 1) return List.of();
      try {
        return List.of(loadEntry(def, form, user.dn()));
      } catch (ApiException e) {
        if (e.status() == HttpStatus.NOT_FOUND) return List.of();
        throw e;
      }
    }
    SelfMatch.Attribute am = (SelfMatch.Attribute) match;
    com.winllc.dsp.store.StoreData config = store.snapshot();
    String problem = SelfMatchCheck.problem(def, config.definitions, config.forms, schema.mergedIndex(def.directory()),
        selfMatchWriters.of(config));
    if (problem != null) {
      throw ApiException.forbidden("Self service is turned off for \"" + def.name() + "\": " + problem + ". Ask an administrator.");
    }
    boolean byDn = "dn".equalsIgnoreCase(am.userAttribute());
    // A user who can change the attribute on their own entry by an ordinary write grant elsewhere
    // could set it to a colleague's value and be matched to the colleague's entry here. Unless they
    // may write this directory anyway, self service by that attribute is refused for them.
    if (!byDn && !access(user, def).atLeast(AccessLevel.WRITE)) {
      DirectoryDefinition via = ownAttributeWritableVia(user, am.userAttribute(), def, config);
      if (via != null) {
        throw ApiException.forbidden("Self service in \"" + def.name() + "\" finds your entry by \"" + am.userAttribute()
            + "\", which you can change on your own entry in \"" + via.name() + "\", so it is not available to you. Ask an"
            + " administrator to match by an attribute users can't change, such as the DN or entryUUID.");
      }
    }
    List<String> values = ownValues.apply(am.userAttribute());
    if (values.isEmpty()) return List.of();
    Filter filter = Filter.createANDFilter(
        baseFilter(def, form),
        Filter.createORFilter(values.stream().limit(20).map(v -> Filter.createEqualityFilter(am.entryAttribute(), v)).toList()));
    List<DirectoryEntry> found = ldap(def).search(def.baseDn(), scope(def.scope()), filter, byDn ? 50 : 2, returnAttributes(def, form))
        .entries().stream()
        .filter(e -> !Dns.equal(e.dn(), def.baseDn()))
        .map(EntryService::sanitize)
        .toList();
    if (!byDn && found.size() > 1) {
      throw ApiException.forbidden("Your account matches more than one entry in \"" + def.name() + "\" (by " + am.userAttribute()
          + "), so none is treated as yours. Ask an administrator.");
    }
    return found;
  }

  /**
   * A definition other than {@code matching} where {@code user} may write their own entry (a write
   * grant, their entry within its base, scope and filter) and its form lets them change
   * {@code attribute}; null when there is none. Self service itself is {@link SelfMatchCheck}'s.
   * Should the directory not answer whether the entry is in it, it is taken to be.
   */
  private DirectoryDefinition ownAttributeWritableVia(SessionUser user, String attribute, DirectoryDefinition matching,
      com.winllc.dsp.store.StoreData config) {
    for (DirectoryDefinition d : config.definitions) {
      if (d.id().equals(matching.id()) || d.readOnly() || !directories.same(d.directory(), user.directory())) continue;
      int depth = Dns.depthBelow(user.dn(), d.baseDn());
      if (depth < 1 || ("one".equals(d.scope()) && depth != 1)) continue;
      FormDefinition form = config.forms.stream().filter(f -> f.id().equals(d.formId())).findFirst().orElse(null);
      if (form == null) continue;
      SchemaIndex index = schema.mergedIndex(d.directory());
      String wanted = index.primaryAttributeName(attribute);
      boolean editable = form.fields().stream()
          .anyMatch(f -> FormValidator.isWritable(form, f, FormValidator.Mode.UPDATE) && index.primaryAttributeName(f.attribute()).equalsIgnoreCase(wanted));
      if (!editable || !access(user, d).atLeast(AccessLevel.WRITE)) continue;
      try {
        if (ldap(d).search(user.dn(), SearchScope.BASE, baseFilter(d, form), 1, List.of("1.1")).entries().isEmpty()) continue;
      } catch (RuntimeException e) {
        org.slf4j.LoggerFactory.getLogger(EntryService.class).debug("Could not tell whether {} is in \"{}\": taken to be",
            com.winllc.dsp.util.LogSafe.of(user.dn()), com.winllc.dsp.util.LogSafe.of(d.name()));
      }
      return d;
    }
    return null;
  }

  private void assertSelf(SessionUser user, DirectoryDefinition def, FormDefinition form, String dn) {
    if (findSelf(user, def, form).stream().noneMatch(e -> Dns.equal(e.dn(), dn))) {
      throw ApiException.forbidden("You can only edit your own entry");
    }
  }

  public List<SelfEntryResult> selfOverview(SessionUser user) {
    List<SelfEntryResult> results = new ArrayList<>();
    OwnValues own = new OwnValues(user, store.snapshot().definitions);
    for (DirectoryDefinition def : store.snapshot().definitions) {
      if (def.selfMatch() == null || def.selfMatch() instanceof SelfMatch.None) continue;
      // Only the user's own directory holds their entries (and only while it is enabled).
      if (!directories.same(def.directory(), user.directory()) || !directories.available(def.directory())) continue;
      FormDefinition form = store.snapshot().forms.stream().filter(f -> f.id().equals(def.formId())).findFirst().orElse(null);
      if (form == null) continue;
      List<String> editable = def.readOnly() ? List.of()
          : form.fields().stream().filter(f -> f.selfEditable() && !f.readOnly()).map(FormField::attribute).toList();
      DefinitionSummary summary = summarize(user, def);
      try {
        results.add(new SelfEntryResult(summary, form, findSelf(user, def, form, own).stream().map(e -> shown(form, versioned(e))).toList(), editable, null));
      } catch (RuntimeException e) {
        results.add(new SelfEntryResult(summary, form, List.of(), editable, e.getMessage()));
      }
    }
    return results;
  }

  /**
   * ENT-17: the user's own values of the attributes self service matches by, for one overview. The
   * user's entry was read once per definition matched by an attribute; it is now read once, with
   * every such attribute, the first time one is needed. A failed read isn't kept: the next
   * definition tries again, and reports its own error as before.
   */
  private final class OwnValues implements java.util.function.Function<String, List<String>> {
    private final SessionUser user;
    private final List<String> attributes;
    private DirectoryEntry entry;
    private boolean read;

    OwnValues(SessionUser user, List<DirectoryDefinition> definitions) {
      this.user = user;
      java.util.Set<String> seen = new java.util.HashSet<>();
      List<String> wanted = new ArrayList<>();
      for (DirectoryDefinition d : definitions) {
        if (d.selfMatch() instanceof SelfMatch.Attribute am && !"dn".equalsIgnoreCase(am.userAttribute())
            && seen.add(am.userAttribute().toLowerCase(Locale.ROOT))) {
          wanted.add(am.userAttribute());
        }
      }
      this.attributes = wanted;
    }

    @Override
    public List<String> apply(String attribute) {
      if ("dn".equalsIgnoreCase(attribute) || attributes.stream().noneMatch(attribute::equalsIgnoreCase)) {
        return userAttributeValues(user, attribute);
      }
      if (!read) {
        entry = directories.forUser(user).ldap().get(user.dn(), attributes);
        read = true;
      }
      return entry == null ? List.of() : entry.values(attribute);
    }
  }

  /** Validate a definition's DN-related fields (used by the admin API). */
  public static void assertDefinitionShape(String baseDn, String scopeValue, List<String> containers) {
    for (String c : containers) {
      if (!Dns.isValid(c)) throw ApiException.badRequest("Container \"" + c + "\" is not a valid DN", Map.of("createContainers", "Invalid DN"));
      if (!Dns.isUnder(c, baseDn, false)) {
        throw ApiException.badRequest("Container \"" + c + "\" is outside the base DN", Map.of("createContainers", "Must be within the base DN"));
      }
      if ("one".equals(scopeValue) && !Dns.equal(c, baseDn)) {
        throw ApiException.badRequest("With one-level scope, entries can only be created directly under the base DN",
            Map.of("createContainers", "Must equal the base DN"));
      }
    }
  }
}
