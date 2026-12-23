package com.winllc.dsp.x509;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.winllc.dsp.config.EnsProperties;
import com.winllc.dsp.config.PortalProperties;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * P2-SEC-05: a responder is remembered as not answering (and skipped for 30 s by every certificate
 * that names it) only when it was given the time a connection may take. A check that reached it
 * with its budget nearly spent says nothing about the responder.
 */
class RevocationFailureMemoTest {
  private static final URI RESPONDER = URI.create("http://ocsp.example.test/");

  /** A responder that answers in 200 ms: a fetch with less time than that fails, as the real one would. */
  private static final class Responder extends RevocationFetcher {
    final AtomicInteger asked = new AtomicInteger();
    volatile boolean down;

    @Override
    byte[] fetch(URI uri, byte[] body, String contentType, long maxBytes, Instant deadline, boolean loopbackAllowed) throws IOException {
      asked.incrementAndGet();
      if (down) throw new IOException("Connection refused");
      if (Duration.between(Instant.now(), deadline).toMillis() < 200) throw new SocketTimeoutException(OUT_OF_TIME);
      return new byte[] {1, 2, 3};
    }
  }

  @Test
  void aFetchThatBeganWithItsTimeNearlySpentDoesNotMarkTheResponderAsDown() throws Exception {
    Responder responder = new Responder();
    RevocationChecker checker = new RevocationChecker(new EnsProperties(), new PortalProperties(), responder);

    assertThatThrownBy(() -> checker.fetch(RESPONDER, null, null, 1000, Instant.now().plusMillis(50), true))
        .isInstanceOf(SocketTimeoutException.class);
    // The next certificate that names this responder asks it, and is answered.
    assertThat(checker.fetch(RESPONDER, null, null, 1000, Instant.now().plusSeconds(10), true)).hasSize(3);
    assertThat(responder.asked.get()).isEqualTo(2);
  }

  @Test
  void aResponderThatFailedWithTimeToAnswerIsNotAskedAgainForAWhile() {
    Responder responder = new Responder();
    responder.down = true;
    RevocationChecker checker = new RevocationChecker(new EnsProperties(), new PortalProperties(), responder);

    assertThatThrownBy(() -> checker.fetch(RESPONDER, null, null, 1000, Instant.now().plusSeconds(10), true)).hasMessageContaining("refused");
    responder.down = false;
    assertThatThrownBy(() -> checker.fetch(RESPONDER, null, null, 1000, Instant.now().plusSeconds(10), true))
        .hasMessageContaining("did not answer a moment ago");
    assertThat(responder.asked.get()).isEqualTo(1);
  }
}
