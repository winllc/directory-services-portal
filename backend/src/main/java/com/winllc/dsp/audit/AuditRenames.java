package com.winllc.dsp.audit;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/**
 * The renames recorded in the audit store ({@code details.previousDn}), kept between requests
 * (P2-AUD-04). An entry's History needs every name the entry has had. Each request used to read
 * the whole store for them before the search itself read it again, both inside one 20 s budget,
 * so on a long history the result was cut, or silently missed earlier names. Here the store is
 * read once, oldest first, and each later request reads only the events written since.
 *
 * <p>The first reading has a budget of its own (the caller's deadline is for this step alone);
 * when it runs out the names known so far are returned as incomplete, and the next request goes
 * on from where this one stopped. One request reads at a time: another that arrives meanwhile
 * waits {@link #waitNanos} at most and then answers from what is known so far, as incomplete, so
 * it does not hold one of the few search permits for the length of someone else's reading. The
 * map is started again when retention has pruned (so renames that are no longer in the store are
 * forgotten, as they were when each request read the store) or when the store is another one or
 * has gone back; the events retention is removing (up to its marker, which it records before it
 * deletes) are never read, so a search during a prune cannot keep them. One small entry is kept
 * per rename event, up to {@link #MAX_PAIRS}; past that the result is reported as incomplete.
 */
final class AuditRenames {
  /** Renames kept (each is two names of an entry); a store with more gives incomplete names. */
  static final int MAX_PAIRS = 50_000;
  /** Events read from the store at a time. */
  static final int PAGE = 2_000;

  /** The names of a target, and whether every recorded rename was known when they were followed. */
  record Names(Set<String> names, boolean complete) {}

  /** Read without the lock by a request that did not wait for the reader: values are never changed in place. */
  private final Map<String, List<String>> renamed = new ConcurrentHashMap<>();
  private final ReentrantLock reading = new ReentrantLock();
  /** How long a request waits for another one's reading before it answers from what is known. */
  long waitNanos = TimeUnit.SECONDS.toNanos(2);
  private AuditStore store;
  private AuditStore.PrunedThrough pruned;
  /** Every event up to this seq has been read. */
  private volatile long through;
  private int pairs;
  private volatile boolean full;

  /**
   * Every name {@code target} has had ({@link AuditSearch#nameKey}s), following the recorded
   * renames both ways. Reads the events written since the last call first, until
   * {@code deadlineNanos}.
   */
  Names names(AuditStore store, String target, long deadlineNanos, Function<String, JsonNode> parse) {
    boolean mine = false;
    try {
      mine = reading.tryLock(Math.max(0, Math.min(waitNanos, deadlineNanos - System.nanoTime())), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    try {
      // Not mine: another request is still reading the store; what it has read so far, as incomplete.
      boolean upToDate = mine && update(store, deadlineNanos, parse);
      Set<String> names = new HashSet<>();
      ArrayDeque<String> next = new ArrayDeque<>(List.of(AuditSearch.nameKey(target)));
      while (!next.isEmpty()) {
        String name = next.poll();
        if (names.add(name)) next.addAll(renamed.getOrDefault(name, List.of()));
      }
      return new Names(names, upToDate && !full);
    } finally {
      if (mine) reading.unlock();
    }
  }

  /** Reads the events after {@link #through}; false when the deadline passed before the head was reached. */
  private boolean update(AuditStore store, long deadlineNanos, Function<String, JsonNode> parse) {
    AuditStore.PrunedThrough prunedNow = store.prunedThrough();
    if (store != this.store || !Objects.equals(prunedNow, pruned) || store.headSeq() < through) {
      renamed.clear();
      this.store = store;
      pruned = prunedNow;
      // Retention records its marker before it deletes: events up to it may still be there, and are not read.
      through = prunedNow == null ? 0 : prunedNow.seq();
      pairs = 0;
      full = false;
    }
    while (true) {
      List<AuditStore.Stored> page = store.readAfter(through, PAGE);
      for (AuditStore.Stored s : page) {
        through = s.seq();
        if (!s.line().contains("\"previousDn\":")) continue;
        JsonNode n = parse.apply(s.line());
        String from = n == null ? null : AuditSearch.text(n.get("details"), "previousDn");
        String to = n == null ? null : AuditSearch.text(n.get("target"), "id");
        if (from == null || to == null) continue;
        if (pairs >= MAX_PAIRS) {
          full = true;
          continue;
        }
        pairs++;
        String a = AuditSearch.nameKey(from);
        String b = AuditSearch.nameKey(to);
        renamed.merge(a, List.of(b), AuditRenames::joined);
        renamed.merge(b, List.of(a), AuditRenames::joined);
      }
      // A page that is not full ended at the head: complete, even when the deadline passed while it was read.
      if (page.size() < PAGE) return true;
      if (System.nanoTime() > deadlineNanos) return false;
    }
  }

  private static List<String> joined(List<String> known, List<String> more) {
    List<String> all = new ArrayList<>(known.size() + more.size());
    all.addAll(known);
    all.addAll(more);
    return List.copyOf(all);
  }

  /** How many events have been read so far (for tests). */
  long through() {
    return through;
  }
}
