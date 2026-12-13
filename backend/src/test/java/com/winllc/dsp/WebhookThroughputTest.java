package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import com.winllc.dsp.integration.IntegrationProperties;
import com.winllc.dsp.webhooks.Deliveries;
import com.winllc.dsp.webhooks.WebhookService;
import com.winllc.dsp.webhooks.Webhooks;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * How fast webhooks go out (HOOK-02, HOOK-04): a backlog drains without the 2 s wait after every
 * 20 attempts, different webhooks are sent to at once (each still one request at a time), and an
 * unexpected error in one attempt counts against that delivery instead of ending the run.
 */
class WebhookThroughputTest extends ApiTestSupport {
  @Autowired WebhookService service;
  @Autowired Webhooks webhooks;
  @Autowired IntegrationProperties props;

  /** An HTTPS receiver answering 204 after {@code delay}, several requests at once, counting them per path. */
  static final class Receiver implements AutoCloseable {
    final HttpsServer server;
    final ExecutorService threads = Executors.newFixedThreadPool(16);
    final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    final Map<String, AtomicInteger> open = new ConcurrentHashMap<>();
    final Map<String, AtomicInteger> mostAtOnce = new ConcurrentHashMap<>();
    final AtomicInteger openAll = new AtomicInteger();
    final AtomicInteger mostAtOnceAll = new AtomicInteger();

    Receiver(SSLContext tls, Duration delay) throws IOException {
      server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      server.setHttpsConfigurator(new HttpsConfigurator(tls));
      server.setExecutor(threads);
      server.createContext("/", exchange -> {
        String path = exchange.getRequestURI().getPath();
        exchange.getRequestBody().readAllBytes();
        int now = open.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
        mostAtOnce.computeIfAbsent(path, k -> new AtomicInteger()).accumulateAndGet(now, Math::max);
        mostAtOnceAll.accumulateAndGet(openAll.incrementAndGet(), Math::max);
        try {
          Thread.sleep(delay.toMillis());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        open.get(path).decrementAndGet();
        openAll.decrementAndGet();
        hits.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
      });
      server.start();
    }

    String url(String path) {
      return "https://localhost:" + server.getAddress().getPort() + path;
    }

    int hits(String path) {
      AtomicInteger n = hits.get(path);
      return n == null ? 0 : n.get();
    }

    int mostAtOnce(String path) {
      AtomicInteger n = mostAtOnce.get(path);
      return n == null ? 0 : n.get();
    }

    @Override
    public void close() {
      server.stop(0);
      threads.shutdownNow();
    }
  }

  private String hook(String url) throws IOException {
    return webhooks.create("throughput " + System.nanoTime(), url, List.of("entry.changed"), List.of(), true, "admin").webhook().id();
  }

  private void remove(String... ids) throws IOException {
    for (String id : ids) {
      webhooks.delete(id);
      service.deliveries().cancel(id, "test over");
    }
    service.deliveries().flush();
  }

  private long delivered(String webhookId, int of) {
    return service.deliveries().recent(webhookId, of).stream().filter(d -> Deliveries.DELIVERED.equals(d.status())).count();
  }

  @Test
  void aBacklogDrainsWithoutWaitingBetweenRuns() throws Exception {
    WebhookRuns.Tls tls = WebhookRuns.localhostTls();
    int backlog = 300;
    service.pauseBackground(true);
    try (Receiver receiver = new Receiver(tls.server(), Duration.ZERO)) {
      WebhookRuns.sendLocally(service, tls, Duration.ofSeconds(5));
      String id = hook(receiver.url("/backlog"));
      try {
        assertThat(service.deliveries().enqueue(WebhookRuns.due(id, backlog, Duration.ZERO))).isEqualTo(backlog);
        long started = System.nanoTime();
        service.pauseBackground(false);
        // Before: at most 10 attempts per webhook in a run, and a run every 2 s: 60 s for 300.
        long deadline = started + Duration.ofSeconds(25).toNanos();
        while (delivered(id, backlog) < backlog && System.nanoTime() < deadline) Thread.sleep(100);
        Duration took = Duration.ofNanos(System.nanoTime() - started);
        System.out.println("Webhook backlog of " + backlog + " drained in " + took.toMillis() + " ms");
        assertThat(delivered(id, backlog)).isEqualTo(backlog);
        assertThat(receiver.hits("/backlog")).isEqualTo(backlog);
        assertThat(took).isLessThan(Duration.ofSeconds(20));
      } finally {
        service.pauseBackground(true);
        remove(id);
      }
    } finally {
      service.pauseBackground(false);
    }
  }

  @Test
  void differentWebhooksAreSentToAtOnceButEachOneRequestAtATime() throws Exception {
    WebhookRuns.Tls tls = WebhookRuns.localhostTls();
    service.pauseBackground(true);
    try (Receiver receiver = new Receiver(tls.server(), Duration.ofMillis(300))) {
      WebhookRuns.sendLocally(service, tls, Duration.ofSeconds(5));
      String a = hook(receiver.url("/a"));
      String b = hook(receiver.url("/b"));
      String c = hook(receiver.url("/c"));
      try {
        for (String id : List.of(a, b, c)) service.deliveries().enqueue(WebhookRuns.due(id, 3, Duration.ZERO));
        long started = System.nanoTime();
        assertThat(service.dispatch()).isEqualTo(9);
        Duration took = Duration.ofNanos(System.nanoTime() - started);
        System.out.println("9 deliveries to 3 webhooks answering in 300 ms: one run took " + took.toMillis() + " ms");
        for (String path : List.of("/a", "/b", "/c")) {
          assertThat(receiver.hits(path)).isEqualTo(3);
          assertThat(receiver.mostAtOnce(path)).as("requests to %s at once", path).isEqualTo(1);
        }
        assertThat(receiver.mostAtOnceAll.get()).isGreaterThan(1);
        // One after the other: 9 × 300 ms.
        assertThat(took).isLessThan(Duration.ofMillis(2_200));
      } finally {
        remove(a, b, c);
      }
    } finally {
      service.pauseBackground(false);
    }
  }

  /**
   * HOOK-07: deliveries that fail together are not all tried again in the same second. Twelve
   * webhooks whose receiver refuses connections fail within milliseconds of each other; their next
   * attempts spread over the back-off step's random share (up to 6 s of 30 s), never sooner.
   */
  @Test
  void retriesOfDeliveriesThatFailedTogetherAreSpreadOut() throws Exception {
    WebhookRuns.Tls tls = WebhookRuns.localhostTls();
    int port;
    try (java.net.ServerSocket closed = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = closed.getLocalPort();
    }
    service.pauseBackground(true);
    List<String> ids = new ArrayList<>();
    try {
      WebhookRuns.sendLocally(service, tls, Duration.ofSeconds(5));
      for (int i = 0; i < 12; i++) ids.add(hook("https://localhost:" + port + "/refused" + i));
      for (String id : ids) service.deliveries().enqueue(WebhookRuns.due(id, 1, Duration.ZERO));
      Instant before = Instant.now();
      service.dispatch();
      Instant after = Instant.now();
      List<Instant> next = new ArrayList<>();
      for (String id : ids) {
        Deliveries.Delivery d = service.deliveries().recent(id, 5).get(0);
        assertThat(d.attempts()).isEqualTo(1);
        next.add(d.nextAttemptAt());
      }
      Instant first = next.stream().min(Instant::compareTo).orElseThrow();
      Instant last = next.stream().max(Instant::compareTo).orElseThrow();
      System.out.printf("12 deliveries failing at once (in %d ms): retries spread over %d ms%n", Duration.between(before, after).toMillis(),
          Duration.between(first, last).toMillis());
      assertThat(first).isAfterOrEqualTo(before.plusSeconds(30));
      assertThat(last).isBeforeOrEqualTo(after.plusSeconds(36));
      assertThat(Duration.between(first, last)).isGreaterThan(Duration.ofSeconds(1));
    } finally {
      remove(ids.toArray(String[]::new));
      service.pauseBackground(false);
    }
  }

  /** The outbox, except that recording a delivery as delivered fails for the ids given. */
  private static Deliveries failingToRecord(Deliveries real, Set<String> ids) {
    return new Deliveries() {
      @Override
      public int enqueue(List<Delivery> deliveries) {
        return real.enqueue(deliveries);
      }

      @Override
      public void flush() {
        real.flush();
      }

      @Override
      public List<Delivery> claim(Instant now, int limit, Duration lease, Set<String> skip) {
        return real.claim(now, limit, lease, skip);
      }

      @Override
      public int postpone(String webhookId, String triedId, Instant until) {
        return real.postpone(webhookId, triedId, until);
      }

      @Override
      public void record(Delivery delivery) {
        if (ids.contains(delivery.id()) && DELIVERED.equals(delivery.status())) throw new IllegalStateException("store failure (test)");
        real.record(delivery);
      }

      @Override
      public List<Delivery> recent(String webhookId, int limit) {
        return real.recent(webhookId, limit);
      }

      @Override
      public void cancel(String webhookId, String reason) {
        real.cancel(webhookId, reason);
      }

      @Override
      public void purge(Instant before) {
        real.purge(before);
      }
    };
  }

  @Test
  void anUnexpectedErrorCountsAsAFailedAttemptAndTheRunGoesOn() throws Exception {
    WebhookRuns.Tls tls = WebhookRuns.localhostTls();
    int maxAttempts = props.getWebhooks().getMaxAttempts();
    service.pauseBackground(true);
    Deliveries real = service.deliveries();
    try (Receiver receiver = new Receiver(tls.server(), Duration.ZERO)) {
      WebhookRuns.sendLocally(service, tls, Duration.ofSeconds(5));
      String id = hook(receiver.url("/errors"));
      try {
        List<Deliveries.Delivery> due = new ArrayList<>();
        due.addAll(WebhookRuns.due(id, 1, Duration.ofMinutes(1))); // the oldest: tried first
        due.addAll(WebhookRuns.due(id, 2, Duration.ZERO));
        real.enqueue(due);
        String bad = due.get(0).id();
        props.getWebhooks().setMaxAttempts(1);
        service.use(failingToRecord(real, Set.of(bad)));

        service.dispatch();

        // The run went on after the error: the other two were sent and recorded.
        assertThat(receiver.hits("/errors")).isEqualTo(3);
        List<Deliveries.Delivery> rows = real.recent(id, 10);
        assertThat(rows).filteredOn(d -> d.id().equals(bad)).singleElement().satisfies(d -> {
          // Out of attempts: failed, not retried for ever.
          assertThat(d.status()).isEqualTo(Deliveries.FAILED);
          assertThat(d.lastError()).contains("unexpected error");
        });
        assertThat(rows).filteredOn(d -> !d.id().equals(bad)).hasSize(2).allMatch(d -> Deliveries.DELIVERED.equals(d.status()));
      } finally {
        service.use(real);
        props.getWebhooks().setMaxAttempts(maxAttempts);
        remove(id);
      }
    } finally {
      service.pauseBackground(false);
    }
  }
}
