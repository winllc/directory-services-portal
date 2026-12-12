package com.winllc.dsp.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.model.SessionUser;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** MET-02: one user's metrics can't take every metrics thread, and a metrics job can't run forever. */
class JobLimitsTest {
  static final SessionUser ALICE = new SessionUser("alice", "uid=alice,ou=people,dc=example,dc=com", "Alice", null, List.of(), false, "password", null);
  static final SessionUser BOB = new SessionUser("bob", "uid=bob,ou=people,dc=example,dc=com", "Bob", null, List.of(), false, "password", null);

  private final CountDownLatch release = new CountDownLatch(1);
  private JobService service;

  @AfterEach
  void stop() {
    release.countDown();
    if (service != null) service.destroy();
  }

  private JobService service(int metricsThreads) {
    PortalProperties props = new PortalProperties();
    props.getJobs().setMetricsThreads(metricsThreads);
    props.getJobs().setMaxActivePerUser(5);
    service = new JobService(props, Cluster.standalone(), JsonMapper.builder().build());
    return service;
  }

  private static JobService.Spec spec(String key) {
    return new JobService.Spec("metrics", "Chart " + key, new Job.Target("test", key), "/metrics", key, JobService.Pool.METRICS, Duration.ZERO);
  }

  private Supplier<Object> blocking() {
    return () -> {
      try {
        while (!release.await(20, TimeUnit.MILLISECONDS)) JobContext.current().checkCancelled();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return "done";
    };
  }

  @Test
  void oneUsersMetricsWaitTheirTurnInsteadOfTakingEveryThread() throws Exception {
    JobService jobs = service(2);
    Job a1 = jobs.submit(ALICE, spec("a1"), blocking());
    Job a2 = jobs.submit(ALICE, spec("a2"), blocking());
    Job a3 = jobs.submit(ALICE, spec("a3"), blocking());
    // Before: alice's jobs took both threads and bob waited behind them until they finished.
    Job b = jobs.submit(BOB, spec("b"), () -> "bob's chart");
    jobs.await(b, Duration.ofSeconds(5));
    assertThat(b.status()).isEqualTo(Job.Status.SUCCEEDED);
    assertThat(a1.status()).isEqualTo(Job.Status.RUNNING);
    assertThat(a2.status()).isEqualTo(Job.Status.QUEUED);
    assertThat(a3.status()).isEqualTo(Job.Status.QUEUED);

    // A waiting job can be cancelled; the others still run in turn.
    jobs.cancel(ALICE, a2.id());
    assertThat(a2.status()).isEqualTo(Job.Status.CANCELLED);
    release.countDown();
    jobs.await(a1, Duration.ofSeconds(5));
    jobs.await(a2, Duration.ofSeconds(5));
    jobs.await(a3, Duration.ofSeconds(5));
    assertThat(a1.status()).isEqualTo(Job.Status.SUCCEEDED);
    assertThat(a2.status()).isEqualTo(Job.Status.CANCELLED);
    assertThat(a3.status()).isEqualTo(Job.Status.SUCCEEDED);
  }

  @Test
  void aMetricsJobPastItsTimeLimitStopsAtItsNextCheckpoint() throws Exception {
    JobService jobs = service(4);
    jobs.metricsTimeout = Duration.ofMillis(200);
    long started = System.nanoTime();
    // Reads entries forever, as a scan whose every value is slow would.
    Job slow = jobs.submit(ALICE, spec("slow"), () -> {
      while (true) {
        JobContext.current().entryRead();
        LockSupport.parkNanos(1_000_000);
      }
    });
    jobs.await(slow, Duration.ofSeconds(5));
    assertThat(slow.status()).isEqualTo(Job.Status.FAILED);
    assertThat(slow.error()).contains("took longer than 1 second");
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
  }

  @Test
  void cancellingIsNoticedWithinAFewEntries() throws Exception {
    JobService jobs = service(4);
    CountDownLatch running = new CountDownLatch(1);
    CountDownLatch cancelled = new CountDownLatch(1);
    int[] readAfterCancel = {0};
    Job job = jobs.submit(ALICE, spec("cancel"), () -> {
      running.countDown();
      try {
        cancelled.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      while (true) {
        readAfterCancel[0]++;
        JobContext.current().entryRead();
      }
    });
    assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
    jobs.cancel(ALICE, job.id());
    cancelled.countDown();
    jobs.await(job, Duration.ofSeconds(5));
    assertThat(job.status()).isEqualTo(Job.Status.CANCELLED);
    // Before: every 256 entries.
    assertThat(readAfterCancel[0]).isLessThanOrEqualTo(32);
  }
}
