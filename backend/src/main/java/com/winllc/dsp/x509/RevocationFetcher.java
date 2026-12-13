package com.winllc.dsp.x509;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Bounded HTTP fetches of OCSP responses and CRLs (a certificate's AIA or CRL distribution point
 * is chosen by whoever issued it):
 *
 * <ul>
 *   <li>http and https only; at most three redirects, and only to the same host (SEC-14);
 *   <li>5 s to connect and 10 s between reads, and never past the check's deadline; a size limit;
 *   <li>the host is resolved once, every address it has is checked, and the connection goes to the
 *       address checked, not to a second lookup's answer (SEC-14);
 *   <li>never to link-local, multicast, unspecified or cloud-metadata addresses, and to loopback
 *       only where allowed (the configured responder, or a host on the allow-list): a local OCSP
 *       relay on an air-gapped network. Private addresses are allowed (on-premises responders).
 * </ul>
 *
 * <p>A proxy that the JVM's {@link ProxySelector} chooses for the address (http.proxyHost,
 * https.proxyHost) is still used; the proxy then resolves the name itself.
 */
class RevocationFetcher {
  static final int CONNECT_TIMEOUT_MS = 5_000;
  static final int READ_TIMEOUT_MS = 10_000;
  static final int MAX_REDIRECTS = 3;
  private static final int MAX_HEADER_BYTES = 32 * 1024;
  /** Cloud instance-metadata addresses outside the link-local range (Alibaba, AWS IPv6, Oracle, Azure). */
  private static final Set<String> METADATA = Set.of("100.100.100.200", "fd00:ec2:0:0:0:0:0:254", "192.0.0.192", "168.63.129.16");

  /** How a host name is resolved (tests resolve names to the addresses they need). */
  interface Resolver {
    InetAddress[] resolve(String host) throws UnknownHostException;
  }

  private final Resolver resolver;

  RevocationFetcher() {
    this(InetAddress::getAllByName);
  }

  RevocationFetcher(Resolver resolver) {
    this.resolver = resolver;
  }

  /** As {@link #fetch(URI, byte[], String, long, Instant, boolean)}, within the read timeout and with loopback allowed. */
  byte[] fetch(URI uri, byte[] body, String contentType, long maxBytes) throws IOException {
    return fetch(uri, body, contentType, maxBytes, Instant.now().plusMillis(CONNECT_TIMEOUT_MS + READ_TIMEOUT_MS), true);
  }

  /**
   * GET (body null) or POST the body; the response body when the server answered 200.
   *
   * @param deadline when the whole fetch, redirects included, gives up
   * @param loopbackAllowed whether the host may be a loopback address
   */
  byte[] fetch(URI uri, byte[] body, String contentType, long maxBytes, Instant deadline, boolean loopbackAllowed) throws IOException {
    URI current = uri;
    for (int hop = 0; ; hop++) {
      InetAddress address = checkTarget(current, loopbackAllowed);
      Response r = exchange(current, address, body, contentType, maxBytes, deadline);
      if (r.status() >= 300 && r.status() < 400 && r.location() != null) {
        if (hop >= MAX_REDIRECTS) throw new IOException("Too many redirects from " + uri);
        URI next;
        try {
          next = current.resolve(r.location().trim());
        } catch (IllegalArgumentException e) {
          throw new IOException("A redirect from " + current + " to an invalid address", e);
        }
        String scheme = next.getScheme() == null ? "" : next.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) throw new IOException("Not fetched (only http and https): " + next);
        if (next.getHost() == null || !next.getHost().equalsIgnoreCase(current.getHost())) {
          throw new IOException("Not following a redirect from " + current.getHost() + " to another host (" + next.getHost() + ")");
        }
        current = next;
        continue;
      }
      if (r.status() != 200) throw new IOException(current + " answered HTTP " + r.status());
      return r.body();
    }
  }

  /**
   * Refuses schemes other than http(s) and hosts with a blocked address; the address to connect
   * to otherwise (the first of the host's, all of which were checked).
   */
  InetAddress checkTarget(URI uri, boolean loopbackAllowed) throws IOException {
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("http") && !scheme.equals("https")) throw new IOException("Not fetched (only http and https): " + uri);
    String host = uri.getHost();
    if (host == null || host.isBlank()) throw new IOException("No host in " + uri);
    InetAddress[] addresses;
    try {
      addresses = resolver.resolve(bare(host));
    } catch (UnknownHostException e) {
      throw new IOException("Unknown host " + host, e);
    }
    if (addresses == null || addresses.length == 0) throw new IOException("Unknown host " + host);
    for (InetAddress a : addresses) {
      if (blocked(a)) throw new IOException("Not fetched: " + host + " is a link-local, multicast or metadata address (" + a.getHostAddress() + ")");
      if (a.isLoopbackAddress() && !loopbackAllowed) {
        throw new IOException("Not fetched: " + host + " is a loopback address (" + a.getHostAddress() + "); list the host in"
            + " ENS_X509_REVOCATION_ALLOWED_HOSTS to allow it");
      }
    }
    return addresses[0];
  }

  static boolean blocked(InetAddress a) {
    return a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isMulticastAddress() || METADATA.contains(a.getHostAddress());
  }

  /** A host without the brackets of an IPv6 literal. */
  static String bare(String host) {
    return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
  }

  private record Response(int status, String location, byte[] body) {}

  /** One request and its answer, over a connection to {@code address} (or the JVM's proxy). */
  private Response exchange(URI uri, InetAddress address, byte[] body, String contentType, long maxBytes, Instant deadline) throws IOException {
    boolean https = "https".equalsIgnoreCase(uri.getScheme());
    String host = bare(uri.getHost());
    int port = uri.getPort() > 0 ? uri.getPort() : https ? 443 : 80;
    Proxy proxy = proxyFor(uri);
    Socket socket = new Socket();
    try {
      InetSocketAddress target = proxy == null ? new InetSocketAddress(address, port) : (InetSocketAddress) proxy.address();
      if (target.isUnresolved()) target = new InetSocketAddress(target.getHostString(), target.getPort());
      socket.connect(target, timeout(CONNECT_TIMEOUT_MS, deadline));
      socket.setSoTimeout(timeout(READ_TIMEOUT_MS, deadline));
      Socket channel = socket;
      if (proxy != null && https) tunnel(socket, host, port, deadline);
      if (https) {
        SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(socket, host, port, true);
        SSLParameters params = ssl.getSSLParameters();
        // The certificate must name the host asked for, as for any https request.
        params.setEndpointIdentificationAlgorithm("HTTPS");
        if (!host.contains(":") && !host.matches("[0-9.]+")) params.setServerNames(List.of(new SNIHostName(host)));
        ssl.setSSLParameters(params);
        ssl.setSoTimeout(timeout(READ_TIMEOUT_MS, deadline));
        ssl.startHandshake();
        channel = ssl;
      }
      String target2 = proxy != null && !https ? uri.toASCIIString() : origin(uri);
      StringBuilder head = new StringBuilder();
      head.append(body == null ? "GET " : "POST ").append(target2).append(" HTTP/1.1\r\n");
      head.append("Host: ").append(uri.getHost()).append(uri.getPort() > 0 ? ":" + uri.getPort() : "").append("\r\n");
      head.append("User-Agent: directory-services-portal\r\nAccept: */*\r\nConnection: close\r\n");
      if (body != null) {
        head.append("Content-Type: ").append(contentType).append("\r\nContent-Length: ").append(body.length).append("\r\n");
      }
      head.append("\r\n");
      OutputStream out = channel.getOutputStream();
      out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
      if (body != null) out.write(body);
      out.flush();
      InputStream in = new BufferedInputStream(new Deadlined(channel.getInputStream(), channel, deadline));
      return read(in, uri, maxBytes);
    } finally {
      try {
        socket.close();
      } catch (IOException ignored) {
        // Closed.
      }
    }
  }

  /** The request target: path and query, as sent. */
  private static String origin(URI uri) {
    String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
  }

  /** The proxy the JVM chooses for {@code uri}; null to connect directly. */
  private static Proxy proxyFor(URI uri) {
    ProxySelector selector = ProxySelector.getDefault();
    if (selector == null) return null;
    try {
      for (Proxy p : selector.select(uri)) {
        if (p.type() == Proxy.Type.HTTP && p.address() instanceof InetSocketAddress) return p;
        if (p.type() == Proxy.Type.DIRECT) return null;
      }
    } catch (RuntimeException e) {
      return null;
    }
    return null;
  }

  /** Opens a tunnel to {@code host}:{@code port} through an http proxy (CONNECT). */
  private static void tunnel(Socket socket, String host, int port, Instant deadline) throws IOException {
    String authority = (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
    OutputStream out = socket.getOutputStream();
    out.write(("CONNECT " + authority + " HTTP/1.1\r\nHost: " + authority + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
    out.flush();
    InputStream in = new Deadlined(socket.getInputStream(), socket, deadline);
    String status = line(in);
    int code = statusCode(status);
    while (!line(in).isEmpty()) {
      // Headers of the proxy's answer.
    }
    if (code != 200) throw new IOException("The proxy refused a tunnel to " + authority + ": " + status);
  }

  private static Response read(InputStream in, URI from, long maxBytes) throws IOException {
    int status;
    Map<String, String> headers;
    do {
      status = statusCode(line(in));
      headers = new HashMap<>();
      int total = 0;
      for (String h = line(in); !h.isEmpty(); h = line(in)) {
        total += h.length();
        if (total > MAX_HEADER_BYTES) throw new IOException(from + " sent too many headers");
        int colon = h.indexOf(':');
        if (colon > 0) headers.putIfAbsent(h.substring(0, colon).trim().toLowerCase(Locale.ROOT), h.substring(colon + 1).trim());
      }
    } while (status >= 100 && status < 200);
    if (status != 200) return new Response(status, headers.get("location"), null);
    String encoding = headers.getOrDefault("transfer-encoding", "").toLowerCase(Locale.ROOT);
    if (encoding.contains("chunked")) return new Response(status, null, chunked(in, from, maxBytes));
    String length = headers.get("content-length");
    if (length != null) {
      long n;
      try {
        n = Long.parseLong(length.trim());
      } catch (NumberFormatException e) {
        throw new IOException(from + " sent an invalid Content-Length");
      }
      if (n < 0) throw new IOException(from + " sent an invalid Content-Length");
      if (n > maxBytes) throw new IOException(from + " sent " + n + " bytes, more than the " + maxBytes + " allowed");
      byte[] b = in.readNBytes((int) n);
      if (b.length < n) throw new IOException(from + " ended its answer early");
      return new Response(status, null, b);
    }
    return new Response(status, null, readAtMost(in, maxBytes, from));
  }

  private static byte[] chunked(InputStream in, URI from, long maxBytes) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    while (true) {
      String size = line(in);
      int semi = size.indexOf(';');
      long n;
      try {
        n = Long.parseLong((semi >= 0 ? size.substring(0, semi) : size).trim(), 16);
      } catch (NumberFormatException e) {
        throw new IOException(from + " sent an invalid chunk");
      }
      if (n < 0) throw new IOException(from + " sent an invalid chunk");
      if (n == 0) {
        while (!line(in).isEmpty()) {
          // Trailers.
        }
        return out.toByteArray();
      }
      if (out.size() + n > maxBytes) throw new IOException(from + " sent more than the " + maxBytes + " bytes allowed");
      byte[] b = in.readNBytes((int) n);
      if (b.length < n) throw new IOException(from + " ended its answer early");
      out.write(b, 0, b.length);
      line(in);
    }
  }

  private static byte[] readAtMost(InputStream in, long maxBytes, URI from) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    long total = 0;
    int n;
    while ((n = in.read(buf)) > 0) {
      total += n;
      if (total > maxBytes) throw new IOException(from + " sent more than the " + maxBytes + " bytes allowed");
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  /** A line of the answer's head, without its CR LF; at most {@value #MAX_HEADER_BYTES} bytes. */
  private static String line(InputStream in) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream(64);
    int c;
    while ((c = in.read()) != -1) {
      if (c == '\n') break;
      if (b.size() >= MAX_HEADER_BYTES) throw new IOException("An answer's header line is too long");
      b.write(c);
    }
    if (c == -1 && b.size() == 0) throw new IOException("The connection closed before an answer");
    String s = b.toString(StandardCharsets.ISO_8859_1);
    return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
  }

  private static int statusCode(String statusLine) throws IOException {
    String[] parts = statusLine.split(" ", 3);
    if (parts.length < 2 || !parts[0].startsWith("HTTP/")) throw new IOException("Not an HTTP answer");
    try {
      return Integer.parseInt(parts[1].trim());
    } catch (NumberFormatException e) {
      throw new IOException("Not an HTTP answer");
    }
  }

  /** {@code max} milliseconds, or what is left until {@code deadline} when less; refused once it has passed. */
  private static int timeout(int max, Instant deadline) throws SocketTimeoutException {
    long left = Duration.between(Instant.now(), deadline).toMillis();
    if (left <= 0) throw new SocketTimeoutException("The revocation check ran out of time");
    return (int) Math.min(max, left);
  }

  /** Reads that wait at most the read timeout, and not past the deadline. */
  private static final class Deadlined extends FilterInputStream {
    private final Socket socket;
    private final Instant deadline;

    Deadlined(InputStream in, Socket socket, Instant deadline) {
      super(in);
      this.socket = socket;
      this.deadline = deadline;
    }

    private void arm() throws IOException {
      socket.setSoTimeout(timeout(READ_TIMEOUT_MS, deadline));
    }

    @Override
    public int read() throws IOException {
      arm();
      return super.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      arm();
      return super.read(b, off, len);
    }
  }
}
