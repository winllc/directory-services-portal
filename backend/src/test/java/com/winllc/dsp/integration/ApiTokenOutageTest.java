package com.winllc.dsp.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.cluster.GatedDocuments;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * P2-CLU-03: a replica that cannot check the shared database no longer accepts a token from its
 * own copy for as long as that lasts. A failed check used to leave the old copy in use, as good as
 * new, so a token revoked on another replica went on working on the one that was cut off.
 */
class ApiTokenOutageTest {
  static final JsonMapper MAPPER = JsonMapper.builder().build();

  @TempDir Path dir;

  private ApiTokens replica(GatedDocuments docs, String file) {
    return new ApiTokens(dir.resolve(file), MAPPER, docs.cluster(), Clock.systemUTC());
  }

  private static void await(java.util.function.BooleanSupplier done) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (!done.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
    assertThat(done.getAsBoolean()).isTrue();
  }

  @Test
  void aTokenIsNotAcceptedFromACopyThatCouldNotBeCheckedForTooLong() throws Exception {
    GatedDocuments docs = new GatedDocuments(Duration.ofMillis(20));
    docs.outageLimit(Duration.ofMillis(600));
    ApiTokens here = replica(docs, "here.json");
    ApiTokens there = replica(docs, "there.json");
    String secret = there.create("crm", List.of("entries:read"), List.of(), Duration.ofDays(1), null, "admin", "uid=admin,dc=x").secret();
    await(() -> here.check(secret).ok());

    // This replica loses the database; the token is revoked on the other one.
    docs.down();
    Thread.sleep(40);
    // Within the limit the copy is used: an integration keeps working through a failover.
    assertThat(here.check(secret).ok()).isTrue();
    docs.up();
    there.revoke(there.list().get(0).id(), "admin");
    docs.down();

    // Before: accepted for as long as the database was away. Now: refused once the limit has passed, as unavailable, not as invalid.
    await(() -> !here.check(secret).ok());
    assertThat(here.check(secret).problem()).isEqualTo(ApiTokens.UNAVAILABLE);
    // A token that is unknown here stays unknown: only one that would be accepted is held back.
    assertThat(here.check(ApiTokens.PREFIX + "x".repeat(43)).problem()).isEqualTo("unknown");

    // The database is back: the revocation is seen.
    docs.up();
    await(() -> "revoked".equals(here.check(secret).problem()));
  }

  /** The request is answered 503 with a code and Retry-After, and is not counted as a wrong token. */
  @Test
  void theRequestIsAnswered503NotAsAWrongToken() throws Exception {
    GatedDocuments docs = new GatedDocuments(Duration.ofMillis(20));
    docs.outageLimit(Duration.ofMillis(200));
    ApiTokens here = replica(docs, "here.json");
    String secret = here.create("crm", List.of("entries:read"), List.of(), Duration.ofDays(1), null, "admin", "uid=admin,dc=x").secret();
    docs.down();
    await(() -> ApiTokens.UNAVAILABLE.equals(here.check(secret).problem()));

    // Neither the owners nor the limiter nor the audit trail are reached.
    ApiTokenFilter filter = new ApiTokenFilter(here, null, null, null, null, null);
    org.springframework.mock.web.MockHttpServletRequest request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/v1/entries");
    request.addHeader("Authorization", "Bearer " + secret);
    org.springframework.mock.web.MockHttpServletResponse response = new org.springframework.mock.web.MockHttpServletResponse();
    org.springframework.mock.web.MockFilterChain chain = new org.springframework.mock.web.MockFilterChain();
    filter.doFilter(request, response, chain);

    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getHeader("Retry-After")).isEqualTo("30");
    assertThat(response.getHeader("WWW-Authenticate")).isNull();
    assertThat(MAPPER.readTree(response.getContentAsString()).get("code").asString()).isEqualTo("store_unavailable");
    assertThat(chain.getRequest()).isNull();
  }

  @Test
  void aTokenThatWasNotRevokedWorksAgainOnceTheDatabaseAnswers() throws Exception {
    GatedDocuments docs = new GatedDocuments(Duration.ofMillis(20));
    docs.outageLimit(Duration.ofMillis(200));
    ApiTokens here = replica(docs, "here.json");
    String secret = here.create("crm", List.of("entries:read"), List.of(), Duration.ofDays(1), null, "admin", "uid=admin,dc=x").secret();
    docs.down();
    await(() -> ApiTokens.UNAVAILABLE.equals(here.check(secret).problem()));
    docs.up();
    await(() -> here.check(secret).ok());
  }

  /**
   * Found in review: any positive limit was applied, also one shorter than a quiet replica's
   * half-minute check or a slow check itself, which answers 503 to valid tokens while the database
   * is merely slow.
   */
  @Test
  void aLimitShorterThanTheChecksTakeIsRaised() {
    com.winllc.dsp.cluster.DatabaseProperties props = new com.winllc.dsp.cluster.DatabaseProperties();
    assertThat(props.effectiveTokenOutageLimit()).isEqualTo(Duration.ofMinutes(5));
    props.setTokenOutageLimit(Duration.ofSeconds(10));
    assertThat(props.effectiveTokenOutageLimit()).isEqualTo(Duration.ofMinutes(1));
    props.setTokenOutageLimit(Duration.ofMinutes(30));
    assertThat(props.effectiveTokenOutageLimit()).isEqualTo(Duration.ofMinutes(30));
    props.setTokenOutageLimit(Duration.ZERO);
    assertThat(props.effectiveTokenOutageLimit()).isEqualTo(Duration.ZERO);
    props.setTokenOutageLimit(Duration.ofSeconds(-1));
    assertThat(props.effectiveTokenOutageLimit()).isEqualTo(Duration.ZERO);
    props.setTokenOutageLimit(null);
    assertThat(props.effectiveTokenOutageLimit()).isEqualTo(Duration.ZERO);
  }

  /** Found in review: as for audit pull tokens, a check that took longer than the limit does not make the copy fresh. */
  @Test
  void aCheckThatTookLongerThanTheLimitDoesNotMakeTheCopyFresh() throws Exception {
    GatedDocuments docs = new GatedDocuments(Duration.ofMillis(20));
    docs.outageLimit(Duration.ofMillis(400));
    ApiTokens here = replica(docs, "here.json");
    String secret = here.create("crm", List.of("entries:read"), List.of(), Duration.ofDays(1), null, "admin", "uid=admin,dc=x").secret();
    await(() -> here.check(secret).ok());
    Thread.sleep(40);
    docs.close(GatedDocuments.Call.VERSION);
    java.util.concurrent.CompletableFuture<ApiTokens.Check> slow = java.util.concurrent.CompletableFuture.supplyAsync(() -> here.check(secret));
    docs.awaitStalled(GatedDocuments.Call.VERSION);
    Thread.sleep(600);
    docs.open(GatedDocuments.Call.VERSION);
    assertThat(slow.get(5, java.util.concurrent.TimeUnit.SECONDS).problem()).isEqualTo(ApiTokens.UNAVAILABLE);
    await(() -> here.check(secret).ok());
  }

  @Test
  void withTheLimitAtZeroTheCopyIsUsedForAsLongAsTheOutageLasts() throws Exception {
    GatedDocuments docs = new GatedDocuments(Duration.ofMillis(20));
    docs.outageLimit(Duration.ZERO);
    ApiTokens here = replica(docs, "here.json");
    String secret = here.create("crm", List.of("entries:read"), List.of(), Duration.ofDays(1), null, "admin", "uid=admin,dc=x").secret();
    docs.down();
    Thread.sleep(300);
    assertThat(here.check(secret).ok()).isTrue();
  }

  /** The last use is not written while the database doesn't answer: before, every request tried, one after another, and waited for it. */
  @Test
  void theLastUseIsNotWrittenWhileTheDatabaseIsAway() throws Exception {
    GatedDocuments docs = new GatedDocuments(Duration.ofMillis(20));
    ApiTokens here = replica(docs, "here.json");
    String secret = here.create("crm", List.of("entries:read"), List.of(), Duration.ofDays(1), null, "admin", "uid=admin,dc=x").secret();
    docs.down();
    Thread.sleep(40);
    // The first request after the refresh interval finds the database away.
    assertThat(here.check(secret).ok()).isTrue();
    int before = docs.updates.get();
    for (int i = 0; i < 20; i++) assertThat(here.check(secret).ok()).isTrue();
    assertThat(docs.updates.get()).isEqualTo(before);
    assertThat(here.list().get(0).lastUsedAt()).isNull();

    docs.up();
    await(() -> {
      here.check(secret);
      return here.list().get(0).lastUsedAt() != null;
    });
  }

  @Test
  void withoutASharedDatabaseNothingChanges() throws Exception {
    ApiTokens alone = new ApiTokens(dir.resolve("alone.json"), MAPPER, com.winllc.dsp.cluster.Cluster.standalone(), Clock.systemUTC());
    String secret = alone.create("crm", List.of("entries:read"), List.of(), Duration.ofDays(1), null, "admin", "uid=admin,dc=x").secret();
    assertThat(alone.check(secret).ok()).isTrue();
    assertThat(alone.list().get(0).lastUsedAt()).isNotNull();
  }
}
