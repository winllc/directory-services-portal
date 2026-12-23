package com.winllc.dsp.audit;

import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes stored events to the outputs (the {@code ens.audit} logger: stdout and the rolling file)
 * on a thread of its own, in the order they are submitted, which the stores keep to seq order. An
 * output that is slow or blocked (a stalled container log driver) no longer holds up the store's
 * writer, and with it every audited action (AUD-09).
 *
 * <p>It holds up to {@link #CAPACITY} events. When an output has been blocked that long, further
 * events are not written to it and are counted ({@code ens.audit.output.dropped}); they are still
 * stored, and the forwarders and the pull API deliver them from the store.
 */
final class AuditEmitter {
  private static final Logger log = LoggerFactory.getLogger(AuditEmitter.class);
  static final int CAPACITY = 10_000;
  private static final long DROP_LOG_EVERY_NANOS = Duration.ofMinutes(1).toNanos();

  private final BlockingQueue<String> queue;
  private final Consumer<String> sink;
  private final Runnable onDrop;
  private final AtomicLong submitted = new AtomicLong();
  private final AtomicLong written = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private volatile long lastDropLog = System.nanoTime() - DROP_LOG_EVERY_NANOS;
  private volatile java.time.Instant lastDropAt;
  private final Thread thread;
  private volatile boolean closed;

  AuditEmitter(Consumer<String> sink, Runnable onDrop) {
    this(sink, onDrop, CAPACITY);
  }

  AuditEmitter(Consumer<String> sink, Runnable onDrop, int capacity) {
    this.queue = new ArrayBlockingQueue<>(capacity);
    this.sink = sink;
    this.onDrop = onDrop;
    this.thread = Thread.ofPlatform().name("ens-audit-output").daemon().start(this::run);
  }

  /** Queues a line for the outputs; never blocks. */
  void submit(String line) {
    if (closed) {
      // The thread has ended (the application is closing): written here, by the caller.
      submitted.incrementAndGet();
      write(line);
      return;
    }
    if (queue.offer(line)) {
      submitted.incrementAndGet();
      // Closed between the check and the offer: the thread may have seen the queue empty and gone.
      if (closed) drain();
      return;
    }
    long n = dropped.incrementAndGet();
    lastDropAt = java.time.Instant.now();
    try {
      onDrop.run();
    } catch (RuntimeException e) {
      log.debug("Could not count a dropped audit output line: {}", e.getMessage());
    }
    long now = System.nanoTime();
    if (now - lastDropLog >= DROP_LOG_EVERY_NANOS) {
      lastDropLog = now;
      log.error("The audit outputs (stdout, ENS_AUDIT_FILE) are blocked: {} events were not written to them ({} queued). They are"
          + " stored; forwarders and the pull API deliver them from the store", n, queue.size());
    }
  }

  /** Events not written to the outputs because they were blocked. */
  long dropped() {
    return dropped.get();
  }

  /** Lines waiting to be written. */
  int queued() {
    return queue.size();
  }

  /** When a line was last dropped, or null. */
  java.time.Instant lastDropAt() {
    return lastDropAt;
  }

  /** Waits until the lines queued before the call are written; false when {@code timeout} passes first. */
  boolean flush(Duration timeout) {
    long target = submitted.get();
    long until = System.nanoTime() + timeout.toNanos();
    while (written.get() < target) {
      if (System.nanoTime() > until) return false;
      LockSupport.parkNanos(1_000_000);
    }
    return true;
  }

  /**
   * Ends the thread once what is queued is written, waiting for that for {@code timeout} at most.
   * A line submitted afterwards is written by its caller. Without this, every application context
   * closed in a JVM left its thread behind (P2-TEST-14); a JVM with one context ends with it anyway.
   */
  void close(Duration timeout) {
    closed = true;
    thread.interrupt();
    try {
      thread.join(Math.max(1, timeout.toMillis()));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void run() {
    for (;;) {
      String line;
      try {
        // Once closed: what is left, then the end.
        line = closed ? queue.poll() : queue.take();
      } catch (InterruptedException e) {
        continue; // the loop looks at "closed" again
      }
      if (line == null) return;
      write(line);
    }
  }

  private void drain() {
    for (String line; (line = queue.poll()) != null; ) write(line);
  }

  private void write(String line) {
    try {
      sink.accept(line);
    } catch (Throwable e) {
      // P2-AUD-11: an Error from an appender ended the output thread, and every line after it was dropped.
      log.error("Could not write an audit event to the outputs: {}", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
    } finally {
      written.incrementAndGet();
    }
  }
}
