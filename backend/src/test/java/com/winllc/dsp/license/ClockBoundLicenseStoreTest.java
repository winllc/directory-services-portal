package com.winllc.dsp.license;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.enssolutions.license.LicenseStore;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * With the shared database, the latest time seen is never recorded more than an hour past the
 * database's clock (LIC-01): one replica's clock that jumped ahead no longer moves every replica's
 * license checks forward.
 */
class ClockBoundLicenseStoreTest {
  static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");

  /** Records what it is asked to raise the time to, and keeps the highest, as the database store does. */
  static final class Recording implements LicenseStore {
    final List<Instant> raised = new ArrayList<>();
    Instant stored;

    @Override
    public Optional<Instant> raiseLatestTimeSeen(Instant time) {
      raised.add(time);
      if (stored == null || stored.isBefore(time)) stored = time;
      return Optional.of(stored);
    }

    @Override public Optional<Object> licenseVersion() { return Optional.empty(); }
    @Override public Optional<StoredLicense> readLicense() { return Optional.empty(); }
    @Override public void writeLicense(String text) {}
    @Override public String installationId(String candidate) { return candidate; }
    @Override public int highestRevision(String licenseId) { return 0; }
    @Override public int raiseRevision(String licenseId, int revision) { return revision; }
    @Override public Duration recheckInterval() { return Duration.ofSeconds(5); }
    @Override public String location() { return "the database"; }
  }

  final Recording database = new Recording();
  final AtomicReference<Instant> databaseClock = new AtomicReference<>(NOW);

  ClockBoundLicenseStore store() {
    return new ClockBoundLicenseStore(database, null, Licensing.PRODUCT, databaseClock::get);
  }

  @Test
  void aReplicaClockAheadOfTheDatabaseRecordsNoMoreThanAnHourPastIt() throws IOException {
    ClockBoundLicenseStore store = store();
    Optional<Instant> seen = store.raiseLatestTimeSeen(NOW.plus(Duration.ofDays(730)));
    assertThat(database.raised).containsExactly(NOW.plus(ClockBoundLicenseStore.MARGIN));
    assertThat(seen).contains(NOW.plus(ClockBoundLicenseStore.MARGIN));
    assertThat(store.lastSeen()).isEqualTo(seen);
    // A replica with the right clock is then not behind: its licenses are checked as of its own time.
    assertThat(new LicenseClock(java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC), Optional.empty()).behind(seen.get())).isEmpty();
  }

  @Test
  void aDatabaseClockAheadOfTheReplicaChangesNothing() throws IOException {
    databaseClock.set(NOW.plus(Duration.ofDays(730)));
    store().raiseLatestTimeSeen(NOW);
    assertThat(database.raised).containsExactly(NOW);
  }

  @Test
  void clocksThatAgreeWithinTheMarginRecordTheReplicasTime() throws IOException {
    Instant replica = NOW.plus(Duration.ofMinutes(59));
    store().raiseLatestTimeSeen(replica);
    assertThat(database.raised).containsExactly(replica);
  }

  @Test
  void aDatabaseClockThatCannotBeReadRecordsNothing() {
    ClockBoundLicenseStore store = new ClockBoundLicenseStore(database, null, Licensing.PRODUCT, () -> {
      throw new IOException("connection refused");
    });
    // The license manager then checks against its clock alone and asks again in 5 minutes, as for any store error.
    assertThatThrownBy(() -> store.raiseLatestTimeSeen(NOW)).isInstanceOf(IOException.class);
    assertThat(database.raised).isEmpty();
  }

  @Test
  void everythingElseIsTheDatabaseStores() throws IOException {
    ClockBoundLicenseStore store = store();
    assertThat(store.recheckInterval()).isEqualTo(Duration.ofSeconds(5));
    assertThat(store.location()).isEqualTo("the database");
    assertThat(store.installationId("DP-1")).isEqualTo("DP-1");
    assertThat(store.raiseRevision("lic", 3)).isEqualTo(3);
  }
}
