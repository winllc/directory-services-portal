package com.winllc.dsp.webhooks;

import com.winllc.dsp.audit.AuditEvent;
import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.integration.IntegrationProperties;
import com.winllc.dsp.service.EntryChanged;
import com.winllc.dsp.service.Memberships;
import com.winllc.dsp.util.LogSafe;
import jakarta.annotation.PreDestroy;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Outbound webhooks. Every entry change the portal makes ({@link EntryChanged}) becomes events,
 * queued for each enabled webhook that subscribes to them:
 *
 * <ul>
 *   <li>{@code entry.changed}: an entry was created, updated (or renamed) or deleted;
 *   <li>{@code group.membership_changed}: a member, uniqueMember or memberUid value was added or removed;
 *   <li>{@code form.submitted}: an entry form was saved (create, update, or a user's own profile).
 * </ul>
 *
 * <p>A background thread sends due deliveries (signed, see {@link WebhookSender#sign}), checking
 * the URL again with {@link UrlGuard} each time, and retries failures with growing pauses (30 s,
 * 2 min, 10 min, 30 min, 1 h, 3 h, 6 h) up to WEBHOOK_MAX_ATTEMPTS; a delivery that runs out is
 * marked failed and audited ({@code webhook.delivery-failed}).
 *
 * <p>Each run (every couple of seconds) sends the oldest due deliveries one at a time, at most
 * {@value #MAX_PER_RUN}, and starts none after the run budget ({@code WEBHOOK_RUN_BUDGET}). A
 * webhook gets at most {@value #ENDPOINT_TRIES} attempts and 20 s of a run, so a slow receiver
 * can't take every run. A receiver that gives no answer at all (connection refused or timed out,
 * TLS failure, no answer within the deadline) is backed off as a whole: its webhook is held until
 * the delivery just tried would be due again, and that delivery stays first in line, so a dead
 * receiver costs one attempt and one small write per backoff step however many deliveries wait
 * for it (P2-CLU-01). Deliveries that waited longer than {@code WEBHOOK_MAX_AGE} are failed, so
 * what a dead receiver leaves behind is bounded.
 *
 * <p>Delivery is at least once: an attempt whose answer was lost (a timeout after the receiver
 * acted, a replica stopping mid-send) is made again, with the same {@code X-DSP-Event-Id}, which
 * receivers use to drop repeats.
 *
 * <p>With the shared database a change's deliveries are queued in the transaction that stores its
 * audit event ({@link EntryChanged} is published there): both commit, or neither does and the
 * change is refused as unaudited (503), so no event is lost when a replica stops, whatever the
 * state of the database. They are written in a savepoint: should only they fail, the audit event
 * still commits and the change is kept in this replica's memory, as without the database, to be
 * queued by the next delivery run.
 *
 * <p>Without the shared database (one instance; the outbox is a file), a change whose deliveries
 * can't be queued is kept in memory, up to {@value #SPOOL_MAX} changes in order, and queued again
 * by the next delivery run that can. A full outbox ({@code FileDeliveries}' cap) still drops, by
 * design, and audits it.
 */
@Service
public class WebhookService {
  private static final Logger log = LoggerFactory.getLogger(WebhookService.class);
  /** Added to the send deadline: how long a claimed delivery stays leased. */
  static final Duration LEASE = Duration.ofMinutes(1);
  private static final Duration[] BACKOFF = {Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(10), Duration.ofMinutes(30),
      Duration.ofHours(1), Duration.ofHours(3), Duration.ofHours(6)};
  /** Attempts per run at most. */
  static final int MAX_PER_RUN = 20;
  /** Attempts per webhook and run at most. */
  public static final int ENDPOINT_TRIES = 10;
  /** Time per webhook and run at most: once its attempts took this long, the run is done with it. */
  public static final Duration ENDPOINT_TIME = Duration.ofSeconds(20);
  /** Members listed per change in a group.membership_changed event (more: truncated is true). */
  static final int MAX_MEMBERS = 1000;
  /** Changes kept in memory while their deliveries can't be queued. */
  static final int SPOOL_MAX = 10_000;
  /**
   * Webhooks a run sends to at once (HOOK-02), each still one delivery at a time: one slow or
   * busy receiver no longer holds up the others, and none gets more than one connection.
   */
  static final int PARALLEL_WEBHOOKS = 4;
  /** How often the outbox file is written while deliveries keep going out (and when they stop). */
  static final Duration FLUSH_EVERY = Duration.ofSeconds(2);

  private final Webhooks webhooks;
  private volatile Deliveries deliveries;
  private final IntegrationProperties props;
  private final AuditLog audit;
  private final JsonMapper mapper;
  private volatile UrlGuard guard;
  private volatile WebhookSender sender;
  /** The two as the settings made them, for {@link #useConfigured()}. */
  private final UrlGuard configuredGuard;
  private final WebhookSender configuredSender;
  private final ScheduledExecutorService worker;
  /** The run's other senders: with the run's own thread, {@value #PARALLEL_WEBHOOKS} webhooks at once. */
  private final ExecutorService senders;
  /** With the shared database: a savepoint inside the audit event's transaction (null alone). */
  private final TransactionTemplate savepoint;
  private volatile Instant lastPurge = Instant.EPOCH;
  /** The last pass over deliveries that waited too long stopped at its limit: the next run goes on. */
  private volatile boolean expireMore;
  /** Held by a delivery run: runs never overlap (the background thread's and a test's). */
  private final Object running = new Object();
  private boolean paused;
  private volatile int endpointTries = ENDPOINT_TRIES;
  private volatile Duration endpointTime = ENDPOINT_TIME;
  /** The random part of a retry's wait, 0 to 1 (tests fix it). */
  private volatile java.util.function.DoubleSupplier jitter = () -> java.util.concurrent.ThreadLocalRandom.current().nextDouble();
  /**
   * Cancels what is left of a large backlog, on a thread of its own: the delivery thread is busy
   * for as long as any receiver has deliveries due, and the rest of a cancelled backlog waited for
   * that to end. No thread while there is nothing to cancel.
   */
  private final java.util.concurrent.ExecutorService cancels;

  public WebhookService(Webhooks webhooks, IntegrationProperties props, PortalProperties portal, AuditLog audit, JsonMapper mapper,
      Cluster cluster) {
    this.webhooks = webhooks;
    this.props = props;
    this.audit = audit;
    this.mapper = mapper;
    if (cluster.shared()) {
      this.deliveries = new JdbcDeliveries(cluster);
    } else {
      FileDeliveries outbox = new FileDeliveries(Path.of(portal.getDataDir()).toAbsolutePath().resolve(FileDeliveries.FILE), mapper);
      outbox.webhooks(this::enabledWebhooks);
      this.deliveries = outbox;
    }
    if (cluster.shared()) {
      TransactionTemplate nested = new TransactionTemplate(java.util.Objects.requireNonNull(cluster.tx().getTransactionManager()));
      nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
      this.savepoint = nested;
    } else {
      this.savepoint = null;
    }
    this.guard = new UrlGuard(props.getWebhooks().allowedHostList(), InetAddress::getAllByName);
    try {
      this.sender = new WebhookSender(SSLContext.getDefault(), props.getWebhooks().getConnectTimeout(), props.getWebhooks().getReadTimeout(),
          props.getWebhooks().getSendTimeout());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("TLS is not available", e);
    }
    this.configuredGuard = this.guard;
    this.configuredSender = this.sender;
    this.worker = Executors.newSingleThreadScheduledExecutor(r -> {
      Thread t = new Thread(r, "dsp-webhooks");
      t.setDaemon(true);
      return t;
    });
    java.util.concurrent.ThreadPoolExecutor cancelling = new java.util.concurrent.ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
        new java.util.concurrent.LinkedBlockingQueue<>(), r -> {
          Thread t = new Thread(r, "dsp-webhooks-cancel");
          t.setDaemon(true);
          return t;
        });
    this.cancels = cancelling;
    this.senders = Executors.newFixedThreadPool(PARALLEL_WEBHOOKS - 1, new java.util.concurrent.ThreadFactory() {
      private final java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();

      @Override
      public Thread newThread(Runnable r) {
        Thread t = new Thread(r, "dsp-webhooks-send-" + n.incrementAndGet());
        t.setDaemon(true);
        return t;
      }
    });
    worker.scheduleWithFixedDelay(this::drainSafely, 2, 2, TimeUnit.SECONDS);
  }

  @PreDestroy
  void stop() {
    worker.shutdownNow();
    senders.shutdownNow();
    cancels.shutdownNow();
    deliveries.flush();
  }

  /** How many webhooks are enabled (the file outbox shares its room out among more than one). */
  private int enabledWebhooks() {
    try {
      return (int) webhooks.all().stream().filter(Webhooks.Webhook::enabled).count();
    } catch (RuntimeException e) {
      return 2;
    }
  }

  public UrlGuard guard() {
    return guard;
  }

  public Deliveries deliveries() {
    return deliveries;
  }

  /**
   * A webhook was disabled or deleted: its waiting deliveries are marked failed and its hold ends.
   * The first batch at once; what is left of a large backlog is cancelled in the background, not
   * by the request (P2-CLU-01), whether or not deliveries to other receivers are going out
   * meanwhile, and only what waited when this was called: a webhook enabled again meanwhile keeps
   * what was queued for it since.
   */
  public void cancel(String webhookId, String reason) {
    Instant until = Instant.now();
    if (deliveries.cancel(webhookId, reason, until, Deliveries.BATCH) < Deliveries.BATCH) {
      deliveries.release(webhookId);
      return;
    }
    try {
      cancels.execute(() -> {
        try {
          while (!Thread.currentThread().isInterrupted() && deliveries.cancel(webhookId, reason, until, Deliveries.BATCH) >= Deliveries.BATCH) {
            // the next batch
          }
          deliveries.release(webhookId);
          deliveries.flush();
        } catch (RuntimeException e) {
          // What is left is failed one by one as it comes due ("the webhook is disabled").
          log.warn("Could not cancel the waiting deliveries of webhook {}: {}", LogSafe.of(webhookId), LogSafe.of(e.getMessage()));
        }
      });
    } catch (java.util.concurrent.RejectedExecutionException e) {
      // Stopping: as above.
    }
  }

  /** A webhook's address or secret was changed: a receiver that gave no answer is tried again at once. */
  public void release(String webhookId) {
    try {
      deliveries.release(webhookId);
    } catch (RuntimeException e) {
      log.warn("Could not end the back-off of webhook {}: {}", LogSafe.of(webhookId), LogSafe.of(e.getMessage()));
    }
  }

  /** For tests: another resolver or trust store (e.g. a local HTTPS server). */
  public void use(UrlGuard guard, WebhookSender sender) {
    this.guard = guard;
    this.sender = sender;
  }

  /**
   * For tests: back to the guard and sender the settings made, after {@link #use(UrlGuard,
   * WebhookSender)}. The service is one bean for every test that shares a context: a test that
   * leaves its own in place decides what the tests after it send to.
   */
  public void useConfigured() {
    this.guard = configuredGuard;
    this.sender = configuredSender;
  }

  /** For tests: another outbox (e.g. one that fails like an unreachable database); returns the one in use. */
  public Deliveries use(Deliveries outbox) {
    Deliveries before = this.deliveries;
    this.deliveries = outbox;
    // Never purged yet: the next run purges it.
    lastPurge = Instant.EPOCH;
    expireMore = false;
    return before;
  }

  /** For tests: stops (or resumes) the background runs; returns once a run in progress is over. */
  public void pauseBackground(boolean pause) {
    synchronized (running) {
      this.paused = pause;
    }
  }

  /** For tests: the random part of a retry's wait (0 to 1) instead of a random one. */
  public void jitter(java.util.function.DoubleSupplier fixed) {
    this.jitter = fixed != null ? fixed : () -> java.util.concurrent.ThreadLocalRandom.current().nextDouble();
  }

  /** For tests: the per-webhook limits of a run (attempts, and the time they may take in all). */
  public void endpointLimits(int tries, Duration time) {
    this.endpointTries = tries;
    this.endpointTime = time;
  }

  // ---------------------------------------------------------------------------
  // Events
  // ---------------------------------------------------------------------------

  /**
   * A change waiting to be queued: the change itself until the webhooks were read, then its
   * deliveries (fixed ids, so queuing them again after a partial failure adds nothing twice).
   */
  private static final class Spooled {
    final EntryChanged change;
    final Instant at;
    List<Deliveries.Delivery> deliveries;

    Spooled(EntryChanged change, Instant at) {
      this.change = change;
      this.at = at;
    }
  }

  private final java.util.Deque<Spooled> spool = new java.util.ArrayDeque<>();

  @EventListener
  public void onEntryChanged(EntryChanged change) {
    // Sending is off (WEBHOOKS_ENABLED=false): nothing is queued, so the outbox can't grow while
    // nothing drains it. Deliveries queued before stay queued.
    if (!props.getWebhooks().isEnabled()) return;
    Spooled item = new Spooled(change, Instant.now().truncatedTo(ChronoUnit.MILLIS));
    if (savepoint != null && TransactionSynchronizationManager.isActualTransactionActive()) {
      inTransaction(item);
      return;
    }
    synchronized (spool) {
      // Behind changes still waiting: keep the order.
      if (!spool.isEmpty()) {
        keep(item, null);
        return;
      }
    }
    try {
      queue(item);
    } catch (RuntimeException e) {
      synchronized (spool) {
        keep(item, e);
      }
    }
  }

  /**
   * Queues a change's deliveries in the audit event's transaction, in a savepoint: should that
   * fail, the event still commits, and the change is kept in memory once it has.
   */
  private void inTransaction(Spooled item) {
    try {
      savepoint.executeWithoutResult(status -> queue(item));
    } catch (RuntimeException e) {
      item.deliveries = null;
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCommit() {
          synchronized (spool) {
            keep(item, e);
          }
        }
      });
    }
  }

  /** Queues a change's deliveries; throws when they could not be queued (nothing is lost then). */
  private void queue(Spooled item) {
    if (item.deliveries == null) {
      EntryChanged change = item.change;
      List<Webhooks.Webhook> hooks = webhooks.all().stream().filter(Webhooks.Webhook::enabled).toList();
      List<Deliveries.Delivery> queued = new ArrayList<>();
      if (!hooks.isEmpty()) {
        for (Map.Entry<String, Map<String, Object>> e : events(change)) {
          String type = e.getKey();
          String payload = null;
          String eventId = null;
          for (Webhooks.Webhook w : hooks) {
            if (!w.wants(type, change.definitionId())) continue;
            if (payload == null) {
              eventId = "evt_" + UUID.randomUUID();
              payload = payload(eventId, type, actor(change), e.getValue(), item.at);
            }
            queued.add(newDelivery(w.id(), eventId, type, payload, item.at));
          }
        }
      }
      item.deliveries = queued;
    }
    if (item.deliveries.isEmpty()) return;
    int accepted = deliveries.enqueue(item.deliveries);
    if (accepted < item.deliveries.size()) dropped(item.deliveries.size() - accepted);
  }

  /**
   * Queues an event that is not an entry change (e.g. {@code entry.expiring}) for every enabled
   * webhook subscribed to it. Best effort: a failure is logged, and the caller (a daily job)
   * raises it again on its next run.
   */
  public int raise(String type, String definitionId, Map<String, Object> actor, Map<String, Object> data) {
    if (!props.getWebhooks().isEnabled()) return 0;
    Instant at = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    List<Deliveries.Delivery> queued = new ArrayList<>();
    String payload = null;
    String eventId = null;
    for (Webhooks.Webhook w : webhooks.all()) {
      if (!w.enabled() || !w.wants(type, definitionId)) continue;
      if (payload == null) {
        eventId = "evt_" + UUID.randomUUID();
        payload = payload(eventId, type, actor, data, at);
      }
      queued.add(newDelivery(w.id(), eventId, type, payload, at));
    }
    if (queued.isEmpty()) return 0;
    try {
      return deliveries.enqueue(queued);
    } catch (RuntimeException e) {
      log.warn("Could not queue the {} event: {}", type, LogSafe.of(e.getMessage()));
      return 0;
    }
  }

  /** Keeps a change to queue later (the caller holds the spool's lock); a full spool drops it, audited. */
  private void keep(Spooled item, RuntimeException cause) {
    if (spool.size() >= SPOOL_MAX) {
      log.error("Could not queue webhooks for the change of {} and {} changes already wait: dropped", LogSafe.of(item.change.dn()), SPOOL_MAX);
      try {
        dropped(1);
      } catch (RuntimeException ignored) {
        // The audit store may be down too; the log says it.
      }
      return;
    }
    if (cause != null) {
      log.warn("Could not queue webhooks for the change of {} ({}): kept in memory, queued again when possible", LogSafe.of(item.change.dn()),
          LogSafe.of(cause.getMessage()));
    }
    spool.addLast(item);
  }

  /**
   * Queues the changes kept in memory, oldest first, until one still fails. Only delivery runs
   * call it (one at a time), so the head stays put while it is queued without holding the lock:
   * a change made meanwhile only waits for the lock to join the end.
   */
  void replaySpool() {
    int done = 0;
    while (true) {
      Spooled head;
      synchronized (spool) {
        head = spool.peekFirst();
      }
      if (head == null) break;
      try {
        queue(head);
      } catch (RuntimeException e) {
        if (done > 0) log.info("Queued webhooks for {} changes kept in memory; {} still wait", done, spooled());
        return;
      }
      synchronized (spool) {
        spool.removeFirst();
      }
      done++;
    }
    if (done > 0) log.info("Queued webhooks for {} changes kept in memory", done);
  }

  /** Changes waiting to be queued (for tests). */
  public int spooled() {
    synchronized (spool) {
      return spool.size();
    }
  }

  private volatile Instant lastDropReport = Instant.EPOCH;
  private final java.util.concurrent.atomic.AtomicLong droppedSinceReport = new java.util.concurrent.atomic.AtomicLong();

  /** The outbox is full: logged every time, audited at most once a minute with the count. */
  private void dropped(int count) {
    long total = droppedSinceReport.addAndGet(count);
    log.warn("The webhook outbox is full: {} deliveries were not queued", count);
    Instant now = Instant.now();
    if (Duration.between(lastDropReport, now).compareTo(Duration.ofMinutes(1)) < 0) return;
    lastDropReport = now;
    droppedSinceReport.addAndGet(-total);
    AuditLog.Draft event = audit.event("webhook.delivery-dropped").system().detail("dropped", total);
    // Whose deliveries take the room (P2-CLU-02): the webhook to look at.
    Deliveries.Backlog most = null;
    try {
      most = deliveries.largest();
    } catch (RuntimeException e) {
      // reported without it
    }
    if (most != null) {
      Webhooks.Webhook w = null;
      try {
        w = webhooks.get(most.webhookId());
      } catch (RuntimeException e) {
        // named by its id
      }
      event.detail("largestWebhook", most.webhookId()).detail("largestWebhookName", w == null ? most.webhookId() : w.name())
          .detail("largestWaiting", most.deliveries());
    }
    event.failed("The webhook outbox is full: deliveries were not queued (receivers down for long?)");
  }

  /** Queues a ping for one webhook; returns the delivery's id. */
  public String ping(Webhooks.Webhook w, String by) {
    String eventId = "evt_" + UUID.randomUUID();
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("message", "A test event from the Directory Services Portal");
    data.put("webhookId", w.id());
    Map<String, Object> actor = new LinkedHashMap<>();
    actor.put("username", by);
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    Deliveries.Delivery d = newDelivery(w.id(), eventId, Webhooks.PING, payload(eventId, Webhooks.PING, actor, data, now), now);
    if (deliveries.enqueue(List.of(d)) == 0) throw new com.winllc.dsp.web.ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
        "The webhook outbox is full; try again when deliveries have caught up");
    // "Try it now": a receiver that gave no answer is not waited for any longer. Its deliveries go
    // out oldest first, so the test event follows those already waiting. (The test event is queued
    // by now: failing to end the hold is logged, not an error of the request.)
    release(w.id());
    deliveries.flush();
    return d.id();
  }

  private static Deliveries.Delivery newDelivery(String webhookId, String eventId, String type, String payload, Instant now) {
    return new Deliveries.Delivery(UUID.randomUUID().toString(), webhookId, eventId, type, payload, Deliveries.PENDING, 0, now, now, null, null,
        null, null);
  }

  static Map<String, Object> actor(EntryChanged c) {
    Map<String, Object> actor = new LinkedHashMap<>();
    EntryChanged.Actor a = c.actor();
    actor.put("username", a.username());
    actor.put("authMethod", a.authMethod());
    if (a.apiClientId() != null) actor.put("apiClientId", a.apiClientId());
    if (a.directory() != null) actor.put("directory", a.directory());
    return actor;
  }

  /** The events one change makes, in order, with their data. */
  static List<Map.Entry<String, Map<String, Object>>> events(EntryChanged c) {
    List<Map.Entry<String, Map<String, Object>>> out = new ArrayList<>();
    Map<String, Object> entry = new LinkedHashMap<>();
    entry.put("operation", c.operation());
    entry.put("definitionId", c.definitionId());
    if (c.directory() != null) entry.put("directory", c.directory());
    entry.put("dn", c.dn());
    if (c.previousDn() != null) entry.put("previousDn", c.previousDn());
    entry.put("name", c.name());
    entry.put("attributes", c.changes().stream().map(AuditEvent.Change::attribute).toList());
    out.add(Map.entry("entry.changed", entry));

    if (!EntryChanged.DELETE.equals(c.operation())) {
      for (AuditEvent.Change ch : c.changes()) {
        String attr = ch.attribute().toLowerCase(Locale.ROOT);
        if (!Memberships.MEMBER_ATTRIBUTES.contains(attr)) continue;
        boolean dn = !attr.equals("memberuid");
        List<String> added = notIn(ch.after(), ch.before(), dn);
        List<String> removed = notIn(ch.before(), ch.after(), dn);
        if (added.isEmpty() && removed.isEmpty()) continue;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("definitionId", c.definitionId());
        if (c.directory() != null) m.put("directory", c.directory());
        m.put("dn", c.dn());
        m.put("name", c.name());
        m.put("attribute", ch.attribute());
        m.put("added", added.stream().limit(MAX_MEMBERS).toList());
        m.put("removed", removed.stream().limit(MAX_MEMBERS).toList());
        m.put("truncated", added.size() > MAX_MEMBERS || removed.size() > MAX_MEMBERS);
        out.add(Map.entry("group.membership_changed", m));
      }
      Map<String, Object> form = new LinkedHashMap<>();
      form.put("definitionId", c.definitionId());
      if (c.directory() != null) form.put("directory", c.directory());
      form.put("formId", c.formId());
      form.put("operation", c.self() ? "self_update" : c.operation());
      form.put("dn", c.dn());
      form.put("name", c.name());
      out.add(Map.entry("form.submitted", form));
    }
    return out;
  }

  /**
   * The values of {@code values} that are not among {@code others}, in order: the same value is the
   * same text in any case or, for DN-valued attributes, the same DN however it is written. Linear
   * in the values (HOOK-01): each was compared with every other before, parsing both DNs each
   * time, which for a large group took minutes inside the audit transaction.
   */
  static List<String> notIn(List<String> values, List<String> others, boolean dn) {
    // Case-insensitive as String.equalsIgnoreCase is.
    Set<String> text = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    text.addAll(others);
    Set<com.unboundid.ldap.sdk.DN> dns = new java.util.HashSet<>();
    if (dn) {
      for (String o : others) {
        com.unboundid.ldap.sdk.DN parsed = parseDn(o);
        if (parsed != null) dns.add(parsed);
      }
    }
    List<String> out = new ArrayList<>();
    for (String v : values) {
      if (text.contains(v)) continue;
      if (dn && !dns.isEmpty()) {
        com.unboundid.ldap.sdk.DN parsed = parseDn(v);
        if (parsed != null && dns.contains(parsed)) continue;
      }
      out.add(v);
    }
    return out;
  }

  private static com.unboundid.ldap.sdk.DN parseDn(String value) {
    if (value == null) return null;
    try {
      return new com.unboundid.ldap.sdk.DN(value);
    } catch (com.unboundid.ldap.sdk.LDAPException e) {
      return null;
    }
  }

  private String payload(String eventId, String type, Map<String, Object> actor, Map<String, Object> data, Instant createdAt) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("id", eventId);
    body.put("type", type);
    body.put("createdAt", createdAt.toString());
    Map<String, Object> source = new LinkedHashMap<>();
    source.put("product", audit.product());
    source.put("version", audit.version());
    source.put("installationId", audit.installationId());
    body.put("source", source);
    body.put("actor", actor);
    body.put("data", data);
    return mapper.writeValueAsString(body);
  }

  // ---------------------------------------------------------------------------
  // Delivery
  // ---------------------------------------------------------------------------

  /**
   * The background runs: while a run sends anything, the next starts at once instead of 2 s later
   * (HOOK-02), so a backlog drains as fast as its receivers answer rather than at 20 attempts every
   * couple of seconds; the outbox file is written every {@code FLUSH_EVERY} meanwhile, and at the end.
   */
  private void drainSafely() {
    long flushed = System.nanoTime();
    try {
      while (!Thread.currentThread().isInterrupted()) {
        int attempted;
        synchronized (running) {
          if (paused) return;
          attempted = dispatchOnce();
        }
        if (attempted == 0) break;
        if (System.nanoTime() - flushed >= FLUSH_EVERY.toNanos()) {
          deliveries.flush();
          flushed = System.nanoTime();
        }
      }
    } catch (RuntimeException e) {
      log.warn("Webhook delivery run failed: {}", LogSafe.of(e.getMessage()));
    } finally {
      try {
        deliveries.flush();
      } catch (RuntimeException e) {
        log.warn("Could not store the webhook deliveries: {}", LogSafe.of(e.getMessage()));
      }
    }
  }

  /** What an attempt came to, for the run's per-webhook limits. */
  private enum Outcome {
    /** The receiver answered (any HTTP status). */
    ANSWERED,
    /** No HTTP answer at all: the webhook's other due deliveries were postponed. */
    NO_ANSWER,
    /** Nothing was sent (the webhook is gone or disabled). */
    NOT_SENT
  }

  /** One run: sends the deliveries that are due and writes the outbox; returns how many were attempted. */
  public int dispatch() {
    synchronized (running) {
      int attempted = dispatchOnce();
      deliveries.flush();
      return attempted;
    }
  }

  private int dispatchOnce() {
    synchronized (running) {
      replaySpool();
      // Finished deliveries are forgotten after the retention whether or not sending is on.
      Instant now = Instant.now();
      boolean hourly = Duration.between(lastPurge, now).compareTo(Duration.ofHours(1)) >= 0;
      if (hourly) {
        lastPurge = now;
        deliveries.purge(now.minus(props.getWebhooks().getLogRetention()));
      }
      if (!props.getWebhooks().isEnabled()) return 0;
      // While sending is off nothing is queued and nothing ages out: what waits is sent when it is on again.
      if (hourly || expireMore) expire(now);
      return run();
    }
  }

  /** Deliveries failed for their age in one run at most; the next run goes on. */
  static final int EXPIRE_PER_RUN = 10 * Deliveries.BATCH;

  /**
   * Fails the deliveries that waited longer than {@code WEBHOOK_MAX_AGE} (P2-CLU-01, P2-CLU-02):
   * nothing bounded what a receiver that stays down leaves waiting, with the database not even a
   * cap. Audited once per webhook and pass, with the count.
   */
  private void expire(Instant now) {
    Duration maxAge = props.getWebhooks().getMaxAge();
    expireMore = false;
    if (maxAge == null || maxAge.isZero() || maxAge.isNegative()) return;
    String reason = "Not delivered within " + maxAge.toHours() + " hours (WEBHOOK_MAX_AGE)";
    // Twice a lease: what another replica may be sending this moment, with room for its clock and settings.
    Duration inFlight = sender.deadline().plus(LEASE).multipliedBy(2);
    Map<String, Integer> expired = new HashMap<>();
    int total = 0;
    try {
      while (total < EXPIRE_PER_RUN) {
        Map<String, Integer> batch = deliveries.expire(now.minus(maxAge), reason, Deliveries.BATCH, inFlight);
        int n = batch.values().stream().mapToInt(Integer::intValue).sum();
        batch.forEach((id, count) -> expired.merge(id, count, Integer::sum));
        total += n;
        if (n < Deliveries.BATCH) break;
      }
      expireMore = total >= EXPIRE_PER_RUN;
    } catch (RuntimeException e) {
      log.warn("Could not fail the webhook deliveries that waited too long: {}", LogSafe.of(e.getMessage()));
    }
    for (Map.Entry<String, Integer> e : expired.entrySet()) {
      Webhooks.Webhook w = null;
      try {
        w = webhooks.get(e.getKey());
      } catch (RuntimeException ignored) {
        // named by its id
      }
      String name = w == null ? e.getKey() : w.name();
      log.warn("Webhook {} ({}): {} deliveries waited longer than {} hours and were not delivered", LogSafe.of(name), e.getKey(), e.getValue(),
          maxAge.toHours());
      try {
        audit.event("webhook.delivery-expired").system().target("webhook", e.getKey(), name).detail("expired", e.getValue())
            .detail("maxAgeHours", maxAge.toHours()).detail("host", w == null ? "?" : host(w.url())).failed(reason);
      } catch (RuntimeException ex) {
        log.warn("Could not audit the expired deliveries of webhook {}: {}", e.getKey(), LogSafe.of(ex.getMessage()));
      }
    }
  }

  /**
   * A run's shared account of what it did: per webhook, attempts made and the time they took;
   * the webhooks it is done with (no answer, or their share of the run used up); and those a
   * sender is busy with, which the others pass over so each webhook gets one attempt at a time.
   */
  private final class Run {
    final Duration lease = sender.deadline().plus(LEASE);
    final long started = System.nanoTime();
    final long budget = props.getWebhooks().getRunBudget().toNanos();
    final long endpointNanos = endpointTime.toNanos();
    final int tries = endpointTries;
    final Map<String, long[]> used = new HashMap<>();
    final Set<String> done = new HashSet<>();
    final Set<String> busy = new HashSet<>();
    int count;

    /**
     * The next delivery to attempt, claimed just before it is sent and leased for longer than one
     * attempt can take; null when the run is over for this sender. No attempt starts once the
     * budget is spent (the first always does, whatever the setting).
     */
    synchronized Deliveries.Delivery next() {
      if (count >= MAX_PER_RUN || (count > 0 && System.nanoTime() - started >= budget)) return null;
      Set<String> skip;
      if (busy.isEmpty()) {
        skip = done;
      } else {
        skip = new HashSet<>(done);
        skip.addAll(busy);
      }
      List<Deliveries.Delivery> claimed = deliveries.claim(Instant.now(), 1, lease, skip);
      if (claimed.isEmpty()) return null;
      Deliveries.Delivery d = claimed.get(0);
      busy.add(d.webhookId());
      count++;
      return d;
    }

    synchronized void finished(Deliveries.Delivery d, Outcome outcome, long nanos) {
      busy.remove(d.webhookId());
      if (outcome == Outcome.NOT_SENT) return;
      long[] u = used.computeIfAbsent(d.webhookId(), k -> new long[2]);
      u[0]++;
      u[1] += nanos;
      if (outcome == Outcome.NO_ANSWER || u[0] >= tries || u[1] >= endpointNanos) done.add(d.webhookId());
    }

    synchronized int count() {
      return count;
    }
  }

  /** One sender of a run: attempts the deliveries the run hands it until there are none. */
  private void send(Run run) {
    Deliveries.Delivery d;
    while ((d = run.next()) != null) {
      long began = System.nanoTime();
      Outcome outcome = Outcome.ANSWERED;
      try {
        outcome = attemptSafely(d);
      } finally {
        run.finished(d, outcome, System.nanoTime() - began);
      }
    }
  }

  private int run() {
    // Each delivery is claimed just before it is sent and leased for longer than one attempt can
    // take, so it is never claimed again (here or by another replica) while it is still being
    // sent, however long the run. Runs hold no cluster lock: each replica runs its own, and the
    // claim (SKIP LOCKED) shares the due deliveries out. Up to PARALLEL_WEBHOOKS webhooks are sent
    // to at once: this thread and the senders, each taking the oldest due delivery of a webhook no
    // other is sending to.
    Run run = new Run();
    List<java.util.concurrent.Future<?>> others = new ArrayList<>();
    try {
      for (int i = 1; i < PARALLEL_WEBHOOKS; i++) others.add(senders.submit(() -> send(run)));
    } catch (java.util.concurrent.RejectedExecutionException e) {
      // Stopping: this thread sends alone.
    }
    try {
      send(run);
    } finally {
      // The run is over when every sender is: runs never overlap.
      for (java.util.concurrent.Future<?> f : others) {
        try {
          f.get();
        } catch (java.util.concurrent.ExecutionException e) {
          log.warn("Webhook sender failed: {}", LogSafe.of(String.valueOf(e.getCause())));
        } catch (InterruptedException e) {
          others.forEach(o -> o.cancel(true));
          Thread.currentThread().interrupt();
          break;
        }
      }
    }
    return run.count();
  }

  /** What an attempt got to before an error ended it. */
  private static final class Progress {
    /** The receiver gave no answer. */
    boolean noAnswer;
    /** The delivery's outcome is stored. */
    boolean recorded;
  }

  /**
   * An attempt that can't fail the run (HOOK-04): an unexpected error (a bug, a store that went
   * away) used to end the run and skip the attempt limit, so the same delivery failed the same way
   * every run, for ever. It now counts as a failed attempt of that delivery. An error after the
   * receiver gave no answer still sets its webhook aside for the run, and an outcome that was
   * stored before the error is not stored and audited a second time (P2-CLU-01).
   */
  private Outcome attemptSafely(Deliveries.Delivery d) {
    Progress progress = new Progress();
    try {
      return attempt(d, progress);
    } catch (RuntimeException e) {
      log.warn("Webhook delivery {} of {}: attempt failed unexpectedly: {}", d.id(), d.eventType(), LogSafe.of(String.valueOf(e)));
      if (!progress.recorded) {
        try {
          Webhooks.Webhook w = null;
          try {
            w = webhooks.get(d.webhookId());
          } catch (RuntimeException ignored) {
            // recorded under its id
          }
          recordFailure(d, w, Instant.now().truncatedTo(ChronoUnit.MILLIS), null,
              "Not sent: unexpected error (" + e.getClass().getSimpleName() + ")", progress);
        } catch (RuntimeException again) {
          // The lease runs out and the delivery is claimed again.
          log.warn("Could not record the failed attempt of webhook delivery {}: {}", d.id(), LogSafe.of(again.getMessage()));
        }
      }
      return progress.noAnswer ? Outcome.NO_ANSWER : Outcome.ANSWERED;
    }
  }

  private Outcome attempt(Deliveries.Delivery d, Progress progress) {
    Instant at = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    Webhooks.Webhook w = webhooks.get(d.webhookId());
    if (w == null || !w.enabled()) {
      deliveries.record(d.attempted(at, null, w == null ? "The webhook was deleted" : "The webhook is disabled", Deliveries.FAILED, d.nextAttemptAt()));
      progress.recorded = true;
      return Outcome.NOT_SENT;
    }
    Integer status = null;
    String error;
    try {
      String secret = webhooks.signingSecret(w);
      // One deadline for the whole attempt: the name lookup and the send.
      long started = System.nanoTime();
      UrlGuard.Target target = guard.resolve(UrlGuard.parse(w.url()), sender.deadline());
      byte[] body = d.payload().getBytes(StandardCharsets.UTF_8);
      long timestamp = at.getEpochSecond();
      Map<String, String> headers = new LinkedHashMap<>();
      headers.put("X-DSP-Event", d.eventType());
      headers.put("X-DSP-Event-Id", d.eventId());
      headers.put("X-DSP-Delivery", d.id());
      headers.put("X-DSP-Webhook-Id", w.id());
      headers.put(WebhookSender.TIMESTAMP_HEADER, Long.toString(timestamp));
      headers.put(WebhookSender.SIGNATURE_HEADER, WebhookSender.sign(secret, timestamp, body));
      WebhookSender.Result r = sender.send(target, headers, body, sender.deadline().minusNanos(System.nanoTime() - started));
      if (r.delivered()) {
        deliveries.record(d.attempted(at, r.status(), null, Deliveries.DELIVERED, d.nextAttemptAt()));
        progress.recorded = true;
        return Outcome.ANSWERED;
      }
      status = r.status() == 0 ? null : r.status();
      error = r.error() != null ? r.error() : "HTTP " + r.status();
    } catch (UrlGuard.Refused e) {
      error = "Refused: " + e.getMessage();
    } catch (com.winllc.dsp.secrets.SecretBox.UnreadableSecretException e) {
      // Nothing is sent unsigned: set the key the secret was stored with, or rotate the secret.
      error = "Not sent: the signing secret can't be read. " + e.getMessage();
    }
    if (status != null) {
      recordFailure(d, w, at, status, error, progress);
      return Outcome.ANSWERED;
    }
    // No HTTP answer at all (refused, unreachable, TLS failure, timeout, or the address refused by
    // the guard): the receiver, not this delivery, is the problem, so the whole webhook waits as
    // long as this delivery would, rather than each of its deliveries taking an attempt of its own.
    progress.noAnswer = true;
    error = error.length() > 900 ? error.substring(0, 900) : error;
    Instant next = retryAt(at, d.attempts(), jitter.getAsDouble());
    boolean held = true;
    try {
      // The hold first: should storing the delivery's outcome fail, its receiver is still not tried
      // at every run. It lasts the whole step from now, the end of the attempt, as a retry's wait
      // does: counted from the attempt's start, a receiver that timed out was tried again that
      // much sooner, and at every run with a send timeout longer than the step.
      deliveries.hold(w.id(), Instant.now().plus(Duration.between(at, next)));
    } catch (RuntimeException e) {
      held = false;
      log.warn("Webhook {} ({}) gave no answer, and its back-off could not be stored: {}", LogSafe.of(w.name()), w.id(), LogSafe.of(e.getMessage()));
    }
    if (d.attempts() >= Math.max(1, props.getWebhooks().getMaxAttempts())) {
      giveUp(d, w, at, null, error, progress);
    } else if (held) {
      // It stays first in line: tried again when the hold ends, at the next backoff step.
      deliveries.recordInPlace(d.attempted(at, null, error, Deliveries.PENDING, d.createdAt()));
      progress.recorded = true;
    } else {
      deliveries.record(d.attempted(at, null, error, Deliveries.PENDING, next));
      progress.recorded = true;
    }
    if (held) log.info("Webhook {} ({}) gave no answer: its deliveries wait until {}", LogSafe.of(w.name()), w.id(), next);
    return Outcome.NO_ANSWER;
  }

  /**
   * Records a failed attempt: the delivery waits for its next one, or, out of attempts, is marked
   * failed and audited.
   */
  private void recordFailure(Deliveries.Delivery d, Webhooks.Webhook w, Instant at, Integer status, String error, Progress progress) {
    error = error.length() > 900 ? error.substring(0, 900) : error;
    if (d.attempts() >= Math.max(1, props.getWebhooks().getMaxAttempts())) {
      giveUp(d, w, at, status, error, progress);
    } else {
      Instant next = retryAt(at, d.attempts(), jitter.getAsDouble());
      deliveries.record(d.attempted(at, status, error, Deliveries.PENDING, next));
      progress.recorded = true;
    }
  }

  /** Out of attempts: the delivery is marked failed, and that is audited. */
  private void giveUp(Deliveries.Delivery d, Webhooks.Webhook w, Instant at, Integer status, String error, Progress progress) {
    deliveries.record(d.attempted(at, status, error, Deliveries.FAILED, d.nextAttemptAt()));
    progress.recorded = true;
    String name = w == null ? d.webhookId() : w.name();
    log.warn("Webhook {} ({}): giving up on delivery {} of {} after {} attempts: {}", LogSafe.of(name), d.webhookId(), d.id(), d.eventType(),
        d.attempts(), LogSafe.of(error));
    audit.event("webhook.delivery-failed").system().target("webhook", d.webhookId(), name).detail("deliveryId", d.id())
        .detail("eventType", d.eventType()).detail("attempts", d.attempts()).detail("host", w == null ? "?" : host(w.url())).failed(error);
  }

  /** Share of a back-off step added at random to it, at most. */
  static final double JITTER = 0.2;

  /**
   * When to try again after attempt {@code attempts} (1 for the first) made at {@code at}: the
   * back-off step, plus up to {@value #JITTER} of it at random ({@code random} in [0, 1)), so that
   * deliveries that failed together (a receiver that was down, a replica that restarted) are not all
   * retried in the same second, each step (HOOK-07). Never sooner than the step.
   */
  static Instant retryAt(Instant at, int attempts, double random) {
    Duration step = BACKOFF[Math.max(0, Math.min(attempts - 1, BACKOFF.length - 1))];
    long extra = (long) (step.toMillis() * JITTER * Math.min(Math.max(random, 0), 1));
    return at.plus(step).plusMillis(extra);
  }

  /** The URL's host, for logs and the audit trail (never its path or query, which may hold a key). */
  public static String host(String url) {
    try {
      String h = URI.create(url).getHost();
      return h == null ? "?" : h;
    } catch (RuntimeException e) {
      return "?";
    }
  }
}
