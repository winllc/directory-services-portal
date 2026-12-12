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
}
