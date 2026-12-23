package com.winllc.dsp.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.util.StaticUtils;
import com.winllc.dsp.model.DirectoryEntry;
import com.winllc.dsp.model.SchemaSnapshot;
import com.winllc.dsp.schema.SchemaIndex;
import com.winllc.dsp.service.EntryValues;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** MET-03, MET-04, MET-07, MET-08, MET-09: the aggregators' results, cost and limits. */
class AggregatorTest {
  static final EntryValues VALUES = new EntryValues(new SchemaIndex(new SchemaSnapshot(List.of(), List.of(), null, null)));

  static MetricWidget widget(String kind, String attribute, String splitBy, Integer limit, String bucket, Boolean cumulative, Integer bins) {
    return new MetricWidget("w", "W", null, "def", null, kind, attribute, null, null, splitBy, null, null, limit, null, null, bucket, cumulative,
        null, bins, "table", null);
  }

  static DirectoryEntry entry(int i, Map<String, List<String>> attributes) {
    return new DirectoryEntry("uid=e" + i + ",dc=example,dc=com", attributes);
  }

  static Aggregator.Distribution distribution(String splitBy, Integer limit) {
    MetricWidget w = widget("distribution", "a", splitBy, limit, null, null, null);
    return new Aggregator.Distribution(w, VALUES, ValueTransform.of("none", null), splitBy == null ? null : ValueTransform.of("none", null),
        Map.of(), Map.of());
  }

  /**
   * MET-03: the split matrix matches a brute-force count over the entries, with rows and series
   * folded into "Other" as the result shows them, including entries with several values or none.
   */
  @Test
  void theSplitMatrixMatchesCountingEachEntry() {
    Random random = new Random(42);
    for (int round = 0; round < 20; round++) {
      Aggregator.Distribution d = distribution("b", 1 + random.nextInt(12));
      List<Map<String, List<String>>> entries = new ArrayList<>();
      for (int i = 0; i < 2_000; i++) {
        Map<String, List<String>> attrs = new HashMap<>();
        int na = random.nextInt(10) == 0 ? 0 : 1 + (random.nextInt(8) == 0 ? 1 : 0);
        List<String> a = new ArrayList<>();
        for (int k = 0; k < na; k++) a.add("v" + random.nextInt(60));
        List<String> b = new ArrayList<>();
        int nb = random.nextInt(7) == 0 ? 0 : 1 + (random.nextInt(9) == 0 ? 1 : 0);
        for (int k = 0; k < nb; k++) b.add("s" + random.nextInt(30));
        if (!a.isEmpty()) attrs.put("a", a);
        if (!b.isEmpty()) attrs.put("b", b);
        entries.add(attrs);
        d.accept(entry(i, attrs));
      }
      MetricResult r = d.finish(false);
      Set<String> rowKeys = new HashSet<>();
      r.rows().forEach(x -> rowKeys.add(x.key()));
      Set<String> seriesKeys = new HashSet<>();
      r.series().forEach(x -> seriesKeys.add(x.key()));
      long[][] expected = new long[r.rows().size()][r.series().size()];
      for (Map<String, List<String>> attrs : entries) {
        // Each distinct value counts once, in its own row or in Other (two folded values: twice).
        List<Integer> rowsOf = new ArrayList<>();
        for (String v : new java.util.LinkedHashSet<>(attrs.getOrDefault("a", List.of("\u0000missing")))) {
          rowsOf.add(index(r.rows().stream().map(MetricResult.Row::key).toList(), v));
        }
        List<Integer> colsOf = new ArrayList<>();
        for (String v : new java.util.LinkedHashSet<>(attrs.getOrDefault("b", List.of("\u0000missing")))) {
          colsOf.add(index(r.series().stream().map(MetricResult.Series::key).toList(), v));
        }
        for (int i : rowsOf) for (int j : colsOf) expected[i][j]++;
      }
      for (int i = 0; i < expected.length; i++) {
        for (int j = 0; j < expected[i].length; j++) {
          assertThat(r.matrix().get(i).get(j)).as("round %d cell %d,%d", round, i, j).isEqualTo(expected[i][j]);
        }
      }
    }
  }

  /** The row (or series) a value is counted in: its own, (none), or Other. */
  static int index(List<String> keys, String value) {
    String key = value.startsWith("\u0000") ? value.substring(1) : value;
    int i = keys.indexOf(key);
    return i >= 0 ? i : keys.indexOf("other");
  }

  /** MET-03: 20,000 distinct values split by 20,000 others, nearly all folded into Other. */
  @Test
  void aWideSplitIsFoldedInTimeProportionalToTheCells() {
    Aggregator.Distribution d = distribution("b", 10);
    for (int i = 0; i < 20_000; i++) d.accept(entry(i, Map.of("a", List.of("a" + i), "b", List.of("b" + i))));
    long t0 = System.nanoTime();
    MetricResult r = d.finish(false);
    Duration took = Duration.ofNanos(System.nanoTime() - t0);
    System.out.printf("AggregatorTest: 20,000 x 20,000 split finished in %d ms%n", took.toMillis());
    assertThat(took).isLessThan(Duration.ofSeconds(2));
    assertThat(r.rows()).hasSize(11);
    long sum = 0;
    for (List<Long> line : r.matrix()) for (long v : line) sum += v;
    assertThat(sum).isEqualTo(20_000);
    // Other row x Other series: the entries whose value and split value are both folded.
    Set<String> rows = new HashSet<>();
    r.rows().forEach(x -> rows.add(x.key()));
    Set<String> series = new HashSet<>();
    r.series().forEach(x -> series.add(x.key()));
    long both = 0;
    for (int i = 0; i < 20_000; i++) if (!rows.contains("a" + i) && !series.contains("b" + i)) both++;
    assertThat(r.matrix().get(10).get(7)).isEqualTo(both).isGreaterThan(19_980);
  }

  /** MET-04: past the cap, new values are counted under Other, and said so. */
  @Test
  void distinctValuesPastTheCapAreCountedUnderOther() {
    Aggregator.Distribution d = distribution(null, 10);
    int n = Aggregator.MAX_DISTINCT + 5_000;
    for (int i = 0; i < n; i++) d.accept(entry(i, Map.of("a", List.of(i < 3 ? "common" : "u" + i))));
    for (int i = 0; i < 5; i++) d.accept(entry(n + i, Map.of("a", List.of("common"))));
    MetricResult r = d.finish(false);
    assertThat(r.distinctValues()).isEqualTo(Aggregator.MAX_DISTINCT);
    assertThat(r.rows().get(0).label()).isEqualTo("common");
    assertThat(r.rows().get(0).value()).isEqualTo(8);
    MetricResult.Row other = r.rows().get(r.rows().size() - 1);
    assertThat(other.other()).isTrue();
    assertThat(other.label()).endsWith("+)");
    double all = r.rows().stream().mapToDouble(MetricResult.Row::value).sum();
    assertThat(all).isEqualTo(n + 5);
    assertThat(r.warnings()).anyMatch(w -> w.contains("More than " + Aggregator.MAX_DISTINCT));
  }

  /** Below the cap nothing changes: no warning, Other counts the folded values only. */
  @Test
  void underTheCapThereIsNoOverflow() {
    Aggregator.Distribution d = distribution(null, 3);
    for (int i = 0; i < 100; i++) d.accept(entry(i, Map.of("a", List.of("v" + (i % 20)))));
    MetricResult r = d.finish(false);
    assertThat(r.warnings()).isNull();
    assertThat(r.rows()).hasSize(4);
    assertThat(r.rows().get(3).label()).isEqualTo("Other (17)");
    assertThat(r.rows().get(3).value()).isEqualTo(85);
  }

  /** MET-08: sentinel dates 8,400 years apart, by day, list the last 1,000 days only, quickly. */
  @Test
  void aTimelineFromYear1601ByDayListsOnlyWhatItShows() {
    MetricWidget w = widget("timeline", "t", null, null, "day", true, null);
    Aggregator.Timeline t = new Aggregator.Timeline(w, VALUES);
    t.accept(entry(0, Map.of("t", List.of("16010101000000Z"))));
    t.accept(entry(1, Map.of("t", List.of("99991231000000Z"))));
    t.accept(entry(2, Map.of("t", List.of("99991230000000Z"))));
    t.accept(entry(3, Map.of("t", List.of("20260101000000Z"))));
    // What the result costs is measured as memory, which does not depend on how busy the machine
    // is: a period for each of the three million days between the dates is hundreds of megabytes.
    com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
    long allocatedBefore = threads.getCurrentThreadAllocatedBytes();
    long t0 = System.nanoTime();
    MetricResult r = t.finish(false);
    Duration took = Duration.ofNanos(System.nanoTime() - t0);
    long allocated = threads.getCurrentThreadAllocatedBytes() - allocatedBefore;
    System.out.printf("AggregatorTest: 1601-9999 day timeline finished in %d ms, %d kB allocated%n", took.toMillis(), allocated >> 10);
    assertThat(allocated).as("bytes allocated for the result").isLessThan(16L << 20);
    assertThat(r.rows()).hasSize(Aggregator.MAX_TIMELINE_BUCKETS);
    assertThat(r.rows().get(r.rows().size() - 1).key()).isEqualTo("9999-12-31");
    assertThat(r.rows().get(0).key()).isEqualTo(LocalDate.of(9999, 12, 31).minusDays(999).toString());
    // Cumulative: the two early entries are counted before the first period shown.
    assertThat(r.rows().get(0).value()).isEqualTo(2);
    assertThat(r.rows().get(r.rows().size() - 1).value()).isEqualTo(4);
    assertThat(r.warnings()).contains("Only the last 1000 periods are shown");
  }

  /** The bounded timeline gives what listing every period gave, for each unit. */
  @Test
  void theTimelineMatchesListingEveryPeriod() {
    Random random = new Random(7);
    for (String unit : List.of("day", "week", "month", "quarter", "year")) {
      for (Integer limit : java.util.Arrays.asList(null, 1, 5, 40)) {
        MetricWidget w = widget("timeline", "t", null, limit, unit, true, null);
        Aggregator.Timeline t = new Aggregator.Timeline(w, VALUES);
        Map<LocalDate, Long> perPeriod = new java.util.TreeMap<>();
        ValueTransform.DateBucket b = ValueTransform.DateBucket.of(unit);
        for (int i = 0; i < 300; i++) {
          LocalDate d = LocalDate.of(2000, 1, 1).plusDays(random.nextInt(9_000));
          t.accept(entry(i, Map.of("t", List.of(d.toString()))));
          perPeriod.merge(b.start(d), 1L, Long::sum);
        }
        List<LocalDate> all = new ArrayList<>();
        LocalDate first = ((java.util.TreeMap<LocalDate, Long>) perPeriod).firstKey();
        LocalDate last = ((java.util.TreeMap<LocalDate, Long>) perPeriod).lastKey();
        for (LocalDate d = first; !d.isAfter(last); d = b.next(d)) all.add(d);
        int keep = Math.min(limit == null ? Aggregator.MAX_TIMELINE_BUCKETS : limit, Aggregator.MAX_TIMELINE_BUCKETS);
        List<LocalDate> shown = all.size() > keep ? all.subList(all.size() - keep, all.size()) : all;
        long running = 0;
        for (LocalDate d : all.subList(0, all.size() - shown.size())) running += perPeriod.getOrDefault(d, 0L);
        Map<String, Double> expected = new LinkedHashMap<>();
        for (LocalDate d : shown) {
          running += perPeriod.getOrDefault(d, 0L);
          expected.put(b.key(d), (double) running);
        }
        Map<String, Double> actual = new LinkedHashMap<>();
        t.finish(false).rows().forEach(x -> actual.put(x.key(), x.value()));
        assertThat(actual).as("%s, limit %s", unit, limit).containsExactlyEntriesOf(expected);
      }
    }
  }

  /** MET-07: values 0 and Long.MAX_VALUE (AD's accountExpires "never") make a histogram. */
  @Test
  void aNumericRangePastLongMaxMakesAHistogram() {
    MetricWidget w = widget("numeric", "n", null, null, null, null, null);
    Aggregator.Numeric a = new Aggregator.Numeric(w, VALUES);
    a.accept(entry(0, Map.of("n", List.of("0"))));
    a.accept(entry(1, Map.of("n", List.of("9223372036854775807"))));
    a.accept(entry(2, Map.of("n", List.of("9223372036854775807"))));
    MetricResult r = a.finish(false);
    assertThat(r.rows()).hasSize(10);
    assertThat(r.rows().get(0).value()).isEqualTo(1);
    assertThat(r.rows().get(9).value()).isEqualTo(2);
    // Small integer ranges still get one bar per value.
    Aggregator.Numeric small = new Aggregator.Numeric(w, VALUES);
    for (String v : List.of("1", "2", "2", "5")) small.accept(entry(0, Map.of("n", List.of(v))));
    assertThat(small.finish(false).rows()).hasSize(5);
  }

  /** MET-09: the fast path reads the same date as the full GeneralizedTime parser, or leaves the value to it. */
  @Test
  void theTimestampFastPathAgreesWithTheFullParser() throws Exception {
    List<String> samples = new ArrayList<>(List.of("20260314093000Z", "20260314235959.0Z", "20260314235959.123456Z", "20260314093000,5Z",
        "20240229120000Z", "20230229120000Z", "20261314093000Z", "20260332093000Z", "20260314243000Z", "20260314096000Z", "20260314093060Z",
        "20260314093000.Z", "20260314093000+0100", "202603140930Z", "2026031409Z", "20260314093000", "16010101000000Z", "99991231235959Z",
        "00010101000000Z", "15821004000000Z", "16000101000000Z", "20260314093000.0+0000", "2026O314093000Z"));
    Random random = new Random(3);
    for (int i = 0; i < 2_000; i++) {
      samples.add(String.format(Locale.ROOT, "%04d%02d%02d%02d%02d%02dZ", 1 + random.nextInt(9_999), random.nextInt(14), random.nextInt(33), random.nextInt(26),
          random.nextInt(62), random.nextInt(62)));
    }
    int fast = 0;
    for (String s : samples) {
      LocalDate quick = ValueTransform.generalizedUtcDate(s);
      if (quick == null) continue;
      fast++;
      LocalDate full = StaticUtils.decodeGeneralizedTime(s).toInstant().atZone(ZoneOffset.UTC).toLocalDate();
      assertThat(quick).as(s).isEqualTo(full);
    }
    assertThat(fast).isGreaterThan(500);
    assertThat(ValueTransform.parseDate("20260314093000Z")).isEqualTo(LocalDate.of(2026, 3, 14));
    assertThat(ValueTransform.parseDate("20260314093000+0100")).isEqualTo(LocalDate.of(2026, 3, 14));
    assertThat(ValueTransform.parseDate("20260314003000+0100")).isEqualTo(LocalDate.of(2026, 3, 13));
  }
}
