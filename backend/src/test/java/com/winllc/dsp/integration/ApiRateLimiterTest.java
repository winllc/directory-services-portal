package com.winllc.dsp.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * The buckets kept in memory are bounded although their keys are chosen by whoever sends requests
 * (P2-SEC-06): at the cap the buckets that say nothing make room, and only when every bucket is in
 * use do new client keys share one bucket per kind of limit; tokens never do, and the cap gives way
 * again once idle buckets were swept.
 */
class ApiRateLimiterTest {
  private static final long MINUTE = 60_000_000_000L;

  /** Uses {@code limit} requests of a key at once: its bucket then says something. */
  private static void exhaust(ApiRateLimiter limiter, String key, int limit) {
    for (int i = 0; i < limit; i++) assertThat(limiter.acquireShared(key, limit)).isZero();
  }

  @Test
  void newClientKeysShareOneBucketOnceEveryBucketIsInUse() {
    AtomicLong nanos = new AtomicLong();
    ApiRateLimiter limiter = new ApiRateLimiter(nanos::get);
    limiter.maxBuckets = 5;
    for (int i = 0; i < 5; i++) exhaust(limiter, "bad-token:10.0.0." + i, 3);
    assertThat(limiter.bucketCount()).isEqualTo(5);

    int admitted = 0;
    for (int i = 0; i < 1000; i++) {
      if (limiter.acquireShared("bad-token:2001:db8:" + Integer.toHexString(i) + "::/64", 3) == 0) admitted++;
    }
    // A thousand new keys: one more bucket, and together they get what one client gets.
    assertThat(limiter.bucketCount()).isEqualTo(6);
    assertThat(admitted).isEqualTo(3);

    // A client that had its bucket before keeps it (and is still out of requests)...
    assertThat(limiter.acquireShared("bad-token:10.0.0.0", 3)).isPositive();
    // ...and another kind of limit has a strangers' bucket of its own: the flood of wrong tokens
    // took nothing from sign-in.
    for (int i = 0; i < 3; i++) assertThat(limiter.acquireShared("sign-in:203.0.113." + i, 3)).isZero();
    assertThat(limiter.acquireShared("sign-in:203.0.113.9", 3)).isPositive();
    assertThat(limiter.bucketCount()).isEqualTo(7);
  }

  /**
   * The map full of clients that sent one request each (what a flood from many networks leaves)
   * is no reason to count a new client with strangers: those buckets say next to nothing and make
   * room. Before, 100,000 such requests left every client not seen in the last two minutes one
   * budget between them, sign-in included.
   */
  @Test
  void aMapFullOfOneRequestClientsMakesRoomForANewOne() {
    AtomicLong nanos = new AtomicLong();
    ApiRateLimiter limiter = new ApiRateLimiter(nanos::get);
    limiter.maxBuckets = 1000;
    exhaust(limiter, "sign-in:192.0.2.1", 30); // a client that is being held back
    for (int i = 0; i < 999; i++) limiter.acquireShared("bad-token:2001:db8:" + Integer.toHexString(i) + "::/64", 30);
    assertThat(limiter.bucketCount()).isEqualTo(1000);
    // The map is full, and the flood goes on.
    for (int i = 999; i < 1100; i++) limiter.acquireShared("bad-token:2001:db8:" + Integer.toHexString(i) + "::/64", 30);
    assertThat(limiter.bucketCount()).isLessThanOrEqualTo(1001);

    // A client never seen before signs in: its own bucket, its whole budget.
    for (int i = 0; i < 30; i++) assertThat(limiter.acquireShared("sign-in:198.51.100.7", 30)).as("request %d", i).isZero();
    assertThat(limiter.acquireShared("sign-in:198.51.100.7", 30)).isPositive();
    assertThat(limiter.hasBucket("sign-in:198.51.100.7")).isTrue();
    // The client that was held back still is: its bucket was not one of those dropped.
    assertThat(limiter.acquireShared("sign-in:192.0.2.1", 30)).isPositive();
    // Tokens' buckets are never dropped to make room.
    assertThat(limiter.acquire("token-1", 2)).isZero();
    nanos.addAndGet(2_000_000_000L);
    for (int i = 0; i < 1100; i++) limiter.acquireShared("bad-token:2001:db8:f" + Integer.toHexString(i) + "::/64", 30);
    assertThat(limiter.hasBucket("token-1")).isTrue();
    assertThat(limiter.bucketCount()).isLessThanOrEqualTo(1002);
  }

  /** Room is made at most once a second: a flood does not make every request read the whole map. */
  @Test
  void roomIsMadeAtMostOnceASecond() {
    AtomicLong nanos = new AtomicLong();
    ApiRateLimiter limiter = new ApiRateLimiter(nanos::get);
    limiter.maxBuckets = 10;
    for (int i = 0; i < 10; i++) limiter.acquireShared("bad-token:10.0.2." + i, 30);
    // Full: the first new key makes room and gets its own bucket.
    assertThat(limiter.acquireShared("bad-token:10.0.3.0", 30)).isZero();
    assertThat(limiter.hasBucket("bad-token:10.0.3.0")).isTrue();
    for (int i = 1; i < 20; i++) limiter.acquireShared("bad-token:10.0.3." + i, 30);
    // Full again within the second: the next new keys share the strangers' bucket.
    assertThat(limiter.hasBucket("bad-token:10.0.3.19")).isFalse();
    assertThat(limiter.bucketCount()).isEqualTo(11);
    nanos.addAndGet(1_000_000_001L);
    assertThat(limiter.acquireShared("bad-token:10.0.4.1", 30)).isZero();
    assertThat(limiter.hasBucket("bad-token:10.0.4.1")).isTrue();
  }

  @Test
  void aTokenNeverSharesABucketWithStrangers() {
    AtomicLong nanos = new AtomicLong();
    ApiRateLimiter limiter = new ApiRateLimiter(nanos::get);
    limiter.maxBuckets = 2;
    exhaust(limiter, "bad-token:10.0.0.1", 2);
    exhaust(limiter, "bad-token:10.0.0.2", 2);
    exhaust(limiter, "bad-token:10.0.0.3", 2);
    assertThat(limiter.acquireShared("bad-token:10.0.0.4", 2)).isPositive();

    // Tokens are as many as administrators created: each has its own budget whatever clients did.
    for (int t = 0; t < 50; t++) {
      assertThat(limiter.acquire("token-" + t, 2)).isZero();
      assertThat(limiter.acquire("token-" + t, 2)).isZero();
      assertThat(limiter.acquire("token-" + t, 2)).isPositive();
      assertThat(limiter.hasBucket("token-" + t)).isTrue();
    }
  }

  @Test
  void theCapGivesWayOnceIdleBucketsWereSwept() {
    AtomicLong nanos = new AtomicLong();
    ApiRateLimiter limiter = new ApiRateLimiter(nanos::get);
    limiter.maxBuckets = 3;
    for (int i = 0; i < 10; i++) {
      limiter.acquireShared("bad-token:10.0.1." + i, 2);
      limiter.acquireShared("bad-token:10.0.1." + i, 2);
    }
    assertThat(limiter.bucketCount()).isEqualTo(4);
    assertThat(limiter.hasBucket("bad-token:10.0.1.9")).isFalse();

    nanos.addAndGet(3 * MINUTE);
    limiter.sweep();
    assertThat(limiter.bucketCount()).isZero();
    assertThat(limiter.acquireShared("bad-token:10.0.1.9", 2)).isZero();
    assertThat(limiter.hasBucket("bad-token:10.0.1.9")).isTrue();
  }
}
