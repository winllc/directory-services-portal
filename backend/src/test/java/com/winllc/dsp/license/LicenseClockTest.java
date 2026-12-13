package com.winllc.dsp.license;

import static org.assertj.core.api.Assertions.assertThat;

import com.enssolutions.license.LicenseCheck;
import com.enssolutions.license.LicenseManager;
import com.enssolutions.license.LicenseState;
import com.enssolutions.license.LicenseVerifier;
import com.winllc.dsp.TestLicenseText;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * One server with its license state in files (LIC-01): a clock that jumped ahead for a moment leaves
 * licenses checked as of that later time once it is put right, and an administrator's reset puts
 * them back on the clock.
 */
class LicenseClockTest {
  static final Duration TWO_YEARS = Duration.ofDays(730);
  static final LicenseVerifier VERIFIER = LicenseVerifier.trusting(TestLicenseText.PUBLIC_KEY);

  @TempDir Path dir;
  final MutableClock clock = new MutableClock();
  Licensing licensing;

  @AfterEach
  void stop() {
    if (licensing != null) licensing.destroy();
  }

  LicenseManager manager() {
    return new LicenseManager(Licensing.PRODUCT, VERIFIER, dir.resolve("license.lic"), dir.resolve("state"), Optional.empty(), clock);
  }

  Path recordedFile() {
    return dir.resolve("state").resolve(LicenseClock.LATEST_TIME_SEEN);
  }

  /** A license ending in 200 days, and the clock jumped two years ahead long enough for it to be recorded. */
  void jumpAheadAndBack() throws Exception {
    LicenseManager first = manager();
    assertThat(first.install(TestLicenseText.endingIn(200)).state()).isEqualTo(LicenseState.VALID);
    clock.shift(TWO_YEARS);
    assertThat(manager().current().state()).isEqualTo(LicenseState.EXPIRED);
    clock.shift(Duration.ZERO);
  }

  @Test
  void theLibraryAloneKeepsCheckingAsOfTheTimeAClockThatRanAheadRecorded() throws Exception {
    jumpAheadAndBack();
    // The clock is right again, but the time recorded while it was ahead stays: the license reads as expired.
    LicenseCheck after = manager().current();
    assertThat(after.state()).isEqualTo(LicenseState.EXPIRED);
    assertThat(after.message()).contains("clock is behind a time this installation has already seen");
  }

  @Test
  void anAdministratorsResetPutsLicenseChecksBackOnTheClock() throws Exception {
    jumpAheadAndBack();
    licensing = new Licensing(manager(), this::manager, new LicenseClock(clock, Optional.empty()), Duration.ZERO);
    assertThat(licensing.current().state()).isEqualTo(LicenseState.EXPIRED);
    LicenseClock.Behind behind = licensing.clockBehind().orElseThrow();
    assertThat(behind.recorded()).isAfter(Instant.now().plus(TWO_YEARS).minus(Duration.ofMinutes(5)));
    assertThat(behind.checkedAs()).isEqualTo(behind.recorded().minus(LicenseClock.TOLERANCE));

    Instant before = Instant.now();
    LicenseClock.Reset reset = licensing.resetClock();
    assertThat(reset.changed()).isTrue();
    assertThat(reset.recorded()).isEqualTo(behind.recorded());
    assertThat(reset.now()).isBetween(before.truncatedTo(ChronoUnit.MILLIS), Instant.now());
    // The new manager's first check records its own time straight after.
    assertThat(Instant.parse(Files.readString(recordedFile()).trim())).isBetween(reset.now(), Instant.now());

    LicenseCheck check = licensing.current();
    assertThat(check.state()).isEqualTo(LicenseState.VALID);
    assertThat(check.message()).doesNotContain("clock");
    assertThat(licensing.clockBehind()).isEmpty();
  }

  @Test
  void thereIsNothingToResetWhileTheClockIsWithinADayOfTheRecordedTime() throws Exception {
    LicenseManager m = manager();
    m.install(TestLicenseText.endingIn(200));
    clock.shift(Duration.ofHours(20));
    m = manager();
    m.current();
    clock.shift(Duration.ZERO);
    String recorded = Files.readString(recordedFile());
    licensing = new Licensing(manager(), this::manager, new LicenseClock(clock, Optional.empty()), Duration.ZERO);

    LicenseClock.Reset reset = licensing.resetClock();
    assertThat(reset.changed()).isFalse();
    assertThat(Files.readString(recordedFile())).isEqualTo(recorded);
    assertThat(licensing.clockBehind()).isEmpty();
  }

  @Test
  void aResetNeverGoesBackPastThisReleasesBuildDate() throws Exception {
    jumpAheadAndBack();
    // A clock that reads before the build date is wrong: the reset goes no further back than that date.
    Instant built = Instant.now().plus(Duration.ofDays(3)).truncatedTo(ChronoUnit.MILLIS);
    licensing = new Licensing(manager(), this::manager, new LicenseClock(clock, Optional.of(built)), Duration.ZERO);
    LicenseClock.Reset reset = licensing.resetClock();
    assertThat(reset.changed()).isTrue();
    assertThat(reset.now()).isEqualTo(built);
    assertThat(Files.readString(recordedFile()).trim()).isEqualTo(built.toString());
  }

  @Test
  void withoutAFactoryTheResetTakesEffectWhenTheManagerNextAsks() throws Exception {
    jumpAheadAndBack();
    // A manager handed in (as the tests' own) can't be replaced: the reset says so, and the file is reset anyway.
    licensing = new Licensing(manager(), null, new LicenseClock(clock, Optional.empty()), Duration.ZERO);
    assertThat(licensing.reloads()).isFalse();
    assertThat(licensing.resetClock().changed()).isTrue();
    assertThat(manager().current().state()).isEqualTo(LicenseState.VALID);
  }
}
