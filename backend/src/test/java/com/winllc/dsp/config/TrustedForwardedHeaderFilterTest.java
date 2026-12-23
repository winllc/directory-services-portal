package com.winllc.dsp.config;

import static org.assertj.core.api.Assertions.assertThat;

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
