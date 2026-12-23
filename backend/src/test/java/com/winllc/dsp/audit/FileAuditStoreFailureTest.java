package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The file store when a thread is interrupted (P2-AUD-07) and when storage fails twice in a row (P2-AUD-10). */
class FileAuditStoreFailureTest {
  @TempDir Path dir;

  @AfterEach
  void clearInterrupt() {
    Thread.interrupted();
  }

  static AuditEvent event(int day) {
    return AuditChainTest.event("system.started", "2026-01-" + String.format("%02d", day) + "T00:00:00.000Z");
  }

  /**
   * P2-AUD-07: the open file is kept across appends, and a file channel used on a thread whose
   * interrupt flag is set closes itself. One such append failed, and then so did every later one
   * (the closed channel was kept) until a restart, while readiness stayed up.
   */
  @Test
  void anAppendOnAnInterruptedThreadIsStoredAndLeavesTheStoreWorking() throws Exception {
    FileAuditStore store = new FileAuditStore(dir);
    store.append(event(1), null);

    Thread.currentThread().interrupt();
    AuditStore.Stored onInterrupted;
    try {
      // Before: ClosedByInterruptException.
      onInterrupted = store.append(event(2), null);
    } finally {
      // The flag is the caller's: still set.
      assertThat(Thread.interrupted()).isTrue();
    }
    assertThat(onInterrupted.seq()).isEqualTo(2);

    // Before: ClosedChannelException, for this and every later event.
    assertThat(store.append(event(3), null).seq()).isEqualTo(3);
    AuditStore.Verification v = new FileAuditStore(dir).verify();
    assertThat(v.intact()).isTrue();
    assertThat(v.checked()).isEqualTo(3);
  }

  @Test
  void anInterruptDuringAWriteFailsThatEventOnly() throws Exception {
    boolean[] interrupt = {false};
    FileAuditStore store = new FileAuditStore(dir) {
      @Override
      void writeLine(Path file, String line) throws IOException {
        // The interrupt arrives while the event is being written: the channel closes itself.
        if (interrupt[0]) Thread.currentThread().interrupt();
        super.writeLine(file, line);
      }
    };
    store.append(event(1), null);
    interrupt[0] = true;
    assertThatThrownBy(() -> store.append(event(2), null)).isInstanceOf(IOException.class);
    assertThat(Thread.interrupted()).isTrue();
    interrupt[0] = false;

    // Before: the closed channel was kept, and every later append failed with ClosedChannelException.
    assertThat(store.append(event(3), null).seq()).isEqualTo(2);
    assertThat(store.append(event(4), null).seq()).isEqualTo(3);
    AuditStore.Verification v = new FileAuditStore(dir).verify();
    assertThat(v.intact()).isTrue();
    assertThat(v.checked()).isEqualTo(3);
    assertThat(v.unreadableLines()).isZero();
  }

  /**
   * P2-AUD-10: a sync fails, and so does cutting the lines it did not cover out of the file. The
   * cut failing was only logged: once storage answered again, the file was opened as it was and the
   * next event written after those lines, with the sequence number one of them has.
   */
  @Test
  void whenTheCutAfterAFailedSyncFailsTooNothingIsAppendedUntilItWorks() throws Exception {
    boolean[] failSync = {false};
    boolean[] failCut = {false};
    FileAuditStore store = new FileAuditStore(dir) {
      @Override
      void sync(FileChannel ch) throws IOException {
        if (failSync[0]) throw new IOException("Input/output error");
        super.sync(ch);
      }

      @Override
      boolean truncate(Path file, long size) {
        return !failCut[0] && super.truncate(file, size);
      }
    };
    for (int i = 1; i <= 3; i++) store.append(event(i), null);
    Path file = dir.resolve("audit-2026-01.jsonl");

    failSync[0] = true;
    failCut[0] = true;
    assertThatThrownBy(() -> store.append(event(4), null)).isInstanceOf(IOException.class).hasMessageContaining("could not be synced");
    // The event that was not stored is still in the file.
    assertThat(Files.readAllLines(file)).hasSize(4);

    // Storage syncs again, but the file still cannot be cut.
    failSync[0] = false;
    // Before: stored, as a second seq 4 behind the one that was not; the check then said "seq 4 is out of order" for good.
    assertThatThrownBy(() -> store.append(event(5), null)).isInstanceOf(IOException.class)
        .hasMessageContaining("holds events that were not stored and cannot be removed");
    assertThat(store.headSeq()).isEqualTo(3);
    assertThat(Files.readAllLines(file)).hasSize(4);

    // The cut works again: the leftover goes, and the chain continues from the last stored event.
    failCut[0] = false;
    AuditStore.Stored next = store.append(event(6), null);
    assertThat(next.seq()).isEqualTo(4);
    assertThat(next.time()).startsWith("2026-01-06");
    assertThat(Files.readAllLines(file)).hasSize(4);
    assertThat(store.verify().intact()).isTrue();
    AuditStore.Verification v = new FileAuditStore(dir).verify();
    assertThat(v.intact()).isTrue();
    assertThat(v.lastSeq()).isEqualTo(4);
  }

  /**
   * Found in review of the P2-AUD-07 fix: the interrupt reaches one writer during its write while
   * another writer's event is written but not yet synced. The first version of the fix closed the
   * channel and forgot which file it was: the other writer's append then failed (its sync could not
   * happen) but its line stayed in the file, and the next event was stored behind it with the same
   * sequence number.
   */
  @Test
  void anInterruptDuringAWriteLeavesNoOtherWritersUnstoredEventInTheFile() throws Exception {
    AtomicBoolean holdSync = new AtomicBoolean();
    AtomicBoolean interrupt = new AtomicBoolean();
    CountDownLatch inSync = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    FileAuditStore store = new FileAuditStore(dir) {
      @Override
      void sync(FileChannel ch) throws IOException {
        if (holdSync.compareAndSet(true, false)) {
          inSync.countDown();
          try {
            release.await(20, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            throw new IOException(e);
          }
        }
        super.sync(ch);
      }

      @Override
      void writeLine(Path file, String line) throws IOException {
        if (interrupt.compareAndSet(true, false)) Thread.currentThread().interrupt();
        super.writeLine(file, line);
      }
    };
    store.append(event(1), null);
    Path file = dir.resolve("audit-2026-01.jsonl");

    ExecutorService other = Executors.newSingleThreadExecutor();
    try {
      // The other writer: its event is written, and its sync is under way.
      holdSync.set(true);
      Future<AuditStore.Stored> second = other.submit(() -> store.append(event(2), null));
      assertThat(inSync.await(20, TimeUnit.SECONDS)).isTrue();
      assertThat(Files.readAllLines(file)).hasSize(2);

      // This writer is interrupted during its write: the channel both use closes itself.
      interrupt.set(true);
      assertThatThrownBy(() -> store.append(event(3), null)).isInstanceOf(IOException.class);
      assertThat(Thread.interrupted()).isTrue();
      release.countDown();

      // The other writer's event cannot be synced any more: its append fails, and its line is gone.
      assertThatThrownBy(() -> second.get(20, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(IOException.class);
      assertThat(Files.readAllLines(file)).hasSize(1);
    } finally {
      release.countDown();
      other.shutdownNow();
    }

    // Before: stored as a second seq 2, behind the line of the event that was reported as not stored.
    assertThat(store.append(event(4), null).seq()).isEqualTo(2);
    assertThat(store.append(event(5), null).seq()).isEqualTo(3);
    assertThat(Files.readAllLines(file)).hasSize(3);
    AuditStore.Verification v = new FileAuditStore(dir).verify();
    assertThat(v.intact()).as(String.valueOf(v)).isTrue();
    assertThat(v.checked()).isEqualTo(3);
    assertThat(v.unreadableLines()).isZero();
  }

  @Test
  void aFailedSyncWhoseCutWorksStillLetsTheNextEventIn() throws Exception {
    boolean[] failSync = {false};
    FileAuditStore store = new FileAuditStore(dir) {
      @Override
      void sync(FileChannel ch) throws IOException {
        if (failSync[0]) throw new IOException("Input/output error");
        super.sync(ch);
      }
    };
    store.append(event(1), null);
    failSync[0] = true;
    assertThatThrownBy(() -> store.append(event(2), null)).isInstanceOf(IOException.class);
    failSync[0] = false;
    assertThat(store.append(event(3), null).seq()).isEqualTo(2);
    assertThat(new FileAuditStore(dir).verify().intact()).isTrue();
  }
}
