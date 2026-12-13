package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** AUD-07: a delivery thread that outlives stop() must not loop again after a restart, nor move the cursor back. */
class AuditForwarderTest {
  @TempDir Path dir;

  /** Sends nowhere. Its first send is stuck until released, ignoring interrupts, as a call stuck in the network is. */
  static final class StuckOnce extends AuditForwarder {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final Map<Thread, AtomicInteger> sends = new ConcurrentHashMap<>();
    volatile Thread first;

    StuckOnce(AuditStore store, AuditState state) {
      super("test", store, state, null);
    }

    @Override
    public String destination() {
      return "test://";
    }

    @Override
    protected void send(List<AuditStore.Stored> batch) {
      Thread self = Thread.currentThread();
      sends.computeIfAbsent(self, t -> new AtomicInteger()).incrementAndGet();
      if (first != null) return;
      first = self;
      entered.countDown();
      while (true) {
        try {
          if (release.await(10, TimeUnit.SECONDS)) return;
        } catch (InterruptedException ignored) {
          // stuck: an interrupt doesn't reach it
        }
      }
    }
  }

  @Test
  void aThreadThatOutlivedStopEndsAfterItsSendAndCannotMoveTheCursorBack() throws Exception {
    AuditLog log = AuditChainTest.newLog(dir.resolve("store"));
    log.event("auth.login").system().success(); // seq 1
    Files.createDirectories(dir.resolve("state"));
    AuditState state = new AuditState(dir.resolve("state"), AuditOutputsTest.MAPPER);
    StuckOnce f = new StuckOnce(log.store(), state);
    f.stopWaitMillis = 200;
    try {
      f.start();
      assertThat(f.entered.await(5, TimeUnit.SECONDS)).isTrue();
      Thread old = f.first;
      f.stop(); // returns although that thread is stuck
      assertThat(old.isAlive()).isTrue();

      for (int i = 0; i < 4; i++) log.event("auth.login").system().success(); // seq 2..5
      f.start();
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (state.cursor("test").seq() < 5 && System.nanoTime() < until) Thread.sleep(20);
      assertThat(state.cursor("test").seq()).isEqualTo(5);

      // The stuck send returns: its batch (seq 1) was delivered again, which is allowed, but the cursor stays.
      f.release.countDown();
      old.join(5_000);
      assertThat(old.isAlive()).as("the old delivery thread ended").isFalse();
      assertThat(state.cursor("test").seq()).isEqualTo(5);
      assertThat(f.sends.get(old).get()).as("sends by the old thread").isEqualTo(1);
    } finally {
      f.release.countDown();
      f.stop();
    }
  }

  @Test
  void theCursorOnlyMovesForward() throws Exception {
    Files.createDirectories(dir.resolve("state"));
    AuditState state = new AuditState(dir.resolve("state"), AuditOutputsTest.MAPPER);
    state.setCursor("splunk", 10, "2026-01-01T00:00:10Z");
    state.setCursor("splunk", 4, "2026-01-01T00:00:04Z");
    assertThat(state.cursor("splunk").seq()).isEqualTo(10);
    state.setCursor("splunk", 12, "2026-01-01T00:00:12Z");
    assertThat(new AuditState(dir.resolve("state"), AuditOutputsTest.MAPPER).cursor("splunk").seq()).isEqualTo(12);
  }
}
