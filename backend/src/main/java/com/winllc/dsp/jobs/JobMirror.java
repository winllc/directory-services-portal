package com.winllc.dsp.jobs;

import com.winllc.dsp.util.LogSafe;
import com.winllc.dsp.analysis.AnalysisResult;
import com.winllc.dsp.cluster.Cluster;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The shared copy of background jobs ({@code dsp_job}), so a user's job list, progress and
 * results show whichever replica a request reaches. The replica running a job writes its view when
 * it changes (and its result once it succeeded); others read it from here and ask for a cancel by
 * setting a flag that the running replica acts on.
 *
 * <p>{@code updated_at} is the running replica's heartbeat: it touches the rows of its unfinished
 * jobs on every sync. An unfinished row whose heartbeat is older than {@link #STOPPED_AFTER} belongs
 * to a replica that stopped; any replica marks it failed, and it no longer counts as active.
 */
final class JobMirror {
  private static final Logger log = LoggerFactory.getLogger(JobMirror.class);

  private final JdbcTemplate jdbc;
  private final JsonMapper mapper;
  private final String replica;
  /** The revision of each local job last written. */
  private final Map<String, Long> published = new ConcurrentHashMap<>();

  /** An unfinished job whose replica has not touched it for this long is taken as stopped. */
  static final Duration STOPPED_AFTER = Duration.ofSeconds(30);
  /** The error of a job whose replica stopped before it finished. */
  static final String STOPPED = "The server running it stopped before it finished";
  private static final String STALE = "status IN ('QUEUED', 'RUNNING') AND updated_at < now() - ? * interval '1 millisecond'";
  // The four statements every replica runs every two seconds (DB-02). They are named so that the
  // test of their plans (JobMirrorPlansTest) explains the text that runs, not a copy of it.
  static final String HEARTBEAT_SQL = "UPDATE dsp_job SET updated_at = now() WHERE replica = ? AND status IN ('QUEUED', 'RUNNING')";
  static final String CANCEL_REQUESTS_SQL = "SELECT id FROM dsp_job WHERE replica = ? AND cancel_requested AND status IN ('QUEUED', 'RUNNING')";
  static final String STOPPED_SQL = "SELECT id, view_json FROM dsp_job WHERE " + STALE;
  static final String PAST_RETENTION_SQL = "DELETE FROM dsp_job WHERE finished_at IS NOT NULL AND finished_at < ?";

  JobMirror(Cluster cluster, JsonMapper mapper) {
    this.jdbc = cluster.jdbc();
    this.mapper = mapper;
    this.replica = cluster.replicaId();
  }

  /**
   * Writes a local job's view (and result, once it succeeded) when it changed since last time. One
   * write of the same job at a time; different jobs are written in parallel (before, one large
   * result being written held up every other job's progress and every request that started one).
   */
  void publish(Job job) {
    synchronized (job.publishing) {
      publishNow(job);
    }
  }

  private void publishNow(Job job) {
    Job.Snapshot snap = job.snapshot();
    Long last = published.get(job.id);
    if (last != null && last == snap.revision()) return;
    String result = null;
    if (snap.status() == Job.Status.SUCCEEDED && !job.resultPublished) {
      Object value = snap.result();
      try {
        result = mapper.writeValueAsString(Map.of("type", value instanceof AnalysisResult ? "analysis" : "json", "value", value == null ? "" : value));
      } catch (RuntimeException e) {
        log.warn("Could not share the result of job {}: {}", LogSafe.of(job.id), LogSafe.of(e.getMessage()));
      }
    }
    try {
      jdbc.update("""
          INSERT INTO dsp_job (id, owner, replica, view_json, result_json, status, background, created_at, finished_at)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
          ON CONFLICT (id) DO UPDATE SET view_json = EXCLUDED.view_json, status = EXCLUDED.status, background = EXCLUDED.background,
            result_json = coalesce(EXCLUDED.result_json, dsp_job.result_json), finished_at = EXCLUDED.finished_at, updated_at = now()""",
          job.id, job.owner, replica, mapper.writeValueAsString(snap.view()), result, snap.status().name(), snap.background(),
          Timestamp.from(job.createdAt), snap.finishedAt() == null ? null : Timestamp.from(snap.finishedAt()));
      published.put(job.id, snap.revision());
      // Only once it is written (JOB-06): before, a failed write left the shared result empty for good.
      if (result != null) job.resultPublished = true;
    } catch (RuntimeException e) {
      log.warn("Could not share job {}: {}", LogSafe.of(job.id), LogSafe.of(e.getMessage()));
    }
  }

  void forget(String id) {
    published.remove(id);
  }

  /**
   * Asks the replicas running an unfinished job about this target to stop it. The target is in
   * the job's view, so the unfinished jobs (a handful) are read and compared here.
   */
  void requestCancelOf(String type, String targetId) {
    for (Map<String, Object> row : jdbc.queryForList("SELECT id, view_json FROM dsp_job WHERE status IN ('QUEUED', 'RUNNING') AND NOT cancel_requested")) {
      Job.Target target;
      try {
        target = mapper.readValue((String) row.get("view_json"), Job.View.class).target();
      } catch (RuntimeException e) {
        continue;
      }
      if (target != null && type.equals(target.type()) && java.util.Objects.equals(targetId, target.id())) requestCancel((String) row.get("id"));
    }
  }

  private record Row(String owner, String view, String result, boolean background, boolean present) {}

  private final RowMapper<Row> rows = (rs, i) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), true);

  /** A job from the shared table, or null. {@code withResult}: also read its result. */
  Job find(String id, boolean withResult) {
    List<Row> found = jdbc.query("SELECT owner, view_json, " + (withResult ? "result_json" : "NULL") + ", background FROM dsp_job WHERE id = ?", rows, id);
    return found.isEmpty() ? null : toJob(found.get(0));
  }

  /** The user's background jobs, newest first. */
  List<Job> backgroundOf(String owner) {
    return jdbc.query("SELECT owner, view_json, NULL, background FROM dsp_job WHERE owner = ? AND background ORDER BY created_at DESC", rows, owner)
        .stream().map(this::toJob).toList();
  }

  /**
   * The user's unfinished jobs on the other replicas (those still running). This replica's own
   * are counted from memory, foreground ones included, which the table doesn't hold (JOB-08).
   */
  long activeElsewhere(String owner) {
    Long n = jdbc.queryForObject("SELECT count(*) FROM dsp_job WHERE owner = ? AND replica <> ? AND status IN ('QUEUED', 'RUNNING') AND updated_at >= now() - ? * interval '1 millisecond'",
        Long.class, owner, replica, STOPPED_AFTER.toMillis());
    return n == null ? 0 : n;
  }

  boolean exists(String id) {
    return !jdbc.queryForList("SELECT 1 FROM dsp_job WHERE id = ?", id).isEmpty();
  }

  void requestCancel(String id) {
    jdbc.update("UPDATE dsp_job SET cancel_requested = true WHERE id = ?", id);
  }

  void markSeen(String id) {
    Job j = find(id, false);
    if (j == null) return;
    j.markSeen();
    jdbc.update("UPDATE dsp_job SET view_json = ? WHERE id = ?", mapper.writeValueAsString(j.view()), id);
  }

  void delete(String id) {
    jdbc.update("DELETE FROM dsp_job WHERE id = ?", id);
    published.remove(id);
  }

  /** Deletes an unfinished job whose replica stopped; false when it is still running somewhere. */
  boolean deleteStopped(String id) {
    boolean deleted = jdbc.update("DELETE FROM dsp_job WHERE id = ? AND " + STALE, id, STOPPED_AFTER.toMillis()) > 0;
    if (deleted) published.remove(id);
    return deleted;
  }

  /** The heartbeat: touches this replica's unfinished jobs. */
  void heartbeat() {
    jdbc.update(HEARTBEAT_SQL, replica);
  }

  /** Ids of this replica's jobs that another replica asked to cancel. */
  List<String> cancelRequests() {
    return jdbc.queryForList(CANCEL_REQUESTS_SQL, String.class, replica);
  }

  /**
   * Marks the unfinished jobs of stopped replicas failed, and drops finished jobs past their
   * retention (any replica may run this).
   */
  void expire(Duration retain) {
    List<Map<String, Object>> stale = jdbc.queryForList(STOPPED_SQL, STOPPED_AFTER.toMillis());
    for (Map<String, Object> row : stale) {
      String id = (String) row.get("id");
      Job.View v = mapper.readValue((String) row.get("view_json"), Job.View.class);
      Job.View failed = new Job.View(v.id(), v.kind(), v.title(), "failed", v.target(), v.link(), v.entries(), v.expectedEntries(), null,
          v.createdAt(), v.startedAt(), Instant.now().toString(), STOPPED, v.seen(), v.reads(), v.asAdmin());
      // Conditional, so a replica that is still alive after all (its heartbeat came in meanwhile) keeps its job.
      int n = jdbc.update("UPDATE dsp_job SET status = 'FAILED', view_json = ?, finished_at = now() WHERE id = ? AND " + STALE,
          mapper.writeValueAsString(failed), id, STOPPED_AFTER.toMillis());
      if (n > 0) log.info("Job {} failed: the replica running it stopped", LogSafe.of(id));
    }
    jdbc.update(PAST_RETENTION_SQL, Timestamp.from(Instant.now().minus(retain)));
  }

  private Job toJob(Row r) {
    Job.View view = mapper.readValue(r.view(), Job.View.class);
    Object result = null;
    if (r.result() != null) {
      JsonNode node = mapper.readTree(r.result());
      JsonNode value = node.get("value");
      result = "analysis".equals(node.path("type").asString()) ? mapper.treeToValue(value, AnalysisResult.class) : value;
    }
    return Job.remote(view, r.owner(), result, r.background());
  }
}
