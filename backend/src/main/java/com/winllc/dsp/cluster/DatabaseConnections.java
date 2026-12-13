package com.winllc.dsp.cluster;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * How the API connects to the shared database: the driver's defaults and the session settings
 * every connection gets, in the pool and the cluster leader's own connection (DB-01, CLU-03).
 *
 * <ul>
 *   <li>PostgreSQL cancels a statement after {@link DatabaseProperties#getStatementTimeout()} and
 *       ends a transaction left idle for twice that ({@code statement_timeout},
 *       {@code idle_in_transaction_session_timeout}).
 *   <li>The driver gives up on an answer 15 seconds after that ({@code socketTimeout}), so a server
 *       that is gone or cut off (no reset, no answer) fails the request instead of holding its
 *       thread, and the locks that thread holds, forever.
 *   <li>The server probes an idle client after 30 s and drops it after about a minute without an
 *       answer ({@code tcp_keepalives_*}, {@code tcp_user_timeout}), so a session-level lock of a
 *       replica that crashed or was cut off (the cluster leader's) is freed within a minute instead
 *       of the operating system's two hours.
 * </ul>
 *
 * A setting named in the URL ({@code ?socketTimeout=…}, or {@code options=-c statement_timeout=…})
 * is left as the URL has it.
 */
public final class DatabaseConnections {
  /** How much longer than the statement timeout the driver waits for an answer. */
  static final Duration SOCKET_MARGIN = Duration.ofSeconds(15);
  static final int KEEPALIVES_IDLE_SECONDS = 30;
  static final int KEEPALIVES_INTERVAL_SECONDS = 10;
  static final int KEEPALIVES_COUNT = 3;
  static final Duration TCP_USER_TIMEOUT = Duration.ofSeconds(60);
  /** A connection kept out of the pool longer than this is logged (with where it was taken). */
  static final Duration LEAK_THRESHOLD = Duration.ofSeconds(60);

  private final String url;
  private final String username;
  private final String password;
  private final Duration statementTimeout;
  private final String urlSettings;

  public DatabaseConnections(String url, String username, String password, Duration statementTimeout) {
    this.url = url;
    this.username = username == null ? "" : username;
    this.password = password;
    this.statementTimeout = statementTimeout == null || statementTimeout.isNegative() ? Duration.ZERO : statementTimeout;
    this.urlSettings = decoded(url).toLowerCase(Locale.ROOT);
  }

  static DatabaseConnections of(DatabaseProperties props) {
    return new DatabaseConnections(props.getUrl().trim(), props.getUsername(), props.resolvedPassword(), props.getStatementTimeout());
  }

  public String url() {
    return url;
  }

  String username() {
    return username;
  }

  String password() {
    return password;
  }

  /** The driver properties for every connection: these defaults, then the user and password. */
  Properties driverProperties() {
    Properties p = new Properties();
    // The driver reads the URL's own parameters over these.
    if (!statementTimeout.isZero()) p.setProperty("socketTimeout", Long.toString(statementTimeout.plus(SOCKET_MARGIN).toSeconds()));
    p.setProperty("tcpKeepAlive", "true");
    return p;
  }

  /** The session settings, in the order they are set; those the URL names are left out. */
  Map<String, String> sessionSettings() {
    Map<String, String> s = new LinkedHashMap<>();
    if (!statementTimeout.isZero()) {
      s.put("statement_timeout", Long.toString(statementTimeout.toMillis()));
      s.put("idle_in_transaction_session_timeout", Long.toString(statementTimeout.multipliedBy(2).toMillis()));
    }
    s.put("tcp_keepalives_idle", Integer.toString(KEEPALIVES_IDLE_SECONDS));
    s.put("tcp_keepalives_interval", Integer.toString(KEEPALIVES_INTERVAL_SECONDS));
    s.put("tcp_keepalives_count", Integer.toString(KEEPALIVES_COUNT));
    s.put("tcp_user_timeout", Long.toString(TCP_USER_TIMEOUT.toMillis()));
    s.keySet().removeIf(urlSettings::contains);
    return s;
  }

  /** One statement applying {@link #sessionSettings()} to a new connection, or null when there are none. */
  String sessionSettingsSql() {
    Map<String, String> s = sessionSettings();
    if (s.isEmpty()) return null;
    List<String> calls = new ArrayList<>();
    s.forEach((name, value) -> calls.add("set_config('" + name + "', '" + value + "', false)"));
    return "SELECT " + String.join(", ", calls);
  }

  /**
   * A new connection outside the pool, with the same settings (the cluster leader's: its lock lives
   * as long as its session). The caller closes it.
   */
  public Connection open() throws SQLException {
    Properties p = driverProperties();
    if (!username.isBlank()) p.setProperty("user", username);
    if (password != null && !password.isEmpty()) p.setProperty("password", password);
    Connection c = java.sql.DriverManager.getConnection(url, p);
    try {
      String sql = sessionSettingsSql();
      if (sql != null) {
        try (Statement st = c.createStatement()) {
          st.execute(sql);
        }
      }
      return c;
    } catch (SQLException | RuntimeException e) {
      c.close();
      throw e;
    }
  }

  /**
   * Why connections to this URL may be read or changed on the way, or null when they can't: TLS
   * isn't required with the server's name verified ({@code sslmode=verify-full}) and the server
   * isn't on this machine (DB-04).
   */
  String transportWarning() {
    String mode = parameter("sslmode");
    if ("verify-full".equals(mode)) return null;
    if (localOnly()) return null;
    String what = mode == null ? "no sslmode (the driver's default, prefer, falls back to plain text)"
        : "sslmode=" + mode + switch (mode) {
          case "verify-ca" -> " (the certificate's issuer is checked, not the server's name)";
          case "require" -> " (encrypted, but the server's certificate is not checked)";
          default -> " (not encrypted, or not reliably)";
        };
    return "DSP_DATABASE_URL has " + what + ": add sslmode=verify-full (with sslrootcert naming the CA's certificate) so a"
        + " machine on the network can't read or change the portal's sessions and audit trail on the way";
  }

  private String parameter(String name) {
    int q = url.indexOf('?');
    if (q < 0) return null;
    for (String pair : url.substring(q + 1).split("&")) {
      int eq = pair.indexOf('=');
      String key = eq < 0 ? pair : pair.substring(0, eq);
      if (key.equalsIgnoreCase(name)) return eq < 0 ? "" : decoded(pair.substring(eq + 1)).trim().toLowerCase(Locale.ROOT);
    }
    return null;
  }

  /** True when every host in the URL is this machine (or there is none: a local socket). */
  private boolean localOnly() {
    String rest = url.substring("jdbc:postgresql:".length());
    if (!rest.startsWith("//")) return true;
    String hosts = rest.substring(2);
    int end = hosts.length();
    for (char stop : new char[] {'/', '?'}) {
      int i = hosts.indexOf(stop);
      if (i >= 0) end = Math.min(end, i);
    }
    hosts = hosts.substring(0, end);
    if (hosts.isEmpty()) return true;
    for (String hostPort : hosts.split(",")) {
      String host = hostPort.startsWith("[") ? hostPort.substring(1, Math.max(1, hostPort.indexOf(']')))
          : hostPort.replaceFirst(":\\d*$", "");
      host = host.toLowerCase(Locale.ROOT);
      boolean local = host.isEmpty() || host.equals("localhost") || host.equals("::1") || host.startsWith("127.");
      if (!local) return false;
    }
    return true;
  }

  private static String decoded(String s) {
    try {
      return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      return s;
    }
  }
}
