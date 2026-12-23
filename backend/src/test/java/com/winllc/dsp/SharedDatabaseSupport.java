package com.winllc.dsp;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;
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
 * DSP_TEST_DATABASE_USERNAME} and {@code DSP_TEST_DATABASE_PASSWORD}. The test databases are left
 * there; use a server kept for tests.
 */
public final class SharedDatabaseSupport {
  private static PostgreSQLContainer postgres;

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
      postgres = new PostgreSQLContainer("postgres:16-alpine");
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
  }
}
