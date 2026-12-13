package com.winllc.dsp.license;

import com.enssolutions.license.LicenseCheck;
import com.enssolutions.license.LicenseManager;
import com.enssolutions.license.LicenseState;
import com.winllc.dsp.config.EnsProperties;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 *
 * <p>The recorded clock time (LIC-01, {@link LicenseClock}): {@link #resetClock()} lowers it when a
 * clock that ran ahead left licenses checked as of a later time, and replaces the manager, which
 * keeps the time it read for up to an hour. With the shared database, a replica whose manager still
 * checks as of a later time looks at the stored time every {@link #RECOVERY_CHECK} and replaces its
 * manager once another replica has reset it.
 */
@Component
public class Licensing implements DisposableBean {
  /** The product id in the ENS license catalog. */
  public static final String PRODUCT = "directory-portal";
  private static final Logger log = LoggerFactory.getLogger(Licensing.class);
  /** How often a replica checking as of a later time than its clock looks for a reset elsewhere. */
  static final Duration RECOVERY_CHECK = Duration.ofSeconds(30);

  /** A check, or why it couldn't be made, and when it was started (System.nanoTime). */
  private record Snapshot(LicenseCheck check, RuntimeException error, long startedAt) {
    LicenseCheck get() {
      if (error != null) throw new IllegalStateException(error.getMessage(), error);
      return check;
    }
  }

  private final AtomicReference<LicenseManager> licenses;
  /** Null when the manager was handed in (tests): then it isn't replaced after a reset. */
  private final LicenseManagerFactory factory;
  private final LicenseClock clock;
  private final AtomicReference<Long> recoveryCheckedAt = new AtomicReference<>();
  private final long recoveryNanos;
  private final long recheckNanos;
  private final AtomicReference<Snapshot> snapshot = new AtomicReference<>();
  private final AtomicBoolean refreshing = new AtomicBoolean();
  private final ExecutorService refresher;

  @org.springframework.beans.factory.annotation.Autowired
  public Licensing(LicenseManager licenses, LicenseManagerFactory factory, LicenseClock clock, EnsProperties ens) {
    this(licenses, factory, clock, ens.getLicenseRecheck());
  }

  Licensing(LicenseManager licenses, Duration recheck) {
    this(licenses, null, new LicenseClock(Clock.systemUTC(), Optional.empty()), recheck);
  }

  Licensing(LicenseManager licenses, LicenseManagerFactory factory, LicenseClock clock, Duration recheck) {
    this(licenses, factory, clock, recheck, RECOVERY_CHECK);
  }

  Licensing(LicenseManager licenses, LicenseManagerFactory factory, LicenseClock clock, Duration recheck, Duration recovery) {
    this.licenses = new AtomicReference<>(licenses);
    this.factory = factory;
    this.clock = clock;
    this.recoveryNanos = recovery.toNanos();
    this.recheckNanos = recheck == null || recheck.isNegative() ? 0 : recheck.toNanos();
    this.refresher = recheckNanos == 0 ? null : Executors.newSingleThreadExecutor(r -> {
      Thread t = new Thread(r, "license-check");
      t.setDaemon(true);
      return t;
    });
  }

  public LicenseManager manager() {
    return licenses.get();
  }

  /** The license as it stands (as of at most {@code ENS_LICENSE_RECHECK} ago). */
  public LicenseCheck current() {
    if (recheckNanos == 0) {
      LicenseCheck check = licenses.get().current();
      recoverIfReset();
      return check;
    }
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
    return recheckNanos == 0 ? licenses.get().current() : load().get();
  }

  /**
   * When licenses are checked as of an earlier time than the clock's because the recorded clock
   * time is ahead of it (LIC-01): that time, and the time checked as. Empty otherwise.
   */
  public Optional<LicenseClock.Behind> clockBehind() {
    return clock.behind(manager());
  }

  /**
   * Lowers the recorded clock time to the clock's own if licenses are checked as of a later time
   * because of it, and checks the license again with a new manager. The caller audits it.
   *
   * @throws UnsupportedOperationException when the store keeps no time the portal can change
   */
  public LicenseClock.Reset resetClock() throws IOException {
    LicenseManager m = manager();
    LicenseClock.Reset reset;
    synchronized (m) { // the manager's own lock: it records no time meanwhile
      reset = clock.reset(m);
    }
    if (reset.changed()) reload();
    return reset;
  }

  /** Whether a reset takes effect on this server at once ({@link #reload()} can replace the manager). */
  public boolean reloads() {
    return factory != null;
  }

  /** Replaces the manager with a new one, which reads the recorded time afresh, and checks the license. */
  void reload() {
    if (factory == null) return;
    licenses.set(factory.create());
    recoveryCheckedAt.set(null);
    refresh();
  }

  /**
   * With the shared database: if this manager checks as of a later time than the clock's, looks
   * (at most every {@link #RECOVERY_CHECK}) whether the stored time has since been reset on another
   * replica, and replaces the manager if so.
   */
  private void recoverIfReset() {
    if (factory == null) return;
    LicenseManager m = manager();
    if (!(m.store() instanceof ClockBoundLicenseStore store) || clock.behind(m).isEmpty()) return;
    long now = System.nanoTime();
    Long last = recoveryCheckedAt.get();
    if (last != null && now - last < recoveryNanos) return;
    if (!recoveryCheckedAt.compareAndSet(last, now)) return;
    try {
      Optional<Instant> stored = store.stored();
      if (stored.isEmpty() || clock.behind(stored.get()).isEmpty()) {
        log.info("The recorded license clock time was reset (now {}): checking the license against this server's clock again.",
            stored.map(Object::toString).orElse("none"));
        if (licenses.compareAndSet(m, factory.create())) recoveryCheckedAt.set(null);
      }
    } catch (IOException | RuntimeException e) {
      log.debug("Cannot read the recorded license clock time: {}", e.getMessage());
    }
  }

  private Snapshot load() {
    long started = System.nanoTime();
    Snapshot s;
    try {
      s = new Snapshot(licenses.get().current(), null, started);
    } catch (RuntimeException e) {
      s = new Snapshot(null, e, started);
    }
    // A check started earlier (a slow one in the background) doesn't replace a later one.
    Snapshot fresh = s;
    snapshot.accumulateAndGet(fresh, (current, next) -> current == null || next.startedAt() - current.startedAt() >= 0 ? next : current);
    recoverIfReset();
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
