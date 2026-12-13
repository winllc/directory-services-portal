package com.winllc.dsp.license;

import com.enssolutions.license.FileLicenseStore;
import com.enssolutions.license.LicenseManager;
import com.enssolutions.license.LicenseStore;
import com.winllc.dsp.util.DurableFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * The latest time the installation has seen, as the license library keeps it to stop a clock set
 * back from bringing an expired license back: whether licenses are being checked as of an earlier
 * time than the clock's because of it, and the administrators' reset (LIC-01).
 *
 * <p>The library checks licenses as of a day before that time whenever the clock is more than a day
 * behind it. If the time was recorded by a clock that ran ahead, every check after the clock is put
 * right is still made as of that later time, and the license can read as expired or read-only;
 * before, only editing the database or the state file by hand undid it. {@link #reset} lowers the
 * time to the clock's own (with the shared database, the later of this server's and the database's
 * clock), and only when it is more than the library's day ahead of it.
 *
 * <p>The reset gives an administrator nothing they couldn't do before by editing that row or file,
 * which the portal's operators can always reach; it is audited with both times, and it never sets
 * the time back past what either clock reads or this release's build date.
 */
public final class LicenseClock {
  /**
   * The library's tolerance ({@code LicenseManager.CLOCK_TOLERANCE}, not public): a clock up to this
   * much behind the recorded time is checked as itself.
   */
  static final Duration TOLERANCE = Duration.ofDays(1);
  /** The library's file in the state directory ({@code FileLicenseStore.LATEST_TIME_SEEN}, not public). */
  static final String LATEST_TIME_SEEN = "latest-time-seen";

  /** The recorded time, when licenses are checked as of a day before it rather than the clock's time. */
  public record Behind(Instant recorded, Instant checkedAs) {}

  /** What a reset did. {@code changed} is false when the recorded time was no longer ahead. */
  public record Reset(boolean changed, Instant recorded, Instant now, String location) {}

  private final Clock clock;
  private final Optional<Instant> releaseDate;

  public LicenseClock(Clock clock, Optional<Instant> releaseDate) {
    this.clock = clock;
    this.releaseDate = releaseDate;
  }

  /**
   * Whether this manager checks licenses as of an earlier time than the clock's: with the shared
   * database, the time it last read; with files, the state file (which only this server writes).
   * Empty when it doesn't, or when its store keeps no time this can read.
   */
  Optional<Behind> behind(LicenseManager manager) {
    Optional<Instant> recorded;
    try {
      recorded = seenBy(manager.store());
    } catch (IOException e) {
      return Optional.empty();
    }
    return recorded.flatMap(this::behind);
  }

  Optional<Behind> behind(Instant recorded) {
    Instant checkedAs = recorded.minus(TOLERANCE);
    return clock.instant().isBefore(checkedAs) ? Optional.of(new Behind(recorded, checkedAs)) : Optional.empty();
  }

  private Optional<Instant> seenBy(LicenseStore store) throws IOException {
    if (store instanceof ClockBoundLicenseStore shared) return shared.lastSeen();
    if (store instanceof FileLicenseStore file) return readFile(file.stateDir());
    return Optional.empty();
  }

  /** The latest time seen as stored now, read afresh. */
  Optional<Instant> stored(LicenseStore store) throws IOException {
    if (store instanceof ClockBoundLicenseStore shared) return shared.stored();
    if (store instanceof FileLicenseStore file) return readFile(file.stateDir());
    return Optional.empty();
  }

  /**
   * Lowers the recorded time to now if licenses are checked as of an earlier time because of it.
   * The caller holds the manager's lock (no check records a time meanwhile) and replaces the
   * manager afterwards, which holds the old time until then.
   *
   * @throws UnsupportedOperationException for a store that keeps no time this can change
   */
  Reset reset(LicenseManager manager) throws IOException {
    LicenseStore store = manager.store();
    Instant now = clock.instant();
    if (store instanceof ClockBoundLicenseStore shared) {
      // The later of the two clocks: a clock set back on one of them doesn't take the time back with it.
      Instant database = shared.databaseNow();
      if (database.isAfter(now)) now = database;
    } else if (!(store instanceof FileLicenseStore)) {
      throw new UnsupportedOperationException("This license store keeps no recorded time the portal can reset.");
    }
    if (releaseDate.isPresent() && releaseDate.get().isAfter(now)) now = releaseDate.get();
    now = now.truncatedTo(ChronoUnit.MILLIS);
    Optional<Instant> recorded = stored(store);
    if (recorded.isEmpty() || !recorded.get().minus(TOLERANCE).isAfter(now)) {
      return new Reset(false, recorded.orElse(null), now, store.location());
    }
    boolean changed;
    if (store instanceof ClockBoundLicenseStore shared) {
      changed = shared.lower(now);
    } else {
      Path file = ((FileLicenseStore) store).stateDir().resolve(LATEST_TIME_SEEN);
      DurableFiles.write(file, (now + "\n").getBytes(StandardCharsets.UTF_8), DurableFiles.Option.UNIQUE_TEMP);
      changed = true;
    }
    return new Reset(changed, recorded.get(), now, store.location());
  }

  private static Optional<Instant> readFile(Path stateDir) throws IOException {
    try {
      return Optional.of(Instant.parse(Files.readString(stateDir.resolve(LATEST_TIME_SEEN), StandardCharsets.UTF_8).trim()));
    } catch (NoSuchFileException e) {
      return Optional.empty();
    } catch (DateTimeParseException e) {
      return Optional.empty(); // the library starts again from the clock's time
    }
  }
}
