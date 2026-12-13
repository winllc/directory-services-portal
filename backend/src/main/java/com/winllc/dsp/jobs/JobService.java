package com.winllc.dsp.jobs;

import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.util.LogSafe;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.web.ApiException;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs analyses and expensive metrics on server threads, independent of the request (and the
 * browser) that started them. Each job belongs to the user who started it; their job list shows
 * its progress, and the result stays available after it finishes.
 *
 * <p>Requests that want an answer quickly use {@link #runOrWait}: the work starts as a job and the
 * request waits a short while for it. Cheap work finishes in time and is returned directly;
 * anything slower carries on in the background and the caller gets the job instead.
 *
 * <p>Jobs and their results live in memory: they don't survive a restart (saved analyses keep
 * their latest result on disk, see {@code AnalysisResultStore}). With the shared database a job
 * still runs on the replica that started it, but its progress and result are also kept in
 * {@code dsp_job} ({@link JobMirror}), so the job list, results, cancelling and dismissing work
 * from any replica.
 */
@Service
public class JobService implements DisposableBean {
  private static final Logger log = LoggerFactory.getLogger(JobService.class);

  /** Separate thread pools, so a long analysis never holds up dashboards. */
  public enum Pool { METRICS, ANALYSIS }

  /**
   * What to run. {@code dedupeKey}: a second request with the same key (from the same user) joins
   * the job already running, and within {@code reuseFor} after it finished gets its result.
   */
  public record Spec(String kind, String title, Job.Target target, String link, String dedupeKey, Pool pool, Duration reuseFor,
      boolean latestOnly, List<String> reads) {
    public Spec(String kind, String title, Job.Target target, String link, String dedupeKey, Pool pool, Duration reuseFor) {
      this(kind, title, target, link, dedupeKey, pool, reuseFor, false, null);
    }

    /**
     * The same work, computed from these directory definitions: its result is shown to its owner
     * (from the job list too) only while they can still read all of them ({@link Job.View#reads()}).
     */
    public Spec reading(List<String> definitionIds) {
      return new Spec(kind, title, target, link, dedupeKey, pool, reuseFor, latestOnly, definitionIds);
    }

    /**
     * The same work whose result replaces the user's earlier ones about the same target: once a run
     * succeeded, the user's finished runs about that target started before it are dropped, results
     * and all (an unsaved analysis run: each one can hold tens of megabytes of findings).
     */
    public Spec latest() {
      return new Spec(kind, title, target, link, dedupeKey, pool, reuseFor, true, reads);
    }
  }

  /** A finished value, or the job still working on it. */
  public record Outcome(Object value, Job job) {
    public boolean pending() {
      return job != null;
    }
  }

  /** Read without the service's lock; changes that must look at several jobs at once take it. */
  private final Map<String, Job> jobs = new ConcurrentHashMap<>();
  private final ThreadPoolExecutor metrics;
  private final ThreadPoolExecutor analysis;
  private final int maxActivePerUser;
  /**
   * Metrics jobs one user may have on the pool at once: at most half its threads, so one user
   * can't hold up everyone's dashboards. Their other metrics jobs wait their turn (still queued).
   */
  private final int maxMetricsPerUser;
  /** Per user: metrics jobs given to the pool and not finished, and those waiting for their turn. */
  private final Map<String, Integer> metricsOnPool = new HashMap<>();
  private final Map<String, ArrayDeque<Waiting>> metricsWaiting = new HashMap<>();
  /** A metrics job that stops (fails) at its next checkpoint once it has run this long. */
  Duration metricsTimeout;
  private final Duration retain;
  private final int maxJobs;
  /** The shared copy (null alone). */
  private final JobMirror mirror;
  /**
   * Runs {@link #syncShared} with the shared database, on a thread of its own: other replicas fail
   * this replica's jobs when its heartbeat stops, so it must not wait behind a long scheduled task.
   */
  private ScheduledExecutorService heartbeat;

  public JobService(PortalProperties props, Cluster cluster, JsonMapper mapper) {
    this.mirror = cluster.shared() ? new JobMirror(cluster, mapper) : null;
    PortalProperties.Jobs cfg = props.getJobs();
    this.maxActivePerUser = Math.max(1, cfg.getMaxActivePerUser());
    this.maxMetricsPerUser = Math.max(1, Math.max(1, cfg.getMetricsThreads()) / 2);
    this.metricsTimeout = Duration.ofMinutes(Math.max(1, cfg.getMetricsTimeoutMinutes()));
    this.retain = Duration.ofMinutes(Math.max(1, cfg.getRetainMinutes()));
    this.maxJobs = Math.max(50, cfg.getMaxJobs());
    // Metrics jobs reach their pool at most maxMetricsPerUser per user (the rest wait in
    // metricsWaiting), so its queue is bounded by the users. Analysis and import jobs go straight
    // to theirs: at most as many wait as the server keeps jobs, and the next one is refused (429).
    this.metrics = pool("metrics", cfg.getMetricsThreads(), Integer.MAX_VALUE);
    this.analysis = pool("analysis", cfg.getAnalysisThreads(), maxJobs);
  }

  @PostConstruct
  void startHeartbeat() {
    if (mirror == null || heartbeat != null) return;
    heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
      Thread t = new Thread(r, "jobs-heartbeat");
      t.setDaemon(true);
      return t;
    });
    // An uncaught throwable would cancel the task for good: log it and go on, as @Scheduled did.
    heartbeat.scheduleWithFixedDelay(() -> {
      try {
        syncShared();
      } catch (Throwable e) {
        log.error("Shared jobs heartbeat failed", e);
      }
    }, 2, 2, TimeUnit.SECONDS);
  }

  private static ThreadPoolExecutor pool(String name, int threads, int queue) {
    AtomicInteger n = new AtomicInteger();
    int size = Math.max(1, threads);
    return new ThreadPoolExecutor(size, size, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(queue), r -> {
      Thread t = new Thread(r, "jobs-" + name + "-" + n.incrementAndGet());
      t.setDaemon(true);
      return t;
    });
  }

  /** Start work in the background (or join the same work already running); it shows in the user's job list. */
  public Job submit(SessionUser user, Spec spec, Supplier<Object> work) {
    Job job = start(user, spec, work, false, true);
    // A joined job may have been started in the foreground.
    if (!job.background()) job.makeBackground();
    publish(job);
    return job;
  }

  /**
   * Start (or join, or reuse) the work and wait up to {@code wait} for it. Returns the value when
   * it finished in time; otherwise the job, which then shows in the user's job list. Failures
   * that happen within the wait are rethrown as they are (e.g. a 400 for invalid input).
   */
  public Outcome runOrWait(SessionUser user, Spec spec, Supplier<Object> work, Duration wait, boolean refresh) {
    if (!refresh && spec.dedupeKey() != null) {
      Job recent = recent(user, spec);
      if (recent != null) return new Outcome(recent.result(), null);
    }
    Job job = start(user, spec, work, refresh, false);
    try {
      job.done.get(wait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      job.makeBackground();
      publish(job);
      return new Outcome(null, job);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      job.makeBackground();
      publish(job);
      return new Outcome(null, job);
    } catch (Exception e) {
      // done never completes exceptionally; the job records its own outcome.
    }
    return switch (job.status()) {
      case SUCCEEDED -> {
        job.markSeen();
        yield new Outcome(job.result(), null);
      }
      case FAILED -> throw job.failure() instanceof RuntimeException re ? re : new IllegalStateException(job.error(), job.failure());
      default -> throw new ApiException(HttpStatus.CONFLICT, "The computation was cancelled");
    };
  }

  /**
   * A result from the background is kept at least this long for the same request, so following
   * the "ready" notification shows it instead of starting over.
   */
  static final Duration BACKGROUND_REUSE = Duration.ofMinutes(15);

  private synchronized Job recent(SessionUser user, Spec spec) {
    Duration reuse = spec.reuseFor() == null ? Duration.ZERO : spec.reuseFor();
    Instant now = Instant.now();
    Job best = null;
    for (Job j : jobs.values()) {
      if (!Objects.equals(j.dedupeKey, spec.dedupeKey()) || !j.owner.equals(user.key()) || j.status() != Job.Status.SUCCEEDED) continue;
      Duration window = j.background() && BACKGROUND_REUSE.compareTo(reuse) > 0 ? BACKGROUND_REUSE : reuse;
      if (j.finishedAt() != null && j.finishedAt().isAfter(now.minus(window)) && (best == null || j.finishedAt().isAfter(best.finishedAt()))) {
        best = j;
      }
    }
    if (best != null) best.markSeen();
    return best;
  }

  /**
   * Starts the work, or joins the same work already running for the user. The user's unfinished
   * jobs count against {@code maxActivePerUser} on every replica: this one's from memory, the
   * others' from the shared table (JOB-08; before, the larger of the two counts, so jobs running
   * on two replicas were not added up). A job started in the background is written to the table
   * before it runs and the count is taken again: of two replicas starting a user's last allowed
   * job at the same moment, at least one sees the other's and refuses its own. Other replicas'
   * foreground jobs (waited on for a few seconds, and written once they move to the background)
   * are not counted.
   */
  private Job start(SessionUser user, Spec spec, Supplier<Object> asked, boolean forceNew, boolean background) {
    // The events the work records name the request that started it: its address, request id and session (INF-07).
    Supplier<Object> work = AuditLog.carryOrigin(asked);
    Job job;
    // Asked before taking the lock: a query to the database under it held up every job request (JOB-01).
    long activeElsewhere = mirror != null ? activeShared(user) : 0;
    List<String> unshare;
    synchronized (this) {
      unshare = housekeeping();
      if (spec.dedupeKey() != null) {
        for (Job j : jobs.values()) {
          // Join the same work already running for this user, unless a fresh run was asked for.
          if (!j.status().finished() && j.owner.equals(user.key()) && spec.dedupeKey().equals(j.dedupeKey) && !forceNew) {
            unshare(unshare);
            return j;
          }
        }
      }
      long active = activeHere(user.key()) + activeElsewhere;
      if (active >= maxActivePerUser) {
        unshare(unshare);
        throw tooMany(active);
      }
      job = new Job("job-" + UUID.randomUUID(), spec.kind(), spec.title(), user.key(), spec.target(), spec.link(), spec.dedupeKey(),
          spec.latestOnly(), spec.reads());
      if (background) job.makeBackground();
      jobs.put(job.id, job);
    }
    unshare(unshare);
    publish(job);
    if (background && mirror != null) {
      // Counted again once its own row is written; this replica's count includes the job itself.
      long elsewhere = activeShared(user);
      long active;
      synchronized (this) {
        active = activeHere(user.key()) + elsewhere;
      }
      if (active > maxActivePerUser) {
        synchronized (this) {
          jobs.remove(job.id);
        }
        try {
          mirror.delete(job.id);
        } catch (RuntimeException e) {
          // Its row no longer has a heartbeat: it stops counting within STOPPED_AFTER, and the next sync fails it.
          log.warn("Could not remove refused job {}: {}", LogSafe.of(job.id), LogSafe.of(e.getMessage()));
        }
        job.fail("Refused: too many computations running", null);
        job.done.complete(null);
        throw tooMany(active - 1);
      }
    }
    Job running = job;
    if (spec.pool() == Pool.ANALYSIS) {
      try {
        running.future = analysis.submit(() -> execute(running, work, null));
      } catch (RejectedExecutionException e) {
        synchronized (this) {
          jobs.remove(running.id);
        }
        running.fail("Refused: too many computations are waiting", null);
        running.done.complete(null);
        if (analysis.isShutdown()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "The server is shutting down");
        throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,
            "The server has too many computations waiting. Try again in a few minutes.");
      }
    } else {
      toMetricsPool(new Waiting(running, work));
    }
    return running;
  }

  /** A metrics job not yet given to the pool. */
  private record Waiting(Job job, Supplier<Object> work) {}

  /** Gives the job to the metrics pool, or keeps it waiting while its owner already has their share there. */
  private void toMetricsPool(Waiting w) {
    String owner = w.job().owner;
    synchronized (this) {
      int on = metricsOnPool.getOrDefault(owner, 0);
      if (on >= maxMetricsPerUser) {
        metricsWaiting.computeIfAbsent(owner, k -> new ArrayDeque<>()).add(w);
        return;
      }
      metricsOnPool.put(owner, on + 1);
    }
    submitMetrics(w);
  }

  private void submitMetrics(Waiting w) {
    try {
      w.job().future = metrics.submit(() -> {
        try {
          execute(w.job(), w.work(), metricsTimeout);
        } finally {
          metricsFinished(w.job().owner);
        }
      });
    } catch (RejectedExecutionException e) {
      // Shutting down: destroy() fails the job.
      metricsFinished(w.job().owner);
    }
  }

  /** One of the owner's metrics jobs left the pool: their next waiting one (if any) takes its place. */
  private void metricsFinished(String owner) {
    Waiting next = null;
    synchronized (this) {
      ArrayDeque<Waiting> queue = metricsWaiting.get(owner);
      while (queue != null && !queue.isEmpty()) {
        Waiting w = queue.poll();
        if (!w.job().status().finished()) {
          next = w;
          break;
        }
        // Cancelled while it waited.
        w.job().done.complete(null);
      }
      if (queue != null && queue.isEmpty()) metricsWaiting.remove(owner);
      if (next == null) {
        int on = metricsOnPool.getOrDefault(owner, 1) - 1;
        if (on <= 0) metricsOnPool.remove(owner);
        else metricsOnPool.put(owner, on);
      }
    }
    if (next != null) submitMetrics(next);
  }

  private void execute(Job job, Supplier<Object> work, Duration timeout) {
    if (!job.start()) {
      publish(job);
      job.done.complete(null);
      return;
    }
    publish(job);
    JobContext ctx = timeout == null ? new JobContext(job)
        : new JobContext(job, System.nanoTime() + timeout.toNanos(),
            "This computation took longer than " + describe(timeout) + " and was stopped. Narrow it down (fewer charts, a smaller filter) or try again later.");
    JobContext.bind(ctx);
    try {
      Object value = work.get();
      if (job.cancelRequested()) job.cancelled();
      else job.succeed(value, ctx.entries());
    } catch (JobCancelledException e) {
      job.cancelled();
    } catch (Throwable t) {
      if (job.cancelRequested()) {
        job.cancelled();
      } else {
        if (!(t instanceof ApiException)) {
          log.warn("Job {} ({}) failed: {}", LogSafe.of(job.id), LogSafe.of(job.title), LogSafe.of(t));
          log.debug("Job {} failure", LogSafe.of(job.id), t);
        }
        job.fail(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage(), t);
      }
    } finally {
      JobContext.unbind();
      publish(job);
      job.done.complete(null);
    }
  }

  private static String describe(Duration d) {
    long minutes = d.toMinutes();
    if (minutes >= 1) return minutes + (minutes == 1 ? " minute" : " minutes");
    long seconds = Math.max(1, d.toSeconds());
    return seconds + (seconds == 1 ? " second" : " seconds");
  }

  /**
   * Drop finished jobs past their retention, the runs replaced by a later successful one of the
   * same user and target ({@link Spec#latest()}), and the oldest finished jobs beyond the cap. Under
   * the lock; returns the jobs whose shared copy is to be removed, for {@link #unshare} after it.
   */
  private List<String> housekeeping() {
    Instant cutoff = Instant.now().minus(retain);
    jobs.values().removeIf(j -> {
      boolean old = j.status().finished() && j.finishedAt() != null && j.finishedAt().isBefore(cutoff);
      if (old && mirror != null) mirror.forget(j.id);
      return old;
    });
    // A user's latest successful run of a target replaces their finished runs of it started
    // before; a run still going, failed or cancelled replaces none.
    Map<List<Object>, Job> latest = new HashMap<>();
    for (Job j : jobs.values()) {
      if (j.latestOnly && j.status() == Job.Status.SUCCEEDED) {
        latest.merge(Arrays.asList(j.owner, j.target), j, (a, b) -> a.createdAt.isAfter(b.createdAt) ? a : b);
      }
    }
    List<Job> replaced = new ArrayList<>();
    for (Job j : jobs.values()) {
      if (!j.latestOnly || !j.status().finished()) continue;
      Job newest = latest.get(Arrays.asList(j.owner, j.target));
      if (newest != null && j.createdAt.isBefore(newest.createdAt)) replaced.add(j);
    }
    List<String> unshare = new ArrayList<>();
    for (Job j : replaced) {
      jobs.remove(j.id);
      if (mirror != null) unshare.add(j.id);
    }
    if (jobs.size() <= maxJobs) return unshare;
    List<Job> finished = jobs.values().stream().filter(j -> j.status().finished()).sorted(Comparator.comparing(Job::finishedAt)).toList();
    for (Job j : finished) {
      if (jobs.size() <= maxJobs) break;
      jobs.remove(j.id);
      // JOB-05: its last written revision is not needed any more.
      if (mirror != null) mirror.forget(j.id);
    }
    return unshare;
  }

  /** Removes the shared copies {@link #housekeeping} returned (not under the lock). */
  private void unshare(List<String> ids) {
    for (String id : ids) deleteShared(id);
  }

  private void deleteShared(String id) {
    try {
      mirror.delete(id);
    } catch (RuntimeException e) {
      // The shared copy then expires with the others.
      mirror.forget(id);
      log.warn("Could not remove replaced shared job {}: {}", LogSafe.of(id), LogSafe.of(e.getMessage()));
    }
  }

  // ---------------------------------------------------------------------------
  // The user's jobs
  // ---------------------------------------------------------------------------

  public List<Job.View> list(SessionUser user) {
    List<String> unshare;
    synchronized (this) {
      unshare = housekeeping();
    }
    unshare(unshare);
    if (mirror != null) return shared(user, null, null);
    List<Job.View> out = new ArrayList<>();
    for (Job j : jobs.values()) {
      if (!j.owner.equals(user.key())) continue;
      // One consistent read of the job (its own lock): whether it runs in the background and its view.
      Job.Snapshot snapshot = j.snapshot();
      if (snapshot.background()) out.add(snapshot.view());
    }
    out.sort(Comparator.comparing(Job.View::createdAt).reversed());
    return out;
  }

  /**
   * A job of the user, for its status: one running on another replica is read without its result
   * (which can be tens of megabytes), and nothing waits for the service's lock (JOB-01).
   */
  public Job get(SessionUser user, String id) {
    return get(user, id, false);
  }

  /** {@link #get}, with the result of a job that ran on another replica: for the result's own endpoints. */
  public Job getWithResult(SessionUser user, String id) {
    return get(user, id, true);
  }

  private Job get(SessionUser user, String id, boolean withResult) {
    Job j = jobs.get(id);
    if (mirror != null) {
      try {
        if (j != null && j.finishedInBackground() && !mirror.exists(id)) {
          // Dismissed on another replica.
          jobs.remove(id, j);
          mirror.forget(id);
          j = null;
        } else if (j == null) {
          j = mirror.find(id, withResult);
        }
      } catch (RuntimeException e) {
        log.warn("Could not read shared job {}: {}", LogSafe.of(id), LogSafe.of(e.getMessage()));
      }
    }
    if (j == null || !j.owner.equals(user.key())) throw ApiException.notFound("Job not found (finished jobs are kept for a while)");
    return j;
  }

  /** Active or recent jobs of the user about one target (e.g. a saved analysis). */
  public List<Job.View> forTarget(SessionUser user, String type, String id) {
    if (mirror != null) return shared(user, type, id);
    return jobs.values().stream()
        .filter(j -> j.owner.equals(user.key()) && j.background() && j.target != null && j.target.type().equals(type) && j.target.id().equals(id))
        .map(Job::view)
        .sorted(Comparator.comparing(Job.View::createdAt).reversed())
        .toList();
  }

  /** The user's background jobs from the shared table (this replica's own as they are now). */
  private List<Job.View> shared(SessionUser user, String type, String id) {
    List<Job.View> out = new ArrayList<>();
    try {
      for (Job j : mirror.backgroundOf(user.key())) {
        Job local = jobs.get(j.id);
        Job.View v = (local != null ? local : j).view();
        if (type != null && (v.target() == null || !v.target().type().equals(type) || !Objects.equals(v.target().id(), id))) continue;
        out.add(v);
      }
    } catch (RuntimeException e) {
      log.warn("Could not read the shared jobs of {}: {}", LogSafe.of(user.key()), LogSafe.of(e.getMessage()));
      for (Job j : jobs.values()) {
        if (!j.owner.equals(user.key()) || !j.background()) continue;
        if (type != null && (j.target == null || !j.target.type().equals(type) || !Objects.equals(j.target.id(), id))) continue;
        out.add(j.view());
      }
    }
    out.sort(Comparator.comparing(Job.View::createdAt).reversed());
    return out;
  }

  /** The user's unfinished jobs on this replica. Called holding the lock. */
  private long activeHere(String owner) {
    return jobs.values().stream().filter(j -> j.owner.equals(owner) && !j.status().finished()).count();
  }

  private static ApiException tooMany(long active) {
    return new ApiException(HttpStatus.TOO_MANY_REQUESTS,
        "You already have " + active + " computations running. Wait for one to finish, or cancel one.");
  }

  private long activeShared(SessionUser user) {
    try {
      return mirror.activeElsewhere(user.key());
    } catch (RuntimeException e) {
      return 0;
    }
  }

  public Job.View cancel(SessionUser user, String id) {
    Job j = get(user, id);
    if (j.isRemote()) {
      if (!j.status().finished()) mirror.requestCancel(id);
      return j.view();
    }
    cancelLocal(j);
    publish(j);
    return j.view();
  }

  /**
   * Cancels a job of this replica. One that hasn't started yet also leaves its queue now, with its
   * work and whatever that holds (an import's uploaded file): before, it stayed queued, holding
   * them, until a thread got to it (JOB-03).
   */
  private void cancelLocal(Job j) {
    if (!j.cancel() || j.status() != Job.Status.CANCELLED) return;
    boolean dropped = false;
    synchronized (this) {
      ArrayDeque<Waiting> queue = metricsWaiting.get(j.owner);
      if (queue != null && queue.removeIf(w -> w.job() == j)) {
        dropped = true;
        if (queue.isEmpty()) metricsWaiting.remove(j.owner);
      }
    }
    // The pool's own task: removed only if no thread took it yet (then execute() sees the
    // cancellation and ends it). A metrics task held one of its owner's places on the pool.
    if (!dropped && j.future instanceof Runnable task) {
      if (analysis.remove(task)) {
        dropped = true;
      } else if (metrics.remove(task)) {
        dropped = true;
        metricsFinished(j.owner);
      }
      if (dropped) j.future.cancel(false);
    }
    if (dropped) j.done.complete(null);
  }

  public void markSeen(SessionUser user, List<String> ids) {
    for (String id : ids) {
      Job j;
      synchronized (this) {
        j = jobs.get(id);
        if (j != null && j.owner.equals(user.key())) j.markSeen();
      }
      if (mirror == null) continue;
      if (j != null) {
        publish(j);
      } else {
        try {
          Job remote = mirror.find(id, false);
          if (remote != null && remote.owner.equals(user.key())) mirror.markSeen(id);
        } catch (RuntimeException e) {
          log.warn("Could not mark shared job {} seen: {}", LogSafe.of(id), LogSafe.of(e.getMessage()));
        }
      }
    }
  }

  /** Remove a finished job from the list (a running one is cancelled first). */
  public void dismiss(SessionUser user, String id) {
    Job j = get(user, id);
    if (j.isRemote()) {
      if (j.status().finished()) mirror.delete(id);
      // A job whose replica stopped can't be cancelled: it is removed.
      else if (!mirror.deleteStopped(id)) mirror.requestCancel(id);
      return;
    }
    cancelLocal(j);
    boolean removed;
    synchronized (this) {
      removed = j.status().finished() && jobs.remove(id, j);
    }
    if (removed && mirror != null) mirror.delete(id);
  }

  /**
   * Writes the shared copy of a background job. A job that is not (yet) in the background is not
   * shown in any job list: a quick metrics job answered within its request is never written (JOB-04).
   */
  private void publish(Job job) {
    if (mirror != null && !job.isRemote() && job.background()) mirror.publish(job);
  }

  /**
   * With the shared database, every 2 seconds (on the {@link #heartbeat} thread): writes the
   * progress of this replica's jobs (and the heartbeat of the unfinished ones), acts on cancel
   * requests made on other replicas, fails the jobs of replicas that stopped, and drops expired jobs.
   */
  void syncShared() {
    if (mirror == null) return;
    try {
      List<Job> local;
      synchronized (this) {
        local = new ArrayList<>(jobs.values());
      }
      for (Job j : local) publish(j);
      mirror.heartbeat();
      for (String id : mirror.cancelRequests()) {
        Job j;
        synchronized (this) {
          j = jobs.get(id);
        }
        if (j != null) {
          cancelLocal(j);
          publish(j);
        }
      }
      mirror.expire(retain);
    } catch (RuntimeException e) {
      log.warn("Could not synchronize the shared jobs: {}", LogSafe.of(e.getMessage()));
    }
  }

  /** Wait for a job (tests). */
  public void await(Job job, Duration timeout) throws Exception {
    job.done.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
  }

  @Override
  public void destroy() {
    if (heartbeat != null) heartbeat.shutdownNow();
    // Unfinished jobs end with this process: say so in the shared copy before the threads stop.
    List<Job> local;
    synchronized (this) {
      local = new ArrayList<>(jobs.values());
    }
    for (Job j : local) {
      if (!j.fail(JobMirror.STOPPED, null)) continue;
      publish(j);
      j.done.complete(null);
    }
    metrics.shutdownNow();
    analysis.shutdownNow();
  }
}
