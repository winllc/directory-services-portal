package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The file store's write path (AUD-09): the month's file stays open, appends share their syncs,
 * and only synced events count, in seq order. The outputs are written on a thread of their own,
 * so a blocked stdout does not hold up the store.
 */
class AuditGroupCommitTest {
  @TempDir Path dir;

  static AuditEvent event(int i) {
    return AuditChainTest.event("system.started", String.format(Locale.ROOT, "2026-01-01T00:00:%02d.%03dZ", (i / 1000) % 60, i % 1000));
  }

  /** A store whose syncs are counted and take {@code millis}, as on network storage. */
  static class SlowSyncs extends FileAuditStore {
    final AtomicInteger syncs = new AtomicInteger();
    volatile long millis;

    SlowSyncs(Path dir, long millis) {
      super(dir);
      this.millis = millis;
    }

    @Override
    void sync(FileChannel ch) throws IOException {
      super.sync(ch);
      syncs.incrementAndGet();
      try {
        Thread.sleep(millis);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  @Test
  void concurrentAppendsShareSyncsAndStayInOrder() throws Exception {
    SlowSyncs store = new SlowSyncs(dir, 2);
    List<Long> emitted = new CopyOnWriteArrayList<>();
    int threads = 16;
    int each = 50;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Future<?>> done = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      int base = t * each;
      done.add(pool.submit(() -> {
        for (int i = 0; i < each; i++) store.append(event(base + i), s -> emitted.add(s.seq()));
        return null;
      }));
    }
    for (Future<?> f : done) f.get(60, TimeUnit.SECONDS);
    pool.shutdown();

    int total = threads * each;
    assertThat(store.headSeq()).isEqualTo(total);
    assertThat(emitted).as("the outputs get every event once, in seq order").hasSize(total).isSorted();
    assertThat(emitted.get(0)).isEqualTo(1L);
    assertThat(store.syncs.get()).as("syncs shared between appends").isLessThan(total / 2);
    AuditStore.Verification v = store.verify();
    assertThat(v.intact()).as(v.problem()).isTrue();
    assertThat(v.checked()).isEqualTo(total);
    assertThat(new FileAuditStore(dir).headSeq()).as("all on disk").isEqualTo(total);
  }

  @Test
  void onlySyncedEventsAreSeen() throws Exception {
    CountDownLatch syncing = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    boolean[] hold = {false};
    FileAuditStore store = new FileAuditStore(dir) {
      @Override
      void sync(FileChannel ch) throws IOException {
        if (hold[0]) {
          syncing.countDown();
          try {
            release.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
        super.sync(ch);
      }
    };
    store.append(event(1), null);
    hold[0] = true;
    List<Long> emitted = new CopyOnWriteArrayList<>();
    ExecutorService pool = Executors.newSingleThreadExecutor();
    Future<AuditStore.Stored> second = pool.submit(() -> store.append(event(2), s -> emitted.add(s.seq())));
    assertThat(syncing.await(10, TimeUnit.SECONDS)).isTrue();
    // Written, not yet synced: not the head, not readable, not sent to the outputs.
    assertThat(store.headSeq()).isEqualTo(1);
    assertThat(store.readAfter(0, 10)).extracting(AuditStore.Stored::seq).containsExactly(1L);
    // Nor found by a search, which reads the file from its end (P2-AUD-12: it was).
    List<Long> found = new ArrayList<>();
    store.scanNewestFirst(null, s -> found.add(s.seq()));
    assertThat(found).containsExactly(1L);
    assertThat(emitted).isEmpty();
    release.countDown();
    assertThat(second.get(10, TimeUnit.SECONDS).seq()).isEqualTo(2);
    assertThat(store.headSeq()).isEqualTo(2);
    assertThat(emitted).containsExactly(2L);
    found.clear();
    store.scanNewestFirst(null, s -> found.add(s.seq()));
    assertThat(found).containsExactly(2L, 1L);
    pool.shutdown();
  }

  @Test
  void aFailedSyncRemovesWhatItCoveredAndTheChainGoesOn() throws Exception {
    boolean[] fail = {false};
    FileAuditStore store = new FileAuditStore(dir) {
      @Override
      void sync(FileChannel ch) throws IOException {
        if (fail[0]) {
          fail[0] = false;
          throw new IOException("Input/output error");
        }
        super.sync(ch);
      }
    };
    store.append(event(1), null);
    fail[0] = true;
    assertThatThrownBy(() -> store.append(event(2), null)).isInstanceOf(IOException.class).hasMessageContaining("synced");
    assertThat(store.lastWriteFailure()).isNotNull();
    assertThat(store.headSeq()).isEqualTo(1);
    AuditStore.Stored next = store.append(event(3), null);
    assertThat(next.seq()).as("the removed event's seq is used again").isEqualTo(2);
    assertThat(store.lastWriteFailure()).isNull();

    AuditStore.Verification v = store.verify();
    assertThat(v.intact()).as(v.problem()).isTrue();
    assertThat(v.checked()).isEqualTo(2);
    assertThat(v.unreadableLines()).isZero();
    assertThat(String.join("\n", Files.readAllLines(dir.resolve("audit-2026-01.jsonl")))).doesNotContain(event(2).time());
  }

  @Test
  void aFileRemovedBehindTheStoresBackIsOpenedAgain() throws Exception {
    FileAuditStore store = new FileAuditStore(dir);
    store.append(event(1), null);
    Path file = dir.resolve("audit-2026-01.jsonl");
    Files.delete(file);
    store.append(event(2), null);
    assertThat(file).exists();
    assertThat(Files.readAllLines(file)).hasSize(1).first().asString().contains("\"seq\":2");
  }

  @Test
  void closingSyncsAndTheNextAppendOpensTheFileAgain() throws Exception {
    FileAuditStore store = new FileAuditStore(dir);
    store.append(event(1), null);
    store.close();
    store.append(event(2), null);
    store.close();
    assertThat(new FileAuditStore(dir).verify().checked()).isEqualTo(2);
  }

  @Test
  void aBlockedOutputHoldsNothingUp() throws Exception {
    CountDownLatch taken = new CountDownLatch(1);
    CountDownLatch blocked = new CountDownLatch(1);
    List<String> written = new CopyOnWriteArrayList<>();
    AtomicInteger dropped = new AtomicInteger();
    AuditEmitter outputs = new AuditEmitter(line -> {
      taken.countDown();
      try {
        blocked.await(30, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      written.add(line);
    }, dropped::incrementAndGet, 50);
    FileAuditStore store = new FileAuditStore(dir);
    long start = System.nanoTime();
    store.append(event(1), s -> outputs.submit(s.line()));
    // The first line is with the blocked output before the rest arrive: the counts below are then
    // exact, however fast the appends are (on a memory-backed temp directory the other 59 could
    // be queued before the output's thread had taken the first, and 10 were dropped; P2-TEST-06).
    assertThat(taken.await(10, TimeUnit.SECONDS)).as("the output took the first line").isTrue();
    for (int i = 2; i <= 60; i++) store.append(event(i), s -> outputs.submit(s.line()));
    long millis = (System.nanoTime() - start) / 1_000_000;
    assertThat(millis).as("60 appends with stdout blocked").isLessThan(5_000);
    assertThat(store.headSeq()).isEqualTo(60);
    assertThat(outputs.flush(Duration.ofMillis(100))).isFalse();
    // One line is with the blocked output, 50 are queued: the rest are counted, not waited for.
    assertThat(dropped.get()).isEqualTo(9);
    assertThat(outputs.dropped()).isEqualTo(9);

    blocked.countDown();
    assertThat(outputs.flush(Duration.ofSeconds(10))).isTrue();
    assertThat(written).hasSize(51);
    List<Long> seqs = written.stream().map(l -> AuditStore.parse(l).seq()).toList();
    assertThat(seqs).isSorted().startsWith(1L, 2L, 3L);
  }

  /** P2-AUD-11: what the status page shows for stdout and the file comes from these. */
  @Test
  void theOutputQueueSaysWhatWaitsAndWhatWasDropped() throws Exception {
    CountDownLatch taken = new CountDownLatch(1);
    CountDownLatch blocked = new CountDownLatch(1);
    AuditEmitter outputs = new AuditEmitter(line -> {
      taken.countDown();
      try {
        blocked.await(30, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }, () -> {}, 2);
    assertThat(outputs.dropped()).isZero();
    assertThat(outputs.lastDropAt()).isNull();
    outputs.submit("1");
    assertThat(taken.await(10, TimeUnit.SECONDS)).isTrue();
    for (int i = 2; i <= 6; i++) outputs.submit(String.valueOf(i));
    // One line is with the blocked output, two wait, three were dropped.
    assertThat(outputs.queued()).isEqualTo(2);
    assertThat(outputs.dropped()).isEqualTo(3);
    assertThat(outputs.lastDropAt()).isNotNull();
    blocked.countDown();
    assertThat(outputs.flush(Duration.ofSeconds(10))).isTrue();
    assertThat(outputs.queued()).isZero();
    outputs.close(Duration.ofSeconds(5));
  }

  /** P2-AUD-11: an Error from an appender ended the writing thread; every later line was then dropped. */
  @Test
  void anErrorFromAnOutputDoesNotStopTheLinesAfterIt() throws Exception {
    List<String> written = new CopyOnWriteArrayList<>();
    AuditEmitter outputs = new AuditEmitter(line -> {
      if (line.equals("2")) throw new AssertionError("appender failed");
      written.add(line);
    }, () -> {}, 10);
    for (int i = 1; i <= 4; i++) outputs.submit(String.valueOf(i));
    // Before: the thread ended at line 2, and the flush timed out.
    assertThat(outputs.flush(Duration.ofSeconds(5))).isTrue();
    assertThat(written).containsExactly("1", "3", "4");
    assertThat(outputs.dropped()).isZero();
    outputs.close(Duration.ofSeconds(5));
  }

  /**
   * P2-TEST-14: an application that closes ends its output thread (each context closed in a JVM
   * left one behind). What was queued is written first, and a line audited later in the shutdown
   * is written by its caller, as before.
   */
  @Test
  void closingEndsTheThreadAfterWhatIsQueuedAndLaterLinesAreStillWritten() throws Exception {
    java.util.function.Supplier<Long> threads = () -> Thread.getAllStackTraces().keySet().stream()
        .filter(t -> t.getName().equals("ens-audit-output") && t.isAlive()).count();
    long before = threads.get();
    CountDownLatch taken = new CountDownLatch(1);
    CountDownLatch slow = new CountDownLatch(1);
    List<String> written = new CopyOnWriteArrayList<>();
    List<String> writers = new CopyOnWriteArrayList<>();
    AuditEmitter outputs = new AuditEmitter(line -> {
      taken.countDown();
      if (line.equals("1")) {
        try {
          slow.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      written.add(line);
      writers.add(Thread.currentThread().getName());
    }, () -> {}, 10);
    assertThat(threads.get()).isEqualTo(before + 1);
    outputs.submit("1");
    assertThat(taken.await(10, TimeUnit.SECONDS)).isTrue();
    outputs.submit("2");
    outputs.submit("3");
    // Closing while line 1 is being written and two wait: all three are written, then the thread ends.
    Thread closer = new Thread(() -> outputs.close(Duration.ofSeconds(10)));
    closer.start();
    slow.countDown();
    closer.join(15_000);
    assertThat(closer.isAlive()).isFalse();
    assertThat(written).containsExactly("1", "2", "3");
    assertThat(threads.get()).isEqualTo(before);

    outputs.submit("4");
    assertThat(written).containsExactly("1", "2", "3", "4");
    assertThat(writers.get(3)).isEqualTo(Thread.currentThread().getName());
    assertThat(outputs.flush(Duration.ofSeconds(1))).isTrue();
    assertThat(outputs.dropped()).isZero();
  }
}
