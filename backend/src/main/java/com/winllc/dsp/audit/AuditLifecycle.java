package com.winllc.dsp.audit;

import com.winllc.dsp.cluster.Cluster;
import com.enssolutions.license.LicenseCheck;
import com.winllc.dsp.license.Licensing;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * System events: {@code system.started} and {@code system.stopped}; {@code license.mode-changed}
 * whenever the license's mode differs from the one last recorded (checked at startup, every minute
 * and after an install); and the daily retention job ({@code audit.pruned}, {@code job.completed}).
 */
@Component
public class AuditLifecycle {
  private static final Logger log = LoggerFactory.getLogger(AuditLifecycle.class);

  private final AuditLog audit;
  private final AuditDelivery delivery;
  private final AuditProperties props;
  private final ObjectProvider<Licensing> licensing;
  private final AtomicBoolean started = new AtomicBoolean();
  private final Cluster cluster;

  public AuditLifecycle(AuditLog audit, AuditDelivery delivery, AuditProperties props, ObjectProvider<Licensing> licensing, Cluster cluster) {
    this.cluster = cluster;
    this.audit = audit;
    this.delivery = delivery;
    this.props = props;
    this.licensing = licensing;
  }

  @EventListener(ApplicationReadyEvent.class)
  void started() {
    if (!started.compareAndSet(false, true)) return;
    audit.event("system.started").system().detail("version", audit.version())
        .detail("retentionDays", props.getRetentionDays()).success();
    checkLicenseMode();
  }

  @PreDestroy
  void stopped() {
    if (!started.get()) return;
    audit.event("system.stopped").system().detail("version", audit.version()).success();
  }

  /** Records {@code license.mode-changed} when the mode differs from the last one recorded. */
  @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
  public void scheduledLicenseCheck() {
    cluster.runLocked("audit-license-mode", Duration.ofMinutes(2), Duration.ofSeconds(30), this::checkLicenseMode);
  }

  /**
   * Records {@code license.mode-changed} when the mode differs from the last one recorded (with
   * the shared database: by any replica, so the last one recorded is read again first).
   */
  public synchronized void checkLicenseMode() {
    Licensing l = licensing.getIfAvailable();
    if (l == null) return;
    LicenseCheck check;
    try {
      check = l.current();
    } catch (RuntimeException e) {
      return;
    }
    String mode = check.mode().name();
    AuditState state = delivery.state();
    state.refresh();
    String previous = state.licenseMode();
    if (mode.equals(previous)) return;
    audit.event("license.mode-changed").target("license", Licensing.PRODUCT, "License")
        .detail("mode.old", previous).detail("mode.new", mode).detail("state", check.state().name())
        .detail("message", check.message()).success();
    try {
      state.setLicenseMode(mode);
    } catch (IOException e) {
      log.error("Could not save the recorded license mode: {}", e.getMessage());
    }
  }

  /** Daily at 03:17: prunes per {@code ENS_AUDIT_RETENTION_DAYS} (0 keeps everything). */
  @Scheduled(cron = "0 17 3 * * *")
  public void retentionJob() {
    if (props.getRetentionDays() <= 0) return;
    // One replica prunes; the others find the lock held and skip this run.
    cluster.runLocked("audit-retention", Duration.ofHours(1), Duration.ofMinutes(5),
        () -> prune(Instant.now().minus(Duration.ofDays(props.getRetentionDays()))));
  }

  /**
   * Records {@code audit.retention-blocked} when the oldest event kept is older than the cutoff
   * (AUD-11): an output that stopped delivering, or a long run of events stamped ahead of their
   * time, used to stop retention without a word while the store kept growing.
   */
  private void reportIfBlocked(String cut, long delivered) {
    AuditStore store = audit.store();
    AuditStore.Stored oldest = store.first();
    if (oldest == null || oldest.time() == null || oldest.time().compareTo(cut) >= 0 || oldest.seq() >= store.headSeq()) return;
    List<String> behind = delivery.behind(oldest.seq());
    String why = oldest.seq() > delivered && !behind.isEmpty()
        ? "Events older than the retention period are kept because " + String.join(" and ", behind)
            + (behind.size() == 1 ? " has" : " have") + " not delivered them."
        : "Events older than the retention period are kept because events recorded after them carry later times"
            + " (the clock was ahead when they were recorded).";
    log.warn("Audit retention is blocked at seq {} ({}): {}", oldest.seq(), oldest.time(), why);
    audit.event("audit.retention-blocked").system().target("audit-log", Licensing.PRODUCT, "Audit log")
        .detail("oldestSeq", oldest.seq()).detail("oldestTime", oldest.time()).detail("deliveredSeq", delivered)
        .detail("outputsBehind", behind.isEmpty() ? null : String.join(",", behind))
        .detail("retentionDays", props.getRetentionDays()).failed(why);
  }

  /**
   * Deletes events older than {@code cutoff} that every enabled output has delivered, never the
   * newest one; records {@code audit.pruned} (when anything went) and {@code job.completed}.
   */
  public AuditStore.Pruned prune(Instant cutoff) {
    long began = System.nanoTime();
    long delivered = delivery.deliveredByAll();
    String cut = AuditLog.TIME.format(cutoff);
    try {
      AuditStore.Pruned p = audit.store().prune(s -> s.seq() <= delivered && s.time() != null && s.time().compareTo(cut) < 0);
      if (p.count() > 0) {
        audit.event("audit.pruned").system().target("audit-log", Licensing.PRODUCT, "Audit log")
            .detail("count", p.count()).detail("fromSeq", p.fromSeq()).detail("toSeq", p.toSeq())
            .detail("fromTime", p.fromTime()).detail("toTime", p.toTime()).detail("retentionDays", props.getRetentionDays())
            .success();
      }
      audit.event("job.completed").system().target("job", "audit-retention", "Audit retention")
          .detail("count", p.count()).detail("durationMs", (System.nanoTime() - began) / 1_000_000).success();
      reportIfBlocked(cut, delivered);
      return p;
    } catch (IOException | RuntimeException e) {
      log.error("Audit retention failed: {}", e.getMessage(), e);
      audit.event("job.failed").system().target("job", "audit-retention", "Audit retention")
          .detail("durationMs", (System.nanoTime() - began) / 1_000_000).failed(e.getMessage());
      return new AuditStore.Pruned(0, null, null, null, null);
    }
  }
}
