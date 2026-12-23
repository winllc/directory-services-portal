package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import com.winllc.dsp.integration.IntegrationProperties;
import com.winllc.dsp.webhooks.Deliveries;
import com.winllc.dsp.webhooks.UrlGuard;
import com.winllc.dsp.webhooks.WebhookSender;
import com.winllc.dsp.webhooks.WebhookService;
import com.winllc.dsp.webhooks.Webhooks;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * Webhook delivery runs against local receivers, for either outbox (the file alone, the table with
 * the shared database): a dead receiver is backed off as a whole, and one webhook can't take a
 * whole run. Each check pauses the service's background runs, so it sees exactly one run.
 */
public final class WebhookRuns {
  private WebhookRuns() {}

  /** TLS for a receiver on localhost (and hooks.example), and a client that trusts it. */
  public record Tls(SSLContext server, SSLContext client) {}

  public static Tls localhostTls() throws Exception {
    KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
    gen.initialize(256);
    KeyPair keys = gen.generateKeyPair();
    X500Name name = new X500Name("CN=localhost");
    Instant now = Instant.now();
    var builder = new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(now.toEpochMilli()), Date.from(now.minusSeconds(60)),
        Date.from(now.plus(Duration.ofDays(1))), name, keys.getPublic());
    builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[] {
        new GeneralName(GeneralName.dNSName, "localhost"), new GeneralName(GeneralName.dNSName, "hooks.example")}));
    X509Certificate cert = new JcaX509CertificateConverter()
        .getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate())));
    KeyStore ks = KeyStore.getInstance("PKCS12");
    ks.load(null, null);
    ks.setKeyEntry("server", keys.getPrivate(), "pw".toCharArray(), new X509Certificate[] {cert});
    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    kmf.init(ks, "pw".toCharArray());
    SSLContext serverTls = SSLContext.getInstance("TLS");
    serverTls.init(kmf.getKeyManagers(), null, null);
    KeyStore trust = KeyStore.getInstance("PKCS12");
    trust.load(null, null);
    trust.setCertificateEntry("server", cert);
    TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    tmf.init(trust);
    SSLContext clientTls = SSLContext.getInstance("TLS");
    clientTls.init(null, tmf.getTrustManagers(), null);
    return new Tls(serverTls, clientTls);
  }

  /** An HTTPS receiver that answers 204 after {@code delay}, counting requests per path. */
  public static final class Receiver implements AutoCloseable {
    private final HttpsServer server;
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();

    public Receiver(SSLContext tls, Duration delay) throws IOException {
      server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      server.setHttpsConfigurator(new HttpsConfigurator(tls));
      server.createContext("/", exchange -> {
        exchange.getRequestBody().readAllBytes();
        try {
          Thread.sleep(delay.toMillis());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        hits.computeIfAbsent(exchange.getRequestURI().getPath(), k -> new AtomicInteger()).incrementAndGet();
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
      });
      server.start();
    }

    public String url(String path) {
      return "https://localhost:" + server.getAddress().getPort() + path;
    }

    public int hits(String path) {
      AtomicInteger n = hits.get(path);
      return n == null ? 0 : n.get();
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }

  /** Accepts TCP connections and never answers (a receiver behind a black hole, or hung). */
  public static final class Blackhole implements AutoCloseable {
    private final ServerSocket socket;
    private final AtomicInteger connections = new AtomicInteger();
    private final List<Socket> held = new CopyOnWriteArrayList<>();

    public Blackhole() throws IOException {
      socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
      Thread t = new Thread(() -> {
        while (!socket.isClosed()) {
          try {
            held.add(socket.accept());
            connections.incrementAndGet();
          } catch (IOException e) {
            return;
          }
        }
      }, "test-blackhole");
      t.setDaemon(true);
      t.start();
    }

    public String url() {
      return "https://localhost:" + socket.getLocalPort() + "/dead";
    }

    public int connections() {
      return connections.get();
    }

    @Override
    public void close() throws IOException {
      socket.close();
      for (Socket s : held) s.close();
    }
  }

  /** Sends to localhost (allowed), with a short deadline. */
  public static void sendLocally(WebhookService service, Tls tls, Duration deadline) {
    UrlGuard guard = new UrlGuard(List.of("localhost"), host -> {
      if (host.equals("localhost")) return new InetAddress[] {InetAddress.getLoopbackAddress()};
      throw new UnknownHostException(host);
    });
    service.use(guard, new WebhookSender(tls.client(), Duration.ofMillis(500), Duration.ofSeconds(5), deadline));
  }

  /** {@code count} due deliveries for a webhook, made {@code age} ago. */
  public static List<Deliveries.Delivery> due(String webhookId, int count, Duration age) {
    Instant at = Instant.now().minus(age).truncatedTo(ChronoUnit.MILLIS);
    List<Deliveries.Delivery> out = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      out.add(new Deliveries.Delivery(UUID.randomUUID().toString(), webhookId, "evt_" + UUID.randomUUID(), "entry.changed", "{}",
          Deliveries.PENDING, 0, at, at, null, null, null, null));
    }
    return out;
  }

  private static String hook(Webhooks webhooks, String url) throws IOException {
    return webhooks.create("run " + System.nanoTime(), url, List.of("entry.changed"), List.of(), true, "admin").webhook().id();
  }

  public static void remove(WebhookService service, Webhooks webhooks, String... ids) throws IOException {
    for (String id : ids) {
      webhooks.delete(id);
      service.deliveries().cancel(id, "test over");
    }
    service.deliveries().flush();
  }

  /**
   * 200 due deliveries for a receiver that accepts the connection and never answers, queued before
   * a few for a live one: one run tries the dead receiver once, holds its webhook (leaving the rest
   * of its deliveries as they are: P2-CLU-01), delivers every live one, and ends well within its
   * budget; the held deliveries aren't tried again (in that run or the next), and the one that was
   * tried stays first in line.
   */
  public static void aDeadReceiverIsBackedOffAsAWhole(WebhookService service, Webhooks webhooks, IntegrationProperties props) throws Exception {
    Tls tls = localhostTls();
    Duration deadline = Duration.ofSeconds(1);
    service.pauseBackground(true);
    try (Blackhole dead = new Blackhole(); Receiver live = new Receiver(tls.server(), Duration.ZERO)) {
      sendLocally(service, tls, deadline);
      String deadHook = hook(webhooks, dead.url());
      String liveHook = hook(webhooks, live.url("/live"));
      try {
        assertThat(service.deliveries().enqueue(due(deadHook, 200, Duration.ofMinutes(5)))).isEqualTo(200);
        assertThat(service.deliveries().enqueue(due(liveHook, 5, Duration.ZERO))).isEqualTo(5);

        long started = System.nanoTime();
        service.dispatch();
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(live.hits("/live")).isEqualTo(5);
        assertThat(dead.connections()).isEqualTo(1);
        assertThat(took).isLessThan(props.getWebhooks().getRunBudget()).isLessThan(deadline.multipliedBy(2).plusSeconds(3));
        List<Deliveries.Delivery> deadRows = service.deliveries().recent(deadHook, 500);
        assertThat(deadRows).hasSize(200).allMatch(d -> Deliveries.PENDING.equals(d.status()));
        List<Deliveries.Delivery> tried = deadRows.stream().filter(d -> d.attempts() > 0).toList();
        assertThat(tried).hasSize(1);
        assertThat(tried.get(0).attempts()).isEqualTo(1);
        assertThat(tried.get(0).lastStatus()).isNull();
        assertThat(tried.get(0).lastError()).isNotBlank();
        // The webhook waits as a whole, for the first backoff step; its deliveries are as they were.
        Instant held = service.deliveries().heldUntil(deadHook);
        assertThat(held).isNotNull().isAfter(Instant.now().plusSeconds(20)).isBefore(Instant.now().plusSeconds(40));
        assertThat(deadRows).allMatch(d -> !d.nextAttemptAt().isAfter(Instant.now()), "no delivery of the dead webhook was moved");
        assertThat(service.deliveries().heldUntil(liveHook)).isNull();
        assertThat(service.deliveries().recent(liveHook, 10)).hasSize(5).allMatch(d -> Deliveries.DELIVERED.equals(d.status()));

        // Held: the next run doesn't try them either.
        service.dispatch();
        assertThat(dead.connections()).isEqualTo(1);
        assertThat(service.deliveries().recent(deadHook, 500)).filteredOn(d -> d.attempts() > 0).hasSize(1);

        // When the hold is over, the delivery that was tried is tried again (its attempts count on,
        // and with them the backoff grows), not an untried one at the first step each time.
        String first = tried.get(0).id();
        service.deliveries().release(deadHook);
        service.dispatch();
        assertThat(dead.connections()).isEqualTo(2);
        assertThat(service.deliveries().recent(deadHook, 500)).filteredOn(d -> d.attempts() > 0).singleElement().satisfies(d -> {
          assertThat(d.id()).isEqualTo(first);
          assertThat(d.attempts()).isEqualTo(2);
        });
        // The second step is two minutes.
        assertThat(service.deliveries().heldUntil(deadHook)).isAfter(Instant.now().plusSeconds(100));
      } finally {
        remove(service, webhooks, deadHook, liveHook);
      }
    } finally {
      service.pauseBackground(false);
    }
  }

  /**
   * One webhook gets at most 10 attempts of a run (the claim passes over the rest of its
   * deliveries, leaving them untouched); another webhook's deliveries go out in the same run.
   */
  public static void aWebhookGetsAtMostTenAttemptsARun(WebhookService service, Webhooks webhooks) throws Exception {
    Tls tls = localhostTls();
    service.pauseBackground(true);
    try (Receiver receiver = new Receiver(tls.server(), Duration.ZERO)) {
      sendLocally(service, tls, Duration.ofSeconds(2));
      String busy = hook(webhooks, receiver.url("/busy"));
      String other = hook(webhooks, receiver.url("/other"));
      try {
        service.deliveries().enqueue(due(busy, 15, Duration.ofMinutes(1)));
        service.deliveries().enqueue(due(other, 3, Duration.ZERO));
        service.dispatch();
        assertThat(receiver.hits("/busy")).isEqualTo(WebhookService.ENDPOINT_TRIES);
        assertThat(receiver.hits("/other")).isEqualTo(3);
        List<Deliveries.Delivery> left = service.deliveries().recent(busy, 20).stream().filter(d -> Deliveries.PENDING.equals(d.status())).toList();
        assertThat(left).hasSize(5).allMatch(d -> d.attempts() == 0 && !d.nextAttemptAt().isAfter(Instant.now()));
        // The next run sends them.
        service.dispatch();
        assertThat(receiver.hits("/busy")).isEqualTo(15);
      } finally {
        remove(service, webhooks, busy, other);
      }
    } finally {
      service.pauseBackground(false);
    }
  }

  /**
   * A receiver that answers slowly gets no more of a run than its time share: here 1 s, with
   * 400 ms answers, so at most 3 attempts; a quick receiver's deliveries still go out.
   */
  public static void aSlowReceiverGetsNoMoreThanItsTimeShare(WebhookService service, Webhooks webhooks) throws Exception {
    Tls tls = localhostTls();
    service.pauseBackground(true);
    service.endpointLimits(WebhookService.ENDPOINT_TRIES, Duration.ofSeconds(1));
    try (Receiver slow = new Receiver(tls.server(), Duration.ofMillis(400)); Receiver quick = new Receiver(tls.server(), Duration.ZERO)) {
      sendLocally(service, tls, Duration.ofSeconds(2));
      String slowHook = hook(webhooks, slow.url("/slow"));
      String quickHook = hook(webhooks, quick.url("/quick"));
      try {
        service.deliveries().enqueue(due(slowHook, 10, Duration.ofMinutes(1)));
        service.deliveries().enqueue(due(quickHook, 2, Duration.ZERO));
        service.dispatch();
        assertThat(slow.hits("/slow")).isBetween(1, 3);
        assertThat(quick.hits("/quick")).isEqualTo(2);
      } finally {
        remove(service, webhooks, slowHook, quickHook);
      }
    } finally {
      service.endpointLimits(WebhookService.ENDPOINT_TRIES, WebhookService.ENDPOINT_TIME);
      service.pauseBackground(false);
    }
  }

  /** No attempt starts after the run budget (here 1 s, with 400 ms answers: at most 3). */
  public static void noAttemptStartsAfterTheRunBudget(WebhookService service, Webhooks webhooks, IntegrationProperties props) throws Exception {
    Tls tls = localhostTls();
    Duration budget = props.getWebhooks().getRunBudget();
    Duration deadline = Duration.ofSeconds(2);
    service.pauseBackground(true);
    props.getWebhooks().setRunBudget(Duration.ofSeconds(1));
    try (Receiver slow = new Receiver(tls.server(), Duration.ofMillis(400))) {
      sendLocally(service, tls, deadline);
      String hook = hook(webhooks, slow.url("/slow"));
      try {
        service.deliveries().enqueue(due(hook, 10, Duration.ofMinutes(1)));
        long started = System.nanoTime();
        int attempted = service.dispatch();
        Duration took = Duration.ofNanos(System.nanoTime() - started);
        assertThat(slow.hits("/slow")).isBetween(1, 3);
        assertThat(attempted).isBetween(1, 3);
        // Ends within the budget plus the last attempt's deadline.
        assertThat(took).isLessThan(Duration.ofSeconds(1).plus(deadline).plusSeconds(1));
        assertThat(service.deliveries().recent(hook, 20)).filteredOn(d -> d.attempts() == 0).hasSizeGreaterThanOrEqualTo(7);
      } finally {
        remove(service, webhooks, hook);
      }
    } finally {
      props.getWebhooks().setRunBudget(budget);
      service.pauseBackground(false);
    }
  }

  /**
   * P2-CLU-01: {@code backlog} deliveries wait for a receiver that never answers, and a few for a
   * live one. An attempt on the dead one changes nothing about the deliveries behind it (it used
   * to move every one of them to a later time, at every attempt), the live one's are delivered in
   * the same run, and the run is no slower for the backlog.
   */
  public static void aLargeBacklogForADeadReceiverIsLeftAlone(WebhookService service, Webhooks webhooks, int backlog,
      java.util.function.Consumer<String> afterTheRun) throws Exception {
    Tls tls = localhostTls();
    Duration deadline = Duration.ofSeconds(1);
    service.pauseBackground(true);
    try (Blackhole dead = new Blackhole(); Receiver live = new Receiver(tls.server(), Duration.ZERO)) {
      sendLocally(service, tls, deadline);
      String deadHook = hook(webhooks, dead.url());
      String liveHook = hook(webhooks, live.url("/live"));
      try {
        List<Deliveries.Delivery> waiting = due(deadHook, backlog, Duration.ofMinutes(5));
        for (int i = 0; i < backlog; i += 5000) {
          List<Deliveries.Delivery> part = waiting.subList(i, Math.min(backlog, i + 5000));
          assertThat(service.deliveries().enqueue(part)).isEqualTo(part.size());
        }
        assertThat(service.deliveries().enqueue(due(liveHook, 10, Duration.ZERO))).isEqualTo(10);

        long started = System.nanoTime();
        service.dispatch();
        Duration took = Duration.ofNanos(System.nanoTime() - started);
        System.out.println("A run with " + backlog + " deliveries waiting for a dead receiver took " + took.toMillis() + " ms");

        assertThat(live.hits("/live")).isEqualTo(10);
        assertThat(dead.connections()).isEqualTo(1);
        assertThat(took).isLessThan(deadline.multipliedBy(2).plusSeconds(5));
        // A hundred of the backlog: as they were queued (none moved to a later time), and at most
        // the one that was tried has an attempt.
        Instant now = Instant.now();
        List<Deliveries.Delivery> sample = service.deliveries().recent(deadHook, 100);
        assertThat(sample).hasSize(100).allMatch(d -> Deliveries.PENDING.equals(d.status()) && !d.nextAttemptAt().isAfter(now),
            "left as it was queued (not moved to a later time)");
        assertThat(sample).filteredOn(d -> d.attempts() > 0).hasSizeLessThanOrEqualTo(1);
        assertThat(service.deliveries().heldUntil(deadHook)).isAfter(now.plusSeconds(20));
        afterTheRun.accept(deadHook);
        // And still none of them is tried by the next run.
        service.dispatch();
        assertThat(dead.connections()).isEqualTo(1);

        // Disabling or deleting the webhook fails what waits, in batches: the request that asks
        // for it does the first, the delivery thread the rest; what is queued after is not touched.
        long began = System.nanoTime();
        service.cancel(deadHook, "The webhook is disabled");
        System.out.println("Cancelling " + backlog + " waiting deliveries: the request waited " + (System.nanoTime() - began) / 1_000_000 + " ms");
        Deliveries.Delivery after = due(deadHook, 1, Duration.ofSeconds(-5)).get(0);
        assertThat(service.deliveries().enqueue(List.of(after))).isEqualTo(1);
        for (int i = 0; i < 300 && service.deliveries().heldUntil(deadHook) != null; i++) Thread.sleep(100);
        assertThat(service.deliveries().heldUntil(deadHook)).as("the hold ends when everything is cancelled").isNull();
        List<Deliveries.Delivery> left = service.deliveries().recent(deadHook, 200);
        assertThat(left).filteredOn(d -> Deliveries.PENDING.equals(d.status())).extracting(Deliveries.Delivery::id).containsExactly(after.id());
        assertThat(left).filteredOn(d -> Deliveries.FAILED.equals(d.status())).isNotEmpty()
            .allMatch(d -> "The webhook is disabled".equals(d.lastError()));
      } finally {
        remove(service, webhooks, deadHook, liveHook);
      }
    } finally {
      service.pauseBackground(false);
    }
  }

  /**
   * Review of Batch P2-E: what is left of a cancelled backlog (more than one batch) is cancelled
   * while deliveries to another receiver are going out. It was queued behind the delivery thread,
   * which is at work for as long as anything is due: the rest stayed pending, and the hold in
   * place, until the outbox had nothing left to send.
   */
  public static void aCancelledBacklogDoesNotWaitForTheDeliveryThread(WebhookService service, Webhooks webhooks) throws Exception {
    Tls tls = localhostTls();
    service.pauseBackground(true);
    try (Blackhole dead = new Blackhole(); Receiver slow = new Receiver(tls.server(), Duration.ofMillis(300))) {
      sendLocally(service, tls, Duration.ofSeconds(1));
      String deadHook = hook(webhooks, dead.url());
      String slowHook = hook(webhooks, slow.url("/slow"));
      try {
        int backlog = 2 * Deliveries.BATCH + 1000;
        List<Deliveries.Delivery> waiting = due(deadHook, backlog, Duration.ofMinutes(5));
        for (int i = 0; i < backlog; i += 5000) {
          List<Deliveries.Delivery> part = waiting.subList(i, Math.min(backlog, i + 5000));
          assertThat(service.deliveries().enqueue(part)).isEqualTo(part.size());
        }
        // About a minute's work for the delivery thread: 200 answers of 300 ms each.
        assertThat(service.deliveries().enqueue(due(slowHook, 200, Duration.ZERO))).isEqualTo(200);
        service.dispatch();
        assertThat(service.deliveries().heldUntil(deadHook)).as("the dead receiver was tried once and is held").isNotNull();
        int before = slow.hits("/slow");
        service.pauseBackground(false);
        for (int i = 0; i < 100 && slow.hits("/slow") <= before; i++) Thread.sleep(100);
        assertThat(slow.hits("/slow")).as("the delivery thread is at work").isGreaterThan(before);

        long began = System.nanoTime();
        service.cancel(deadHook, "The webhook is disabled");
        for (int i = 0; i < 100 && service.deliveries().heldUntil(deadHook) != null; i++) Thread.sleep(100);
        System.out.println("Cancelling " + backlog + " waiting deliveries while others go out took " + (System.nanoTime() - began) / 1_000_000 + " ms");
        assertThat(service.deliveries().heldUntil(deadHook)).as("everything is cancelled and the hold over, while deliveries still go out").isNull();
        assertThat(service.deliveries().cancel(deadHook, "left over (test)", null, 10)).as("none of the backlog is left waiting").isZero();
        assertThat(service.deliveries().recent(slowHook, 200)).as("the other receiver's deliveries were still going out")
            .anyMatch(d -> Deliveries.PENDING.equals(d.status()));
      } finally {
        service.pauseBackground(true);
        remove(service, webhooks, deadHook, slowHook);
      }
    } finally {
      service.pauseBackground(false);
    }
  }

  /**
   * Review of Batch P2-E: a receiver that gave no answer is held for the whole step from the END
   * of the attempt, as a retry's wait is. With the database the hold was counted from the
   * attempt's start, so a receiver that timed out was tried again that much sooner (and at every
   * run with a send timeout longer than the step).
   */
  public static void theHoldCountsFromTheEndOfTheAttempt(WebhookService service, Webhooks webhooks) throws Exception {
    Tls tls = localhostTls();
    Duration deadline = Duration.ofSeconds(2);
    service.pauseBackground(true);
    // No random part: the first step is 30 s exactly.
    service.jitter(() -> 0);
    try (Blackhole dead = new Blackhole()) {
      sendLocally(service, tls, deadline);
      String hook = hook(webhooks, dead.url());
      try {
        service.deliveries().enqueue(due(hook, 1, Duration.ofMinutes(1)));
        Instant started = Instant.now();
        service.dispatch();
        Instant ended = Instant.now();
        assertThat(Duration.between(started, ended)).as("the attempt took its deadline").isGreaterThanOrEqualTo(deadline.minusMillis(200));
        Instant until = service.deliveries().heldUntil(hook);
        assertThat(until).isNotNull();
        // 30 s from the end of the attempt (give or take the moments between the hold and this line), not from its start, 2 s earlier.
        assertThat(Duration.between(ended, until)).isBetween(Duration.ofMillis(29_000), Duration.ofMillis(30_500));
      } finally {
        remove(service, webhooks, hook);
      }
    } finally {
      service.jitter(null);
      service.pauseBackground(false);
    }
  }

  /**
   * P2-CLU-01, P2-CLU-02: deliveries that waited longer than WEBHOOK_MAX_AGE are failed by the
   * hourly pass instead of waiting for ever (and being sent days late); newer ones are delivered.
   * Returns the webhook's id (still there: the caller looks at its audit trail, then removes it).
   */
  public static String deliveriesThatWaitedTooLongAreFailed(WebhookService service, Webhooks webhooks, Receiver live) throws Exception {
    String id = hook(webhooks, live.url("/aged"));
    List<Deliveries.Delivery> old = due(id, 3, Duration.ofHours(80));
    List<Deliveries.Delivery> fresh = due(id, 2, Duration.ofHours(1));
    assertThat(service.deliveries().enqueue(old)).isEqualTo(3);
    assertThat(service.deliveries().enqueue(fresh)).isEqualTo(2);
    // As after an hour: the next run starts with the hourly pass.
    service.use(service.deliveries());
    service.dispatch();

    assertThat(live.hits("/aged")).isEqualTo(2);
    List<Deliveries.Delivery> rows = service.deliveries().recent(id, 10);
    Set<String> oldIds = new java.util.HashSet<>(old.stream().map(Deliveries.Delivery::id).toList());
    assertThat(rows).filteredOn(d -> oldIds.contains(d.id())).hasSize(3).allSatisfy(d -> {
      assertThat(d.status()).isEqualTo(Deliveries.FAILED);
      assertThat(d.lastError()).contains("72 hours");
      assertThat(d.attempts()).isZero();
    });
    assertThat(rows).filteredOn(d -> !oldIds.contains(d.id())).hasSize(2).allMatch(d -> Deliveries.DELIVERED.equals(d.status()));
    return id;
  }

  /**
   * The outbox itself: a claim passes over the webhooks it is told to skip (without claiming or
   * counting their deliveries) and those that are held; a hold is one fact about the webhook, not
   * a change to its deliveries, and is only ever made longer; a delivery recorded in place is the
   * first of its webhook when the hold ends; and deliveries are cancelled and expired in batches.
   */
  public static void claimSkipsAndAHoldKeepsAWebhookBack(Deliveries store) {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    String a = UUID.randomUUID().toString();
    String b = UUID.randomUUID().toString();
    Deliveries.Delivery a1 = due(a, 1, Duration.ofSeconds(30)).get(0);
    Deliveries.Delivery a2 = due(a, 1, Duration.ofSeconds(20)).get(0);
    Deliveries.Delivery later = due(a, 1, Duration.ofHours(-1)).get(0);
    Deliveries.Delivery done = new Deliveries.Delivery(UUID.randomUUID().toString(), a, "evt_x", "entry.changed", "{}", Deliveries.DELIVERED, 1,
        now.minusSeconds(60), now.minusSeconds(60), now.minusSeconds(60), 204, null, now.minusSeconds(60));
    Deliveries.Delivery b1 = due(b, 1, Duration.ofSeconds(10)).get(0);
    store.enqueue(List.of(a1, a2, later, done, b1));
    Duration lease = Duration.ofMinutes(1);
    try {
      List<Deliveries.Delivery> claimed = store.claim(now, 10, lease, Set.of(a));
      assertThat(claimed).extracting(Deliveries.Delivery::webhookId).doesNotContain(a);
      assertThat(claimed).extracting(Deliveries.Delivery::id).contains(b1.id());
      assertThat(store.recent(a, 10)).filteredOn(d -> Deliveries.PENDING.equals(d.status())).allMatch(d -> d.attempts() == 0);

      // The oldest of a webhook first; it gets no answer, so its webhook is held and it keeps its place.
      Deliveries.Delivery tried = store.claim(now, 1, lease, Set.of(b)).get(0);
      assertThat(tried.id()).isEqualTo(a1.id());
      assertThat(store.heldUntil(a)).isNull();
      Instant until = now.plus(Duration.ofMinutes(10));
      store.hold(a, until);
      store.recordInPlace(new Deliveries.Delivery(tried.id(), tried.webhookId(), tried.eventId(), tried.eventType(), tried.payload(),
          Deliveries.PENDING, tried.attempts(), tried.createdAt(), tried.createdAt(), now, null, "no answer (test)", null));
      // With the shared database, by its clock: the same time, give or take the round trip.
      assertThat(store.heldUntil(a)).isCloseTo(until, org.assertj.core.api.Assertions.within(5, ChronoUnit.SECONDS));
      // Only ever longer.
      store.hold(a, now.plusSeconds(30));
      assertThat(store.heldUntil(a)).isCloseTo(until, org.assertj.core.api.Assertions.within(5, ChronoUnit.SECONDS));
      assertThat(store.heldUntil(b)).isNull();

      // Nothing of the held webhook is claimed, and nothing about its deliveries was changed.
      assertThat(store.claim(now, 10, lease)).extracting(Deliveries.Delivery::webhookId).doesNotContain(a, b);
      Map<String, Deliveries.Delivery> rows = new ConcurrentHashMap<>();
      store.recent(a, 10).forEach(d -> rows.put(d.id(), d));
      assertThat(rows.get(a1.id()).attempts()).isEqualTo(1);
      assertThat(rows.get(a1.id()).lastError()).isEqualTo("no answer (test)");
      assertThat(rows.get(a1.id()).nextAttemptAt()).isEqualTo(a1.createdAt());
      assertThat(rows.get(a2.id()).nextAttemptAt()).isEqualTo(a2.nextAttemptAt());
      assertThat(rows.get(a2.id()).attempts()).isZero();
      assertThat(rows.get(later.id()).nextAttemptAt()).isEqualTo(later.nextAttemptAt());
      assertThat(rows.get(done.id()).status()).isEqualTo(Deliveries.DELIVERED);
      assertThat(store.recent(b, 10).get(0).attempts()).isEqualTo(1);

      // The hold over (here: ended), the delivery that was tried is the first again.
      store.release(a);
      assertThat(store.heldUntil(a)).isNull();
      List<Deliveries.Delivery> again = store.claim(now, 1, lease, Set.of(b));
      assertThat(again).singleElement().satisfies(d -> {
        assertThat(d.id()).isEqualTo(a1.id());
        assertThat(d.attempts()).isEqualTo(2);
      });
      // A hold that ran out counts as none.
      store.hold(a, now.plus(Duration.ofMinutes(10)));
      assertThat(store.claim(now.plus(Duration.ofMinutes(11)), 10, lease)).extracting(Deliveries.Delivery::id).contains(a2.id())
          .doesNotContain(later.id());
      store.release(a);

      // Expired by age, whoever they are for: only what was made before the time given, and at most the limit.
      Deliveries.Delivery old1 = due(a, 1, Duration.ofHours(80)).get(0);
      Deliveries.Delivery old2 = due(b, 1, Duration.ofHours(75)).get(0);
      Deliveries.Delivery old3 = due(b, 1, Duration.ofHours(74)).get(0);
      store.enqueue(List.of(old1, old2, old3));
      Map<String, Integer> first = store.expire(now.minus(Duration.ofHours(72)), "too old (test)", 2, lease);
      assertThat(first.values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(2);
      Map<String, Integer> rest = store.expire(now.minus(Duration.ofHours(72)), "too old (test)", 2, lease);
      assertThat(rest.values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(1);
      assertThat(first.getOrDefault(a, 0) + rest.getOrDefault(a, 0)).isEqualTo(1);
      assertThat(first.getOrDefault(b, 0) + rest.getOrDefault(b, 0)).isEqualTo(2);
      assertThat(store.expire(now.minus(Duration.ofHours(72)), "too old (test)", 2, lease)).isEmpty();
      assertThat(store.recent(b, 10)).filteredOn(d -> d.id().equals(old2.id()) || d.id().equals(old3.id())).hasSize(2)
          .allMatch(d -> Deliveries.FAILED.equals(d.status()) && "too old (test)".equals(d.lastError()));
      assertThat(store.recent(a, 10)).filteredOn(d -> Deliveries.PENDING.equals(d.status())).extracting(Deliveries.Delivery::id)
          .contains(a1.id(), a2.id(), later.id()).doesNotContain(old1.id());

      // Cancelled in batches, and only what was made up to the time given.
      assertThat(store.cancel(a, "disabled (test)", now.minusSeconds(25), 10)).isEqualTo(1);
      assertThat(store.recent(a, 10)).filteredOn(d -> d.id().equals(a1.id())).singleElement()
          .satisfies(d -> assertThat(d.status()).isEqualTo(Deliveries.FAILED));
      assertThat(store.cancel(a, "disabled (test)", null, 1)).isEqualTo(1);
      assertThat(store.cancel(a, "disabled (test)", null, 10)).isEqualTo(1);
      assertThat(store.cancel(a, "disabled (test)", null, 10)).isZero();
    } finally {
      store.cancel(a, "test over");
      store.cancel(b, "test over");
    }
  }
}
