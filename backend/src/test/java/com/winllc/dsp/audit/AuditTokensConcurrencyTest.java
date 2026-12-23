package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.winllc.dsp.cluster.GatedDocuments;
import com.winllc.dsp.cluster.GatedDocuments.Call;
import com.winllc.dsp.model.SessionUser;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * A SIEM pulling the audit trail with its token doesn't wait for a token being made or revoked, nor
 * for another request's check of the shared database; and a flood of wrong tokens doesn't query the
 * database on every attempt (SEC-15, AUD-18).
 */
class AuditTokensConcurrencyTest {
  static final JsonMapper MAPPER = JsonMapper.builder().build();
  static final SessionUser ADMIN = new SessionUser("admin", "uid=admin,ou=people,dc=example,dc=com", "Admin", null, List.of(), true, "password", null);
  static final Duration QUICK = Duration.ofSeconds(1);

  @TempDir Path dir;
  GatedDocuments docs;

  @AfterEach
  void openAll() {
    if (docs != null) for (Call c : Call.values()) docs.open(c);
  }

  @Test
  void aPullIsNotHeldUpByATokenBeingMadeOrAnotherReadersCheck() throws Exception {
    docs = new GatedDocuments(Duration.ZERO);
    AuditTokens tokens = new AuditTokens(dir.resolve(AuditTokens.FILE), MAPPER, docs);
    String secret = tokens.create("siem", ADMIN, Duration.ofDays(30)).secret();
    assertThat(tokens.authenticate(secret)).isNotNull();

    // An admin makes a token while the database is slow: the change holds the lock meanwhile.
    docs.close(Call.UPDATE);
    CompletableFuture<?> making = CompletableFuture.runAsync(() -> {
      try {
        tokens.create("other", ADMIN, Duration.ofDays(30));
      } catch (java.io.IOException e) {
        throw new IllegalStateException(e);
      }
    });
    docs.awaitStalled(Call.UPDATE);
    assertThat(assertTimeoutPreemptively(QUICK, () -> tokens.authenticate(secret))).isNotNull();
    assertThat(assertTimeoutPreemptively(QUICK, () -> tokens.authenticate("ensat_wrong"))).isNull();
    assertThat(assertTimeoutPreemptively(QUICK, () -> tokens.list())).hasSize(1);
    docs.open(Call.UPDATE);
    making.get(5, TimeUnit.SECONDS);
    assertThat(tokens.list()).hasSize(2);

    // Another request's check of the database is slow: pulls take the tokens in hand.
    docs.close(Call.VERSION);
    CompletableFuture<?> checking = CompletableFuture.supplyAsync(() -> tokens.authenticate(secret));
    docs.awaitStalled(Call.VERSION);
    assertThat(assertTimeoutPreemptively(QUICK, () -> tokens.authenticate(secret))).isNotNull();
    docs.open(Call.VERSION);
    checking.get(5, TimeUnit.SECONDS);
  }

  /** Found in review: while one pull recorded a token's use on a slow database, every other pull with that token waited for it. */
  @Test
  void aPullIsNotHeldUpByAnotherPullsRecordOfUse() throws Exception {
    docs = new GatedDocuments(Duration.ofHours(1));
    AuditTokens tokens = new AuditTokens(dir.resolve(AuditTokens.FILE), MAPPER, docs);
    String secret = tokens.create("siem", ADMIN, Duration.ofDays(30)).secret();
    // Never used yet: the first pull records the use, and the database is slow to take it.
    docs.close(Call.UPDATE);
    CompletableFuture<?> first = CompletableFuture.supplyAsync(() -> tokens.authenticate(secret));
    docs.awaitStalled(Call.UPDATE);
    assertThat(assertTimeoutPreemptively(QUICK, () -> tokens.authenticate(secret))).isNotNull();
    assertThat(assertTimeoutPreemptively(QUICK, () -> tokens.authenticate(secret))).isNotNull();
    docs.open(Call.UPDATE);
    assertThat(first.get(5, TimeUnit.SECONDS)).isNotNull();
    assertThat(tokens.list().get(0).lastUsedAt()).isNotNull();
  }

  /**
   * Found in review: the copy counted as checked when the check ended. A check that takes longer
   * than the limit says what the database held when it began: older than the limit allows.
   */
  @Test
  void aCheckThatTookLongerThanTheLimitDoesNotMakeTheCopyFresh() throws Exception {
    docs = new GatedDocuments(Duration.ofMillis(20));
    docs.outageLimit(Duration.ofMillis(400));
    AuditTokens tokens = new AuditTokens(dir.resolve(AuditTokens.FILE), MAPPER, docs);
    String secret = tokens.create("siem", ADMIN, Duration.ofDays(30)).secret();
    assertThat(tokens.authenticate(secret)).isNotNull();
    Thread.sleep(40);
    docs.close(Call.VERSION);
    CompletableFuture<Object> slow = CompletableFuture.supplyAsync(() -> {
      try {
        return tokens.authenticate(secret);
      } catch (AuditTokens.Unavailable e) {
        return e;
      }
    });
    docs.awaitStalled(Call.VERSION);
    Thread.sleep(600);
    docs.open(Call.VERSION);
    assertThat(slow.get(5, TimeUnit.SECONDS)).isInstanceOf(AuditTokens.Unavailable.class);
    // The next check is quick again: the token works.
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    boolean accepted = false;
    while (!accepted && System.nanoTime() < deadline) {
      try {
        accepted = tokens.authenticate(secret) != null;
      } catch (AuditTokens.Unavailable e) {
        Thread.sleep(10);
      }
    }
    assertThat(accepted).isTrue();
  }

  @Test
  void wrongTokensAndRepeatedPullsDoNotWriteOrQueryOnEveryAttempt() throws Exception {
    docs = new GatedDocuments(Duration.ofHours(1));
    AuditTokens tokens = new AuditTokens(dir.resolve(AuditTokens.FILE), MAPPER, docs);
    String secret = tokens.create("siem", ADMIN, Duration.ofDays(30)).secret();
    int versions = docs.versions.get();
    int updates = docs.updates.get();
    for (int i = 0; i < 500; i++) assertThat(tokens.authenticate("ensat_wrong" + i)).isNull();
    for (int i = 0; i < 500; i++) assertThat(tokens.authenticate(secret)).isNotNull();
    assertThat(docs.versions.get()).as("database checks").isEqualTo(versions);
    // The last use is recorded once (then at most once a minute), not on every pull.
    assertThat(docs.updates.get() - updates).as("writes").isEqualTo(1);
    assertThat(tokens.list().get(0).lastUsedAt()).isNotNull();
  }

  /** P2-CLU-03: a pull token is not accepted from a copy that could not be checked against the database for longer than the limit. */
  @Test
  void aTokenIsNotAcceptedFromACopyThatCouldNotBeCheckedForTooLong() throws Exception {
    docs = new GatedDocuments(Duration.ofMillis(20));
    docs.outageLimit(Duration.ofMillis(600));
    AuditTokens here = new AuditTokens(dir.resolve(AuditTokens.FILE), MAPPER, docs);
    String secret = here.create("siem", ADMIN, Duration.ofDays(30)).secret();
    AuditTokens there = new AuditTokens(dir.resolve("other-" + AuditTokens.FILE), MAPPER, docs);
    assertThat(here.authenticate(secret)).isNotNull();

    docs.down();
    Thread.sleep(40);
    // Within the limit the copy is used.
    assertThat(here.authenticate(secret)).isNotNull();
    docs.up();
    there.revoke(there.list().get(0).id(), "admin");
    docs.down();
    // Before: accepted for as long as the database was away.
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    boolean refused = false;
    while (!refused && System.nanoTime() < deadline) {
      try {
        here.authenticate(secret);
        Thread.sleep(10);
      } catch (AuditTokens.Unavailable e) {
        refused = true;
      }
    }
    assertThat(refused).isTrue();
    // A wrong token is still just wrong.
    assertThat(here.authenticate(AuditTokens.PREFIX + "x".repeat(43))).isNull();

    docs.up();
    deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (System.nanoTime() < deadline) {
      try {
        if (here.authenticate(secret) == null) break;
      } catch (AuditTokens.Unavailable e) {
        // not yet checked again
      }
      Thread.sleep(10);
    }
    assertThat(here.authenticate(secret)).isNull();
  }

  @Test
  void aRevocationOnAnotherReplicaIsSeenWithinTheRefreshInterval() throws Exception {
    docs = new GatedDocuments(Duration.ofMillis(200));
    AuditTokens here = new AuditTokens(dir.resolve(AuditTokens.FILE), MAPPER, docs);
    String secret = here.create("siem", ADMIN, Duration.ofDays(30)).secret();
    assertThat(here.authenticate(secret)).isNotNull();
    AuditTokens there = new AuditTokens(dir.resolve("other-" + AuditTokens.FILE), MAPPER, docs);
    there.revoke(here.list().get(0).id(), "admin");
    long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
    while (here.authenticate(secret) != null && System.nanoTime() < deadline) Thread.sleep(20);
    assertThat(here.authenticate(secret)).isNull();
  }

  @Test
  void tokensRemovedAndWrittenAgainAreReadAgain() throws Exception {
    docs = new GatedDocuments(Duration.ZERO);
    AuditTokens tokens = new AuditTokens(dir.resolve(AuditTokens.FILE), MAPPER, docs);
    String secret = tokens.create("siem", ADMIN, Duration.ofDays(30)).secret();
    tokens.create("other", ADMIN, Duration.ofDays(30));
    assertThat(tokens.authenticate(secret)).isNotNull();
    // The document is removed and created again empty (its version starts over).
    docs.write(AuditTokens.DOCUMENT, "[]", 1);
    assertThat(tokens.authenticate(secret)).isNull();
    assertThat(tokens.list()).isEmpty();
  }

  @Test
  void aRevocationOnAnOlderReplicaKeepsTheNewerReleasesFields() throws Exception {
    // A newer release stored a field this one doesn't read; revoking here keeps it (CLU-02).
    JsonMapper lenient = JsonMapper.builder().disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    docs = new GatedDocuments(Duration.ZERO);
    docs.write(AuditTokens.DOCUMENT, "[{\"id\":\"t1\",\"name\":\"siem\",\"hash\":\"x\",\"prefix\":\"ensat_ab\",\"createdBy\":\"admin\","
        + "\"createdAt\":\"2026-01-01T00:00:00Z\",\"allowedNetworks\":[\"10.0.0.0/8\"]}]", 5);
    AuditTokens tokens = new AuditTokens(dir.resolve(AuditTokens.FILE), lenient, docs);
    tokens.revoke("t1", "admin");
    var doc = lenient.readTree(docs.get(AuditTokens.DOCUMENT).content());
    assertThat(doc.at("/0/revokedBy").asString()).isEqualTo("admin");
    assertThat(doc.at("/0/allowedNetworks/0").asString()).isEqualTo("10.0.0.0/8");
  }
}
