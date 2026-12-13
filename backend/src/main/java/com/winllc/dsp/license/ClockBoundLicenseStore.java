package com.winllc.dsp.license;

import com.enssolutions.license.LicenseException;
import com.enssolutions.license.LicenseStore;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The shared database's license store, with the latest time seen held to the database's clock
 * (LIC-01).
 *
 * <p>The library records, at most hourly, the time of the replica's own clock as the latest time
 * the installation has seen, and checks licenses as of a day before it whenever a replica's clock
 * is further behind. So one replica whose clock jumped ahead (an NTP fault, a VM restored with the
 * wrong time, a mistaken {@code date -s}) used to move every replica's license checks forward for
 * good, to EXPIRED or READ_ONLY. Here the time recorded is never more than {@link #MARGIN} past
 * the database's clock: a replica's clock that runs ahead no longer counts, a database clock that
 * runs ahead doesn't either (the replica's own is lower), and only both clocks ahead at once can
 * move it. Licenses are still checked against each replica's own clock, so a replica whose clock
 * is wrong is the only one affected, and only until its clock is corrected.
 *
 * <p>Everything else is the database store's ({@link #delegate()}); the library treats both the
 * same (it tells a file store apart, which this is not).
 */
final class ClockBoundLicenseStore implements LicenseStore {
  private static final Logger log = LoggerFactory.getLogger(ClockBoundLicenseStore.class);

  /** How far ahead of the database's clock a replica's clock may record its time. */
  static final Duration MARGIN = Duration.ofHours(1);

  /** Reads the database's clock; replaced in tests. */
  interface DatabaseClock {
    Instant now() throws IOException;
  }

  private final LicenseStore delegate;
  private final DataSource dataSource;
  private final String product;
  private final DatabaseClock databaseClock;
  /** What the last raise returned to the license manager: the latest time it checks against. */
  private volatile Optional<Instant> lastSeen = Optional.empty();

  ClockBoundLicenseStore(LicenseStore delegate, DataSource dataSource, String product) {
    this(delegate, dataSource, product, null);
  }

  ClockBoundLicenseStore(LicenseStore delegate, DataSource dataSource, String product, DatabaseClock databaseClock) {
    this.delegate = delegate;
    this.dataSource = dataSource;
    this.product = product;
    this.databaseClock = databaseClock != null ? databaseClock : this::readDatabaseClock;
  }

  LicenseStore delegate() {
    return delegate;
  }

  DataSource dataSource() {
    return dataSource;
  }

  String product() {
    return product;
  }

  /** The latest time seen as the license manager last got it (empty before its first check, or if none is kept). */
  Optional<Instant> lastSeen() {
    return lastSeen;
  }

  /** The database's clock. */
  Instant databaseNow() throws IOException {
    return databaseClock.now();
  }

  @Override
  public Optional<Instant> raiseLatestTimeSeen(Instant time) throws IOException {
    Instant database = databaseClock.now();
    Instant bound = database.plus(MARGIN);
    Instant recorded = time;
    if (time.isAfter(bound)) {
      recorded = bound;
      log.warn("This server's clock reads {}, more than {} minutes ahead of the database's ({}): the license records {} as the "
          + "latest time seen, not this server's time. Correct this server's clock; until then its own license checks use it.",
          time, MARGIN.toMinutes(), database, bound);
    }
    Optional<Instant> stored = delegate.raiseLatestTimeSeen(recorded);
    lastSeen = stored;
    return stored;
  }

  /** The latest time seen as stored now (not raised). Empty when none is. */
  Optional<Instant> stored() throws IOException {
    try (Connection c = dataSource.getConnection();
         PreparedStatement s = c.prepareStatement("SELECT latest_seen_ms FROM ens_license_installation WHERE product = ?")) {
      s.setString(1, product);
      try (ResultSet r = s.executeQuery()) {
        if (!r.next()) return Optional.empty();
        long ms = r.getLong(1);
        return r.wasNull() ? Optional.empty() : Optional.of(Instant.ofEpochMilli(ms));
      }
    } catch (SQLException e) {
      throw new IOException(e.getMessage(), e);
    }
  }

  /**
   * Lowers the latest time seen to {@code time} if it is later. Returns whether it changed. The
   * license managers holding the old time keep it until they are replaced ({@link Licensing#reload()}).
   */
  boolean lower(Instant time) throws IOException {
    try (Connection c = dataSource.getConnection();
         PreparedStatement s = c.prepareStatement("UPDATE ens_license_installation SET latest_seen_ms = ? "
             + "WHERE product = ? AND latest_seen_ms > ?")) {
      long ms = time.toEpochMilli();
      s.setLong(1, ms);
      s.setString(2, product);
      s.setLong(3, ms);
      return s.executeUpdate() > 0;
    } catch (SQLException e) {
      throw new IOException(e.getMessage(), e);
    }
  }

  private Instant readDatabaseClock() throws IOException {
    try (Connection c = dataSource.getConnection();
         PreparedStatement s = c.prepareStatement("SELECT CURRENT_TIMESTAMP");
         ResultSet r = s.executeQuery()) {
      r.next();
      return r.getObject(1, OffsetDateTime.class).toInstant();
    } catch (SQLException e) {
      throw new IOException("Cannot read the database's clock: " + e.getMessage(), e);
    }
  }

  /* ---- The database store, unchanged ---------------------------------------- */

  @Override
  public Optional<Object> licenseVersion() throws IOException {
    return delegate.licenseVersion();
  }

  @Override
  public Optional<StoredLicense> readLicense() throws IOException, LicenseException {
    return delegate.readLicense();
  }

  @Override
  public void writeLicense(String text) throws IOException {
    delegate.writeLicense(text);
  }

  @Override
  public String installationId(String candidate) throws IOException {
    return delegate.installationId(candidate);
  }

  @Override
  public int highestRevision(String licenseId) throws IOException {
    return delegate.highestRevision(licenseId);
  }

  @Override
  public int raiseRevision(String licenseId, int revision) throws IOException {
    return delegate.raiseRevision(licenseId, revision);
  }

  @Override
  public Duration recheckInterval() {
    return delegate.recheckInterval();
  }

  @Override
  public String location() {
    return delegate.location();
  }

  @Override
  public String toString() {
    return delegate.toString();
  }
}
