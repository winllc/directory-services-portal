package com.winllc.dsp.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.model.SessionUser;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * P2-JOB-03: a job answered within its request is kept for its reuse window, not for the whole
 * retention. P2-JOB-08: an analysis has a time limit, an import has none. P2-JOB-05: a job says
 * when it was computed with administrator rights. (These use members the code before did not have.)
 */
class JobHousekeepingTest {
  static final SessionUser ALICE = JobLimitsTest.ALICE;

  private JobService service;

  @AfterEach
  void stop() {
    if (service != null) service.destroy();
  }

  private JobService service() {
    PortalProperties props = new PortalProperties();
    props.getJobs().setMaxActivePerUser(5);
    service = new JobService(props, Cluster.standalone(), JsonMapper.builder().build());
    return service;
  }

  private static JobService.Spec chart(String key, Duration reuse) {
    return new JobService.Spec("metrics", "Chart", new Job.Target("test", key), "/metrics", key, JobService.Pool.METRICS, reuse);
  }

  @Test
  void aJobAnsweredWithinItsRequestIsDroppedOnceNothingCanReuseIt() throws Exception {
    JobService jobs = service();
    jobs.foregroundGrace = Duration.ofMillis(50);
    AtomicInteger computed = new AtomicInteger();
    for (int i = 0; i < 20; i++) {
      jobs.runOrWait(ALICE, chart("chart-" + i, Duration.ofMillis(300)), computed::incrementAndGet, Duration.ofSeconds(5), false);
    }
    // Within the reuse window they are all there, and answer the same request.
    assertThat(jobs.kept()).isEqualTo(20);
    jobs.runOrWait(ALICE, chart("chart-0", Duration.ofMillis(300)), computed::incrementAndGet, Duration.ofSeconds(5), false);
    assertThat(computed.get()).isEqualTo(20);

    Thread.sleep(400);
    jobs.list(ALICE);
    // Before: kept for the retention time, 24 hours.
    assertThat(jobs.kept()).isZero();
    // One that moved to the background is a result the user has yet to open: it stays.
    Job slow = jobs.submit(ALICE, chart("slow", Duration.ofMillis(300)), () -> "late");
    jobs.await(slow, Duration.ofSeconds(5));
    Thread.sleep(400);
    assertThat(jobs.list(ALICE)).extracting(Job.View::id).containsExactly(slow.id());
  }

  /**
   * Found in review: the time limit is added to the clock in nanoseconds, which overflows for a
   * setting of some 150 million minutes or more ("as long as it takes"). That threw after the job
   * was marked running and outside anything that ends a job: it stayed "running" until a restart,
   * counting against its user's limit.
   */
  @Test
  void aTimeLimitSetAbsurdlyHighStillLetsJobsRunAndEnd() throws Exception {
    assertThat(JobService.timeLimit(Integer.MAX_VALUE)).isEqualTo(Duration.ofMinutes(JobService.MAX_TIMEOUT_MINUTES));
    assertThat(JobService.timeLimit(0)).isEqualTo(Duration.ofMinutes(1));
    assertThat(JobService.timeLimit(90)).isEqualTo(Duration.ofMinutes(90));

    PortalProperties props = new PortalProperties();
    props.getJobs().setAnalysisTimeoutMinutes(Integer.MAX_VALUE);
    props.getJobs().setMetricsTimeoutMinutes(Integer.MAX_VALUE);
    service = new JobService(props, Cluster.standalone(), JsonMapper.builder().build());
    JobService.Spec analysis = new JobService.Spec("analysis", "Long", new Job.Target("analysis", "an-2"), "/admin/analysis/an-2", null,
        JobService.Pool.ANALYSIS, null);
    Job job = service.submit(ALICE, analysis, () -> "done");
    service.await(job, Duration.ofSeconds(5));
    // Before: RUNNING for good (ArithmeticException: long overflow, thrown on the pool thread).
    assertThat(job.status()).isEqualTo(Job.Status.SUCCEEDED);
    Job chart = service.submit(ALICE, chart("long", null), () -> "done");
    service.await(chart, Duration.ofSeconds(5));
    assertThat(chart.status()).isEqualTo(Job.Status.SUCCEEDED);
  }

  @Test
  void anAnalysisPastItsTimeLimitIsStoppedAndAnImportIsNot() throws Exception {
    JobService jobs = service();
    jobs.analysisTimeout = Duration.ofMillis(200);
    JobService.Spec analysis = new JobService.Spec("analysis", "Slow", new Job.Target("analysis", "an-1"), "/admin/analysis/an-1", null,
        JobService.Pool.ANALYSIS, null);
    long started = System.nanoTime();
    // Checks values forever, as a rule whose pattern is slow on every value would.
    Job slow = jobs.submit(ALICE, analysis, () -> {
      while (true) {
        JobContext.current().checkCancelled();
        LockSupport.parkNanos(1_000_000);
      }
    });
    jobs.await(slow, Duration.ofSeconds(5));
    // Before: no limit; it held one of the two analysis threads until someone cancelled it.
    assertThat(slow.status()).isEqualTo(Job.Status.FAILED);
    assertThat(slow.error()).contains("took longer than 1 second").contains("JOBS_ANALYSIS_TIMEOUT_MINUTES");
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));

    // An import writes as it goes: it is not stopped half-way.
    JobService.Spec imported = new JobService.Spec("import", "Import", new Job.Target("directory", "def-staff"), "/d/staff", null,
        JobService.Pool.ANALYSIS, null).withoutTimeLimit();
    Job rows = jobs.submit(ALICE, imported, () -> {
      long until = System.nanoTime() + Duration.ofMillis(600).toNanos();
      int written = 0;
      while (System.nanoTime() < until) {
        JobContext.current().checkCancelled();
        JobContext.current().entryRead();
        written++;
        LockSupport.parkNanos(1_000_000);
      }
      return written;
    });
    jobs.await(rows, Duration.ofSeconds(5));
    assertThat(rows.status()).isEqualTo(Job.Status.SUCCEEDED);
  }

  @Test
  void aJobSaysWhenItWasComputedWithAdministratorRights() throws Exception {
    JobService jobs = service();
    SessionUser admin = new SessionUser("root", "uid=root,ou=people,dc=example,dc=com", "Root", null, List.of(), true, "password", null);
    Job mine = jobs.submit(ALICE, chart("a", Duration.ZERO), () -> 1);
    Job theirs = jobs.submit(admin, chart("a", Duration.ZERO), () -> 1);
    assertThat(mine.view().asAdmin()).isNull();
    assertThat(theirs.view().asAdmin()).isTrue();
    // As another replica reads it from the shared table.
    assertThat(Job.remote(theirs.view(), "root", null, true).view().asAdmin()).isTrue();
  }
}
