package com.winllc.dsp.sso;

import com.winllc.dsp.audit.AuditJson;
import com.winllc.dsp.cluster.Cluster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Single sign-on state that must outlive one request: sign-in requests in flight (each used once,
 * for a few minutes) and the SAML assertion ids already accepted, so a captured response can't be
 * replayed. In memory alone; with the shared database in {@code dsp_sso_request} and
 * {@code dsp_saml_assertion}, so the provider's answer may reach any replica.
 */
@Component
public class SsoStateStore {
  /**
   * Only what sign-in requests are made of may be read back (SEC-13): the OAuth 2 / OpenID Connect
   * and SAML requests Spring Security keeps, the strings, boxed values and collections inside
   * them. Anything else in a row (a gadget chain written by someone with access to the table) is
   * refused before it is built, and the request reads as absent.
   */
  static final ObjectInputFilter CLASSES = ObjectInputFilter.Config.createFilter(String.join(";",
      "maxdepth=20", "maxrefs=10000", "maxbytes=262144", "maxarray=10000",
      "com.winllc.dsp.sso.SsoRequests$Pending",
      "org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest",
      "org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponseType",
      "org.springframework.security.oauth2.core.AuthorizationGrantType",
      "org.springframework.security.saml2.provider.service.authentication.AbstractSaml2AuthenticationRequest",
      "org.springframework.security.saml2.provider.service.authentication.Saml2RedirectAuthenticationRequest",
      "org.springframework.security.saml2.provider.service.authentication.Saml2PostAuthenticationRequest",
      "java.lang.String", "java.lang.Boolean", "java.lang.Integer", "java.lang.Long", "java.lang.Number",
      "java.util.HashMap", "java.util.LinkedHashMap", "java.util.HashSet", "java.util.LinkedHashSet", "java.util.ArrayList",
      "java.util.Collections$Unmodifiable*", "java.util.Collections$Empty*", "java.util.ImmutableCollections$*", "java.util.CollSer",
      "java.util.Map$Entry", "java.lang.Object",
      "!*"));

  private record Entry(Object value, Instant expires, String owner) {}

  private final JdbcTemplate jdbc;
  /** Requests in memory, oldest first; guarded by {@code this}. */
  private final LinkedHashMap<String, Entry> requests = new LinkedHashMap<>();
  /** The keys of each client's requests in memory, oldest first; guarded by {@code this}. */
  private final Map<String, LinkedHashSet<String>> byOwner = new HashMap<>();
  private final Map<String, Instant> assertions = new ConcurrentHashMap<>();
  private final int maxPending;

  @org.springframework.beans.factory.annotation.Autowired
  public SsoStateStore(Cluster cluster, SsoProperties props) {
    this(cluster.shared() ? cluster.jdbc() : null, props.getMaxPendingRequests());
  }

  SsoStateStore(JdbcTemplate jdbc, int maxPending) {
    this.jdbc = jdbc;
    this.maxPending = Math.max(1, maxPending);
  }

  /**
   * Keeps {@code value} under {@code handle} (stored by its SHA-256) for {@code ttl}, as a request
   * of {@code owner} (the client: {@code SignInLimiter.clientKey} of its address). At most
   * {@code SSO_MAX_PENDING_REQUESTS} are kept, in memory or in the shared database: when full,
   * expired ones are dropped first, then the oldest request of the client holding the most. A new
   * sign-on is never refused for room, so anonymous starts from one client can't lock everyone
   * else out of single sign-on: they displace that client's own requests. (Behind a proxy that
   * hides client addresses every request has one owner, and the oldest goes.)
   */
  public void put(String handle, String owner, Serializable value, Duration ttl) {
    String key = AuditJson.sha256Hex(handle);
    String who = owner == null ? "" : owner.length() > 100 ? owner.substring(0, 100) : owner;
    Instant expires = Instant.now().plus(ttl);
    if (jdbc != null) {
      jdbc.update("INSERT INTO dsp_sso_request (id, payload, expires_at, owner_key) VALUES (?, ?, ?, ?)", key, serialize(value),
          Timestamp.from(expires), who);
      trimShared();
      return;
    }
    synchronized (this) {
      if (requests.size() >= maxPending) dropExpired(Instant.now());
      while (requests.size() >= maxPending) evictFromLargestOwner();
      requests.put(key, new Entry(value, expires, who));
      byOwner.computeIfAbsent(who, k -> new LinkedHashSet<>()).add(key);
    }
  }

  /**
   * Over the cap in the shared database: expired requests go, then the oldest of the client holding
   * the most. Replicas trimming at once may drop a few more of that client's than needed.
   */
  private void trimShared() {
    Long live = jdbc.queryForObject("SELECT count(*) FROM dsp_sso_request WHERE expires_at > now()", Long.class);
    if (live == null || live <= maxPending) return;
    jdbc.update("DELETE FROM dsp_sso_request WHERE expires_at <= now()");
    jdbc.update("DELETE FROM dsp_sso_request WHERE id IN (SELECT id FROM dsp_sso_request WHERE owner_key = ("
        + "SELECT owner_key FROM dsp_sso_request GROUP BY owner_key ORDER BY count(*) DESC, min(expires_at) LIMIT 1)"
        + " ORDER BY expires_at LIMIT ?)", live - maxPending);
  }

  /** Drops the oldest request of the client with the most in memory (the oldest such client on a tie). */
  private void evictFromLargestOwner() {
    String largest = null;
    int most = 0;
    for (Map.Entry<String, LinkedHashSet<String>> e : byOwner.entrySet()) {
      int n = e.getValue().size();
      if (n > most || (n == most && largest != null && older(e.getValue(), byOwner.get(largest)))) {
        largest = e.getKey();
        most = n;
      }
    }
    if (largest == null) {
      // Nothing indexed by owner (cannot happen): drop the oldest of all.
      remove(requests.keySet().iterator().next());
      return;
    }
    remove(byOwner.get(largest).iterator().next());
  }

  private boolean older(LinkedHashSet<String> a, LinkedHashSet<String> b) {
    Entry x = requests.get(a.iterator().next());
    Entry y = requests.get(b.iterator().next());
    return x != null && y != null && x.expires().isBefore(y.expires());
  }

  /** Requests are kept oldest first, nearly always in order of expiry: stops at the first live one. */
  private void dropExpired(Instant now) {
    Iterator<Map.Entry<String, Entry>> it = requests.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<String, Entry> e = it.next();
      if (!e.getValue().expires().isBefore(now)) break;
      it.remove();
      forget(e.getKey(), e.getValue().owner());
    }
  }

  private Entry remove(String key) {
    Entry e = requests.remove(key);
    if (e != null) forget(key, e.owner());
    return e;
  }

  private void forget(String key, String owner) {
    LinkedHashSet<String> keys = byOwner.get(owner);
    if (keys == null) return;
    keys.remove(key);
    if (keys.isEmpty()) byOwner.remove(owner);
  }

  /** Sign-in requests kept in memory (for tests and metrics). */
  synchronized int pendingInMemory() {
    return requests.size();
  }

  /** The value under {@code handle}, or null (unknown or expired). */
  public Object peek(String handle) {
    if (handle == null) return null;
    String key = AuditJson.sha256Hex(handle);
    if (jdbc != null) {
      List<byte[]> rows = jdbc.query("SELECT payload FROM dsp_sso_request WHERE id = ? AND expires_at > now()", (rs, i) -> rs.getBytes(1), key);
      return rows.isEmpty() ? null : deserialize(rows.get(0));
    }
    synchronized (this) {
      Entry e = requests.get(key);
      return e == null || e.expires().isBefore(Instant.now()) ? null : e.value();
    }
  }

  /** Removes and returns the value under {@code handle}: whoever takes it first gets it, once. */
  public Object take(String handle) {
    if (handle == null) return null;
    String key = AuditJson.sha256Hex(handle);
    if (jdbc != null) {
      List<byte[]> rows = jdbc.query("DELETE FROM dsp_sso_request WHERE id = ? RETURNING payload, expires_at > now()",
          (rs, i) -> rs.getBoolean(2) ? rs.getBytes(1) : null, key);
      return rows.isEmpty() || rows.get(0) == null ? null : deserialize(rows.get(0));
    }
    Entry e;
    synchronized (this) {
      e = remove(key);
    }
    return e == null || e.expires().isBefore(Instant.now()) ? null : e.value();
  }

  /**
   * Records an assertion id as used until {@code expires}; false when it was used before (a
   * replay).
   */
  public boolean firstUse(String assertionId, Instant expires) {
    if (jdbc != null) {
      return jdbc.update("INSERT INTO dsp_saml_assertion (id, expires_at) VALUES (?, ?) ON CONFLICT (id) DO NOTHING", assertionId,
          Timestamp.from(expires)) == 1;
    }
    return assertions.putIfAbsent(assertionId, expires) == null;
  }

  /** Every minute: expired requests (5 minutes) and assertion ids leave memory or the database promptly. */
  @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
  void sweep() {
    Instant now = Instant.now();
    if (jdbc != null) {
      jdbc.update("DELETE FROM dsp_sso_request WHERE expires_at < now()");
      jdbc.update("DELETE FROM dsp_saml_assertion WHERE expires_at < now()");
      return;
    }
    synchronized (this) {
      // Not dropExpired: a request kept for less time than an older one is not at the front.
      List<String> expired = requests.entrySet().stream().filter(e -> e.getValue().expires().isBefore(now)).map(Map.Entry::getKey).toList();
      expired.forEach(this::remove);
    }
    assertions.values().removeIf(e -> e.isBefore(now));
  }

  static byte[] serialize(Serializable value) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
      out.writeObject(value);
    } catch (IOException e) {
      throw new IllegalStateException("Could not keep the sign-in request: " + e.getMessage(), e);
    }
    return bytes.toByteArray();
  }

  static Object deserialize(byte[] data) {
    try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(data))) {
      in.setObjectInputFilter(CLASSES);
      return in.readObject();
    } catch (IOException | ClassNotFoundException | RuntimeException e) {
      return null;
    }
  }
}
