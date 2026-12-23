package com.winllc.dsp.metrics;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.jobs.JobContext;
import com.winllc.dsp.ldap.DirectoryException;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.DropdownSource;
import com.winllc.dsp.model.FormField;
import com.winllc.dsp.model.OptionItem;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.schema.SchemaService;
import com.winllc.dsp.store.ConfigStore;
import com.winllc.dsp.service.DataSources;
import com.winllc.dsp.service.DirectoryOptions;
import com.winllc.dsp.service.EntryService;
import com.winllc.dsp.service.EntryValues;
import com.winllc.dsp.util.SafeRegex;
import com.winllc.dsp.web.ApiException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Service;

/**
 * Computes metric widgets. Widgets that read the same directory with the same filter share one
 * paged scan of it, each folding the stream into its own result, so a dashboard costs one pass
 * per directory rather than one per chart. Results are cached briefly (keyed by what determines
 * them, including the definition's and form's last change and the configuration's generation),
 * after the access checks have passed.
 */
@Service
public class MetricEngine {
  private final DataSources sources;
  private final DirectoryOptions directoryOptions;
  private final SchemaService schema;
  private final ConfigStore store;
  private final int maxEntries;
  private final long cacheMillis;
  /** What the charts of one scan may keep in memory together, in estimated bytes ({@link MemoryBudget}). */
  private final long scanMemory;
  private final Map<String, Cached> cache = new LinkedHashMap<>(64, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
      return size() > 500;
    }
  };

  private record Cached(long at, MetricResult result) {}

  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(MetricEngine.class);
  /** Longest an evaluation waits for a result another one is computing, before computing it itself. */
  static final java.time.Duration MAX_WAIT = java.time.Duration.ofMinutes(5);
  /** Results being computed, by cache key: a second evaluation waits for them instead of scanning again (MET-05). */
  private final Map<String, CompletableFuture<MetricResult>> inFlight = new ConcurrentHashMap<>();

  /** A widget's result, or why it could not be computed. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Outcome(MetricResult result, String error, Map<String, String> details, Boolean forbidden) {
    static Outcome ok(MetricResult r) {
      return new Outcome(r, null, null, null);
    }

    static Outcome failed(RuntimeException e) {
      if (e instanceof ApiException a) {
        return new Outcome(null, a.getMessage(), a.details(), a.status().value() == 403 ? true : null);
      }
      return new Outcome(null, e.getMessage(), null, null);
    }
  }

  public MetricEngine(DataSources sources, SchemaService schema, PortalProperties props, DirectoryOptions directoryOptions, ConfigStore store) {
    this.sources = sources;
    this.store = store;
    this.directoryOptions = directoryOptions;
    this.schema = schema;
    this.maxEntries = Math.max(1, props.getMetrics().getMaxEntries());
    this.cacheMillis = Math.max(0, props.getMetrics().getCacheSeconds()) * 1000L;
    int configured = props.getMetrics().getJobMemoryMb();
    this.scanMemory = configured > 0
        ? (long) configured << 20
        : MemoryBudget.defaultLimit(Runtime.getRuntime().maxMemory(), props.getJobs().getMetricsThreads());
  }

  /** What the charts of one scan may keep in memory together, in estimated bytes. */
  long scanMemory() {
    return scanMemory;
  }

  /**
   * One accumulation of a scan and the widgets it answers: those whose {@link
   * MetricWidget#aggregationKey()} is the same (P2-JOB-02). Once it has failed it holds nothing.
   */
  private static final class Shared {
    Aggregator aggregator;
    final List<Integer> widgets = new ArrayList<>();
    RuntimeException failure;

    Shared(Aggregator aggregator) {
      this.aggregator = aggregator;
    }

    /** Fails every widget of this accumulation and lets go of what it kept. */
    void fail(RuntimeException e) {
      failure = e;
      aggregator.discard();
      aggregator = null;
    }
  }

  public int maxEntries() {
    return maxEntries;
  }

  /** Results keyed by widget id (widgets without one are keyed by position: "0", "1", ...). */
  public Map<String, Outcome> evaluate(SessionUser user, List<MetricWidget> widgets, boolean refresh) {
    String[] ids = new String[widgets.size()];
    for (int i = 0; i < widgets.size(); i++) ids[i] = widgets.get(i).id() == null ? String.valueOf(i) : widgets.get(i).id();
    return evaluate(user, widgets, ids, refresh, false);
  }

  /**
   * A result another evaluation was computing, but couldn't finish for reasons of its own (it was
   * cancelled or ran out of time): the widget is computed again by whoever waited for it.
   */
  private static final class NotComputed extends RuntimeException {
    NotComputed() {
      super("Not computed", null, false, false);
    }
  }

  /** Stops a scan once none of its widgets is left to read it. */
  private static final class AllFailed extends RuntimeException {
    AllFailed() {
      super(null, null, false, false);
    }
  }

  /** As a widget's error, for a failure that isn't an API error: logged, not shown as it is. */
  private static RuntimeException unexpected(Throwable t, MetricWidget w) {
    if (t instanceof ApiException || t instanceof DirectoryException || t instanceof SafeRegex.LimitException) return (RuntimeException) t;
    log.warn("The metric widget {} ({}) failed: {}", w.id(), w.kind(), t.toString());
    return new IllegalStateException("This chart couldn't be computed from these entries");
  }

  private static Outcome outcome(RuntimeException ex) {
    return ex instanceof SafeRegex.LimitException
        ? new Outcome(null, ex.getMessage(), Map.of("transformArg", ex.getMessage()), null)
        : Outcome.failed(ex);
  }

  private Map<String, Outcome> evaluate(SessionUser user, List<MetricWidget> widgets, String[] ids, boolean refresh, boolean retried) {
    Map<String, Outcome> out = new LinkedHashMap<>();
    // Read before the configuration is: a result is never kept under a newer configuration than it
    // was computed with. Any configuration change (the schema's, for one) starts new keys (MET-17).
    long configuration = store.generation();
    Map<String, List<Integer>> groups = new LinkedHashMap<>();
    for (int i = 0; i < widgets.size(); i++) {
      MetricWidget w = widgets.get(i);
      String filter = w.filter() == null ? "" : w.filter().trim();
      groups.computeIfAbsent(w.definitionId() + "\u0000" + filter, k -> new ArrayList<>()).add(i);
    }
    for (int i = 0; i < widgets.size(); i++) out.put(ids[i], null);
    // Widgets whose result the same scan computes for another (MET-04), and results another
    // evaluation is computing (MET-05).
    Map<Integer, Integer> sameAs = new LinkedHashMap<>();
    Map<Integer, CompletableFuture<MetricResult>> awaited = new LinkedHashMap<>();

    for (List<Integer> group : groups.values()) {
      MetricWidget first = widgets.get(group.get(0));
      DataSources.Source source;
      try {
        source = sources.resolve(user, first.definitionId(), first.filter(), "filter");
      } catch (RuntimeException e) {
        for (int i : group) out.put(ids[i], Outcome.failed(e));
        continue;
      }
      String version = source.definition().updatedAt() + "/" + source.form().updatedAt() + "/" + configuration;
      EntryValues values = new EntryValues(schema.mergedIndex(source.definition().directory()));
      // The groups are scanned one after another, so what one scan's charts keep is what the request keeps.
      MemoryBudget budget = new MemoryBudget(scanMemory);
      Map<Integer, Shared> pending = new LinkedHashMap<>();
      Map<MetricWidget, Shared> shared = new LinkedHashMap<>();
      Map<Integer, String> keys = new HashMap<>();
      Map<String, Integer> computing = new HashMap<>();
      Map<String, CompletableFuture<MetricResult>> owned = new HashMap<>();
      for (int i : group) {
        MetricWidget w = widgets.get(i);
        try {
          // Built for its checks even when another widget's accumulation answers this one.
          MetricWidget aggregation = w.aggregationKey();
          Shared mineOrTwin = shared.get(aggregation);
          Aggregator agg = mineOrTwin == null ? build(source, w, values, budget) : null;
          if (mineOrTwin != null) build(source, w, values, MemoryBudget.unlimited());
          String key = w.computeKey() + "@" + version;
          Cached hit = refresh ? null : cached(key);
          if (hit != null) {
            out.put(ids[i], Outcome.ok(hit.result()));
            continue;
          }
          Integer twin = computing.putIfAbsent(key, i);
          if (twin != null) {
            sameAs.put(i, twin);
            continue;
          }
          CompletableFuture<MetricResult> mine = new CompletableFuture<>();
          CompletableFuture<MetricResult> other = inFlight.putIfAbsent(key, mine);
          if (other != null) {
            awaited.put(i, other);
            continue;
          }
          owned.put(key, mine);
          if (mineOrTwin == null) shared.put(aggregation, mineOrTwin = new Shared(agg));
          mineOrTwin.widgets.add(i);
          pending.put(i, mineOrTwin);
          keys.put(i, key);
        } catch (RuntimeException e) {
          out.put(ids[i], Outcome.failed(e));
        }
      }
      if (pending.isEmpty()) continue;
      List<Shared> scanned = List.copyOf(shared.values());
      Set<String> attrs = new LinkedHashSet<>();
      scanned.forEach(a -> attrs.addAll(a.aggregator.attributes()));
      // A widget that fails mid-scan (e.g. a regex over its time budget, or the scan's memory) drops out; the others carry on.
      int[] failed = {0};
      try {
        LdapDirectory.ScanResult scan;
        try {
          scan = sources.scan(source, attrs, maxEntries, e -> {
            for (Shared a : scanned) {
              if (a.failure != null) continue;
              try {
                a.aggregator.accept(e);
              } catch (RuntimeException | StackOverflowError ex) {
                a.fail(unexpected(ex, widgets.get(a.widgets.get(0))));
                failed[0]++;
              }
            }
            // Every widget has failed: the rest of the scan would be read for none (MET-16).
            if (failed[0] == scanned.size()) throw new AllFailed();
          });
        } catch (AllFailed stop) {
          scan = null; // each widget's own failure is answered below
        }
        for (Map.Entry<Integer, Shared> p : pending.entrySet()) {
          int i = p.getKey();
          CompletableFuture<MetricResult> mine = owned.get(keys.get(i));
          RuntimeException ex = p.getValue().failure;
          if (ex == null) {
            // Finishing one widget can fail too (MET-07): it alone fails.
            try {
              MetricResult r = relabel(source, widgets.get(i), p.getValue().aggregator.finish(widgets.get(i), scan.truncated()));
              if (scan.truncated()) {
                List<String> warnings = new ArrayList<>(r.warnings() == null ? List.of() : r.warnings());
                // As many as were read: fewer than the limit when the directory or the time budget stopped the scan (MET-13).
                warnings.add(0, "Only the first " + scan.entries() + " entries were analysed");
                r = new MetricResult(r.kind(), r.total(), true, r.computedAt(), r.rows(), r.series(), r.matrix(), r.distinctValues(), r.stats(), warnings);
              }
              store(keys.get(i), r);
              out.put(ids[i], Outcome.ok(r));
              mine.complete(r);
              continue;
            } catch (RuntimeException | StackOverflowError e) {
              ex = unexpected(e, widgets.get(i));
            }
          }
          out.put(ids[i], outcome(ex));
          mine.completeExceptionally(ex);
        }
      } catch (DirectoryException | ApiException e) {
        for (int i : pending.keySet()) {
          out.put(ids[i], Outcome.failed(e));
          owned.get(keys.get(i)).completeExceptionally(e);
        }
      } finally {
        // Whatever this scan didn't finish (cancelled, out of time), those waiting compute for themselves.
        owned.forEach((k, f) -> {
          f.completeExceptionally(new NotComputed());
          inFlight.remove(k, f);
        });
      }
    }

    for (Map.Entry<Integer, CompletableFuture<MetricResult>> a : awaited.entrySet()) {
      int i = a.getKey();
      try {
        out.put(ids[i], Outcome.ok(await(a.getValue())));
      } catch (NotComputed e) {
        if (retried) {
          out.put(ids[i], Outcome.failed(ApiException.conflict("This chart is being computed by another request; try again shortly")));
        } else {
          out.put(ids[i], evaluate(user, List.of(widgets.get(i)), new String[] {ids[i]}, false, true).get(ids[i]));
        }
      } catch (RuntimeException e) {
        out.put(ids[i], outcome(e));
      }
    }
    sameAs.forEach((i, twin) -> out.put(ids[i], out.get(ids[twin])));
    return out;
  }

  /** The result another evaluation is computing, waiting as long as this job may. */
  private static MetricResult await(CompletableFuture<MetricResult> f) {
    JobContext job = JobContext.current();
    long until = System.nanoTime() + MAX_WAIT.toNanos();
    while (true) {
      job.checkCancelled();
      try {
        return f.get(200, TimeUnit.MILLISECONDS);
      } catch (TimeoutException e) {
        if (System.nanoTime() - until > 0) throw new NotComputed();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new NotComputed();
      } catch (ExecutionException e) {
        if (e.getCause() instanceof RuntimeException r) throw r;
        throw new NotComputed();
      }
    }
  }

  /** Checks the widget against the source and builds its aggregator; throws a 400 naming the bad field. */
  Aggregator build(DataSources.Source source, MetricWidget w, EntryValues values) {
    return build(source, w, values, MemoryBudget.unlimited());
  }

  /** As {@link #build(DataSources.Source, MetricWidget, EntryValues)}, keeping what it accumulates within {@code budget}. */
  Aggregator build(DataSources.Source source, MetricWidget w, EntryValues values, MemoryBudget budget) {
    switch (w.kind()) {
      case "count" -> {
        return new Aggregator.Count(w, values, budget);
      }
      case "distribution" -> {
        sources.requireAttribute(source, w.attribute(), "attribute");
        ValueTransform t = transform(w.transform(), w.transformArg(), "transform");
        ValueTransform split = null;
        if (w.splitBy() != null && !w.splitBy().isBlank()) {
          sources.requireAttribute(source, w.splitBy(), "splitBy");
          split = transform(w.splitTransform(), null, "splitTransform");
        }
        Map<String, String> labels = "none".equals(w.transformOrNone()) ? optionLabels(source, w.attribute()) : Map.of();
        Map<String, String> splitLabels = split != null && (w.splitTransform() == null || "none".equals(w.splitTransform()))
            ? optionLabels(source, w.splitBy()) : Map.of();
        return new Aggregator.Distribution(w, values, t, split, labels, splitLabels, budget);
      }
      case "completeness" -> {
        List<String> attrs = w.attributes() == null || w.attributes().isEmpty()
            ? source.form().fields().stream().map(FormField::attribute).filter(a -> !EntryService.isHidden(a) && !LdapDirectory.isBinary(a)).toList()
            : w.attributes();
        if (attrs.isEmpty()) throw ApiException.badRequest("Choose at least one attribute", Map.of("attributes", "Required"));
        for (String a : attrs) sources.requireAttribute(source, a, "attributes");
        Map<String, String> labels = new HashMap<>();
        source.form().fields().forEach(f -> labels.putIfAbsent(f.attribute().toLowerCase(Locale.ROOT), f.label()));
        return new Aggregator.Completeness(w, values, attrs, labels, budget);
      }
      case "timeline" -> {
        sources.requireAttribute(source, w.attribute(), "attribute");
        return new Aggregator.Timeline(w, values, budget);
      }
      case "numeric" -> {
        sources.requireAttribute(source, w.attribute(), "attribute");
        return new Aggregator.Numeric(w, values, budget);
      }
      default -> throw ApiException.badRequest("Unknown metric kind", Map.of("kind", "Unknown metric kind"));
    }
  }

  private static ValueTransform transform(String type, String arg, String field) {
    try {
      return ValueTransform.of(type, arg);
    } catch (IllegalArgumentException e) {
      throw ApiException.badRequest(e.getMessage(), Map.of("transform".equals(field) ? "transformArg" : field, e.getMessage()));
    }
  }

  /** Display labels of a fixed drop-down list for the attribute (value -> label), keyed like distribution buckets. */
  private Map<String, String> optionLabels(DataSources.Source source, String attribute) {
    for (FormField f : source.form().fields()) {
      if (!f.attribute().equalsIgnoreCase(attribute) || !f.dropdownWidget() || !(f.dropdown() instanceof DropdownSource.Static s)) continue;
      Map<String, String> labels = new HashMap<>();
      for (OptionItem o : s.options()) {
        if (o.label() != null && !o.label().isBlank()) labels.putIfAbsent(o.value().trim().toLowerCase(Locale.ROOT), o.label());
      }
      return labels;
    }
    return Map.of();
  }

  /** The directory-search drop down behind an attribute, if any. */
  private static DropdownSource.Ldap directorySource(DataSources.Source source, String attribute) {
    if (attribute == null) return null;
    for (FormField f : source.form().fields()) {
      if (f.attribute().equalsIgnoreCase(attribute) && f.dropdownWidget() && f.dropdown() instanceof DropdownSource.Ldap l) return l;
    }
    return null;
  }

  /**
   * Label the buckets of a breakdown whose attribute is a directory-search drop down (e.g. a
   * manager DN shown as the person's name), looking up only the values shown.
   */
  private MetricResult relabel(DataSources.Source source, MetricWidget w, MetricResult r) {
    if (!"distribution".equals(w.kind()) || r.rows() == null) return r;
    List<MetricResult.Row> rows = r.rows();
    List<MetricResult.Series> series = r.series();
    DropdownSource.Ldap rowSource = "none".equals(w.transformOrNone()) ? directorySource(source, w.attribute()) : null;
    if (rowSource != null) {
      Map<String, String> labels = labelsFor(source, rowSource, rows.stream().filter(x -> x.other() == null && x.missing() == null).map(MetricResult.Row::label).toList());
      rows = rows.stream().map(x -> labels.containsKey(x.label())
          ? new MetricResult.Row(x.key(), labels.get(x.label()), x.value(), x.share(), x.other(), x.missing()) : x).toList();
    }
    DropdownSource.Ldap splitSource = series != null && (w.splitTransform() == null || "none".equals(w.splitTransform()))
        ? directorySource(source, w.splitBy()) : null;
    if (splitSource != null) {
      Map<String, String> labels = labelsFor(source, splitSource, series.stream().filter(x -> x.other() == null && x.missing() == null).map(MetricResult.Series::label).toList());
      series = series.stream().map(x -> labels.containsKey(x.label()) ? new MetricResult.Series(x.key(), labels.get(x.label()), x.other(), x.missing()) : x).toList();
    }
    if (rows == r.rows() && series == r.series()) return r;
    return new MetricResult(r.kind(), r.total(), r.truncated(), r.computedAt(), rows, series, r.matrix(), r.distinctValues(), r.stats(), r.warnings());
  }

  private Map<String, String> labelsFor(DataSources.Source source, DropdownSource.Ldap src, List<String> values) {
    try {
      Map<String, String> out = new HashMap<>();
      for (OptionItem o : directoryOptions.labels(sources.ldap(source), src, values)) {
        if (o.label() != null && !o.label().isBlank()) out.put(o.value(), o.label());
      }
      return out;
    } catch (RuntimeException e) {
      return Map.of();
    }
  }

  private synchronized Cached cached(String key) {
    Cached c = cache.get(key);
    if (c == null || System.currentTimeMillis() - c.at() > cacheMillis) return null;
    return c;
  }

  private synchronized void store(String key, MetricResult result) {
    if (cacheMillis > 0) cache.put(key, new Cached(System.currentTimeMillis(), result));
  }

}
