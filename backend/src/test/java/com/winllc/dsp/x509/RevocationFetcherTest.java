package com.winllc.dsp.x509;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The bounds on OCSP and CRL fetches: schemes, addresses, redirects and size. */
class RevocationFetcherTest {
  private HttpServer server;
  private String base;
  private final RevocationFetcher fetcher = new RevocationFetcher();
  private final List<String> hosts = new CopyOnWriteArrayList<>();
  private volatile int chunks = 3;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/small", e -> send(e, 200, new byte[100]));
    server.createContext("/big", e -> send(e, 200, new byte[5000]));
    server.createContext("/to-small", e -> redirect(e, base + "/small"));
    server.createContext("/to-file", e -> redirect(e, "file:///etc/passwd"));
    server.createContext("/to-metadata", e -> redirect(e, "http://169.254.169.254/latest/meta-data/"));
    server.createContext("/loop", e -> redirect(e, base + "/loop"));
    server.createContext("/host", e -> {
      hosts.add(e.getRequestHeaders().getFirst("Host"));
      send(e, 200, new byte[10]);
    });
    server.createContext("/to-other-host", e -> redirect(e, "http://other.test:" + server.getAddress().getPort() + "/small"));
    server.createContext("/chunked", e -> {
      e.sendResponseHeaders(200, 0);
      try (OutputStream out = e.getResponseBody()) {
        for (int i = 0; i < chunks; i++) out.write(new byte[100]);
      }
    });
    server.createContext("/slow", e -> {
      try {
        Thread.sleep(5_000);
      } catch (InterruptedException x) {
        Thread.currentThread().interrupt();
      }
      send(e, 200, new byte[10]);
    });
    server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private static void send(com.sun.net.httpserver.HttpExchange e, int status, byte[] body) throws IOException {
    e.sendResponseHeaders(status, body.length);
    try (OutputStream out = e.getResponseBody()) {
      out.write(body);
    }
  }

  private static void redirect(com.sun.net.httpserver.HttpExchange e, String location) throws IOException {
    e.getResponseHeaders().set("Location", location);
    e.sendResponseHeaders(302, -1);
    e.close();
  }

  @Test
  void fetchesWithinTheLimitAndFollowsHttpRedirects() throws IOException {
    assertThat(fetcher.fetch(URI.create(base + "/small"), null, null, 1000)).hasSize(100);
    assertThat(fetcher.fetch(URI.create(base + "/to-small"), null, null, 1000)).hasSize(100);
  }

  @Test
  void refusesOversizedResponses() {
    assertThatThrownBy(() -> fetcher.fetch(URI.create(base + "/big"), null, null, 1000)).hasMessageContaining("more than the 1000");
  }

  @Test
  void refusesOtherSchemesAndRedirectLoops() {
    assertThatThrownBy(() -> fetcher.fetch(URI.create("ldap://ldap.example/cn=CRL"), null, null, 1000)).hasMessageContaining("only http and https");
    assertThatThrownBy(() -> fetcher.fetch(URI.create(base + "/to-file"), null, null, 1000)).hasMessageContaining("only http and https");
    assertThatThrownBy(() -> fetcher.fetch(URI.create(base + "/loop"), null, null, 1000)).hasMessageContaining("Too many redirects");
  }

  @Test
  void neverConnectsToLinkLocalOrMetadataAddresses() throws Exception {
    assertThatThrownBy(() -> fetcher.fetch(URI.create("http://169.254.169.254/latest/meta-data/"), null, null, 1000))
        .hasMessageContaining("link-local, multicast or metadata");
    // A redirect there is refused as one to another host, before any address is looked up (SEC-14).
    assertThatThrownBy(() -> fetcher.fetch(URI.create(base + "/to-metadata"), null, null, 1000))
        .hasMessageContaining("to another host");
    assertThat(RevocationFetcher.blocked(InetAddress.getByName("100.100.100.200"))).isTrue();
    assertThat(RevocationFetcher.blocked(InetAddress.getByName("fd00:ec2::254"))).isTrue();
    assertThat(RevocationFetcher.blocked(InetAddress.getByName("fe80::1"))).isTrue();
    assertThat(RevocationFetcher.blocked(InetAddress.getByName("0.0.0.0"))).isTrue();
    assertThat(RevocationFetcher.blocked(InetAddress.getByName("224.0.0.1"))).isTrue();
    assertThat(RevocationFetcher.blocked(InetAddress.getByName("168.63.129.16"))).isTrue();
    // A local relay or an on-premises responder is fine.
    assertThat(RevocationFetcher.blocked(InetAddress.getByName("127.0.0.1"))).isFalse();
    assertThat(RevocationFetcher.blocked(InetAddress.getByName("10.20.30.40"))).isFalse();
  }

  // SEC-14: the address checked is the one connected to; loopback only where allowed; same-host redirects.

  @Test
  void connectsToTheAddressItCheckedNotASecondLookups() throws Exception {
    AtomicInteger lookups = new AtomicInteger();
    // A name that rebinds: loopback at first, the metadata address on every later lookup.
    RevocationFetcher rebinding = new RevocationFetcher(host -> lookups.getAndIncrement() == 0
        ? new InetAddress[] {InetAddress.getByName("127.0.0.1")} : new InetAddress[] {InetAddress.getByName("169.254.169.254")});
    URI uri = URI.create("http://ocsp.test:" + server.getAddress().getPort() + "/host");
    assertThat(rebinding.fetch(uri, null, null, 1000, Instant.now().plusSeconds(10), true)).hasSize(10);
    assertThat(lookups.get()).isEqualTo(1);
    // The request names the host asked for.
    assertThat(hosts).containsExactly("ocsp.test:" + server.getAddress().getPort());
    // The next fetch looks the name up again, and refuses what it now is.
    assertThatThrownBy(() -> rebinding.fetch(uri, null, null, 1000, Instant.now().plusSeconds(10), true))
        .hasMessageContaining("link-local, multicast or metadata");
    assertThat(hosts).hasSize(1);
  }

  @Test
  void loopbackOnlyWhereAllowed() throws Exception {
    URI uri = URI.create(base + "/small");
    assertThatThrownBy(() -> fetcher.fetch(uri, null, null, 1000, Instant.now().plusSeconds(10), false)).hasMessageContaining("loopback")
        .hasMessageContaining("ENS_X509_REVOCATION_ALLOWED_HOSTS");
    RevocationFetcher named = new RevocationFetcher(host -> new InetAddress[] {InetAddress.getByName("::1")});
    assertThatThrownBy(() -> named.fetch(URI.create("http://relay.test/ocsp"), null, null, 1000, Instant.now().plusSeconds(10), false))
        .hasMessageContaining("loopback");
    assertThat(fetcher.fetch(uri, null, null, 1000, Instant.now().plusSeconds(10), true)).hasSize(100);
    // Private addresses stay allowed (on-premises responders).
    assertThat(RevocationFetcher.blocked(InetAddress.getByName("192.168.1.10"))).isFalse();
  }

  @Test
  void followsRedirectsOnlyOnTheSameHost() throws Exception {
    assertThat(fetcher.fetch(URI.create(base + "/to-small"), null, null, 1000, Instant.now().plusSeconds(10), true)).hasSize(100);
    assertThatThrownBy(() -> fetcher.fetch(URI.create(base + "/to-other-host"), null, null, 1000, Instant.now().plusSeconds(10), true))
        .hasMessageContaining("to another host (other.test)");
  }

  @Test
  void readsChunkedAnswersWithinTheLimit() throws Exception {
    chunks = 3;
    assertThat(fetcher.fetch(URI.create(base + "/chunked"), null, null, 1000, Instant.now().plusSeconds(10), true)).hasSize(300);
    chunks = 50;
    assertThatThrownBy(() -> fetcher.fetch(URI.create(base + "/chunked"), null, null, 1000, Instant.now().plusSeconds(10), true))
        .hasMessageContaining("more than the 1000 bytes");
  }

  @Test
  void givesUpAtTheDeadline() {
    long t0 = System.nanoTime();
    assertThatThrownBy(() -> fetcher.fetch(URI.create(base + "/slow"), null, null, 1000, Instant.now().plusMillis(800), true))
        .isInstanceOf(IOException.class);
    assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(3));
  }
}
