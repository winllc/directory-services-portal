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
      long headSeq, Long oldestSeq, String oldestTime, boolean totalExact, Long continueBefore, boolean renamesIncomplete) {}

  /** With an estimated total, matches are counted up to this many pages past the one asked for. */
  static final int PAGES_AHEAD = 10;
  /** A search (a page, an export, an entry's history) stops reading after this long, saying so. */
  static final java.time.Duration TIME_BUDGET = java.time.Duration.ofSeconds(20);
  /** Searches running at once on this instance; another waits {@link #BUSY_WAIT} for its turn, then gets 429. */
  static final int CONCURRENT = 2;
  static final java.time.Duration BUSY_WAIT = java.time.Duration.ofSeconds(5);

  /**
   * {@code truncated}: the search stopped at its budget before the oldest event, so older matches
   * may be missing. {@code renamesIncomplete}: not every recorded rename was known, so events under
   * an earlier or later name of the target may be missing.
   */
  public record Matches(List<AuditStore.Stored> events, boolean truncated, boolean limited, boolean renamesIncomplete) {}

  private final AuditLog audit;
  private final AuditProperties props;
  private final JsonMapper mapper;
  private final java.util.concurrent.Semaphore running = new java.util.concurrent.Semaphore(CONCURRENT, true);
  private final AuditRenames renames = new AuditRenames();
  /**
   * The newest page search of each scope (one browser tab's audit page): an older search of the
   * same scope stops reading and gives its place up (P2-FEP-04). Entries last as long as their search.
   */
  private final java.util.concurrent.ConcurrentHashMap<String, Object> newest = new java.util.concurrent.ConcurrentHashMap<>();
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
    return page(query, page, pageSize, exactTotal, null);
  }

  /**
   * As {@link #page(Query, int, int, boolean)}, reading only the events below {@code beforeSeq}
   * (P2-AUD-02). A page that was cut by the budget names the seq to continue from in
   * {@code continueBefore}; asking again with it as {@code beforeSeq} (and page 1) searches the
   * next stretch of history, so events however old can be reached.
   */
  public Page page(Query query, int page, int pageSize, boolean exactTotal, Long beforeSeq) {
    return page(query, page, pageSize, exactTotal, beforeSeq, (String) null);
  }

  /**
   * As above, for a page that searches as its filters change: a newer search with the same
   * {@code scope} (not null) replaces this one, which then stops reading, gives up its place among
   * the {@value #CONCURRENT} and ends with 409 "superseded" (P2-FEP-04). Each change of a filter
   * used to start a search that ran to its end, up to {@link #TIME_BUDGET}, whether or not anyone
   * still waited for it: two of them took both places, and the search the person wanted got 429.
   */
  public Page page(Query query, int page, int pageSize, boolean exactTotal, Long beforeSeq, String scope) {
    // Nothing replaces a search without a scope: it waits for its place in one go (null).
    if (scope == null) return pageUnless(null, query, page, pageSize, exactTotal, beforeSeq);
    Object mine = new Object();
    newest.put(scope, mine);
    try {
      return pageUnless(() -> newest.get(scope) != mine, query, page, pageSize, exactTotal, beforeSeq);
    } finally {
      newest.remove(scope, mine);
    }
  }

  private static com.winllc.dsp.web.ApiException superseded() {
    return new com.winllc.dsp.web.ApiException(org.springframework.http.HttpStatus.CONFLICT, "A newer search replaced this one", "superseded");
  }

  private Page pageUnless(java.util.function.BooleanSupplier replaced, Query query, int page, int pageSize, boolean exactTotal, Long beforeSeq) {
    return limited(replaced, () -> {
      boolean[] renamesIncomplete = {false};
      Predicate<JsonNode> match = matcher(query, renamesIncomplete);
      long deadline = System.nanoTime() + budgetNanos;
      Predicate<String> rough = prefilter(query).and(timeFilter(query));
      long[] last = {beforeSeq == null ? Long.MAX_VALUE : beforeSeq};
      int skip = (page - 1) * pageSize;
      long enough = exactTotal ? Long.MAX_VALUE : skip + (long) pageSize * PAGES_AHEAD;
      List<JsonNode> out = new ArrayList<>();
      long[] total = {0};
      long[] scanned = {0};
      boolean[] truncated = {false};
      boolean[] counted = {true};
      int max = Math.max(props.getQueryMaxScan(), 1);
      boolean[] gaveWay = {false};
      audit.store().scanNewestFirst(monthFilter(query), last[0], s -> {
        if (++scanned[0] > max || ((scanned[0] & 255) == 0 && System.nanoTime() > deadline)) {
          truncated[0] = true;
          scanned[0]--;
          return false;
        }
        if (replaced != null && (scanned[0] & 255) == 0 && replaced.getAsBoolean()) {
          gaveWay[0] = true;
          return false;
        }
        last[0] = s.seq();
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
      if (gaveWay[0]) throw superseded();
      AuditStore.Stored first = audit.store().first();
      return new Page(out, total[0], page, pageSize, scanned[0], truncated[0], audit.store().headSeq(),
          first == null ? null : first.seq(), first == null ? null : first.time(), counted[0] && !truncated[0],
          truncated[0] && last[0] != Long.MAX_VALUE ? last[0] : null, renamesIncomplete[0]);
    });
  }

  /** Up to {@code limit} matching events, oldest first (for export). */
  public Matches matches(Query query, int limit) {
    return limited(() -> {
      boolean[] renamesIncomplete = {false};
      Predicate<JsonNode> match = matcher(query, renamesIncomplete);
      long deadline = System.nanoTime() + budgetNanos;
      Predicate<String> rough = prefilter(query).and(timeFilter(query));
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
      return new Matches(out, truncated[0], limited[0], renamesIncomplete[0]);
    });
  }

  /**
   * Runs a search when one of the {@value #CONCURRENT} places is free (waiting up to
   * {@link #BUSY_WAIT}), else answers 429: each search reads the history, and several at once
   * slowed every other audit read and the retention job.
   */
  private <T> T limited(java.util.function.Supplier<T> search) {
    return limited(null, search);
  }

  /**
   * As above; a search that is {@code replaced} while it waits for its turn stops waiting. It
   * waits in short steps to notice, taking its place in the line again at each: one that nothing
   * can replace ({@code replaced} null: exports, an entry's history, searches without a scope)
   * waits in one go and keeps its place, as before.
   */
  private <T> T limited(java.util.function.BooleanSupplier replaced, java.util.function.Supplier<T> search) {
    boolean got = false;
    try {
      long until = System.nanoTime() + busyWaitMillis * 1_000_000L;
      long left;
      while (!got && (left = until - System.nanoTime()) > 0) {
        got = running.tryAcquire(replaced == null ? left : Math.min(left, 100_000_000L), java.util.concurrent.TimeUnit.NANOSECONDS);
        if (replaced != null && replaced.getAsBoolean()) {
          if (got) running.release();
          throw superseded();
        }
      }
      if (!got) got = running.tryAcquire();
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

  /**
   * A cheap test of the stored time against {@code from} and {@code to}, before a line is parsed
   * (P2-AUD-02): the portal writes times in one fixed-width form, which sorts as text. A line whose
   * time is certainly outside fails; any other (also one with a time in another form) passes, and
   * the parsed event is still checked in full.
   */
  static Predicate<String> timeFilter(Query q) {
    String from = q.from() == null ? null : fixed(AuditLog.TIME.format(q.from()));
    String to = q.to() == null ? null : fixed(AuditLog.TIME.format(q.to()));
    if (from == null && to == null) return line -> true;
    return line -> {
      String t = fixed(AuditStore.timeOf(line));
      if (t == null) return true;
      // Both bounds are cut to the millisecond: a time below the cut `from` is before it, and a
      // time above the cut `to` is not before it; the times in between are left to the full check.
      if (from != null && t.compareTo(from) < 0) return false;
      return to == null || t.compareTo(to) <= 0;
    };
  }

  /**
   * {@code time} when it is a date and time in the fixed form {@code yyyy-MM-ddTHH:mm:ss.SSSZ},
   * else null (another form, or digits that are no date: the full check reads those its own way).
   */
  static String fixed(String time) {
    if (time == null || time.length() != 24) return null;
    for (int i = 0; i < 24; i++) {
      char c = time.charAt(i);
      char want = "0000-00-00T00:00:00.000Z".charAt(i);
      if (want == '0' ? c < '0' || c > '9' : c != want) return null;
    }
    int year = two(time, 0) * 100 + two(time, 2);
    int month = two(time, 5);
    int day = two(time, 8);
    if (month < 1 || month > 12 || day < 1 || day > java.time.YearMonth.of(year, month).lengthOfMonth()) return null;
    if (two(time, 11) > 23 || two(time, 14) > 59 || two(time, 17) > 59) return null;
    return time;
  }

  private static int two(String digits, int at) {
    return (digits.charAt(at) - '0') * 10 + digits.charAt(at + 1) - '0';
  }

  private Predicate<JsonNode> matcher(Query q, boolean[] renamesIncomplete) {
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
        AuditRenames.Names known = renames.names(audit.store(), t, System.nanoTime() + budgetNanos, this::parse);
        renamesIncomplete[0] = !known.complete();
        java.util.Set<String> names = known.names();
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
