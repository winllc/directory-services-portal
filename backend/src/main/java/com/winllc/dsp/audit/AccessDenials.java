package com.winllc.dsp.audit;

import com.winllc.dsp.config.ApiPaths;
import com.winllc.dsp.config.RequestClient;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.util.AddressBlocks;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Records {@code access.denied} for every 403 the portal returns: role refused, license
 * ({@code license_required}, {@code license_read_only}, {@code feature_not_licensed}), CSRF and
 * the portal's own permission checks.
 *
 * <p>Identical denials within 60 seconds are collapsed so a client can't flood the log: the first is
 * recorded at once with {@code details.count=1}; repeats in the window are counted and recorded as
 * one event with {@code details.count} (and {@code details.collapsed=true}) when the window closes.
 *
 * <ul>
 *   <li>A signed-in user's denials are identical when they have the same path and reason, for the
 *       first {@value #USER_PATHS} paths of a reason. A user refused on more paths than that within
 *       the window (walking {@code /api/admin/x1}, {@code x2}, ...) has the rest collapsed into one
 *       window per reason whatever the path ({@code details.anyPath}).
 *   <li>Anonymous denials are identical when they have the same reason and come from the same
 *       network block ({@link AddressBlocks}: the /24 or /64), whatever the path. An IPv6 customer
 *       holds many /64 blocks: one /48 has at most {@value #BLOCKS_PER_48} windows open for its
 *       blocks and one /32 at most {@value #WINDOWS_PER_32}; further blocks share the window of the
 *       /48, then of the /32 ({@code details.network} names it).
 * </ul>
 *
 * <p>A window that stands for several paths carries a sample of them in its closing event
 * ({@code details.paths}) and how many distinct ones there were ({@code details.distinctPaths};
 * {@code details.distinctPathsCapped} when that is a lower bound). One that stands for several
 * network blocks carries {@code details.networks} and {@code details.distinctNetworks} the same way.
 *
 * <p>At most {@value #MAX_WINDOWS} windows are open; beyond that a user's new denial goes to that
 * user's any-path window, and an anonymous one to a window per reason whatever its address
 * ({@code details.anyAddress}, with the sample of networks), so the map cannot grow without bound.
 *
 * <p>The same collapsing records a wrong or revoked token on the SIEM pull API as a failed
 * {@code auth.login} (method {@code api-token}), sign-ins the per-address limit refused
 * ({@link #signInRefused}) and single sign-ons refused before any identity was asserted
 * ({@link #ssoRefused}): per network block, with the same widening.
 */
@Component
public class AccessDenials {
  static final Duration WINDOW = Duration.ofSeconds(60);
  /** Most windows open at once. */
  static final int MAX_WINDOWS = 10_000;
  /** Longest path or User-Agent a window keeps. */
  static final int MAX_FIELD = 512;
  /** Distinct paths a window keeps as a sample, each cut to {@value #SAMPLE_LENGTH} characters. */
  static final int PATH_SAMPLES = 5;
  static final int SAMPLE_LENGTH = 160;
  /** Distinct paths (or networks) a window counts; beyond this the count is a lower bound. */
  static final int MAX_DISTINCT_PATHS = 64;
  /** Network blocks a window keeps as a sample. */
  static final int NETWORK_SAMPLES = 16;
  /** Paths of one reason a signed-in user has a window each for; the paths after share one. */
  static final int USER_PATHS = 8;
  /** Windows open at once for the /64 blocks of one IPv6 /48. */
  static final int BLOCKS_PER_48 = 16;
  /** Windows open at once for the /64 blocks and the /48 networks of one IPv6 /32. */
  static final int WINDOWS_PER_32 = 64;
  /** The limits of the networks around a block, in the order {@link AddressBlocks#widening} gives them. */
  private static final int[] WIDER_LIMITS = {BLOCKS_PER_48, WINDOWS_PER_32};
  private static final int[] USER_LIMIT = {USER_PATHS};
  int maxWindows = MAX_WINDOWS;
  /** The time windows are counted by: a test moves it. */
  Clock clock = Clock.systemUTC();

  private final AuditLog audit;
  private final Map<String, Window> windows = new ConcurrentHashMap<>();
  /**
   * How many windows are open for each user and reason, and inside each wider network: what
   * {@link #USER_PATHS}, {@link #BLOCKS_PER_48} and {@link #WINDOWS_PER_32} are counted against.
   */
  private final Map<String, Integer> held = new HashMap<>();

  /** What became of a denial: counted in an open window, or recorded as the first of a new one. */
  private enum Outcome {
    COUNTED, OPENED,
    /** Not recorded: a group the key belongs to has all its windows open. */
    REFUSED,
    /** Not recorded: {@link #maxWindows} are open. */
    FULL
  }

  /** A sample of the distinct values a window saw, and how many there were. */
  private static final class Sample {
    final List<String> values;
    final int keep;
    final int[] hashes = new int[MAX_DISTINCT_PATHS];
    int distinct;

    Sample(int keep) {
      this.keep = keep;
      this.values = new ArrayList<>(keep);
    }

    /** Counts {@code v} if it is a value not seen yet. */
    void seen(String v) {
      String value = v == null ? "" : v;
      int hash = value.hashCode();
      int counted = Math.min(distinct, MAX_DISTINCT_PATHS);
      for (int i = 0; i < counted; i++) if (hashes[i] == hash) return;
      if (distinct < MAX_DISTINCT_PATHS) hashes[distinct] = hash;
      distinct++;
      if (values.size() < keep) values.add(value.length() <= SAMPLE_LENGTH ? value : value.substring(0, SAMPLE_LENGTH));
    }

    boolean capped() {
      return distinct > MAX_DISTINCT_PATHS;
    }
  }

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
    /** auth.login windows: the sign-in method (api-token, password, x509, oidc, saml). */
    String loginMethod;
    /** auth.login windows of a single sign-on: why it was refused (details.reasonCode). */
    String reasonCode;
    /** auth.login windows: refused by a rule (outcome denied), not a failed attempt. */
    boolean deniedOutcome;
    /** The client's own network block, for windows keyed by network. */
    String block;
    /** The network the window stands for: {@link #block}, or a wider one around it. */
    String network;
    /** Windows that stand for several paths: the sample of them. */
    Sample paths;
    /** Windows that stand for several network blocks: the sample of them. */
    Sample networks;
    /** The groups this window is counted in ({@link AccessDenials#held}), released when it closes. */
    List<String> held = List.of();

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
      paths = new Sample(PATH_SAMPLES);
      paths.seen(path);
    }

    /** Starts counting distinct network blocks, with this window's own as the first. */
    void trackNetworks() {
      networks = new Sample(NETWORK_SAMPLES);
      networks.seen(block);
    }

    /** A repeat: its path and network, where this window stands for several. */
    void count(Window repeat) {
      if (paths != null) paths.seen(repeat.path);
      if (networks != null) networks.seen(repeat.block);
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
    Window fresh = new Window("access.denied", clock.instant(), user, request.getMethod(), ApiPaths.asSent(request), reason, message,
        RequestClient.address(request), request.getHeader("User-Agent"));
    if (user != null) {
      // Users are a bounded population, paths are not: a window per path for a user's first few.
      String actor = "user:" + user.key() + "|" + reason;
      Outcome own = collapse(actor + "|" + fresh.path, fresh, List.of(actor), USER_LIMIT, true);
      if (own == Outcome.COUNTED || own == Outcome.OPENED) return;
      fresh.anyPath = true;
      fresh.trackPaths();
      collapse(actor + "|*", fresh, List.of(), USER_LIMIT, false);
      return;
    }
    // Anonymous: one window per network block and reason, whatever the path.
    fresh.trackPaths();
    byNetwork("anon|" + reason, fresh);
  }

  /**
   * A wrong or revoked token presented to the SIEM pull API: a failed sign-in, collapsed per network
   * block. The token itself is never recorded.
   */
  public void tokenRefused(HttpServletRequest request) {
    Window fresh = new Window("auth.login", clock.instant(), null, request.getMethod(), ApiPaths.asSent(request),
        "invalid or revoked token", null, RequestClient.address(request), request.getHeader("User-Agent"));
    fresh.loginMethod = "api-token";
    byNetwork("token", fresh);
  }

  /**
   * A sign-in ({@code method} password or x509) refused before it was tried, by the per-address
   * limit: a failed {@code auth.login} with {@code reason}, collapsed per network block and method.
   */
  public void signInRefused(HttpServletRequest request, String method, String reason) {
    Window fresh = new Window("auth.login", clock.instant(), null, request.getMethod(), ApiPaths.asSent(request), reason, null,
        RequestClient.address(request), request.getHeader("User-Agent"));
    fresh.loginMethod = method;
    byNetwork("sign-in|" + method, fresh);
  }

  /**
   * A single sign-on ({@code method} oidc or saml) refused with no identity asserted: an unknown or
   * missing state, a response that can't be read, the banner not acknowledged, the per-address
   * limit. Anyone can send these without signing in, so they are an {@code auth.login} collapsed
   * per network block, method and {@code code} ({@code details.reasonCode}): failed, or with
   * {@code denied} refused by a rule. The window keeps the first {@code reason}.
   *
   * @return whether this one was recorded at once (the first of its window)
   */
  public boolean ssoRefused(HttpServletRequest request, String method, String code, String reason, boolean denied) {
    Window fresh = new Window("auth.login", clock.instant(), null, request.getMethod(), ApiPaths.asSent(request), reason, null,
        RequestClient.address(request), request.getHeader("User-Agent"));
    fresh.loginMethod = method;
    fresh.reasonCode = code;
    fresh.deniedOutcome = denied;
    return byNetwork("sso|" + method + "|" + code, fresh);
  }

  /**
   * Collapses {@code fresh} with the others of its {@code kind} from the client's network block.
   * While the networks around the block have all the windows they may have open
   * ({@link #BLOCKS_PER_48}, {@link #WINDOWS_PER_32}), the window is the wider network's; with
   * {@link #maxWindows} open, one for the kind whatever the address.
   *
   * @return whether {@code fresh} opened a window (and was recorded)
   */
  private boolean byNetwork(String kind, Window fresh) {
    List<String> blocks = AddressBlocks.widening(fresh.ip);
    fresh.block = blocks.get(0);
    for (int i = 0; i < blocks.size(); i++) {
      fresh.network = blocks.get(i);
      if (i == 1) fresh.trackNetworks();
      List<String> around = new ArrayList<>(blocks.size() - i - 1);
      for (int j = i + 1; j < blocks.size(); j++) around.add(kind + "@" + blocks.get(j));
      int[] limits = java.util.Arrays.copyOfRange(WIDER_LIMITS, WIDER_LIMITS.length - around.size(), WIDER_LIMITS.length);
      Outcome outcome = collapse(kind + "|" + blocks.get(i), fresh, around, limits, true);
      if (outcome == Outcome.FULL) break;
      if (outcome != Outcome.REFUSED) return outcome == Outcome.OPENED;
    }
    fresh.network = fresh.block;
    fresh.anyAddress = true;
    if (fresh.networks == null) fresh.trackNetworks();
    return collapse(kind + "|*", fresh, List.of(), WIDER_LIMITS, false) == Outcome.OPENED;
  }

  /**
   * Counts {@code fresh} in the open window of {@code key}, or opens one with it, recorded at once.
   * A key with no window gets one only while each of {@code groups} has fewer than its
   * {@code limits} open and, with {@code bounded}, fewer than {@link #maxWindows} are open in all:
   * otherwise nothing is recorded and the caller collapses wider.
   */
  private Outcome collapse(String key, Window fresh, List<String> groups, int[] limits, boolean bounded) {
    Instant now = fresh.start;
    Window[] flush = {null};
    Outcome[] outcome = {Outcome.COUNTED};
    windows.compute(key, (ignored, w) -> {
      if (w != null && Duration.between(w.start, now).compareTo(WINDOW) < 0) {
        w.repeats++;
        w.last = now;
        w.count(fresh);
        return w;
      }
      if (w != null) {
        // Closed but not flushed yet: the new window takes its place, and its place in the groups.
        fresh.held = w.held;
        if (w.repeats > 0) flush[0] = w;
      } else {
        if (bounded && windows.size() >= maxWindows) {
          outcome[0] = Outcome.FULL;
          return null;
        }
        if (!hold(groups, limits)) {
          outcome[0] = Outcome.REFUSED;
          return null;
        }
        fresh.held = groups;
      }
      outcome[0] = Outcome.OPENED;
      return fresh;
    });
    if (flush[0] != null) recordRepeats(flush[0]);
    if (outcome[0] == Outcome.OPENED) recordFirst(fresh);
    return outcome[0];
  }

  /** Counts one more window in each of {@code groups}, unless one has its limit open already. */
  private boolean hold(List<String> groups, int[] limits) {
    if (groups.isEmpty()) return true;
    synchronized (held) {
      for (int i = 0; i < groups.size(); i++) if (held.getOrDefault(groups.get(i), 0) >= limits[i]) return false;
      for (String group : groups) held.merge(group, 1, Integer::sum);
      return true;
    }
  }

  private void release(List<String> groups) {
    if (groups.isEmpty()) return;
    synchronized (held) {
      for (String group : groups) held.computeIfPresent(group, (g, n) -> n <= 1 ? null : n - 1);
    }
  }

  private void recordFirst(Window w) {
    if (w.action.equals("auth.login")) {
      AuditLog.Draft d = audit.event("auth.login").anonymous(null).detail("method", w.loginMethod);
      if (w.reasonCode != null) d.detail("reasonCode", w.reasonCode);
      d.detail("path", w.path).detail("count", 1);
      flags(d, w);
      finishLogin(d, w);
      return;
    }
    AuditLog.Draft d = audit.event("access.denied").detail("method", w.method).detail("path", w.path)
        .detail("reasonCode", w.reason).detail("count", 1);
    flags(d, w);
    if (w.user != null) d.by(w.user);
    d.denied(w.message);
  }

  private static void finishLogin(AuditLog.Draft d, Window w) {
    if (w.deniedOutcome) d.denied(w.reason);
    else d.failed(w.reason);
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
    Instant now = clock.instant();
    close(w -> Duration.between(w.start, now).compareTo(WINDOW) >= 0);
  }

  /** Records the repeats of every open window now (at shutdown, so counts aren't lost). */
  @PreDestroy
  public void closeWindows() {
    close(w -> true);
  }

  /** Closes the windows {@code which} accepts: each leaves its groups, and its repeats are recorded. */
  private void close(Predicate<Window> which) {
    List<Window> closed = new ArrayList<>();
    for (String key : windows.keySet()) {
      // Per key, so a window a request is replacing right now is closed by one of the two only.
      windows.computeIfPresent(key, (k, w) -> {
        if (!which.test(w)) return w;
        closed.add(w);
        return null;
      });
    }
    for (Window w : closed) release(w.held);
    for (Window w : closed) if (w.repeats > 0) recordRepeats(w);
  }

  private void recordRepeats(Window w) {
    // About earlier requests, whichever thread writes it: the request that happens to find the
    // window closed is not one of them, and its request id, session and API client stay off the
    // event (P2-AUD-12).
    AuditLog.Draft d;
    if (w.action.equals("auth.login")) {
      d = audit.event("auth.login").apartFromTheRequest().source(w.ip, w.userAgent).anonymous(null).detail("method", w.loginMethod);
      if (w.reasonCode != null) d.detail("reasonCode", w.reasonCode);
      d.detail("path", w.path);
    } else {
      d = audit.event("access.denied").apartFromTheRequest().source(w.ip, w.userAgent).detail("method", w.method).detail("path", w.path)
          .detail("reasonCode", w.reason);
    }
    d.detail("count", w.repeats).detail("collapsed", true)
        .detail("firstAt", AuditLog.TIME.format(w.start)).detail("lastAt", AuditLog.TIME.format(w.last));
    flags(d, w);
    sample(d, "paths", "distinctPaths", w.paths);
    sample(d, "networks", "distinctNetworks", w.networks);
    if (w.action.equals("auth.login")) {
      finishLogin(d, w);
      return;
    }
    if (w.user != null) d.by(w.user);
    else d.anonymous(null);
    d.denied(w.message);
  }

  /** The sample a window kept, how many distinct values it saw and whether that is a lower bound. */
  private static void sample(AuditLog.Draft d, String name, String count, Sample sample) {
    if (sample == null) return;
    d.detail(name, jsonArray(sample.values));
    d.detail(count, Math.min(sample.distinct, MAX_DISTINCT_PATHS));
    if (sample.capped()) d.detail(count + "Capped", true);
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

  /** How many windows the groups count between them (tests): 0 once every window has closed. */
  int heldWindows() {
    synchronized (held) {
      return held.values().stream().mapToInt(Integer::intValue).sum();
    }
  }

  private static SessionUser currentUser() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    return auth != null && auth.getPrincipal() instanceof SessionUser u ? u : null;
  }
}
