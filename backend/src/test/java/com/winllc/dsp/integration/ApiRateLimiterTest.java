package com.winllc.dsp.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * The buckets kept in memory are bounded although their keys are chosen by whoever sends requests
 * (P2-SEC-06): past the cap new client keys share one bucket, tokens never do, and the cap gives
 * way again once idle buckets were swept.
 */
class ApiRateLimiterTest {
  private static final long MINUTE = 60_000_000_000L;

  @Test
  void newClientKeysShareOneBucketOnceTheCapIsReached() {
    AtomicLong nanos = new AtomicLong();
    ApiRateLimiter limiter = new ApiRateLimiter(nanos::get);
    limiter.maxBuckets = 5;
    for (int i = 0; i < 5; i++) assertThat(limiter.acquireShared("bad-token:10.0.0." + i, 3)).isZero();
    assertThat(limiter.bucketCount()).isEqualTo(5);

    int admitted = 0;
    for (int i = 0; i < 1000; i++) {
      if (limiter.acquireShared("bad-token:2001:db8:" + Integer.toHexString(i) + "::/64", 3) == 0) admitted++;
    }
    // A thousand new keys: one more bucket, and together they get what one client gets.
    assertThat(limiter.bucketCount()).isEqualTo(6);
    assertThat(admitted).isEqualTo(3);

    // A client that had its bucket before keeps it...
    assertThat(limiter.acquireShared("bad-token:10.0.0.0", 3)).isZero();
    assertThat(limiter.acquireShared("bad-token:10.0.0.0", 3)).isZero();
    assertThat(limiter.acquireShared("bad-token:10.0.0.0", 3)).isPositive();
    // ...and limits of another size don't share the strangers' bucket of this one.
    assertThat(limiter.acquireShared("sign-in:203.0.113.9", 20)).isZero();
    assertThat(limiter.bucketCount()).isEqualTo(7);
  }

  @Test
  void aTokenNeverSharesABucketWithStrangers() {
    AtomicLong nanos = new AtomicLong();
    ApiRateLimiter limiter = new ApiRateLimiter(nanos::get);
    limiter.maxBuckets = 2;
    limiter.acquireShared("bad-token:10.0.0.1", 1);
    limiter.acquireShared("bad-token:10.0.0.2", 1);
    limiter.acquireShared("bad-token:10.0.0.3", 1);
    assertThat(limiter.acquireShared("bad-token:10.0.0.4", 1)).isPositive();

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
    for (int i = 0; i < 10; i++) limiter.acquireShared("bad-token:10.0.1." + i, 1);
    assertThat(limiter.bucketCount()).isEqualTo(4);
    assertThat(limiter.hasBucket("bad-token:10.0.1.9")).isFalse();

    nanos.addAndGet(3 * MINUTE);
    limiter.sweep();
    assertThat(limiter.bucketCount()).isZero();
    assertThat(limiter.acquireShared("bad-token:10.0.1.9", 1)).isZero();
    assertThat(limiter.hasBucket("bad-token:10.0.1.9")).isTrue();
  }
}
