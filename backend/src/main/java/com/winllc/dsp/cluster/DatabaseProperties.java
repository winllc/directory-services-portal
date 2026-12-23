package com.winllc.dsp.cluster;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The optional shared database (PostgreSQL) that lets several API replicas run side by side
 * ({@code DSP_DATABASE_*}). Unset, the portal keeps everything as before: sessions, sign-in
 * throttling and jobs in memory, configuration and the audit store in {@code DATA_DIR}, and must
 * run as a single instance.
 */
@ConfigurationProperties("portal.database")
public class DatabaseProperties {
  /** A {@code jdbc:postgresql://} URL; blank leaves the shared store off. */
  private String url = "";
  private String username = "";
  private String password = "";
  /** A file holding the password, read instead of {@link #password} when set (preferred). */
  private String passwordFile = "";
  private int poolSize = 10;
  /**
   * How often a replica checks whether another one changed the configuration (it always reads the
   * latest version before changing it).
   */
  private Duration configRefresh = Duration.ofSeconds(2);
  /**
   * How long a replica that cannot check the database goes on accepting API tokens and audit pull
   * tokens from the copy it holds (P2-CLU-03): one revoked on another replica meanwhile works here
   * for at most this long; after it, requests with a token are answered 503 until the database
   * answers again. 0: for as long as the database is away, as before.
   */
  private Duration tokenOutageLimit = Duration.ofMinutes(5);
  /**
   * The shortest limit that is applied. A quiet replica checks its copy every half minute, and a
   * check may itself take up to the statement timeout: a shorter limit would answer 503 to valid
   * tokens while the database is merely slow.
   */
  public static final Duration MIN_TOKEN_OUTAGE_LIMIT = Duration.ofMinutes(1);
  /**
   * The longest one statement may run on the database before PostgreSQL cancels it
   * ({@code statement_timeout}); it also sets how long a transaction may sit idle (twice this) and
   * how long the API waits for any answer from the server (this plus 15 seconds) before giving up on
   * the connection. 0 turns all three off (as before these defaults). A setting named in the URL
   * wins over the default derived from this one.
   */
  private Duration statementTimeout = Duration.ofSeconds(30);

  public boolean enabled() {
    return url != null && !url.isBlank();
  }

  /**
   * The password: the content of {@link #passwordFile} (without a trailing new line) when that is
   * set, else {@link #password}.
   */
  public String resolvedPassword() {
    if (passwordFile != null && !passwordFile.isBlank()) {
      try {
        return Files.readString(Path.of(passwordFile.trim())).replaceFirst("\\r?\\n$", "");
      } catch (IOException e) {
        throw new UncheckedIOException("Cannot read DSP_DATABASE_PASSWORD_FILE " + passwordFile + ": " + e.getMessage(), e);
      }
    }
    return password;
  }

  public String getUrl() { return url; }
  public void setUrl(String url) { this.url = url; }
  public String getUsername() { return username; }
  public void setUsername(String username) { this.username = username; }
  public String getPassword() { return password; }
  public void setPassword(String password) { this.password = password; }
  public String getPasswordFile() { return passwordFile; }
  public void setPasswordFile(String passwordFile) { this.passwordFile = passwordFile; }
  public int getPoolSize() { return poolSize; }
  public void setPoolSize(int poolSize) { this.poolSize = poolSize; }
  public Duration getConfigRefresh() { return configRefresh; }
  public void setConfigRefresh(Duration configRefresh) { this.configRefresh = configRefresh; }
  public Duration getTokenOutageLimit() { return tokenOutageLimit; }
  public void setTokenOutageLimit(Duration tokenOutageLimit) { this.tokenOutageLimit = tokenOutageLimit; }

  /** {@link #getTokenOutageLimit}, as applied: zero (or less) is no limit, and a shorter one is raised to {@link #MIN_TOKEN_OUTAGE_LIMIT}. */
  public Duration effectiveTokenOutageLimit() {
    if (tokenOutageLimit == null || tokenOutageLimit.isZero() || tokenOutageLimit.isNegative()) return Duration.ZERO;
    return tokenOutageLimit.compareTo(MIN_TOKEN_OUTAGE_LIMIT) < 0 ? MIN_TOKEN_OUTAGE_LIMIT : tokenOutageLimit;
  }
  public Duration getStatementTimeout() { return statementTimeout; }
  public void setStatementTimeout(Duration statementTimeout) { this.statementTimeout = statementTimeout; }
}
