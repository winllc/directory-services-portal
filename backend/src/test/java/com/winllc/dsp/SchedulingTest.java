package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** JOB-07: the scheduled tasks share a pool, so one long task doesn't hold up the others. */
class SchedulingTest extends ApiTestSupport {
  @Autowired TaskScheduler scheduler;

  @Test
  void scheduledTasksRunOnAPoolOfFourThreads() {
    assertThat(scheduler).isInstanceOf(ThreadPoolTaskScheduler.class);
    ThreadPoolTaskScheduler pool = (ThreadPoolTaskScheduler) scheduler;
    assertThat(pool.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(4);
    assertThat(pool.getThreadNamePrefix()).isEqualTo("scheduling-");
  }

  @Test
  void aLongTaskDoesNotHoldUpTheOthers() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch longStarted = new CountDownLatch(1);
    CountDownLatch otherRan = new CountDownLatch(1);
    try {
      scheduler.schedule(() -> {
        longStarted.countDown();
        try {
          release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }, Instant.now());
      assertThat(longStarted.await(5, TimeUnit.SECONDS)).isTrue();
      scheduler.schedule(otherRan::countDown, Instant.now());
      assertThat(otherRan.await(5, TimeUnit.SECONDS)).as("another task ran while the long one was running").isTrue();
    } finally {
      release.countDown();
    }
  }
}
