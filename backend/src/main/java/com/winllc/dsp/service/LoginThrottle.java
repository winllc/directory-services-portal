package com.winllc.dsp.service;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.audit.AuditJson;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Password sign-in attempts per (client address, user name) within the lockout window, counted
 * before each attempt (a success clears them; see AuthService), from
 * the first failure. Keys are kept as their SHA-256: alone in memory, at most {@value #MAX_KEYS}
 * of them; with the shared database in {@code dsp_login_failure}, so the lockout holds whichever
 * replica a request reaches.
 *
 * <p>When the memory holds {@value #MAX_KEYS} keys, those whose window has passed are dropped,
 * then (should that not free a tenth) arbitrary ones until it does: a flood of new names forgets
 * some counts early rather than growing without bound. The per-address sign-in limit
 * ({@link SignInLimiter}) keeps such a flood slow.
 */
@Component
public class LoginThrottle {
  private static final Logger log = LoggerFactory.getLogger(LoginThrottle.class);
  /** Most keys kept in memory (about 200 bytes each). */
  static final int MAX_KEYS = 50_000;

  private record Failures(int count, long first) {}

  private final JdbcTemplate jdbc;
  private final Map<String, Failures> failures = new ConcurrentHashMap<>();
  int maxKeys = MAX_KEYS;
  private volatile Instant lastWarning = Instant.EPOCH;

  public LoginThrottle(Cluster cluster) {
    this.jdbc = cluster.shared() ? cluster.jdbc() : null;
  }

  private static String hash(String key) {
    return AuditJson.sha256Hex(key);
  }

  /** Keys kept in memory (for tests). */
  int size() {
    return failures.size();
  }

  /** Whether {@code key} has reached {@code maxFailures} within the window. */
  public boolean locked(String key, int maxFailures, long windowMs) {
    if (jdbc != null) {
      List<Integer> rows = jdbc.query("SELECT failures FROM dsp_login_failure WHERE throttle_key = ? AND first_at > now() - ? * interval '1 millisecond'",
          (rs, i) -> rs.getInt(1), hash(key), windowMs);
      return !rows.isEmpty() && rows.get(0) >= maxFailures;
    }
    Failures f = failures.get(hash(key));
    return f != null && System.currentTimeMillis() - f.first() < windowMs && f.count() >= maxFailures;
  }

  /** Counts one more failure (a new window when the last one has passed); returns the count. */
  public int recordFailure(String key, long windowMs) {
    if (jdbc != null) {
      Integer count = jdbc.queryForObject("""
          INSERT INTO dsp_login_failure (throttle_key, failures, first_at) VALUES (?, 1, now())
          ON CONFLICT (throttle_key) DO UPDATE SET
            failures = CASE WHEN dsp_login_failure.first_at <= now() - ? * interval '1 millisecond' THEN 1
                            ELSE dsp_login_failure.failures + 1 END,
            first_at = CASE WHEN dsp_login_failure.first_at <= now() - ? * interval '1 millisecond' THEN now()
                            ELSE dsp_login_failure.first_at END
          RETURNING failures""", Integer.class, hash(key), windowMs, windowMs);
      return count == null ? 1 : count;
    }
    long now = System.currentTimeMillis();
    String h = hash(key);
    if (failures.size() >= maxKeys && !failures.containsKey(h)) makeRoom(now, windowMs);
    return failures.compute(h, (k, f) -> f == null || now - f.first() > windowMs ? new Failures(1, now) : new Failures(f.count() + 1, f.first()))
        .count();
  }

  /** Takes back one counted attempt (one the directory couldn't answer). */
  public void undo(String key) {
    if (jdbc != null) {
      jdbc.update("UPDATE dsp_login_failure SET failures = failures - 1 WHERE throttle_key = ? AND failures > 0", hash(key));
      return;
    }
    failures.computeIfPresent(hash(key), (k, f) -> f.count() <= 1 ? null : new Failures(f.count() - 1, f.first()));
  }

  /** A successful sign-in clears the count. */
  public void clear(String key) {
    if (jdbc != null) {
      jdbc.update("DELETE FROM dsp_login_failure WHERE throttle_key = ?", hash(key));
      return;
    }
    failures.remove(hash(key));
  }

  /** Drops counts whose window has passed. */
  public void sweep(long windowMs) {
    if (jdbc != null) {
      jdbc.update("DELETE FROM dsp_login_failure WHERE first_at <= now() - ? * interval '1 millisecond'", windowMs);
      return;
    }
    long now = System.currentTimeMillis();
    failures.entrySet().removeIf(e -> now - e.getValue().first() > windowMs);
  }

  /**
   * Called with the memory full: drops the counts whose window has passed, then arbitrary ones
   * until a tenth of the room is free, so the next {@code maxKeys / 10} new keys add no work.
   */
  private synchronized void makeRoom(long now, long windowMs) {
    if (failures.size() < maxKeys) return;
    failures.entrySet().removeIf(e -> now - e.getValue().first() > windowMs);
    int target = maxKeys - Math.max(1, maxKeys / 10);
    int dropped = 0;
    for (Iterator<String> it = failures.keySet().iterator(); failures.size() > target && it.hasNext(); dropped++) {
      it.next();
      it.remove();
    }
    if (dropped > 0) {
      Instant at = Instant.now();
      if (Duration.between(lastWarning, at).compareTo(Duration.ofMinutes(1)) >= 0) {
        lastWarning = at;
        log.warn("Failed sign-in counts reached {} (user name, address) pairs within the lockout window; {} were forgotten early."
            + " Many distinct user names are being tried: see the auth.login events.", maxKeys, dropped);
      }
    }
  }
}
