package com.winllc.dsp.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.config.PortalProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * Two saves of one analysis's result at once (a run finishing while another is saved, ANA-09)
 * used to write the same temporary file: one could fail, or move a mix of both into place.
 */
class AnalysisResultStoreTest {
  @TempDir Path dir;

  @Test
  void savesOfOneResultAtOnceEachSucceedAndLeaveAWholeResult() throws Exception {
    PortalProperties props = new PortalProperties();
    props.setDataDir(dir.toString());
    AnalysisResultStore store = new AnalysisResultStore(JsonMapper.builder().build(), props, Cluster.standalone());
    int savers = 6;
    ExecutorService pool = Executors.newFixedThreadPool(savers);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> done = new ArrayList<>();
      for (int w = 0; w < savers; w++) {
        String by = String.valueOf((char) ('a' + w)).repeat(1_000_000);
        done.add(pool.submit(() -> {
          start.await();
          for (int i = 0; i < 5; i++) {
            store.save("an-1", new AnalysisResultStore.Stored("2026-12-01T00:00:00Z", by, null));
          }
          return null;
        }));
      }
      start.countDown();
      for (Future<?> d : done) d.get();
    } finally {
      pool.shutdownNow();
    }
    AnalysisResultStore.Stored loaded = store.load("an-1");
    assertThat(loaded.ranBy()).hasSize(1_000_000);
    assertThat(loaded.ranBy().chars().distinct().count()).isEqualTo(1);
    try (var files = Files.list(dir.resolve("analysis-results"))) {
      assertThat(files.map(p -> p.getFileName().toString())).containsExactly("an-1.json");
    }
  }

  /** P2-JOB-07, P2-CLU-07: results stored after their analysis was deleted stayed for good, with nothing to list them. */
  @Test
  void resultsWhoseAnalysisIsGoneAreRemovedAndTheOthersKept() throws Exception {
    PortalProperties props = new PortalProperties();
    props.setDataDir(dir.toString());
    AnalysisResultStore store = new AnalysisResultStore(JsonMapper.builder().build(), props, Cluster.standalone());
    for (String id : List.of("an-kept", "an-gone", "an-new")) {
      store.save(id, new AnalysisResultStore.Stored("2026-12-01T00:00:00Z", "alice", null));
    }
    Path results = dir.resolve("analysis-results");
    // Not a result: left alone.
    Files.writeString(results.resolve("notes.txt"), "keep");
    java.nio.file.attribute.FileTime old = java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofHours(3)));
    for (String name : List.of("an-kept.json", "an-gone.json", "notes.txt")) Files.setLastModifiedTime(results.resolve(name), old);

    // "an-new" has no analysis in this list either, but was written a moment ago: its analysis may be newer than the list.
    assertThat(store.removeOrphans(() -> java.util.Set.of("an-kept"))).isEqualTo(1);
    try (var files = Files.list(results)) {
      assertThat(files.map(p -> p.getFileName().toString())).containsExactlyInAnyOrder("an-kept.json", "an-new.json", "notes.txt");
    }
    assertThat(store.load("an-gone")).isNull();
    assertThat(store.load("an-kept").ranBy()).isEqualTo("alice");
    // Nothing stored, nothing asked.
    assertThat(store.removeOrphans(() -> java.util.Set.of("an-kept", "an-new"))).isZero();

    // Found in review: no analysis at all is also what a configuration that did not load looks like.
    // The start-up sweep then removed every stored result; it removes none.
    Files.setLastModifiedTime(results.resolve("an-kept.json"), old);
    assertThat(AnalysisResultCleanup.sweep(store, java.util.Set::of)).isZero();
    assertThat(store.load("an-kept").ranBy()).isEqualTo("alice");
    assertThat(AnalysisResultCleanup.sweep(store, () -> java.util.Set.of("an-other"))).isEqualTo(1);
    assertThat(store.load("an-kept")).isNull();
  }
}
