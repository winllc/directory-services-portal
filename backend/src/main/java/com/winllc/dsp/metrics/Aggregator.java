package com.winllc.dsp.metrics;

import com.winllc.dsp.metrics.MetricResult.Row;
import com.winllc.dsp.metrics.MetricResult.Series;
import com.winllc.dsp.metrics.MetricResult.Stats;
import com.winllc.dsp.model.DirectoryEntry;
import com.winllc.dsp.service.EntryValues;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Folds a stream of entries into one metric. Not thread-safe; one instance per scan.
 *
 * <p>What it accumulates depends only on the widget's {@link MetricWidget#aggregationKey()}: how
 * the result is cut ({@code limit}, {@code sort}, {@code includeMissing}, {@code cumulative},
 * {@code bins}) is applied in {@link #finish(MetricWidget, boolean)}, so charts that differ only in
 * those share one instance (P2-JOB-02). Everything it keeps is paid for from a {@link MemoryBudget}.
 */
abstract class Aggregator {
  static final String MISSING_KEY = "\u0000missing";
  static final String OTHER_KEY = "\u0000other";
  static final String MISSING_LABEL = "(none)";
  static final String OTHER_LABEL = "Other";
  /** Most series a stacked chart shows before folding the rest into "Other" (one categorical palette). */
  static final int MAX_SERIES = 8;
  static final int MAX_TIMELINE_BUCKETS = 1000;
  /**
   * Most distinct values (and split values) a distribution keeps apart (MET-04): values first seen
   * after that are counted together under "Other", so memory doesn't grow with every distinct value.
   */
  static final int MAX_DISTINCT = 20_000;
  /** Where values past {@link #MAX_DISTINCT} are counted: always folded into "Other". */
  static final String OVERFLOW_KEY = "\u0000overflow";
  /**
   * Most cells (value and split value seen together) a split breakdown keeps apart (P2-JOB-01):
   * combinations first seen after that are counted in their row's "Other" column.
   */
  static final int MAX_CELLS = 200_000;
  /**
   * Most combinations one entry may add to a split breakdown as cells of their own (P2-JOB-01): an
   * entry with more (a group's 5,000 members split by its 5,000 members is 25 million) has its
   * split counted in "Other", in time and memory linear in its values.
   */
  static final int MAX_ENTRY_CELLS = 10_000;

  protected final MetricWidget widget;
  protected final EntryValues values;
  private final MemoryBudget budget;
  private long reserved;
  protected long total;

  Aggregator(MetricWidget widget, EntryValues values) {
    this(widget, values, MemoryBudget.unlimited());
  }

  Aggregator(MetricWidget widget, EntryValues values, MemoryBudget budget) {
    this.widget = widget;
    this.values = values;
    this.budget = budget;
  }

  /** Pays for {@code bytes} more of kept state, or fails this chart with {@link MemoryBudget.Exceeded}. */
  protected final void reserve(long bytes) {
    budget.reserve(bytes);
    reserved += bytes;
  }

  /** Gives back what this aggregator paid for: it is dropped and must not be used again. */
  final void discard() {
    budget.release(reserved);
    reserved = 0;
  }

  /** Attributes the scan must return for this metric. */
  abstract Set<String> attributes();

  void accept(DirectoryEntry entry) {
    total++;
    add(entry);
  }

  abstract void add(DirectoryEntry entry);

  /** The result as this aggregator's own widget shows it. */
  final MetricResult finish(boolean truncated) {
    return finish(widget, truncated);
  }

  /**
   * The result as {@code shown} cuts it: a widget with this aggregator's {@link
   * MetricWidget#aggregationKey()}. Changes nothing here, so it can be asked for several widgets.
   */
  abstract MetricResult finish(MetricWidget shown, boolean truncated);

  protected MetricResult result(boolean truncated, List<Row> rows, List<Series> series, List<List<Long>> matrix, Integer distinct, Stats stats,
      List<String> warnings) {
    return new MetricResult(widget.kind(), total, truncated, Instant.now().toString(), rows, series, matrix, distinct, stats,
        warnings.isEmpty() ? null : List.copyOf(warnings));
  }

  protected Double share(double value) {
    return total == 0 ? 0.0 : value / total;
  }

  // ---------------------------------------------------------------------------

  static final class Count extends Aggregator {
    Count(MetricWidget widget, EntryValues values) {
      super(widget, values);
    }

    Count(MetricWidget widget, EntryValues values, MemoryBudget budget) {
      super(widget, values, budget);
    }

    @Override
    Set<String> attributes() {
      return Set.of();
    }

    @Override
    void add(DirectoryEntry entry) {}

    @Override
    MetricResult finish(MetricWidget shown, boolean truncated) {
      return result(truncated, null, null, null, null, null, List.of());
    }
  }

  // ---------------------------------------------------------------------------

  /** Entries per value of an attribute, optionally split by a second attribute. */
  static final class Distribution extends Aggregator {
    private final ValueTransform transform;
    private final ValueTransform splitTransform;
    private final Map<String, String> optionLabels;
    private final Map<String, String> splitOptionLabels;
    /** Entries per value. Entries without a value are counted in {@link #missing}, not here. */
    private final Map<String, long[]> counts = new HashMap<>();
    private final Map<String, String> labels = new HashMap<>();
    /**
     * Per value (and {@link #MISSING_KEY} for entries without one), the entries per split value.
     * A combination that isn't kept apart is counted under the row's {@link #OVERFLOW_KEY}.
     */
    private final Map<String, Map<String, long[]>> cells = new HashMap<>();
    private final Map<String, long[]> seriesTotals = new HashMap<>();
    private final Map<String, String> seriesLabels = new HashMap<>();
    private long missing;
    /** Cells kept apart, outside the row of entries without a value. */
    private long cellCount;
    /** Entries whose split was counted under "Other" because they alone had more than {@link #MAX_ENTRY_CELLS} combinations. */
    private long wideEntries;
    /** Whether a combination was counted under "Other" because {@link #MAX_CELLS} were kept already. */
    private boolean cellsFull;

    Distribution(MetricWidget widget, EntryValues values, ValueTransform transform, ValueTransform splitTransform,
        Map<String, String> optionLabels, Map<String, String> splitOptionLabels) {
      this(widget, values, transform, splitTransform, optionLabels, splitOptionLabels, MemoryBudget.unlimited());
    }

    Distribution(MetricWidget widget, EntryValues values, ValueTransform transform, ValueTransform splitTransform,
        Map<String, String> optionLabels, Map<String, String> splitOptionLabels, MemoryBudget budget) {
      super(widget, values, budget);
      this.transform = transform;
      this.splitTransform = splitTransform;
      this.optionLabels = optionLabels;
      this.splitOptionLabels = splitOptionLabels;
    }

    @Override
    Set<String> attributes() {
      Set<String> a = new LinkedHashSet<>();
      a.add(widget.attribute());
      if (widget.splitBy() != null) a.add(widget.splitBy());
      return a;
    }

    /**
     * The entry's buckets of {@code attribute}, as keys tracked in {@code tracked}: a new key past
     * {@link #MAX_DISTINCT} is counted as {@link #OVERFLOW_KEY}, and its label isn't kept. The keys
     * this entry adds count too, so one entry with many values can't pass the limit (P2-JOB-01).
     */
    private Set<String> buckets(DirectoryEntry entry, String attribute, ValueTransform t, Map<String, String> options, Map<String, String> labelsOut,
        Map<String, long[]> tracked) {
      Set<String> keys = new LinkedHashSet<>();
      int kept = tracked.size() - (tracked.containsKey(OVERFLOW_KEY) ? 1 : 0) - (tracked.containsKey(MISSING_KEY) ? 1 : 0);
      for (String raw : values.get(entry, attribute)) {
        ValueTransform.Bucket b = t.apply(raw);
        if (b == null) continue;
        String key = b.key();
        if (tracked.containsKey(key) || keys.contains(key)) {
          keys.add(key);
          continue;
        }
        if (kept >= MAX_DISTINCT) {
          keys.add(OVERFLOW_KEY);
          continue;
        }
        String label = options.getOrDefault(key, b.label());
        reserve(MemoryBudget.KEY_BYTES + key.length() + (label == null ? 0 : label.length()));
        kept++;
        keys.add(key);
        labelsOut.putIfAbsent(key, label);
      }
      return keys;
    }

    @Override
    void add(DirectoryEntry entry) {
      Set<String> keys = buckets(entry, widget.attribute(), transform, optionLabels, labels, counts);
      boolean none = keys.isEmpty();
      if (none) missing++;
      else for (String k : keys) counts.computeIfAbsent(k, x -> new long[1])[0]++;
      if (splitTransform == null) return;
      Set<String> split = buckets(entry, widget.splitBy(), splitTransform, splitOptionLabels, seriesLabels, seriesTotals);
      if (split.isEmpty()) split = Set.of(MISSING_KEY);
      for (String s : split) seriesTotals.computeIfAbsent(s, x -> new long[1])[0]++;
      if (none) {
        // Kept exactly, whatever the limits: at most one cell per split value, and what a chart
        // that leaves out entries without a value takes off the split's totals.
        Map<String, long[]> row = row(MISSING_KEY);
        for (String s : split) {
          long[] cell = row.get(s);
          if (cell == null) {
            reserve(MemoryBudget.CELL_BYTES + s.length());
            row.put(s, cell = new long[1]);
          }
          cell[0]++;
        }
        return;
      }
      if ((long) keys.size() * split.size() > MAX_ENTRY_CELLS) {
        wideEntries++;
        for (String k : keys) other(row(k))[0] += split.size();
        return;
      }
      for (String k : keys) {
        Map<String, long[]> row = row(k);
        for (String s : split) {
          long[] cell = row.get(s);
          if (cell == null) {
            if (cellCount >= MAX_CELLS) {
              cellsFull = true;
              cell = other(row);
            } else {
              reserve(MemoryBudget.CELL_BYTES + s.length());
              cellCount++;
              row.put(s, cell = new long[1]);
            }
          }
          cell[0]++;
        }
      }
    }

    private Map<String, long[]> row(String key) {
      Map<String, long[]> row = cells.get(key);
      if (row == null) {
        reserve(MemoryBudget.ROW_BYTES);
        cells.put(key, row = new HashMap<>());
      }
      return row;
    }

    /** The row's cell for combinations that aren't kept apart: at most one per row, so it isn't counted in {@link #cellCount}. */
    private long[] other(Map<String, long[]> row) {
      long[] cell = row.get(OVERFLOW_KEY);
      if (cell == null) {
        reserve(MemoryBudget.CELL_BYTES);
        row.put(OVERFLOW_KEY, cell = new long[1]);
      }
      return cell;
    }

    private String label(String key, Map<String, String> source) {
      return MISSING_KEY.equals(key) ? MISSING_LABEL : source.getOrDefault(key, key);
    }

    @Override
    MetricResult finish(MetricWidget as, boolean truncated) {
      List<String> warnings = new ArrayList<>();
      boolean includeMissing = !Boolean.FALSE.equals(as.includeMissing());
      Comparator<String> byLabel = Comparator.comparing((String k) -> label(k, labels), String.CASE_INSENSITIVE_ORDER);
      Comparator<String> byCount = Comparator.comparingLong((String k) -> -counts.get(k)[0]).thenComparing(byLabel);
      List<String> ordered = counts.keySet().stream()
          .filter(k -> !OVERFLOW_KEY.equals(k))
          .sorted("label".equals(as.sort()) ? byLabel : byCount)
          .toList();
      long overflow = counts.containsKey(OVERFLOW_KEY) ? counts.get(OVERFLOW_KEY)[0] : 0;
      int limit = as.limitOr(10);
      // Folding a single leftover value into "Other" hides its name for nothing.
      if (ordered.size() == limit + 1 && overflow == 0) limit++;
      List<String> shown = new ArrayList<>(ordered.subList(0, Math.min(limit, ordered.size())));
      List<String> folded = ordered.subList(shown.size(), ordered.size());
      if (!folded.isEmpty() || overflow > 0) shown.add(OTHER_KEY);
      boolean missingShown = includeMissing && missing > 0;
      if (missingShown) shown.add(MISSING_KEY);
      String more = overflow > 0 ? "+" : "";

      List<Row> rows = new ArrayList<>();
      for (String k : shown) {
        long v = OTHER_KEY.equals(k) ? folded.stream().mapToLong(f -> counts.get(f)[0]).sum() + overflow
            : MISSING_KEY.equals(k) ? missing : counts.get(k)[0];
        rows.add(new Row(k.startsWith("\u0000") ? k.substring(1) : k,
            OTHER_KEY.equals(k) ? OTHER_LABEL + " (" + folded.size() + more + ")" : label(k, labels), v, share(v),
            OTHER_KEY.equals(k) ? true : null, MISSING_KEY.equals(k) ? true : null));
      }
      if (missing > 0 && !includeMissing) warnings.add(missing + " entries have no value and are not shown");
      if (overflow > 0) warnings.add("More than " + MAX_DISTINCT + " distinct values: values seen after that are counted under " + OTHER_LABEL);

      List<Series> series = null;
      List<List<Long>> matrix = null;
      if (splitTransform != null) {
        // A chart that leaves out the entries without a value leaves out their split too: what
        // they added to each split value's total is their row, which is kept exactly.
        Map<String, long[]> left = includeMissing ? Map.of() : cells.getOrDefault(MISSING_KEY, Map.of());
        Map<String, Long> totals = new HashMap<>();
        for (Map.Entry<String, long[]> e : seriesTotals.entrySet()) {
          long[] off = left.get(e.getKey());
          long n = e.getValue()[0] - (off == null ? 0 : off[0]);
          if (n > 0) totals.put(e.getKey(), n);
        }
        boolean sOverflow = totals.containsKey(OVERFLOW_KEY);
        // Combinations that weren't kept apart are in "Other" although their split value may be shown.
        boolean cellsFolded = cellsFull || wideEntries > 0;
        boolean sMissing = totals.containsKey(MISSING_KEY);
        List<String> sOrdered = totals.keySet().stream()
            .filter(k -> !MISSING_KEY.equals(k) && !OVERFLOW_KEY.equals(k))
            .sorted(Comparator.comparingLong((String k) -> -totals.get(k))
                .thenComparing(k -> label(k, seriesLabels), String.CASE_INSENSITIVE_ORDER))
            .toList();
        int room = MAX_SERIES - (sMissing ? 1 : 0);
        boolean other = sOverflow || cellsFolded;
        List<String> sShown = new ArrayList<>(sOrdered.size() <= room - (other ? 1 : 0) ? sOrdered : sOrdered.subList(0, Math.min(sOrdered.size(), room - 1)));
        Set<String> sFolded = new LinkedHashSet<>(sOrdered.subList(sShown.size(), sOrdered.size()));
        if (!sFolded.isEmpty() || other) sShown.add(OTHER_KEY);
        if (sMissing) sShown.add(MISSING_KEY);
        if (sOverflow) warnings.add("More than " + MAX_DISTINCT + " distinct split values: values seen after that are counted under " + OTHER_LABEL);
        if (wideEntries > 0) {
          warnings.add(wideEntries + (wideEntries == 1 ? " entry has" : " entries have") + " more than " + MAX_ENTRY_CELLS
              + " combinations of values: their split is counted under " + OTHER_LABEL);
        }
        if (cellsFull) warnings.add("More than " + MAX_CELLS + " combinations of values: combinations seen after that are counted under " + OTHER_LABEL);
        series = new ArrayList<>();
        for (String s : sShown) {
          series.add(new Series(s.startsWith("\u0000") ? s.substring(1) : s,
              OTHER_KEY.equals(s) ? (sFolded.isEmpty() && !sOverflow ? OTHER_LABEL : OTHER_LABEL + " (" + sFolded.size() + (sOverflow ? "+" : "") + ")")
                  : label(s, seriesLabels),
              OTHER_KEY.equals(s) ? true : null, MISSING_KEY.equals(s) ? true : null));
        }
        // Each cell present is added once to its row and column (MET-03): folded values and the
        // overflow go to "Other".
        Map<String, Integer> rowOf = new HashMap<>();
        for (int i = 0; i < shown.size(); i++) rowOf.put(shown.get(i), i);
        Integer otherRow = rowOf.get(OTHER_KEY);
        Map<String, Integer> colOf = new HashMap<>();
        for (int j = 0; j < sShown.size(); j++) colOf.put(sShown.get(j), j);
        Integer otherCol = colOf.get(OTHER_KEY);
        long[][] sums = new long[shown.size()][sShown.size()];
        for (Map.Entry<String, Map<String, long[]>> row : cells.entrySet()) {
          if (MISSING_KEY.equals(row.getKey()) && !missingShown) continue;
          Integer i = rowOf.containsKey(row.getKey()) && !OTHER_KEY.equals(row.getKey()) ? rowOf.get(row.getKey()) : otherRow;
          if (i == null) continue;
          for (Map.Entry<String, long[]> cell : row.getValue().entrySet()) {
            Integer j = colOf.containsKey(cell.getKey()) && !OTHER_KEY.equals(cell.getKey()) ? colOf.get(cell.getKey()) : otherCol;
            if (j != null) sums[i][j] += cell.getValue()[0];
          }
        }
        matrix = new ArrayList<>();
        for (long[] line : sums) matrix.add(Arrays.stream(line).boxed().toList());
      }
      return result(truncated, rows, series, matrix, ordered.size(), null, warnings);
    }
  }

  // ---------------------------------------------------------------------------

  /** Share of entries with at least one value, per attribute. */
  static final class Completeness extends Aggregator {
    private final List<String> attrs;
    private final Map<String, String> fieldLabels;
    private final long[] present;

    Completeness(MetricWidget widget, EntryValues values, List<String> attrs, Map<String, String> fieldLabels) {
      this(widget, values, attrs, fieldLabels, MemoryBudget.unlimited());
    }

    Completeness(MetricWidget widget, EntryValues values, List<String> attrs, Map<String, String> fieldLabels, MemoryBudget budget) {
      super(widget, values, budget);
      this.attrs = attrs;
      this.fieldLabels = fieldLabels;
      this.present = new long[attrs.size()];
    }

    @Override
    Set<String> attributes() {
      return new LinkedHashSet<>(attrs);
    }

    @Override
    void add(DirectoryEntry entry) {
      for (int i = 0; i < attrs.size(); i++) {
        if (!values.get(entry, attrs.get(i)).isEmpty()) present[i]++;
      }
    }

    @Override
    MetricResult finish(MetricWidget as, boolean truncated) {
      List<Row> rows = new ArrayList<>();
      for (int i = 0; i < attrs.size(); i++) {
        String a = attrs.get(i);
        rows.add(new Row(a, fieldLabels.getOrDefault(a.toLowerCase(Locale.ROOT), a), present[i], share(present[i]), null, null));
      }
      if ("count".equals(as.sort())) rows.sort(Comparator.comparingDouble(Row::value));
      return result(truncated, rows, null, null, null, null, List.of());
    }
  }

  // ---------------------------------------------------------------------------

  /** Entries per period of a date attribute. */
  static final class Timeline extends Aggregator {
    private final ValueTransform.DateBucket unit;
    private final TreeMap<LocalDate, long[]> counts = new TreeMap<>();
    private long invalid;
    private long missing;

    Timeline(MetricWidget widget, EntryValues values) {
      this(widget, values, MemoryBudget.unlimited());
    }

    Timeline(MetricWidget widget, EntryValues values, MemoryBudget budget) {
      super(widget, values, budget);
      this.unit = ValueTransform.DateBucket.of(widget.bucket());
    }

    @Override
    Set<String> attributes() {
      return Set.of(widget.attribute());
    }

    @Override
    void add(DirectoryEntry entry) {
      List<String> vs = values.get(entry, widget.attribute());
      if (vs.isEmpty()) {
        missing++;
        return;
      }
      boolean any = false;
      for (String v : vs) {
        LocalDate d = ValueTransform.parseDate(v);
        if (d == null) continue;
        LocalDate period = unit.start(d);
        long[] c = counts.get(period);
        if (c == null) {
          reserve(MemoryBudget.PERIOD_BYTES);
          counts.put(period, c = new long[1]);
        }
        c[0]++;
        any = true;
      }
      if (!any) invalid++;
    }

    @Override
    MetricResult finish(MetricWidget as, boolean truncated) {
      List<String> warnings = new ArrayList<>();
      List<Row> rows = new ArrayList<>();
      if (!counts.isEmpty()) {
        int keep = Math.min(as.limitOr(MAX_TIMELINE_BUCKETS), MAX_TIMELINE_BUCKETS);
        // The last {@code keep} periods only (MET-08): sentinel dates (1601, 9999) a day apart
        // would otherwise list millions of periods first.
        LocalDate first = unit.back(counts.lastKey(), keep - 1);
        if (first.isBefore(counts.firstKey())) first = counts.firstKey();
        long before = 0;
        if (first.isAfter(counts.firstKey())) {
          if (as.limit() == null) warnings.add("Only the last " + keep + " periods are shown");
          for (long[] c : counts.headMap(first, false).values()) before += c[0];
        }
        List<LocalDate> periods = new ArrayList<>();
        for (LocalDate d = first; !d.isAfter(counts.lastKey()); d = unit.next(d)) periods.add(d);
        boolean cumulative = Boolean.TRUE.equals(as.cumulative());
        long running = before;
        for (LocalDate d : periods) {
          long[] c = counts.get(d);
          long v = c == null ? 0 : c[0];
          running += v;
          double shown = cumulative ? running : v;
          rows.add(new Row(unit.key(d), unit.label(d), shown, share(shown), null, null));
        }
      }
      if (missing > 0) warnings.add(missing + " entries have no " + widget.attribute());
      if (invalid > 0) warnings.add(invalid + " entries have a " + widget.attribute() + " that isn't a date");
      return result(truncated, rows, null, null, null, new Stats(total - missing - invalid, null, null, null, null, null, null, invalid, missing), warnings);
    }
  }

  // ---------------------------------------------------------------------------

  /** Summary statistics and a histogram of numeric values, or of the number of values per entry. */
  static final class Numeric extends Aggregator {
    private final boolean valueCount;
    private double[] data = new double[256];
    private int n;
    private long invalid;
    private long missing;

    Numeric(MetricWidget widget, EntryValues values) {
      this(widget, values, MemoryBudget.unlimited());
    }

    Numeric(MetricWidget widget, EntryValues values, MemoryBudget budget) {
      super(widget, values, budget);
      this.valueCount = "valueCount".equals(widget.measure());
    }

    @Override
    Set<String> attributes() {
      return Set.of(widget.attribute());
    }

    private void push(double v) {
      if (n == data.length) {
        // One value is 8 bytes; an attribute with many values an entry adds up over a large directory.
        reserve((long) n * Double.BYTES);
        data = Arrays.copyOf(data, n * 2);
      }
      data[n++] = v;
    }

    @Override
    void add(DirectoryEntry entry) {
      List<String> vs = values.get(entry, widget.attribute());
      if (valueCount) {
        push(vs.size());
        return;
      }
      if (vs.isEmpty()) missing++;
      for (String v : vs) {
        try {
          double d = Double.parseDouble(v.trim());
          if (Double.isFinite(d)) push(d);
          else invalid++;
        } catch (NumberFormatException e) {
          invalid++;
        }
      }
    }

    @Override
    MetricResult finish(MetricWidget as, boolean truncated) {
      List<String> warnings = new ArrayList<>();
      double[] sorted = Arrays.copyOf(data, n);
      Arrays.sort(sorted);
      if (invalid > 0) warnings.add(invalid + " values of " + widget.attribute() + " are not numbers");
      if (n == 0) return result(truncated, List.of(), null, null, null, new Stats(0, null, null, null, null, null, null, invalid, missing), warnings);
      double sum = 0;
      for (double d : sorted) sum += d;
      double min = sorted[0];
      double max = sorted[n - 1];
      Stats stats = new Stats(n, min, max, sum / n, quantile(sorted, 0.5), quantile(sorted, 0.9), sum, invalid, missing);

      List<Row> rows = new ArrayList<>();
      boolean integers = Arrays.stream(sorted).allMatch(d -> d == Math.rint(d));
      int bins = as.bins() != null ? as.bins() : 10;
      // As a double: max - min can be past Long.MAX_VALUE (AD's accountExpires "never" and 0), MET-07.
      double span = max - min + 1;
      if (integers && span >= 1 && span <= Math.max(bins, as.bins() == null ? 25 : bins)) {
        long[] c = new long[(int) span];
        for (double d : sorted) c[(int) (d - min)]++;
        for (int i = 0; i < span; i++) {
          String k = fmt(min + i);
          rows.add(new Row(k, k, c[i], (double) c[i] / n, null, null));
        }
      } else {
        double width = (max - min) / bins;
        if (width == 0) width = 1;
        long[] c = new long[bins];
        for (double d : sorted) c[Math.min(bins - 1, (int) ((d - min) / width))]++;
        for (int i = 0; i < bins; i++) {
          double lo = min + i * width;
          double hi = i == bins - 1 ? max : lo + width;
          String k = fmt(lo) + "–" + fmt(hi);
          rows.add(new Row(k, k, c[i], (double) c[i] / n, null, null));
        }
      }
      return result(truncated, rows, null, null, null, stats, warnings);
    }

    private static double quantile(double[] sorted, double q) {
      double pos = (sorted.length - 1) * q;
      int lo = (int) Math.floor(pos);
      int hi = (int) Math.ceil(pos);
      return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo);
    }

    private static String fmt(double d) {
      if (d == Math.rint(d) && Math.abs(d) < 1e15) return String.valueOf((long) d);
      return String.format(java.util.Locale.ROOT, "%.2f", d).replaceAll("0+$", "").replaceAll("\\.$", "");
    }
  }

  static Map<String, String> lowerKeys(Map<String, String> in) {
    Map<String, String> out = new LinkedHashMap<>();
    in.forEach((k, v) -> out.put(k.toLowerCase(Locale.ROOT), v));
    return out;
  }
}
