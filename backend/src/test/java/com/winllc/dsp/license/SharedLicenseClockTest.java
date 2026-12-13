package com.winllc.dsp.license;

import static org.assertj.core.api.Assertions.assertThat;

import com.enssolutions.license.JdbcLicenseStore;
import com.enssolutions.license.LicenseCheck;
import com.enssolutions.license.LicenseManager;
import com.enssolutions.license.LicenseState;
import com.enssolutions.license.LicenseStore;
import com.enssolutions.license.LicenseVerifier;
import com.winllc.dsp.SharedDatabaseTest;
import com.winllc.dsp.TestLicenseText;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Several replicas on one database (PostgreSQL, LIC-01): a replica whose clock jumps ahead no
 * longer moves the other replicas' license checks forward, and a reset made on one replica is
 * followed by the others.
 */
@SharedDatabaseTest
class SharedLicenseClockTest {
  static final Duration TWO_YEARS = Duration.ofDays(730);
  static final LicenseVerifier VERIFIER = LicenseVerifier.trusting(TestLicenseText.PUBLIC_KEY);

  @TempDir Path dir;
  HikariDataSource ds;
  Licensing one;
  Licensing two;

  @AfterEach
  void close() {
    if (one != null) one.destroy();
    if (two != null) two.destroy();
    if (ds != null) ds.close();
  }

  LicenseManager replica(MutableClock clock, boolean bounded) {
    LicenseStore store = new JdbcLicenseStore(ds, Licensing.PRODUCT)
        .importingFileStateOnFirstUse(dir.resolve("license.lic"), dir.resolve("state"));
    if (bounded) store = new ClockBoundLicenseStore(store, ds, Licensing.PRODUCT);
    return new LicenseManager(Licensing.PRODUCT, VERIFIER, store, Optional.empty(), clock, Optional.empty());
  }

  Instant stored() {
    Long ms = new JdbcTemplate(ds).queryForObject("SELECT latest_seen_ms FROM ens_license_installation WHERE product = ?",
        Long.class, Licensing.PRODUCT);
    return ms == null ? null : Instant.ofEpochMilli(ms);
  }

  /** Replica A installs a license ending in 200 days, then its clock jumps two years ahead; replica B's is right. */
  LicenseCheck afterReplicaAJumps(boolean bounded) throws Exception {
    ds = LicenseDatabaseTest.database(null);
    MutableClock a = new MutableClock();
    assertThat(replica(a, bounded).install(TestLicenseText.endingIn(200)).state()).isEqualTo(LicenseState.VALID);
    a.shift(TWO_YEARS);
    // A's own checks use its clock: the license reads as expired there until the clock is put right.
    assertThat(replica(a, bounded).current().state()).isEqualTo(LicenseState.EXPIRED);
    return replica(new MutableClock(), bounded).current();
  }

  @Test
  void withTheLibraryAloneOneReplicasClockMovesEveryReplicaForward() throws Exception {
    LicenseCheck b = afterReplicaAJumps(false);
    assertThat(b.state()).isEqualTo(LicenseState.EXPIRED);
    assertThat(b.message()).contains("clock is behind a time this installation has already seen");
    assertThat(stored()).isAfter(Instant.now().plus(TWO_YEARS).minus(Duration.ofHours(1)));
  }

  @Test
  void heldToTheDatabasesClockTheOtherReplicasAreNotAffected() throws Exception {
    Instant before = Instant.now();
    LicenseCheck b = afterReplicaAJumps(true);
    assertThat(b.state()).isEqualTo(LicenseState.VALID);
    assertThat(b.message()).doesNotContain("clock");
    // No more than an hour past the database's clock (the same host's clock here).
    assertThat(stored()).isBetween(before, Instant.now().plus(ClockBoundLicenseStore.MARGIN));
  }

  @Test
  void aResetOnOneReplicaIsFollowedByTheOthers() throws Exception {
    ds = LicenseDatabaseTest.database(null);
    MutableClock clock = new MutableClock();
    replica(clock, true).install(TestLicenseText.endingIn(200));
    // A time recorded ahead before this release (or with both clocks ahead at once).
    new JdbcTemplate(ds).update("UPDATE ens_license_installation SET latest_seen_ms = ? WHERE product = ?",
        Instant.now().plus(TWO_YEARS).toEpochMilli(), Licensing.PRODUCT);
    LicenseClock licenseClock = new LicenseClock(clock, Optional.empty());
    LicenseManagerFactory factory = () -> replica(clock, true);
    one = new Licensing(factory.create(), factory, licenseClock, Duration.ZERO, Duration.ZERO);
    two = new Licensing(factory.create(), factory, licenseClock, Duration.ZERO, Duration.ZERO);
    assertThat(one.current().state()).isEqualTo(LicenseState.EXPIRED);
    assertThat(two.current().state()).isEqualTo(LicenseState.EXPIRED);
    assertThat(two.clockBehind()).isPresent();

    Instant before = Instant.now();
    LicenseClock.Reset reset = one.resetClock();
    assertThat(reset.changed()).isTrue();
    assertThat(reset.now()).isAfterOrEqualTo(before.minusMillis(1));
    assertThat(one.current().state()).isEqualTo(LicenseState.VALID);
    assertThat(one.clockBehind()).isEmpty();

    // Replica two's manager still holds the later time; its next check finds the reset and replaces it.
    two.current();
    assertThat(two.current().state()).isEqualTo(LicenseState.VALID);
    assertThat(two.clockBehind()).isEmpty();
    assertThat(stored()).isBefore(Instant.now().plus(Duration.ofMinutes(1)));
  }

  @Test
  void aResetTakesTheLaterOfThisServersAndTheDatabasesClock() throws Exception {
    ds = LicenseDatabaseTest.database(null);
    MutableClock clock = new MutableClock();
    replica(clock, true).install(TestLicenseText.endingIn(200));
    new JdbcTemplate(ds).update("UPDATE ens_license_installation SET latest_seen_ms = ? WHERE product = ?",
        Instant.now().plus(TWO_YEARS).toEpochMilli(), Licensing.PRODUCT);
    // This server's clock set back a year: the reset goes to the database's time, not this clock's.
    clock.shift(Duration.ofDays(-365));
    LicenseManagerFactory factory = () -> replica(clock, true);
    one = new Licensing(factory.create(), factory, new LicenseClock(clock, Optional.empty()), Duration.ZERO, Duration.ZERO);
    Instant before = Instant.now();
    LicenseClock.Reset reset = one.resetClock();
    assertThat(reset.changed()).isTrue();
    assertThat(reset.now()).isBetween(before.minusSeconds(5), Instant.now().plusSeconds(5));
    // So this server, its clock a year behind that, still checks as of the recorded time less a day.
    assertThat(one.clockBehind()).isPresent();
  }
}
