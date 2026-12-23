package com.winllc.dsp.webhooks;

import com.winllc.dsp.cluster.Cluster;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The outbox and delivery log in the shared database ({@code dsp_webhook_delivery}). Replicas claim
 * due deliveries with {@code FOR UPDATE SKIP LOCKED}, so each attempt is made by one replica.
 *
 * <p>When a delivery is due and how long a claim lasts are reckoned by the database's clock, not
 * the replica's (HOOK-03): a replica whose clock was behind used to claim deliveries before they
 * were due and lease them for less than an attempt takes, so another replica sent them too. And an
 * outcome is only recorded by the claim it belongs to: one that arrives after the lease ran out
 * and another replica claimed the delivery again (or after it was cancelled) is dropped.
 *
 * <p>A receiver's back-off is one row per webhook ({@code dsp_webhook_hold}), and the claim reads
 * each webhook's line from an index of the waiting deliveries (P2-CLU-01), so neither depends on
 * how many deliveries wait.
 */
public class JdbcDeliveries implements Deliveries {
  private static final String COLUMNS = "id, webhook_id, event_id, event_type, payload, status, attempts, next_attempt_at, created_at, "
      + "last_attempt_at, last_status, last_error, delivered_at";

  private final JdbcTemplate jdbc;

  public JdbcDeliveries(Cluster cluster) {
    this.jdbc = cluster.jdbc();
  }

  /** {@code now() + ?}, a number of milliseconds, in SQL. */
  private static final String NOW_PLUS = "now() + CAST(? AS double precision) * interval '1 millisecond'";

  private static Timestamp ts(Instant i) {
    return i == null ? null : Timestamp.from(i);
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp t = rs.getTimestamp(column);
    return t == null ? null : t.toInstant();
  }

  private static Delivery row(ResultSet rs, int i) throws SQLException {
    // wasNull() is about the column read last, so it is asked here, not after the other columns.
    int status = rs.getInt("last_status");
    Integer lastStatus = rs.wasNull() ? null : status;
    return new Delivery(rs.getString("id"), rs.getString("webhook_id"), rs.getString("event_id"), rs.getString("event_type"),
        rs.getString("payload"), rs.getString("status"), rs.getInt("attempts"), instant(rs, "next_attempt_at"), instant(rs, "created_at"),
        instant(rs, "last_attempt_at"), lastStatus, rs.getString("last_error"), instant(rs, "delivered_at"));
  }

  @Override
  public int enqueue(List<Delivery> deliveries) {
    if (deliveries.isEmpty()) return 0;
    // One batch, inside the audit event's transaction: a round trip per delivery held the audit lock longer.
    List<Object[]> rows = new ArrayList<>(deliveries.size());
    for (Delivery d : deliveries) {
      rows.add(new Object[] {d.id(), d.webhookId(), d.eventId(), d.eventType(), d.payload(), d.status(), d.attempts(), ts(d.nextAttemptAt()),
          ts(d.createdAt()), ts(d.lastAttemptAt()), d.lastStatus(), d.lastError(), ts(d.deliveredAt())});
    }
    // A delivery queued again after a failure part-way (the database went away) is not doubled.
    jdbc.batchUpdate("INSERT INTO dsp_webhook_delivery (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
        rows);
    return deliveries.size();
  }

  /**
   * The webhooks that have a delivery waiting, one index probe each ("skip scan": PostgreSQL has
   * none of its own before 18), whatever the number of deliveries behind them.
   */
  private static final String HOOKS = "WITH RECURSIVE hooks(webhook_id) AS ("
      + "(SELECT webhook_id FROM dsp_webhook_delivery WHERE status = 'pending' ORDER BY webhook_id, next_attempt_at LIMIT 1) "
      + "UNION ALL SELECT (SELECT d.webhook_id FROM dsp_webhook_delivery d WHERE d.status = 'pending' AND d.webhook_id > hooks.webhook_id "
      + "ORDER BY d.webhook_id, d.next_attempt_at LIMIT 1) FROM hooks WHERE hooks.webhook_id IS NOT NULL)";

  @Override
  public List<Delivery> claim(Instant now, int limit, Duration lease, Set<String> skip) {
    // Per webhook (P2-CLU-01): the oldest due deliveries of each webhook that is neither passed
    // over nor held, read from the index in the claim's order (dsp_webhook_delivery_claim), then
    // the oldest of those. One query over all waiting deliveries read past every delivery of the
    // webhooks it had to leave alone (200,000 waiting for a dead receiver: 113 ms per claim) and
    // sorted all that were due at the same time to pick one.
    // The database's clock: {@code now} only says how far ahead of the present the caller looks
    // (nothing, but in tests that let time pass).
    long ahead = Duration.between(Instant.now(), now).toMillis();
    List<Object> args = new ArrayList<>(List.of(ahead, limit));
    args.addAll(skip);
    args.addAll(List.of(ahead, ahead + lease.toMillis(), ahead, limit));
    return jdbc.query(claimSql(skip.size()), JdbcDeliveries::row, args.toArray());
  }

  /**
   * The claim: its parameters are how far ahead the caller looks (ms), the limit, the webhooks
   * passed over, ahead again, ahead plus the lease, ahead and the limit. (Public for the test
   * that reads its plan.)
   */
  public static String claimSql(int passedOver) {
    String skipped = passedOver == 0 ? "" : "AND h.webhook_id NOT IN (" + String.join(", ", Collections.nCopies(passedOver, "?")) + ") ";
    return HOOKS + ", due AS MATERIALIZED (SELECT c.id FROM hooks h CROSS JOIN LATERAL ("
        + "SELECT d.id FROM dsp_webhook_delivery d WHERE d.webhook_id = h.webhook_id AND d.status = 'pending' AND d.next_attempt_at <= " + NOW_PLUS
        + " ORDER BY d.next_attempt_at, d.created_at, d.id LIMIT ?) c WHERE h.webhook_id IS NOT NULL " + skipped
        + "AND NOT EXISTS (SELECT 1 FROM dsp_webhook_hold x WHERE x.webhook_id = h.webhook_id AND x.until > " + NOW_PLUS + ")) "
        + "UPDATE dsp_webhook_delivery SET attempts = attempts + 1, next_attempt_at = " + NOW_PLUS + " WHERE id IN ("
        // Locked here, and looked at again once locked: a delivery another replica claimed meanwhile is passed over.
        + "SELECT d.id FROM dsp_webhook_delivery d WHERE d.id IN (SELECT id FROM due) AND d.status = 'pending' AND d.next_attempt_at <= " + NOW_PLUS
        + " ORDER BY d.next_attempt_at, d.created_at, d.id LIMIT ? FOR UPDATE SKIP LOCKED) RETURNING " + COLUMNS;
  }

  @Override
  public void hold(String webhookId, Instant until) {
    long in = Math.max(0, Duration.between(Instant.now(), until).toMillis());
    jdbc.update("INSERT INTO dsp_webhook_hold (webhook_id, until) VALUES (?, " + NOW_PLUS + ") ON CONFLICT (webhook_id) DO UPDATE"
        + " SET until = GREATEST(dsp_webhook_hold.until, EXCLUDED.until)", webhookId, in);
  }

  @Override
  public Instant heldUntil(String webhookId) {
    List<Timestamp> until = jdbc.query("SELECT until FROM dsp_webhook_hold WHERE webhook_id = ? AND until > now()",
        (rs, i) -> rs.getTimestamp(1), webhookId);
    return until.isEmpty() ? null : until.get(0).toInstant();
  }

  @Override
  public void release(String webhookId) {
    jdbc.update("DELETE FROM dsp_webhook_hold WHERE webhook_id = ?", webhookId);
  }

  @Override
  public void record(Delivery d) {
    // A retry waits as long after this attempt as the attempt says, by the database's clock.
    long wait = d.lastAttemptAt() == null || d.nextAttemptAt() == null ? 0
        : Math.max(0, Duration.between(d.lastAttemptAt(), d.nextAttemptAt()).toMillis());
    jdbc.update("UPDATE dsp_webhook_delivery SET status = ?, next_attempt_at = " + NOW_PLUS + ", last_attempt_at = ?, last_status = ?,"
        + " last_error = ?, delivered_at = ? WHERE id = ? AND status = 'pending' AND attempts = ?", d.status(), wait,
        ts(d.lastAttemptAt()), d.lastStatus(), d.lastError(), ts(d.deliveredAt()), d.id(), d.attempts());
  }

  @Override
  public void recordInPlace(Delivery d) {
    // Due since it was created: first in its webhook's line, as it was when it was claimed.
    jdbc.update("UPDATE dsp_webhook_delivery SET next_attempt_at = created_at, last_attempt_at = ?, last_status = ?, last_error = ?"
        + " WHERE id = ? AND status = 'pending' AND attempts = ?", ts(d.lastAttemptAt()), d.lastStatus(), d.lastError(), d.id(), d.attempts());
  }

  @Override
  public List<Delivery> recent(String webhookId, int limit) {
    return jdbc.query("SELECT " + COLUMNS + " FROM dsp_webhook_delivery WHERE webhook_id = ? ORDER BY created_at DESC LIMIT ?",
        JdbcDeliveries::row, webhookId, limit);
  }

  @Override
  public int cancel(String webhookId, String reason, Instant createdUntil, int limit) {
    // In batches (P2-CLU-01): one UPDATE of a whole backlog ran into the statement time limit, on
    // the thread of the request that disabled or deleted the webhook. In the order of their ids,
    // so that two cancellations at once don't wait for each other's rows in a circle.
    if (createdUntil == null) return jdbc.update(CANCEL_ALL, reason, webhookId, limit);
    return jdbc.update(CANCEL_UNTIL, reason, webhookId, ts(createdUntil), limit);
  }

  // Two fixed statements, not one put together for the call: only the values differ.
  private static final String CANCEL_ALL = "UPDATE dsp_webhook_delivery SET status = 'failed', last_error = ?, last_attempt_at = now() WHERE id IN ("
      + "SELECT id FROM dsp_webhook_delivery WHERE webhook_id = ? AND status = 'pending' ORDER BY id LIMIT ? FOR UPDATE)";
  private static final String CANCEL_UNTIL = "UPDATE dsp_webhook_delivery SET status = 'failed', last_error = ?, last_attempt_at = now() WHERE id IN ("
      + "SELECT id FROM dsp_webhook_delivery WHERE webhook_id = ? AND status = 'pending' AND created_at <= ? ORDER BY id LIMIT ? FOR UPDATE)";

  @Override
  public Map<String, Integer> expire(Instant createdBefore, String reason, int limit, Duration inFlight) {
    // A delivery being claimed this moment is passed over (SKIP LOCKED), and so is one a replica
    // has claimed and is sending: a lease is no row lock, only a next attempt a little ahead. Failed
    // here, the receiver's answer was dropped when it came, and a delivery the receiver got was
    // shown and audited as not delivered. A later pass finds what is passed over.
    Map<String, Integer> perWebhook = new HashMap<>();
    jdbc.query("UPDATE dsp_webhook_delivery SET status = 'failed', last_error = ?, last_attempt_at = now() WHERE id IN ("
        + "SELECT id FROM dsp_webhook_delivery WHERE status = 'pending' AND created_at < ?"
        + " AND (next_attempt_at <= now() OR next_attempt_at > " + NOW_PLUS + ") LIMIT ? FOR UPDATE SKIP LOCKED) RETURNING webhook_id",
        rs -> {
          perWebhook.merge(rs.getString(1), 1, Integer::sum);
        }, reason, ts(createdBefore), inFlight == null ? 0L : Math.max(0, inFlight.toMillis()), limit);
    return perWebhook;
  }

  @Override
  public void purge(Instant before) {
    jdbc.update("DELETE FROM dsp_webhook_delivery WHERE status <> 'pending' AND created_at < ?", ts(before));
    jdbc.update("DELETE FROM dsp_webhook_hold WHERE until < now()");
  }
}
