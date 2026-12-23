package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.winllc.dsp.WebhookRuns;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * P2-AUD-05: the Splunk HEC forwarder had connect and read timeouts but none for writing, and no
 * way to abort a send: a collector that completes the handshake and then stops reading held the
 * delivery thread in the write for good. Nothing failed, so nothing was recorded or alerted, the
 * cursor stood still (and with it retention), and stopping the output gave up after its wait.
 *
 * <p>P2-AUD-08: a HEC token with a line break in it made the HTTP client refuse the header with a
 * message that quotes the header value, which went to the log, the status page and an audit event.
 */
// A separate thread: a send stuck in a socket write does not answer an interrupt, and must fail the test, not hang it.
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SplunkStallTest {
  static final JsonMapper MAPPER = JsonMapper.builder().build();
  /** Larger than what the socket buffers of both ends take on loopback. */
  static final int LARGE = 24 * 1024 * 1024;

  @TempDir Path dir;
  final List<AutoCloseable> open = new ArrayList<>();

  @AfterEach
  void close() throws Exception {
    for (AutoCloseable c : open) c.close();
  }

  /** A collector that accepts connections (completing a TLS handshake when asked to) and then never reads. */
  final class Stalled implements AutoCloseable {
    final ServerSocket server;
    final List<Socket> accepted = new CopyOnWriteArrayList<>();
    final CountDownLatch connected = new CountDownLatch(1);
    final boolean tls;

    Stalled(boolean tls) throws Exception {
      this.tls = tls;
      server = tls ? WebhookRuns.localhostTls().server().getServerSocketFactory().createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
          : new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
      // A small receive buffer, so that the sender's write fills up early.
      server.setReceiveBufferSize(4096);
      Thread t = new Thread(() -> {
        while (!server.isClosed()) {
          try {
            Socket s = server.accept();
            accepted.add(s);
            if (s instanceof SSLSocket ssl) ssl.startHandshake();
            connected.countDown();
          } catch (IOException e) {
            return;
          }
        }
      }, "stalled-collector");
      t.setDaemon(true);
      t.start();
      open.add(this);
    }

    String url() {
      return (tls ? "https" : "http") + "://127.0.0.1:" + server.getLocalPort();
    }

    @Override
    public void close() throws IOException {
      server.close();
      for (Socket s : accepted) s.close();
    }
  }

  static final class Recorder implements AuditForwarder.Listener {
    final List<String> calls = new CopyOnWriteArrayList<>();

    @Override
    public void failed(String output, String error, Instant since) {
      calls.add("failed " + output + ": " + error);
    }

    @Override
    public void recovered(String output, Instant failingSince) {
      calls.add("recovered " + output);
    }
  }

  AuditStore storeWith(int n) throws IOException {
    AuditStore store = new FileAuditStore(dir);
    for (int i = 0; i < n; i++) store.append(AuditChainTest.event("entry.update", "2026-10-16T02:10:11.000Z"), null);
    return store;
  }

  /** A forwarder whose batches are {@code bodyBytes} long, whatever the events are. */
  SplunkHecForwarder forwarder(String url, boolean insecure, int bodyBytes, AuditForwarder.Listener listener) throws IOException {
    AuditProperties.Splunk cfg = new AuditProperties.Splunk();
    cfg.setUrl(url);
    cfg.setToken("hec-token-123");
    cfg.setInsecure(insecure);
    return new SplunkHecForwarder(cfg, "portal-1", "directory-portal", storeWith(3), new AuditState(dir, MAPPER), listener) {
      @Override
      String payload(List<AuditStore.Stored> batch) {
        return bodyBytes <= 0 ? super.payload(batch) : "x".repeat(bodyBytes);
      }
    };
  }

  private void failsWithinTheTimeout(boolean tls) throws Exception {
    Stalled collector = new Stalled(tls);
    SplunkHecForwarder f = forwarder(collector.url(), tls, LARGE, null);
    f.timeoutMillis = 700;
    long started = System.nanoTime();
    // Before: still inside the socket write when the test gave up.
    assertThatThrownBy(f::deliverOnce).isInstanceOf(IOException.class).hasMessageContaining("did not accept the batch within 700 ms");
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
    assertThat(collector.connected.getCount()).isZero();
    // The failure is recorded, so the status page, the failure counter and the alert after 15 minutes see it.
    assertThat(f.status().lastError()).contains("did not accept the batch");
    assertThat(f.status().failingSince()).isNotNull();
  }

  @Test
  void aCollectorThatStopsReadingFailsTheBatchWithinTheTimeout() throws Exception {
    failsWithinTheTimeout(false);
  }

  @Test
  void aTlsCollectorThatStopsReadingFailsTheBatchWithinTheTimeout() throws Exception {
    failsWithinTheTimeout(true);
  }

  private void stopEnds(boolean tls) throws Exception {
    Stalled collector = new Stalled(tls);
    SplunkHecForwarder f = forwarder(collector.url(), tls, LARGE, null);
    // Only the abort can end this send.
    f.timeoutMillis = 120_000;
    f.stopWaitMillis = 3_000;
    f.start();
    assertThat(collector.connected.await(10, TimeUnit.SECONDS)).isTrue();
    Thread delivery = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("audit-splunk")).findFirst().orElseThrow();
    // Let the write fill the buffers.
    Thread.sleep(500);
    long started = System.nanoTime();
    f.stop();
    // Before: stop() waited out its 3 s and left the thread in the write.
    delivery.join(2_000);
    assertThat(delivery.isAlive()).isFalse();
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(2_500));
    // Found in review: the send the stop ended was recorded as a failed delivery, and a replica that
    // had handed the output over to another showed it as failing until it delivered again itself.
    assertThat(f.status().failingSince()).isNull();
    assertThat(f.status().lastError()).isNull();
  }

  @Test
  void stoppingTheOutputEndsASendThatIsStalled() throws Exception {
    stopEnds(false);
  }

  @Test
  void stoppingTheOutputEndsATlsSendThatIsStalled() throws Exception {
    stopEnds(true);
  }

  @Test
  void aCollectorThatAcceptsTheBatchAndNeverAnswersFailsWithinTheTimeout() throws Exception {
    // The whole (small) body fits the buffers: the wait is for the answer.
    Stalled collector = new Stalled(false);
    SplunkHecForwarder f = forwarder(collector.url(), false, 0, null);
    f.timeoutMillis = 700;
    long started = System.nanoTime();
    assertThatThrownBy(f::deliverOnce).isInstanceOf(IOException.class);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
    assertThat(f.status().lastError()).isNotBlank();
  }

  @Test
  void anAnswerThatNeverEndsIsNotReadInFull() throws Exception {
    HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    open.add(() -> http.stop(0));
    java.util.concurrent.atomic.AtomicLong written = new java.util.concurrent.atomic.AtomicLong();
    CountDownLatch answered = new CountDownLatch(1);
    http.createContext("/services/collector/event", ex -> {
      ex.getRequestBody().readAllBytes();
      ex.sendResponseHeaders(200, 0); // chunked
      try (OutputStream out = ex.getResponseBody()) {
        byte[] chunk = "{\"text\":\"Success\",\"code\":0}".repeat(400).getBytes(StandardCharsets.UTF_8);
        // 100 MB, unless the client hangs up first.
        for (int i = 0; i < 10_000; i++) {
          out.write(chunk);
          written.addAndGet(chunk.length);
        }
      } catch (IOException e) {
        // The client hung up: what it should do.
      } finally {
        answered.countDown();
      }
    });
    http.start();
    SplunkHecForwarder f = forwarder("http://127.0.0.1:" + http.getAddress().getPort(), false, 0, null);
    f.timeoutMillis = 5_000;
    // The collector took the batch (200): delivered.
    assertThat(f.deliverOnce()).isTrue();
    assertThat(answered.await(20, TimeUnit.SECONDS)).isTrue();
    // Before: all 100 MB were read into memory. Now the first 8 KB; the rest is what the socket buffers held when the client hung up.
    assertThat(written.get()).isLessThan(20L * 1024 * 1024);
  }

  @Test
  void aTokenWithALineBreakIsNotUsedAndNeverShown() throws Exception {
    Path file = dir.resolve("hec-token");
    Files.writeString(file, "# the collector's token\nSECRET-hec-0001\n");
    AuditProperties.Splunk cfg = new AuditProperties.Splunk();
    cfg.setUrl("http://127.0.0.1:9");
    cfg.setTokenFile(file.toString());
    Recorder rec = new Recorder();
    SplunkHecForwarder f = new SplunkHecForwarder(cfg, "portal-1", "directory-portal", storeWith(1), new AuditState(dir, MAPPER), rec);
    f.alertAfter = Duration.ZERO;
    // Before: used as it is, and the HTTP client's refusal ("Illegal character(s) in message header value: Splunk # the …") was the error text.
    assertThat(f.hasToken()).isFalse();
    assertThatThrownBy(f::deliverOnce).isInstanceOf(IOException.class)
        .hasMessageContaining("ENS_AUDIT_SPLUNK_TOKEN").hasMessageNotContaining("SECRET-hec-0001").hasMessageNotContaining("the collector");
    assertThat(f.status().lastError()).doesNotContain("SECRET-hec-0001").doesNotContain("the collector");
    assertThat(rec.calls).hasSize(1).allMatch(c -> !c.contains("SECRET-hec-0001") && !c.contains("the collector"));

    // A token given directly with a control character in it: the same.
    AuditProperties.Splunk direct = new AuditProperties.Splunk();
    direct.setUrl("http://127.0.0.1:9");
    direct.setToken("SECRET-hec-0002\ttab");
    assertThat(new SplunkHecForwarder(direct, "portal-1", "directory-portal", storeWith(0), new AuditState(dir, MAPPER), null).hasToken()).isFalse();
  }

  @Test
  void aTokenFileEndingInALineBreakIsStillRead() throws Exception {
    List<String> auth = new CopyOnWriteArrayList<>();
    HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    open.add(() -> http.stop(0));
    http.createContext("/services/collector/event", ex -> {
      ex.getRequestBody().readAllBytes();
      auth.add(ex.getRequestHeaders().getFirst("Authorization"));
      byte[] out = "{\"text\":\"Success\",\"code\":0}".getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders(200, out.length);
      ex.getResponseBody().write(out);
      ex.close();
    });
    http.start();
    Path file = dir.resolve("hec-token");
    Files.writeString(file, "  hec-token-456\r\n");
    AuditProperties.Splunk cfg = new AuditProperties.Splunk();
    cfg.setUrl("http://127.0.0.1:" + http.getAddress().getPort());
    cfg.setTokenFile(file.toString());
    SplunkHecForwarder f = new SplunkHecForwarder(cfg, "portal-1", "directory-portal", storeWith(1), new AuditState(dir, MAPPER), null);
    assertThat(f.hasToken()).isTrue();
    assertThat(f.deliverOnce()).isTrue();
    assertThat(auth).containsExactly("Splunk hec-token-456");
  }
}
