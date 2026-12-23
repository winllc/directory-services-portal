package com.winllc.dsp.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** The send deadline, and the file store's outbox: its limits and how they are shared, batched writes, skipping claims and holds. */
class WebhookLimitsTest {
  @TempDir Path dir;

  @Test
  void aReceiverThatDripsBytesCannotHoldTheSenderPastTheDeadline() throws Exception {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread drip = new Thread(() -> {
        try (Socket s = server.accept()) {
          OutputStream out = s.getOutputStream();
          // One byte every 300 ms, forever: each read succeeds within any per-read timeout.
          for (int i = 0; i < 200; i++) {
            out.write(0x16);
            out.flush();
            Thread.sleep(300);
          }
        } catch (Exception ignored) {
          // the sender gave up
        }
      });
      drip.setDaemon(true);
      drip.start();
      WebhookSender sender = new WebhookSender(SSLContext.getDefault(), Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(1));
      UrlGuard.Target target = new UrlGuard.Target(URI.create("https://localhost:" + server.getLocalPort() + "/"), "localhost", server.getLocalPort(),
          InetAddress.getLoopbackAddress());
      Instant start = Instant.now();
      WebhookSender.Result r = sender.send(target, Map.of(), "{}".getBytes());
      assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(4));
      assertThat(r.delivered()).isFalse();
      assertThat(r.error()).isNotBlank();
    }
  }

  @Test
  void aSlowNameLookupCountsAgainstTheDeadline() {
    UrlGuard slow = new UrlGuard(List.of(), host -> {
      try {
        Thread.sleep(5_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return new InetAddress[] {InetAddress.getByAddress(host, new byte[] {93, (byte) 184, (byte) 216, 34})};
    });
    Instant start = Instant.now();
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> slow.resolve(URI.create("https://hooks.example/"), Duration.ofMillis(300)))
        .isInstanceOf(UrlGuard.Refused.class).hasMessageContaining("did not resolve");
    assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(2));
  }

  private static Deliveries.Delivery delivery(String webhook) {
    Instant now = Instant.now();
    return new Deliveries.Delivery(UUID.randomUUID().toString(), webhook, "evt_" + UUID.randomUUID(), "entry.changed", "{}", Deliveries.PENDING, 0, now,
        now, null, null, null, null);
  }

  @Test
  void theFileOutboxIsCappedAndWrittenInBatches() throws Exception {
    Path file = dir.resolve(FileDeliveries.FILE);
    FileDeliveries store = new FileDeliveries(file, JsonMapper.builder().build());
    store.maxPending(3);
    List<Deliveries.Delivery> batch = new ArrayList<>();
    for (int i = 0; i < 5; i++) batch.add(delivery("w1"));
    assertThat(store.enqueue(batch)).isEqualTo(3);
    assertThat(store.enqueue(List.of(delivery("w1")))).isZero();
    // Nothing written per change: the file appears at the next flush, with what was accepted.
    assertThat(Files.exists(file)).isFalse();
    store.flush();
    assertThat(new FileDeliveries(file, JsonMapper.builder().build()).recent("w1", 10)).hasSize(3);
    // A delivered one makes room again.
    Deliveries.Delivery claimed = store.claim(Instant.now(), 1, Duration.ofMinutes(1)).get(0);
    store.record(claimed.attempted(Instant.now(), 204, null, Deliveries.DELIVERED, claimed.nextAttemptAt()));
    assertThat(store.enqueue(List.of(delivery("w1")))).isEqualTo(1);
  }

  private static Deliveries.Delivery delivery(String webhook, String payload) {
    Instant now = Instant.now();
    return new Deliveries.Delivery(UUID.randomUUID().toString(), webhook, "evt_" + UUID.randomUUID(), "entry.changed", payload,
        Deliveries.PENDING, 0, now, now, null, null, null, null);
  }

  /** HOOK-02: a bulk import queues one change at a time; 20,000 of them all wait instead of half being refused. */
  @Test
  void theFileOutboxTakesABulkImportOneChangeAtATime() throws Exception {
    FileDeliveries store = new FileDeliveries(dir.resolve(FileDeliveries.FILE), JsonMapper.builder().build());
    long started = System.nanoTime();
    int accepted = 0;
    for (int i = 0; i < 20_000; i++) accepted += store.enqueue(List.of(delivery("w1", "{\"type\":\"entry.created\",\"n\":" + i + "}")));
    long ms = (System.nanoTime() - started) / 1_000_000;
    System.out.println("20,000 deliveries queued one at a time in " + ms + " ms");
    assertThat(accepted).isEqualTo(20_000);
    // Oldest first.
    assertThat(store.claim(Instant.now(), 1, Duration.ofMinutes(1)).get(0).payload()).contains("\"n\":0}");
  }

  /** HOOK-02: the cap counts the payloads' size, so large events can't fill the heap. */
  @Test
  void theFileOutboxIsCappedBySize() throws Exception {
    FileDeliveries store = new FileDeliveries(dir.resolve(FileDeliveries.FILE), JsonMapper.builder().build());
    store.maxPendingChars(100);
    String forty = "x".repeat(40);
    assertThat(store.enqueue(List.of(delivery("w1", forty), delivery("w1", forty), delivery("w1", forty)))).isEqualTo(2);
    // A delivered one makes room again.
    Deliveries.Delivery claimed = store.claim(Instant.now(), 1, Duration.ofMinutes(1)).get(0);
    store.record(claimed.attempted(Instant.now(), 204, null, Deliveries.DELIVERED, claimed.nextAttemptAt()));
    assertThat(store.enqueue(List.of(delivery("w1", forty)))).isEqualTo(1);
    // Kept across a restart, finished ones apart from waiting ones.
    store.flush();
    FileDeliveries reopened = new FileDeliveries(dir.resolve(FileDeliveries.FILE), JsonMapper.builder().build());
    reopened.maxPendingChars(100);
    assertThat(reopened.recent("w1", 10)).hasSize(3);
    assertThat(reopened.enqueue(List.of(delivery("w1", forty)))).isZero();
  }

  /**
   * P2-CLU-02: with more than one webhook, a webhook's waiting deliveries are refused once they
   * would take more than is still free (by number and by size), so the others always find room;
   * with one webhook the whole limit is its own, as before.
   */
  @Test
  void theFileOutboxSharesItsRoomAmongWebhooks() {
    FileDeliveries store = new FileDeliveries(dir.resolve(FileDeliveries.FILE), JsonMapper.builder().build());
    store.maxPending(100);
    store.webhooks(() -> 3);
    List<Deliveries.Delivery> flood = new ArrayList<>();
    for (int i = 0; i < 100; i++) flood.add(delivery("dead"));
    assertThat(store.enqueue(flood)).isEqualTo(50);
    assertThat(store.largest()).isEqualTo(new Deliveries.Backlog("dead", 50, 100));
    // A second dead receiver gets half of what is left, and a healthy one still gets its deliveries.
    flood.clear();
    for (int i = 0; i < 100; i++) flood.add(delivery("dead2"));
    assertThat(store.enqueue(flood)).isEqualTo(25);
    assertThat(store.enqueue(List.of(delivery("live"), delivery("dead"), delivery("live")))).isEqualTo(2);
    assertThat(store.recent("live", 10)).hasSize(2);
    assertThat(store.largest().webhookId()).isEqualTo("dead");

    // By size as well.
    FileDeliveries bySize = new FileDeliveries(dir.resolve("by-size.json"), JsonMapper.builder().build());
    bySize.maxPendingChars(400);
    bySize.webhooks(() -> 2);
    String forty = "x".repeat(40);
    int accepted = 0;
    for (int i = 0; i < 10; i++) accepted += bySize.enqueue(List.of(delivery("dead", forty)));
    assertThat(accepted).isEqualTo(5);
    assertThat(bySize.enqueue(List.of(delivery("live", forty)))).isEqualTo(1);

    // One webhook: nobody to keep room for.
    FileDeliveries alone = new FileDeliveries(dir.resolve("alone.json"), JsonMapper.builder().build());
    alone.maxPending(100);
    alone.webhooks(() -> 1);
    flood.clear();
    for (int i = 0; i < 120; i++) flood.add(delivery("only"));
    assertThat(alone.enqueue(flood)).isEqualTo(100);
  }

  /**
   * P2-CLU-02: the file is written outside the store's lock. Writing a full outbox took 0.7 s, and
   * the request threads that queue a change's deliveries waited for it.
   */
  @Test
  void writingTheFileDoesNotHoldUpQueueing() throws Exception {
    java.util.concurrent.CountDownLatch writing = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch finish = new java.util.concurrent.CountDownLatch(1);
    List<Integer> written = new java.util.concurrent.CopyOnWriteArrayList<>();
    FileDeliveries store = new FileDeliveries(dir.resolve(FileDeliveries.FILE), JsonMapper.builder().build()) {
      @Override
      void write(List<Delivery> all) throws java.io.IOException {
        writing.countDown();
        try {
          finish.await(20, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        written.add(all.size());
        super.write(all);
      }
    };
    store.enqueue(List.of(delivery("w1"), delivery("w1")));
    Thread flusher = new Thread(store::flush, "test-flush");
    flusher.start();
    try {
      assertThat(writing.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      // While the file is being written: queueing, claiming and recording go on.
      long started = System.nanoTime();
      assertThat(store.enqueue(List.of(delivery("w1")))).isEqualTo(1);
      Deliveries.Delivery claimed = store.claim(Instant.now(), 1, Duration.ofMinutes(1)).get(0);
      store.record(claimed.attempted(Instant.now(), 204, null, Deliveries.DELIVERED, claimed.nextAttemptAt()));
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
      assertThat(flusher.isAlive()).isTrue();
    } finally {
      finish.countDown();
      flusher.join(10_000);
    }
    // What was written is the state when the write began; what changed since is written by the next flush.
    assertThat(written).containsExactly(2);
    store.flush();
    assertThat(written).containsExactly(2, 3);
    assertThat(new FileDeliveries(dir.resolve(FileDeliveries.FILE), JsonMapper.builder().build()).recent("w1", 10)).hasSize(3);
  }

  /** An outcome recorded after the delivery was cancelled (an attempt still in flight) doesn't bring it back. */
  @Test
  void aCancelledDeliveryStaysCancelled() {
    FileDeliveries store = new FileDeliveries(dir.resolve(FileDeliveries.FILE), JsonMapper.builder().build());
    store.enqueue(List.of(delivery("w1", "{}")));
    Deliveries.Delivery claimed = store.claim(Instant.now(), 1, Duration.ofMinutes(1)).get(0);
    store.cancel("w1", "The webhook was deleted");
    store.record(claimed.attempted(Instant.now(), 500, "HTTP 500", Deliveries.PENDING, Instant.now().plusSeconds(30)));
    assertThat(store.recent("w1", 10)).singleElement().satisfies(d -> assertThat(d.status()).isEqualTo(Deliveries.FAILED));
    assertThat(store.claim(Instant.now().plusSeconds(60), 10, Duration.ofMinutes(1))).isEmpty();
  }

  @Test
  void theFileOutboxSkipsWebhooksWhenClaimingAndHoldsAWebhookAsAWhole() {
    FileDeliveries store = new FileDeliveries(dir.resolve(FileDeliveries.FILE), JsonMapper.builder().build());
    com.winllc.dsp.WebhookRuns.claimSkipsAndAHoldKeepsAWebhookBack(store);
    // Written at the next flush, like any change.
    store.flush();
    assertThat(Files.exists(dir.resolve(FileDeliveries.FILE))).isTrue();
  }
}
