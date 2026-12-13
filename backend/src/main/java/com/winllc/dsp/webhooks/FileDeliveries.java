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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
  private boolean dirty;
  private int maxPending = MAX_PENDING;
  private long maxPendingChars = MAX_PENDING_CHARS;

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
    if (before != null) pendingChars -= chars(before);
    pendingChars += chars(d);
  }

  private Delivery removePending(String id) {
    Delivery before = pending.remove(id);
    if (before != null) pendingChars -= chars(before);
    return before;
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
  public synchronized void flush() {
    if (!dirty) return;
    dirty = false;
    try {
      List<Delivery> all = new ArrayList<>(finished.size() + pending.size());
      all.addAll(finished.values());
      all.addAll(pending.values());
      // Streamed to the file: no copy of the whole outbox as one string first.
      DurableFiles.write(file, out -> mapper.writeValue(out, all), DurableFiles.Option.OWNER_ONLY);
    } catch (IOException | RuntimeException e) {
      dirty = true;
      log.error("Could not store the webhook deliveries in {}: {}", file, LogSafe.of(e.getMessage()));
    }
  }

  @Override
  public synchronized int enqueue(List<Delivery> deliveries) {
    if (deliveries.isEmpty()) return 0;
    int accepted = 0;
    for (Delivery d : deliveries) {
      boolean known = pending.containsKey(d.id()) || finished.containsKey(d.id());
      if (!PENDING.equals(d.status())) {
        if (!known) finished.put(d.id(), d);
      } else {
        if (pending.size() >= maxPending || pendingChars + chars(d) > maxPendingChars) break;
        if (!known) addPending(d);
      }
      accepted++;
    }
    trim();
    if (accepted > 0) save();
    return accepted;
  }

  @Override
  public synchronized List<Delivery> claim(Instant now, int limit, Duration lease, Set<String> skip) {
    List<Delivery> out = new ArrayList<>();
    for (Map.Entry<String, Delivery> e : pending.entrySet()) {
      if (out.size() >= limit) break;
      Delivery d = e.getValue();
      if (d.nextAttemptAt().isAfter(now) || skip.contains(d.webhookId())) continue;
      Delivery claimed = new Delivery(d.id(), d.webhookId(), d.eventId(), d.eventType(), d.payload(), d.status(), d.attempts() + 1,
          now.plus(lease), d.createdAt(), d.lastAttemptAt(), d.lastStatus(), d.lastError(), d.deliveredAt());
      e.setValue(claimed);
      out.add(claimed);
    }
    if (!out.isEmpty()) save();
    return out;
  }

  @Override
  public synchronized int postpone(String webhookId, String triedId, Instant until) {
    // The tried delivery, recorded as waiting until {@code until}, is not moved: nothing to align to here.
    int moved = 0;
    for (Map.Entry<String, Delivery> e : pending.entrySet()) {
      Delivery d = e.getValue();
      if (d.webhookId().equals(webhookId) && !d.id().equals(triedId) && d.nextAttemptAt().isBefore(until)) {
        e.setValue(new Delivery(d.id(), d.webhookId(), d.eventId(), d.eventType(), d.payload(), d.status(), d.attempts(), until, d.createdAt(),
            d.lastAttemptAt(), d.lastStatus(), d.lastError(), d.deliveredAt()));
        moved++;
      }
    }
    if (moved > 0) save();
    return moved;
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
  public synchronized void cancel(String webhookId, String reason) {
    Instant now = Instant.now();
    List<Delivery> cancelled = new ArrayList<>();
    for (Delivery d : pending.values()) {
      if (d.webhookId().equals(webhookId)) cancelled.add(d.attempted(now, null, reason, FAILED, d.nextAttemptAt()));
    }
    for (Delivery d : cancelled) {
      removePending(d.id());
      finished.put(d.id(), d);
    }
    if (!cancelled.isEmpty()) {
      trim();
      save();
    }
  }

  @Override
  public synchronized void purge(Instant before) {
    if (finished.values().removeIf(d -> d.createdAt().isBefore(before))) save();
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
