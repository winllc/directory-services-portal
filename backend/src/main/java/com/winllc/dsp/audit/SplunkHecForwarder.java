package com.winllc.dsp.audit;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Splunk HTTP Event Collector: POST {@code /services/collector/event} with
 * {@code Authorization: Splunk <token>}, batches of up to 100 events, each wrapped as
 * {@code {"time":<epoch seconds.ms>,"host":…,"source":"directory-portal","sourcetype":…,"index"?,"event":<event>}}.
 * TLS trust is the JVM default; {@code insecure} (test setups only) trusts any certificate.
 *
 * <p>P2-AUD-05: a send is bounded as a whole. It had connect and read timeouts but none for
 * writing, and nothing could abort it: a collector that completed the handshake and then stopped
 * reading (a hung indexer, a load balancer with no healthy backend) held the delivery thread in
 * the socket write for good. Nothing failed, so no failure was recorded or alerted, the cursor
 * (and with it retention) stood still, and stopping the output gave up after its wait. Closing a
 * TLS connection from another thread does not help there (the close waits for the lock the
 * blocked write holds), so the request now goes through the JDK's non-blocking client, whose
 * request timeout covers the write, and which a cancel ends at once.
 */
public class SplunkHecForwarder extends AuditForwarder {
  private static final Logger log = LoggerFactory.getLogger(SplunkHecForwarder.class);
  /** How much of an answer is read: a collector's own answers are a few dozen bytes. */
  static final int MAX_ANSWER = 8 * 1024;
  private final URI endpoint;
  private final String token;
  private final String host;
  private final String source;
  private final String sourcetype;
  private final String index;
  private final boolean insecure;
  /**
   * For connecting, and again for sending the batch and getting the answer's status: a send ends
   * within twice this, whatever the collector does.
   */
  int timeoutMillis = 10_000;
  /**
   * AUD-19: batches share one kept-alive connection (with {@code insecure}, each batch once built
   * its own TLS context and so paid a new TCP and TLS handshake). The client keeps the connection;
   * it is built on the first send and again after {@link #close}.
   */
  private HttpClient client;
  /** The send in progress, for {@link #abort}. */
  private volatile CompletableFuture<?> inFlight;

  public SplunkHecForwarder(AuditProperties.Splunk cfg, String host, String source, AuditStore store, AuditState state,
      Listener listener) {
    super("splunk", store, state, listener);
    String url = cfg.getUrl().trim().replaceAll("/+$", "");
    this.endpoint = URI.create(url.contains("/services/collector") ? url : url + "/services/collector/event");
    this.token = usable(readToken(cfg));
    this.host = host;
    this.source = source;
    this.sourcetype = cfg.getSourcetype() == null || cfg.getSourcetype().isBlank() ? "ens:audit" : cfg.getSourcetype();
    this.index = cfg.getIndex() == null || cfg.getIndex().isBlank() ? null : cfg.getIndex();
    this.insecure = cfg.isInsecure();
  }

  private static String readToken(AuditProperties.Splunk cfg) {
    if (cfg.getTokenFile() != null && !cfg.getTokenFile().isBlank()) {
      try {
        return Files.readString(Path.of(cfg.getTokenFile())).trim();
      } catch (IOException e) {
        return null;
      }
    }
    return cfg.getToken() == null || cfg.getToken().isBlank() ? null : cfg.getToken().trim();
  }

  /**
   * P2-AUD-08: a token with a line break, other white space or a control character in it (a token
   * file with a comment line or a second value) is not used. The HTTP client refuses such a header
   * with a message that quotes it, and that message was the error text in the log, on the status
   * page and, after 15 minutes, in a stored and forwarded audit event. The value is never shown.
   */
  private static String usable(String token) {
    if (token == null || token.isEmpty()) return null;
    for (int i = 0; i < token.length(); i++) {
      char c = token.charAt(i);
      if (c <= ' ' || c == 0x7f || c > 0xff) {
        log.error("The Splunk HEC token (ENS_AUDIT_SPLUNK_TOKEN or ENS_AUDIT_SPLUNK_TOKEN_FILE) has white space, a line break or another"
            + " character that cannot be sent in it: it is not used, and nothing is delivered to Splunk until it is corrected."
            + " A token file holds the token and nothing else.");
        return null;
      }
    }
    return token;
  }

  public boolean hasToken() {
    return token != null;
  }

  @Override
  public String destination() {
    return endpoint.toString();
  }

  /** The request body: one HEC event object per stored event, newline separated. */
  String payload(List<AuditStore.Stored> batch) {
    StringBuilder sb = new StringBuilder();
    for (AuditStore.Stored s : batch) {
      Instant t;
      try {
        t = Instant.parse(s.time());
      } catch (RuntimeException e) {
        t = Instant.now();
      }
      long ms = t.toEpochMilli();
      sb.append("{\"time\":").append(Math.floorDiv(ms, 1000)).append('.').append(String.format(Locale.ROOT, "%03d", Math.floorMod(ms, 1000)));
      sb.append(",\"host\":");
      AuditJson.str(sb, host);
      sb.append(",\"source\":");
      AuditJson.str(sb, source);
      sb.append(",\"sourcetype\":");
      AuditJson.str(sb, sourcetype);
      if (index != null) {
        sb.append(",\"index\":");
        AuditJson.str(sb, index);
      }
      sb.append(",\"event\":").append(s.line()).append("}\n");
    }
    return sb.toString();
  }

  @Override
  protected void send(List<AuditStore.Stored> batch) throws IOException {
    if (token == null) {
      throw new IOException("No usable HEC token (ENS_AUDIT_SPLUNK_TOKEN or ENS_AUDIT_SPLUNK_TOKEN_FILE: one value, without white space)");
    }
    byte[] body = payload(batch).getBytes(StandardCharsets.UTF_8);
    int timeout = Math.max(1, timeoutMillis);
    HttpRequest request;
    try {
      request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofMillis(timeout))
          .header("Authorization", "Splunk " + token).header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
    } catch (IllegalArgumentException e) {
      // The client's own message quotes the header value.
      throw new IOException("The HEC address or token cannot be sent as it is configured");
    }
    CompletableFuture<HttpResponse<byte[]>> call = client(timeout).sendAsync(request, info -> new FirstBytes(MAX_ANSWER));
    inFlight = call;
    HttpResponse<byte[]> response;
    try {
      // Connecting, then the batch and the answer: each within the timeout.
      response = call.get(2L * timeout, TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      call.cancel(true);
      throw new IOException("HEC did not accept the batch within " + timeout + " ms");
    } catch (InterruptedException e) {
      call.cancel(true);
      Thread.currentThread().interrupt();
      throw new IOException("The send was stopped");
    } catch (CancellationException e) {
      throw new IOException("The send was stopped");
    } catch (ExecutionException e) {
      throw failure(e.getCause(), timeout);
    } finally {
      inFlight = null;
    }
    int status = response.statusCode();
    if (status < 200 || status >= 300) {
      byte[] answer = response.body();
      String detail = new String(answer, 0, Math.min(answer.length, 300), StandardCharsets.UTF_8).trim();
      throw new IOException("HEC returned HTTP " + status + (detail.isEmpty() ? "" : ": " + detail));
    }
  }

  private static IOException failure(Throwable cause, int timeout) {
    if (cause instanceof HttpConnectTimeoutException) return new IOException("Could not connect to HEC within " + timeout + " ms");
    if (cause instanceof HttpTimeoutException) return new IOException("HEC did not accept the batch within " + timeout + " ms");
    if (cause instanceof CancellationException) return new IOException("The send was stopped");
    // The client's exceptions often carry no message of their own (a refused connection).
    String message = cause == null ? null : cause.getMessage();
    for (Throwable t = cause; (message == null || message.isBlank()) && t != null; t = t.getCause()) message = t.getMessage();
    if (message == null || message.isBlank()) message = cause == null ? "The send failed" : cause.getClass().getSimpleName();
    return new IOException(message, cause);
  }

  private synchronized HttpClient client(int timeout) throws IOException {
    if (client == null) {
      // HTTP/1.1, no redirects and the JVM's proxy settings: what the connection of earlier releases did.
      HttpClient.Builder b = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(timeout))
          .followRedirects(HttpClient.Redirect.NEVER);
      ProxySelector proxies = ProxySelector.getDefault();
      if (proxies != null) b.proxy(proxies);
      if (insecure && "https".equalsIgnoreCase(endpoint.getScheme())) b.sslContext(trustAll());
      client = b.build();
    }
    return client;
  }

  /** Ends a send in progress: its request is cancelled, which closes the connection whatever state it is in. */
  @Override
  protected void abort() {
    CompletableFuture<?> call = inFlight;
    if (call != null) call.cancel(true);
  }

  @Override
  protected synchronized void close() {
    HttpClient c = client;
    client = null;
    if (c != null) c.shutdownNow();
  }

  /** The first {@code limit} bytes of an answer; the rest is not read (the connection is then closed, not reused). */
  private static final class FirstBytes implements HttpResponse.BodySubscriber<byte[]> {
    private final int limit;
    private final ByteArrayOutputStream kept = new ByteArrayOutputStream();
    private final CompletableFuture<byte[]> body = new CompletableFuture<>();
    private Flow.Subscription subscription;

    FirstBytes(int limit) {
      this.limit = limit;
    }

    @Override
    public CompletionStage<byte[]> getBody() {
      return body;
    }

    @Override
    public void onSubscribe(Flow.Subscription s) {
      subscription = s;
      s.request(1);
    }

    @Override
    public void onNext(List<ByteBuffer> buffers) {
      if (body.isDone()) return;
      for (ByteBuffer b : buffers) {
        int n = Math.min(b.remaining(), limit - kept.size());
        if (n <= 0) break;
        byte[] part = new byte[n];
        b.get(part);
        kept.write(part, 0, n);
      }
      if (kept.size() >= limit) {
        subscription.cancel();
        body.complete(kept.toByteArray());
      } else {
        subscription.request(1);
      }
    }

    @Override
    public void onError(Throwable t) {
      body.completeExceptionally(t);
    }

    @Override
    public void onComplete() {
      body.complete(kept.toByteArray());
    }
  }

  /**
   * Trusts any certificate, for any host name: only with {@code insecure}, and refused without it,
   * so that no other use of this output can be given such a context. The extended interface
   * matters: with the plain one the TLS layer adds its own host name check on top.
   */
  private SSLContext trustAll() throws IOException {
    if (insecure) {
      try {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[] {new X509ExtendedTrustManager() {
          @Override
          public void checkClientTrusted(X509Certificate[] chain, String authType) {}

          @Override
          public void checkServerTrusted(X509Certificate[] chain, String authType) {}

          @Override
          public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {}

          @Override
          public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {}

          @Override
          public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}

          @Override
          public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}

          @Override
          public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
          }
        }}, new SecureRandom());
        return ctx;
      } catch (GeneralSecurityException e) {
        throw new IOException(e.getMessage(), e);
      }
    }
    throw new IllegalStateException("Certificates are checked unless the insecure setting is on");
  }
}
