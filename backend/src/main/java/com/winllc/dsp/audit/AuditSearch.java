package com.winllc.dsp.audit;

import com.winllc.dsp.ldap.Dns;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Searches all retained history in the store, newest first. A search reads the files (skipping
 * months before {@code from}) and stops after {@code ens.audit.query-max-scan} lines, saying so.
 */
@Component
public class AuditSearch {
  public static final int MAX_EXPORT = 100_000;

  /**
   * Filters, all optional. {@code action} matches exactly or as a prefix ("entry" matches
   * "entry.update"); {@code actor} and {@code target} match as case-insensitive text, or a DN by DN
   * equality, and a target DN also finds the entry under its earlier and later names (renames);
   * {@code ip} matches the start of the source address; {@code q} searches the whole JSON line.
   */
  public record Query(Instant from, Instant to, String category, String action, String outcome, String severity,
      String actor, String target, String ip, String q, String definitionId) {

    public static Query none() {
      return new Query(null, null, null, null, null, null, null, null, null, null, null);
    }
  }

  /**
   * {@code total} counts the matches when {@code totalExact}; otherwise counting stopped some pages
   * past this one and {@code total} is a lower bound ({@link #page(Query, int, int, boolean)}).
   */
  public record Page(List<JsonNode> events, long total, int page, int pageSize, long scanned, boolean truncated,
      long headSeq, Long oldestSeq, String oldestTime, boolean totalExact) {}

  /** With an estimated total, matches are counted up to this many pages past the one asked for. */
  static final int PAGES_AHEAD = 10;
  /** A search (a page, an export, an entry's history) stops reading after this long, saying so. */
  static final java.time.Duration TIME_BUDGET = java.time.Duration.ofSeconds(20);
  /** Searches running at once on this instance; another waits {@link #BUSY_WAIT} for its turn, then gets 429. */
  static final int CONCURRENT = 2;
  static final java.time.Duration BUSY_WAIT = java.time.Duration.ofSeconds(5);

  public record Matches(List<AuditStore.Stored> events, boolean truncated, boolean limited) {}

  private final AuditLog audit;
  private final AuditProperties props;
  private final JsonMapper mapper;
  private final java.util.concurrent.Semaphore running = new java.util.concurrent.Semaphore(CONCURRENT, true);
  /** {@link #TIME_BUDGET} in nanoseconds; tests shorten it. */
  long budgetNanos = TIME_BUDGET.toNanos();
  /** {@link #BUSY_WAIT} in milliseconds; tests shorten it. */
  long busyWaitMillis = BUSY_WAIT.toMillis();

  public AuditSearch(AuditLog audit, AuditProperties props, JsonMapper mapper) {
    this.audit = audit;
    this.props = props;
    this.mapper = mapper;
  }

  /** A page of matches with their exact count (reads every match: its cost grows with the history). */
  public Page page(Query query, int page, int pageSize) {
    return page(query, page, pageSize, true);
  }

  /**
   * A page of matches, newest first. With {@code exactTotal} false, counting stops
   * {@value #PAGES_AHEAD} pages past this one, so the newest pages cost the same however long the
   * history is (AUD-02); {@code total} is then a lower bound and {@code totalExact} false.
   */
  public Page page(Query query, int page, int pageSize, boolean exactTotal) {
    return limited(() -> {
      long deadline = System.nanoTime() + budgetNanos;
      Predicate<JsonNode> match = matcher(query, deadline);
      Predicate<String> rough = prefilter(query);
      int skip = (page - 1) * pageSize;
      long enough = exactTotal ? Long.MAX_VALUE : skip + (long) pageSize * PAGES_AHEAD;
      List<JsonNode> out = new ArrayList<>();
      long[] total = {0};
      long[] scanned = {0};
      boolean[] truncated = {false};
      boolean[] counted = {true};
      int max = Math.max(props.getQueryMaxScan(), 1);
      audit.store().scanNewestFirst(monthFilter(query), s -> {
        if (++scanned[0] > max || ((scanned[0] & 255) == 0 && System.nanoTime() > deadline)) {
          truncated[0] = true;
          scanned[0]--;
          return false;
        }
        if (!rough.test(s.line())) return true;
        JsonNode n = parse(s.line());
        if (n == null || !match.test(n)) return true;
        total[0]++;
        if (total[0] > skip && out.size() < pageSize) out.add(n);
        if (total[0] > enough) {
          counted[0] = false;
          return false;
        }
        return true;
      });
      AuditStore.Stored first = audit.store().first();
      return new Page(out, total[0], page, pageSize, scanned[0], truncated[0], audit.store().headSeq(),
          first == null ? null : first.seq(), first == null ? null : first.time(), counted[0] && !truncated[0]);
    });
  }

  /** Up to {@code limit} matching events, oldest first (for export). */
  public Matches matches(Query query, int limit) {
    return limited(() -> {
      long deadline = System.nanoTime() + budgetNanos;
      Predicate<JsonNode> match = matcher(query, deadline);
      Predicate<String> rough = prefilter(query);
      List<AuditStore.Stored> out = new ArrayList<>();
      long[] scanned = {0};
      boolean[] truncated = {false};
      boolean[] limited = {false};
      int max = Math.max(props.getQueryMaxScan(), 1);
      audit.store().scanNewestFirst(monthFilter(query), s -> {
        if (++scanned[0] > max || ((scanned[0] & 255) == 0 && System.nanoTime() > deadline)) {
          truncated[0] = true;
          return false;
        }
        if (!rough.test(s.line())) return true;
        JsonNode n = parse(s.line());
        if (n == null || !match.test(n)) return true;
        if (out.size() >= limit) {
          limited[0] = true;
          return false;
        }
        out.add(s);
        return true;
      });
      Collections.reverse(out);
      return new Matches(out, truncated[0], limited[0]);
    });
  }

  /**
   * Runs a search when one of the {@value #CONCURRENT} places is free (waiting up to
   * {@link #BUSY_WAIT}), else answers 429: each search reads the history, and several at once
   * slowed every other audit read and the retention job.
   */
  private <T> T limited(java.util.function.Supplier<T> search) {
    boolean got;
    try {
      got = running.tryAcquire(busyWaitMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new com.winllc.dsp.web.ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "Interrupted", "interrupted");
    }
    if (!got) {
      throw new com.winllc.dsp.web.ApiException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,
          "Other audit searches are running; try again in a moment", "busy");
    }
    try {
      return search.get();
    } finally {
      running.release();
    }
  }

  /** Plain values, written as they are in a stored line (no escaping). */
  private static final java.util.regex.Pattern PLAIN = java.util.regex.Pattern.compile("[A-Za-z0-9._:-]+");

  /**
   * A cheap test on the stored line, before it is parsed: every line a filter can match passes
   * (lines are written in one compact form, AuditJson), most others don't. The parsed event is
   * still checked in full.
   */
  static Predicate<String> prefilter(Query q) {
    List<String> needles = new ArrayList<>();
    exact(needles, "category", q.category(), true);
    exact(needles, "action", q.action(), false);
    if (notBlank(q.outcome())) exact(needles, "outcome", "failed".equals(q.outcome().trim()) ? AuditEvent.FAILURE : q.outcome(), true);
    exact(needles, "severity", q.severity(), true);
    exact(needles, "definitionId", q.definitionId(), true);
    String text = lower(q.q());
    if (needles.isEmpty() && text == null) return line -> true;
    return line -> {
      for (String n : needles) if (!line.contains(n)) return false;
      return text == null || line.toLowerCase(Locale.ROOT).contains(text);
    };
  }

  private static void exact(List<String> needles, String field, String value, boolean whole) {
    if (!notBlank(value) || !PLAIN.matcher(value.trim()).matches()) return;
    needles.add("\"" + field + "\":\"" + value.trim() + (whole ? "\"" : ""));
  }

  public JsonNode parse(String line) {
    try {
      return mapper.readTree(line);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static Predicate<YearMonth> monthFilter(Query q) {
    if (q.from() == null) return null;
    YearMonth from = YearMonth.from(q.from().atZone(ZoneOffset.UTC));
    // A file holds its month's events and possibly earlier ones (never later), so files before
    // the from month can be skipped.
    return m -> m == null || !m.isBefore(from);
  }

  private Predicate<JsonNode> matcher(Query q, long deadline) {
    Predicate<JsonNode> p = n -> true;
    if (q.from() != null) p = p.and(n -> !time(n).isBefore(q.from()));
    if (q.to() != null) p = p.and(n -> time(n).isBefore(q.to()));
    if (notBlank(q.category())) p = p.and(n -> q.category().trim().equals(text(n, "category")));
    if (notBlank(q.action())) {
      String a = q.action().trim();
      p = p.and(n -> {
        String action = text(n, "action");
        return action != null && (action.equals(a) || action.startsWith(a + "."));
      });
    }
    if (notBlank(q.outcome())) {
      String o = "failed".equals(q.outcome().trim()) ? AuditEvent.FAILURE : q.outcome().trim();
      p = p.and(n -> o.equals(text(n, "outcome")));
    }
    if (notBlank(q.severity())) p = p.and(n -> q.severity().trim().equals(text(n, "severity")));
    if (notBlank(q.definitionId())) p = p.and(n -> q.definitionId().trim().equals(text(n.get("details"), "definitionId")));
    if (notBlank(q.ip())) {
      String ip = q.ip().trim();
      p = p.and(n -> {
        String v = text(n.get("source"), "ip");
        return v != null && v.startsWith(ip);
      });
    }
    if (notBlank(q.actor())) {
      String a = q.actor().trim();
      String actorKey = isDn(a) ? nameKey(a) : null;
      p = p.and(n -> {
        JsonNode actor = n.get("actor");
        String dn = text(n.get("details"), "actorDn");
        if (actorKey != null) return dn != null && actorKey.equals(nameKey(dn));
        return contains(text(actor, "id"), a) || contains(text(actor, "name"), a) || contains(dn, a);
      });
    }
    if (notBlank(q.target())) {
      String t = q.target().trim();
      if (isDn(t)) {
        java.util.Set<String> names = namesOf(t, deadline);
        p = p.and(n -> {
          String id = text(n.get("target"), "id");
          return id != null && names.contains(nameKey(id));
        });
      } else {
        p = p.and(n -> contains(text(n.get("target"), "id"), t) || contains(text(n.get("target"), "name"), t));
      }
    }
    return p;
  }

  /**
   * Every name a target has had ({@link #nameKey}s), following recorded renames
   * ({@code details.previousDn}) both ways, so an entry's history includes what happened to it under
   * earlier and later names. The renames are read within the search's budget, and followed in
   * linear time (AUD-06: each rename was compared with every name, parsing both DNs, until nothing
   * changed).
   */
  private java.util.Set<String> namesOf(String target, long deadline) {
    java.util.Map<String, List<String>> renamed = new java.util.HashMap<>();
    long[] read = {0};
    int max = Math.max(props.getQueryMaxScan(), 1);
    audit.store().scanNewestFirst(null, s -> {
      if (++read[0] > max || ((read[0] & 255) == 0 && System.nanoTime() > deadline)) return false;
      if (!s.line().contains("\"previousDn\":")) return true;
      JsonNode n = parse(s.line());
      String from = n == null ? null : text(n.get("details"), "previousDn");
      String to = n == null ? null : text(n.get("target"), "id");
      if (from != null && to != null) {
        String a = nameKey(from);
        String b = nameKey(to);
        renamed.computeIfAbsent(a, k -> new ArrayList<>()).add(b);
        renamed.computeIfAbsent(b, k -> new ArrayList<>()).add(a);
      }
      return true;
    });
    java.util.Set<String> names = new java.util.HashSet<>();
    java.util.ArrayDeque<String> next = new java.util.ArrayDeque<>(List.of(nameKey(target)));
    while (!next.isEmpty()) {
      String name = next.poll();
      if (names.add(name)) next.addAll(renamed.getOrDefault(name, List.of()));
    }
    return names;
  }

  /**
   * What makes two names the same: a DN however it is written, other text in any case (as
   * {@code sameDn} compared them).
   */
  static String nameKey(String name) {
    if (Dns.isValid(name)) return "dn:" + Dns.parse(name).toNormalizedString();
    return "text:" + name.toLowerCase(Locale.ROOT);
  }

  private static Instant time(JsonNode n) {
    try {
      return Instant.parse(text(n, "time"));
    } catch (RuntimeException e) {
      return Instant.EPOCH;
    }
  }

  private static boolean isDn(String s) {
    return s.contains("=") && Dns.isValid(s);
  }

  private static boolean contains(String value, String needle) {
    return value != null && value.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
  }

  static String text(JsonNode n, String field) {
    JsonNode v = n == null ? null : n.get(field);
    return v == null || v.isNull() ? null : v.asString();
  }

  private static String lower(String s) {
    return notBlank(s) ? s.trim().toLowerCase(Locale.ROOT) : null;
  }

  private static boolean notBlank(String s) {
    return s != null && !s.isBlank();
  }
}
