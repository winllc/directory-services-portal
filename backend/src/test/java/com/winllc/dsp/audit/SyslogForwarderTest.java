package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Syslog over tcp against a local listener that goes away or stops reading, as a collector does. */
class SyslogForwarderTest {
  @TempDir Path dir;

  @Test
  void theBatchAfterTheCollectorClosedTheConnectionGoesOutOnANewOne() throws Exception {
    try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
      server.setSoTimeout(5000);
      SyslogForwarder f = forwarder(server.getLocalPort());
      try {
        f.send(List.of(event(1, "one"), event(2, "two")));
        try (Socket first = server.accept()) {
          first.setSoTimeout(5000);
          assertThat(lines(first.getInputStream(), 2)).containsExactly(line(1, "one"), line(2, "two"));
        } // the collector restarts: it closes the connection
        Thread.sleep(100);

        f.send(List.of(event(3, "three")));
        try (Socket second = server.accept()) {
          second.setSoTimeout(5000);
          // the last batch on the closed connection is sent again: it may not have arrived
          assertThat(lines(second.getInputStream(), 3))
              .containsExactly(line(1, "one"), line(2, "two"), line(3, "three"));
        }
      } finally {
        f.close();
      }
    }
  }

  @Test
  void aCollectorThatStopsReadingFailsTheBatchInsteadOfBlocking() throws Exception {
    try (ServerSocket server = new ServerSocket()) {
      server.setReceiveBufferSize(4096);
      server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 5);
      SyslogForwarder f = forwarder(server.getLocalPort());
      f.timeoutMillis = 500;
      String big = "x".repeat(64 * 1024);
      List<AuditStore.Stored> batch = LongStream.rangeClosed(1, 200).mapToObj(i -> event(i, big)).toList();
      try {
        assertTimeoutPreemptively(Duration.ofSeconds(20),
            () -> assertThatThrownBy(() -> f.send(batch)).isInstanceOf(SocketTimeoutException.class));
      } finally {
        f.close();
      }
    }
  }

  /** AUD-05: a peer that accepts the connection but never answers the TLS handshake used to block the forwarder for good. */
  @Test
  void aTlsPeerThatNeverAnswersTheHandshakeFailsWithinTheTimeout() throws Exception {
    try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
      SyslogForwarder f = forwarder(server.getLocalPort(), "tls", new FileAuditStore(dir));
      f.timeoutMillis = 500;
      try {
        long start = System.nanoTime();
        assertTimeoutPreemptively(Duration.ofSeconds(10),
            () -> assertThatThrownBy(() -> f.send(List.of(event(1, "one")))).isInstanceOf(IOException.class));
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(5_000);
      } finally {
        f.close();
      }
    }
  }

  /** AUD-05: stop() (shutdown, leader hand-over) used to wait for good on a send stuck in the handshake. */
  @Test
  void stopReturnsWhileASendIsStuckInTheHandshake() throws Exception {
    AuditLog log = AuditChainTest.newLog(dir.resolve("store"));
    log.event("auth.login").system().success();
    try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
      server.setSoTimeout(5000);
      SyslogForwarder f = forwarder(server.getLocalPort(), "tls", log.store());
      f.timeoutMillis = 60_000; // the handshake would wait a minute
      f.start();
      try (Socket accepted = server.accept()) {
        accepted.setSoTimeout(5000);
        assertThat(accepted.getInputStream().read()).as("the client hello arrives").isNotNegative();
        Thread.sleep(100);
        assertTimeoutPreemptively(Duration.ofSeconds(5), f::stop);
      }
      assertThat(f.cursor()).isZero();
    }
  }

  SyslogForwarder forwarder(int port) throws IOException {
    return forwarder(port, "tcp", new FileAuditStore(dir));
  }

  @Test
  void anEventTooLargeForOneDatagramIsSentCutInsteadOfFailingForEver() throws Exception {
    try (java.net.DatagramSocket collector = new java.net.DatagramSocket(0, InetAddress.getLoopbackAddress())) {
      collector.setSoTimeout(5_000);
      collector.setReceiveBufferSize(1 << 20);
      SyslogForwarder f = forwarder(collector.getLocalPort(), "udp", null);
      String big = "é".repeat(40_000); // 80,000 bytes: two bytes each, so a cut could land inside one
      f.send(List.of(event(1, big), event(2, "small")));

      byte[] buf = new byte[70_000];
      java.net.DatagramPacket first = new java.net.DatagramPacket(buf, buf.length);
      collector.receive(first);
      assertThat(first.getLength()).isLessThanOrEqualTo(SyslogForwarder.MAX_UDP_BYTES);
      String text = new String(buf, 0, first.getLength(), StandardCharsets.UTF_8);
      assertThat(text).endsWith(SyslogForwarder.TRUNCATED).doesNotContain("\uFFFD").contains("\"seq\":1,");

      java.net.DatagramPacket second = new java.net.DatagramPacket(new byte[70_000], 70_000);
      collector.receive(second);
      assertThat(new String(second.getData(), 0, second.getLength(), StandardCharsets.UTF_8)).endsWith(line(2, "small"));
    }
  }

  @Test
  void aMessageThatFitsIsSentWhole() {
    byte[] b = "x".repeat(SyslogForwarder.MAX_UDP_BYTES).getBytes(StandardCharsets.UTF_8);
    assertThat(SyslogForwarder.datagram(b)).isSameAs(b);
    byte[] cut = SyslogForwarder.datagram("x".repeat(SyslogForwarder.MAX_UDP_BYTES + 1).getBytes(StandardCharsets.UTF_8));
    assertThat(cut).hasSize(SyslogForwarder.MAX_UDP_BYTES);
  }

  SyslogForwarder forwarder(int port, String protocol, AuditStore store) throws IOException {
    AuditProperties.Syslog cfg = new AuditProperties.Syslog();
    cfg.setHost("127.0.0.1");
    cfg.setPort(port);
    cfg.setProtocol(protocol);
    cfg.setFacility("local0");
    java.nio.file.Files.createDirectories(dir.resolve("state"));
    return new SyslogForwarder(cfg, "portal-1", "directory-portal", store,
        new AuditState(dir.resolve("state"), AuditOutputsTest.MAPPER), null);
  }

  static String line(long seq, String note) {
    return "{\"seq\":" + seq + ",\"action\":\"auth.login\",\"note\":\"" + note + "\"}";
  }

  static AuditStore.Stored event(long seq, String note) {
    return new AuditStore.Stored(seq, line(seq, note));
  }

  /** The JSON lines (the last field) of the next count octet-counted messages. */
  static List<String> lines(InputStream in, int count) throws IOException {
    List<String> lines = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      StringBuilder length = new StringBuilder();
      int c;
      while ((c = in.read()) != ' ') {
        assertThat(c).as("frame length digit").isBetween((int) '0', (int) '9');
        length.append((char) c);
      }
      String message = new String(in.readNBytes(Integer.parseInt(length.toString())), StandardCharsets.UTF_8);
      lines.add(message.substring(message.lastIndexOf(" - ") + 3));
    }
    return lines;
  }
}
