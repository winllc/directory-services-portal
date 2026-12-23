package com.winllc.dsp.audit;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.ClusterLeader;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * The audit outputs and their delivery state: stdout and the file (synchronous, see
 * {@link AuditOutputs}), and the background forwarders to Splunk HEC and syslog with their cursors
 * in {@link AuditState}. Logs one line per output at startup (never the HEC token).
 *
 * <p>With the shared database the forwarders run on one replica only, the {@link ClusterLeader};
 * another takes over (from the shared cursors) when it stops.
 */
@Component
public class AuditDelivery implements AuditForwarder.Listener {
  private static final Logger log = LoggerFactory.getLogger(AuditDelivery.class);

  /** One row of the delivery status panel. */
  /**
   * {@code dropped}: for stdout and the file, the events not written to them since this server
   * started because they were blocked (null for the background outputs, which deliver from the
   * store and drop nothing).
   */
  public record OutputStatus(String output, boolean enabled, boolean background, String destination, Long lastDeliveredSeq,
      String lastDeliveredAt, Long backlog, String lastError, String lastErrorAt, String failingSince, Long dropped) {}

  private final AuditLog audit;
  private final AuditProperties props;
  private final AuditOutputs outputs;
  private final AuditState state;
  private final List<AuditForwarder> forwarders = new ArrayList<>();
  private final ObjectProvider<MeterRegistry> meters;
  private final Cluster cluster;
  private final ClusterLeader leader;

  public AuditDelivery(AuditLog audit, AuditProperties props, AuditOutputs outputs, JsonMapper mapper, ObjectProvider<MeterRegistry> meters,
      Cluster cluster, ClusterLeader leader) {
    this.audit = audit;
    this.meters = meters;
    this.props = props;
    this.outputs = outputs;
    this.cluster = cluster;
    this.leader = leader;
    this.state = new AuditState(audit.store().dir(), mapper, cluster.shared() ? cluster.documents() : null);
    if (props.getSplunk().enabled()) {
      forwarders.add(new SplunkHecForwarder(props.getSplunk(), audit.host(), audit.product(), audit.store(), state, this));
    }
    if (props.getSyslog().enabled()) {
      forwarders.add(new SyslogForwarder(props.getSyslog(), audit.host(), audit.product(), audit.store(), state, this));
    }
  }

  public AuditState state() {
    return state;
  }

  @EventListener(ApplicationReadyEvent.class)
  void start() {
    log.info("Audit output stdout: {}", outputs.stdoutEnabled() ? "enabled (ens.audit logger)" : "disabled");
    log.info("Audit output file: {}", outputs.file() != null ? "enabled, " + outputs.file() + " (keep " + props.getFileKeep() + ")" : "disabled");
    SplunkHecForwarder splunk = (SplunkHecForwarder) forwarders.stream().filter(f -> f instanceof SplunkHecForwarder).findFirst().orElse(null);
    if (splunk == null) {
      log.info("Audit output splunk: disabled");
    } else {
      log.info("Audit output splunk: enabled, {} (sourcetype {}{}){}", splunk.destination(), props.getSplunk().getSourcetype(),
          props.getSplunk().getIndex().isBlank() ? "" : ", index " + props.getSplunk().getIndex(), splunk.hasToken() ? "" : "; NO TOKEN configured");
      if (props.getSplunk().isInsecure()) {
        log.warn("ENS_AUDIT_SPLUNK_INSECURE is true: the HEC server's certificate is NOT verified (trust-all). This is not FIPS 140-3"
            + " or DISA STIG appropriate; use it only in test setups.");
      }
    }
    AuditForwarder syslog = forwarders.stream().filter(f -> f instanceof SyslogForwarder).findFirst().orElse(null);
    log.info("Audit output syslog: {}", syslog == null ? "disabled" : "enabled, " + syslog.destination() + " (facility "
        + props.getSyslog().getFacility() + ")");
    if (forwarders.isEmpty()) return;
    if (!cluster.shared()) {
      forwarders.forEach(AuditForwarder::start);
      return;
    }
    log.info("Audit forwarders run on the cluster leader");
    leader.watch(this::leadership);
  }

  /** Starts the forwarders (from the shared cursors) on becoming the leader; stops them after. */
  private synchronized void leadership(boolean isLeader) {
    if (isLeader) {
      state.refresh();
      forwarders.forEach(AuditForwarder::start);
    } else {
      forwarders.forEach(AuditForwarder::stop);
    }
  }

  @PreDestroy
  void stop() {
    forwarders.forEach(AuditForwarder::stop);
  }

  /** The lowest seq every enabled background output has delivered (the head when there are none). */
  public long deliveredByAll() {
    if (cluster.shared() && !leader.isLeader()) state.refresh();
    long min = audit.store().headSeq();
    for (AuditForwarder f : forwarders) min = Math.min(min, f.cursor());
    return min;
  }

  /** The enabled background outputs that have not delivered {@code seq} yet. */
  public List<String> behind(long seq) {
    if (cluster.shared() && !leader.isLeader()) state.refresh();
    List<String> out = new ArrayList<>();
    for (AuditForwarder f : forwarders) {
      if (f.cursor() < seq) out.add(f.name());
    }
    return out;
  }

  /** The row of an output written as events are stored (stdout, the file), from what its queue says. */
  private static OutputStatus inline(String name, boolean enabled, String destination, long head, AuditLog.OutputQueue queue) {
    if (!enabled) return new OutputStatus(name, false, false, destination, null, null, null, null, null, null, null);
    String error = queue.dropped() == 0 ? null
        : queue.dropped() + (queue.dropped() == 1 ? " event was" : " events were") + " not written to this output since this server started,"
            + " because it was blocked. They are stored: the forwarders and the pull API deliver them from the store";
    return new OutputStatus(name, true, false, destination, head, null, (long) queue.queued(), error,
        queue.lastDropAt() == null ? null : queue.lastDropAt().toString(), null, queue.dropped());
  }

  public List<OutputStatus> status() {
    if (cluster.shared() && !leader.isLeader()) state.refresh();
    long head = audit.store().headSeq();
    List<OutputStatus> out = new ArrayList<>();
    // P2-AUD-11: these two rows always said "up to the head, backlog 0". They are written from a
    // queue that drops lines when the output is blocked: where stdout or the file is the way to
    // the SIEM, the page showed a healthy output while events never reached it.
    AuditLog.OutputQueue queue = audit.outputQueue();
    out.add(inline("stdout", outputs.stdoutEnabled(), "ens.audit logger", head, queue));
    out.add(inline("file", outputs.file() != null, outputs.file(), head, queue));
    for (String name : List.of("splunk", "syslog")) {
      AuditForwarder f = forwarders.stream().filter(x -> x.name().equals(name)).findFirst().orElse(null);
      if (f == null) {
        out.add(new OutputStatus(name, false, true, null, null, null, null, null, null, null, null));
      } else {
        AuditForwarder.Status s = f.status();
        out.add(new OutputStatus(name, true, true, s.destination(), s.lastDeliveredSeq(), s.lastDeliveredAt(), s.backlog(),
            s.lastError(), s.lastErrorAt(), s.failingSince(), null));
      }
    }
    return out;
  }

  @Override
  public void failed(String output, String error, Instant since) {
    audit.event("audit.delivery-failed").system().severity(AuditEvent.ALERT).target("audit-output", output, output)
        .detail("output", output).detail("error", error).detail("failingSince", since.toString()).failed(error);
  }

  @Override
  public void attemptFailed(String output) {
    MeterRegistry registry = meters.getIfAvailable();
    if (registry != null) {
      Counter.builder("ens.audit.forward.failures").description("Failed audit deliveries to Splunk HEC or syslog")
          .tag("output", output).register(registry).increment();
    }
  }

  @Override
  public void recovered(String output, Instant failingSince) {
    audit.event("audit.delivery-recovered").system().severity(AuditEvent.NOTICE).target("audit-output", output, output)
        .detail("output", output).detail("failingSince", failingSince == null ? null : failingSince.toString()).success();
  }
}
