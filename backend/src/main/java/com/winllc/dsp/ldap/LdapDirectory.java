package com.winllc.dsp.ldap;

import com.unboundid.asn1.ASN1OctetString;
import com.unboundid.ldap.sdk.Attribute;
import com.unboundid.ldap.sdk.BindRequest;
import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.Entry;
import com.unboundid.ldap.sdk.ExtendedResult;
import com.unboundid.ldap.sdk.FailoverServerSet;
import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionOptions;
import com.unboundid.ldap.sdk.LDAPConnectionPool;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.LDAPSearchException;
import com.unboundid.ldap.sdk.LDAPURL;
import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.unboundid.ldap.sdk.PostConnectProcessor;
import com.unboundid.ldap.sdk.RDN;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.RoundRobinServerSet;
import com.unboundid.ldap.sdk.SearchRequest;
import com.unboundid.ldap.sdk.SearchResult;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SearchResultListener;
import com.unboundid.ldap.sdk.SearchResultReference;
import com.unboundid.ldap.sdk.SearchScope;
import com.unboundid.ldap.sdk.ServerSet;
import com.unboundid.ldap.sdk.SimpleBindRequest;
import com.unboundid.ldap.sdk.SingleServerSet;
import com.unboundid.ldap.sdk.StartTLSPostConnectProcessor;
import com.unboundid.ldap.sdk.controls.SimplePagedResultsControl;
import com.unboundid.ldap.sdk.extensions.StartTLSExtendedRequest;
import com.unboundid.ldap.sdk.schema.Schema;
import com.unboundid.util.ssl.HostNameSSLSocketVerifier;
import com.unboundid.util.ssl.SSLUtil;
import com.unboundid.util.ssl.TrustAllTrustManager;
import com.winllc.dsp.model.DirectoryEntry;
import com.winllc.dsp.model.SchemaSnapshot;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import com.winllc.dsp.util.LogSafe;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.net.SocketFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gateway to the directory server. All reads and writes use a pooled connection bound as the
 * service account; the portal enforces its own per-definition permissions on top. User
 * passwords are verified with a separate, short-lived bind.
 *
 * <p>With a meter registry, every operation is timed in
 * {@code ens_dsp_ldap_operation_seconds{operation,outcome}} (outcome {@code failure} when it threw)
 * and {@code ens_dsp_ldap_pool_available} gauges the pool's idle connections.
 */
public class LdapDirectory implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(LdapDirectory.class);
  /**
   * Attributes whose values are bytes, not text: read base64-encoded ({@link #toEntry}) and, written
   * through this class, given base64-encoded and written as the bytes they encode.
   */
  private static final Set<String> BINARY_ATTRIBUTES = Set.of("jpegphoto", "thumbnailphoto", "photo", "audio", "usercertificate",
      "usercertificate;binary", "usersmimecertificate", "userpkcs12", "cacertificate", "crosscertificatepair",
      "certificaterevocationlist", "authorityrevocationlist", "deltarevocationlist", "objectguid", "objectsid");

  /**
   * Connection settings. {@code urls}: one or more servers holding the same data, tried in order
   * ({@link FailoverServerSet}) or in turn ({@code roundRobin}, {@link RoundRobinServerSet}); all
   * use the same scheme's TLS settings. {@code id} names the directory in metrics and the pool.
   */
  public record Settings(String id, List<String> urls, boolean roundRobin, String bindDn, String bindPassword, boolean startTls,
      boolean tlsRejectUnauthorized, int timeoutMs, int poolSize) {

    /** One server (the settings of the first version). */
    public Settings(String url, String bindDn, String bindPassword, boolean startTls, boolean tlsRejectUnauthorized, int timeoutMs, int poolSize) {
      this("default", List.of(url), false, bindDn, bindPassword, startTls, tlsRejectUnauthorized, timeoutMs, poolSize);
    }

    @Override
    public String toString() {
      // Never the password.
      return "Settings[" + id + ", " + urls + "]";
    }
  }

  public record Result(List<DirectoryEntry> entries, boolean truncated) {}

  /** Outcome of {@link #scan}: how many entries were delivered, and whether more were left out. */
  public record ScanResult(int entries, boolean truncated) {}

  private static final int SCAN_PAGE_SIZE = 500;
  private static final long FAILOVER_CONNECTION_AGE_MILLIS = 15 * 60_000L;

  private final Settings settings;
  private final ServerSet serverSet;
  /** The server the last connection was made to ("host:port"), for the administrators' view. */
  private volatile String lastServer;
  private final SSLContext startTlsContext;
  private final MeterRegistry meters;
  private volatile LDAPConnectionPool pool;
  /** Held while the pool is being created. */
  private final java.util.concurrent.locks.ReentrantLock creating = new java.util.concurrent.locks.ReentrantLock();
  /** The last failed attempt to create the pool (null after one succeeded). */
  private volatile Failure lastFailure;

  /** After a failed attempt to connect, calls fail at once for this long instead of each trying again. */
  static final java.time.Duration RETRY_AFTER = java.time.Duration.ofSeconds(5);

  /**
   * Pooled connections are replaced after this long: below Active Directory's default idle limit
   * (MaxConnIdleTime, 900 s), and so that a round-robin pool spreads out again after a restart.
   */
  static final long MAX_CONNECTION_AGE_MILLIS = 600_000L;
  /** How often idle pooled connections are checked (a root DSE read), which also keeps them open. */
  static final long HEALTH_CHECK_INTERVAL_MILLIS = 60_000L;

  /**
   * Scans hold a pooled connection for as long as they read, which can be minutes: they may take all
   * but two of the pool's connections (one, with a pool of two; all, with a pool of one), so that
   * page views and saves still get one. The others wait their turn.
   */
  private final java.util.concurrent.Semaphore scanPermits;
  /** Permits only {@link #scanNow} takes: see {@link #promptPermits}. */
  private final java.util.concurrent.Semaphore promptPermits;

  private record Failure(long at, DirectoryException error) {
    boolean recent() {
      return System.nanoTime() - at < RETRY_AFTER.toNanos();
    }

    DirectoryException rethrown() {
      return new DirectoryException(error.code(), error.getMessage());
    }
  }

  public LdapDirectory(Settings settings) {
    this(settings, null);
  }

  public LdapDirectory(Settings settings, MeterRegistry meters) {
    this.settings = settings;
    this.meters = meters;
    this.scanPermits = new java.util.concurrent.Semaphore(scanPermits(settings.poolSize()), true);
    this.promptPermits = new java.util.concurrent.Semaphore(promptPermits(settings.poolSize()), true);
    if (meters != null) {
      Gauge.builder("ens.dsp.ldap.pool.available", this, d -> d.pool == null ? 0 : Math.max(0, d.pool.getCurrentAvailableConnections()))
          .description("Idle connections in the LDAP connection pool").tag("directory", settings.id()).register(meters);
      Gauge.builder("ens.dsp.ldap.pool.max", this, d -> Math.max(1, d.settings.poolSize()))
          .description("Most connections the LDAP connection pool opens").tag("directory", settings.id()).register(meters);
      poolCounter(meters, "ens.dsp.ldap.pool.connections.opened", "Connections the pool opened", s -> s.getNumSuccessfulConnectionAttempts());
      poolCounter(meters, "ens.dsp.ldap.pool.connections.closed.defunct", "Pooled connections closed as broken",
          s -> s.getNumConnectionsClosedDefunct());
      poolCounter(meters, "ens.dsp.ldap.pool.connections.closed.expired", "Pooled connections closed for their age",
          s -> s.getNumConnectionsClosedExpired());
      poolCounter(meters, "ens.dsp.ldap.pool.checkouts.waited", "Times a caller waited for a pooled connection",
          s -> s.getNumSuccessfulCheckoutsAfterWaiting());
      poolCounter(meters, "ens.dsp.ldap.pool.checkouts.failed", "Times no pooled connection could be had in time",
          s -> s.getNumFailedCheckouts());
    }
    if (settings.urls() == null || settings.urls().isEmpty()) throw new IllegalArgumentException("No LDAP server URL for directory " + settings.id());
    try {
      List<LDAPURL> urls = new ArrayList<>();
      for (String u : settings.urls()) urls.add(new LDAPURL(u.trim()));
      SSLUtil ssl = new SSLUtil(settings.tlsRejectUnauthorized() ? platformTrustManager() : new TrustAllTrustManager());
      LDAPConnectionOptions options = new LDAPConnectionOptions();
      options.setConnectTimeoutMillis(settings.timeoutMs());
      options.setResponseTimeoutMillis(settings.timeoutMs());
      // A request that times out is abandoned, so the server stops working on it.
      options.setAbandonOnTimeout(true);
      boolean anyLdaps = urls.stream().anyMatch(u -> "ldaps".equalsIgnoreCase(u.getScheme()));
      if ((anyLdaps || settings.startTls()) && settings.tlsRejectUnauthorized()) {
        options.setSSLSocketVerifier(new HostNameSSLSocketVerifier(true));
      }
      List<ServerSet> servers = new ArrayList<>();
      for (LDAPURL url : urls) {
        boolean ldaps = "ldaps".equalsIgnoreCase(url.getScheme());
        SocketFactory socketFactory = ldaps ? ssl.createSSLSocketFactory() : SocketFactory.getDefault();
        servers.add(new SingleServerSet(url.getHost(), url.getPort(), socketFactory, options));
      }
      if (servers.size() == 1) {
        this.serverSet = servers.get(0);
      } else if (settings.roundRobin()) {
        String[] hosts = urls.stream().map(LDAPURL::getHost).toArray(String[]::new);
        int[] ports = urls.stream().mapToInt(LDAPURL::getPort).toArray();
        // One socket factory for all: round robin needs a single scheme (checked at startup).
        boolean ldaps = "ldaps".equalsIgnoreCase(urls.get(0).getScheme());
        this.serverSet = new RoundRobinServerSet(hosts, ports, ldaps ? ssl.createSSLSocketFactory() : SocketFactory.getDefault(), options);
      } else {
        FailoverServerSet failover = new FailoverServerSet(servers.toArray(ServerSet[]::new));
        // Tried in order for every new connection, so the first server is used again once it is back.
        failover.setReOrderOnFailover(false);
        // Pooled connections to a later server are closed after a while, so the pool goes back to
        // the first one once it answers again.
        failover.setMaxFailoverConnectionAgeMillis(FAILOVER_CONNECTION_AGE_MILLIS);
        this.serverSet = failover;
      }
      boolean startTls = settings.startTls() && urls.stream().noneMatch(u -> "ldaps".equalsIgnoreCase(u.getScheme()));
      this.startTlsContext = startTls ? ssl.createSSLContext() : null;
    } catch (LDAPException | GeneralSecurityException e) {
      throw new IllegalArgumentException("Invalid LDAP connection settings for directory " + settings.id() + " (" + settings.urls() + "): "
          + e.getMessage(), e);
    }
  }

  /**
   * The JVM's default trust manager: the trust store given with -Djavax.net.ssl.trustStore (the Helm
   * chart's ldap.truststore, the package's JAVA_OPTS), or the JDK's cacerts when none is given.
   * UnboundID's JVMDefaultTrustManager reads only the JDK's cacerts and so ignored the given store.
   */
  static X509TrustManager platformTrustManager() throws GeneralSecurityException {
    TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init((java.security.KeyStore) null);
    for (TrustManager tm : factory.getTrustManagers()) {
      if (tm instanceof X509TrustManager x509) return x509;
    }
    throw new GeneralSecurityException("The JVM has no X.509 trust manager");
  }

  /** Scans that may hold pooled connections at once (see {@link #scanPermits}). */
  static int scanPermits(int poolSize) {
    int size = Math.max(1, poolSize);
    return size <= 2 ? 1 : size - 2;
  }

  /**
   * Scans a person is waiting for ({@link #scanNow}) that may run while every permit of
   * {@link #scanPermits} is held by long reads: one of the connections those keep back, so that one
   * is still left for reads and saves of single entries. None with a pool of one or two, where
   * nothing is kept back to give.
   */
  static int promptPermits(int poolSize) {
    return Math.max(0, Math.max(1, poolSize) - scanPermits(poolSize) - 1);
  }

  private void poolCounter(MeterRegistry registry, String name, String description,
      java.util.function.ToLongFunction<com.unboundid.ldap.sdk.LDAPConnectionPoolStatistics> value) {
    io.micrometer.core.instrument.FunctionCounter.builder(name, this, d -> {
      LDAPConnectionPool p = d.pool;
      return p == null ? 0 : value.applyAsLong(p.getConnectionPoolStatistics());
    }).description(description).tag("directory", settings.id()).register(registry);
  }

  public String id() {
    return settings.id();
  }

  /** The configured servers, in order. */
  public List<String> urls() {
    return settings.urls();
  }

  /** The server ("host:port") the most recent connection went to; null before the first one. */
  public String currentServer() {
    return lastServer;
  }

  /** The first configured server. */
  public String url() {
    return settings.urls().get(0);
  }

  // ---------------------------------------------------------------------------
  // Connections
  // ---------------------------------------------------------------------------

  /**
   * The connection pool, created on first use. While the directory can't be reached, a failed
   * attempt is remembered: for {@link #RETRY_AFTER} every call fails at once, and afterwards one
   * caller tries again while the others still fail at once, instead of each waiting a connect
   * timeout in turn.
   */
  private LDAPConnectionPool pool() {
    LDAPConnectionPool p = pool;
    if (p != null) return p;
    Failure failed = lastFailure;
    if (failed != null && failed.recent()) throw failed.rethrown();
    if (failed == null) {
      creating.lock();
    } else if (!creating.tryLock()) {
      // Another caller is trying to connect right now.
      throw failed.rethrown();
    }
    try {
      if (pool != null) return pool;
      Failure meanwhile = lastFailure;
      if (meanwhile != null && meanwhile.recent()) throw meanwhile.rethrown();
      try {
        BindRequest bind = settings.bindDn() == null || settings.bindDn().isBlank()
            ? null
            : new SimpleBindRequest(settings.bindDn(), settings.bindPassword());
        PostConnectProcessor tls = startTlsContext == null ? null : new StartTLSPostConnectProcessor(startTlsContext);
        PostConnectProcessor track = new PostConnectProcessor() {
          @Override
          public void processPreAuthenticatedConnection(LDAPConnection connection) throws LDAPException {
            noteServer(connection);
            if (tls != null) tls.processPreAuthenticatedConnection(connection);
          }

          @Override
          public void processPostAuthenticatedConnection(LDAPConnection connection) throws LDAPException {
            if (tls != null) tls.processPostAuthenticatedConnection(connection);
          }
        };
        LDAPConnectionPool created = new LDAPConnectionPool(serverSet, bind, 1, Math.max(1, settings.poolSize()), track);
        // Only reads are sent again when their connection turns out to be dead. A write whose
        // answer was late used to be sent a second time, and the refusal of the second ("already
        // exists", "no such entry", "changed by someone else") was reported, audited and acted on
        // as the outcome of a change the directory had made (P2-ENT-01). Writes: see write().
        created.setRetryFailedOperationsDueToInvalidConnections(
            java.util.EnumSet.of(com.unboundid.ldap.sdk.OperationType.SEARCH, com.unboundid.ldap.sdk.OperationType.COMPARE));
        created.setConnectionPoolName("portal-" + settings.id());
        // The pool size is a real limit: with every connection in use a caller waits (at most the
        // timeout) for one to come back, instead of opening, binding and closing an extra one.
        created.setCreateIfNecessary(false);
        created.setMaxWaitTimeMillis(Math.max(1, settings.timeoutMs()));
        created.setMaxConnectionAgeMillis(MAX_CONNECTION_AGE_MILLIS);
        // Idle connections are checked in the background, and a connection an operation failed on
        // is checked before it goes back: servers and load balancers close idle ones unannounced.
        created.setHealthCheck(new com.unboundid.ldap.sdk.GetEntryLDAPConnectionPoolHealthCheck("", Math.max(1, settings.timeoutMs()),
            false, false, false, false, true, true));
        created.setHealthCheckIntervalMillis(HEALTH_CHECK_INTERVAL_MILLIS);
        pool = created;
        lastFailure = null;
        return created;
      } catch (LDAPException e) {
        DirectoryException error = unavailable(e);
        lastFailure = new Failure(System.nanoTime(), error);
        throw error;
      }
    } finally {
      creating.unlock();
    }
  }

  private void noteServer(LDAPConnection connection) {
    if (connection.getConnectedAddress() != null) lastServer = connection.getConnectedAddress() + ":" + connection.getConnectedPort();
  }

  private <T> T timed(String operation, Supplier<T> call) {
    if (meters == null) return call.get();
    long start = System.nanoTime();
    String outcome = "failure";
    try {
      T result = call.get();
      outcome = "success";
      return result;
    } finally {
      Timer.builder("ens.dsp.ldap.operation").description("LDAP operations").tag("operation", operation).tag("outcome", outcome)
          .tag("directory", settings.id())
          .register(meters).record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
    }
  }

  private void timed(String operation, Runnable call) {
    timed(operation, () -> {
      call.run();
      return null;
    });
  }

  private static DirectoryException unavailable(LDAPException e) {
    if (e.getResultCode() == ResultCode.INVALID_CREDENTIALS) {
      return new DirectoryException(DirectoryException.Code.UNAVAILABLE, "The directory rejected the service account credentials");
    }
    return new DirectoryException(DirectoryException.Code.UNAVAILABLE, "Directory server unavailable: " + e.getMessage());
  }

  private static DirectoryException wrap(LDAPException e) {
    ResultCode rc = e.getResultCode();
    if (rc == ResultCode.CONNECT_ERROR || rc == ResultCode.SERVER_DOWN || rc == ResultCode.TIMEOUT) return unavailable(e);
    return DirectoryException.from(e);
  }

  // ---------------------------------------------------------------------------
  // Writes whose answer never came (P2-ENT-01)
  // ---------------------------------------------------------------------------

  /** What the directory holds after a write that got no answer. */
  enum Applied {
    /** The change is there. */
    YES,
    /** It was not there when the portal looked. */
    NO,
    /** The portal could not tell (the read failed too, or the change cannot be read back, such as a password). */
    UNKNOWN
  }

  @FunctionalInterface
  private interface WriteCall {
    void on(LDAPConnection connection) throws LDAPException;
  }

  /**
   * Failures after which the directory may or may not have made the change: the request went out
   * (or may have) and no answer came back. A connection that could not be opened is not one.
   */
  private static boolean outcomeUnknown(LDAPException e) {
    ResultCode rc = e.getResultCode();
    return rc == ResultCode.TIMEOUT || rc == ResultCode.SERVER_DOWN || rc == ResultCode.DECODING_ERROR;
  }

  /** Sends one write on one connection. A connection that gave no answer is closed, not put back. */
  private void sendOnce(WriteCall send) throws LDAPException {
    LDAPConnectionPool p = pool();
    LDAPConnection connection = p.getConnection();
    try {
      send.on(connection);
    } catch (LDAPException e) {
      if (outcomeUnknown(e)) p.releaseDefunctConnection(connection);
      else p.releaseConnectionAfterException(connection, e);
      throw e;
    } catch (RuntimeException e) {
      p.releaseDefunctConnection(connection);
      throw e;
    }
    p.releaseConnection(connection);
  }

  /**
   * Makes a change once. When no answer comes back (a time-out, a dropped connection), the
   * directory is read to see what happened, instead of sending the change again and taking the
   * refusal of the second for the outcome:
   * <ul>
   *   <li>the change is there: done, as if the answer had arrived;</li>
   *   <li>it is not, and the connection was found dead (the usual case is a pooled connection the
   *       server or a load balancer closed while idle, so nothing was sent): it is sent once more,
   *       and if that is refused the directory is read again, because the first may have arrived
   *       after all;</li>
   *   <li>anything else: {@link DirectoryException#unconfirmed()}, which says what was seen.</li>
   * </ul>
   * A refusal by the directory itself comes back as the {@link LDAPException} it is.
   */
  private void write(String what, String dn, WriteCall send, Supplier<Applied> readBack) throws LDAPException {
    try {
      sendOnce(send);
      return;
    } catch (LDAPException e) {
      if (!outcomeUnknown(e)) throw e;
      Applied seen = look(readBack);
      if (seen == Applied.YES) {
        log.warn("The directory {} gave no answer to a {} of {} ({}); reading the entry shows the change was made",
            settings.id(), what, LogSafe.of(dn), e.getResultCode());
        return;
      }
      if (seen == Applied.NO && e.getResultCode() == ResultCode.SERVER_DOWN) {
        try {
          sendOnce(send);
          return;
        } catch (LDAPException again) {
          if (look(readBack) == Applied.YES) {
            log.warn("The directory {} refused the second {} of {} ({}) because the first had arrived; the change was made",
                settings.id(), what, LogSafe.of(dn), again.getResultCode());
            return;
          }
          if (!outcomeUnknown(again)) throw again;
          throw unconfirmed(what, dn, again, Applied.UNKNOWN);
        }
      }
      throw unconfirmed(what, dn, e, seen);
    }
  }

  private static Applied look(Supplier<Applied> readBack) {
    try {
      return readBack.get();
    } catch (RuntimeException e) {
      return Applied.UNKNOWN;
    }
  }

  private DirectoryException unconfirmed(String what, String dn, LDAPException e, Applied seen) {
    log.warn("The directory {} gave no answer to a {} of {} ({}); {}", settings.id(), what, LogSafe.of(dn), e.getResultCode(),
        seen == Applied.NO ? "the change was not there when the entry was read" : "whether the change was made could not be read");
    return DirectoryException.unconfirmed(seen == Applied.NO
        ? "The directory did not answer in time. The change had not been made when the portal looked, but it may still arrive: "
            + "look at the entry before making it again."
        : "The directory did not answer in time, and the portal could not find out whether the change was made. "
            + "Look at the entry before making it again.");
  }

  /** Whether an entry is there: {@code UNKNOWN} when the directory cannot be asked. */
  private Applied present(String dn) {
    try {
      return pool().getEntry(dn, "1.1") != null ? Applied.YES : Applied.NO;
    } catch (LDAPException e) {
      return e.getResultCode() == ResultCode.NO_SUCH_OBJECT ? Applied.NO : Applied.UNKNOWN;
    }
  }

  /** Whether the entry found by {@code dn} is stored under exactly the values of {@code rdn}, in their spelling. */
  private Applied storedAs(String dn, RDN rdn) {
    try {
      SearchResultEntry entry = pool().getEntry(dn, "1.1");
      if (entry == null) return Applied.NO;
      String[] stored = entry.getParsedDN().getRDN().getAttributeValues().clone();
      String[] wanted = rdn.getAttributeValues().clone();
      Arrays.sort(stored);
      Arrays.sort(wanted);
      return Arrays.equals(stored, wanted) ? Applied.YES : Applied.NO;
    } catch (LDAPException e) {
      return e.getResultCode() == ResultCode.NO_SUCH_OBJECT ? Applied.NO : Applied.UNKNOWN;
    }
  }

  private static Applied not(Applied a) {
    return a == Applied.YES ? Applied.NO : a == Applied.NO ? Applied.YES : Applied.UNKNOWN;
  }

  /** Attributes whose stored value is not the value sent (the directory hashes it), so they cannot be read back. */
  private static boolean writeOnly(String attribute) {
    String base = attribute.toLowerCase(Locale.ROOT);
    int option = base.indexOf(';');
    if (option >= 0) base = base.substring(0, option);
    return base.equals("userpassword") || base.equals("unicodepwd") || base.equals("authpassword");
  }

  /**
   * Whether the entry holds what {@code changes} ask for. The directory compares the values itself
   * (one base search with a filter), so its matching rules decide and a long member list is not
   * read. A change that cannot be put as a filter (binary values, passwords, an increment) is
   * {@code UNKNOWN}.
   */
  private Applied reflected(String dn, List<Modification> changes) {
    List<Filter> all = new ArrayList<>();
    Map<String, Integer> replaced = new LinkedHashMap<>();
    for (Modification m : changes) {
      String a = m.getAttributeName();
      if (isBinary(a) || writeOnly(a)) return Applied.UNKNOWN;
      ModificationType type = m.getModificationType();
      byte[][] values = m.getValueByteArrays();
      if (type == ModificationType.ADD) {
        for (byte[] v : values) all.add(Filter.createEqualityFilter(a, v));
      } else if (type == ModificationType.DELETE) {
        if (values.length == 0) all.add(Filter.createNOTFilter(Filter.createPresenceFilter(a)));
        for (byte[] v : values) all.add(Filter.createNOTFilter(Filter.createEqualityFilter(a, v)));
      } else if (type == ModificationType.REPLACE) {
        if (values.length == 0) all.add(Filter.createNOTFilter(Filter.createPresenceFilter(a)));
        for (byte[] v : values) all.add(Filter.createEqualityFilter(a, v));
        if (values.length > 0) replaced.merge(a, values.length, (x, y) -> y);
      } else {
        return Applied.UNKNOWN;
      }
    }
    try {
      SearchRequest request = new SearchRequest(dn, SearchScope.BASE, all.isEmpty() ? Filter.createPresenceFilter("objectClass") : Filter.createANDFilter(all),
          replaced.isEmpty() ? new String[] {"1.1"} : replaced.keySet().toArray(String[]::new));
      request.setSizeLimit(1);
      SearchResult result = pool().search(request);
      if (result.getEntryCount() == 0) return Applied.NO;
      SearchResultEntry entry = result.getSearchEntries().get(0);
      for (Map.Entry<String, Integer> r : replaced.entrySet()) {
        Attribute now = entry.getAttribute(r.getKey());
        // A replace leaves exactly its values. Too many to come back in one read (Active Directory's ranges): can't tell.
        if (now == null) return Applied.UNKNOWN;
        if (now.size() != r.getValue()) return Applied.NO;
      }
      return Applied.YES;
    } catch (LDAPException e) {
      return e.getResultCode() == ResultCode.NO_SUCH_OBJECT ? Applied.NO : Applied.UNKNOWN;
    }
  }

  // ---------------------------------------------------------------------------
  // Operations
  // ---------------------------------------------------------------------------

  /**
   * Search, returning at most {@code limit} entries. {@code truncated} is set when more entries
   * exist (or when the server's own size limit cut the results short).
   */
  public Result search(String base, SearchScope scope, Filter filter, int limit, List<String> attributes) {
    return timed("search", () -> {
      String[] attrs = attributes == null || attributes.isEmpty() ? new String[0] : attributes.toArray(String[]::new);
      SearchRequest request = new SearchRequest(base, scope, filter, attrs);
      request.setSizeLimit(limit + 1);
      request.setTimeLimitSeconds(Math.max(1, settings.timeoutMs() / 1000));
      List<SearchResultEntry> found;
      boolean truncated;
      try {
        SearchResult result = pool().search(request);
        found = result.getSearchEntries();
        truncated = found.size() > limit;
      } catch (LDAPSearchException e) {
        if (e.getResultCode() != ResultCode.SIZE_LIMIT_EXCEEDED) throw wrap(e);
        found = e.getSearchEntries();
        truncated = true;
      }
      List<DirectoryEntry> entries = new ArrayList<>();
      for (SearchResultEntry e : found) {
        if (entries.size() >= limit) break;
        entries.add(toEntry(e));
      }
      return new Result(entries, truncated);
    });
  }

  /**
   * Stream every matching entry to {@code consumer}, up to {@code max} entries, without holding
   * them all in memory. Uses the simple paged results control (RFC 2696) so server-side size
   * limits for a single response don't cut the scan short; servers that don't support the control
   * ignore it (it is sent as non-critical) and answer in one response.
   */
  public ScanResult scan(String base, SearchScope scope, Filter filter, List<String> attributes, int max, Consumer<DirectoryEntry> consumer) {
    return scan(base, scope, filter, attributes, max, consumer, false);
  }

  /**
   * As {@link #scan}, for a scan a person is waiting for (the first page of a list the portal
   * sorts, a user's sponsored entries). It takes a free permit of the long reads when there is one,
   * else one of its own ({@link #promptPermits}), and waits for that no longer than the LDAP
   * time-out: before, it queued behind metrics, analysis and export reads for six times as long and
   * then failed (P2-ENT-03).
   */
  public ScanResult scanNow(String base, SearchScope scope, Filter filter, List<String> attributes, int max, Consumer<DirectoryEntry> consumer) {
    return scan(base, scope, filter, attributes, max, consumer, true);
  }

  /** The permit a scan holds: of the long reads, or one kept for prompt scans. */
  private java.util.concurrent.Semaphore permitFor(boolean prompt, int timeLimitSeconds) throws InterruptedException {
    if (!prompt) return scanPermits.tryAcquire(timeLimitSeconds, TimeUnit.SECONDS) ? scanPermits : null;
    // Not in line behind the long reads: a permit that is free now, else one of its own.
    if (scanPermits.tryAcquire()) return scanPermits;
    long wait = Math.max(1, settings.timeoutMs());
    if (promptPermits(settings.poolSize()) == 0) return scanPermits.tryAcquire(wait, TimeUnit.MILLISECONDS) ? scanPermits : null;
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(wait);
    while (true) {
      long left = deadline - System.nanoTime();
      if (left <= 0) return null;
      if (promptPermits.tryAcquire(Math.min(left, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS)) return promptPermits;
      // A long read may have finished meanwhile.
      if (scanPermits.tryAcquire()) return scanPermits;
    }
  }

  private ScanResult scan(String base, SearchScope scope, Filter filter, List<String> attributes, int max, Consumer<DirectoryEntry> consumer,
      boolean prompt) {
    return timed("scan", () -> {
      String[] attrs = attributes == null || attributes.isEmpty() ? new String[0] : attributes.toArray(String[]::new);
      int[] seen = {0};
      boolean[] over = {false};
      // The SDK may call the listener on its connection reader thread, so a consumer failure is kept
      // and rethrown on the calling thread once the search has finished.
      RuntimeException[] failure = {null};
      SearchResultListener listener = new SearchResultListener() {
        @Override
        public void searchEntryReturned(SearchResultEntry entry) {
          if (failure[0] != null) return;
          if (seen[0] >= max) {
            over[0] = true;
            return;
          }
          seen[0]++;
          try {
            consumer.accept(toEntry(entry));
          } catch (RuntimeException e) {
            failure[0] = e;
          }
        }

        @Override
        public void searchReferenceReturned(SearchResultReference reference) {}
      };
      int timeLimit = Math.max(1, settings.timeoutMs() / 1000) * 6;
      java.util.concurrent.Semaphore permit;
      try {
        permit = permitFor(prompt, timeLimit);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new DirectoryException(DirectoryException.Code.UNAVAILABLE, "Interrupted while waiting for the directory");
      }
      if (permit == null) {
        throw new DirectoryException(DirectoryException.Code.UNAVAILABLE, "The directory is busy with other long reads; try again shortly");
      }
      try {
        // A connection the server closed while it sat idle fails on first use: tried once more on a
        // new one, as pooled operations are, while nothing has been passed on yet.
        for (int attempt = 1; ; attempt++) {
          LDAPConnection connection;
          try {
            connection = pool().getConnection();
          } catch (LDAPException e) {
            // None to be had within the wait: not worth waiting again.
            throw wrap(e);
          }
          try {
            scanOnce(connection, base, scope, filter, attrs, listener, max, timeLimit, seen, over, failure);
            break;
          } catch (LDAPException e) {
            // Not after a time-out: the directory is slow, not the connection stale, and a second
            // try would hold the permit for as long again (P2-ENT-03).
            if (attempt == 1 && seen[0] == 0 && e.getResultCode() != ResultCode.TIMEOUT && !ResultCode.isConnectionUsable(e.getResultCode())) {
              log.debug("Scan of {} failed on a stale connection ({}); trying a new one", settings.id(), e.getMessage());
              continue;
            }
            throw wrap(e);
          }
        }
      } finally {
        permit.release();
      }
      if (failure[0] != null) throw failure[0];
      return new ScanResult(seen[0], over[0]);
    });
  }

  /**
   * One paged search on a pooled connection, which it gives back. When the scan stops before the server has sent
   * everything (enough entries, or the consumer failed), the server's paging state is released with
   * a last request of size 0 (RFC 2696), instead of staying on the pooled connection.
   */
  private void scanOnce(LDAPConnection connection, String base, SearchScope scope, Filter filter, String[] attrs, SearchResultListener listener,
      int max, int timeLimit, int[] seen, boolean[] over, RuntimeException[] failure) throws LDAPException {
    boolean healthy = false;
    try {
      ASN1OctetString cookie = null;
      while (true) {
        SearchRequest request = new SearchRequest(listener, base, scope, filter, attrs);
        // One more than wanted, so "exactly max" and "more than max" can be told apart. The same on
        // every page: some directories (OpenLDAP) count it over the whole paged search, others per
        // request; the listener stops at max either way. (A limit lowered by what earlier pages
        // returned made OpenLDAP stop at about half of max.)
        request.setSizeLimit(max == Integer.MAX_VALUE ? 0 : max + 1);
        request.setTimeLimitSeconds(timeLimit);
        // The server's own time limit answers first.
        request.setResponseTimeoutMillis(timeLimit * 1000L + 2000L);
        request.addControl(new SimplePagedResultsControl(SCAN_PAGE_SIZE, cookie, false));
        SearchResult result;
        try {
          result = connection.search(request);
        } catch (LDAPSearchException e) {
          if (e.getResultCode() != ResultCode.SIZE_LIMIT_EXCEEDED) throw e;
          over[0] = true;
          healthy = true;
          return;
        }
        SimplePagedResultsControl paged = SimplePagedResultsControl.get(result);
        boolean more = paged != null && paged.moreResultsToReturn();
        if (failure[0] != null || over[0] || !more) {
          if (more) releasePaging(connection, base, scope, filter, paged.getCookie());
          healthy = true;
          return;
        }
        cookie = paged.getCookie();
      }
    } finally {
      if (healthy) pool().releaseConnection(connection);
      else pool().releaseDefunctConnection(connection);
    }
  }

  /** Ends a paged search early: a request of size 0 with its cookie. A failure is only logged. */
  private void releasePaging(LDAPConnection connection, String base, SearchScope scope, Filter filter, ASN1OctetString cookie) {
    try {
      SearchRequest done = new SearchRequest(base, scope, filter, "1.1");
      done.addControl(new SimplePagedResultsControl(0, cookie, false));
      connection.search(done);
    } catch (LDAPException e) {
      log.debug("Could not end a paged search on {}: {}", settings.id(), e.getMessage());
    }
  }

  /** Base-scope read; null when the entry does not exist. */
  public DirectoryEntry get(String dn, List<String> attributes) {
    return timed("get", () -> {
      try {
        SearchResultEntry e = pool().getEntry(dn, attributes == null ? new String[0] : attributes.toArray(String[]::new));
        return e == null ? null : toEntry(e);
      } catch (LDAPException e) {
        if (e.getResultCode() == ResultCode.NO_SUCH_OBJECT) return null;
        throw wrap(e);
      }
    });
  }

  /** DNs read per search by {@link #findByDn}. */
  public static final int DN_BATCH = 100;

  /** {@code dn} normalized as {@link #findByDn} keys it (as {@link Dns#equal} compares); null when it isn't a DN. */
  public static String normalDn(String dn) {
    if (dn == null) return null;
    try {
      return new DN(dn).toNormalizedString();
    } catch (LDAPException e) {
      return null;
    }
  }

  /**
   * Those of {@code dns} that exist and match {@code filter} (null: any entry), keyed by
   * {@link #normalDn}. Instead of one read per DN, the DNs are grouped by parent and each group is
   * read by one-level searches under the parent for an OR of their RDNs, {@value #DN_BATCH} DNs a
   * search. Values that aren't DNs, or have no parent, are read one by one; so is a group whose
   * search the server cuts short or refuses (an access rule on the parent, say).
   */
  public Map<String, DirectoryEntry> findByDn(java.util.Collection<String> dns, Filter filter, List<String> attributes) {
    Map<String, DirectoryEntry> out = new LinkedHashMap<>();
    // Parent (normalized) -> its DNs, each once.
    Map<String, Map<String, DN>> byParent = new LinkedHashMap<>();
    Map<String, DN> parents = new java.util.HashMap<>();
    for (String s : dns) {
      DN dn;
      try {
        dn = s == null || s.isBlank() ? null : new DN(s);
      } catch (LDAPException e) {
        continue;
      }
      if (dn == null || dn.isNullDN()) continue;
      DN parent = dn.getParent();
      String p = parent == null ? "" : parent.toNormalizedString();
      if (parent != null && !parent.isNullDN()) parents.putIfAbsent(p, parent);
      byParent.computeIfAbsent(p, k -> new LinkedHashMap<>()).putIfAbsent(dn.toNormalizedString(), dn);
    }
    Filter any = filter == null ? Filter.createPresenceFilter("objectClass") : filter;
    for (Map.Entry<String, Map<String, DN>> group : byParent.entrySet()) {
      DN parent = parents.get(group.getKey());
      List<Map.Entry<String, DN>> all = new ArrayList<>(group.getValue().entrySet());
      for (int from = 0; from < all.size(); from += DN_BATCH) {
        List<Map.Entry<String, DN>> chunk = all.subList(from, Math.min(all.size(), from + DN_BATCH));
        Set<String> left = new java.util.HashSet<>();
        chunk.forEach(c -> left.add(c.getKey()));
        if (parent != null) {
          List<Filter> rdns = new ArrayList<>();
          for (Map.Entry<String, DN> c : chunk) rdns.add(rdnFilter(c.getValue().getRDN()));
          Filter f = Filter.createANDFilter(any, rdns.size() == 1 ? rdns.get(0) : Filter.createORFilter(rdns));
          try {
            // An RDN's value can also be held by a sibling (a second cn): room for some of those.
            Result r = search(parent.toString(), SearchScope.ONE, f, chunk.size() * 2 + 10, attributes);
            int claimed = 0;
            for (DirectoryEntry e : r.entries()) {
              String key = normalDn(e.dn());
              if (key != null && left.remove(key)) {
                out.put(key, e);
                claimed++;
              }
            }
            // Every entry found was asked for: the rest don't exist. An entry no asked DN claimed
            // may be one of them under another spelling of its RDN (2.5.4.3=Ann for cn=Ann): the
            // directory matches them, the text comparison here doesn't, so those still unmatched
            // are read one by one below, as before the batching (P2-ENT-14).
            if (!r.truncated() && claimed == r.entries().size()) left.clear();
          } catch (DirectoryException e) {
            if (e.code() == DirectoryException.Code.NO_SUCH_OBJECT) continue;
            if (e.code() == DirectoryException.Code.UNAVAILABLE) throw e;
            log.debug("Reading {} DNs under {} at once failed ({}); reading them one by one", chunk.size(), parent, e.getMessage());
          }
        }
        for (Map.Entry<String, DN> c : chunk) {
          if (!left.contains(c.getKey())) continue;
          try {
            List<DirectoryEntry> hit = search(c.getValue().toString(), SearchScope.BASE, any, 1, attributes).entries();
            if (!hit.isEmpty()) out.put(c.getKey(), hit.get(0));
          } catch (DirectoryException e) {
            if (e.code() != DirectoryException.Code.NO_SUCH_OBJECT) throw e;
          }
        }
      }
    }
    return out;
  }

  private static Filter rdnFilter(RDN rdn) {
    String[] names = rdn.getAttributeNames();
    byte[][] values = rdn.getByteArrayAttributeValues();
    if (names.length == 1) return Filter.createEqualityFilter(names[0], values[0]);
    List<Filter> parts = new ArrayList<>();
    for (int i = 0; i < names.length; i++) parts.add(Filter.createEqualityFilter(names[i], values[i]));
    return Filter.createANDFilter(parts);
  }

  /** Most ranges {@link #withAllValues} reads (Active Directory's are 1,500 values: 15 million). */
  private static final int MAX_RANGES = 10_000;

  /**
   * The entry with every value of {@code attribute}, following Active Directory's ranged retrieval:
   * a server that returns a large attribute in parts ({@code member;range=0-1499}) is asked for the
   * rest ({@code member;range=1500-*}) until it answers with the last part ({@code ...-*}). The
   * values are then held under the attribute's own name. The entry itself when it has no ranged
   * values.
   */
  public DirectoryEntry withAllValues(DirectoryEntry entry, String attribute) {
    String prefix = attribute.toLowerCase(Locale.ROOT) + ";range=";
    String key = rangedKey(entry, prefix);
    if (key == null) return entry;
    List<String> values = new ArrayList<>(entry.attributes().get(key));
    for (int i = 0; i < MAX_RANGES && !key.endsWith("-*"); i++) {
      long next;
      try {
        next = Long.parseLong(key.substring(key.lastIndexOf('-') + 1)) + 1;
      } catch (NumberFormatException e) {
        break;
      }
      DirectoryEntry part = get(entry.dn(), List.of(attribute + ";range=" + next + "-*"));
      String partKey = part == null ? null : rangedKey(part, prefix);
      // Nothing more (or the entry went away meanwhile): what was read is all there is.
      if (partKey == null) break;
      values.addAll(part.attributes().get(partKey));
      key = partKey;
    }
    Map<String, List<String>> attrs = new LinkedHashMap<>();
    entry.attributes().forEach((k, v) -> {
      if (!k.startsWith(prefix)) attrs.put(k, v);
    });
    attrs.put(attribute.toLowerCase(Locale.ROOT), values);
    return new DirectoryEntry(entry.dn(), attrs);
  }

  private static String rangedKey(DirectoryEntry entry, String prefix) {
    for (String k : entry.attributes().keySet()) if (k.startsWith(prefix)) return k;
    return null;
  }

  /** Values of binary attributes ({@link #isBinary}) are given base64-encoded, as {@link #toEntry} returns them. */
  public void add(String dn, Map<String, List<String>> attributes) {
    timed("add", () -> {
      List<Attribute> attrs = new ArrayList<>();
      attributes.forEach((k, v) -> {
        if (!v.isEmpty()) attrs.add(isBinary(k) ? new Attribute(k, decode(k, v)) : new Attribute(k, v));
      });
      try {
        Entry entry = new Entry(dn, attrs);
        write("create", dn, c -> c.add(entry), () -> added(dn, attrs));
      } catch (LDAPException e) {
        throw wrap(e);
      }
    });
  }

  /** After an add without an answer: the entry is there with the values sent (someone else's entry of that name is not it). */
  private Applied added(String dn, List<Attribute> attrs) {
    Applied there = present(dn);
    if (there != Applied.YES) return there;
    List<Modification> sent = new ArrayList<>();
    for (Attribute a : attrs) {
      if (isBinary(a.getName()) || writeOnly(a.getName())) continue;
      sent.add(new Modification(ModificationType.ADD, a.getName(), a.getValueByteArrays()));
    }
    return sent.isEmpty() ? Applied.YES : reflected(dn, sent);
  }

  /** Values as given: build binary ones with {@link #modification} from the base64 an entry is read with. */
  public void modify(String dn, List<Modification> changes) {
    timed("modify", () -> {
      if (changes.isEmpty()) return;
      try {
        write("change", dn, c -> c.modify(dn, changes), () -> reflected(dn, changes));
      } catch (LDAPException e) {
        throw wrap(e);
      }
    });
  }

  /**
   * Adds and deletes values with the permissive modify control (non-critical): servers that know it
   * (Active Directory, OpenLDAP, 389-DS, the embedded server) skip values already present or
   * already absent, so a change built from a partial read (Active Directory's ranged member
   * retrieval) or one racing another change never fails on them, and never replaces the attribute.
   */
  public void modifyValues(String dn, List<Modification> changes) {
    modifyValues(dn, changes, null);
  }

  /**
   * As {@link #modifyValues(String, List)}, applied only if the entry still matches
   * {@code assertion} when the directory makes the change (RFC 4528 assertion control, critical):
   * otherwise nothing changes and this throws {@link DirectoryException.Code#CHANGED}. This closes
   * the gap between reading an entry and writing it back (ENT-11). A directory that doesn't offer
   * the control gets the change without it.
   */
  public void modifyValues(String dn, List<Modification> changes, Filter assertion) {
    timed("modify", () -> {
      if (changes.isEmpty()) return;
      boolean asserted = assertion != null && supportsAssertions();
      try {
        write("change", dn, c -> c.modify(modifyRequest(dn, changes, asserted ? assertion : null)), () -> reflected(dn, changes));
      } catch (LDAPException e) {
        if (!asserted || e.getResultCode() != ResultCode.UNAVAILABLE_CRITICAL_EXTENSION) throw wrap(e);
        // One server of a failover set that doesn't know the control after all: the change was
        // refused whole, so it is made again without it.
        assertionSupport = new Support(false, System.nanoTime());
        try {
          write("change", dn, c -> c.modify(modifyRequest(dn, changes, null)), () -> reflected(dn, changes));
        } catch (LDAPException again) {
          throw wrap(again);
        }
      }
    });
  }

  private static com.unboundid.ldap.sdk.ModifyRequest modifyRequest(String dn, List<Modification> changes, Filter assertion) {
    com.unboundid.ldap.sdk.ModifyRequest request = new com.unboundid.ldap.sdk.ModifyRequest(dn, changes);
    request.addControl(new com.unboundid.ldap.sdk.controls.PermissiveModifyRequestControl(false));
    if (assertion != null) request.addControl(new com.unboundid.ldap.sdk.controls.AssertionRequestControl(assertion, true));
    return request;
  }

  /** RFC 4528: apply an operation only if the entry matches a filter. */
  static final String ASSERTION_CONTROL = "1.3.6.1.1.12";
  /** How long the root DSE's answer on the assertion control is trusted. */
  private static final long SUPPORT_TTL_NANOS = TimeUnit.MINUTES.toNanos(10);

  private record Support(boolean supported, long checkedAt) {}

  private volatile Support assertionSupport;

  /** Whether the directory advertises the assertion control (its root DSE, read at most every 10 minutes). */
  public boolean supportsAssertions() {
    Support known = assertionSupport;
    long now = System.nanoTime();
    if (known != null && now - known.checkedAt() < SUPPORT_TTL_NANOS) return known.supported();
    try {
      com.unboundid.ldap.sdk.RootDSE dse = pool().getRootDSE();
      boolean supported = dse != null && dse.supportsControl(ASSERTION_CONTROL);
      assertionSupport = new Support(supported, now);
      return supported;
    } catch (LDAPException e) {
      // Not known now: keep the last answer, or write without the control.
      return known != null && known.supported();
    }
  }

  /** RFC 2891: the server sorts the results. */
  static final String SORT_CONTROL = "1.2.840.113556.1.4.473";
  /** draft-ietf-ldapext-ldapv3-vlv: the server returns one window of the sorted results. */
  static final String VIEW_CONTROL = "2.16.840.1.113730.3.4.9";

  private volatile Support sortedPageSupport;

  /**
   * Whether the directory advertises both server-side sort and the virtual list view, so that
   * {@link #sortedPage} can be tried (its root DSE, read at most every 10 minutes).
   */
  public boolean supportsSortedPages() {
    Support known = sortedPageSupport;
    long now = System.nanoTime();
    if (known != null && now - known.checkedAt() < SUPPORT_TTL_NANOS) return known.supported();
    try {
      com.unboundid.ldap.sdk.RootDSE dse = pool().getRootDSE();
      boolean supported = dse != null && dse.supportsControl(SORT_CONTROL) && dse.supportsControl(VIEW_CONTROL);
      sortedPageSupport = new Support(supported, now);
      return supported;
    } catch (LDAPException e) {
      return known != null && known.supported();
    }
  }

  /** One window of a search sorted by the directory, and how many entries the whole search matched. */
  public record SortedPage(List<DirectoryEntry> entries, int total) {}

  /** Searches whose sorted window the directory refused lately (attribute and filter), until when. */
  private final Map<String, Long> refusedSorts = new LinkedHashMap<>();

  private static final int MAX_REFUSED_SORTS = 1_000;

  /**
   * The entries at positions {@code from + 1} to {@code from + count} of the search, sorted on
   * {@code attribute} by the directory (server-side sort, RFC 2891) and cut by it (virtual list
   * view), with the number of entries the search matches (the directory's count). Both controls
   * are critical, so a directory never answers with an unsorted list. Entries without the attribute
   * are placed by the directory's own rule. Null when the directory refused the sort or
   * the window for this search, for instance for an attribute it has no ordering for, a search
   * larger than it sorts, or an account it doesn't let use the controls: the caller sorts instead.
   * The refusal is remembered for 10 minutes: for the attribute when it has no ordering rule
   * (inappropriate matching), otherwise for the attribute, direction and filter; a busy directory
   * (OpenLDAP holding as many sorted lists as it allows) for a minute. A window past the end is an
   * empty page with the count, also from a directory that answers it with a view error (OpenLDAP).
   * The connection is closed after a page whose answer carries a context ID, since the directory
   * may keep the sorted list for it until it closes. A directory that is unreachable, times out or
   * doesn't hold the base still fails with a {@link DirectoryException}.
   */
  public SortedPage sortedPage(String base, SearchScope scope, Filter filter, String attribute, boolean reverse, int from, int count,
      List<String> attributes) {
    String attributeKey = attribute.toLowerCase(Locale.ROOT);
    String refusal = attributeKey + (reverse ? " desc " : " asc ") + filter;
    synchronized (refusedSorts) {
      // Refused for this search, or for the attribute whatever the search (no ordering rule).
      for (String key : new String[] {refusal, attributeKey}) {
        Long until = refusedSorts.get(key);
        if (until != null && System.nanoTime() - until < 0) return null;
        if (until != null) refusedSorts.remove(key);
      }
    }
    return timed("search", () -> {
      String[] attrs = attributes == null || attributes.isEmpty() ? new String[0] : attributes.toArray(String[]::new);
      SearchRequest request = new SearchRequest(base, scope, filter, attrs);
      request.setTimeLimitSeconds(Math.max(1, settings.timeoutMs() / 1000));
      request.addControl(new com.unboundid.ldap.sdk.controls.ServerSideSortRequestControl(true,
          new com.unboundid.ldap.sdk.controls.SortKey(attribute, reverse)));
      // The window starts at the target (offset from + 1; a content count of 0 means "use yours").
      request.addControl(new com.unboundid.ldap.sdk.controls.VirtualListViewRequestControl(from + 1, 0, Math.max(0, count - 1), 0, null, true));
      SearchResult result;
      com.unboundid.ldap.sdk.controls.VirtualListViewResponseControl view;
      // A connection the server closed while it sat idle fails on first use: tried once more on a
      // new one, as pooled operations are.
      for (int attempt = 1; ; attempt++) {
        LDAPConnection connection;
        try {
          connection = pool().getConnection();
        } catch (LDAPException e) {
          throw wrap(e);
        }
        boolean keep = false;
        try {
          result = connection.search(request);
          view = com.unboundid.ldap.sdk.controls.VirtualListViewResponseControl.get(result);
          // A directory that answers with a context ID may keep the sorted list for this connection
          // until the connection closes. OpenLDAP does, and holds only a few such lists at a time
          // for all its clients (sssvlv-max, half its threads by default); when they are all held
          // it refuses every new sorted window as busy. So the connection is closed (the pool opens
          // another) instead of going back to the pool with the list held.
          keep = view == null || view.getContextID() == null;
          com.unboundid.ldap.sdk.controls.ServerSideSortResponseControl sorted =
              com.unboundid.ldap.sdk.controls.ServerSideSortResponseControl.get(result);
          if (view == null || view.getResultCode() != ResultCode.SUCCESS || (sorted != null && sorted.getResultCode() != ResultCode.SUCCESS)) {
            refuseSort(refusal, view == null ? "no view in the answer" : "view " + view.getResultCode()
                + (sorted == null ? "" : ", sort " + sorted.getResultCode()), SUPPORT_TTL_NANOS);
            return null;
          }
          break;
        } catch (LDAPException e) {
          ResultCode rc = e.getResultCode();
          if (rc == ResultCode.BUSY) {
            // Too many sorted lists held already (OpenLDAP), or a directory too busy to sort now:
            // the portal sorts this search for a minute. This connection is closed, which lets go
            // of any list the directory still held for it.
            refuseSort(refusal, rc + ": " + e.getMessage(), BUSY_REFUSAL_NANOS);
            return null;
          }
          keep = ResultCode.isConnectionUsable(rc);
          if (rc == ResultCode.VIRTUAL_LIST_VIEW_ERROR && e instanceof LDAPSearchException failed) {
            // OpenLDAP answers a window past the end with this error and the count: an empty page
            // (a page number from before entries went away), not a refusal.
            com.unboundid.ldap.sdk.controls.VirtualListViewResponseControl past = null;
            try {
              past = com.unboundid.ldap.sdk.controls.VirtualListViewResponseControl.get(failed.getSearchResult());
            } catch (LDAPException undecodable) {
              // No count to go by: a refusal as any other.
            }
            if (past != null && past.getContentCount() > 0 && from >= past.getContentCount()) {
              keep = past.getContextID() == null;
              return new SortedPage(List.of(), past.getContentCount());
            }
          }
          if (attempt == 1 && !keep && rc != ResultCode.TIMEOUT) {
            log.debug("Sorted page of {} failed on a stale connection ({}); trying a new one", settings.id(), e.getMessage());
            continue;
          }
          if (rc == ResultCode.OPERATIONS_ERROR || rc == ResultCode.PROTOCOL_ERROR || rc == ResultCode.OTHER) {
            // Refused twice, on a new connection too, with a code that says nothing of why: some
            // directories answer a sort or a window they can't serve this way. The portal sorts this
            // search for a minute; before, every page view failed and gave up two connections
            // (P2-ENT-13). A directory that is really failing fails the plain search as well.
            refuseSort(refusal, rc + ": " + e.getMessage(), BUSY_REFUSAL_NANOS);
            return null;
          }
          if (!refusedView(rc)) throw wrap(e);
          // The attribute has no ordering rule (OpenLDAP's core schema gives none to cn, sn, uid,
          // mail, title...): no search will sort on it.
          refuseSort(rc == ResultCode.INAPPROPRIATE_MATCHING ? attributeKey : refusal, rc + ": " + e.getMessage(), SUPPORT_TTL_NANOS);
          return null;
        } finally {
          if (keep) pool().releaseConnection(connection);
          else pool().releaseDefunctConnection(connection);
        }
      }
      int total = Math.max(0, view.getContentCount());
      int position = view.getTargetPosition();
      if (!result.getSearchEntries().isEmpty() && (total == 0 || position <= 0)) {
        // Entries without a usable count or position: their place in the list is unknown.
        refuseSort(refusal, "count " + view.getContentCount() + ", position " + position, SUPPORT_TTL_NANOS);
        return null;
      }
      List<DirectoryEntry> entries = new ArrayList<>();
      for (SearchResultEntry e : result.getSearchEntries()) {
        // A directory asked for a window past the end may answer with the last entries instead.
        if (position > from && position <= total && entries.size() < count) entries.add(toEntry(e));
        position++;
      }
      return new SortedPage(entries, total);
    });
  }

  /**
   * Whether a sorted window failed because of the request (the controls, the attribute, a limit of
   * the directory, its access rules) rather than the directory or the base: worth sorting otherwise.
   */
  private static boolean refusedView(ResultCode rc) {
    if (!ResultCode.isConnectionUsable(rc)) return false;
    return rc != ResultCode.TIMEOUT && rc != ResultCode.TIME_LIMIT_EXCEEDED && rc != ResultCode.NO_SUCH_OBJECT
        && rc != ResultCode.INVALID_CREDENTIALS && rc != ResultCode.UNAVAILABLE && rc != ResultCode.CANCELED;
  }

  private volatile long lastRefusalLogged = System.nanoTime() - TimeUnit.MINUTES.toNanos(2);

  /** How long a busy refusal is remembered: the lists the directory held may be let go soon. */
  private static final long BUSY_REFUSAL_NANOS = TimeUnit.MINUTES.toNanos(1);

  private void refuseSort(String key, String why, long forNanos) {
    long now = System.nanoTime();
    long minutes = Math.max(1, TimeUnit.NANOSECONDS.toMinutes(forNanos));
    // At most one line a minute at INFO: every search text is a search of its own.
    if (now - lastRefusalLogged > TimeUnit.MINUTES.toNanos(1)) {
      lastRefusalLogged = now;
      log.info("Directory {} refused a sorted page ({}); the portal sorts such searches itself for {} minute{}", settings.id(), why,
          minutes, minutes == 1 ? "" : "s");
    } else {
      log.debug("Directory {} refused a sorted page ({})", settings.id(), why);
    }
    synchronized (refusedSorts) {
      if (refusedSorts.size() >= MAX_REFUSED_SORTS) refusedSorts.clear();
      refusedSorts.put(key, now + forNanos);
    }
  }

  /** Change the entry's RDN (keeping its parent). Returns the new DN. */
  public String rename(String dn, RDN newRdn) {
    return timed("rename", () -> {
      try {
        DN parent = Dns.parse(dn).getParent();
        String renamed = parent == null || parent.isNullDN() ? newRdn.toString() : new DN(newRdn, parent).toString();
        write("rename", dn, c -> c.modifyDN(dn, newRdn.toString(), true), () -> {
          // Renamed to another spelling of the same name ("Ann  Lee" to "Ann Lee"): both names find
          // the entry whether it was renamed or not, so only the spelling it is stored under tells.
          if (Dns.equal(dn, renamed)) return storedAs(renamed, newRdn);
          Applied under = present(renamed);
          if (under != Applied.YES) return under;
          return not(present(dn));
        });
        return renamed;
      } catch (LDAPException e) {
        throw wrap(e);
      }
    });
  }

  public void delete(String dn) {
    timed("delete", () -> {
      try {
        write("delete", dn, c -> c.delete(dn), () -> not(present(dn)));
      } catch (LDAPException e) {
        throw wrap(e);
      }
    });
  }

  /** Verify a password with a simple bind on a dedicated connection. */
  public boolean authenticate(String dn, String password) {
    return timed("bind", () -> {
      // Never allow empty passwords: servers treat them as unauthenticated (anonymous) binds.
      if (dn == null || dn.isBlank() || password == null || password.isEmpty()) return false;
      try (LDAPConnection connection = serverSet.getConnection()) {
        noteServer(connection);
        if (startTlsContext != null) {
          ExtendedResult r = connection.processExtendedOperation(new StartTLSExtendedRequest(startTlsContext));
          if (r.getResultCode() != ResultCode.SUCCESS) throw new LDAPException(r);
        }
        connection.bind(dn, password);
        return true;
      } catch (LDAPException e) {
        if (e.getResultCode() == ResultCode.INVALID_CREDENTIALS || e.getResultCode() == ResultCode.NO_SUCH_OBJECT) return false;
        if (bindFault(e.getResultCode())) throw unavailable(e);
        throw wrap(e);
      }
    });
  }

  /**
   * A bind that failed because the directory, or the exchange with it, did: not an answer about
   * the account or its password. The result codes a server gives for its own trouble
   * (operationsError, protocolError, a limit it ran into, busy, unavailable, other) and every code
   * the LDAP library makes up itself when no usable answer came (connection lost, could not
   * decode, out of memory). Sign-in must not count these as wrong passwords: a directory in
   * trouble would otherwise lock its users out of the portal.
   */
  static boolean bindFault(ResultCode rc) {
    if (rc.isClientSideResultCode()) return true;
    return switch (rc.intValue()) {
      case 1, 2, 3, 4, 11, 51, 52, 54, 80 -> true;
      default -> false;
    };
  }

  /** Read the subschema subentry advertised by the root DSE. */
  public SchemaSnapshot readSchema() {
    return timed("schema", () -> {
      try {
        LDAPConnectionPool p = pool();
        String subschemaDn = p.getRootDSE() == null ? null : p.getRootDSE().getAttributeValue("subschemaSubentry");
        Schema schema = p.getSchema();
        if (schema == null) throw new DirectoryException(DirectoryException.Code.OTHER, "The directory does not publish a schema");
        return SchemaMapper.toSnapshot(schema, subschemaDn != null ? subschemaDn : schema.getSchemaEntry().getDN());
      } catch (LDAPException e) {
        throw wrap(e);
      }
    });
  }

  public void ping() {
    timed("ping", () -> {
      try {
        pool().getRootDSE();
      } catch (LDAPException e) {
        throw wrap(e);
      }
    });
  }

  /**
   * The bytes a binary attribute's values encode (base64, as {@link #toEntry} returns them;
   * whitespace is ignored).
   *
   * @throws IllegalArgumentException when a value is not base64
   */
  public static byte[][] decode(String attribute, List<String> values) {
    byte[][] out = new byte[values.size()][];
    for (int i = 0; i < out.length; i++) out[i] = decodeValue(attribute, values.get(i));
    return out;
  }

  /** One value of a binary attribute: its bytes. @throws IllegalArgumentException when it is not base64 */
  public static byte[] decodeValue(String attribute, String value) {
    try {
      return Base64.getDecoder().decode(value.replaceAll("\\s+", ""));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(attribute + " values are binary and must be base64-encoded", e);
    }
  }

  /**
   * A change of {@code values} as entries are read ({@link #toEntry}): for a binary attribute the
   * bytes its base64 values encode, otherwise the text. The way to build a change from values read
   * or typed, for {@link #modify} and {@link #modifyValues}.
   *
   * @throws IllegalArgumentException when a binary attribute's value is not base64
   */
  public static Modification modification(ModificationType type, String attribute, List<String> values) {
    return isBinary(attribute) ? new Modification(type, attribute, decode(attribute, values))
        : new Modification(type, attribute, values.toArray(String[]::new));
  }

  /** Attributes whose values are binary (returned base64-encoded). */
  public static boolean isBinary(String attribute) {
    String a = attribute.toLowerCase(Locale.ROOT);
    int semi = a.indexOf(';');
    return BINARY_ATTRIBUTES.contains(a) || (semi > 0 && BINARY_ATTRIBUTES.contains(a.substring(0, semi)));
  }

  static DirectoryEntry toEntry(Entry entry) {
    Map<String, List<String>> attributes = new LinkedHashMap<>();
    for (Attribute a : entry.getAttributes()) {
      String name = a.getName().toLowerCase(Locale.ROOT);
      List<String> values = attributes.computeIfAbsent(name, k -> new ArrayList<>());
      if (isBinary(name)) {
        for (byte[] b : a.getValueByteArrays()) values.add(Base64.getEncoder().encodeToString(b));
      } else {
        values.addAll(List.of(a.getValues()));
      }
    }
    return new DirectoryEntry(entry.getDN(), attributes);
  }

  @Override
  public void close() {
    if (pool != null) {
      pool.close();
      log.debug("Closed the LDAP connection pool of directory {}", settings.id());
    }
  }
}
