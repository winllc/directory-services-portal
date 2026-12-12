package com.winllc.dsp.audit;

import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.util.AddressBlocks;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Records {@code access.denied} for every 403 the portal returns: role refused, license
 * ({@code license_required}, {@code license_read_only}, {@code feature_not_licensed}), CSRF and
 * the portal's own permission checks.
 *
 * <p>Identical denials within 60 seconds are collapsed so a polling client can't flood the log:
 * the first is recorded at once with {@code details.count=1}; repeats in the window are counted and
 * recorded as one event with {@code details.count} (and {@code details.collapsed=true}) when the
 * window closes. A signed-in user's denials are identical when they have the same path and reason.
 * Anonymous denials are identical when they have the same reason and come from the same network
 * block ({@link AddressBlocks}: the /24 or /64), whatever the path, so a client walking distinct
 * paths, or addresses within its block, cannot write one event per request: the closing event
 * carries a sample of the paths ({@code details.paths}) and how many distinct paths there were
 * ({@code details.distinctPaths}; {@code details.distinctPathsCapped} when that is a lower bound).
 *
 * <p>At most {@value #MAX_WINDOWS} windows are open; beyond that a user's new denial is collapsed
 * per user and reason whatever its path ({@code details.anyPath}), and an anonymous one per reason
 * whatever its address ({@code details.anyAddress}), so the map cannot grow without bound.
 *
 * <p>The same collapsing records a wrong or revoked token on the SIEM pull API as a failed
 * {@code auth.login} (method {@code api-token}), per network block, and sign-ins the per-address
 * limit refused ({@link #signInRefused}), per network block and method.
 */
@Component
public class AccessDenials {
  static final Duration WINDOW = Duration.ofSeconds(60);
  /** Most windows open at once. */
  static final int MAX_WINDOWS = 10_000;
  /** Longest path or User-Agent a window keeps. */
  static final int MAX_FIELD = 512;
  /** Distinct paths an anonymous window keeps as a sample, each cut to {@value #SAMPLE_LENGTH} characters. */
  static final int PATH_SAMPLES = 5;
  static final int SAMPLE_LENGTH = 160;
  /** Distinct paths an anonymous window counts; beyond this the count is a lower bound. */
  static final int MAX_DISTINCT_PATHS = 64;
  int maxWindows = MAX_WINDOWS;

  private final AuditLog audit;
  private final Map<String, Window> windows = new ConcurrentHashMap<>();

  /** A denial already recorded, and the repeats since. */
  private static final class Window {
    final String action;
    final Instant start;
    final SessionUser user;
    final String method;
    final String path;
    final String reason;
    final String message;
    final String ip;
    final String userAgent;
    int repeats;
    Instant last;

    boolean anyPath;
    boolean anyAddress;
    /** auth.login windows: the sign-in method (api-token, password, x509). */
    String loginMethod;
    /** The network block, for windows that collapse a block (anonymous denials, refused tokens). */
    String network;
    /** Anonymous windows only: a sample of the distinct paths, and the hashes of those counted. */
    List<String> paths;
    int[] pathHashes;
    int distinctPaths;

    Window(String action, Instant start, SessionUser user, String method, String path, String reason, String message, String ip,
        String userAgent) {
      this.action = action;
      this.start = start;
      this.user = user;
      this.method = method;
      this.path = clip(path);
      this.reason = reason;
      this.message = message;
      this.ip = ip;
      this.userAgent = clip(userAgent);
      this.last = start;
    }

    /** Starts counting distinct paths, with this window's own as the first. */
    void trackPaths() {
      paths = new ArrayList<>(PATH_SAMPLES);
      pathHashes = new int[MAX_DISTINCT_PATHS];
      seen(path);
    }

    /** Counts {@code p} if it is a path not seen yet in this window. */
    void seen(String p) {
      if (pathHashes == null) return;
      String value = p == null ? "" : p;
      int hash = value.hashCode();
      int counted = Math.min(distinctPaths, MAX_DISTINCT_PATHS);
      for (int i = 0; i < counted; i++) if (pathHashes[i] == hash) return;
      if (distinctPaths < MAX_DISTINCT_PATHS) pathHashes[distinctPaths] = hash;
      distinctPaths++;
      if (paths.size() < PATH_SAMPLES) paths.add(value.length() <= SAMPLE_LENGTH ? value : value.substring(0, SAMPLE_LENGTH));
    }

    boolean distinctPathsCapped() {
      return distinctPaths > MAX_DISTINCT_PATHS;
    }
  }

  private static String clip(String s) {
    return s == null || s.length() <= MAX_FIELD ? s : s.substring(0, MAX_FIELD);
  }

  public AccessDenials(AuditLog audit) {
    this.audit = audit;
  }

  /**
   * Records (or counts) one 403. {@code reason} is a code: role_required, csrf, license_required,
   * license_read_only, feature_not_licensed, forbidden.
   */
  public void denied(HttpServletRequest request, String reason, String message) {
    SessionUser user = currentUser();
    Window fresh = new Window("access.denied", Instant.now(), user, request.getMethod(), request.getRequestURI(), reason, message,
        request.getRemoteAddr(), request.getHeader("User-Agent"));
    if (user != null) {
      // Signed-in users are a bounded population: keep one window per path.
      String actorKey = "user:" + user.key();
      collapse(actorKey + "|" + fresh.path + "|" + reason, actorKey + "|*|" + reason, fresh, false);
      return;
    }
    // Anonymous: one window per network block and reason, whatever the path.
    fresh.network = AddressBlocks.of(request.getRemoteAddr());
    fresh.trackPaths();
    collapse("anon:" + fresh.network + "|" + reason, "anon:*|" + reason, fresh, true);
  }

  /**
   * A wrong or revoked token presented to the SIEM pull API: a failed sign-in, collapsed per network
   * block. The token itself is never recorded.
   */
  public void tokenRefused(HttpServletRequest request) {
    Window fresh = new Window("auth.login", Instant.now(), null, request.getMethod(), request.getRequestURI(),
        "invalid or revoked token", null, request.getRemoteAddr(), request.getHeader("User-Agent"));
    fresh.loginMethod = "api-token";
    fresh.network = AddressBlocks.of(request.getRemoteAddr());
    collapse("token|" + fresh.network, "token|*", fresh, true);
  }

  /**
   * A sign-in ({@code method} password or x509) refused before it was tried, by the per-address
   * limit: a failed {@code auth.login} with {@code reason}, collapsed per network block and method.
   */
  public void signInRefused(HttpServletRequest request, String method, String reason) {
    Window fresh = new Window("auth.login", Instant.now(), null, request.getMethod(), request.getRequestURI(), reason, null,
        request.getRemoteAddr(), request.getHeader("User-Agent"));
    fresh.loginMethod = method;
    fresh.network = AddressBlocks.of(request.getRemoteAddr());
    collapse("sign-in|" + method + "|" + fresh.network, "sign-in|" + method + "|*", fresh, true);
  }

  /**
   * Records {@code fresh} at once, unless a window with the same key is open, which then counts it.
   * With {@link #MAX_WINDOWS} open, a new window takes {@code whenFull} as its key instead: for a
   * block-keyed window ({@code byAddress}) that one key stands for any address, else for any path.
   */
  private void collapse(String key, String whenFull, Window fresh, boolean byAddress) {
    String k = windows.size() >= maxWindows && !windows.containsKey(key) ? whenFull : key;
    if (!k.equals(key)) {
      if (byAddress) fresh.anyAddress = true;
      else fresh.anyPath = true;
    }
    Instant now = fresh.start;
    Window[] flush = {null};
    boolean[] opened = {false};
    windows.compute(k, (ignored, w) -> {
      if (w != null && Duration.between(w.start, now).compareTo(WINDOW) < 0) {
        w.repeats++;
        w.last = now;
        w.seen(fresh.path);
        return w;
      }
      if (w != null && w.repeats > 0) flush[0] = w;
      opened[0] = true;
      return fresh;
    });
    if (flush[0] != null) recordRepeats(flush[0]);
    if (opened[0]) recordFirst(fresh);
  }

  private void recordFirst(Window w) {
    if (w.action.equals("auth.login")) {
      AuditLog.Draft d = audit.event("auth.login").anonymous(null).detail("method", w.loginMethod).detail("path", w.path)
          .detail("count", 1);
      flags(d, w);
      d.failed(w.reason);
      return;
    }
    AuditLog.Draft d = audit.event("access.denied").detail("method", w.method).detail("path", w.path)
        .detail("reasonCode", w.reason).detail("count", 1);
    flags(d, w);
    if (w.user != null) d.by(w.user);
    d.denied(w.message);
  }

  /** The details that say what a window collapses. */
  private static void flags(AuditLog.Draft d, Window w) {
    if (w.anyPath) d.detail("anyPath", true);
    if (w.anyAddress) d.detail("anyAddress", true);
    if (w.network != null) d.detail("network", w.network);
  }

  /** Records the repeats of windows that have closed. */
  @Scheduled(fixedDelay = 10_000)
  public void flush() {
    Instant now = Instant.now();
    List<Window> closed = new ArrayList<>();
    windows.entrySet().removeIf(e -> {
      boolean done = Duration.between(e.getValue().start, now).compareTo(WINDOW) >= 0;
      if (done && e.getValue().repeats > 0) closed.add(e.getValue());
      return done;
    });
    closed.forEach(this::recordRepeats);
  }

  /** Records the repeats of every open window now (at shutdown, so counts aren't lost). */
  @PreDestroy
  public void closeWindows() {
    List<Window> open = new ArrayList<>();
    windows.entrySet().removeIf(e -> {
      if (e.getValue().repeats > 0) open.add(e.getValue());
      return true;
    });
    open.forEach(this::recordRepeats);
  }

  private void recordRepeats(Window w) {
    if (w.action.equals("auth.login")) {
      AuditLog.Draft d = audit.event("auth.login").source(w.ip, w.userAgent).anonymous(null).detail("method", w.loginMethod)
          .detail("path", w.path).detail("count", w.repeats).detail("collapsed", true)
          .detail("firstAt", AuditLog.TIME.format(w.start)).detail("lastAt", AuditLog.TIME.format(w.last));
      flags(d, w);
      d.failed(w.reason);
      return;
    }
    AuditLog.Draft d = audit.event("access.denied").source(w.ip, w.userAgent).detail("method", w.method).detail("path", w.path)
        .detail("reasonCode", w.reason).detail("count", w.repeats).detail("collapsed", true)
        .detail("firstAt", AuditLog.TIME.format(w.start)).detail("lastAt", AuditLog.TIME.format(w.last));
    flags(d, w);
    if (w.paths != null) {
      d.detail("paths", jsonArray(w.paths));
      d.detail("distinctPaths", Math.min(w.distinctPaths, MAX_DISTINCT_PATHS));
      if (w.distinctPathsCapped()) d.detail("distinctPathsCapped", true);
    }
    if (w.user != null) d.by(w.user);
    else d.anonymous(null);
    d.denied(w.message);
  }

  /** {@code details} are flat: a list is recorded as the text of a JSON array. */
  private static String jsonArray(List<String> values) {
    StringBuilder sb = new StringBuilder("[");
    for (int i = 0; i < values.size(); i++) {
      if (i > 0) sb.append(',');
      AuditJson.str(sb, values.get(i));
    }
    return sb.append(']').toString();
  }

  /** How many windows are open (tests). */
  int openWindows() {
    return windows.size();
  }

  private static SessionUser currentUser() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    return auth != null && auth.getPrincipal() instanceof SessionUser u ? u : null;
  }
}
