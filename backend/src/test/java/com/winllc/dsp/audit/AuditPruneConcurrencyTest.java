package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pruning the audit files while events are written and searched (AUD-01): appends no longer wait
 * for the whole scan and rewrite, only for the short step that puts the files in place.
 */
class AuditPruneConcurrencyTest {
  @TempDir Path dir;

  @Test
  void appendsAndSearchesGoOnWhileOldEventsArePruned() throws Exception {
    FileAuditStore store = new FileAuditStore(dir);
    List<AuditEvent> events = new ArrayList<>();
    for (int i = 0; i < 20_000; i++) events.add(AuditChainTest.event("system.started", "2026-01-15T00:00:00.000Z"));
    for (int i = 0; i < 20_000; i++) events.add(AuditChainTest.event("system.started", "2026-02-15T00:00:00.000Z"));
    for (int i = 0; i < 160_000; i++) events.add(AuditChainTest.event("system.started", "2026-03-15T00:00:00.000Z"));
    store.appendAll(events);
    long cut = 120_000; // January and February whole, and the first half of March

    AtomicBoolean pruning = new AtomicBoolean(true);
    AtomicLong slowest = new AtomicLong();
    AtomicLong appended = new AtomicLong();
    AtomicLong searches = new AtomicLong();
    AtomicReference<Throwable> failed = new AtomicReference<>();
    Thread appender = new Thread(() -> {
      try {
        while (pruning.get()) {
          long t = System.nanoTime();
          store.append(AuditChainTest.event("auth.login", "2026-03-20T00:00:00.000Z"), null);
          slowest.accumulateAndGet(System.nanoTime() - t, Math::max);
          appended.incrementAndGet();
          Thread.sleep(5);
        }
      } catch (Throwable e) {
        failed.set(e);
      }
    });
    Thread searcher = new Thread(() -> {
      try {
        while (pruning.get()) {
          long[] n = {0};
          store.scanNewestFirst(null, s -> ++n[0] < 20_000);
          searches.incrementAndGet();
          Thread.sleep(20);
        }
      } catch (Throwable e) {
        failed.set(e);
      }
    });
    appender.start();
    searcher.start();
    Thread.sleep(100);
    long started = System.nanoTime();
    AuditStore.Pruned p;
    try {
      p = store.prune(s -> s.seq() <= cut);
    } finally {
      pruning.set(false);
      appender.join(30_000);
      searcher.join(30_000);
    }
    long pruneMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    long slowestMillis = TimeUnit.NANOSECONDS.toMillis(slowest.get());
    System.out.printf("AUD-01 prune %d ms; %d appends, slowest %d ms; %d searches%n", pruneMillis, appended.get(), slowestMillis,
        searches.get());

    assertThat(failed.get()).isNull();
    assertThat(p.count()).isEqualTo(cut);
    assertThat(appended.get()).as("events were written while pruning").isGreaterThan(5);
    assertThat(slowestMillis).as("no append waited for the prune (it took " + pruneMillis + " ms)").isLessThan(500);

    assertThat(Files.exists(dir.resolve("audit-2026-01.jsonl"))).isFalse();
    assertThat(Files.exists(dir.resolve("audit-2026-02.jsonl"))).isFalse();
    assertThat(store.first().seq()).isEqualTo(cut + 1);
    long head = store.headSeq();
    assertThat(head).isEqualTo(200_000 + appended.get());
    long[] count = {0};
    long[] previous = {cut};
    store.scanOldestFirst(s -> {
      assertThat(s.seq()).isEqualTo(previous[0] + 1);
      previous[0] = s.seq();
      count[0]++;
      return true;
    });
    assertThat(count[0]).as("every event after the cut, the ones written while pruning included").isEqualTo(head - cut);
    assertThat(store.verify().intact()).isTrue();
    // Reads that seek by remembered offsets still find their events.
    assertThat(store.readAfter(cut + 50_000, 3)).extracting(AuditStore.Stored::seq).containsExactly(cut + 50_001, cut + 50_002, cut + 50_003);
    // And the store reopens on the files as they are now.
    assertThat(new FileAuditStore(dir).verify().intact()).isTrue();
  }

  @Test
  void aFileWithUnreadableLinesIsCopiedNotDeleted() throws Exception {
    FileAuditStore store = new FileAuditStore(dir);
    List<AuditEvent> events = new ArrayList<>();
    for (int i = 0; i < 5; i++) events.add(AuditChainTest.event("system.started", "2026-01-15T00:00:00.000Z"));
    for (int i = 0; i < 5; i++) events.add(AuditChainTest.event("system.started", "2026-02-15T00:00:00.000Z"));
    store.appendAll(events);
    Path january = dir.resolve("audit-2026-01.jsonl");
    Files.writeString(january, "not an event\n", java.nio.file.StandardOpenOption.APPEND);
    store = new FileAuditStore(dir);

    store.prune(s -> s.seq() <= 7);

    assertThat(Files.readAllLines(january)).containsExactly("not an event");
    assertThat(store.first().seq()).isEqualTo(8);
  }
}
