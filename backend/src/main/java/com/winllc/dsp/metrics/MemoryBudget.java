package com.winllc.dsp.metrics;

import com.winllc.dsp.web.ApiException;

/**
 * What the charts of one scan may keep in memory together (P2-JOB-01, P2-JOB-02). Every structure
 * an {@link Aggregator} grows while it reads entries is paid for here first, in estimated bytes, so
 * the sum over a request's charts is bounded, not only each chart's own structures: a chart that
 * would pass the limit fails with a message and gives back what it held, and the others carry on.
 *
 * <p>Used by the one thread that runs the scan; not thread-safe.
 */
final class MemoryBudget {
  /** Estimated bytes of one value kept apart: its key and label, its counter and two map nodes. */
  static final int KEY_BYTES = 200;
  /** Estimated bytes of one row of a split breakdown: the row's map and its node. */
  static final int ROW_BYTES = 176;
  /** Estimated bytes of one cell of a split breakdown: a map node, a counter and the cell's key. */
  static final int CELL_BYTES = 112;
  /** Estimated bytes of one period of a timeline. */
  static final int PERIOD_BYTES = 96;

  /** The smallest limit a small heap leads to (a configured limit is taken as it is). */
  static final long MIN_BYTES = 16L << 20;

  private final long limit;
  private long used;

  MemoryBudget(long limitBytes) {
    this.limit = limitBytes;
  }

  /** No limit: for aggregators built outside a scan (tests of one aggregator's arithmetic). */
  static MemoryBudget unlimited() {
    return new MemoryBudget(Long.MAX_VALUE);
  }

  /**
   * The limit for one scan when none is configured: a quarter of the heap shared by the chart jobs
   * that can run at once, and never less than {@link #MIN_BYTES}. With the packaged 922 MB heap
   * (60% of the 1,536 MB limit) and four chart threads that is 58 MB a job.
   */
  static long defaultLimit(long maxHeapBytes, int concurrentJobs) {
    long share = maxHeapBytes / 4 / Math.max(1, concurrentJobs);
    return Math.max(MIN_BYTES, share);
  }

  void reserve(long bytes) {
    if (bytes > limit - used) throw new Exceeded();
    used += bytes;
  }

  void release(long bytes) {
    used = Math.max(0, used - bytes);
  }

  long used() {
    return used;
  }

  long limit() {
    return limit;
  }

  /** The chart that asked can't be computed within the request's memory; shown to the user as it is. */
  static final class Exceeded extends ApiException {
    Exceeded() {
      super(org.springframework.http.HttpStatus.BAD_REQUEST,
          "This chart has more distinct values than one request may keep in memory. Narrow it with a filter, "
              + "group the values (a transform), or put fewer such charts on one dashboard.");
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
      return this;
    }
  }
}
