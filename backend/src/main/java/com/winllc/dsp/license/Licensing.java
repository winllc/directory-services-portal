package com.winllc.dsp.license;

import com.enssolutions.license.LicenseCheck;
import com.enssolutions.license.LicenseManager;
import com.enssolutions.license.LicenseState;
import com.winllc.dsp.config.EnsProperties;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

/**
 * The portal's questions to the installed license. Wraps the library's {@link LicenseManager}.
 *
 * <p>Every API request asks (the license interceptor, then features), and the manager answers one
 * caller at a time, reading its store (a file's time and the revisions file, or the shared
 * database) under that lock. So a check is reused for {@code ENS_LICENSE_RECHECK} (2 s): requests
 * take it without waiting, and once it is older one background thread makes the next while they
 * go on with it (LIC-02). A store that can't be reached (a database fail-over, LIC-03) holds up
 * that thread, not the requests. A check that failed is reused the same way, so every request in
 * those seconds gets the same answer. An upload on this replica is in force at once
 * ({@link #refresh()}).
 */
@Component
public class Licensing implements DisposableBean {
  /** The product id in the ENS license catalog. */
  public static final String PRODUCT = "directory-portal";

  /** A check, or why it couldn't be made, and when it was started (System.nanoTime). */
  private record Snapshot(LicenseCheck check, RuntimeException error, long startedAt) {
    LicenseCheck get() {
      if (error != null) throw new IllegalStateException(error.getMessage(), error);
      return check;
    }
  }

  private final LicenseManager licenses;
  private final long recheckNanos;
  private final AtomicReference<Snapshot> snapshot = new AtomicReference<>();
  private final AtomicBoolean refreshing = new AtomicBoolean();
  private final ExecutorService refresher;

  @org.springframework.beans.factory.annotation.Autowired
  public Licensing(LicenseManager licenses, EnsProperties ens) {
    this(licenses, ens.getLicenseRecheck());
  }

  Licensing(LicenseManager licenses, Duration recheck) {
    this.licenses = licenses;
    this.recheckNanos = recheck == null || recheck.isNegative() ? 0 : recheck.toNanos();
    this.refresher = recheckNanos == 0 ? null : Executors.newSingleThreadExecutor(r -> {
      Thread t = new Thread(r, "license-check");
      t.setDaemon(true);
      return t;
    });
  }

  public LicenseManager manager() {
    return licenses;
  }

  /** The license as it stands (as of at most {@code ENS_LICENSE_RECHECK} ago). */
  public LicenseCheck current() {
    if (recheckNanos == 0) return licenses.current();
    Snapshot s = snapshot.get();
    if (s == null) return load().get();
    if (System.nanoTime() - s.startedAt() >= recheckNanos && refreshing.compareAndSet(false, true)) {
      try {
        refresher.execute(() -> {
          try {
            load();
          } finally {
            refreshing.set(false);
          }
        });
      } catch (RejectedExecutionException e) {
        refreshing.set(false);
      }
    }
    return s.get();
  }

  /** Checks the license now (after an upload on this replica), for this and the following requests. */
  public LicenseCheck refresh() {
    return recheckNanos == 0 ? licenses.current() : load().get();
  }

  private Snapshot load() {
    long started = System.nanoTime();
    Snapshot s;
    try {
      s = new Snapshot(licenses.current(), null, started);
    } catch (RuntimeException e) {
      s = new Snapshot(null, e, started);
    }
    // A check started earlier (a slow one in the background) doesn't replace a later one.
    Snapshot fresh = s;
    snapshot.accumulateAndGet(fresh, (current, next) -> current == null || next.startedAt() - current.startedAt() >= 0 ? next : current);
    return s;
  }

  /**
   * Whether a feature may be used now. In full effect (valid or in grace): the license lists it.
   * Read-only (expired past grace, or a perpetual license not covering this release): the license
   * lists it, and the read-only rule (GET only) is applied separately, so data stays visible.
   * Unlicensed: nothing.
   */
  public boolean allows(LicensedFeature feature) {
    return allows(current(), feature);
  }

  public static boolean allows(LicenseCheck check, LicensedFeature feature) {
    return switch (check.mode()) {
      case FULL -> check.isFeatureEnabled(feature.id());
      case READ_ONLY -> check.license().map(l -> l.features().contains(PRODUCT + "." + feature.id())).orElse(false);
      case UNLICENSED -> false;
    };
  }

  /** True when no license is in effect at all (only sign-in and the license screen work). */
  public boolean unlicensed() {
    return current().mode() == LicenseState.Mode.UNLICENSED;
  }

  @Override
  public void destroy() {
    if (refresher != null) refresher.shutdownNow();
  }
}
