package com.winllc.dsp.webhooks;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The webhook outbox and delivery log. Alone, {@link FileDeliveries} (the data directory); with the
 * shared database, {@link JdbcDeliveries}, where each due delivery is claimed by one replica.
 */
public interface Deliveries {
  /** pending: waiting for its next attempt; delivered; failed: out of attempts, or cancelled. */
  String PENDING = "pending";
  String DELIVERED = "delivered";
  String FAILED = "failed";

  record Delivery(String id, String webhookId, String eventId, String eventType, String payload, String status, int attempts,
      Instant nextAttemptAt, Instant createdAt, Instant lastAttemptAt, Integer lastStatus, String lastError, Instant deliveredAt) {

    Delivery attempted(Instant at, Integer statusCode, String error, String newStatus, Instant next) {
      return new Delivery(id, webhookId, eventId, eventType, payload, newStatus, attempts, next, createdAt, at, statusCode, error,
          DELIVERED.equals(newStatus) ? at : deliveredAt);
    }
  }

  /** Queues deliveries; returns how many were accepted (a full outbox refuses the rest). */
  int enqueue(List<Delivery> deliveries);

  /** Writes changes kept in memory to storage (the file store batches its writes). */
  default void flush() {}

  /**
   * Due pending deliveries, each counted as an attempt and leased until {@code now + lease} (another
   * replica, or this one after a restart, retries it after that if no outcome was recorded).
   */
  default List<Delivery> claim(Instant now, int limit, Duration lease) {
    return claim(now, limit, lease, Set.of());
  }

  /**
   * As {@link #claim(Instant, int, Duration)}, oldest due first, leaving the deliveries of the
   * webhooks in {@code skip} alone (not claimed, not counted): those a delivery run is done with.
   */
  List<Delivery> claim(Instant now, int limit, Duration lease, Set<String> skip);

  /**
   * The receiver of a webhook gave no answer: none of the webhook's deliveries is claimed before
   * {@code until}. A hold is only ever made longer. One small write, however many deliveries wait
   * (P2-CLU-01): the back-off used to be written onto every waiting delivery, at every attempt.
   */
  void hold(String webhookId, Instant until);

  /** Until when a webhook is held; null when it is not. */
  Instant heldUntil(String webhookId);

  /** Ends a webhook's hold: its deliveries are tried again from the next run on. */
  void release(String webhookId);

  /** Records an attempt's outcome. */
  void record(Delivery delivery);

  /**
   * Records an attempt that got no answer, for a delivery that goes on waiting with its place in
   * line: it is due at once, so it is the first of its webhook to be tried when the hold on the
   * webhook ends, its attempts go on counting, and with them the back-off grows. (Were it to wait
   * for a time of its own, an untried delivery would be first each time, at the first step.)
   */
  void recordInPlace(Delivery delivery);

  /** The most recent deliveries of a webhook, newest first. */
  List<Delivery> recent(String webhookId, int limit);

  /** Deliveries cancelled or expired per call at most: one bounded statement each. */
  int BATCH = 5000;

  /**
   * Marks up to {@code limit} of a webhook's pending deliveries failed (it was deleted or
   * disabled): those created up to {@code createdUntil}, or all of them when that is null. Returns
   * how many; fewer than the limit means none is left.
   */
  int cancel(String webhookId, String reason, Instant createdUntil, int limit);

  /** Marks all of a webhook's pending deliveries failed and ends its hold. */
  default void cancel(String webhookId, String reason) {
    while (cancel(webhookId, reason, null, BATCH) >= BATCH) {
      // the next batch
    }
    release(webhookId);
  }

  /**
   * Marks up to {@code limit} pending deliveries created before {@code createdBefore} failed: they
   * waited too long. Returns how many, per webhook. Where several replicas send, one whose next
   * attempt is within {@code inFlight} from now is passed over: it may be leased by a replica that
   * is sending it this moment, whose result would be lost (a later pass finds it).
   */
  Map<String, Integer> expire(Instant createdBefore, String reason, int limit, Duration inFlight);

  /** Forgets finished deliveries created before {@code before}, and holds that are over. */
  void purge(Instant before);

  /** What waits for one webhook. */
  record Backlog(String webhookId, long deliveries, long characters) {}

  /** The webhook with the most deliveries waiting, where the outbox keeps count (else null). */
  default Backlog largest() {
    return null;
  }
}
