package com.winllc.dsp.config;

import com.enssolutions.license.LicenseState;
import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.ldap.Directories;
import com.winllc.dsp.ldap.DirectoryReachability;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.winllc.dsp.license.Licensing;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.Locale;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementPortType;
import org.springframework.boot.actuate.endpoint.EndpointFilter;
import org.springframework.boot.actuate.endpoint.EndpointId;
import org.springframework.boot.actuate.endpoint.web.ExposableWebEndpoint;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Health and metrics (ENS platform baseline). The readiness group covers what the API can't serve
 * without: the directory ({@code ldap}), the audit log ({@code auditLog}) and the data disk; the
 * liveness group only the application's own state. The Prometheus endpoint exists only on a
 * separate management port ({@code MANAGEMENT_SERVER_PORT}), never on the port users reach.
 */
@Configuration(proxyBeanMethods = false)
public class Observability {

  /** How long the readiness check waits for the directories, well within the probe's timeout. */
  static final Duration PROBE_WAIT = Duration.ofSeconds(2);
  /** How long a directory that did not answer is reported down without asking it again. */
  static final Duration PROBE_REUSE_DOWN = Duration.ofSeconds(10);

  /**
   * The directory answers (a root DSE read through the service account's pool). With several
   * enabled directories: UP while at least one answers, with each one's status in
   * {@code details.directories} and {@code details.degraded} true while some don't, so one directory
   * being down doesn't take the portal out of service; DOWN when none answers. Directories the
   * license leaves disabled are listed as DISABLED and not checked.
   *
   * <p>The directories are pinged in parallel and the check answers within {@link #PROBE_WAIT}
   * whatever they do ({@link DirectoryReachability}): a directory that accepts connections but never
   * answers is reported DOWN instead of holding the probe past its timeout.
   */
  @Bean
  HealthIndicator ldapHealthIndicator(Directories directories, DirectoryReachability reachability) {
    return () -> {
      List<Directories.Directory> enabled = directories.enabled();
      Map<Directories.Directory, DirectoryReachability.Result> results =
          reachability.check(enabled, PROBE_WAIT, Duration.ZERO, PROBE_REUSE_DOWN);
      if (directories.all().size() == 1) {
        DirectoryReachability.Result r = results.get(directories.primary());
        return r.up() ? Health.up().build() : Health.down().withDetail("error", r.error()).build();
      }
      Map<String, Object> details = new LinkedHashMap<>();
      int up = 0;
      for (Directories.Directory d : directories.all()) {
        Map<String, Object> one = new LinkedHashMap<>();
        DirectoryReachability.Result r = results.get(d);
        if (r == null) {
          one.put("status", "DISABLED");
        } else {
          if (r.up()) {
            one.put("status", "UP");
            up++;
          } else {
            one.put("status", "DOWN");
            one.put("error", r.error());
          }
          if (d.ldap().currentServer() != null) one.put("server", d.ldap().currentServer());
        }
        details.put(d.id(), one);
      }
      Health.Builder health = up == 0 ? Health.down() : Health.up();
      if (up > 0 && up < enabled.size()) health.withDetail("degraded", true);
      return health.withDetail("directories", details).build();
    };
  }

  /**
   * Audit events can be stored: changes and sign-ins are refused while they can't (the store is not
   * writable, or the audit trail is still being converted or imported at startup).
   */
  @Bean
  HealthIndicator auditLogHealthIndicator(AuditLog audit) {
    return () -> auditHealth(audit.unavailable(), audit.outputQueue());
  }

  /**
   * P2-AUD-11: lines dropped because stdout or the file was blocked leave the server ready (the
   * events are stored), but the detail says so: where that output is the way to the SIEM, the
   * events never reach it.
   */
  static Health auditHealth(String problem, AuditLog.OutputQueue queue) {
    if (problem != null) return Health.down().withDetail("error", problem).build();
    if (queue == null || queue.dropped() == 0) return Health.up().build();
    return Health.up().withDetail("outputDropped", queue.dropped()).withDetail("warning", queue.dropped()
        + " audit event(s) were not written to stdout or ENS_AUDIT_FILE since this server started, because the output was blocked. They are stored")
        .build();
  }

  /** {@code /actuator/prometheus} only on the management port; without one, not at all. */
  @Bean
  EndpointFilter<ExposableWebEndpoint> prometheusOnlyOnManagementPort(Environment environment) {
    EndpointId prometheus = EndpointId.of("prometheus");
    return endpoint -> !endpoint.getEndpointId().equals(prometheus) || ManagementPortType.get(environment) == ManagementPortType.DIFFERENT;
  }

  /**
   * {@code ens_license_mode{mode}} (1 for the mode in effect: full, read_only or unlicensed),
   * {@code ens_license_days_remaining} (NaN for a perpetual license or none) and
   * {@code ens_license_clock_behind} (1 while licenses are checked as of the recorded time, LIC-01).
   */
  @Bean
  MeterBinder licenseMeters(Licensing licensing) {
    return registry -> {
      for (LicenseState.Mode mode : LicenseState.Mode.values()) {
        Gauge.builder("ens.license.mode", licensing, l -> l.current().mode() == mode ? 1 : 0)
            .description("1 for the license mode in effect").tag("mode", mode.name().toLowerCase(Locale.ROOT)).register(registry);
      }
      Gauge.builder("ens.license.days.remaining", licensing, l -> l.current().daysLeft().map(Long::doubleValue).orElse(Double.NaN))
          .description("Days until the license (or its grace period) ends").register(registry);
      Gauge.builder("ens.license.clock.behind", licensing, l -> l.clockBehind().isPresent() ? 1 : 0)
          .description("1 when licenses are checked as of a later time than this server's clock, because the time the"
              + " installation recorded is more than a day ahead of it; an administrator can reset it on the license screen")
          .register(registry);
    };
  }
}
