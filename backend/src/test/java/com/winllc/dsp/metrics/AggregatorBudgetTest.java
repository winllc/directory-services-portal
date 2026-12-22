package com.winllc.dsp.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.winllc.dsp.model.DirectoryEntry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * P2-JOB-01, P2-JOB-02: what a chart keeps while it reads entries is bounded per entry, per chart
 * and per scan, and charts that differ only in how the result is cut share what they keep.
 */
class AggregatorBudgetTest {
  static MetricWidget split(Integer limit, Boolean includeMissing, String sort) {
    return new MetricWidget("w", "W", null, "def", null, "distribution", "a", null, null, "b", null, null, limit, includeMissing, sort, null, null,
        null, null, "table", null);
  }

  static Aggregator.Distribution distribution(MetricWidget w, MemoryBudget budget) {
    return new Aggregator.Distribution(w, AggregatorTest.VALUES, ValueTransform.of("none", null),
        w.splitBy() == null ? null : ValueTransform.of("none", null), Map.of(), Map.of(), budget);
  }

  static List<String> numbered(String prefix, int n) {
    List<String> out = new ArrayList<>(n);
    for (int i = 0; i < n; i++) out.add(prefix + i);
    return out;
  }

  static long sum(MetricResult r) {
    return r.matrix().stream().flatMap(List::stream).mapToLong(Long::longValue).sum();
  }

  /**
   * P2-JOB-01: a group's 5,000 members split by its 5,000 members were 25 million cells (1.5 GB) in
   * one step. They are counted in time and memory linear in the entry's values, and the chart says so.
   */
  @Test
  void oneEntryWithManyValuesOfBothAttributesIsCountedWithoutACellPerCombination() {
    MemoryBudget budget = new MemoryBudget(64L << 20);
    MetricWidget w = new MetricWidget("w", "W", null, "def", null, "distribution", "member", null, null, "member", null, null, 10, null, null,
        null, null, null, null, "table", null);
    Aggregator.Distribution d = distribution(w, budget);
    List<String> members = numbered("uid=person", 5_000);
    long start = System.nanoTime();
    d.accept(AggregatorTest.entry(1, Map.of("member", members)));
    d.accept(AggregatorTest.entry(2, Map.of("member", List.of("uid=person1", "uid=person2"))));
    long millis = (System.nanoTime() - start) / 1_000_000;

    // 5,000 values and 5,000 split values kept apart, 5,000 rows with one "Other" cell each, and the small entry's 4 cells.
    assertThat(budget.used()).isLessThan(8L << 20);
    assertThat(millis).as("linear in the entry's values").isLessThan(5_000);
    MetricResult r = d.finish(false);
    assertThat(r.total()).isEqualTo(2);
    assertThat(r.distinctValues()).isEqualTo(5_000);
    // Every combination is still counted once: 25 million of the large entry and 4 of the small one.
    assertThat(sum(r)).isEqualTo(5_000L * 5_000L + 4);
    assertThat(r.series()).anySatisfy(s -> assertThat(s.other()).isTrue());
    assertThat(r.warnings()).anySatisfy(x -> assertThat(x).contains("1 entry has more than " + Aggregator.MAX_ENTRY_CELLS + " combinations"));
    // The small entry's combinations are kept apart: person1 and person2 are the two largest rows (2 entries each).
    assertThat(r.rows().get(0).value()).isEqualTo(2.0);
    assertThat(r.rows().get(1).value()).isEqualTo(2.0);
  }

  /** P2-JOB-01: one entry can't add more distinct values than a breakdown keeps apart. */
  @Test
  void oneEntryCannotPassTheLimitOfDistinctValues() {
    MemoryBudget budget = new MemoryBudget(64L << 20);
    MetricWidget w = new MetricWidget("w", "W", null, "def", null, "distribution", "a", null, null, null, null, null, 10, null, null,
        null, null, null, null, "table", null);
    Aggregator.Distribution d = distribution(w, budget);
    d.accept(AggregatorTest.entry(1, Map.of("a", numbered("v", Aggregator.MAX_DISTINCT + 10_000))));
    MetricResult r = d.finish(false);
    assertThat(r.distinctValues()).isEqualTo(Aggregator.MAX_DISTINCT);
    assertThat(r.warnings()).anySatisfy(x -> assertThat(x).contains("More than " + Aggregator.MAX_DISTINCT + " distinct values"));
    assertThat(budget.used()).isLessThan((long) Aggregator.MAX_DISTINCT * (MemoryBudget.KEY_BYTES + 16));
  }

  /**
   * P2-JOB-01: many entries with few values each keep at most {@link Aggregator#MAX_CELLS}
   * combinations apart; the rest are counted in their row's "Other" column, so every row still
   * adds up to its entries.
   */
  @Test
  void combinationsPastTheCellLimitAreCountedUnderOther() {
    MemoryBudget budget = new MemoryBudget(256L << 20);
    Aggregator.Distribution d = distribution(split(100, null, "label"), budget);
    int rows = 600;
    int columns = 500; // 300,000 combinations
    Map<String, Long> perRow = new TreeMap<>();
    int n = 0;
    for (int i = 0; i < rows; i++) {
      for (int j = 0; j < columns; j++) {
        d.accept(AggregatorTest.entry(n++, Map.of("a", List.of(String.format("v%03d", i)), "b", List.of("s" + j))));
        perRow.merge(String.format("v%03d", i), 1L, Long::sum);
      }
    }
    MetricResult r = d.finish(false);
    assertThat(sum(r)).isEqualTo((long) rows * columns);
    assertThat(r.warnings()).anySatisfy(x -> assertThat(x).contains("More than " + Aggregator.MAX_CELLS + " combinations"));
    // The cells kept, the rows' "Other" cells, the rows and the distinct values: nothing per combination past the limit.
    long bound = (long) Aggregator.MAX_CELLS * (MemoryBudget.CELL_BYTES + 8) + (long) rows * (MemoryBudget.ROW_BYTES + MemoryBudget.CELL_BYTES)
        + (long) (rows + columns) * (MemoryBudget.KEY_BYTES + 16);
    assertThat(budget.used()).isLessThanOrEqualTo(bound);
    for (int i = 0; i < r.rows().size(); i++) {
      MetricResult.Row row = r.rows().get(i);
      if (row.other() != null) continue;
      assertThat(r.matrix().get(i).stream().mapToLong(Long::longValue).sum()).as(row.key()).isEqualTo(perRow.get(row.key()));
    }
  }

  /** P2-JOB-02: a chart that would pass the scan's memory fails with a message, and gives back what it held. */
  @Test
  void aChartPastTheScansMemoryFailsAndGivesItBack() {
    MemoryBudget budget = new MemoryBudget(1L << 20);
    Aggregator.Distribution big = distribution(split(10, null, null), budget);
    Aggregator.Timeline small = new Aggregator.Timeline(AggregatorTest.widget("timeline", "d", null, null, "day", null, null), AggregatorTest.VALUES, budget);
    small.accept(AggregatorTest.entry(0, Map.of("d", List.of("20240102030405Z"))));
    long before = budget.used();
    assertThat(before).isEqualTo(MemoryBudget.PERIOD_BYTES);
    assertThatThrownBy(() -> {
      for (int i = 0; i < 100_000; i++) big.accept(AggregatorTest.entry(i, Map.of("a", List.of("value-" + i), "b", List.of("split-" + i))));
    }).isInstanceOf(MemoryBudget.Exceeded.class).hasMessageContaining("more distinct values than one request may keep");
    assertThat(budget.used()).isLessThanOrEqualTo(budget.limit());
    big.discard();
    assertThat(budget.used()).isEqualTo(before);
    // The other chart of the scan carries on.
    small.accept(AggregatorTest.entry(1, Map.of("d", List.of("20240103030405Z"))));
    assertThat(small.finish(false).rows()).hasSize(2);
  }

  /** P2-JOB-02: a numeric chart pays for its values too. */
  @Test
  void aNumericChartPaysForItsValues() {
    MemoryBudget budget = new MemoryBudget(64 << 10);
    Aggregator.Numeric a = new Aggregator.Numeric(AggregatorTest.widget("numeric", "n", null, null, null, null, null), AggregatorTest.VALUES, budget);
    assertThatThrownBy(() -> {
      for (int i = 0; i < 100_000; i++) a.accept(AggregatorTest.entry(i, Map.of("n", List.of("1", "2", "3"))));
    }).isInstanceOf(MemoryBudget.Exceeded.class);
  }

  /** With 1,152 MB of heap and four chart threads, the four scans together may keep a quarter of the heap. */
  @Test
  void theDefaultLimitIsAShareOfTheHeap() {
    assertThat(MemoryBudget.defaultLimit(1152L << 20, 4)).isEqualTo(72L << 20);
    assertThat(MemoryBudget.defaultLimit(1152L << 20, 8)).isEqualTo(36L << 20);
    assertThat(MemoryBudget.defaultLimit(128L << 20, 4)).isEqualTo(MemoryBudget.MIN_BYTES);
  }

  /**
   * P2-JOB-02: one accumulation answers every way of cutting it. Each variant ({@code limit},
   * {@code sort}, {@code includeMissing}) gives what counting the entries for that variant alone
   * gives, including a chart that leaves out the entries without a value.
   */
  @Test
  void oneAccumulationAnswersEveryWayOfCuttingIt() {
    Random random = new Random(7);
    for (int round = 0; round < 10; round++) {
      MetricWidget base = split(10, null, null);
      Aggregator.Distribution shared = distribution(base, MemoryBudget.unlimited());
      List<Map<String, List<String>>> entries = new ArrayList<>();
      for (int i = 0; i < 1_500; i++) {
        Map<String, List<String>> attrs = new HashMap<>();
        if (random.nextInt(5) != 0) attrs.put("a", random.nextInt(8) == 0 ? List.of("v" + random.nextInt(40), "v" + random.nextInt(40)) : List.of("v" + random.nextInt(40)));
        if (random.nextInt(6) != 0) attrs.put("b", random.nextInt(9) == 0 ? List.of("s" + random.nextInt(12), "s" + random.nextInt(12)) : List.of("s" + random.nextInt(12)));
        // Some split values occur only on entries without a value of "a".
        if (!attrs.containsKey("a") && random.nextInt(4) == 0) attrs.put("b", List.of("only-missing-" + random.nextInt(3)));
        entries.add(attrs);
        shared.accept(AggregatorTest.entry(i, attrs));
      }
      for (Boolean includeMissing : new Boolean[] {null, true, false}) {
        for (String sort : new String[] {null, "label", "count"}) {
          for (int limit : new int[] {1, 5, 10, 39, 40, 100}) {
            MetricWidget variant = split(limit, includeMissing, sort);
            assertThat(variant.aggregationKey()).isEqualTo(base.aggregationKey());
            MetricResult r = shared.finish(variant, false);
            // What the entries give for this variant alone: an entry without a value is left out entirely when includeMissing is false.
            boolean missingIn = !Boolean.FALSE.equals(includeMissing);
            Map<String, Long> rowCounts = new HashMap<>();
            Map<String, Long> columnPairs = new HashMap<>();
            long pairs = 0;
            long without = 0;
            for (Map<String, List<String>> e : entries) {
              List<String> a = e.containsKey("a") ? e.get("a").stream().distinct().toList() : List.of();
              List<String> b = e.containsKey("b") ? e.get("b").stream().distinct().toList() : List.of("missing");
              if (a.isEmpty()) {
                without++;
                if (!missingIn) continue;
                a = List.of("missing");
              }
              for (String k : a) rowCounts.merge(k, 1L, Long::sum);
              for (String s : b) columnPairs.merge(s, (long) a.size(), Long::sum);
              pairs += (long) a.size() * b.size();
            }
            String as = "includeMissing=" + includeMissing + " sort=" + sort + " limit=" + limit;
            assertThat(sum(r)).as(as).isEqualTo(pairs);
            long shownRows = 0;
            for (MetricResult.Row row : r.rows()) {
              shownRows += (long) row.value();
              if (row.other() == null) assertThat((long) row.value()).as(as + " " + row.key()).isEqualTo(rowCounts.get(row.key()));
            }
            assertThat(shownRows).as(as).isEqualTo(rowCounts.values().stream().mapToLong(Long::longValue).sum());
            assertThat(r.rows().stream().anyMatch(x -> x.missing() != null)).as(as).isEqualTo(missingIn && without > 0);
            // Each series shown by name adds up to its pairs; a split value seen only on left-out entries isn't a series.
            for (int j = 0; j < r.series().size(); j++) {
              MetricResult.Series s = r.series().get(j);
              if (s.other() != null) continue;
              int column = j;
              assertThat(r.matrix().stream().mapToLong(line -> line.get(column)).sum()).as(as + " " + s.key()).isEqualTo(columnPairs.get(s.key()));
            }
            if (missingIn) assertThat(r.warnings()).as(as).isNull();
            else if (without > 0) assertThat(r.warnings()).as(as).containsExactly(without + " entries have no value and are not shown");
            // Asking again gives the same: finishing changes nothing.
            MetricResult again = shared.finish(variant, false);
            assertThat(again.rows()).isEqualTo(r.rows());
            assertThat(again.matrix()).isEqualTo(r.matrix());
            assertThat(again.warnings()).isEqualTo(r.warnings());
          }
        }
      }
    }
  }

  /** What a scan accumulates doesn't depend on how the result is cut, and does on everything else. */
  @Test
  void theAggregationKeyLeavesOutOnlyHowTheResultIsCut() {
    MetricWidget a = new MetricWidget("one", "One", "d", "def", " (cn=a*) ", "distribution", "mail", "regex", "@(.*)$", "title", null, null, 5, true, "count",
        "day", true, "values", 7, "bar", "half");
    MetricWidget b = new MetricWidget("two", "Two", null, "def", "(cn=a*)", "distribution", "mail", "regex", "@(.*)$", "title", "none", null, 50, false, "label",
        null, null, null, null, "table", null);
    assertThat(a.aggregationKey()).isEqualTo(b.aggregationKey());
    assertThat(a.computeKey()).isNotEqualTo(b.computeKey());
    java.util.function.Function<java.util.function.UnaryOperator<MetricWidget>, MetricWidget> key = change -> change.apply(b).aggregationKey();
    assertThat(key.apply(w -> new MetricWidget(w.id(), w.title(), null, "other", w.filter(), w.kind(), w.attribute(), w.transform(), w.transformArg(), w.splitBy(),
        w.splitTransform(), null, null, null, null, null, null, null, null, "table", null))).isNotEqualTo(b.aggregationKey());
    assertThat(key.apply(w -> new MetricWidget(w.id(), w.title(), null, w.definitionId(), "(cn=b*)", w.kind(), w.attribute(), w.transform(), w.transformArg(),
        w.splitBy(), w.splitTransform(), null, null, null, null, null, null, null, null, "table", null))).isNotEqualTo(b.aggregationKey());
    assertThat(key.apply(w -> new MetricWidget(w.id(), w.title(), null, w.definitionId(), w.filter(), w.kind(), "cn", w.transform(), w.transformArg(),
        w.splitBy(), w.splitTransform(), null, null, null, null, null, null, null, null, "table", null))).isNotEqualTo(b.aggregationKey());
    assertThat(key.apply(w -> new MetricWidget(w.id(), w.title(), null, w.definitionId(), w.filter(), w.kind(), w.attribute(), w.transform(), "@(.+)$",
        w.splitBy(), w.splitTransform(), null, null, null, null, null, null, null, null, "table", null))).isNotEqualTo(b.aggregationKey());
    assertThat(key.apply(w -> new MetricWidget(w.id(), w.title(), null, w.definitionId(), w.filter(), w.kind(), w.attribute(), w.transform(), w.transformArg(),
        "ou", w.splitTransform(), null, null, null, null, null, null, null, null, "table", null))).isNotEqualTo(b.aggregationKey());
    assertThat(key.apply(w -> new MetricWidget(w.id(), w.title(), null, w.definitionId(), w.filter(), w.kind(), w.attribute(), w.transform(), w.transformArg(),
        w.splitBy(), "lowercase", null, null, null, null, null, null, null, null, "table", null))).isNotEqualTo(b.aggregationKey());
    // A timeline's period and a numeric chart's measure are accumulated differently; its bins and its running total aren't.
    MetricWidget month = AggregatorTest.widget("timeline", "d", null, 12, "month", true, null);
    assertThat(month.aggregationKey()).isEqualTo(AggregatorTest.widget("timeline", "d", null, 100, "month", false, null).aggregationKey());
    assertThat(month.aggregationKey()).isNotEqualTo(AggregatorTest.widget("timeline", "d", null, 12, "year", true, null).aggregationKey());
    assertThat(AggregatorTest.widget("numeric", "n", null, null, null, null, 5).aggregationKey())
        .isEqualTo(AggregatorTest.widget("numeric", "n", null, null, null, null, 20).aggregationKey());
  }
}
