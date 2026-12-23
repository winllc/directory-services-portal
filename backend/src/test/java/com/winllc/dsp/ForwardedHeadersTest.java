package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.config.TrustedForwardedHeaderFilter;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.filter.ForwardedHeaderFilter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * P2-INF-01, on Tomcat as deployed (SERVER_FORWARD_HEADERS_STRATEGY=framework and a proxy secret):
 * a request that reaches the API port without the secret is counted and recorded under the address
 * it came from, whatever X-Forwarded-For it sends; the web tier's requests, which carry the
 * secret, keep the client's address. Each test uses its own addresses: the limiter's buckets
 * outlive a test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"server.forward-headers-strategy=framework", "portal.x509.proxy-secret=" + ForwardedHeadersTest.SECRET})
@Import(TestLicensing.Config.class)
class ForwardedHeadersTest {
  static final String SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final HttpClient HTTP = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();

  @LocalServerPort int port;
  @Autowired PortalProperties props;
  @Autowired JsonMapper mapper;
  @Autowired List<FilterRegistrationBean<?>> registrations;
  private String since;

  @DynamicPropertySource
  static void settings(DynamicPropertyRegistry registry) throws IOException {
    String dir = Files.createTempDirectory("dsp-forwarded-test").toString();
    registry.add("portal.directory-mode", () -> "memory");
    registry.add("portal.data-dir", () -> dir);
  }

  @BeforeAll
  static void license() {
    TestLicensing.use(TestLicenses.full());
  }

  @BeforeEach
  void mark() throws InterruptedException {
    since = Instant.now().toString();
    Thread.sleep(2);
  }

  @AfterEach
  void restore() {
    props.getLogin().setRateLimitPerMinute(0);
  }

  /** A sign-in attempt as it reaches the API port: with the web tier's secret or without, and the address it claims. */
  private HttpResponse<String> signIn(String username, String password, String forwardedFor, boolean throughWebTier) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/login"))
        .header("Content-Type", "application/json").header("X-DSP-Request", "1").header("X-Forwarded-For", forwardedFor)
        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(java.util.Map.of("username", username, "password", password))));
    if (throughWebTier) b.header(TrustedForwardedHeaderFilter.PROXY_SECRET_HEADER, SECRET);
    return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  /** The auth.login events since the test began, read by an administrator who signs in through the web tier. */
  private List<JsonNode> logins(String adminAddress) throws Exception {
    props.getLogin().setRateLimitPerMinute(0);
    HttpResponse<String> in = signIn("admin", "password", adminAddress, true);
    assertThat(in.statusCode()).isEqualTo(200);
    String cookie = in.headers().allValues("Set-Cookie").stream().filter(c -> c.startsWith("DSP_SESSION=")).findFirst().orElseThrow().split(";", 2)[0];
    HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
        + "/api/admin/audit?pageSize=100&action=auth.login&from=" + URLEncoder.encode(since, StandardCharsets.UTF_8)))
        .header("Cookie", cookie).header(TrustedForwardedHeaderFilter.PROXY_SECRET_HEADER, SECRET).header("X-Forwarded-For", adminAddress).build(),
        HttpResponse.BodyHandlers.ofString());
    assertThat(r.statusCode()).isEqualTo(200);
    List<JsonNode> out = new ArrayList<>();
    mapper.readTree(r.body()).get("events").forEach(e -> {
      if (!"admin".equals(e.path("actor").path("id").asString(""))) out.add(e);
    });
    return out;
  }

  private static List<String> sources(List<JsonNode> events) {
    return events.stream().map(e -> e.path("source").path("ip").asString("")).distinct().toList();
  }

  @Test
  void oneFilterDecidesAboutForwardedHeaders() {
    List<Object> forwarded = registrations.stream().map(r -> (Object) r.getFilter()).filter(f -> f instanceof ForwardedHeaderFilter).toList();
    assertThat(forwarded).as("Spring Boot's own registration steps back").hasSize(1);
    assertThat(forwarded.get(0)).isInstanceOf(TrustedForwardedHeaderFilter.class);
  }

  @Test
  void anAddressClaimedWithoutTheSecretIsNotBelieved() throws Exception {
    props.getLogin().setRateLimitPerMinute(5);
    List<Integer> statuses = new ArrayList<>();
    for (int i = 0; i < 12; i++) statuses.add(signIn("forger" + i, "Winter2026!", "203.0.113." + (i + 1), false).statusCode());
    // Twelve attempts that each claim an address of their own are one address's attempts: the peer's.
    assertThat(statuses).as("statuses %s", statuses).contains(429);
    assertThat(statuses.stream().filter(s -> s == 401).count()).isLessThanOrEqualTo(5);
    List<JsonNode> events = logins("198.51.100.200");
    assertThat(events).isNotEmpty();
    assertThat(sources(events)).as("recorded under the address the requests came from").containsOnly("127.0.0.1");
  }

  @Test
  void theWebTiersRequestsKeepTheClientsAddress() throws Exception {
    props.getLogin().setRateLimitPerMinute(5);
    List<Integer> statuses = new ArrayList<>();
    for (int i = 0; i < 12; i++) statuses.add(signIn("visitor" + i, "Winter2026!", "198.51.100." + (i + 1), true).statusCode());
    assertThat(statuses).as("each client has its own limit").containsOnly(401);
    List<JsonNode> events = logins("198.51.100.201");
    assertThat(sources(events)).hasSize(12).allSatisfy(ip -> assertThat(ip).startsWith("198.51.100."));
  }

  @Test
  void aSchemeClaimedWithoutTheSecretIsNotBelieved() throws Exception {
    HttpRequest.Builder claimed = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/info")).header("X-Forwarded-Proto", "https");
    assertThat(HTTP.send(claimed.build(), HttpResponse.BodyHandlers.discarding()).headers().firstValue("Strict-Transport-Security")).isEmpty();
    HttpRequest.Builder webTier = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/info")).header("X-Forwarded-Proto", "https")
        .header(TrustedForwardedHeaderFilter.PROXY_SECRET_HEADER, SECRET);
    assertThat(HTTP.send(webTier.build(), HttpResponse.BodyHandlers.discarding()).headers().firstValue("Strict-Transport-Security")).isPresent();
  }
}
