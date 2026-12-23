package com.winllc.dsp.groups;

import com.winllc.dsp.util.LogSafe;
import com.winllc.dsp.web.ApiException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Talks to the governance console in governed mode (see {@link GovernanceProperties}) with its
 * governance:delegate token: looks a group up as an entitlement, asks for access on a person's
 * behalf, and reads back where such a request stands.
 *
 * <p>The console is kept from holding the portal up when it is slow or down (GRP-01): lookups wait
 * {@link #LOOKUP_TIMEOUT} at most, a failed lookup is remembered for {@link #FAILURE_TTL}, and after
 * {@value #BREAKER_FAILURES} failures in a row every call fails at once for {@link #BREAKER_OPEN}
 * (then one call tries the console again). Group searches use {@link #lookupAll}, which asks for
 * the groups it doesn't know in parallel and waits a bounded time for the answers.
 *
 * <p>What the console sends is bounded and not passed on to users (GRP-20): an answer over
 * {@link #MAX_ANSWER_BYTES} fails the call unread, and an error is shown to people as a fixed
 * message for its status, its details (the console's own message, a network error) going to the
 * log. The token is sent only to an https address, or over http where {@link
 * GovernanceProperties#secureTransport} allows it.
 */
@Component
public class GovernanceClient {
  /** How long a lookup is reused: group searches look many groups up. */
  static final Duration LOOKUP_TTL = Duration.ofMinutes(5);
  /** How long a lookup the console didn't answer is remembered, so it isn't asked again on every search. */
  static final Duration FAILURE_TTL = Duration.ofSeconds(60);
  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
  /** A lookup's answer: lookups are made while a page waits. */
  static final Duration LOOKUP_TIMEOUT = Duration.ofSeconds(4);
  /** Asking for access and reading where a request stands: single calls a person asked for. */
  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  /** Lookups kept, least recently used dropped first. */
  static final int MAX_CACHED = 10_000;
  /** Failures in a row (no answer, or a 5xx) that open the breaker, and how long it stays open. */
  static final int BREAKER_FAILURES = 5;
  static final Duration BREAKER_OPEN = Duration.ofSeconds(30);
  /** Lookups {@link #lookupAll} has in flight at once, for every search together. */
  static final int MAX_IN_FLIGHT = 16;
  /** The least time an answer's body gets once its headers are in, and how far past its deadline a call is given up on regardless. */
  private static final Duration BODY_GRACE = Duration.ofMillis(250);
  private static final Duration BACKSTOP = Duration.ofSeconds(2);
  /** The largest answer read: the console's answers are a few hundred bytes. */
  static final int MAX_ANSWER_BYTES = 256 * 1024;
  /** A request id as the portal keeps it and links to: letters, digits and . _ : - (GRP-20). */
  private static final java.util.regex.Pattern REQUEST_ID = java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
  /** The longest state and detail kept from a request's state, shown to its requester. */
  static final int MAX_STATE_CHARS = 64;
  static final int MAX_DETAIL_CHARS = 1000;
  /** What people are told when the console can't be reached; the cause goes to the log. */
  static final String UNREACHABLE = "The governance console can't be reached; try again later";

  /** An entitlement as governance knows it: {@code managedBy} is grant, rule or unmanaged. */
  public record Lookup(String id, boolean known, boolean requestable, String managedBy) {}

  /** A request's id and state in the console. */
  public record Remote(String id, String state, String detail) {}

  /** A lookup, or (lookup null) why the console didn't answer it. */
  private record Cached(Lookup lookup, String failure, Instant until) {}

  private static final Logger log = LoggerFactory.getLogger(GovernanceClient.class);

  private final GovernanceProperties props;
  private final JsonMapper mapper;
  private final HttpClient http;
  private final Clock clock;
  private final Map<String, Cached> lookups = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
      return size() > MAX_CACHED;
    }
  });
  /** Lookups {@link #lookupAll} is waiting for, by key: two searches share one call. */
  private final Map<String, CompletableFuture<Lookup>> pending = new ConcurrentHashMap<>();
  private final Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT);
  private final AtomicInteger failures = new AtomicInteger();
  private final AtomicBoolean probing = new AtomicBoolean();
  private volatile Instant openUntil;

  @Autowired
  public GovernanceClient(GovernanceProperties props, JsonMapper mapper) {
    this(props, mapper, Clock.systemUTC());
  }

  GovernanceClient(GovernanceProperties props, JsonMapper mapper, Clock clock) {
    this(props, mapper, clock, HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build());
  }

  /** With the HTTP client to send with: a test routes it to its own listener to see what would leave. */
  GovernanceClient(GovernanceProperties props, JsonMapper mapper, Clock clock, HttpClient http) {
    this.props = props;
    this.mapper = mapper;
    this.http = http;
    this.clock = clock;
  }

  public GovernanceProperties properties() {
    return props;
  }

  /** Forgets cached lookups and failures (tests, a changed setting). */
  public void forget() {
    lookups.clear();
    failures.set(0);
    openUntil = null;
    probing.set(false);
  }

  /** Whether a call may go to the console now: not while the breaker is open, and one at a time once it may close. */
  private boolean admitted() {
    Instant until = openUntil;
    if (until == null) return true;
    if (clock.instant().isBefore(until)) return false;
    return probing.compareAndSet(false, true);
  }

  private void answered() {
    failures.set(0);
    openUntil = null;
    probing.set(false);
  }

  private void failed() {
    if (failures.incrementAndGet() >= BREAKER_FAILURES) {
      if (openUntil == null) log.warn("The governance console isn't answering; calls to it fail at once for {} s at a time", BREAKER_OPEN.toSeconds());
      openUntil = clock.instant().plus(BREAKER_OPEN);
    }
    probing.set(false);
  }

  /** The console didn't answer; {@code why} (a network error) is logged, not shown. */
  private static ApiException unreachable(String why) {
    if (why != null && !why.isBlank()) log.warn("The governance console can't be reached: {}", LogSafe.of(why));
    return new ApiException(HttpStatus.BAD_GATEWAY, UNREACHABLE);
  }

  private HttpRequest request(String method, String path, Object body, Duration timeout, String idempotencyKey) {
    if (!props.secureTransport()) {
      // StartupChecks refuses such a setting; this keeps the token off the wire if it changes later.
      log.error("Not calling the governance console: GOVERNANCE_URL is not https (see GOVERNANCE_ALLOW_HTTP)");
      throw new ApiException(HttpStatus.BAD_GATEWAY, UNREACHABLE);
    }
    String token = props.token();
    // A token file that can't be read (logged where it is read): the console can't be asked.
    if (token == null) throw new ApiException(HttpStatus.BAD_GATEWAY, UNREACHABLE);
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(props.base() + path)).timeout(timeout)
        .header("Authorization", "Bearer " + token).header("Accept", "application/json");
    if (idempotencyKey != null) b.header("Idempotency-Key", idempotencyKey);
    if (body == null) {
      b.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
    }
    return b.build();
  }

  private static ApiException refused() {
    return new ApiException(HttpStatus.BAD_GATEWAY, "The governance console hasn't been answering; try again in a minute");
  }

  private JsonNode call(String method, String path, Object body, Duration timeout) {
    return call(method, path, body, timeout, null);
  }

  private JsonNode call(String method, String path, Object body, Duration timeout, String idempotencyKey) {
    if (!admitted()) throw refused();
    return send(method, path, body, timeout, idempotencyKey);
  }

  /** {@link #call} once admitted. */
  private JsonNode send(String method, String path, Object body, Duration timeout) {
    return send(method, path, body, timeout, null);
  }

  private JsonNode send(String method, String path, Object body, Duration timeout, String idempotencyKey) {
    HttpResponse<String> res;
    try {
      // The request's own timeout ends when the answer's headers arrive (JDK 21); the body has
      // what is left of it (P2-GRP-02), so an answer that stalls half way fails like any other.
      res = http.send(request(method, path, body, timeout, idempotencyKey), CappedBody.handler(MAX_ANSWER_BYTES, deadline(timeout)));
    } catch (IOException e) {
      failed();
      throw unreachable(e.getMessage());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      probing.set(false);
      throw unreachable(null);
    } catch (RuntimeException e) {
      probing.set(false);
      throw e;
    }
    return answer(res);
  }

  /** The answer's body, or the error it stands for; counts toward the breaker either way. */
  private JsonNode answer(HttpResponse<String> res) {
    int s = res.statusCode();
    if (s >= 500) failed();
    else answered();
    JsonNode json;
    try {
      json = res.body() == null || res.body().isBlank() ? mapper.createObjectNode() : mapper.readTree(res.body());
    } catch (RuntimeException e) {
      json = mapper.createObjectNode();
    }
    if (s >= 200 && s < 300) return json;
    // The console's own message can hold internal detail (hosts, queries, traces): logged, and
    // people see a fixed message for the status (GRP-20).
    String detail = json.path("message").isString() ? json.path("message").asString() : "";
    if (s == 404) log.debug("The governance console answered 404: {}", LogSafe.of(detail));
    else log.warn("The governance console answered {}: {}", s, LogSafe.of(detail));
    throw switch (s) {
      case 400 -> new ApiException(HttpStatus.BAD_REQUEST, "The governance console refused this request");
      case 403 -> new ApiException(HttpStatus.FORBIDDEN, "The governance console doesn't allow this request");
      case 404 -> new ApiException(HttpStatus.NOT_FOUND, "The governance console doesn't know this group or request");
      case 409 -> new ApiException(HttpStatus.CONFLICT, "The governance console already has a conflicting request or access");
      default -> new ApiException(HttpStatus.BAD_GATEWAY, "The governance console couldn't handle this; try again later");
    };
  }

  private static long deadline(Duration timeout) {
    return System.nanoTime() + timeout.toNanos();
  }

  /** A permit for a call in flight, waited for until {@code deadlineNanos} at most. */
  private boolean permit(long deadlineNanos) {
    try {
      return inFlight.tryAcquire(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /**
   * A GET sent without waiting for it, once {@link #permit} gave a permit and {@link #admitted}
   * said yes: its answer, or the error it stands for (an {@link ApiException}). The permit is
   * given back when the call ends, whichever way: an answer, an error, a body that doesn't
   * finish by the timeout, or (as a last resort) nothing at all two seconds after it.
   */
  private CompletableFuture<JsonNode> get(String path, Duration timeout) {
    CompletableFuture<JsonNode> out = new CompletableFuture<>();
    try {
      http.sendAsync(request("GET", path, null, timeout, null), CappedBody.handler(MAX_ANSWER_BYTES, deadline(timeout)))
          .orTimeout(timeout.plus(BACKSTOP).toMillis(), TimeUnit.MILLISECONDS)
          .whenComplete((res, err) -> {
            inFlight.release();
            try {
              if (err != null) {
                failed();
                Throwable cause = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
                throw unreachable(cause instanceof TimeoutException ? "no answer in time" : cause.getMessage());
              }
              out.complete(answer(res));
            } catch (RuntimeException e) {
              out.completeExceptionally(e);
            }
          });
    } catch (RuntimeException e) {
      inFlight.release();
      probing.set(false);
      out.completeExceptionally(e);
    }
    return out;
  }

  private static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }

  private static String key(String system, String dn) {
    return system + "|" + dn.toLowerCase(java.util.Locale.ROOT);
  }

  private static String lookupPath(String system, String dn) {
    return "/api/v1/governance/entitlements/lookup?system=" + enc(system) + "&native_id=" + enc(dn);
  }

  private static Lookup parse(JsonNode j) {
    return new Lookup(j.hasNonNull("id") ? j.get("id").asString() : null, j.path("known").asBoolean(false),
        j.path("requestable").asBoolean(false), j.path("managed_by").asString(""));
  }

  private Cached cached(String key) {
    Cached c = lookups.get(key);
    if (c == null) return null;
    if (c.until().isAfter(clock.instant())) return c;
    lookups.remove(key, c);
    return null;
  }

  private Lookup remember(String key, Lookup l) {
    lookups.put(key, new Cached(l, null, clock.instant().plus(LOOKUP_TTL)));
    return l;
  }

  private void rememberFailure(String key, ApiException e) {
    // Only "no answer" is remembered: a 4xx is the console's answer about this group.
    if (e.status() == HttpStatus.BAD_GATEWAY) lookups.put(key, new Cached(null, e.getMessage(), clock.instant().plus(FAILURE_TTL)));
  }

  /** The group {@code dn} of governance system {@code system}. */
  public Lookup lookup(String system, String dn) {
    String key = key(system, dn);
    Cached c = cached(key);
    if (c != null) {
      if (c.lookup() != null) return c.lookup();
      throw new ApiException(HttpStatus.BAD_GATEWAY, c.failure());
    }
    // Refused while the breaker is open: not this group's failure, so not remembered as one.
    if (!admitted()) throw refused();
    try {
      return remember(key, parse(send("GET", lookupPath(system, dn), null, LOOKUP_TIMEOUT)));
    } catch (ApiException e) {
      rememberFailure(key, e);
      throw e;
    }
  }

  /**
   * Lookups of the groups {@code dns} of {@code system}, by DN as given, for a list of groups: those
   * cached, and those the console answers within {@code budget}, asked for in parallel (at most
   * {@value #MAX_IN_FLIGHT} in flight for every list together; a list waits for its turn within
   * its budget: P2-GRP-04). Groups left out weren't answered in time; answers that come later are
   * kept for the next list.
   */
  public Map<String, Lookup> lookupAll(String system, Collection<String> dns, Duration budget) {
    long deadline = deadline(budget);
    Map<String, Lookup> out = new HashMap<>();
    Map<String, CompletableFuture<Lookup>> waiting = new LinkedHashMap<>();
    for (String dn : dns) {
      String key = key(system, dn);
      Cached c = cached(key);
      if (c != null) {
        if (c.lookup() != null) out.put(dn, c.lookup());
        continue;
      }
      CompletableFuture<Lookup> f = start(system, dn, key, deadline);
      if (f != null) waiting.put(dn, f);
    }
    if (waiting.isEmpty()) return out;
    await(waiting.values(), deadline);
    waiting.forEach((dn, f) -> {
      if (f.isDone() && !f.isCompletedExceptionally()) out.put(dn, f.join());
    });
    return out;
  }

  /** Waits until all of {@code calls} have ended, or {@code deadlineNanos}. */
  private static void await(Collection<? extends CompletableFuture<?>> calls, long deadlineNanos) {
    try {
      CompletableFuture.allOf(calls.toArray(CompletableFuture[]::new)).get(Math.max(1, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException e) {
      // Some failed or are still out: what has answered is used.
    }
  }

  /**
   * The lookup in flight for {@code key}, or a new one; null when none can be started by
   * {@code deadlineNanos} (every permit is out, or the breaker is open).
   */
  private CompletableFuture<Lookup> start(String system, String dn, String key, long deadlineNanos) {
    CompletableFuture<Lookup> running = pending.get(key);
    if (running != null) return running;
    // Before a permit is taken: nothing between taking it and the request that gives it back can fail.
    String path = lookupPath(system, dn);
    if (!permit(deadlineNanos)) return null;
    CompletableFuture<Lookup> f = new CompletableFuture<>();
    CompletableFuture<Lookup> prior = pending.putIfAbsent(key, f);
    if (prior != null) {
      inFlight.release();
      return prior;
    }
    // Answered for another list while this one waited for its turn.
    Cached c = cached(key);
    if (c != null || !admitted()) {
      pending.remove(key, f);
      inFlight.release();
      if (c != null && c.lookup() != null) return CompletableFuture.completedFuture(c.lookup());
      f.completeExceptionally(refused());
      return null;
    }
    get(path, LOOKUP_TIMEOUT).whenComplete((json, err) -> {
      pending.remove(key, f);
      try {
        if (err instanceof ApiException e) throw e;
        if (err != null) throw new IllegalStateException(err);
        f.complete(remember(key, parse(json)));
      } catch (ApiException e) {
        rememberFailure(key, e);
        f.completeExceptionally(e);
      } catch (RuntimeException e) {
        f.completeExceptionally(e);
      }
    });
    return f;
  }

  /** Asks for {@code entitlement} on behalf of {@code login}, for themselves. */
  public Remote submit(String login, String entitlement, String reason) {
    return submit(login, entitlement, reason, null);
  }

  /**
   * As above, for access until the end of {@code until} (a day, UTC, as {@code yyyy-MM-dd}; null:
   * no end asked): the item ends at the start of the next day.
   */
  public Remote submit(String login, String entitlement, String reason, String until) {
    return submit(login, entitlement, reason, until, null);
  }

  /**
   * As above, with {@code key} (the portal's id for the request) sent as {@code Idempotency-Key},
   * so a console that honours it makes one request of a submission sent twice.
   */
  public Remote submit(String login, String entitlement, String reason, String until, String key) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("on_behalf_of", login);
    body.put("source", "dsp");
    body.put("reason", reason);
    Map<String, Object> item = new LinkedHashMap<>();
    item.put("entitlement_id", entitlement);
    if (until != null) item.put("ends_at", java.time.LocalDate.parse(until).plusDays(1) + "T00:00:00Z");
    body.put("items", List.of(item));
    JsonNode j = call("POST", "/api/v1/governance/requests", body, TIMEOUT, key);
    String id = j.path("id").isString() || j.path("id").isNumber() ? j.path("id").asString() : "";
    if (!REQUEST_ID.matcher(id).matches()) {
      // Accepted, but with no id the portal can follow or link to (GRP-20): an error, not a crash.
      log.warn("The governance console accepted a request (Idempotency-Key {}) without a usable request id: {}", LogSafe.of(key),
          LogSafe.of(id));
      throw new ApiException(HttpStatus.BAD_GATEWAY, "The governance console's answer had no request id; ask an administrator to check the request in the console");
    }
    return new Remote(id, text(j, "state", MAX_STATE_CHARS), "");
  }

  /** Where request {@code id} (made through this token) stands. */
  public Remote state(String id) {
    return remote(id, call("GET", statePath(id), null, TIMEOUT));
  }

  /**
   * Where the requests {@code ids} stand, for a page that shows several (P2-GRP-10): those the
   * console answers within {@code budget}, asked in parallel like the lookups of a list. One the
   * console doesn't answer for in time (or at all, or doesn't know) is left out: the caller shows
   * what it has stored.
   */
  public Map<String, Remote> states(Collection<String> ids, Duration budget) {
    long deadline = deadline(budget);
    Map<String, CompletableFuture<Remote>> waiting = new LinkedHashMap<>();
    for (String id : ids) {
      if (waiting.containsKey(id)) continue;
      String path = statePath(id);
      if (!permit(deadline)) break;
      if (!admitted()) {
        inFlight.release();
        break;
      }
      waiting.put(id, get(path, LOOKUP_TIMEOUT).thenApply(j -> remote(id, j)));
    }
    Map<String, Remote> out = new LinkedHashMap<>();
    if (waiting.isEmpty()) return out;
    await(waiting.values(), deadline);
    waiting.forEach((id, f) -> {
      if (f.isDone() && !f.isCompletedExceptionally()) out.put(id, f.join());
    });
    return out;
  }

  private static String statePath(String id) {
    return "/api/v1/governance/requests/" + enc(id) + "/state";
  }

  private static Remote remote(String id, JsonNode j) {
    return new Remote(id, text(j, "state", MAX_STATE_CHARS), text(j, "detail", MAX_DETAIL_CHARS));
  }

  /** A text field of an answer, cut to {@code max} characters; "" when it is missing or not text. */
  private static String text(JsonNode j, String field, int max) {
    JsonNode v = j.path(field);
    String s = v.isString() ? v.asString() : "";
    return s.length() > max ? s.substring(0, max) : s;
  }

  /**
   * An answer of at most {@code max} bytes, as UTF-8 text. A longer one (as declared, or as it
   * arrives) fails the call with an IOException and is not read further (GRP-20); so does one
   * that has not arrived whole by the call's deadline (P2-GRP-02: the request's timeout only
   * covers the time until the headers).
   */
  static final class CappedBody implements HttpResponse.BodySubscriber<String> {
    private final int max;
    private final long declared;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private final CompletableFuture<String> body = new CompletableFuture<>();
    private volatile Flow.Subscription subscription;
    /** One thread for the deadlines of every answer being read; a deadline is dropped when its answer is in. */
    private static final java.util.concurrent.ScheduledThreadPoolExecutor DEADLINES = deadlines();

    private static java.util.concurrent.ScheduledThreadPoolExecutor deadlines() {
      java.util.concurrent.ScheduledThreadPoolExecutor timer = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "governance-deadlines");
        t.setDaemon(true);
        return t;
      });
      timer.setRemoveOnCancelPolicy(true);
      return timer;
    }

    private CappedBody(int max, long declared) {
      this.max = max;
      this.declared = declared;
    }

    /** Answers read until {@code deadlineNanos} (of {@link System#nanoTime}) at most, and a moment more when the headers came just before it. */
    static HttpResponse.BodyHandler<String> handler(int max, long deadlineNanos) {
      return info -> {
        CappedBody b = new CappedBody(max, info.headers().firstValueAsLong("Content-Length").orElse(-1));
        long left = Math.max(BODY_GRACE.toNanos(), deadlineNanos - System.nanoTime());
        java.util.concurrent.ScheduledFuture<?> timer = DEADLINES.schedule(b::tooSlow, left, TimeUnit.NANOSECONDS);
        b.body.whenComplete((text, err) -> timer.cancel(false));
        return b;
      };
    }

    @Override
    public CompletionStage<String> getBody() {
      return body;
    }

    @Override
    public void onSubscribe(Flow.Subscription s) {
      subscription = s;
      if (body.isDone()) {
        s.cancel();
      } else if (declared > max) {
        s.cancel();
        tooLarge();
      } else {
        s.request(Long.MAX_VALUE);
      }
    }

    @Override
    public void onNext(List<ByteBuffer> items) {
      if (body.isDone()) return;
      for (ByteBuffer b : items) {
        if (buffer.size() + (long) b.remaining() > max) {
          subscription.cancel();
          tooLarge();
          return;
        }
        byte[] bytes = new byte[b.remaining()];
        b.get(bytes);
        buffer.write(bytes, 0, bytes.length);
      }
    }

    @Override
    public void onError(Throwable t) {
      body.completeExceptionally(t);
    }

    @Override
    public void onComplete() {
      body.complete(buffer.toString(StandardCharsets.UTF_8));
    }

    private void tooLarge() {
      body.completeExceptionally(new IOException("its answer is larger than " + max + " bytes"));
    }

    /** The deadline passed with the answer still coming in: the call fails and the connection is given up. */
    private void tooSlow() {
      if (!body.completeExceptionally(new java.net.http.HttpTimeoutException("its answer did not finish in time"))) return;
      Flow.Subscription s = subscription;
      if (s != null) s.cancel();
    }
  }
}
