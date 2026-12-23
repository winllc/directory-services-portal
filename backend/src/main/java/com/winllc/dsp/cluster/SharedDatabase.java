package com.winllc.dsp.cluster;

import com.winllc.dsp.config.EnsProperties;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.support.GenericConversionService;
import org.springframework.core.serializer.support.SerializingConverter;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.session.FlushMode;
import org.springframework.session.SaveMode;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.web.http.CookieHttpSessionIdResolver;
import org.springframework.session.web.http.DefaultCookieSerializer;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The shared store, built only when {@code DSP_DATABASE_URL} is set: the connection pool (schema
 * migrated by Flyway before anything uses it), Spring Session JDBC in place of the servlet
 * container's sessions, and ShedLock's lock provider. The Spring Boot auto-configurations for these
 * are not on the class path, so without the URL nothing here exists and no connection is made.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(SharedDatabase.Configured.class)
public class SharedDatabase {
  private static final Logger log = LoggerFactory.getLogger(SharedDatabase.class);

  /** True when {@code portal.database.url} is set (not blank). */
  public static class Configured implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
      String url = context.getEnvironment().getProperty("portal.database.url");
      return url != null && !url.isBlank();
    }
  }

  /** The URL, credentials and the timeouts and keepalives every connection gets (DB-01, CLU-03). */
  @Bean
  DatabaseConnections databaseConnections(DatabaseProperties props) {
    String url = props.getUrl().trim();
    if (!url.startsWith("jdbc:postgresql:")) {
      throw new IllegalStateException("DSP_DATABASE_URL must be a PostgreSQL JDBC URL (jdbc:postgresql://host:5432/database)");
    }
    DatabaseConnections connections = DatabaseConnections.of(props);
    String warning = connections.transportWarning();
    if (warning != null) log.warn("{}", warning);
    return connections;
  }

  @Bean(destroyMethod = "close")
  HikariDataSource dataSource(DatabaseProperties props, DatabaseConnections connections) {
    HikariConfig config = new HikariConfig();
    config.setPoolName("dsp-shared");
    config.setJdbcUrl(connections.url());
    if (!connections.username().isBlank()) config.setUsername(connections.username());
    String password = connections.password();
    if (password != null && !password.isEmpty()) config.setPassword(password);
    config.setMaximumPoolSize(Math.max(4, props.getPoolSize()));
    config.setConnectionTimeout(Duration.ofSeconds(10).toMillis());
    config.setDataSourceProperties(connections.driverProperties());
    String settings = connections.sessionSettingsSql();
    if (settings != null) config.setConnectionInitSql(settings);
    config.setLeakDetectionThreshold(DatabaseConnections.LEAK_THRESHOLD.toMillis());
    HikariDataSource ds = new HikariDataSource(config);
    try {
      var result = migrate(connections, MIGRATION_LOCK_TIMEOUT);
      log.info("Shared database ready ({} migration(s) applied, schema version {})", result.migrationsExecuted,
          result.targetSchemaVersion == null ? "unchanged" : result.targetSchemaVersion);
    } catch (RuntimeException e) {
      ds.close();
      throw e;
    }
    return ds;
  }

  /**
   * How long a migration waits for a lock on a table before the start fails: as long as a
   * statement of the application may run by default, so a replica's own work never stops it, and
   * a transaction someone left open doesn't make every other statement on the table queue behind
   * the waiting migration without end (P2-CLU-08).
   */
  static final Duration MIGRATION_LOCK_TIMEOUT = Duration.ofSeconds(30);
  /**
   * How long a migration waits for an answer before its connection counts as dead. Far above what
   * a statement of today's migrations takes (well under a second on their tables); the URL's own
   * {@code socketTimeout} overrides it, as it does the pool's.
   */
  static final Duration MIGRATION_SOCKET_TIMEOUT = Duration.ofMinutes(15);

  /**
   * Brings the schema up to date. Migrations connect on their own, without the pool's statement
   * timeout: a migration may rightly take longer than a request's statement (an index on a large
   * table). But not without any limit: a wait for a lock ends after {@code lockTimeout}, and a
   * database that stops answering ends the start instead of blocking it with no log line.
   */
  static org.flywaydb.core.api.output.MigrateResult migrate(DatabaseConnections connections, Duration lockTimeout) {
    java.util.Properties driver = new java.util.Properties();
    // The driver reads the URL's own parameters over these.
    driver.setProperty("socketTimeout", Long.toString(MIGRATION_SOCKET_TIMEOUT.toSeconds()));
    driver.setProperty("tcpKeepAlive", "true");
    org.springframework.jdbc.datasource.DriverManagerDataSource source =
        new org.springframework.jdbc.datasource.DriverManagerDataSource(connections.url(), driver);
    if (!connections.username().isBlank()) source.setUsername(connections.username());
    String password = connections.password();
    if (password != null && !password.isEmpty()) source.setPassword(password);
    return Flyway.configure().dataSource(source).initSql("SET lock_timeout = '" + lockTimeout.toMillis() + "ms'")
        .locations("classpath:db/migration").load().migrate();
  }

  @Bean
  JdbcTemplate jdbcTemplate(DataSource dataSource) {
    return new JdbcTemplate(dataSource);
  }

  @Bean
  PlatformTransactionManager transactionManager(DataSource dataSource) {
    return new DataSourceTransactionManager(dataSource);
  }

  @Bean
  TransactionTemplate transactionTemplate(PlatformTransactionManager transactionManager) {
    return new TransactionTemplate(transactionManager);
  }

  /** ShedLock on {@code dsp_shedlock}, timed by the database's clock (replicas' clocks may differ). */
  @Bean
  LockProvider lockProvider(JdbcTemplate jdbc) {
    return new JdbcTemplateLockProvider(JdbcTemplateLockProvider.Configuration.builder()
        .withJdbcTemplate(jdbc)
        .withTableName("dsp_shedlock")
        .usingDbTime()
        .build());
  }

  @Bean
  SharedDocuments sharedDocuments(JdbcTemplate jdbc, TransactionTemplate tx, DatabaseProperties props) {
    java.time.Duration limit = props.effectiveTokenOutageLimit();
    if (props.getTokenOutageLimit() != null && !limit.equals(props.getTokenOutageLimit()) && !limit.isZero()) {
      log.warn("DSP_TOKEN_OUTAGE_LIMIT is {}, shorter than checks of the database can take: {} is used. (0 turns the limit off.)",
          props.getTokenOutageLimit(), limit);
    }
    return new SharedDocuments(jdbc, tx, props.getConfigRefresh()).outageLimit(limit);
  }

  // ---------------------------------------------------------------------------
  // Sessions
  // ---------------------------------------------------------------------------

  /**
   * Sessions in {@code spring_session}. Attributes are Java-serialized with this application's
   * class loader and read back through {@link SessionAttributes}' allow-list; expired sessions are removed by {@code SharedSessionCleanup} (which audits idle
   * timeouts first), not by the repository's own job.
   */
  @Bean
  JdbcIndexedSessionRepository sessionRepository(JdbcTemplate jdbc, TransactionTemplate tx, EnsProperties ens) {
    JdbcIndexedSessionRepository repo = new JdbcIndexedSessionRepository(jdbc, tx);
    ClassLoader loader = SharedDatabase.class.getClassLoader();
    GenericConversionService conversion = new GenericConversionService();
    conversion.addConverter(Object.class, byte[].class, new SerializingConverter());
    // Only the classes sessions hold are read back (an allow-list); anything else reads as absent.
    conversion.addConverter(byte[].class, Object.class, new SessionAttributes(loader));
    repo.setConversionService(conversion);
    // Spring Session reads a session's attributes only from rows that arrive together, and its
    // lookup by user has no ORDER BY: PostgreSQL can return the rows of several sessions
    // interleaved, and each then reads back with part of its attributes (the session limit reads
    // the sign-in time from them). Ordering by session keeps each one's rows together.
    repo.setListSessionsByPrincipalNameQuery("""
        SELECT S.PRIMARY_ID, S.SESSION_ID, S.CREATION_TIME, S.LAST_ACCESS_TIME, S.MAX_INACTIVE_INTERVAL, SA.ATTRIBUTE_NAME, SA.ATTRIBUTE_BYTES
        FROM %TABLE_NAME% S
        LEFT JOIN %TABLE_NAME%_ATTRIBUTES SA ON S.PRIMARY_ID = SA.SESSION_PRIMARY_ID
        WHERE S.PRINCIPAL_NAME = ?
        ORDER BY S.SESSION_ID
        """);
    Duration idle = ens.getSession().getIdleTimeout();
    if (idle != null && !idle.isZero()) repo.setDefaultMaxInactiveInterval(idle);
    repo.setFlushMode(FlushMode.ON_SAVE);
    repo.setSaveMode(SaveMode.ON_SET_ATTRIBUTE);
    repo.setCleanupCron(Scheduled.CRON_DISABLED);
    return repo;
  }

  /**
   * Spring Session's filter, ahead of Spring Security. Its cookie is the one the container's
   * sessions used (DSP_SESSION, HttpOnly, SameSite=Strict; Secure over TLS or with
   * ENS_COOKIE_SECURE), so signing in works the same with or without the shared store.
   */
  @Bean
  FilterRegistrationBean<SessionRepositoryFilter<?>> sessionRepositoryFilter(JdbcIndexedSessionRepository sessions, EnsProperties ens,
      @Value("${server.servlet.session.cookie.name:DSP_SESSION}") String cookieName) {
    DefaultCookieSerializer cookie = new DefaultCookieSerializer();
    cookie.setCookieName(cookieName);
    cookie.setUseHttpOnlyCookie(true);
    cookie.setSameSite("Strict");
    if (ens.getCookie().isSecure()) cookie.setUseSecureCookie(true);
    CookieHttpSessionIdResolver resolver = new CookieHttpSessionIdResolver();
    resolver.setCookieSerializer(cookie);
    SessionRepositoryFilter<?> filter = new SessionRepositoryFilter<>(sessions);
    filter.setHttpSessionIdResolver(resolver);
    FilterRegistrationBean<SessionRepositoryFilter<?>> registration = new FilterRegistrationBean<>(filter);
    registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER);
    registration.setName("springSessionRepositoryFilter");
    return registration;
  }

  /**
   * Just outside Spring Session's filter, so it runs once the request's session is saved: the
   * session limit is checked again then ({@link SessionSaved}), when a sign-in of the same user
   * at the same moment can see it.
   */
  @Bean
  FilterRegistrationBean<jakarta.servlet.Filter> sessionSavedFilter(ObjectProvider<SessionSaved> listeners) {
    jakarta.servlet.Filter filter = (request, response, chain) -> {
      try {
        chain.doFilter(request, response);
      } finally {
        if (request instanceof jakarta.servlet.http.HttpServletRequest http) {
          for (SessionSaved listener : listeners) {
            try {
              listener.sessionSaved(http);
            } catch (RuntimeException e) {
              log.warn("Could not check the session limit after a sign-in: {}", e.toString());
            }
          }
        }
      }
    };
    FilterRegistrationBean<jakarta.servlet.Filter> registration = new FilterRegistrationBean<>(filter);
    registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER - 1);
    registration.setName("sessionSavedFilter");
    return registration;
  }
}
