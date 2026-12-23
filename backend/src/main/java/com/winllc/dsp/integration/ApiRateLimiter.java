package com.winllc.dsp.integration;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.util.LogSafe;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * A token bucket per key: up to {@code limit} requests in a burst, refilled at {@code limit} per
 * minute.
 *
 * <ul>
 *   <li>{@link #acquire}: per API token, in each API replica's memory: with several replicas behind
 *       a load balancer, a token can make up to its limit on each of them.
 *   <li>{@link #acquireShared}: per client, for sign-in attempts, failed token attempts
 *       ({@code bad-token:} keys), single sign-on starts ({@code sso-start:} keys) and returns from
 *       the provider ({@code sso-return:} keys). Called from one place,
 *       {@link com.winllc.dsp.service.SignInLimiter#admit(jakarta.servlet.http.HttpServletRequest, String, int,
 *       java.util.function.Consumer)}, which builds the key and audits the refusal. With the shared database the
 *       buckets are in {@code dsp_rate_limit}, so the limit holds across replicas; alone (or while
 *       the database can't be reached) in memory. A key the database refuses is then refused in
 *       this replica's memory until its bucket has a token again, without asking the database:
 *       refusals take nothing from a bucket, and a flood of them wrote its row each time (DB-03).
 * </ul>
 */
@Component
public class ApiRateLimiter {
  private static final Logger log = LoggerFactory.getLogger(ApiRateLimiter.class);
  private static final long MINUTE_NANOS = 60_000_000_000L;
  /** Longest key stored in the database (client addresses are far shorter). */
  static final int MAX_KEY = 200;
  /** Most keys refused in memory at once; past it, refusals are asked of the database again. */
  static final int MAX_REFUSED = 100_000;
  /**
   * Most buckets kept in memory at once. Keys come from clients (an address, or the /64 of one), so
   * their number is the sender's choice, and the map must not grow with every new address
   * (P2-SEC-06). At the cap, room is made first: the buckets that say next to nothing (a client
   * that used one request, or none lately) are dropped, at most once a second. Dropping one gives
   * its client at most one request more than its limit. Only when every bucket is in use do new
   * keys share one bucket, per kind of limit: a flood of one kind (wrong API tokens) then leaves
   * the others (sign-in) their own.
   *
   * <p>Before, new keys shared one bucket per limit as soon as the cap was reached, whatever was in
   * the map: requests from 100,000 networks, one each, left every client the portal had not seen
   * in the last two minutes one sign-in budget between them.
   */
  static final int MAX_BUCKETS = 100_000;
  private static final String OVERFLOW = "(others):";
  private static final long ROOM_EVERY_NANOS = 1_000_000_000L;
  private final java.util.concurrent.atomic.AtomicLong roomMadeAt = new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
  /** {@link #MAX_BUCKETS}; lower in tests. */
  int maxBuckets = MAX_BUCKETS;

  /**
   * Takes one from a key's bucket in one statement: the refill since the last use (by the
   * database's clock; a changed limit starts full), then one token if there is one. Returns
   * whether there was, and what is left.
   */
  private static final String REFILL = "least(EXCLUDED.per_minute, CASE WHEN r.per_minute = EXCLUDED.per_minute THEN r.tokens"
      + " ELSE EXCLUDED.per_minute END + greatest(0, extract(epoch FROM now() - r.updated_at)) * EXCLUDED.per_minute / 60.0)";
  private static final String TAKE = "INSERT INTO dsp_rate_limit AS r (bucket, tokens, per_minute, allowed, updated_at)"
      + " VALUES (?, ?, ?, true, now()) ON CONFLICT (bucket) DO UPDATE SET"
      + " allowed = " + REFILL + " >= 1,"
      + " tokens = " + REFILL + " - CASE WHEN " + REFILL + " >= 1 THEN 1 ELSE 0 END,"
      + " per_minute = EXCLUDED.per_minute, updated_at = now()"
      + " RETURNING allowed, tokens";

  private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
  /** Keys the shared database refused, until their bucket has a token again (by this replica's clock). */
  private final Map<String, Refusal> refused = new ConcurrentHashMap<>();
  private final LongSupplier nanos;
  /** The shared database, or null (alone). */
  private final JdbcTemplate jdbc;
  private volatile Instant lastWarning = Instant.EPOCH;

  @org.springframework.beans.factory.annotation.Autowired
  public ApiRateLimiter(Cluster cluster) {
    this(System::nanoTime, cluster.shared() ? cluster.jdbc() : null);
  }

  ApiRateLimiter(LongSupplier nanos) {
    this(nanos, null);
  }

  ApiRateLimiter(LongSupplier nanos, JdbcTemplate jdbc) {
    this.nanos = nanos;
    this.jdbc = jdbc;
  }

  private static final class Bucket {
    double tokens;
    long at;
    int limit;
    /** Its key was chosen by whoever sent the request (see {@link #MAX_BUCKETS}). */
    boolean ofClient;

    Bucket(int limit, long at) {
      this.tokens = limit;
      this.at = at;
      this.limit = limit;
    }
  }

  private record Refusal(long until, int perMinute) {}

  /**
   * Takes one request from the token's bucket. Returns 0 when allowed, otherwise the seconds to wait
   * before the next request will be.
   */
  public long acquire(String tokenId, int limit) {
    return take(tokenId, limit, false);
  }

  /**
   * {@code ofClient}: the key was chosen by whoever sent the request, so it is subject to
   * {@link #MAX_BUCKETS}. Tokens are not: there are as many as administrators created, and one must
   * never share a bucket with strangers.
   */
  private long take(String id, int limit, boolean ofClient) {
    int perMinute = Math.max(1, limit);
    long now = nanos.getAsLong();
    long[] wait = {0};
    String key = id;
    if (ofClient && buckets.size() >= maxBuckets && !buckets.containsKey(id)) {
      makeRoom(now);
      if (buckets.size() >= maxBuckets) key = OVERFLOW + kindOf(id) + perMinute;
    }
    buckets.compute(key, (k, b) -> {
      if (b == null || b.limit != perMinute) {
        b = new Bucket(perMinute, now);
        b.ofClient = ofClient;
      }
      b.tokens = Math.min(perMinute, b.tokens + (now - b.at) * (double) perMinute / MINUTE_NANOS);
      b.at = now;
      if (b.tokens >= 1) {
        b.tokens -= 1;
      } else {
        double missing = 1 - b.tokens;
        wait[0] = Math.max(1, (long) Math.ceil(missing * 60.0 / perMinute));
      }
      return b;
    });
    return wait[0];
  }

  /** The part of a client key that names its limit ("sign-in:", "bad-token:"), or nothing. */
  private static String kindOf(String id) {
    int colon = id.indexOf(':');
    return colon < 0 ? "" : id.substring(0, colon + 1);
  }

  /**
   * Drops the client buckets that hold their whole budget but one request, or more: what a client
   * gets from a new bucket differs from what it had left by one request at most. Tokens' buckets
   * stay. At most once a second, as it reads every bucket.
   */
  private void makeRoom(long now) {
    long last = roomMadeAt.get();
    if (last != Long.MIN_VALUE && now - last < ROOM_EVERY_NANOS) return;
    if (!roomMadeAt.compareAndSet(last, now)) return;
    buckets.entrySet().removeIf(e -> {
      Bucket b = e.getValue();
      return b.ofClient && b.tokens + (now - b.at) * (double) b.limit / MINUTE_NANOS >= b.limit - 1;
    });
  }

  /**
   * As {@link #acquire}, for a limit that must hold across replicas (per client address): counted
   * in the shared database when there is one. Should the database fail, counted in memory (as
   * alone) rather than refusing or letting everything through, with a warning at most once a
   * minute.
   */
  public long acquireShared(String key, int limit) {
    if (jdbc == null) return take(key, limit, true);
    int perMinute = Math.max(1, limit);
    String bucket = key.length() > MAX_KEY ? key.substring(0, MAX_KEY) : key;
    long now = nanos.getAsLong();
    Refusal known = refused.get(bucket);
    if (known != null) {
      if (known.perMinute() == perMinute && now - known.until() < 0) return Math.max(1, (long) Math.ceil((known.until() - now) / 1e9));
      refused.remove(bucket, known);
    }
    try {
      Object[] row = jdbc.queryForObject(TAKE, (rs, i) -> new Object[] {rs.getBoolean(1), rs.getDouble(2)}, bucket, perMinute - 1.0, perMinute);
      if (row == null || Boolean.TRUE.equals(row[0])) return 0;
      double seconds = (1 - (Double) row[1]) * 60.0 / perMinute;
      if (refused.size() < MAX_REFUSED) refused.put(bucket, new Refusal(now + (long) (seconds * 1e9), perMinute));
      return Math.max(1, (long) Math.ceil(seconds));
    } catch (DataAccessException e) {
      Instant at = Instant.now();
      if (Duration.between(lastWarning, at).compareTo(Duration.ofMinutes(1)) >= 0) {
        lastWarning = at;
        log.warn("Could not count {} in the shared database ({}): counting in this replica's memory meanwhile",
            LogSafe.of(bucket.substring(0, Math.max(0, bucket.indexOf(':')))), LogSafe.of(e.getMessage()));
      }
      return take(key, limit, true);
    }
  }

  public void forget(String tokenId) {
    buckets.remove(tokenId);
  }

  /** Buckets in memory (tests). */
  int bucketCount() {
    return buckets.size();
  }

  /** Whether a key has a bucket in memory (tests). */
  boolean hasBucket(String key) {
    return buckets.containsKey(key);
  }

  /** Drops buckets that have been full (idle) for a while, here and in the shared database. */
  @Scheduled(fixedDelay = 60_000)
  void sweep() {
    long now = nanos.getAsLong();
    buckets.entrySet().removeIf(e -> now - e.getValue().at > 2 * MINUTE_NANOS);
    refused.values().removeIf(r -> now - r.until() >= 0);
    if (jdbc == null) return;
    try {
      jdbc.update("DELETE FROM dsp_rate_limit WHERE updated_at < now() - interval '2 minutes'");
    } catch (DataAccessException e) {
      log.debug("Could not sweep dsp_rate_limit: {}", LogSafe.of(e.getMessage()));
    }
  }
}
