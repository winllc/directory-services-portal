package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.winllc.dsp.audit.AuditEvent;
import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.audit.AuditStore;
import com.winllc.dsp.audit.JdbcAuditStore;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.DatabaseProperties;
import com.winllc.dsp.config.EnsProperties;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.jobs.Job;
import com.winllc.dsp.jobs.JobContext;
import com.winllc.dsp.jobs.JobService;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.service.LoginThrottle;
import com.winllc.dsp.service.SessionService;
import com.winllc.dsp.store.ConfigStore;
import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.javacrumbs.shedlock.core.LockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * The shared database (DSP_DATABASE_URL, PostgreSQL): sessions, the sign-in lockout, the
 * configuration, the audit chain and jobs behave the same whichever replica a request reaches. A
 * second "replica" is simulated with components built on the same database.
 */
@SharedDatabaseTest
class SharedStoreTest extends ApiTestSupport {
  @DynamicPropertySource
  static void sharedDatabase(DynamicPropertyRegistry registry) {
    SharedDatabaseSupport.register(registry);
  }

  @Autowired ApplicationContext context;
  @Autowired Cluster cluster;
  @Autowired JdbcTemplate jdbc;
  @Autowired EnsProperties ens;
  @Autowired PortalProperties props;
  @Autowired DatabaseProperties database;
  @Autowired SessionService sessions;
  @Autowired AuditLog audit;
  @Autowired JobService jobs;

  @AfterEach
  void restore() {
    ens.getSession().setMaxPerUser(0);
  }

  /** Another replica: the same database, its own id. */
  Cluster otherReplica() {
    return new Cluster(context.getBeanProvider(JdbcTemplate.class), context.getBeanProvider(TransactionTemplate.class),
        context.getBeanProvider(com.winllc.dsp.cluster.SharedDocuments.class), context.getBeanProvider(LockProvider.class));
  }

  /** A browser: the session cookie only (Spring Session, no container session). */
  final class Browser {
    Cookie session;

    MvcResult send(MockHttpServletRequestBuilder req) throws Exception {
      if (session != null) req.cookie(session);
      MvcResult r = mvc.perform(req).andReturn();
      Cookie set = r.getResponse().getCookie("DSP_SESSION");
      if (set != null) session = set.getMaxAge() == 0 ? null : set;
      return r;
    }

    JsonNode me() throws Exception {
      return body(send(get("/api/auth/me"))).get("user");
    }
  }

  Browser signIn(String username) throws Exception {
    Browser b = new Browser();
    MvcResult r = b.send(json(post("/api/auth/login"), Map.of("username", username, "password", "password")));
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(b.session).isNotNull();
    return b;
  }

  long auditEvents(String action, String text) {
    return jdbc.queryForObject("SELECT count(*) FROM dsp_audit_event WHERE line LIKE ? AND line LIKE ?", Long.class,
        "%\"action\":\"" + action + "\"%", "%" + text + "%");
  }

  /**
   * A configuration document written before there were several directories (version 1): the next
   * replica to start gives its definitions and grants the directory "default" and writes version 2
   * back to the database, once.
   */
  @Test
  void theSharedConfigurationOfAnEarlierVersionIsUpgradedOnce() throws Exception {
    String v1 = "{\"version\":1,\"forms\":[],\"definitions\":[{\"id\":\"def-old\",\"name\":\"Old\",\"slug\":\"old\",\"formId\":\"f\","
        + "\"baseDn\":\"dc=example,dc=com\",\"scope\":\"one\",\"mode\":\"readwrite\",\"everyoneCanRead\":false,\"listAttributes\":[\"cn\"],"
        + "\"searchAttributes\":[],\"titleAttribute\":\"cn\",\"createContainers\":[],\"selfMatch\":{\"type\":\"none\"}}],"
        + "\"grants\":[{\"id\":\"g-old\",\"definitionId\":\"def-old\",\"subjectType\":\"user\",\"subject\":\"alice\",\"access\":\"read\"}]}";
    jdbc.update("UPDATE dsp_document SET content = ?, version = version + 1 WHERE name = 'portal-config'", v1);
    com.winllc.dsp.store.ConfigStore started = new com.winllc.dsp.store.ConfigStore(mapper, props, otherReplica(), database);
    assertThat(started.snapshot().definitions.get(0).directory()).isEqualTo("default");
    assertThat(started.snapshot().grants.get(0).directory()).isEqualTo("default");
    String stored = jdbc.queryForObject("SELECT content FROM dsp_document WHERE name = 'portal-config'", String.class);
    JsonNode doc = mapper.readTree(stored);
    assertThat(doc.get("version").asInt()).isEqualTo(2);
    assertThat(doc.get("definitions").get(0).get("directory").asString()).isEqualTo("default");
    assertThat(doc.get("grants").get(0).get("directory").asString()).isEqualTo("default");
    long version = jdbc.queryForObject("SELECT version FROM dsp_document WHERE name = 'portal-config'", Long.class);
    new com.winllc.dsp.store.ConfigStore(mapper, props, otherReplica(), database);
    assertThat(jdbc.queryForObject("SELECT version FROM dsp_document WHERE name = 'portal-config'", Long.class)).isEqualTo(version);
  }

  @Test
  void sessionsLiveInTheDatabase() throws Exception {
    Browser alice = signIn("alice");
    assertThat(alice.me().get("username").asString()).isEqualTo("alice");
    assertThat(alice.session.isHttpOnly()).isTrue();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM spring_session WHERE principal_name IS NOT NULL", Long.class)).isPositive();

    // Signing out removes the session for every replica.
    assertThat(status(alice.send(json(post("/api/auth/logout"), Map.of())))).isEqualTo(200);
    assertThat(alice.me().isNull()).isTrue();
  }

  @Test
  void theSessionLimitEndsTheOldestSessionWhereverItWasCreated() throws Exception {
    ens.getSession().setMaxPerUser(1);
    Browser first = signIn("erin");
    Browser second = signIn("erin");
    assertThat(first.me().isNull()).isTrue();
    assertThat(second.me().get("username").asString()).isEqualTo("erin");
    assertThat(sessions.sessionsOf(new SessionUser("erin", "uid=erin,ou=people," + B, null, null, List.of(), false, null, null))).isEqualTo(1);
    assertThat(auditEvents("auth.session-expired", "\"reason\":\"concurrent\"")).isPositive();
  }

  @Autowired org.springframework.session.jdbc.JdbcIndexedSessionRepository sessionRepository;

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void aUsersSessionsReadBackWithAllTheirAttributes() {
    // Spring Session's lookup by user has no ORDER BY, and it reads a session's attributes only from
    // rows that arrive together. PostgreSQL can return them interleaved (in the order they were
    // written), and a session then came back with part of its attributes: the session limit read
    // the sign-in time from them, and two sign-ins could each end the other's session.
    org.springframework.session.SessionRepository<org.springframework.session.Session> repo =
        (org.springframework.session.SessionRepository) sessionRepository;
    String owner = "attribute-rows-" + java.util.UUID.randomUUID();
    List<org.springframework.session.Session> created = new java.util.ArrayList<>();
    try {
      for (int i = 0; i < 4; i++) {
        org.springframework.session.Session s = repo.createSession();
        s.setAttribute(org.springframework.session.FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME, owner);
        repo.save(s);
        created.add(s);
      }
      // Written in turns, so the sessions' attribute rows are interleaved in the table.
      for (int a = 0; a < 5; a++) {
        for (org.springframework.session.Session s : created) {
          s.setAttribute("attribute" + a, (long) a);
          repo.save(s);
        }
      }
      Map<String, ? extends org.springframework.session.Session> found = sessionRepository.findByPrincipalName(owner);
      assertThat(found).hasSize(4);
      for (org.springframework.session.Session s : found.values()) {
        assertThat(s.getAttributeNames()).as(s.getId()).hasSize(6);
        assertThat((Long) s.getAttribute("attribute4")).isEqualTo(4L);
      }
    } finally {
      for (org.springframework.session.Session s : created) repo.deleteById(s.getId());
    }
  }

  @Test
  void simultaneousSignInsStayWithinTheSessionLimit() throws Exception {
    // SEC-11: each sign-in counted the others before its own session was saved, so two at the
    // same moment saw none and both stayed.
    ens.getSession().setMaxPerUser(1);
    SessionUser hana = new SessionUser("hana", "uid=hana,ou=partners," + B, null, null, List.of(), false, null, null);
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
    try {
      for (int round = 0; round < 10; round++) {
        java.util.concurrent.CyclicBarrier together = new java.util.concurrent.CyclicBarrier(4);
        List<java.util.concurrent.Future<Browser>> browsers = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
          browsers.add(pool.submit(() -> {
            together.await();
            return signIn("hana");
          }));
        }
        // Every sign-in finishes first: a browser asked while a newer sign-in is still running is
        // signed in at that moment, and only that sign-in ends its session.
        List<Browser> done = new java.util.ArrayList<>();
        for (var b : browsers) done.add(b.get());
        int signedIn = 0;
        for (Browser b : done) {
          if (!b.me().isNull()) signedIn++;
        }
        assertThat(sessions.sessionsOf(hana)).as("round %d", round).isEqualTo(1);
        assertThat(signedIn).as("round %d", round).isEqualTo(1);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void idleSessionsAreRecordedAndRemovedByTheCleanupJob() throws Exception {
    Browser frank = signIn("frank");
    long before = auditEvents("auth.session-expired", "uid=frank");
    jdbc.update("UPDATE spring_session SET expiry_time = 0 WHERE principal_name IS NOT NULL");
    assertThat(sessions.removeExpiredSessions()).isPositive();
    assertThat(auditEvents("auth.session-expired", "uid=frank")).isEqualTo(before + 1);
    assertThat(frank.me().isNull()).isTrue();
    // Run again: nothing left to record.
    assertThat(sessions.removeExpiredSessions()).isZero();
  }

  @Test
  void theLockoutHoldsOnEveryReplica() throws Exception {
    int max = props.getLogin().getMaxFailures();
    for (int i = 0; i < max; i++) {
      MvcResult r = mvc.perform(json(post("/api/auth/login"), Map.of("username", "grace", "password", "wrong"))).andReturn();
      assertThat(status(r)).isEqualTo(401);
    }
    assertThat(status(mvc.perform(json(post("/api/auth/login"), Map.of("username", "grace", "password", "password"))).andReturn())).isEqualTo(429);
    LoginThrottle elsewhere = new LoginThrottle(otherReplica());
    // Counted per client, directory and username (AuthService): grace signed in to the default directory.
    String key = "127.0.0.1|default|grace";
    assertThat(elsewhere.recordFailure(key, props.getLogin().getLockoutWindow().toMillis())).as("the count another replica sees: past the limit").isGreaterThan(max);
    elsewhere.undo(key);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_login_failure WHERE throttle_key LIKE '%grace%'", Long.class))
        .as("only hashes are stored").isZero();
    jdbc.update("DELETE FROM dsp_login_failure");
  }

  @Test
  void concurrentAttemptsCannotTryMorePasswordsThanTheLimit() throws Exception {
    int max = props.getLogin().getMaxFailures();
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(12);
    try {
      List<java.util.concurrent.Future<Integer>> results = new java.util.ArrayList<>();
      for (int i = 0; i < 30; i++) {
        results.add(pool.submit(() -> status(mvc.perform(json(post("/api/auth/login"), Map.of("username", "heidi", "password", "wrong"))).andReturn())));
      }
      int tried = 0;
      for (var f : results) {
        int st = f.get();
        assertThat(st).isIn(401, 429);
        if (st == 401) tried++;
      }
      assertThat(tried).isEqualTo(max);
    } finally {
      pool.shutdownNow();
      jdbc.update("DELETE FROM dsp_login_failure");
    }
  }

  @Autowired com.winllc.dsp.integration.IntegrationProperties integration;
  @Autowired com.winllc.dsp.webhooks.Webhooks webhooks;
  @Autowired com.winllc.dsp.webhooks.WebhookService webhookService;

  @Test
  void apiTokensAndWebhookDeliveriesLiveInTheDatabase() throws Exception {
    Browser admin = signIn("admin");
    MvcResult created = admin.send(json(post("/api/admin/api-tokens"), Map.of("name", "db", "scopes", List.of("entries:read"))));
    assertThat(status(created)).isEqualTo(201);
    String id = body(created).get("token").get("id").asString();
    String secret = body(created).get("secret").asString();
    assertThat(jdbc.queryForObject("SELECT content FROM dsp_document WHERE name = 'api-tokens'", String.class)).contains(id).doesNotContain(secret);
    assertThat(status(mvc.perform(get("/api/v1/directories").header("Authorization", "Bearer " + secret)).andReturn())).isEqualTo(200);
    // Revoked on another replica: refused here at once (no session, nothing cached about the token itself).
    new com.winllc.dsp.integration.ApiTokens(props, mapper, otherReplica()).revoke(id, "admin");
    assertThat(status(mvc.perform(get("/api/v1/directories").header("Authorization", "Bearer " + secret)).andReturn())).isEqualTo(401);

    // The outbox: each due delivery is claimed by one replica only.
    integration.getWebhooks().setEnabled(false);
    try {
      var hook = webhooks.create("db", "https://hooks.example/x", List.of("entry.changed"), List.of(), true, "admin");
      assertThat(jdbc.queryForObject("SELECT content FROM dsp_document WHERE name = 'webhooks'", String.class)).contains(hook.webhook().id());
      String delivery = webhookService.ping(webhooks.get(hook.webhook().id()), "admin");
      assertThat(jdbc.queryForObject("SELECT status FROM dsp_webhook_delivery WHERE id = ?", String.class, delivery)).isEqualTo("pending");
      var replicaB = new com.winllc.dsp.webhooks.JdbcDeliveries(otherReplica());
      var claimed = replicaB.claim(java.time.Instant.now(), 10, Duration.ofMinutes(2));
      assertThat(claimed).extracting(d -> d.id()).contains(delivery);
      assertThat(webhookService.deliveries().claim(java.time.Instant.now(), 10, Duration.ofMinutes(2))).extracting(d -> d.id()).doesNotContain(delivery);
      // Queued again after a failure part-way (deliveries kept in memory meanwhile): not doubled.
      var again = webhookService.deliveries().recent(hook.webhook().id(), 10).stream().filter(d -> d.id().equals(delivery)).toList();
      assertThat(again).hasSize(1);
      replicaB.enqueue(again);
      assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_webhook_delivery WHERE id = ?", Integer.class, delivery)).isEqualTo(1);
      webhooks.delete(hook.webhook().id());
      webhookService.deliveries().cancel(hook.webhook().id(), "test over");
    } finally {
      integration.getWebhooks().setEnabled(true);
    }
  }

  /** Puts the service's guard and sender back as configured (a test points them at local receivers). */
  private void restoreWebhookSending() throws Exception {
    var w = integration.getWebhooks();
    webhookService.use(new com.winllc.dsp.webhooks.UrlGuard(w.allowedHostList(), java.net.InetAddress::getAllByName),
        new com.winllc.dsp.webhooks.WebhookSender(javax.net.ssl.SSLContext.getDefault(), w.getConnectTimeout(), w.getReadTimeout(),
            w.getSendTimeout()));
  }

  @Test
  void failedTokensAreCountedAcrossReplicas() throws Exception {
    int before = integration.getApi().getFailedTokenLimitPerMinute();
    integration.getApi().setFailedTokenLimitPerMinute(3);
    try {
      for (int i = 0; i < 3; i++) {
        assertThat(status(mvc.perform(get("/api/v1/directories").header("Authorization", "Bearer dspat_wrong")
            .with(r -> { r.setRemoteAddr("192.0.2.23"); return r; })).andReturn())).isEqualTo(401);
      }
      assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_rate_limit WHERE bucket = 'bad-token:192.0.2.23'", Integer.class)).isEqualTo(1);
      // Another replica sees the address's attempts used up; this one refuses the next.
      var replicaB = new com.winllc.dsp.integration.ApiRateLimiter(otherReplica());
      assertThat(replicaB.acquireShared("bad-token:192.0.2.23", 3)).isPositive();
      MvcResult r = mvc.perform(get("/api/v1/directories").header("Authorization", "Bearer dspat_wrong")
          .with(q -> { q.setRemoteAddr("192.0.2.23"); return q; })).andReturn();
      assertThat(status(r)).isEqualTo(429);
      assertThat(r.getResponse().getHeader("Retry-After")).isNotBlank();
      // Another address is not affected.
      assertThat(replicaB.acquireShared("bad-token:192.0.2.24", 3)).isZero();
    } finally {
      integration.getApi().setFailedTokenLimitPerMinute(before);
      jdbc.update("DELETE FROM dsp_rate_limit");
    }
  }

  @Test
  void theDeliveryTableSkipsWebhooksWhenClaimingAndHoldsAWebhookAsAWhole() {
    webhookService.pauseBackground(true);
    try {
      WebhookRuns.claimSkipsAndAHoldKeepsAWebhookBack(new com.winllc.dsp.webhooks.JdbcDeliveries(otherReplica()));
    } finally {
      webhookService.pauseBackground(false);
    }
  }

  @Test
  void aCancelledBacklogDoesNotWaitForTheDeliveryThreadWithTheSharedOutbox() throws Exception {
    try {
      WebhookRuns.aCancelledBacklogDoesNotWaitForTheDeliveryThread(webhookService, webhooks);
    } finally {
      restoreWebhookSending();
    }
  }

  @Test
  void theHoldCountsFromTheEndOfTheAttemptWithTheSharedOutbox() throws Exception {
    try {
      WebhookRuns.theHoldCountsFromTheEndOfTheAttempt(webhookService, webhooks);
    } finally {
      restoreWebhookSending();
    }
  }

  /**
   * Review of Batch P2-E: a delivery one replica is claiming this moment is passed over by
   * another at once (SKIP LOCKED), not waited for, and is not claimed a second time once the
   * first claim is stored.
   */
  @Test
  void aDeliveryBeingClaimedIsPassedOverByAnotherReplicaAtOnce() throws Exception {
    webhookService.pauseBackground(true);
    var replicaA = new com.winllc.dsp.webhooks.JdbcDeliveries(otherReplica());
    var replicaB = new com.winllc.dsp.webhooks.JdbcDeliveries(otherReplica());
    String hook = java.util.UUID.randomUUID().toString();
    List<com.winllc.dsp.webhooks.Deliveries.Delivery> five = WebhookRuns.due(hook, 5, Duration.ofMinutes(1));
    List<String> ids = five.stream().map(com.winllc.dsp.webhooks.Deliveries.Delivery::id).toList();
    assertThat(replicaA.enqueue(five)).isEqualTo(5);
    var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
    try {
      TransactionTemplate tx = context.getBean(TransactionTemplate.class);
      List<com.winllc.dsp.webhooks.Deliveries.Delivery> other = tx.execute(status -> {
        assertThat(replicaA.claim(java.time.Instant.now(), 50, Duration.ofMinutes(2))).extracting(d -> d.id()).containsAll(ids);
        // Not stored yet: the rows are locked. The other replica's claim (its own connection) answers at once, without them.
        try {
          return pool.submit(() -> replicaB.claim(java.time.Instant.now(), 50, Duration.ofMinutes(2))).get(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
          throw new IllegalStateException("the other replica's claim waited for the one in progress", e);
        }
      });
      assertThat(other).extracting(d -> d.id()).doesNotContainAnyElementsOf(ids);
      // Stored: leased, and still claimed by nobody else.
      assertThat(replicaB.claim(java.time.Instant.now(), 50, Duration.ofMinutes(2))).extracting(d -> d.id()).doesNotContainAnyElementsOf(ids);
      assertThat(jdbc.queryForObject("SELECT max(attempts) FROM dsp_webhook_delivery WHERE webhook_id = ?", Integer.class, hook)).isEqualTo(1);
    } finally {
      pool.shutdownNow();
      replicaA.cancel(hook, "test over");
      webhookService.pauseBackground(false);
    }
  }

  /**
   * Review of Batch P2-E: the pass that fails deliveries for their age leaves one alone that
   * another replica has claimed and is sending (a lease is no row lock). It was failed and audited
   * as not delivered, and the receiver's 2xx was dropped when it came. One that failed and waits
   * for a retry hours ahead is nobody's at the moment: it is expired like the rest.
   */
  @Test
  void expiryPassesOverADeliveryAnotherReplicaIsSending() {
    webhookService.pauseBackground(true);
    var replicaA = new com.winllc.dsp.webhooks.JdbcDeliveries(otherReplica());
    var replicaB = new com.winllc.dsp.webhooks.JdbcDeliveries(otherReplica());
    String hook = java.util.UUID.randomUUID().toString();
    Duration lease = Duration.ofSeconds(70);
    java.time.Instant tooOld = java.time.Instant.now().minus(Duration.ofHours(72));
    try {
      assertThat(replicaA.enqueue(WebhookRuns.due(hook, 3, Duration.ofHours(90)))).isEqualTo(3);
      var sending = replicaA.claim(java.time.Instant.now(), 1, lease).get(0);
      assertThat(sending.webhookId()).isEqualTo(hook);
      assertThat(replicaB.expire(tooOld, "too old (test)", 100, lease.multipliedBy(2)).get(hook)).as("the two nobody is sending").isEqualTo(2);
      assertThat(jdbc.queryForObject("SELECT status FROM dsp_webhook_delivery WHERE id = ?", String.class, sending.id())).isEqualTo("pending");
      // The receiver answers 204: stored as delivered, not dropped.
      replicaA.record(outcome(sending, java.time.Instant.now(), 204, null, com.winllc.dsp.webhooks.Deliveries.DELIVERED, sending.nextAttemptAt()));
      assertThat(jdbc.queryForObject("SELECT status FROM dsp_webhook_delivery WHERE id = ?", String.class, sending.id())).isEqualTo("delivered");

      // Answered with an error, next tried in six hours: not in flight, expired by the pass.
      assertThat(replicaA.enqueue(WebhookRuns.due(hook, 1, Duration.ofHours(90)))).isEqualTo(1);
      var failing = replicaA.claim(java.time.Instant.now(), 1, lease).get(0);
      assertThat(failing.webhookId()).isEqualTo(hook);
      java.time.Instant at = java.time.Instant.now();
      replicaA.record(outcome(failing, at, 500, "HTTP 500", com.winllc.dsp.webhooks.Deliveries.PENDING, at.plus(Duration.ofHours(6))));
      assertThat(replicaB.expire(tooOld, "too old (test)", 100, lease.multipliedBy(2)).get(hook)).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT status FROM dsp_webhook_delivery WHERE id = ?", String.class, failing.id())).isEqualTo("failed");
    } finally {
      replicaA.cancel(hook, "test over");
      webhookService.pauseBackground(false);
    }
  }

  /** A claimed delivery with the outcome of its attempt, as the delivery run records it. */
  private static com.winllc.dsp.webhooks.Deliveries.Delivery outcome(com.winllc.dsp.webhooks.Deliveries.Delivery d, java.time.Instant at, Integer code,
      String error, String status, java.time.Instant next) {
    return new com.winllc.dsp.webhooks.Deliveries.Delivery(d.id(), d.webhookId(), d.eventId(), d.eventType(), d.payload(), status, d.attempts(), next,
        d.createdAt(), at, code, error, com.winllc.dsp.webhooks.Deliveries.DELIVERED.equals(status) ? at : null);
  }

  @Test
  void aDeadReceiverIsBackedOffAsAWholeWithTheSharedOutbox() throws Exception {
    try {
      WebhookRuns.aDeadReceiverIsBackedOffAsAWhole(webhookService, webhooks, integration);
    } finally {
      restoreWebhookSending();
    }
  }

  /**
   * P2-CLU-01: 50,000 deliveries wait for a receiver that gives no answer. An attempt used to
   * rewrite every one of them (and their index entries) to move them to a later time, and the
   * claim read them all to find what was due. Now an attempt changes one delivery and one hold,
   * and the claim reads a handful of rows however many wait.
   */
  @Test
  void aLargeBacklogForADeadReceiverIsLeftAloneWithTheSharedOutbox() throws Exception {
    try {
      WebhookRuns.aLargeBacklogForADeadReceiverIsLeftAlone(webhookService, webhooks, 50_000, dead -> {
        // No delivery was moved, and one was tried.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_webhook_delivery WHERE webhook_id = ? AND next_attempt_at > now()", Long.class,
            dead)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_webhook_delivery WHERE webhook_id = ? AND attempts > 0", Long.class, dead))
            .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_webhook_hold WHERE webhook_id = ? AND until > now()", Long.class, dead))
            .isEqualTo(1);

        // The claim's plan, as the next run executes it (rolled back): no node of it handles more
        // than a few rows, whatever waits, and it finds each webhook's first deliveries by the index.
        jdbc.execute("ANALYZE dsp_webhook_delivery");
        List<String> plan = context.getBean(TransactionTemplate.class).execute(tx -> {
          tx.setRollbackOnly();
          return jdbc.queryForList("EXPLAIN (ANALYZE) " + com.winllc.dsp.webhooks.JdbcDeliveries.claimSql(0), String.class, 0L, 200, 0L, 60_000L,
              0L, 200);
        });
        String text = String.join("\n", plan);
        assertThat(text).contains("dsp_webhook_delivery_claim");
        long most = 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("actual time=[0-9.]+ rows=(\\d+) loops=(\\d+)").matcher(text);
        while (m.find()) most = Math.max(most, Long.parseLong(m.group(1)) * Long.parseLong(m.group(2)));
        java.util.regex.Matcher removed = java.util.regex.Pattern.compile("Rows Removed by Filter: (\\d+)").matcher(text);
        while (removed.find()) most = Math.max(most, Long.parseLong(removed.group(1)));
        System.out.println("The claim with 50,000 deliveries waiting for a held webhook: the largest node handles " + most + " rows");
        assertThat(most).as(text).isLessThan(500);
      });
    } finally {
      restoreWebhookSending();
    }
  }

  /** P2-CLU-01 / P2-CLU-02: what waited longer than WEBHOOK_MAX_AGE is failed, and that is audited once per webhook. */
  @Test
  void deliveriesThatWaitedTooLongAreFailedAndAuditedWithTheSharedOutbox() throws Exception {
    WebhookRuns.Tls tls = WebhookRuns.localhostTls();
    webhookService.pauseBackground(true);
    try (WebhookRuns.Receiver live = new WebhookRuns.Receiver(tls.server(), Duration.ZERO)) {
      WebhookRuns.sendLocally(webhookService, tls, Duration.ofSeconds(5));
      String id = WebhookRuns.deliveriesThatWaitedTooLongAreFailed(webhookService, webhooks, live);
      try {
        String mine = "%\"action\":\"webhook.delivery-expired\"%" + id + "%";
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_audit_event WHERE line LIKE ?", Long.class, mine)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT line FROM dsp_audit_event WHERE line LIKE ?", String.class, mine)).contains("\"expired\":3");
        // Nothing left to expire: no second event.
        webhookService.use(webhookService.deliveries());
        webhookService.dispatch();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_audit_event WHERE line LIKE ?", Long.class, mine)).isEqualTo(1);
      } finally {
        WebhookRuns.remove(webhookService, webhooks, id);
      }
    } finally {
      webhookService.pauseBackground(false);
      restoreWebhookSending();
    }
  }

  @Test
  void aWebhookGetsAtMostTenAttemptsARunWithTheSharedOutbox() throws Exception {
    try {
      WebhookRuns.aWebhookGetsAtMostTenAttemptsARun(webhookService, webhooks);
    } finally {
      restoreWebhookSending();
    }
  }

  @Test
  void configurationChangesReachEveryReplicaWithoutLosingAny() {
    ConfigStore other = new ConfigStore(mapper, props, otherReplica(), database);
    int forms = store.snapshot().forms.size();
    other.update(d -> d.forms.remove(0));
    assertThat(store.snapshot().forms).hasSize(forms - 1);
    // A change made here starts from the other replica's version, not this one's copy.
    store.update(d -> {
      d.grants.clear();
      return null;
    });
    assertThat(other.snapshot().forms).hasSize(forms - 1);
    assertThat(other.snapshot().grants).isEmpty();
  }

  @Test
  void replicasAppendToOneVerifiableAuditChain() throws Exception {
    JdbcAuditStore other = new JdbcAuditStore(otherReplica(), Files.createTempDirectory("dsp-replica"));
    for (int i = 0; i < 5; i++) {
      signIn("alice");
      other.append(new AuditEvent(java.util.UUID.randomUUID().toString(), 0, java.time.Instant.now().toString(), "directory-portal", "test", "replica-b", null,
          "system", "system.test", "success", AuditEvent.INFO, null, null, null, null, Map.of(), null, null, null, null), null);
    }
    AuditStore.Verification v = audit.store().verify();
    assertThat(v.intact()).as(v.problem()).isTrue();
    assertThat(audit.store().headSeq()).isEqualTo(other.headSeq());
    assertThat(audit.store().readAfter(audit.store().headSeq() - 3, 10)).hasSize(3);
  }

  @Test
  void jobsShowAndCancelFromAnotherReplica() throws Exception {
    SessionUser alice = new SessionUser("alice", ALICE, "Alice", null, List.of(), false, "password", null);
    JobService other = new JobService(props, otherReplica(), mapper);
    try {
      CountDownLatch release = new CountDownLatch(1);
      Job running = jobs.submit(alice, new JobService.Spec("metrics", "Slow", new Job.Target("test", "k1"), "/metrics", "k1",
          JobService.Pool.METRICS, Duration.ZERO), () -> {
            try {
              while (!release.await(20, TimeUnit.MILLISECONDS)) JobContext.current().checkCancelled();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return "done";
          });
      assertThat(other.list(alice)).extracting(Job.View::id).contains(running.id());
      other.cancel(alice, running.id());
      // The replica running it picks the request up on its next sync.
      invokeSync(jobs);
      jobs.await(running, Duration.ofSeconds(5));
      invokeSync(jobs);
      assertThat(other.get(alice, running.id()).view().status()).isEqualTo("cancelled");

      Job done = jobs.submit(alice, new JobService.Spec("metrics", "Quick", new Job.Target("test", "k2"), "/metrics", "k2",
          JobService.Pool.METRICS, Duration.ZERO), () -> Map.of("total", 8));
      jobs.await(done, Duration.ofSeconds(5));
      invokeSync(jobs);
      // A status read does not load the (possibly large) result from the database; the result read does.
      Job seen = other.get(alice, done.id());
      assertThat(seen.view().status()).isEqualTo("succeeded");
      assertThat(seen.result()).isNull();
      Job withResult = other.getWithResult(alice, done.id());
      assertThat(((JsonNode) withResult.result()).get("total").asInt()).isEqualTo(8);
      // Marked seen through the other replica: the replica that ran it shows it as seen too
      // (P2-JOB-10: its own copy went on saying "new").
      assertThat(jobs.list(alice)).filteredOn(v -> v.id().equals(done.id())).extracting(Job.View::seen).containsExactly(false);
      other.markSeen(alice, List.of(done.id()));
      assertThat(other.list(alice)).filteredOn(v -> v.id().equals(done.id())).extracting(Job.View::seen).containsExactly(true);
      assertThat(jobs.list(alice)).filteredOn(v -> v.id().equals(done.id())).extracting(Job.View::seen).containsExactly(true);
      other.dismiss(alice, done.id());
      assertThat(jobs.list(alice)).extracting(Job.View::id).doesNotContain(done.id());
    } finally {
      other.destroy();
    }
  }

  /**
   * A write of the shared jobs table that waits (a row locked by another replica, a slow database)
   * holds up no status read and no new job: before, the service's lock was held around it (JOB-01).
   */
  @Test
  void aSlowWriteOfTheSharedJobsTableHoldsUpNoStatusRead() throws Exception {
    SessionUser erin = new SessionUser("erin", "uid=erin,ou=people," + B, "Erin", null, List.of(), false, "password", null);
    JobService other = new JobService(props, otherReplica(), mapper);
    CountDownLatch finish = new CountDownLatch(1);
    try {
      Job slow = other.submit(erin, new JobService.Spec("analysis", "Slow", new Job.Target("analysis-draft", null), "/r/{job}", null,
          JobService.Pool.ANALYSIS, null), () -> {
            try {
              finish.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return Map.of("total", 1);
          });
      long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      while (jdbc.queryForObject("SELECT count(*) FROM dsp_job WHERE id = ?", Long.class, slow.id()) == 0 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      try (java.sql.Connection lock = context.getBean(javax.sql.DataSource.class).getConnection()) {
        lock.setAutoCommit(false);
        try (var st = lock.prepareStatement("SELECT 1 FROM dsp_job WHERE id = ? FOR UPDATE")) {
          st.setString(1, slow.id());
          st.executeQuery().close();
        }
        // The job ends: writing its end waits for the row.
        finish.countDown();
        deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%INSERT INTO dsp_job%'",
            Long.class) == 0 && System.nanoTime() < deadline) {
          Thread.sleep(20);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%INSERT INTO dsp_job%'",
            Long.class)).as("the write is waiting").isEqualTo(1);

        Duration quick = Duration.ofSeconds(1);
        assertThat(org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(quick, () -> other.list(erin)))
            .extracting(Job.View::id).contains(slow.id());
        assertThat(org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(quick, () -> other.get(erin, slow.id())).id()).isEqualTo(slow.id());
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(quick, () -> other.forTarget(erin, "analysis-draft", null));
        Job next = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(quick, () -> other.submit(erin, new JobService.Spec("analysis",
            "Next", new Job.Target("analysis-draft", null), "/r/{job}", null, JobService.Pool.ANALYSIS, null), () -> Map.of("total", 2)));
        lock.commit();
        other.await(next, Duration.ofSeconds(10));
      }
      other.await(slow, Duration.ofSeconds(10));
      assertThat(jdbc.queryForObject("SELECT status FROM dsp_job WHERE id = ?", String.class, slow.id())).isEqualTo("SUCCEEDED");
    } finally {
      finish.countDown();
      other.destroy();
    }
  }

  /**
   * P2-JOB-09: joining a job already running removed the shared copies of replaced runs while
   * holding the service's lock: a DELETE that waits (a locked row, a slow database) held up every
   * job request on the replica.
   */
  @Test
  void joiningARunningJobRemovesNoSharedCopyUnderTheLock() throws Exception {
    SessionUser frank = new SessionUser("frank", "uid=frank,ou=people," + B, "Frank", null, List.of(), false, "password", null);
    JobService other = new JobService(props, otherReplica(), mapper);
    CountDownLatch finish = new CountDownLatch(1);
    java.util.concurrent.ExecutorService joiner = java.util.concurrent.Executors.newSingleThreadExecutor();
    try {
      JobService.Spec keyed = new JobService.Spec("metrics", "Long", new Job.Target("test", "long"), "/metrics", "long", JobService.Pool.METRICS,
          Duration.ZERO);
      Job running = other.submit(frank, keyed, () -> {
        try {
          finish.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return "done";
      });
      // Two unsaved analysis runs: the second, once it succeeded, replaces the first.
      JobService.Spec draft = new JobService.Spec("analysis", "Draft", new Job.Target("analysis-draft", null), "/r/{job}", null,
          JobService.Pool.ANALYSIS, null).latest();
      Job first = other.submit(frank, draft, () -> Map.of("total", 1));
      other.await(first, Duration.ofSeconds(10));
      Job second = other.submit(frank, draft, () -> Map.of("total", 2));
      other.await(second, Duration.ofSeconds(10));
      long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      while (jdbc.queryForObject("SELECT count(*) FROM dsp_job WHERE id IN (?, ?) AND status = 'SUCCEEDED'", Long.class, first.id(), second.id()) < 2
          && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      try (java.sql.Connection lock = context.getBean(javax.sql.DataSource.class).getConnection()) {
        lock.setAutoCommit(false);
        try (var st = lock.prepareStatement("SELECT 1 FROM dsp_job WHERE id = ? FOR UPDATE")) {
          st.setString(1, first.id());
          st.executeQuery().close();
        }
        // The same request again joins the running job; removing the replaced run's shared copy waits for the row.
        java.util.concurrent.Future<Job> joined = joiner.submit(() -> other.submit(frank, keyed, () -> "again"));
        String waiting = "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%DELETE FROM dsp_job%'";
        deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (jdbc.queryForObject(waiting, Long.class) == 0 && System.nanoTime() < deadline) Thread.sleep(20);
        assertThat(jdbc.queryForObject(waiting, Long.class)).as("the delete is waiting").isEqualTo(1);

        // Before: these waited behind it, for as long as the database took.
        Duration quick = Duration.ofSeconds(1);
        assertThat(org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(quick, () -> other.list(frank)))
            .extracting(Job.View::id).contains(running.id(), second.id());
        Job next = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(quick, () -> other.submit(frank, new JobService.Spec("metrics",
            "Next", new Job.Target("test", "next"), "/metrics", "next", JobService.Pool.METRICS, Duration.ZERO), () -> "ok"));
        lock.commit();
        assertThat(joined.get(10, TimeUnit.SECONDS).id()).isEqualTo(running.id());
        other.await(next, Duration.ofSeconds(10));
      }
      assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_job WHERE id = ?", Long.class, first.id())).isZero();
    } finally {
      finish.countDown();
      joiner.shutdownNow();
      other.destroy();
    }
  }

  /** P2-JOB-07: deleting what a job is about stops its runs on the other replicas too. */
  @Test
  void aTargetsRunsAreCancelledOnTheReplicaThatRunsThem() throws Exception {
    SessionUser gina = new SessionUser("gina", "uid=gina,ou=people," + B, "Gina", null, List.of(), true, "password", null);
    JobService other = new JobService(props, otherReplica(), mapper);
    CountDownLatch release = new CountDownLatch(1);
    try {
      java.util.function.Supplier<Object> work = () -> {
        try {
          while (!release.await(20, TimeUnit.MILLISECONDS)) JobContext.current().checkCancelled();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return "done";
      };
      Job run = jobs.submit(gina, new JobService.Spec("analysis", "Quality", new Job.Target("analysis", "an-deleted"), "/admin/analysis/an-deleted",
          "analysis:an-deleted", JobService.Pool.ANALYSIS, null), work);
      Job unrelated = jobs.submit(gina, new JobService.Spec("analysis", "Other", new Job.Target("analysis", "an-other"), "/admin/analysis/an-other",
          "analysis:an-other", JobService.Pool.ANALYSIS, null), work);

      other.cancelTarget("analysis", "an-deleted");
      // The replica running it picks the request up on its next sync.
      invokeSync(jobs);
      jobs.await(run, Duration.ofSeconds(5));
      assertThat(run.status()).isEqualTo(Job.Status.CANCELLED);
      assertThat(unrelated.status().finished()).isFalse();

      // On the replica that runs it, at once.
      jobs.cancelTarget("analysis", "an-other");
      jobs.await(unrelated, Duration.ofSeconds(5));
      assertThat(unrelated.status()).isEqualTo(Job.Status.CANCELLED);
      jobs.dismiss(gina, run.id());
      jobs.dismiss(gina, unrelated.id());
    } finally {
      release.countDown();
      other.destroy();
    }
  }

  @Test
  void jobsOfAStoppedReplicaFailAndNoLongerCount() throws Exception {
    // Not "alice": the other job tests in this context use her.
    SessionUser dave = new SessionUser("dave", "uid=dave,ou=people," + B, "Dave", null, List.of(), false, "password", null);
    // A replica that stopped left its jobs running: no heartbeat for a minute.
    for (int i = 0; i < 6; i++) orphan(dave, "job-gone-" + i, "1 minute");
    // One that is still alive (fresh heartbeat).
    orphan(dave, "job-alive", "0 seconds");
    // Unfinished rows of a stopped replica don't count against the limit (5): this is not a 429.
    Job quick = jobs.submit(dave, new JobService.Spec("metrics", "Quick", null, "/metrics", null, JobService.Pool.METRICS, Duration.ZERO),
        () -> "ok");
    jobs.await(quick, Duration.ofSeconds(5));

    // A stopped replica's job can be dismissed at once.
    jobs.dismiss(dave, "job-gone-5");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_job WHERE id = 'job-gone-5'", Long.class)).isZero();

    // The next sync (on any replica) marks them failed, in the status column and the view.
    invokeSync(jobs);
    assertThat(jdbc.queryForList("SELECT status FROM dsp_job WHERE id LIKE 'job-gone-%'", String.class)).hasSize(5).containsOnly("FAILED");
    Job.View failed = jobs.get(dave, "job-gone-0").view();
    assertThat(failed.status()).isEqualTo("failed");
    assertThat(failed.error()).contains("stopped");
    assertThat(failed.finishedAt()).isNotNull();
    assertThat(jobs.list(dave)).filteredOn(v -> v.id().startsWith("job-gone-")).extracting(Job.View::status).containsOnly("failed");
    assertThat(jdbc.queryForObject("SELECT status FROM dsp_job WHERE id = 'job-alive'", String.class)).isEqualTo("RUNNING");
    jobs.dismiss(dave, "job-gone-0");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_job WHERE id = 'job-gone-0'", Long.class)).isZero();
    jdbc.update("DELETE FROM dsp_job WHERE owner = ?", dave.key());
  }

  @Test
  void theJobQueriesEveryReplicaRunsEveryTwoSecondsUseAnIndex() {
    // DB-02: each of these (as JobMirror writes them) read the whole job table, results included,
    // every 2 s on every replica. Seq scans are switched off so that a missing or unusable index
    // shows on a table this small.
    List<String> queries = List.of(
        "UPDATE dsp_job SET updated_at = now() WHERE replica = 'r' AND status IN ('QUEUED', 'RUNNING')",
        "SELECT id FROM dsp_job WHERE replica = 'r' AND cancel_requested AND status IN ('QUEUED', 'RUNNING')",
        "SELECT id, view_json FROM dsp_job WHERE status IN ('QUEUED', 'RUNNING') AND updated_at < now() - 60000 * interval '1 millisecond'",
        "DELETE FROM dsp_job WHERE finished_at IS NOT NULL AND finished_at < now() - interval '1 day'");
    context.getBean(TransactionTemplate.class).executeWithoutResult(status -> {
      jdbc.execute("SET LOCAL enable_seqscan = off");
      for (String q : queries) {
        String plan = String.join("\n", jdbc.queryForList("EXPLAIN " + q, String.class));
        assertThat(plan).as(q).containsPattern("(Index (Only )?Scan using|Bitmap Index Scan on) dsp_job_(unfinished|finished)").doesNotContain("Seq Scan");
      }
      status.setRollbackOnly();
    });
  }

  /**
   * A user's job limit (5) holds across replicas (JOB-08). Before, each replica compared the larger
   * of its own count and the table's with the limit: its own foreground jobs and the other
   * replica's background jobs were not added up, and replicas starting jobs at the same moment
   * each counted before any had written its row.
   */
  @Test
  void aUsersJobLimitHoldsAcrossReplicas() throws Exception {
    SessionUser gina = new SessionUser("gina", "uid=gina,ou=people," + B, "Gina", null, List.of(), false, "password", null);
    JobService other = new JobService(props, otherReplica(), mapper);
    CountDownLatch release = new CountDownLatch(1);
    java.util.function.Supplier<Object> blocked = () -> {
      try {
        while (!release.await(20, TimeUnit.MILLISECONDS)) JobContext.current().checkCancelled();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return "done";
    };
    java.util.function.Function<String, JobService.Spec> spec = title ->
        new JobService.Spec("metrics", title, null, "/metrics", null, JobService.Pool.METRICS, Duration.ZERO);
    CountDownLatch foregroundRunning = new CountDownLatch(2);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      // 2 jobs waited on in the foreground here (not in the table: they're written once they
      // move to the background), 3 in the background there.
      for (int i = 0; i < 2; i++) {
        String title = "Foreground " + i;
        pool.submit(() -> jobs.runOrWait(gina, spec.apply(title), () -> {
          foregroundRunning.countDown();
          return blocked.get();
        }, Duration.ofSeconds(30), false));
      }
      Job b1 = other.submit(gina, spec.apply("Background 1"), blocked);
      Job b2 = other.submit(gina, spec.apply("Background 2"), blocked);
      Job b3 = other.submit(gina, spec.apply("Background 3"), blocked);
      assertThat(foregroundRunning.await(5, TimeUnit.SECONDS)).isTrue();
      // 2 + 3 = 5: the next one here is refused. Before, the larger count (3) was compared with the limit.
      try {
        jobs.submit(gina, spec.apply("Sixth"), blocked);
        org.assertj.core.api.Assertions.fail("A sixth job was started");
      } catch (com.winllc.dsp.web.ApiException e) {
        assertThat(e.status()).isEqualTo(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS);
        assertThat(e.getMessage()).contains("already have 5");
      }
      release.countDown();
      for (Job b : List.of(b1, b2, b3)) other.await(b, Duration.ofSeconds(5));
    } finally {
      release.countDown();
      pool.shutdown();
      pool.awaitTermination(10, TimeUnit.SECONDS);
    }

    // 10 background starts at the same moment, 5 on each replica: at most 5 run.
    CountDownLatch go = new CountDownLatch(1);
    CountDownLatch hold = new CountDownLatch(1);
    java.util.function.Supplier<Object> held = () -> {
      try {
        while (!hold.await(20, TimeUnit.MILLISECONDS)) JobContext.current().checkCancelled();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return "done";
    };
    var starts = java.util.concurrent.Executors.newFixedThreadPool(10);
    try {
      List<java.util.concurrent.Future<Job>> started = new java.util.ArrayList<>();
      for (int i = 0; i < 10; i++) {
        JobService replica = i % 2 == 0 ? jobs : other;
        String title = "Race " + i;
        started.add(starts.submit(() -> {
          go.await();
          return replica.submit(gina, spec.apply(title), held);
        }));
      }
      go.countDown();
      List<Job> admitted = new java.util.ArrayList<>();
      int refused = 0;
      for (var f : started) {
        try {
          admitted.add(f.get(10, TimeUnit.SECONDS));
        } catch (java.util.concurrent.ExecutionException e) {
          assertThat(e.getCause()).isInstanceOf(com.winllc.dsp.web.ApiException.class);
          refused++;
        }
      }
      assertThat(admitted.size() + refused).isEqualTo(10);
      assertThat(admitted).hasSizeBetween(1, 5);
      // A refused job leaves no row behind.
      assertThat(jdbc.queryForList("SELECT id FROM dsp_job WHERE owner = ? AND status IN ('QUEUED', 'RUNNING')", String.class, gina.key()))
          .containsExactlyInAnyOrderElementsOf(admitted.stream().map(Job::id).toList());
      hold.countDown();
      for (Job j : admitted) jobs.await(j, Duration.ofSeconds(5));
    } finally {
      hold.countDown();
      starts.shutdown();
      starts.awaitTermination(10, TimeUnit.SECONDS);
      other.destroy();
      jdbc.update("DELETE FROM dsp_job WHERE owner = ?", gina.key());
    }
  }

  /** A running job of another replica whose last heartbeat was {@code ago} ago. */
  private void orphan(SessionUser owner, String id, String ago) {
    String created = java.time.Instant.now().minusSeconds(120).toString();
    Job.View view = new Job.View(id, "metrics", "Orphan", "running", null, "/metrics", 10, null, "Reading", created, created, null, null, false);
    jdbc.update("""
        INSERT INTO dsp_job (id, owner, replica, view_json, status, background, created_at, updated_at)
        VALUES (?, ?, 'stopped-replica', ?, 'RUNNING', true, now() - interval '2 minutes', now() - CAST(? AS interval))""",
        id, owner.key(), mapper.writeValueAsString(view), ago);
  }

  private static void invokeSync(JobService service) throws Exception {
    var m = JobService.class.getDeclaredMethod("syncShared");
    m.setAccessible(true);
    m.invoke(service);
  }
}
