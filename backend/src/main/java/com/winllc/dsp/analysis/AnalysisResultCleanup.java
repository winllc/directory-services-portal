package com.winllc.dsp.analysis;

import com.winllc.dsp.store.ConfigStore;
import com.winllc.dsp.util.LogSafe;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * At startup, removes the stored analysis results whose analysis was deleted (P2-JOB-07,
 * P2-CLU-07): before, a run that finished after its analysis was deleted stored its result under
 * an id nothing lists, and it stayed for good. Such runs no longer store one; this removes what
 * earlier releases left, and what a replica still on an earlier release leaves during an upgrade.
 */
@Component
public class AnalysisResultCleanup {
  private static final Logger log = LoggerFactory.getLogger(AnalysisResultCleanup.class);

  private final AnalysisResultStore results;
  private final ConfigStore store;

  public AnalysisResultCleanup(AnalysisResultStore results, ConfigStore store) {
    this.results = results;
    this.store = store;
  }

  @EventListener(ApplicationReadyEvent.class)
  public void removeOrphans() {
    try {
      int removed = sweep(results, this::existing);
      if (removed > 0) log.info("Removed {} stored analysis results whose analysis no longer exists", removed);
    } catch (RuntimeException e) {
      log.warn("Could not look for stored analysis results without an analysis: {}", LogSafe.of(String.valueOf(e.getMessage())));
    }
  }

  /**
   * Removes the results without an analysis, unless there is no analysis at all: that is also what
   * a configuration that did not load looks like (a missing file reads as an empty one), and every
   * stored result would go. What a deleted analysis left is removed at a later start, once there
   * is an analysis again.
   */
  static int sweep(AnalysisResultStore results, Supplier<Set<String>> existing) {
    if (existing.get().isEmpty()) return 0;
    return results.removeOrphans(existing);
  }

  private Set<String> existing() {
    return store.snapshot().analyses.stream().map(a -> a.id()).collect(Collectors.toSet());
  }
}
