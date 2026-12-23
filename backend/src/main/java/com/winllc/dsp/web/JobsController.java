package com.winllc.dsp.web;

import com.winllc.dsp.analysis.AnalysisResult;
import com.winllc.dsp.jobs.Job;
import com.winllc.dsp.jobs.JobService;
import com.winllc.dsp.model.AccessLevel;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.service.EntryService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The signed-in user's background computations: progress, results, cancelling, notifications. */
@RestController
@RequestMapping("/api/jobs")
public class JobsController {
  private final JobService jobs;
  private final EntryService entries;

  public JobsController(JobService jobs, EntryService entries) {
    this.jobs = jobs;
    this.entries = entries;
  }

  public record SeenRequest(@NotNull @Size(max = 500) List<@Size(max = 64) String> ids) {}

  public record JobResult(Job.View job, Object result) {}

  /**
   * How endpoints answer work that may outlast the request: 200 with the value, or 202 with the
   * job that is still computing it ({@code {"pending": true, "job": {...}}}).
   */
  static ResponseEntity<Object> respond(JobService.Outcome outcome) {
    if (outcome.pending()) return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("pending", true, "job", outcome.job().view()));
    return ResponseEntity.ok(outcome.value());
  }

  static ResponseEntity<Object> accepted(Job job) {
    return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("pending", true, "job", job.view()));
  }

  @GetMapping
  public List<Job.View> list(@AuthenticationPrincipal SessionUser user) {
    return jobs.list(user);
  }

  @GetMapping("/{id}")
  public Job.View get(@AuthenticationPrincipal SessionUser user, @PathVariable String id) {
    return jobs.get(user, id).view();
  }

  /**
   * The finished job's result (the same body the starting endpoint would have returned). An
   * analysis result comes without its findings, which are paged from
   * {@code /api/admin/analysis/results/{job}/findings}.
   */
  @GetMapping("/{id}/result")
  public JobResult result(@AuthenticationPrincipal SessionUser user, @PathVariable String id) {
    Job job = jobs.getWithResult(user, id);
    switch (job.status()) {
      case SUCCEEDED -> {
        requireStillAllowed(user, job.view());
        Object result = job.result();
        return new JobResult(job.view(), result instanceof AnalysisResult r ? r.withoutFindings() : result);
      }
      case FAILED -> throw new ApiException(HttpStatus.CONFLICT, "The computation failed: " + job.error());
      case CANCELLED -> throw new ApiException(HttpStatus.CONFLICT, "The computation was cancelled");
      default -> throw new ApiException(HttpStatus.CONFLICT, "The computation is still running");
    }
  }

  /**
   * A result is shown only while its owner may still see what it was computed from (MET-15): every
   * directory it read, and for an analysis the administrator role.
   */
  private void requireStillAllowed(SessionUser user, Job.View view) {
    if ("analysis".equals(view.kind()) && !user.isAdmin()) {
      throw ApiException.forbidden("Only administrators can see analysis results");
    }
    // P2-JOB-05: an administrator may chart any attribute; a result computed that way is theirs
    // only while they still are one.
    if ("metrics".equals(view.kind()) && Boolean.TRUE.equals(view.asAdmin()) && !user.isAdmin()) {
      throw ApiException.forbidden("This result was computed with administrator rights you no longer have. Run it again.");
    }
    if (view.reads() == null) return;
    for (String definitionId : view.reads()) {
      DirectoryDefinition def;
      try {
        def = entries.definition(definitionId);
      } catch (ApiException e) {
        def = null;
      }
      if (def == null || !entries.access(user, def).atLeast(AccessLevel.READ)) {
        throw ApiException.forbidden("You no longer have access to a directory this result was computed from. Run it again.");
      }
    }
  }

  @PostMapping("/{id}/cancel")
  public Job.View cancel(@AuthenticationPrincipal SessionUser user, @PathVariable String id) {
    return jobs.cancel(user, id);
  }

  /** Mark finished jobs as seen (their "ready" notification has been shown). */
  @PostMapping("/seen")
  public ResponseEntity<Void> seen(@AuthenticationPrincipal SessionUser user, @Valid @RequestBody SeenRequest body) {
    jobs.markSeen(user, body.ids());
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/{id}")
  public ResponseEntity<Void> dismiss(@AuthenticationPrincipal SessionUser user, @PathVariable String id) {
    jobs.dismiss(user, id);
    return ResponseEntity.noContent().build();
  }
}
