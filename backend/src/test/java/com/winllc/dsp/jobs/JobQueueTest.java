package com.winllc.dsp.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.web.ApiException;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Batch F (3.3): a cancelled job that hasn't started leaves its queue at once, with whatever its
 * work holds (JOB-03); the queue of analysis and import jobs is bounded (a 429 past it); and a run
 * that replaces earlier ones ({@link JobService.Spec#latest()}) drops them once it finished (JOB-02).
 */
class JobQueueTest {
  static final SessionUser ALICE = JobLimitsTest.ALICE;
  static final SessionUser BOB = JobLimitsTest.BOB;
  static final SessionUser CAROL = new SessionUser("carol", "uid=carol,ou=people,dc=example,dc=com", "Carol", null, List.of(), false, "password",
      null);

  private final CountDownLatch release = new CountDownLatch(1);
  private JobService service;

  @AfterEach
  void stop() {
    release.countDown();
    if (service != null) service.destroy();
  }

  private JobService service(int metricsThreads, int analysisThreads, int maxActivePerUser) {
    PortalProperties props = new PortalProperties();
    props.getJobs().setMetricsThreads(metricsThreads);
    props.getJobs().setAnalysisThreads(analysisThreads);
    props.getJobs().setMaxActivePerUser(maxActivePerUser);
    props.getJobs().setMaxJobs(50);
    service = new JobService(props, Cluster.standalone(), JsonMapper.builder().build());
    return service;
  }

  private static JobService.Spec metrics(String key) {
    return new JobService.Spec("metrics", "Chart " + key, new Job.Target("test", key), "/metrics", key, JobService.Pool.METRICS, Duration.ZERO);
  }

  private static JobService.Spec analysis(String title) {
    return new JobService.Spec("analysis", title, new Job.Target("analysis-draft", null), "/r/{job}", null, JobService.Pool.ANALYSIS, null);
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

  /**
   * A job whose work holds a large payload (an import's uploaded file), and a way to see when the
   * payload is gone. Only the job keeps the work: the test doesn't.
   */
  private record Holding(Job job, WeakReference<byte[]> payload) {}

  private static Holding holding(JobService jobs, SessionUser user, JobService.Spec spec) {
    byte[] payload = new byte[8 << 20];
    WeakReference<byte[]> ref = new WeakReference<>(payload);
    return new Holding(jobs.submit(user, spec, () -> payload.length), ref);
  }

  /** Asks for collections until the payload is gone: only meaningful where the JVM honours the request. */
  private static boolean released(WeakReference<?> ref) throws InterruptedException {
    org.junit.jupiter.api.Assumptions.assumeFalse(
        java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().contains("-XX:+DisableExplicitGC"),
        "System.gc() is switched off in this JVM");
    for (int i = 0; i < 50 && ref.get() != null; i++) {
      System.gc();
      Thread.sleep(20);
    }
    return ref.get() == null;
  }

  @Test
  void aCancelledQueuedAnalysisLeavesTheQueueWithItsPayload() throws Exception {
    JobService jobs = service(2, 1, 5);
    Job busy = jobs.submit(ALICE, analysis("Busy"), blocking());
    Holding h = holding(jobs, ALICE, analysis("Import"));
    Job queued = h.job();
    assertThat(queued.status()).isEqualTo(Job.Status.QUEUED);

    jobs.cancel(ALICE, queued.id());
    // Done now, not when a thread gets to it (before: only once "Busy" finished).
    jobs.await(queued, Duration.ofSeconds(1));
    assertThat(queued.status()).isEqualTo(Job.Status.CANCELLED);
    assertThat(released(h.payload())).as("the cancelled job's payload is released").isTrue();
    assertThat(busy.status()).isEqualTo(Job.Status.RUNNING);

    // The pool still runs what comes next.
    release.countDown();
    Job next = jobs.submit(ALICE, analysis("Next"), () -> "ok");
    jobs.await(next, Duration.ofSeconds(5));
    assertThat(next.status()).isEqualTo(Job.Status.SUCCEEDED);
  }

  @Test
  void aCancelledMetricsJobWaitingItsTurnIsReleasedAtOnce() throws Exception {
    // Two threads: alice may have one of them; her second job waits its turn.
    JobService jobs = service(2, 1, 5);
    jobs.submit(ALICE, metrics("a1"), blocking());
    Holding h = holding(jobs, ALICE, metrics("a2"));
    Job waiting = h.job();
    assertThat(waiting.status()).isEqualTo(Job.Status.QUEUED);

    jobs.cancel(ALICE, waiting.id());
    jobs.await(waiting, Duration.ofSeconds(1));
    assertThat(waiting.status()).isEqualTo(Job.Status.CANCELLED);
    assertThat(released(h.payload())).isTrue();
  }

  @Test
  void aCancelledMetricsJobOnThePoolsQueueGivesItsOwnersPlaceBack() throws Exception {
    // Bob and carol take both threads; alice's job is on the pool's queue behind them.
    JobService jobs = service(2, 1, 5);
    jobs.submit(BOB, metrics("b"), blocking());
    jobs.submit(CAROL, metrics("c"), blocking());
    Holding h = holding(jobs, ALICE, metrics("a1"));
    Job queued = h.job();
    Thread.sleep(100);
    assertThat(queued.status()).isEqualTo(Job.Status.QUEUED);

    jobs.cancel(ALICE, queued.id());
    jobs.await(queued, Duration.ofSeconds(1));
    assertThat(released(h.payload())).isTrue();

    // Her place on the pool is free again: her next job goes to the pool, not to the waiting
    // line behind a job that will never run.
    Job next = jobs.submit(ALICE, metrics("a2"), () -> "ok");
    release.countDown();
    jobs.await(next, Duration.ofSeconds(5));
    assertThat(next.status()).isEqualTo(Job.Status.SUCCEEDED);
    Job again = jobs.submit(ALICE, metrics("a3"), () -> "ok");
    jobs.await(again, Duration.ofSeconds(5));
    assertThat(again.status()).isEqualTo(Job.Status.SUCCEEDED);
  }

  @Test
  void theAnalysisQueueIsBounded() throws Exception {
    // One thread, and room for as many waiting jobs as the server keeps (50 here).
    JobService jobs = service(2, 1, 100);
    Job busy = jobs.submit(ALICE, analysis("Busy"), blocking());
    for (int i = 0; i < 100 && busy.status() != Job.Status.RUNNING; i++) Thread.sleep(10);
    List<Job> waiting = new ArrayList<>();
    for (int i = 0; i < 50; i++) waiting.add(jobs.submit(ALICE, analysis("Waiting " + i), () -> "ok"));
    assertThatThrownBy(() -> jobs.submit(ALICE, analysis("One too many"), () -> "ok"))
        .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(429));
    // The refused job isn't listed, and doesn't count against the user.
    assertThat(jobs.list(ALICE)).extracting(Job.View::title).doesNotContain("One too many").hasSize(51);

    // Cancelling waiting jobs makes room at once.
    jobs.cancel(ALICE, waiting.get(0).id());
    Job fits = jobs.submit(ALICE, analysis("Fits now"), () -> "ok");
    release.countDown();
    jobs.await(fits, Duration.ofSeconds(10));
    assertThat(fits.status()).isEqualTo(Job.Status.SUCCEEDED);
  }

  @Test
  void aFinishedRunReplacesTheSameUsersEarlierRunsOfTheSameTarget() throws Exception {
    JobService jobs = service(2, 2, 5);
    Job first = jobs.submit(ALICE, analysis("Draft 1").latest(), () -> "first");
    jobs.await(first, Duration.ofSeconds(5));
    Job bobs = jobs.submit(BOB, analysis("Bob's draft").latest(), () -> "bob");
    jobs.await(bobs, Duration.ofSeconds(5));

    // While the next run goes, the earlier result stays.
    Job second = jobs.submit(ALICE, analysis("Draft 2").latest(), blocking());
    assertThat(jobs.list(ALICE)).extracting(Job.View::id).contains(first.id(), second.id());
    release.countDown();
    jobs.await(second, Duration.ofSeconds(5));

    assertThat(jobs.list(ALICE)).extracting(Job.View::id).contains(second.id()).doesNotContain(first.id());
    assertThatThrownBy(() -> jobs.get(ALICE, first.id())).isInstanceOf(ApiException.class);
    // Another user's run, and other kinds of job, stay.
    assertThat(jobs.list(BOB)).extracting(Job.View::id).contains(bobs.id());
    Job plain = jobs.submit(ALICE, analysis("Not replacing"), () -> "kept");
    jobs.await(plain, Duration.ofSeconds(5));
    Job third = jobs.submit(ALICE, analysis("Draft 3").latest(), () -> "third");
    jobs.await(third, Duration.ofSeconds(5));
    assertThat(jobs.list(ALICE)).extracting(Job.View::id).contains(plain.id(), third.id()).doesNotContain(second.id());

    // A run that fails replaces nothing: the last result stays until a run succeeds.
    Job failed = jobs.submit(ALICE, analysis("Draft 4").latest(), () -> {
      throw new IllegalStateException("bad settings");
    });
    jobs.await(failed, Duration.ofSeconds(5));
    assertThat(failed.status()).isEqualTo(Job.Status.FAILED);
    assertThat(jobs.list(ALICE)).extracting(Job.View::id).contains(third.id(), failed.id());
    Job fifth = jobs.submit(ALICE, analysis("Draft 5").latest(), () -> "fifth");
    jobs.await(fifth, Duration.ofSeconds(5));
    assertThat(jobs.list(ALICE)).extracting(Job.View::id).contains(fifth.id()).doesNotContain(third.id(), failed.id());
  }
}
