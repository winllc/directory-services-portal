package com.winllc.dsp.audit;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.config.RequestClient;
import com.winllc.dsp.license.Licensing;
import com.winllc.dsp.model.SessionUser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.json.JsonMapper;

/**
 * Records who did what through the portal, in the shared {@code ens-audit/1} format.
 *
 * <p>The directory's own logs only ever see the portal's service account, so this is the one
 * place that says which person made a change. Each event is:
 *
 * <ul>
 *   <li>appended to the {@link AuditStore} (monthly JSONL files under {@code <data dir>/audit}) and
 *       synced to disk, hash-chained, in the request that caused it. A security action whose event
 *       can't be stored fails ({@link AuditUnavailableException}, 503); system events only log;
 *   <li>then written as one raw JSON line to the {@code ens.audit} logger (stdout and the optional
 *       rolling file, see {@link AuditOutputs});
 *   <li>delivered in the background to Splunk HEC and syslog when configured ({@link AuditDelivery}).
 * </ul>
 *
 * <p>Every stored event counts in {@code ens_audit_events_total{category,outcome}}, and every
 * {@code auth.login} also in {@code ens_auth_attempts_total{method,outcome}}.
 */
@Component
public class AuditLog {
  private static final Logger log = LoggerFactory.getLogger(AuditLog.class);
  /** Dedicated logger (own appenders, additivity off) so log shippers can route audit events on their own. */
  public static final String LOGGER = "ens.audit";
  private static final Logger auditLogger = LoggerFactory.getLogger(LOGGER);
  static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
  private static final String REQUEST_ID = AuditLog.class.getName() + ".requestId";
  /** Request attribute: the integration API token a request was made with ({@link ApiClient}). */
  public static final String API_CLIENT = AuditLog.class.getName() + ".apiClient";

  /** The API token behind a request, recorded as {@code details.apiClientId} and {@code apiClientName}. */
  public record ApiClient(String id, String name) {}

  /**
   * Where a request came from (its address and user agent, request id, session hash and API
   * client), for events recorded on its behalf on another thread: the per-entry events of an import
   * job carried none of them (INF-07).
   */
  public record Origin(AuditEvent.Source source, String requestId, String session, ApiClient apiClient) {}

  private static final ThreadLocal<Origin> ORIGIN = new ThreadLocal<>();

  /** The current request's origin; on another thread, the one it was given; otherwise null. */
  public static Origin origin() {
    HttpServletRequest request = currentRequest();
    if (request == null) return ORIGIN.get();
    return new Origin(new AuditEvent.Source(RequestClient.address(request), AuditDetails.truncate(request.getHeader("User-Agent"))), requestId(request),
        sessionHash(request), request.getAttribute(API_CLIENT) instanceof ApiClient c ? c : null);
  }

  /**
   * {@code work}, run with the origin of the request that calls this method, so that the events
   * it records name that request (as if recorded during it). Outside a request, {@code work} itself.
   */
  public static <T> Supplier<T> carryOrigin(Supplier<T> work) {
    Origin origin = origin();
    if (origin == null) return work;
    return () -> {
      Origin before = ORIGIN.get();
      ORIGIN.set(origin);
      try {
        return work.get();
      } finally {
        if (before == null) ORIGIN.remove();
        else ORIGIN.set(before);
      }
    };
  }

  private final JsonMapper mapper;
  private final AuditStore store;
  private final FileAuditStore files;
  private final AuditMigration migration;
  /** The shared store, with the database; else null. */
  private final JdbcAuditStore shared;
  /** False until the original audit files are converted and the files copied into the database (see {@link #prepare}). */
  private volatile boolean prepared;
  /** What {@link #prepare} is doing, for the health details. */
  private volatile String preparing;
  private final ObjectProvider<Licensing> licensing;
  private final ObjectProvider<MeterRegistry> meters;
  /** Writes stored events to stdout and the rolling file, in seq order, off the store's writer (AUD-09). */
  private final AuditEmitter outputs;
  private final String version;
  private final String host;
  private volatile String installationId;

  public AuditLog(JsonMapper mapper, PortalProperties props, ObjectProvider<BuildProperties> build, ObjectProvider<Licensing> licensing,
      ObjectProvider<MeterRegistry> meters, Cluster cluster) {
    this.mapper = mapper;
    this.licensing = licensing;
    this.meters = meters;
    this.outputs = new AuditEmitter(AuditLog::emit, this::countDropped);
    BuildProperties b = build.getIfAvailable();
    this.version = b != null && b.getVersion() != null ? b.getVersion() : "dev";
    this.host = hostname();
    String configured = props.getAudit().getDir();
    Path dir = configured == null || configured.isBlank() ? Path.of(props.getDataDir()).resolve("audit") : Path.of(configured);
    this.files = new FileAuditStore(dir);
    this.migration = new AuditMigration(mapper, this);
    boolean legacy = migration.pending(files);
    if (cluster.shared()) {
      // Replicas share one chain in the database; the files of a single-instance past are copied in once.
      this.shared = new JdbcAuditStore(cluster, dir);
      this.store = shared;
      // A conflict with what the database holds stops the start here, as before; with original
      // files still to convert, it is known only once they are (then prepare() stops it).
      this.prepared = !legacy && !shared.importPending(files);
    } else {
      this.shared = null;
      this.store = files;
      this.prepared = !legacy;
    }
    if (prepared) {
      logStore();
    } else {
      preparing = legacy ? CONVERTING : IMPORTING;
      log.info("Audit store not ready yet: {} at startup", preparing.toLowerCase(java.util.Locale.ROOT));
    }
  }

  private static final String CONVERTING = "Converting the original audit files";
  private static final String IMPORTING = "Importing this instance's audit events into the shared database";

  private void logStore() {
    if (shared != null) {
      log.info("Audit store in the shared database; chain head seq {}", store.headSeq());
    } else {
      log.info("Audit store at {}; chain head seq {}", store.dir(), store.headSeq());
    }
  }

  /**
   * Converts the original audit files and copies this instance's files into the shared database,
   * when there is any of that to do: at startup, once the server answers its liveness probe
   * ({@link AuditPreparation}). Both can take long with years of events, and used to run while the
   * application context was created, where a long run outlasted the startup probe: the pod was
   * killed and the work started over, for ever (AUD-13). Meanwhile the server is not ready (the
   * readiness check fails) and no event is stored here: they would come before the older ones.
   *
   * @throws IllegalStateException when this instance's audit files can't be imported (see {@link
   *     JdbcAuditStore#importFrom}): the start fails, as it did before
   */
  public synchronized void prepare() {
    if (prepared) return;
    if (migration.pending(files)) {
      preparing = CONVERTING;
      migration.run(files);
    }
    if (shared != null) {
      preparing = IMPORTING;
      shared.importFrom(files);
    }
    prepared = true;
    preparing = null;
    logStore();
  }

  /** Why audit events can't be stored now (the readiness check's details); null when they can. */
  public String unavailable() {
    if (!prepared) {
      String progress = shared == null ? null : shared.importProgress();
      return (preparing != null ? preparing : "Preparing the audit trail") + (progress != null ? " (" + progress + " events)" : "")
          + "; events are stored once this is done";
    }
    if (store.writable()) return null;
    if (shared != null && shared.importUnderWay()) {
      return "Another instance is importing its audit events into the shared database; events are stored once it is done";
    }
    return "The audit store is not writable or its disk is full";
  }

  public AuditStore store() {
    return store;
  }

  public String product() {
    return Licensing.PRODUCT;
  }

  public String version() {
    return version;
  }

  public String host() {
    return host;
  }

  /** From the license manager; null until it can be read. */
  public String installationId() {
    String id = installationId;
    if (id != null) return id;
    try {
      Licensing l = licensing.getIfAvailable();
      if (l != null) installationId = id = l.manager().installationId();
    } catch (RuntimeException e) {
      // The state directory isn't usable yet; recorded as null.
    }
    return id;
  }

  /** The pod's (or machine's) name, as recorded in each event's {@code host}. */
  static String hostname() {
    String env = System.getenv("HOSTNAME");
    if (env != null && !env.isBlank()) return env;
    try {
      return InetAddress.getLocalHost().getHostName();
    } catch (IOException | RuntimeException e) {
      return "unknown";
    }
  }

  static String now() {
    return TIME.format(Instant.now());
  }

  /**
   * Fails with {@link AuditUnavailableException} when events can't be stored now. Called before a
   * security action that can't be undone, so it isn't performed unaudited.
   */
  public void requireWritable() {
    if (!prepared) throw new AuditUnavailableException(unavailable());
    if (!store.writable()) throw new AuditUnavailableException("The audit log at " + store.dir() + " is not writable");
  }

  // ---------------------------------------------------------------------------
  // Recording
  // ---------------------------------------------------------------------------

  /** Start an event; finish it with {@link Draft#success()}, {@link Draft#denied} or {@link Draft#failed}. */
  public Draft event(String action) {
    return new Draft(action);
  }

  public final class Draft {
    private final String action;
    private String category;
    private String severity;
    private String reason;
    private SessionUser user;
    private AuditEvent.Actor actor;
    private String anonymousId;
    private AuditEvent.Target target;
    private AuditEvent.Source source;
    private boolean sourceSet;
    private String time;
    private String id;
    private final Map<String, Object> details = new LinkedHashMap<>();
    private AuditStore.Stored finished;
    private boolean done;
    private Runnable alongside;
    private boolean apart;

    private Draft(String action) {
      this.action = action;
    }

    /**
     * An event that is not about the request its thread is serving (a summary of earlier
     * requests): it takes no request id, session, API client, source or user from that request.
     */
    public Draft apartFromTheRequest() {
      this.apart = true;
      return this;
    }

    /** The acting user. Defaults to the user signed in on the current request. */
    public Draft by(SessionUser user) {
      this.user = user;
      this.actor = null;
      return this;
    }

    /** An explicit actor (a service, the system). */
    public Draft actor(AuditEvent.Actor actor) {
      this.actor = actor;
      return this;
    }

    /** Not signed in; {@code attemptedId} is the user name tried (a failed sign-in), if any. */
    public Draft anonymous(String attemptedId) {
      this.anonymousId = attemptedId == null ? null : AuditDetails.truncate(attemptedId.length() > 128 ? attemptedId.substring(0, 128) : attemptedId);
      this.actor = new AuditEvent.Actor("anonymous", this.anonymousId, null, List.of());
      return this;
    }

    public Draft system() {
      this.actor = AuditEvent.Actor.SYSTEM;
      return this;
    }

    public Draft target(String type, String id, String name) {
      this.target = new AuditEvent.Target(type, AuditDetails.truncate(id), AuditDetails.truncate(name));
      return this;
    }

    public Draft source(String ip, String userAgent) {
      this.source = ip == null && userAgent == null ? null : new AuditEvent.Source(ip, AuditDetails.truncate(userAgent));
      this.sourceSet = true;
      return this;
    }

    public Draft category(String category) {
      this.category = category;
      return this;
    }

    public Draft severity(String severity) {
      this.severity = severity;
      return this;
    }

    /** The reason, for an outcome that has one without failing (e.g. why a session ended). */
    public Draft reason(String reason) {
      this.reason = reason;
      return this;
    }

    /** Keeps an original time and id (history migration). */
    Draft at(String time, String id) {
      this.time = time;
      this.id = id;
      return this;
    }

    public Draft definition(String definitionId) {
      return detail("definitionId", definitionId);
    }

    /** The LDAP directory acted on (its id), in {@code details.directory}. */
    public Draft directory(String directoryId) {
      return detail("directory", directoryId);
    }

    public Draft changes(Collection<AuditEvent.Change> changes) {
      changes.forEach(c -> AuditDetails.putChange(details, c));
      return this;
    }

    /**
     * Runs {@code write} with the event's storage: inside its database transaction with the shared
     * database (so what it writes there commits or rolls back with the event), else just after the
     * event is written. Not run when the event can't be stored. It must not throw.
     */
    public Draft alongside(Runnable write) {
      this.alongside = write;
      return this;
    }

    public Draft detail(String key, Object value) {
      if (value != null) AuditDetails.put(details, key, value);
      return this;
    }

    public AuditStore.Stored success() {
      return finish(AuditEvent.SUCCESS, null);
    }

    public AuditStore.Stored denied(String reason) {
      return finish(AuditEvent.DENIED, reason);
    }

    public AuditStore.Stored failed(String reason) {
      return finish(AuditEvent.FAILURE, reason);
    }

    /** An event is recorded once; a later outcome for the same draft is ignored. */
    private AuditStore.Stored finish(String outcome, String reason) {
      if (done) return finished;
      done = true;
      finished = record(build(outcome, reason != null ? reason : this.reason), alongside);
      return finished;
    }

    AuditEvent build(String outcome, String reason) {
      String cat = category != null ? category : AuditCatalog.category(action);
      String sev = severity != null ? severity : AuditCatalog.severity(cat, action, outcome);
      HttpServletRequest request = apart ? null : currentRequest();
      // On a thread working for a request (a job), that request's origin.
      Origin carried = request == null && !apart ? ORIGIN.get() : null;
      AuditEvent.Actor who = actor;
      Map<String, Object> d = new LinkedHashMap<>();
      if (who == null) {
        SessionUser u = user != null ? user : apart ? null : currentUser();
        if (u != null) {
          who = new AuditEvent.Actor("user", u.username(), u.displayName(), u.isAdmin() ? List.of("ADMIN", "USER") : List.of("USER"));
          d.put("actorDn", AuditDetails.truncate(u.dn()));
          // The user's directory: with several, the DN alone doesn't say whose.
          if (u.directory() != null) d.put("actorDirectory", u.directory());
          d.put("authMethod", u.authMethod());
        } else {
          who = request != null || carried != null ? new AuditEvent.Actor("anonymous", null, null, List.of()) : AuditEvent.Actor.SYSTEM;
        }
      }
      ApiClient client = request != null ? (request.getAttribute(API_CLIENT) instanceof ApiClient c ? c : null)
          : carried != null ? carried.apiClient() : null;
      if (client != null) {
        d.put("apiClientId", client.id());
        d.put("apiClientName", AuditDetails.truncate(client.name()));
      }
      d.putAll(details);
      AuditEvent.Source src = sourceSet ? source
          : request != null ? new AuditEvent.Source(RequestClient.address(request), AuditDetails.truncate(request.getHeader("User-Agent")))
          : carried != null ? carried.source() : null;
      String requestId = request != null ? requestId(request) : carried != null ? carried.requestId() : null;
      String session = request != null ? sessionHash(request) : carried != null ? carried.session() : null;
      return new AuditEvent(id != null ? id : UUID.randomUUID().toString(), 0, time != null ? time : now(), product(), version, host,
          installationId(), cat, action, outcome, sev, who, src, target, AuditDetails.truncate(reason), d,
          requestId, session, null, null);
    }
  }

  /**
   * Stores one event and writes it to the outputs. Returns null when it could not be stored and
   * the action may go on regardless (system events, denials); otherwise throws.
   */
  AuditStore.Stored record(AuditEvent event) {
    return record(event, null);
  }

  private AuditStore.Stored record(AuditEvent event, Runnable alongside) {
    boolean required = AuditCatalog.mustBeRecorded(event.category(), event.action());
    try {
      if (!prepared) throw new IOException(unavailable());
      AuditStore.Stored stored = store.append(event, alongside, s -> outputs.submit(s.line()));
      count(event);
      return stored;
    } catch (IOException e) {
      log.error("Could not store audit event {} ({}) in {}: {}", event.id(), event.action(), store.dir(), e.getMessage());
      if (required) throw new AuditUnavailableException("The audit log could not be written: " + e.getMessage());
      return null;
    }
  }

  private void count(AuditEvent event) {
    MeterRegistry registry = meters.getIfAvailable();
    if (registry == null) return;
    try {
      Counter.builder("ens.audit.events").description("Audit events stored")
          .tag("category", event.category()).tag("outcome", event.outcome()).register(registry).increment();
      if ("auth.login".equals(event.action())) {
        Object method = event.details() == null ? null : event.details().get("method");
        Counter.builder("ens.auth.attempts").description("Sign-in attempts")
            .tag("method", method == null ? "unknown" : method.toString()).tag("outcome", event.outcome()).register(registry).increment();
      }
    } catch (RuntimeException e) {
      log.debug("Could not count audit event {}: {}", event.action(), e.getMessage());
    }
  }

  /**
   * Waits until the events stored so far are written to the outputs (stdout, {@code ENS_AUDIT_FILE}),
   * which happens on a thread of their own; false when {@code timeout} passes first.
   */
  public boolean flushOutputs(java.time.Duration timeout) {
    return outputs.flush(timeout);
  }

  /** On shutdown: what is queued for the outputs is written, and the store's open file synced and closed. */
  @jakarta.annotation.PreDestroy
  void close() {
    if (!outputs.flush(java.time.Duration.ofSeconds(5))) {
      log.warn("Not every audit event was written to the outputs before shutdown; they are all stored");
    }
    // The output thread ends here; an event audited later in the shutdown is written by its caller.
    outputs.close(java.time.Duration.ofSeconds(1));
    files.close();
  }

  /** The queue in front of stdout and {@code ENS_AUDIT_FILE} on this server: lines dropped since it started, lines waiting. */
  public record OutputQueue(long dropped, int queued, java.time.Instant lastDropAt) {}

  public OutputQueue outputQueue() {
    return new OutputQueue(outputs.dropped(), outputs.queued(), outputs.lastDropAt());
  }

  private void countDropped() {
    MeterRegistry registry = meters.getIfAvailable();
    if (registry != null) {
      Counter.builder("ens.audit.output.dropped").description("Audit events not written to stdout or ENS_AUDIT_FILE because they were blocked")
          .register(registry).increment();
    }
  }

  private static void emit(String line) {
    try {
      auditLogger.info(line);
    } catch (RuntimeException e) {
      log.error("Could not write an audit event to the {} logger: {}", LOGGER, e.getMessage());
    }
  }

  private static SessionUser currentUser() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    return auth != null && auth.getPrincipal() instanceof SessionUser u ? u : null;
  }

  static HttpServletRequest currentRequest() {
    RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
    return attrs instanceof ServletRequestAttributes sra ? sra.getRequest() : null;
  }

  /** One id per request, shared by every event it records. */
  static String requestId(HttpServletRequest request) {
    Object id = request.getAttribute(REQUEST_ID);
    if (id == null) {
      id = UUID.randomUUID().toString();
      request.setAttribute(REQUEST_ID, id);
    }
    return id.toString();
  }

  /** The first 16 hex digits of sha256(session id): correlates events without revealing the session. */
  static String sessionHash(HttpServletRequest request) {
    try {
      HttpSession session = request.getSession(false);
      return session == null ? null : AuditJson.sha256Hex(session.getId()).substring(0, 16);
    } catch (IllegalStateException e) {
      return null;
    }
  }

  // ---------------------------------------------------------------------------
  // Diffs of portal configuration objects
  // ---------------------------------------------------------------------------

  /**
   * Top-level properties that differ between two versions of a configuration object (a form, a
   * definition, a grant). Either side may be null for a create or a delete. Scalars are recorded
   * as text, anything else as compact JSON, truncated.
   */
  public List<AuditEvent.Change> diff(Object before, Object after, Set<String> ignore) {
    Map<String, Object> b = before == null ? Map.of() : asMap(before);
    Map<String, Object> a = after == null ? Map.of() : asMap(after);
    Set<String> keys = new LinkedHashSet<>(b.keySet());
    keys.addAll(a.keySet());
    List<AuditEvent.Change> out = new ArrayList<>();
    for (String k : keys) {
      if (ignore.contains(k) || Objects.equals(b.get(k), a.get(k))) continue;
      out.add(new AuditEvent.Change(k, render(b.get(k)), render(a.get(k))));
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> asMap(Object value) {
    return mapper.convertValue(value, LinkedHashMap.class);
  }

  private List<String> render(Object value) {
    if (value == null) return List.of();
    String s = value instanceof String || value instanceof Number || value instanceof Boolean
        ? String.valueOf(value)
        : mapper.writeValueAsString(value);
    return List.of(AuditDetails.truncate(s));
  }
}
