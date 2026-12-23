package com.winllc.dsp.groups;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.winllc.dsp.web.ApiException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;

/**
 * GRP-01: a governance console that fails or is slow is asked less (failures remembered, a circuit
 * breaker), and a group list waits a bounded time for it.
 */
class GovernanceClientTest {
  /** A lookup's answer, from the written contract (src/test/resources/governance). */
  static final String OK = GovernanceContract.answer("lookup-requestable");

  HttpServer console;
  ExecutorService handlers;
  final AtomicInteger calls = new AtomicInteger();
  /** The Authorization header of the last call that arrived. */
  final AtomicReference<String> authorization = new AtomicReference<>();
  /** The status the console answers with. */
  volatile int status = 200;
  /** When set, answers every call instead of the default answers. */
  volatile com.sun.net.httpserver.HttpHandler answer;
  GovernanceProperties props;
  /** Held by every lookup until counted down (a console that is slow to answer). */
  volatile CountDownLatch hold = new CountDownLatch(0);
  final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-12T10:00:00Z"));
  GovernanceClient client;

  @BeforeEach
  void start() throws IOException {
    console = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    handlers = Executors.newCachedThreadPool();
    console.setExecutor(handlers);
    console.createContext("/api/v1/governance/", ex -> {
      calls.incrementAndGet();
      authorization.set(ex.getRequestHeaders().getFirst("Authorization"));
      com.sun.net.httpserver.HttpHandler custom = answer;
      if (custom != null) {
        try {
          custom.handle(ex);
        } catch (IOException e) {
          // The client stopped reading.
        } finally {
          ex.close();
        }
        return;
      }
      try {
        hold.await(15, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      byte[] b = (status == 200 ? OK : "{\"message\":\"down for maintenance\"}").getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(status, b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    console.start();
    props = new GovernanceProperties();
    props.setUrl("http://127.0.0.1:" + console.getAddress().getPort());
    props.setToken("sdt_test");
    props.setSystems("*=sys-1");
    Clock clock = new Clock() {
      @Override
      public java.time.ZoneId getZone() {
        return ZoneOffset.UTC;
      }

      @Override
      public Clock withZone(java.time.ZoneId zone) {
        return this;
      }

      @Override
      public Instant instant() {
        return now.get();
      }
    };
    client = new GovernanceClient(props, JsonMapper.builder().build(), clock);
  }

  @AfterEach
  void stop() {
    over.countDown();
    hold.countDown();
    console.stop(0);
    handlers.shutdownNow();
  }

  static String dn(int i) {
    return "cn=g" + i + ",ou=groups,dc=example,dc=com";
  }

  void advance(Duration d) {
    now.set(now.get().plus(d));
  }

  ApiException failure(String dn) {
    try {
      client.lookup("sys-1", dn);
    } catch (ApiException e) {
      return e;
    }
    throw new AssertionError("The lookup of " + dn + " answered");
  }

  @Test
  void aFailingConsoleIsAskedLessAndThenNotAtAllUntilItMayHaveRecovered() {
    status = 503;
    for (int i = 0; i < GovernanceClient.BREAKER_FAILURES; i++) assertThat(failure(dn(i)).status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(calls.get()).isEqualTo(GovernanceClient.BREAKER_FAILURES);
    // The same group again: its failure is remembered.
    assertThat(failure(dn(0)).status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    // Another group: the breaker is open, nothing is sent.
    assertThat(failure(dn(10)).getMessage()).contains("hasn't been answering");
    assertThat(calls.get()).isEqualTo(GovernanceClient.BREAKER_FAILURES);

    // Once it has been open long enough, one call tries the console again; it has recovered.
    status = 200;
    advance(GovernanceClient.BREAKER_OPEN.plusSeconds(1));
    assertThat(client.lookup("sys-1", dn(10)).requestable()).isTrue();
    assertThat(client.lookup("sys-1", dn(11)).requestable()).isTrue();
    assertThat(calls.get()).isEqualTo(GovernanceClient.BREAKER_FAILURES + 2);
    // A failure remembered earlier lasts its own time, then the group is asked again.
    assertThat(failure(dn(0)).status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    advance(GovernanceClient.FAILURE_TTL);
    assertThat(client.lookup("sys-1", dn(0)).requestable()).isTrue();
    assertThat(calls.get()).isEqualTo(GovernanceClient.BREAKER_FAILURES + 3);
  }

  @Test
  void aProbeThatFailsOpensTheBreakerAgain() {
    status = 503;
    for (int i = 0; i < GovernanceClient.BREAKER_FAILURES; i++) failure(dn(i));
    advance(GovernanceClient.BREAKER_OPEN.plusSeconds(1));
    failure(dn(20));
    assertThat(calls.get()).isEqualTo(GovernanceClient.BREAKER_FAILURES + 1);
    failure(dn(21));
    assertThat(calls.get()).isEqualTo(GovernanceClient.BREAKER_FAILURES + 1);
  }

  @Test
  void anAnswerOfTheConsoleIsNotAFailure() {
    status = 404;
    for (int i = 0; i < GovernanceClient.BREAKER_FAILURES + 2; i++) assertThat(failure(dn(i)).status()).isEqualTo(HttpStatus.NOT_FOUND);
    // Nor remembered as one: asked again.
    failure(dn(0));
    assertThat(calls.get()).isEqualTo(GovernanceClient.BREAKER_FAILURES + 3);
  }

  @Test
  void aListWaitsItsBudgetAndKeepsTheLaterAnswers() throws Exception {
    hold = new CountDownLatch(1);
    List<String> dns = List.of(dn(1), dn(2), dn(3), dn(4), dn(5));
    long t0 = System.nanoTime();
    assertThat(client.lookupAll("sys-1", dns, Duration.ofMillis(300))).isEmpty();
    assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(2));
    // A second list while those are out asks for nothing more.
    assertThat(client.lookupAll("sys-1", dns, Duration.ofMillis(300))).isEmpty();
    assertThat(calls.get()).isEqualTo(5);

    hold.countDown();
    Map<String, GovernanceClient.Lookup> answered = Map.of();
    for (int i = 0; i < 50 && answered.size() < 5; i++) {
      Thread.sleep(100);
      answered = client.lookupAll("sys-1", dns, Duration.ofMillis(1));
    }
    assertThat(answered).containsOnlyKeys(dns);
    assertThat(answered.values()).allMatch(GovernanceClient.Lookup::requestable);
    assertThat(calls.get()).isEqualTo(5);
  }

  @Test
  void listsTogetherHaveABoundedNumberOfLookupsInFlight() throws Exception {
    hold = new CountDownLatch(1);
    List<String> dns = new ArrayList<>();
    for (int i = 0; i < 60; i++) dns.add(dn(i));
    List<CompletableFuture<Map<String, GovernanceClient.Lookup>>> lists = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      List<String> part = dns.subList(i * 20, i * 20 + 20);
      lists.add(CompletableFuture.supplyAsync(() -> client.lookupAll("sys-1", part, Duration.ofMillis(500))));
    }
    for (var l : lists) assertThat(l.get(5, TimeUnit.SECONDS)).isEmpty();
    assertThat(calls.get()).isLessThanOrEqualTo(GovernanceClient.MAX_IN_FLIGHT);
  }

  @Test
  void aLookupGivesUpAfterItsTimeout() {
    hold = new CountDownLatch(1);
    long t0 = System.nanoTime();
    assertThat(failure(dn(1)).status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    Duration took = Duration.ofNanos(System.nanoTime() - t0);
    assertThat(took).isGreaterThanOrEqualTo(GovernanceClient.LOOKUP_TIMEOUT.minusMillis(100))
        .isLessThan(GovernanceClient.LOOKUP_TIMEOUT.plusSeconds(2));
  }

  @Test
  void anOpenBreakerAlsoStopsLists() {
    status = 503;
    for (int i = 0; i < GovernanceClient.BREAKER_FAILURES; i++) failure(dn(i));
    assertThat(client.lookupAll("sys-1", List.of(dn(30), dn(31)), Duration.ofSeconds(1))).isEmpty();
    assertThat(calls.get()).isEqualTo(GovernanceClient.BREAKER_FAILURES);
  }

  @Test
  void forgetClosesTheBreaker() {
    status = 503;
    for (int i = 0; i < GovernanceClient.BREAKER_FAILURES; i++) failure(dn(i));
    assertThatThrownBy(() -> client.lookup("sys-1", dn(30))).isInstanceOf(ApiException.class);
    status = 200;
    client.forget();
    assertThat(client.lookup("sys-1", dn(0)).requestable()).isTrue();
    assertThat(client.lookup("sys-1", dn(30)).requestable()).isTrue();
  }

  /** Answers every call with {@code status} and {@code body}. */
  void answerWith(int status, String body) {
    answer = ex -> {
      byte[] b = body.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(status, b.length);
      ex.getResponseBody().write(b);
    };
  }

  // P2-GRP-02: an answer that starts and then stalls.

  /** Counted down when the test is over: answers stalled by {@link #stallHalfWay} stay stalled until then. */
  final CountDownLatch over = new CountDownLatch(1);

  /**
   * Answers with headers and the start of a body, then nothing more, with the connection left
   * open, for as long as the test runs (also once {@link #answer} is something else again).
   */
  void stallHalfWay() {
    CountDownLatch until = over;
    answer = ex -> {
      byte[] b = OK.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b, 0, 10);
      ex.getResponseBody().flush();
      try {
        until.await(5, TimeUnit.MINUTES);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    };
  }

  /**
   * The request's timeout ends when the headers arrive; the body had no deadline, so a call whose
   * answer stalled never returned (the page, the request form, "My requests" and the refresh job
   * hung on it).
   */
  @Test
  @org.junit.jupiter.api.Timeout(40)
  void anAnswerThatStallsHalfWayFailsLikeAnyOther() {
    stallHalfWay();
    long t0 = System.nanoTime();
    assertThat(failure(dn(1)).status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(GovernanceClient.LOOKUP_TIMEOUT.plusSeconds(2));
    // Like a call that got no answer: remembered as a failure of this group for a minute.
    assertThat(failure(dn(1)).getMessage()).isEqualTo(GovernanceClient.UNREACHABLE);
    assertThat(calls.get()).isEqualTo(1);
  }

  /**
   * Each stalled lookup of a list kept its permit for good: after sixteen, no list asked the
   * console about anything until the process was restarted.
   */
  @Test
  @org.junit.jupiter.api.Timeout(40)
  void stalledLookupsOfAListGiveTheirPermitsBack() throws Exception {
    stallHalfWay();
    List<String> dns = new ArrayList<>();
    for (int i = 0; i < GovernanceClient.MAX_IN_FLIGHT; i++) dns.add(dn(i));
    assertThat(client.lookupAll("sys-1", dns, Duration.ofMillis(300))).isEmpty();
    assertThat(calls.get()).isEqualTo(GovernanceClient.MAX_IN_FLIGHT);
    // Every permit is out: nothing more is asked while they are.
    assertThat(client.lookupAll("sys-1", List.of(dn(100)), Duration.ofMillis(100))).isEmpty();
    assertThat(calls.get()).isEqualTo(GovernanceClient.MAX_IN_FLIGHT);

    // The stalled answers run out of time (their connections are still open and silent), and
    // the console answers new calls again (and the breaker's time has passed).
    Thread.sleep(GovernanceClient.LOOKUP_TIMEOUT.plusMillis(1500).toMillis());
    answer = null;
    advance(GovernanceClient.BREAKER_OPEN.plusSeconds(1));
    List<String> more = new ArrayList<>();
    for (int i = 200; i < 200 + GovernanceClient.MAX_IN_FLIGHT; i++) more.add(dn(i));
    // The first call after the breaker's time is its probe (one at a time); the list after it asks about all.
    client.lookupAll("sys-1", more, Duration.ofSeconds(2));
    assertThat(client.lookupAll("sys-1", more, Duration.ofSeconds(2))).hasSize(GovernanceClient.MAX_IN_FLIGHT);
  }

  /** A probe whose answer stalled kept the breaker's one probe for good: every call was refused, also once the console was back. */
  @Test
  @org.junit.jupiter.api.Timeout(40)
  void aProbeWhoseAnswerStallsDoesNotKeepTheBreakerShut() throws Exception {
    status = 503;
    for (int i = 0; i < GovernanceClient.BREAKER_FAILURES; i++) failure(dn(i));
    advance(GovernanceClient.BREAKER_OPEN.plusSeconds(1));
    stallHalfWay();
    assertThat(failure(dn(50)).status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    // The console is back, and the breaker's time has passed again: the next call is let through and answered.
    status = 200;
    answer = null;
    advance(GovernanceClient.BREAKER_OPEN.plusSeconds(1));
    assertThat(client.lookup("sys-1", dn(51)).requestable()).isTrue();
  }

  // P2-GRP-04: a list waits for its turn.

  /**
   * A list started at most sixteen lookups and gave the rest up at once, however fast the console
   * was: 16 of 100 groups were offered on the first view, 32 on the second.
   */
  @Test
  void aListOfAHundredGroupsAsksAboutThemAllWithinItsBudget() {
    answer = ex -> {
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      byte[] b = OK.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b);
    };
    List<String> dns = new ArrayList<>();
    for (int i = 0; i < 100; i++) dns.add(dn(i));
    long t0 = System.nanoTime();
    Map<String, GovernanceClient.Lookup> answered = client.lookupAll("sys-1", dns, Duration.ofMillis(1500));
    Duration took = Duration.ofNanos(System.nanoTime() - t0);
    System.out.println("100 lookups of a console answering in 20 ms: " + answered.size() + " answered in " + took.toMillis() + " ms");
    assertThat(answered).hasSize(100);
    assertThat(took).isLessThan(Duration.ofMillis(1500));
    assertThat(calls.get()).isEqualTo(100);
  }

  /** A slow console still costs a list no more than its budget. */
  @Test
  void aListWaitingForItsTurnStillEndsWithinItsBudget() {
    hold = new CountDownLatch(1);
    List<String> dns = new ArrayList<>();
    for (int i = 0; i < 100; i++) dns.add(dn(i));
    long t0 = System.nanoTime();
    assertThat(client.lookupAll("sys-1", dns, Duration.ofMillis(400))).isEmpty();
    assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofMillis(1500));
    assertThat(calls.get()).isLessThanOrEqualTo(GovernanceClient.MAX_IN_FLIGHT);
  }

  // P2-GRP-10: the states of several requests at once.

  @Test
  void theStatesOfSeveralRequestsAreAskedForTogether() {
    answer = ex -> {
      try {
        Thread.sleep(300);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      String id = ex.getRequestURI().getPath().replaceAll(".*/requests/([^/]+)/state", "$1");
      byte[] b = ("{\"id\":\"" + id + "\",\"state\":\"in_review\",\"detail\":\"with " + id + "\"}").getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders("g-404".equals(id) ? 404 : 200, b.length);
      ex.getResponseBody().write(b);
    };
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < 10; i++) ids.add("g-" + i);
    ids.add("g-404");
    long t0 = System.nanoTime();
    Map<String, GovernanceClient.Remote> states = client.states(ids, Duration.ofMillis(1500));
    Duration took = Duration.ofNanos(System.nanoTime() - t0);
    System.out.println("The states of 10 requests of a console answering in 300 ms: " + took.toMillis() + " ms");
    // One after another this took 3.3 s.
    assertThat(took).isLessThan(Duration.ofMillis(1200));
    assertThat(states).containsOnlyKeys(ids.subList(0, 10));
    assertThat(states.get("g-3")).isEqualTo(new GovernanceClient.Remote("g-3", "in_review", "with g-3"));
    assertThat(calls.get()).isEqualTo(11);

    // An id given twice is asked about once.
    assertThat(client.states(List.of("g-1", "g-1"), Duration.ofMillis(1500))).containsOnlyKeys("g-1");
    assertThat(calls.get()).isEqualTo(12);
  }

  @Test
  void statesTheConsoleDoesNotGiveInTimeAreLeftOut() {
    hold = new CountDownLatch(1);
    long t0 = System.nanoTime();
    assertThat(client.states(List.of("g-1", "g-2"), Duration.ofMillis(300))).isEmpty();
    assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofMillis(1200));
    // Asked about again the next time.
    hold.countDown();
    hold = new CountDownLatch(0);
    answerWith(200, "{\"state\":\"completed\"}");
    Map<String, GovernanceClient.Remote> states = Map.of();
    for (int i = 0; i < 50 && states.size() < 2; i++) states = client.states(List.of("g-1", "g-2"), Duration.ofMillis(500));
    assertThat(states).containsOnlyKeys("g-1", "g-2");
  }

  // GRP-20: what the console sends is bounded and not shown to people as it is.

  @Test
  void anAnswerLargerThanTheCapIsNotReadWhole() {
    AtomicInteger written = new AtomicInteger();
    // Without a length, in chunks: 16 MB of a JSON string.
    answer = ex -> {
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, 0);
      byte[] chunk = new byte[64 * 1024];
      java.util.Arrays.fill(chunk, (byte) 'a');
      ex.getResponseBody().write("{\"id\":\"".getBytes(StandardCharsets.UTF_8));
      for (int i = 0; i < 256; i++) {
        ex.getResponseBody().write(chunk);
        written.addAndGet(chunk.length);
      }
    };
    long t0 = System.nanoTime();
    ApiException e = failure(dn(1));
    assertThat(e.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(e.getMessage()).isEqualTo(GovernanceClient.UNREACHABLE);
    assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(4));
    // A declared length over the cap: refused before the body is read.
    answer = ex -> {
      ex.sendResponseHeaders(200, 10_000_000);
      ex.getResponseBody().write(new byte[GovernanceClient.MAX_ANSWER_BYTES + 1]);
    };
    assertThat(failure(dn(2)).getMessage()).isEqualTo(GovernanceClient.UNREACHABLE);
    // A list's lookups too.
    assertThat(client.lookupAll("sys-1", List.of(dn(3)), Duration.ofSeconds(3))).isEmpty();
    // An answer under the cap is read as before.
    client.forget();
    answerWith(200, OK);
    assertThat(client.lookup("sys-1", dn(4)).requestable()).isTrue();
  }

  @Test
  void theConsolesErrorTextAndNetworkErrorsAreNotShownToPeople() throws Exception {
    String internal = "{\"message\":\"ERROR: relation governance_items does not exist at db-internal-7.corp:5432 (pgjdbc)\"}";
    Map<Integer, HttpStatus> statuses = Map.of(400, HttpStatus.BAD_REQUEST, 403, HttpStatus.FORBIDDEN, 404, HttpStatus.NOT_FOUND, 409,
        HttpStatus.CONFLICT, 401, HttpStatus.BAD_GATEWAY, 500, HttpStatus.BAD_GATEWAY);
    int i = 0;
    for (Map.Entry<Integer, HttpStatus> s : statuses.entrySet()) {
      client.forget();
      answerWith(s.getKey(), internal);
      ApiException e = failure(dn(100 + i++));
      assertThat(e.status()).as("console status %d", s.getKey()).isEqualTo(s.getValue());
      assertThat(e.getMessage()).as("console status %d", s.getKey()).startsWith("The governance console")
          .doesNotContain("db-internal").doesNotContain("relation").doesNotContain("Governance:");
      assertThatThrownBy(() -> client.state("r-1")).isInstanceOfSatisfying(ApiException.class,
          x -> assertThat(x.getMessage()).doesNotContain("db-internal"));
    }
    // No answer at all: the network error (address, port) isn't shown either.
    client.forget();
    int port = console.getAddress().getPort();
    console.stop(0);
    ApiException down = failure(dn(200));
    assertThat(down.getMessage()).isEqualTo(GovernanceClient.UNREACHABLE).doesNotContain(String.valueOf(port));
    assertThatThrownBy(() -> client.submit("alice", "e-1", "why")).isInstanceOfSatisfying(ApiException.class,
        x -> assertThat(x.getMessage()).isEqualTo(GovernanceClient.UNREACHABLE));
  }

  @Test
  void anAcceptedRequestWithoutAUsableIdIsAnErrorNotACrash() {
    for (String body : List.of("{\"state\":\"pending\"}", "[]", "{\"id\":null}", "{\"id\":\"\"}", "{\"id\":{\"x\":1}}",
        "{\"id\":\"../../admin\"}", "{\"id\":\"javascript:alert(1)//x y\"}", "not json")) {
      answerWith(201, body);
      assertThatThrownBy(() -> client.submit("alice", "e-1", "why", null, "req-1")).as(body).isInstanceOfSatisfying(ApiException.class,
          e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_GATEWAY));
    }
    answerWith(201, "{\"id\":\"3f2a9c1e-77aa-4d0b-9b1e-1c2d3e4f5a6b\",\"state\":\"pending\"}");
    assertThat(client.submit("alice", "e-1", "why", null, "req-1").id()).isEqualTo("3f2a9c1e-77aa-4d0b-9b1e-1c2d3e4f5a6b");
    answerWith(201, "{\"id\":4711,\"state\":\"pending\"}");
    assertThat(client.submit("alice", "e-1", "why", null, "req-2").id()).isEqualTo("4711");
  }

  @Test
  void aRequestsStateAndDetailAreCut() {
    answerWith(200, "{\"state\":\"" + "s".repeat(500) + "\",\"detail\":\"" + "d".repeat(50_000) + "\"}");
    GovernanceClient.Remote r = client.state("r-1");
    assertThat(r.state()).hasSize(GovernanceClient.MAX_STATE_CHARS);
    assertThat(r.detail()).hasSize(GovernanceClient.MAX_DETAIL_CHARS);
    answerWith(200, "{\"state\":{\"nested\":true},\"detail\":[1,2]}");
    r = client.state("r-1");
    assertThat(r.state()).isEmpty();
    assertThat(r.detail()).isEmpty();
  }

  /**
   * A client whose requests all arrive at the console stub, whatever host the address names (the
   * stub stands in as its HTTP proxy): what the client is willing to send to another host is then
   * seen, where a name that doesn't resolve would fail the same way with or without the guard
   * (P2-TEST-02).
   */
  GovernanceClient clientRoutedToTheStub() {
    java.net.http.HttpClient routed = java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
        .proxy(java.net.ProxySelector.of(new java.net.InetSocketAddress("127.0.0.1", console.getAddress().getPort()))).build();
    return new GovernanceClient(props, JsonMapper.builder().build(), Clock.systemUTC(), routed);
  }

  @Test
  void theTokenIsNotSentOverHttpToAnotherHost() {
    props.setUrl("http://governance.example:" + console.getAddress().getPort());
    client = clientRoutedToTheStub();
    assertThat(failure(dn(1)).getMessage()).isEqualTo(GovernanceClient.UNREACHABLE);
    assertThatThrownBy(() -> client.submit("alice", "e-1", "why")).isInstanceOf(ApiException.class);
    assertThat(calls.get()).as("requests that left for the other host").isZero();
  }

  @Test
  void theRoutedClientDoesReachTheStubWhereHttpIsAllowed() {
    // The check above means something only if a request to that host would have arrived.
    props.setUrl("http://governance.example:" + console.getAddress().getPort());
    props.setAllowHttp(true);
    client = clientRoutedToTheStub();
    client.lookup("sys-1", dn(1));
    assertThat(calls.get()).isEqualTo(1);
    assertThat(authorization.get()).isEqualTo("Bearer sdt_test");
  }
}
