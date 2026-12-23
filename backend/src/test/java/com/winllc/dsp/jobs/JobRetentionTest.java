package com.winllc.dsp.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.model.SessionUser;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * P2-JOB-03: whose finished results the cap on kept jobs removes. Before, every quick metrics
 * request left a finished job for the whole retention, and the cap dropped the oldest finished job
 * of anyone: a few hundred quick requests removed every older result, another user's included.
 * Also what a job keeps of its reuse key, and that the user's role is part of it (P2-JOB-05).
 */
class JobRetentionTest {
  static final SessionUser ALICE = JobLimitsTest.ALICE;
  static final SessionUser BOB = JobLimitsTest.BOB;
  /** The cap the service is given here (its smallest). */
  static final int CAP = 50;

  private JobService service;

  @AfterEach
  void stop() {
    if (service != null) service.destroy();
  }

  private JobService service() {
    PortalProperties props = new PortalProperties();
    props.getJobs().setMaxActivePerUser(5);
    props.getJobs().setMaxJobs(CAP);
    service = new JobService(props, Cluster.standalone(), JsonMapper.builder().build());
    return service;
  }

  /** A chart request, answered within the request and reused for a minute. */
  private static JobService.Spec chart(String key) {
    return new JobService.Spec("metrics", "Chart", new Job.Target("test", key), "/metrics", key, JobService.Pool.METRICS, Duration.ofSeconds(60));
  }

  /** Work started in the background (an unsaved analysis), whose result waits in the user's list. */
  private static JobService.Spec background(String title) {
    return new JobService.Spec("analysis", title, new Job.Target("test", title), "/r/{job}", null, JobService.Pool.ANALYSIS, null);
  }

  private Job finished(JobService jobs, SessionUser user, String title, Object result) throws Exception {
    Job job = jobs.submit(user, background(title), () -> result);
    jobs.await(job, Duration.ofSeconds(5));
    assertThat(job.status()).isEqualTo(Job.Status.SUCCEEDED);
    return job;
  }

  @Test
  void anotherUsersResultSurvivesHundredsOfQuickRequests() throws Exception {
    JobService jobs = service();
    Job kept = finished(jobs, ALICE, "Unsaved analysis", "findings");
    // More quick requests than the server keeps jobs, each a different chart.
    for (int i = 0; i < 3 * CAP; i++) {
      JobService.Outcome o = jobs.runOrWait(BOB, chart("chart-" + i), () -> "n", Duration.ofSeconds(5), false);
      assertThat(o.pending()).isFalse();
    }
    // Before: "Job not found (finished jobs are kept for a while)", and an empty list.
    assertThat(jobs.get(ALICE, kept.id()).result()).isEqualTo("findings");
    assertThat(jobs.list(ALICE)).extracting(Job.View::id).containsExactly(kept.id());
  }

  /** The plan's acceptance case, at the cap the server ships with (500). */
  @Test
  void fiveHundredAndTwentyQuickRequestsAtTheDefaultCapLeaveAnotherUsersResult() throws Exception {
    PortalProperties props = new PortalProperties();
    service = new JobService(props, Cluster.standalone(), JsonMapper.builder().build());
    assertThat(props.getJobs().getMaxJobs()).isEqualTo(500);
    Job kept = finished(service, ALICE, "Unsaved analysis", "findings");
    for (int i = 0; i < 520; i++) service.runOrWait(BOB, chart("chart-" + i), () -> "n", Duration.ofSeconds(5), false);
    // Before: evicted by the 500th.
    assertThat(service.get(ALICE, kept.id()).result()).isEqualTo("findings");
  }

  @Test
  void aUserWhoFillsTheListLosesTheirOwnOldestResultsNotOthers() throws Exception {
    JobService jobs = service();
    Job a1 = finished(jobs, ALICE, "First", 1);
    Job a2 = finished(jobs, ALICE, "Second", 2);
    List<Job> bobs = new ArrayList<>();
    for (int i = 0; i < CAP + 10; i++) bobs.add(finished(jobs, BOB, "Run " + i, i));

    // Before: Alice's two, the oldest, went first.
    assertThat(jobs.list(ALICE)).extracting(Job.View::id).containsExactlyInAnyOrder(a1.id(), a2.id());
    List<String> kept = jobs.list(BOB).stream().map(Job.View::id).toList();
    assertThat(kept).hasSizeLessThanOrEqualTo(CAP - 2).contains(bobs.get(bobs.size() - 1).id()).doesNotContain(bobs.get(0).id());
  }

  @Test
  void aJobKeepsTheHashOfItsReuseKeyAndTheSameRequestIsStillReused() throws Exception {
    JobService jobs = service();
    // The key is the request as text: this long for the largest valid one.
    String request = "widget ".repeat(24_000);
    AtomicInteger computed = new AtomicInteger();
    Job job = jobs.submit(ALICE, chart(request), computed::incrementAndGet);
    jobs.await(job, Duration.ofSeconds(5));
    assertThat(job.dedupeKey).hasSize(64);

    assertThat(jobs.runOrWait(ALICE, chart(request), computed::incrementAndGet, Duration.ofSeconds(5), false).value()).isEqualTo(1);
    assertThat(computed.get()).isEqualTo(1);
    assertThat(jobs.runOrWait(ALICE, chart(request + "x"), computed::incrementAndGet, Duration.ofSeconds(5), false).value()).isEqualTo(2);
  }

  @Test
  void aResultComputedAsAnAdministratorIsNotReusedOnceTheUserIsNoLongerOne() throws Exception {
    JobService jobs = service();
    SessionUser admin = new SessionUser("alice", ALICE.dn(), "Alice", null, List.of(), true, "password", null);
    AtomicInteger computed = new AtomicInteger();
    assertThat(jobs.runOrWait(admin, chart("all-attributes"), computed::incrementAndGet, Duration.ofSeconds(5), false).value()).isEqualTo(1);
    assertThat(jobs.runOrWait(admin, chart("all-attributes"), computed::incrementAndGet, Duration.ofSeconds(5), false).value()).isEqualTo(1);
    // Signed in again without the role, within the reuse time: computed anew, with her own rights.
    assertThat(jobs.runOrWait(ALICE, chart("all-attributes"), computed::incrementAndGet, Duration.ofSeconds(5), false).value()).isEqualTo(2);
  }
}
