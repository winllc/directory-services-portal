package com.winllc.dsp.service;

import com.winllc.dsp.util.LogSafe;
import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.audit.AuditJson;
import com.winllc.dsp.audit.AuditUnavailableException;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.SessionAttributes;
import com.winllc.dsp.config.EnsProperties;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.model.SessionUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.stereotype.Service;

/**
 * Session controls (ENS platform baseline): an idle timeout (shorter for administrators), an
 * absolute lifetime, a limit on concurrent sessions per user, and groups and administrator status
 * read again from the directory every {@code GROUP_REFRESH_INTERVAL}.
 *
 * <p>Idle time counts user activity only: requests the web client marks as background polling
 * ({@value #BACKGROUND_HEADER}) keep the container session alive but are not activity, so an open
 * but unattended tab still times out. The container's own timeout (the same idle timeout) ends
 * sessions whose tab was closed. Every expiry is audited as {@code auth.session-expired} with the
 * reason {@code idle}, {@code absolute}, {@code concurrent}, {@code account-removed},
 * {@code account-disabled} or {@code idp-admin-lifetime}.
 *
 * <p>With the shared database, sessions live in {@code spring_session} (Spring Session JDBC): the
 * per-user limit finds a user's sessions there (indexed by the SHA-256 of their DN) on whichever
 * replica they were created, and a scheduled job, run by one replica at a time, records idle
 * timeouts before removing expired sessions.
 */
@Service
public class SessionService implements HttpSessionListener, com.winllc.dsp.cluster.SessionSaved {
  private static final Logger log = LoggerFactory.getLogger(SessionService.class);
  /** Sent by the web client on polling requests, which are not user activity. */
  public static final String BACKGROUND_HEADER = "X-DSP-Background";
  public static final String SIGNED_IN_AT = SessionService.class.getName() + ".signedInAt";
  public static final String LAST_ACTIVITY = SessionService.class.getName() + ".lastActivity";
  public static final String GROUPS_RESOLVED_AT = SessionService.class.getName() + ".groupsResolvedAt";
  /** Set before the portal itself ends a session (sign-out or expiry), so the listener doesn't record it again. */
  static final String ENDED = SessionService.class.getName() + ".ended";
  private static final String KEY = SessionService.class.getName() + ".key";
  private static final String OWNER = SessionService.class.getName() + ".owner";
  /** A request attribute: the shared-index owner whose session limit is checked again once the session is saved. */
  private static final String LIMIT_CHECK = SessionService.class.getName() + ".limitCheck";
  /**
   * Set for a single sign-on whose provider groups grant administrator rights (by the configured
   * mapping): kept when groups are read again from the directory.
   */
  public static final String IDP_ADMIN = SessionService.class.getName() + ".idpAdmin";

  private final EnsProperties ens;
  private final PortalProperties props;
  private final AuthService auth;
  private final AuditLog audit;
  private final SecurityContextRepository contexts;
  private final Cluster cluster;
  /** The shared sessions (null when sessions are the container's, in memory). */
  private final FindByIndexNameSessionRepository<? extends Session> shared;
  /** Signed-in sessions per user, oldest first (container sessions only). */
  private final Map<String, LinkedHashMap<String, HttpSession>> byUser = new ConcurrentHashMap<>();

  private final com.winllc.dsp.sso.SsoProperties sso;

  public SessionService(EnsProperties ens, PortalProperties props, AuthService auth, AuditLog audit, SecurityContextRepository contexts,
      Cluster cluster, ObjectProvider<FindByIndexNameSessionRepository<? extends Session>> shared, com.winllc.dsp.sso.SsoProperties sso) {
    this.sso = sso;
    this.ens = ens;
    this.props = props;
    this.auth = auth;
    this.audit = audit;
    this.contexts = contexts;
    this.cluster = cluster;
    this.shared = shared.getIfAvailable();
  }

  /** A session that is no longer valid, and why. */
  public record Expired(String reason) {
    public String message() {
      return switch (reason) {
        case "idle" -> "Your session timed out after a period of inactivity. Sign in again.";
        case "absolute" -> "Your session has reached its maximum length. Sign in again.";
        case "concurrent" -> "You signed in elsewhere, which ended this session. Sign in again.";
        case "idp-admin-lifetime" -> "Your administrator session has reached its maximum length. Sign in again.";
        default -> "Your session has ended. Sign in again.";
      };
    }
  }

  /**
   * Starts the session of a new sign-in: a new session (no fixation), the security context, then
   * the session controls ({@link #signedIn}). Nothing of the browser's session before it carries
   * over but the notice-and-consent acknowledgement: not another user's rights (administrator
   * rights a sign-on provider asserted), single logout details or anything else kept for them.
   */
  public void establish(SessionUser user, HttpServletRequest request, HttpServletResponse response) {
    SecurityContext context = context(user);
    SecurityContextHolder.setContext(context);
    boolean acknowledged = false;
    HttpSession before = request.getSession(false);
    if (before != null) {
      try {
        acknowledged = Boolean.TRUE.equals(before.getAttribute(ConsentService.ACKNOWLEDGED));
        SessionUser previous = userOf(before);
        before.setAttribute(ENDED, "signed-in-again");
        if (previous != null && !ownerKey(previous).equals(ownerKey(user))) recordExpiry(previous, "replaced-by-sign-in");
        before.invalidate();
      } catch (IllegalStateException e) {
        // Already invalid.
      }
    }
    HttpSession session = request.getSession(true);
    if (acknowledged) session.setAttribute(ConsentService.ACKNOWLEDGED, Boolean.TRUE);
    contexts.saveContext(context, request, response);
    signedIn(request, user);
  }

  /** Called once the session for a new sign-in exists (after its id was changed). */
  public void signedIn(HttpServletRequest request, SessionUser user) {
    HttpSession session = request.getSession(true);
    long now = System.currentTimeMillis();
    session.setAttribute(SIGNED_IN_AT, now);
    session.setAttribute(LAST_ACTIVITY, now);
    session.setAttribute(GROUPS_RESOLVED_AT, now);
    session.setMaxInactiveInterval(seconds(ens.getSession().idleTimeoutFor(user.isAdmin())));
    register(request, session, user);
  }

  /** Before sign-out invalidates the session. */
  public void signingOut(HttpSession session) {
    try {
      session.setAttribute(ENDED, "logout");
    } catch (IllegalStateException e) {
      // Already invalid.
    }
  }

  /**
   * Applies the session controls to a request of a signed-in user: ends the session when it is past
   * its absolute lifetime or idle timeout (or the account is gone, disabled or locked), reads the user's groups again
   * when due, and counts the request as activity unless it is background polling.
   *
   * @return null to carry on, or why the session was ended
   */
  public Expired onRequest(HttpServletRequest request, HttpServletResponse response, HttpSession session, SessionUser user) {
    long now = System.currentTimeMillis();
    Long signedInAt = attribute(session, SIGNED_IN_AT);
    if (signedInAt == null) {
      // A session from before these controls (or signed in some other way): start counting now.
      signedIn(request, user);
      return null;
    }
    Duration absolute = ens.getSession().getAbsoluteTimeout();
    if (absolute != null && !absolute.isZero() && now - signedInAt >= absolute.toMillis()) return expire(session, user, "absolute");
    // Administrator rights from the provider's groups are only re-checked at sign-in: such a
    // session ends after SSO_IDP_ADMIN_SESSION_LIFETIME.
    Duration idpAdmin = sso.getIdpAdminLifetime();
    if (Boolean.TRUE.equals(session.getAttribute(IDP_ADMIN)) && idpAdmin != null && now - signedInAt >= idpAdmin.toMillis()) {
      return expire(session, user, "idp-admin-lifetime");
    }
    Long lastActivity = attribute(session, LAST_ACTIVITY);
    Duration idle = ens.getSession().idleTimeoutFor(user.isAdmin());
    if (lastActivity != null && idle != null && !idle.isZero() && now - lastActivity >= idle.toMillis()) return expire(session, user, "idle");

    Duration refresh = props.getGroupRefreshInterval();
    Long resolvedAt = attribute(session, GROUPS_RESOLVED_AT);
    if (refresh != null && !refresh.isZero() && resolvedAt != null && now - resolvedAt >= refresh.toMillis()) {
      session.setAttribute(GROUPS_RESOLVED_AT, now);
      SessionUser fresh;
      try {
        // As for API tokens: an account the directory now marks disabled or locked ends its sessions.
        AuthService.Checked checked = auth.refreshActive(user);
        if (checked == null) return expire(session, user, "account-removed");
        if (checked.locked() != null) {
          log.info("The account of {} is disabled or locked ({}); ending its session", LogSafe.of(user.username()), LogSafe.of(checked.locked()));
          return expire(session, user, "account-disabled");
        }
        fresh = checked.user();
      } catch (RuntimeException e) {
        // Directory unavailable: keep what the session has and try again after the next interval.
        log.warn("Could not read the groups of {} again ({}); keeping those from sign-in", LogSafe.of(user.username()), LogSafe.of(e.getMessage()));
        fresh = user;
      }
      if (!fresh.isAdmin() && Boolean.TRUE.equals(session.getAttribute(IDP_ADMIN))) fresh = fresh.asAdmin();
      if (!fresh.equals(user)) {
        if (fresh.isAdmin() != user.isAdmin()) {
          log.info("{} is {} an administrator", LogSafe.of(user.username()), fresh.isAdmin() ? "now" : "no longer");
          session.setMaxInactiveInterval(seconds(ens.getSession().idleTimeoutFor(fresh.isAdmin())));
        }
        SecurityContext context = context(fresh);
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
      }
    }
    if (!"1".equals(request.getHeader(BACKGROUND_HEADER))) session.setAttribute(LAST_ACTIVITY, now);
    return null;
  }

  /** The security context of a signed-in user: ROLE_USER, plus ROLE_ADMIN for administrators. */
  public static SecurityContext context(SessionUser user) {
    List<GrantedAuthority> authorities = new ArrayList<>(List.of(new SimpleGrantedAuthority("ROLE_USER")));
    if (user.isAdmin()) authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
    SecurityContext context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(user, null, authorities));
    return context;
  }

  /** Ends a session, recording why. The session ends even when the event can't be audited. */
  Expired expire(HttpSession session, SessionUser user, String reason) {
    try {
      session.setAttribute(ENDED, reason);
    } catch (IllegalStateException e) {
      return new Expired(reason);
    }
    recordExpiry(user, reason);
    try {
      session.invalidate();
    } catch (IllegalStateException e) {
      // Already invalid.
    }
    return new Expired(reason);
  }

  void recordExpiry(SessionUser user, String reason) {
    if (user == null) return;
    try {
      audit.event("auth.session-expired").by(user).target("user", user.dn(), user.displayName()).reason(reason).success();
    } catch (AuditUnavailableException e) {
      log.error("Session of {} ended ({}) but could not be audited: {}", LogSafe.of(user.username()), reason, LogSafe.of(e.getMessage()));
    }
  }

  private void register(HttpServletRequest request, HttpSession session, SessionUser user) {
    if (shared != null) {
      registerShared(request, session, user);
      return;
    }
    unregister(session);
    String owner = ownerKey(user);
    String key = UUID.randomUUID().toString();
    session.setAttribute(KEY, key);
    session.setAttribute(OWNER, owner);
    int max = ens.getSession().getMaxPerUser();
    List<Map.Entry<HttpSession, SessionUser>> evicted = new ArrayList<>();
    // Atomic with unregister (SEC-11): a sign-in never lands in a map a concurrent sign-out of the
    // user's last session has just dropped, where it would no longer count against the limit.
    byUser.compute(owner, (k, sessions) -> {
      LinkedHashMap<String, HttpSession> list = sessions != null ? sessions : new LinkedHashMap<>();
      synchronized (list) {
        list.put(key, session);
        while (max > 0 && list.size() > max) {
          String oldest = list.keySet().iterator().next();
          evicted.add(Map.entry(list.remove(oldest), user));
        }
      }
      return list;
    });
    // Outside the map's lock: invalidating calls sessionDestroyed, which updates the map again.
    for (Map.Entry<HttpSession, SessionUser> e : evicted) {
      SessionUser previous = userOf(e.getKey());
      expire(e.getKey(), previous != null ? previous : e.getValue(), "concurrent");
    }
  }

  /**
   * Who a session belongs to: the DN (lower case), prefixed with the directory id for a directory
   * other than {@code default}, as the same DN in two directories is two users.
   */
  static String ownerKey(SessionUser user) {
    String dn = user.dn().toLowerCase(Locale.ROOT);
    String dir = user.directory();
    return dir == null || dir.isBlank() || dir.equals(com.winllc.dsp.config.DirectoryProperties.DEFAULT_ID) ? dn : dir + ":" + dn;
  }

  /** The value of the principal-name index of a user's shared sessions: SHA-256 of {@link #ownerKey}. */
  static String sharedOwner(SessionUser user) {
    return AuditJson.sha256Hex(ownerKey(user));
  }

  /**
   * Indexes the session by its user and, over the limit, ends that user's oldest other sessions
   * (on any replica: they are removed from the shared store).
   */
  private void registerShared(HttpServletRequest request, HttpSession session, SessionUser user) {
    String owner = sharedOwner(user);
    session.setAttribute(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME, owner);
    int max = ens.getSession().getMaxPerUser();
    if (max <= 0) return;
    Long at = attribute(session, SIGNED_IN_AT);
    endOldest(owner, max, new Signed(at != null ? at : System.currentTimeMillis(), session.getId(), null), user);
    // This session is only saved when the request ends, so a sign-in of the same user at the same
    // moment (on any replica) did not see it, nor this one that: check again once it is saved.
    request.setAttribute(LIMIT_CHECK, owner);
  }

  /** A shared session in sign-in order; {@code session} is null for this request's, not yet saved. */
  private record Signed(long at, String id, Session session) {
    static Signed of(Session s) {
      return new Signed(s.getAttribute(SIGNED_IN_AT) instanceof Long l ? l : s.getCreationTime().toEpochMilli(), s.getId(), s);
    }
  }

  /**
   * Oldest sign-in first; the session id breaks ties. Both checks (during the sign-in and once its
   * session is saved) and every replica use this one order, so they agree on which sessions are the
   * newest: those are never ended, and at least the newest {@code max} remain.
   */
  private static final Comparator<Signed> OLDEST_FIRST = Comparator.comparingLong(Signed::at).thenComparing(Signed::id);

  /**
   * Ends the user's shared sessions beyond the newest {@code max} (SEC-11). {@code current}, this
   * sign-in's unsaved session, counts but is not ended here: if it is among the oldest, the check
   * once it is saved ends it.
   */
  private void endOldest(String owner, int max, Signed current, SessionUser fallback) {
    List<Signed> all = new ArrayList<>();
    for (Session s : shared.findByPrincipalName(owner).values()) {
      if (current == null || !s.getId().equals(current.id())) all.add(Signed.of(s));
    }
    if (current != null) all.add(current);
    if (all.size() <= max) return;
    all.sort(OLDEST_FIRST);
    for (Signed old : all.subList(0, all.size() - max)) {
      if (old.session() == null) continue;
      SessionUser previous = userOfContext(old.session().getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY));
      shared.deleteById(old.id());
      if (previous != null || fallback != null) recordExpiry(previous != null ? previous : fallback, "concurrent");
    }
  }

  /**
   * Once a sign-in's shared session is saved: the limit is checked again, this session included,
   * which is ended too if later sign-ins fill the limit (SEC-11). Whichever of two simultaneous
   * sign-ins checks last sees both saved, so the limit holds however they interleave.
   */
  @Override
  public void sessionSaved(HttpServletRequest request) {
    if (shared == null || !(request.getAttribute(LIMIT_CHECK) instanceof String owner)) return;
    request.removeAttribute(LIMIT_CHECK);
    int max = ens.getSession().getMaxPerUser();
    if (max > 0) endOldest(owner, max, null, null);
  }

  private void unregister(HttpSession session) {
    String owner;
    String key;
    try {
      owner = (String) session.getAttribute(OWNER);
      key = (String) session.getAttribute(KEY);
    } catch (IllegalStateException e) {
      return;
    }
    if (owner == null || key == null) return;
    byUser.computeIfPresent(owner, (k, sessions) -> {
      synchronized (sessions) {
        sessions.remove(key);
        return sessions.isEmpty() ? null : sessions;
      }
    });
  }

  /** Signed-in sessions of a user (for tests and diagnostics). */
  public int sessionsOf(SessionUser user) {
    if (shared != null) return shared.findByPrincipalName(sharedOwner(user)).size();
    LinkedHashMap<String, HttpSession> sessions = byUser.get(ownerKey(user));
    if (sessions == null) return 0;
    synchronized (sessions) {
      return sessions.size();
    }
  }

  /**
   * The container ended a session. One the portal did not end itself, of a signed-in user, that
   * had been idle for its whole timeout, timed out; sessions ended at shutdown are not recorded.
   */
  @Override
  public void sessionDestroyed(HttpSessionEvent event) {
    HttpSession session = event.getSession();
    unregister(session);
    try {
      if (session.getAttribute(ENDED) != null) return;
      SessionUser user = userOf(session);
      int timeout = session.getMaxInactiveInterval();
      if (user == null || timeout <= 0) return;
      if (System.currentTimeMillis() - session.getLastAccessedTime() >= timeout * 1000L - 1000) recordExpiry(user, "idle");
    } catch (IllegalStateException e) {
      // Attributes already gone.
    }
  }

  static SessionUser userOf(HttpSession session) {
    try {
      return userOfContext(session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY));
    } catch (IllegalStateException e) {
      return null;
    }
  }

  private static SessionUser userOfContext(Object ctx) {
    return ctx instanceof SecurityContext c && c.getAuthentication() != null && c.getAuthentication().getPrincipal() instanceof SessionUser u
        ? u : null;
  }

  // ---------------------------------------------------------------------------
  // Shared sessions: expiry
  // ---------------------------------------------------------------------------

  private record ExpiredRow(String id, byte[] context) {}

  /**
   * With the shared database, every minute (one replica at a time): records {@code
   * auth.session-expired} (idle) for each signed-in session past its idle timeout, then removes
   * it, and removes expired sessions that never signed in. The session the portal ends itself
   * (sign-out, the limits above) is deleted at once, so it is never recorded twice.
   */
  @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
  void cleanUpSharedSessions() {
    if (shared == null) return;
    cluster.runLocked("session-cleanup", Duration.ofMinutes(5), Duration.ofSeconds(20), this::removeExpiredSessions);
  }

  /** Records and removes the shared sessions that have expired; returns how many signed-in ones. */
  public int removeExpiredSessions() {
    if (shared == null) return 0;
    var jdbc = cluster.jdbc();
    long now = System.currentTimeMillis();
    List<ExpiredRow> rows = jdbc.query("""
        SELECT s.primary_id, a.attribute_bytes FROM spring_session s
          LEFT JOIN spring_session_attributes a ON a.session_primary_id = s.primary_id AND a.attribute_name = ?
        WHERE s.expiry_time < ? AND s.principal_name IS NOT NULL ORDER BY s.expiry_time LIMIT 500""",
        (rs, i) -> new ExpiredRow(rs.getString(1), rs.getBytes(2)), HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, now);
    int recorded = 0;
    for (ExpiredRow row : rows) {
      // Only the replica whose delete removes the row records it.
      if (jdbc.update("DELETE FROM spring_session WHERE primary_id = ? AND expiry_time < ?", row.id(), now) == 0) continue;
      SessionUser user = null;
      try {
        user = row.context() == null ? null : userOfContext(SessionAttributes.read(row.context(), SessionService.class.getClassLoader()));
      } catch (RuntimeException e) {
        log.warn("Could not read an expired session's user: {}", LogSafe.of(e.getMessage()));
      }
      if (user != null) {
        recordExpiry(user, "idle");
        recorded++;
      }
    }
    jdbc.update("DELETE FROM spring_session WHERE expiry_time < ? AND principal_name IS NULL", now);
    return recorded;
  }

  private static Long attribute(HttpSession session, String name) {
    return session.getAttribute(name) instanceof Long l ? l : null;
  }

  private static int seconds(Duration d) {
    return d == null || d.isZero() ? -1 : (int) Math.min(Integer.MAX_VALUE, Math.max(1, d.toSeconds()));
  }
}
