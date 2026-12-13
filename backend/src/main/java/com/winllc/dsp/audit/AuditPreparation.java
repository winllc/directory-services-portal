package com.winllc.dsp.audit;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Runs {@link AuditLog#prepare} at startup, first of the startup tasks: once the server answers its
 * liveness (and startup) probe, so a long conversion or import is not killed by it, and before it
 * reports ready, so it gets no traffic meanwhile (AUD-13). A failure stops the start, as before.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class AuditPreparation implements ApplicationRunner {
  private final AuditLog audit;

  AuditPreparation(AuditLog audit) {
    this.audit = audit;
  }

  @Override
  public void run(ApplicationArguments args) {
    audit.prepare();
  }
}
