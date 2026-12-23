package com.winllc.dsp;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The PostgreSQL server for every shared-database test, and a fresh database in it for each Spring
 * context (so contexts kept in the test cache don't see each other's data, as separate installations
 * wouldn't).
 *
 * <p>The server is one Testcontainers container, unless {@code DSP_TEST_DATABASE_URL} (or the system
 * property {@code dsp.test.database.url}) names a server to use instead, for machines without Docker:
 * a JDBC URL to a database the user may create databases from, with {@code
 * DSP_TEST_DATABASE_USERNAME} and {@code DSP_TEST_DATABASE_PASSWORD}. The databases a run made
 * there are dropped when its JVM ends ({@code DSP_TEST_DATABASE_KEEP=true} leaves them, to look
 * into one after a failure); a run that is killed leaves its own, so use a server kept for tests.
 *
 * <p>Every context kept in Spring's test cache holds its pool open until the JVM ends. With the
 * product's default pool of 10 and one more connection for the leader election, eight contexts
 * held 88 of a server's 100 connections (P2-TEST-05): the pools here are the product's smallest,
 * and the container allows more connections than the default.
 */
public final class SharedDatabaseSupport {
  private static PostgreSQLContainer postgres;
  /** The databases this JVM created, for {@link #dropCreated()}. */
  private static final List<String> CREATED = new CopyOnWriteArrayList<>();

  static {
    Runtime.getRuntime().addShutdownHook(new Thread(SharedDatabaseSupport::dropCreated, "test-databases-cleanup"));
  }

  private SharedDatabaseSupport() {}

  /** The JDBC URL of the external test server, or null to use a container. */
  static String externalUrl() {
    return setting("dsp.test.database.url", "DSP_TEST_DATABASE_URL");
  }

  private static String setting(String property, String variable) {
    String value = System.getProperty(property);
    if (value == null || value.isBlank()) value = System.getenv(variable);
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static synchronized PostgreSQLContainer postgres() {
    if (postgres == null) {
      // The image's own command ("postgres -c fsync=off"), with room for the pools of every
      // context the run keeps open.
      postgres = new PostgreSQLContainer("postgres:16-alpine").withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=300");
      postgres.start();
    }
    return postgres;
  }

  private static String serverUrl() {
    String external = externalUrl();
    return external != null ? external : postgres().getJdbcUrl();
  }

  public static String username() {
    if (externalUrl() == null) return postgres().getUsername();
    String user = setting("dsp.test.database.username", "DSP_TEST_DATABASE_USERNAME");
    return user == null ? "postgres" : user;
  }

  public static String password() {
    if (externalUrl() == null) return postgres().getPassword();
    String password = setting("dsp.test.database.password", "DSP_TEST_DATABASE_PASSWORD");
    return password == null ? "" : password;
  }

  /** A new, empty database; returns its JDBC URL. */
  public static String newDatabase() {
    String server = serverUrl();
    String name = "dsp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    try (Connection c = DriverManager.getConnection(server, username(), password()); Statement s = c.createStatement()) {
      s.execute("CREATE DATABASE " + name);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    CREATED.add(name);
    return server.replaceFirst("/[^/?]+(\\?|$)", "/" + name + "$1");
  }

  /** Points the context at a new database. */
  static void register(DynamicPropertyRegistry registry) {
    register(registry, newDatabase());
  }

  /** Points the context at the database with this JDBC URL (one a test prepared). */
  static void register(DynamicPropertyRegistry registry, String url) {
    registry.add("portal.database.url", () -> url);
    registry.add("portal.database.username", SharedDatabaseSupport::username);
    registry.add("portal.database.password", SharedDatabaseSupport::password);
    // Changes made through another "replica" in a test are seen at once.
    registry.add("portal.database.config-refresh", () -> "0s");
    // The smallest pool the product accepts: the contexts stay open to the end of the run.
    registry.add("portal.database.pool-size", () -> "4");
  }

  /**
   * Drops the databases of this run from an external server (a container goes as a whole). The
   * application contexts close their pools in a shutdown hook of their own at the same time:
   * this waits a moment for them, then drops whatever is still connected as well.
   */
  private static void dropCreated() {
    String server = externalUrl();
    if (server == null || CREATED.isEmpty() || "true".equalsIgnoreCase(setting("dsp.test.database.keep", "DSP_TEST_DATABASE_KEEP"))) return;
    try (Connection c = DriverManager.getConnection(server, username(), password()); Statement s = c.createStatement()) {
      String names = "'" + String.join("','", CREATED) + "'";
      long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline) {
        try (ResultSet rs = s.executeQuery("SELECT count(*) FROM pg_stat_activity WHERE datname IN (" + names + ")")) {
          rs.next();
          if (rs.getLong(1) == 0) break;
        }
        Thread.sleep(100);
      }
      for (String name : CREATED) {
        try {
          s.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        } catch (Exception e) {
          // Left on the server: the next run does not use it.
        }
      }
    } catch (Exception e) {
      // The server is gone, or the JVM is being stopped: nothing to tidy up with.
    }
  }
}
