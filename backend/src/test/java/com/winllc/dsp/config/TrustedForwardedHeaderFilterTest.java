package com.winllc.dsp.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.TestDirs;
import jakarta.servlet.http.HttpServletRequest;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * P2-INF-01: the client's address, scheme and host are taken from Forwarded and X-Forwarded-* only
 * when the request comes from the web tier (the proxy secret) or a listed proxy; from anyone else
 * the headers are removed and the request is seen as coming from its peer.
 */
class TrustedForwardedHeaderFilterTest {
  static final String SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  /** What the application sees of a request sent by {@code peer}. */
  private static HttpServletRequest through(TrustedForwardedHeaderFilter filter, String peer, String... headers) throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/login");
    request.setRemoteAddr(peer);
    request.setScheme("http");
    request.setServerName("api.internal");
    request.setServerPort(3001);
    for (int i = 0; i < headers.length; i += 2) request.addHeader(headers[i], headers[i + 1]);
    MockFilterChain chain = new MockFilterChain();
    filter.doFilter(request, new MockHttpServletResponse(), chain);
    return (HttpServletRequest) chain.getRequest();
  }

  @Test
  void headersFromThePortalsWebTierAreHonoured() throws Exception {
    TrustedForwardedHeaderFilter filter = new TrustedForwardedHeaderFilter(() -> SECRET, List.of());
    assertThat(filter.restricted()).isTrue();
    HttpServletRequest seen = through(filter, "10.42.7.19", "X-Forwarded-For", "203.0.113.9", "X-Forwarded-Proto", "https",
        "X-Forwarded-Host", "portal.example.com", TrustedForwardedHeaderFilter.PROXY_SECRET_HEADER, SECRET);
    assertThat(seen.getRemoteAddr()).isEqualTo("203.0.113.9");
    assertThat(seen.getScheme()).isEqualTo("https");
    assertThat(seen.isSecure()).isTrue();
    assertThat(seen.getServerName()).isEqualTo("portal.example.com");
    assertThat(seen.getHeader("X-Forwarded-For")).as("used, then hidden").isNull();
    assertThat(seen.getHeader(TrustedForwardedHeaderFilter.PROXY_SECRET_HEADER)).as("the certificate check reads it later").isEqualTo(SECRET);
  }

  @Test
  void headersFromAnyoneElseAreRemovedAndThePeerIsTheClient() throws Exception {
    TrustedForwardedHeaderFilter filter = new TrustedForwardedHeaderFilter(() -> SECRET, List.of());
    for (String[] sent : new String[][] {
        {"X-Forwarded-For", "203.0.113.9"},
        {"X-Forwarded-For", "203.0.113.9", TrustedForwardedHeaderFilter.PROXY_SECRET_HEADER, "wrong"},
        {"X-Forwarded-For", "203.0.113.9", TrustedForwardedHeaderFilter.PROXY_SECRET_HEADER, ""},
        {"Forwarded", "for=203.0.113.9;proto=https;host=portal.example.com"},
        {"X-Forwarded-Proto", "https", "X-Forwarded-Host", "evil.example", "X-Forwarded-Prefix", "/x"}}) {
      HttpServletRequest seen = through(filter, "10.42.7.19", sent);
      assertThat(seen.getRemoteAddr()).as(String.join(" ", sent)).isEqualTo("10.42.7.19");
      assertThat(seen.getScheme()).isEqualTo("http");
      assertThat(seen.getServerName()).isEqualTo("api.internal");
      assertThat(seen.getHeader("X-Forwarded-For")).isNull();
      assertThat(seen.getHeader("Forwarded")).isNull();
      assertThat(seen.getHeader("X-Forwarded-Host")).isNull();
    }
    // A request without such headers is passed on as it is.
    assertThat(through(filter, "10.42.7.19").getRemoteAddr()).isEqualTo("10.42.7.19");
  }

  /**
   * Found in review: a secret file that is named but empty counted as "no secret configured", so
   * every sender's headers were honoured. It is a secret that cannot be read: nobody is taken for
   * the web tier.
   */
  @Test
  void anEmptySecretFileTrustsNobody() throws Exception {
    java.nio.file.Path empty = TestDirs.file("proxy-secret", "");
    try {
      PortalProperties.X509 x509 = new PortalProperties.X509();
      x509.setProxySecretFile(empty.toString());
      org.assertj.core.api.Assertions.assertThatThrownBy(x509::resolvedProxySecret).isInstanceOf(UncheckedIOException.class)
          .hasMessageContaining("the file is empty");
      TrustedForwardedHeaderFilter filter = new TrustedForwardedHeaderFilter(x509::resolvedProxySecret, List.of());
      assertThat(filter.restricted()).isTrue();
      assertThat(through(filter, "10.42.7.19", "X-Forwarded-For", "203.0.113.9").getRemoteAddr()).isEqualTo("10.42.7.19");
      // Whitespace only is empty too, and an empty header does not match it.
      java.nio.file.Files.writeString(empty, " \n");
      TrustedForwardedHeaderFilter blank = new TrustedForwardedHeaderFilter(x509::resolvedProxySecret, List.of());
      assertThat(through(blank, "10.42.7.19", "X-Forwarded-For", "203.0.113.9", TrustedForwardedHeaderFilter.PROXY_SECRET_HEADER, "").getRemoteAddr())
          .isEqualTo("10.42.7.19");
      // With a value in it, the web tier is honoured again.
      java.nio.file.Files.writeString(empty, SECRET + "\n");
      TrustedForwardedHeaderFilter filled = new TrustedForwardedHeaderFilter(x509::resolvedProxySecret, List.of());
      assertThat(through(filled, "10.42.7.19", "X-Forwarded-For", "203.0.113.9", TrustedForwardedHeaderFilter.PROXY_SECRET_HEADER, SECRET).getRemoteAddr())
          .isEqualTo("203.0.113.9");
    } finally {
      java.nio.file.Files.deleteIfExists(empty);
    }
  }

  /**
   * Found in review: a listed range was compared with a peer of the other address family by its
   * leading bytes. 42.1.4.248 is 2a 01 04 f8: the IPv6 range 2a01:4f8::/32 matched it, and a
   * longer prefix failed the request with an error.
   */
  @Test
  void aListedRangeOnlyMatchesAddressesOfItsOwnFamily() throws Exception {
    TrustedForwardedHeaderFilter v6 = new TrustedForwardedHeaderFilter(() -> SECRET, List.of("2a01:4f8::/32", "2a01:4f8:1::/48"));
    assertThat(through(v6, "42.1.4.248", "X-Forwarded-For", "203.0.113.9").getRemoteAddr()).isEqualTo("42.1.4.248");
    assertThat(through(v6, "2a01:4f8:1::7", "X-Forwarded-For", "203.0.113.9").getRemoteAddr()).isEqualTo("203.0.113.9");
    TrustedForwardedHeaderFilter v4 = new TrustedForwardedHeaderFilter(() -> SECRET, List.of("10.0.0.0/8"));
    assertThat(through(v4, "a00::1", "X-Forwarded-For", "203.0.113.9").getRemoteAddr()).isEqualTo("a00::1");
    assertThat(through(v4, "10.1.2.3", "X-Forwarded-For", "203.0.113.9").getRemoteAddr()).isEqualTo("203.0.113.9");
  }

  @Test
  void aListedProxyIsHonouredWithoutTheSecret() throws Exception {
    TrustedForwardedHeaderFilter filter = new TrustedForwardedHeaderFilter(() -> SECRET, List.of("10.9.0.0/24", "2001:db8::/64"));
    assertThat(through(filter, "10.9.0.7", "X-Forwarded-For", "203.0.113.9").getRemoteAddr()).isEqualTo("203.0.113.9");
    assertThat(through(filter, "2001:db8::7", "X-Forwarded-For", "203.0.113.9").getRemoteAddr()).isEqualTo("203.0.113.9");
    assertThat(through(filter, "10.9.1.7", "X-Forwarded-For", "203.0.113.9").getRemoteAddr()).isEqualTo("10.9.1.7");
    // A list without a secret restricts too.
    TrustedForwardedHeaderFilter listOnly = new TrustedForwardedHeaderFilter(() -> null, List.of("10.9.0.7"));
    assertThat(listOnly.restricted()).isTrue();
    assertThat(through(listOnly, "10.9.0.7", "X-Forwarded-For", "203.0.113.9").getRemoteAddr()).isEqualTo("203.0.113.9");
    assertThat(through(listOnly, "10.9.0.8", "X-Forwarded-For", "203.0.113.9").getRemoteAddr()).isEqualTo("10.9.0.8");
  }

  @Test
  void withNothingConfiguredHeadersAreHonouredAsBefore() throws Exception {
    TrustedForwardedHeaderFilter filter = new TrustedForwardedHeaderFilter(() -> null, List.of());
    assertThat(filter.restricted()).isFalse();
    assertThat(through(filter, "10.42.7.19", "X-Forwarded-For", "203.0.113.9").getRemoteAddr()).isEqualTo("203.0.113.9");
  }

  @Test
  void aSecretThatCannotBeReadTrustsNobody() throws Exception {
    AtomicReference<String> file = new AtomicReference<>();
    TrustedForwardedHeaderFilter filter = new TrustedForwardedHeaderFilter(() -> {
      if (file.get() == null) throw new UncheckedIOException("Cannot read X509_PROXY_SECRET_FILE", new java.io.IOException("gone"));
      return file.get();
    }, List.of());
    assertThat(filter.restricted()).isTrue();
    assertThat(through(filter, "10.42.7.19", "X-Forwarded-For", "203.0.113.9", TrustedForwardedHeaderFilter.PROXY_SECRET_HEADER, SECRET).getRemoteAddr())
        .isEqualTo("10.42.7.19");
  }
}
