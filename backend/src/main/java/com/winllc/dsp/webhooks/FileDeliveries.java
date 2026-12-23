package com.winllc.dsp.webhooks;

import com.winllc.dsp.util.DurableFiles;
import com.winllc.dsp.util.LogSafe;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The outbox and delivery log of a single API instance: {@code webhook-deliveries.json} in the data
 * directory. Changes are kept in memory and written (atomically, the whole file) by {@link #flush},
 * which the delivery thread calls every couple of seconds and at shutdown, so an import of
 * thousands of rows doesn't rewrite the file per row; a crash loses at most the last seconds of
 * queued deliveries.
 *
 * <p>What may wait is bounded by size as well as by number (HOOK-02): at most
 * {@value #MAX_PENDING} deliveries and {@value #MAX_PENDING_CHARS} characters of payload; beyond
 * either, new ones are refused (and reported). A count alone let a bulk import of small events be
 * refused at 10,000 while it allowed 10,000 large membership events to fill the heap. Of the
 * finished deliveries the {@value #KEEP_FINISHED} that finished last are kept (and none past the
 * retention).
 *
 * <p>Pending and finished deliveries are kept apart, by id, with running totals, so queueing,
 * claiming and recording don't go through every delivery each time (HOOK-06).
 *
 * <p>The limits are shared out (P2-CLU-02): where more than one webhook is enabled, a webhook's
 * waiting deliveries are refused once they would take more than is still free, so one webhook
 * holds at most half of each limit, two at most three quarters, and there is always room for the
 * others. One dead receiver used to fill the outbox, and every webhook's new events were dropped
 * for as long as it stayed enabled. And the file is written outside the store's lock, from a copy
 * of the lists taken under it: a full outbox took 0.7 s to write, during which the request
 * threads that queue a change's deliveries waited.
 *
 * <p>A receiver's back-off (a hold on its webhook) is kept in memory only: after a restart each
 * webhook's first delivery in line is tried once, and a receiver that still gives no answer is
 * held again, at the step its delivery's attempts say.
 */
public class FileDeliveries implements Deliveries {
  private static final Logger log = LoggerFactory.getLogger(FileDeliveries.class);
  static final String FILE = "webhook-deliveries.json";
  static final int KEEP_FINISHED = 2000;
  static final int MAX_PENDING = 100_000;
  /** About 32 MB of payload waiting at most (payloads are mostly ASCII JSON). */
  static final long MAX_PENDING_CHARS = 32L * 1024 * 1024;

  private final Path file;
  private final JsonMapper mapper;
  /** Pending deliveries in the order they were queued. */
  private final Map<String, Delivery> pending = new LinkedHashMap<>();
  /** Finished deliveries in the order they finished. */
  private final Map<String, Delivery> finished = new LinkedHashMap<>();
  /** Characters of payload of the pending deliveries. */
  private long pendingChars;
  /** Per webhook: how many of its deliveries wait, and their characters of payload. */
  private final Map<String, long[]> waiting = new HashMap<>();
  /** Webhooks whose receiver gave no answer: until when none of their deliveries is claimed. */
  private final Map<String, Instant> holds = new HashMap<>();
  private boolean dirty;
  /** Held while the file is written: one writer at a time, and never an older state over a newer one. */
  private final Object writing = new Object();
  private int maxPending = MAX_PENDING;
  private long maxPendingChars = MAX_PENDING_CHARS;
  /** How many webhooks are enabled: with one, there is nobody to keep room for. */
  private volatile IntSupplier webhooks = () -> 1;

  public FileDeliveries(Path file, JsonMapper mapper) {
    this.file = file;
    this.mapper = mapper;
    if (Files.exists(file)) {
      try {
        List<Delivery> stored = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), new TypeReference<List<Delivery>>() {});
        // Finished ones in the order they finished, as far as the file tells.
        stored.stream().filter(d -> !PENDING.equals(d.status()))
            .sorted(Comparator.comparing(FileDeliveries::finishedAt)).forEach(d -> finished.put(d.id(), d));
        stored.stream().filter(d -> PENDING.equals(d.status())).forEach(this::addPending);
      } catch (IOException | RuntimeException e) {
        log.error("Could not read the webhook deliveries in {}: {}", file, LogSafe.of(e.getMessage()));
      }
    }
  }

  private static Instant finishedAt(Delivery d) {
    return d.lastAttemptAt() != null ? d.lastAttemptAt() : d.createdAt();
  }

  private static long chars(Delivery d) {
    return d.payload() == null ? 0 : d.payload().length();
  }

  private void addPending(Delivery d) {
    Delivery before = pending.put(d.id(), d);
    if (before != null) count(before, -1);
    count(d, 1);
  }

  private Delivery removePending(String id) {
    Delivery before = pending.remove(id);
    if (before != null) count(before, -1);
    return before;
  }

  private void count(Delivery d, int sign) {
    pendingChars += sign * chars(d);
    long[] own = waiting.computeIfAbsent(d.webhookId(), k -> new long[2]);
    own[0] += sign;
    own[1] += sign * chars(d);
    if (own[0] <= 0) waiting.remove(d.webhookId());
  }

  /** How many webhooks are enabled, asked at each queueing (outside the store's lock). */
  public void webhooks(IntSupplier enabled) {
    this.webhooks = enabled;
  }

  /** For tests. */
  void maxPending(int max) {
    this.maxPending = max;
  }

  /** For tests. */
  void maxPendingChars(long max) {
    this.maxPendingChars = max;
  }

  private void save() {
    dirty = true;
  }

  @Override
  public void flush() {
    synchronized (writing) {
      List<Delivery> all;
      synchronized (this) {
        if (!dirty) return;
        dirty = false;
        // The deliveries themselves never change (a change puts another in its place), so a copy of the lists is the state.
        all = new ArrayList<>(finished.size() + pending.size());
        all.addAll(finished.values());
        all.addAll(pending.values());
      }
      try {
        // Streamed to the file: no copy of the whole outbox as one string first.
        write(all);
      } catch (IOException | RuntimeException e) {
        synchronized (this) {
          dirty = true;
        }
        log.error("Could not store the webhook deliveries in {}: {}", file, LogSafe.of(e.getMessage()));
      }
    }
  }

  /** Writes the file (overridden in tests, to hold a write up). */
  void write(List<Delivery> all) throws IOException {
    DurableFiles.write(file, out -> mapper.writeValue(out, all), DurableFiles.Option.OWNER_ONLY);
  }

  @Override
  public int enqueue(List<Delivery> deliveries) {
    if (deliveries.isEmpty()) return 0;
    boolean shared = webhooks.getAsInt() > 1;
    synchronized (this) {
      int accepted = 0;
      for (Delivery d : deliveries) {
        boolean known = pending.containsKey(d.id()) || finished.containsKey(d.id());
        if (!PENDING.equals(d.status())) {
          if (!known) finished.put(d.id(), d);
        } else if (!known) {
          // Refused, and the next looked at: it may be another webhook's.
          if (!room(d, shared)) continue;
          addPending(d);
        }
        accepted++;
      }
      trim();
      if (accepted > 0) save();
      return accepted;
    }
  }

  /** Whether one more delivery may wait: the outbox isn't full, and its webhook leaves the others as much as it holds itself. */
  private boolean room(Delivery d, boolean shared) {
    long free = maxPending - pending.size();
    long freeChars = maxPendingChars - pendingChars;
    if (free < 1 || chars(d) > freeChars) return false;
    if (!shared) return true;
    long[] own = waiting.get(d.webhookId());
    return own == null || (own[0] + 1 <= free && own[1] + chars(d) <= freeChars);
  }

  @Override
  public synchronized Backlog largest() {
    Backlog most = null;
    for (Map.Entry<String, long[]> e : waiting.entrySet()) {
      if (most == null || e.getValue()[0] > most.deliveries()) most = new Backlog(e.getKey(), e.getValue()[0], e.getValue()[1]);
    }
    return most;
  }

  @Override
  public synchronized List<Delivery> claim(Instant now, int limit, Duration lease, Set<String> skip) {
    List<Delivery> out = new ArrayList<>();
    for (Map.Entry<String, Delivery> e : pending.entrySet()) {
      if (out.size() >= limit) break;
      Delivery d = e.getValue();
      if (d.nextAttemptAt().isAfter(now) || skip.contains(d.webhookId())) continue;
      Instant held = holds.get(d.webhookId());
      if (held != null && held.isAfter(now)) continue;
      Delivery claimed = new Delivery(d.id(), d.webhookId(), d.eventId(), d.eventType(), d.payload(), d.status(), d.attempts() + 1,
          now.plus(lease), d.createdAt(), d.lastAttemptAt(), d.lastStatus(), d.lastError(), d.deliveredAt());
      e.setValue(claimed);
      out.add(claimed);
    }
    if (!out.isEmpty()) save();
    return out;
  }

  @Override
  public synchronized void hold(String webhookId, Instant until) {
    holds.merge(webhookId, until, (before, now) -> now.isAfter(before) ? now : before);
  }

  @Override
  public synchronized Instant heldUntil(String webhookId) {
    Instant until = holds.get(webhookId);
    return until != null && until.isAfter(Instant.now()) ? until : null;
  }

  @Override
  public synchronized void release(String webhookId) {
    holds.remove(webhookId);
  }

  @Override
  public synchronized void recordInPlace(Delivery d) {
    if (!pending.containsKey(d.id())) return;
    // It keeps its place in the map, and is due as it was when it was first queued.
    addPending(new Delivery(d.id(), d.webhookId(), d.eventId(), d.eventType(), d.payload(), PENDING, d.attempts(), d.createdAt(), d.createdAt(),
        d.lastAttemptAt(), d.lastStatus(), d.lastError(), d.deliveredAt()));
    save();
  }

  @Override
  public synchronized void record(Delivery delivery) {
    if (PENDING.equals(delivery.status())) {
      // Only a delivery still waiting is updated: one already finished stays as it finished.
      if (!pending.containsKey(delivery.id())) return;
      addPending(delivery);
    } else {
      boolean known = removePending(delivery.id()) != null || finished.remove(delivery.id()) != null;
      if (!known) return;
      finished.put(delivery.id(), delivery);
      trim();
    }
    save();
  }

  @Override
  public synchronized List<Delivery> recent(String webhookId, int limit) {
    List<Delivery> out = new ArrayList<>();
    for (Delivery d : finished.values()) if (d.webhookId().equals(webhookId)) out.add(d);
    for (Delivery d : pending.values()) if (d.webhookId().equals(webhookId)) out.add(d);
    out.sort(Comparator.comparing(Delivery::createdAt).reversed());
    return out.size() > limit ? List.copyOf(out.subList(0, limit)) : out;
  }

  @Override
  public synchronized int cancel(String webhookId, String reason, Instant createdUntil, int limit) {
    return fail(d -> d.webhookId().equals(webhookId) && (createdUntil == null || !d.createdAt().isAfter(createdUntil)), reason, limit).values()
        .stream().mapToInt(Integer::intValue).sum();
  }

  @Override
  public synchronized Map<String, Integer> expire(Instant createdBefore, String reason, int limit, Duration inFlight) {
    // One process, whose runs and expiry passes take turns: nothing is being sent while this runs.
    return fail(d -> d.createdAt().isBefore(createdBefore), reason, limit);
  }

  /** Marks up to {@code limit} of the pending deliveries that match failed; how many, per webhook. */
  private Map<String, Integer> fail(java.util.function.Predicate<Delivery> which, String reason, int limit) {
    Instant now = Instant.now();
    List<Delivery> failed = new ArrayList<>();
    for (Delivery d : pending.values()) {
      if (failed.size() >= limit) break;
      if (which.test(d)) failed.add(d.attempted(now, null, reason, FAILED, d.nextAttemptAt()));
    }
    Map<String, Integer> perWebhook = new HashMap<>();
    for (Delivery d : failed) {
      removePending(d.id());
      finished.put(d.id(), d);
      perWebhook.merge(d.webhookId(), 1, Integer::sum);
    }
    if (!failed.isEmpty()) {
      trim();
      save();
    }
    return perWebhook;
  }

  @Override
  public synchronized void purge(Instant before) {
    if (finished.values().removeIf(d -> d.createdAt().isBefore(before))) save();
    Instant now = Instant.now();
    holds.values().removeIf(until -> !until.isAfter(now));
  }

  /** Keeps the {@value #KEEP_FINISHED} deliveries that finished last. */
  private void trim() {
    Iterator<Delivery> oldest = finished.values().iterator();
    while (finished.size() > KEEP_FINISHED && oldest.hasNext()) {
      oldest.next();
      oldest.remove();
    }
  }
}
