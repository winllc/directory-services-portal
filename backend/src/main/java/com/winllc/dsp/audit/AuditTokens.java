package com.winllc.dsp.audit;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.SharedDocuments;
import com.winllc.dsp.util.DurableFiles;
import com.winllc.dsp.util.LogSafe;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * API tokens for the SIEM pull API ({@code GET /api/audit/events}): {@code ensat_} plus 32 random
 * bytes, base64url. Shown once when created, then kept only as SHA-256 in
 * {@code audit-api-tokens.json} next to the store (with the shared database: the
 * {@value #DOCUMENT} document, read again whenever another replica changed it, so a revoked token
 * stops working everywhere at once). Their only scope is reading the audit trail.
 *
 * <p>Each expires (90 days by default; tokens of earlier versions 90 days after the upgrade), and is
 * refused once its creator is no longer an administrator by the directory's account (checked at
 * most once a minute by the pull API).
 */
@Component
public class AuditTokens {
  private static final Logger log = LoggerFactory.getLogger(AuditTokens.class);
  public static final String PREFIX = "ensat_";
  static final String FILE = "audit-api-tokens.json";
  private static final Duration LAST_USED_RESOLUTION = Duration.ofMinutes(1);
  /** How long a token of an earlier version, which had no expiry, works after the upgrade. */
  static final Duration UPGRADE_LIFETIME = Duration.ofDays(90);
  private static final SecureRandom RANDOM = new SecureRandom();

  /**
   * As stored. {@code hash} is sha256 hex of the whole token. {@code createdByDn} and
   * {@code createdByDirectory} (null: the primary directory) find the creator again; tokens of
   * earlier versions have neither, nor {@code expiresAt}.
   */
  public record Token(String id, String name, String hash, String prefix, String createdBy, String createdAt,
      String lastUsedAt, String revokedAt, String revokedBy, String expiresAt, String createdByDn, String createdByDirectory) {

    Token used(String at) {
      return new Token(id, name, hash, prefix, createdBy, createdAt, at, revokedAt, revokedBy, expiresAt, createdByDn, createdByDirectory);
    }

    Token revoked(String at, String by) {
      return new Token(id, name, hash, prefix, createdBy, createdAt, lastUsedAt, at, by, expiresAt, createdByDn, createdByDirectory);
    }

    Token expiring(String at) {
      return new Token(id, name, hash, prefix, createdBy, createdAt, lastUsedAt, revokedAt, revokedBy, at, createdByDn, createdByDirectory);
    }

    public boolean expired(Instant now) {
      return expiresAt != null && !now.isBefore(Instant.parse(expiresAt));
    }
  }

  /** What the admin page shows: never the hash. {@code status}: active, expired or revoked. */
  public record View(String id, String name, String prefix, String createdBy, String createdAt, String expiresAt, String lastUsedAt,
      String revokedAt, String revokedBy, String status, boolean active) {}

  public record Created(View token, String secret) {}

  static final String DOCUMENT = "audit-api-tokens";

  private final Path file;
  private final JsonMapper mapper;
  private final tools.jackson.databind.JavaType tokensType;
  private final SharedDocuments shared;
  /** The tokens as stored; changed under this object's lock. */
  private final List<Token> tokens = new ArrayList<>();
  /** Expiry given to tokens of an earlier version, by id. */
  private final Map<String, String> firstSeen = new HashMap<>();
  private volatile long version;
  /**
   * What {@link #authenticate} and {@link #list} read, without the lock: a copy of {@link #tokens}
   * made after each change (SEC-15). With the shared database one reader at a time checks for
   * another replica's change, at most every {@code DSP_CONFIG_REFRESH}; the others go on with this.
   */
  private volatile List<Token> current = List.of();
  private volatile long checkedAt;
  /**
   * When the tokens were last read from the database or found current there (P2-CLU-03); a failed
   * check leaves it. On the steady clock (the wall clock can be set back), and the moment the read
   * or check began: what it found may have changed since.
   */
  private final java.util.concurrent.atomic.AtomicLong confirmedNanos = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
  /** One pull at a time records a token's use; the others do not wait for its write. */
  private final java.util.concurrent.locks.ReentrantLock recordingUse = new java.util.concurrent.locks.ReentrantLock();
  private volatile boolean lastCheckFailed;
  private final long refreshMillis;
  private final java.util.concurrent.locks.ReentrantLock checking = new java.util.concurrent.locks.ReentrantLock();

  @org.springframework.beans.factory.annotation.Autowired
  public AuditTokens(AuditLog audit, JsonMapper mapper, Cluster cluster) {
    this(audit.store().dir().resolve(FILE), mapper, cluster.shared() ? cluster.documents() : null);
  }

  AuditTokens(Path file, JsonMapper mapper, SharedDocuments shared) {
    this.file = file;
    this.mapper = mapper;
    this.tokensType = mapper.getTypeFactory().constructType(new TypeReference<List<Token>>() {});
    this.shared = shared;
    this.refreshMillis = shared == null ? 0 : shared.refresh().toMillis();
    synchronized (this) {
      load();
      storeUpgradeExpiries(!firstSeen.isEmpty());
      publish();
    }
  }

  /** Makes the stored tokens the ones readers see (under the lock, after a change). */
  private void publish() {
    current = List.copyOf(tokens);
  }

  private void load() {
    if (shared != null) {
      long began = System.nanoTime();
      SharedDocuments.Doc doc = shared.get(DOCUMENT);
      if (!doc.exists() && Files.exists(file)) {
        try {
          doc = shared.createIfAbsent(DOCUMENT, mapper.writeValueAsString(parse(Files.readString(file, StandardCharsets.UTF_8))));
          log.info("Imported the audit API tokens from {} into the shared database", file);
        } catch (IOException | RuntimeException e) {
          log.error("Could not import the audit API tokens in {}: {}", file, e.getMessage());
        }
      }
      use(doc);
      confirmed(began);
      return;
    }
    if (!Files.exists(file)) return;
    try {
      tokens.addAll(parse(Files.readString(file, StandardCharsets.UTF_8)));
      giveExpiries();
    } catch (IOException | RuntimeException e) {
      log.error("Could not read the audit API tokens in {}: {}; no token will work until it is fixed", file, e.getMessage());
    }
  }

  private List<Token> parse(String json) {
    return new ArrayList<>(mapper.readValue(json, new TypeReference<List<Token>>() {}));
  }

  private void use(SharedDocuments.Doc doc) {
    tokens.clear();
    if (doc.exists()) tokens.addAll(parse(doc.content()));
    version = doc.version();
    giveExpiries();
    publish();
    checkedAt = System.currentTimeMillis();
    lastCheckFailed = false;
  }

  /** The copy is what the database held at {@code began} (nanoTime) or later; a later confirmation is never replaced by an earlier one. */
  private void confirmed(long began) {
    confirmedNanos.accumulateAndGet(began, (kept, fresh) -> fresh - kept > 0 ? fresh : kept);
  }

  /**
   * Tokens without an expiry (made by an earlier version, or rewritten by a replica not yet
   * upgraded) expire {@link #UPGRADE_LIFETIME} after this replica first saw them; stored when
   * they are next written.
   */
  private void giveExpiries() {
    for (int i = 0; i < tokens.size(); i++) {
      Token t = tokens.get(i);
      if (t.expiresAt() == null) {
        tokens.set(i, t.expiring(firstSeen.computeIfAbsent(t.id(), k -> Instant.now().plus(UPGRADE_LIFETIME).toString())));
      }
    }
  }

  /** On startup: stores the expiries given to tokens of an earlier version. */
  private void storeUpgradeExpiries(boolean any) {
    if (!any) return;
    try {
      if (shared != null) {
        changeShared(list -> list.replaceAll(t -> t.expiresAt() == null && firstSeen.containsKey(t.id()) ? t.expiring(firstSeen.get(t.id())) : t));
      } else {
        save();
      }
      log.info("Audit API tokens made before expiry dates existed now expire in {} days", UPGRADE_LIFETIME.toDays());
    } catch (IOException e) {
      log.warn("Could not store the expiry dates of the audit API tokens of an earlier version: {}", LogSafe.of(e.getMessage()));
    }
  }

  /**
   * The tokens, without waiting: with the shared database, read again when another replica changed
   * them, by one reader at a time and at most every refresh interval; the others take the copy in
   * hand. Before, every attempt, a flood of wrong tokens included, queried the database in turn
   * under one lock, and the SIEM's own pulls waited behind them.
   */
  private List<Token> tokens() {
    if (shared != null && System.currentTimeMillis() - checkedAt >= refreshMillis && checking.tryLock()) {
      try {
        if (System.currentTimeMillis() - checkedAt >= refreshMillis) {
          long began = System.nanoTime();
          try {
            long known = version;
            long stored = shared.version(DOCUMENT);
            if (stored != known) {
              SharedDocuments.Doc doc = shared.get(DOCUMENT);
              synchronized (this) {
                // A change written here meanwhile is newer: kept. A lower version than the one known
                // means the document was removed and written again: the database's copy it is.
                if (doc.version() > version || (stored < known && version == known)) use(doc);
              }
            }
            confirmed(began);
            lastCheckFailed = false;
          } catch (RuntimeException e) {
            // The copy in hand is used on, unconfirmed: see authenticate.
            lastCheckFailed = true;
            log.warn("Could not check the shared audit API tokens for changes: {}", LogSafe.of(e.getMessage()));
          }
          checkedAt = System.currentTimeMillis();
        }
      } finally {
        checking.unlock();
      }
    }
    return current;
  }

  /** Applies a change to the latest shared tokens and stores them (shared database only). */
  private void changeShared(Consumer<List<Token>> change) throws IOException {
    long began = System.nanoTime();
    try {
      use(shared.update(DOCUMENT, current -> {
        List<Token> list = current == null ? new ArrayList<>() : parse(current);
        change.accept(list);
        // A newer release's fields are kept through a change made here during an upgrade (CLU-02).
        return com.winllc.dsp.cluster.UnknownFields.keep(mapper, tokensType, current, mapper.writeValueAsString(list));
      }));
      confirmed(began);
    } catch (RuntimeException e) {
      throw new IOException("Could not store the audit API tokens: " + e.getMessage(), e);
    }
  }

  private void save() throws IOException {
    // Forced to disk before and after the move: a crash can't leave the token list empty.
    DurableFiles.write(file, mapper.writeValueAsString(tokens).getBytes(StandardCharsets.UTF_8));
  }

  public List<View> list() {
    return tokens().stream().map(AuditTokens::view).toList().reversed();
  }

  /** A new token for {@code creator}, valid for {@code lifetime}. */
  public synchronized Created create(String name, com.winllc.dsp.model.SessionUser creator, Duration lifetime) throws IOException {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    String secret = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    Token t = new Token(UUID.randomUUID().toString(), name, AuditJson.sha256Hex(secret), secret.substring(0, PREFIX.length() + 6),
        creator.username(), AuditLog.now(), null, null, null, Instant.now().plus(lifetime).toString(), creator.dn(), creator.directory());
    if (shared != null) {
      changeShared(list -> list.add(t));
      return new Created(view(t), secret);
    }
    tokens.add(t);
    try {
      save();
    } catch (IOException e) {
      tokens.remove(t);
      throw e;
    }
    publish();
    return new Created(view(t), secret);
  }

  /** Revokes a token; returns it, or null when there is no such token. */
  public synchronized View revoke(String id, String by) throws IOException {
    if (shared != null) {
      String at = AuditLog.now();
      changeShared(list -> list.replaceAll(t -> t.id().equals(id) && t.revokedAt() == null ? t.revoked(at, by) : t));
      return tokens.stream().filter(t -> t.id().equals(id)).findFirst().map(AuditTokens::view).orElse(null);
    }
    for (int i = 0; i < tokens.size(); i++) {
      Token t = tokens.get(i);
      if (!t.id().equals(id)) continue;
      if (t.revokedAt() == null) {
        tokens.set(i, t.revoked(AuditLog.now(), by));
        try {
          save();
        } catch (IOException e) {
          tokens.set(i, t);
          throw e;
        }
        publish();
      }
      return view(tokens.get(i));
    }
    return null;
  }

  /** As for the API tokens: a quiet replica's copy is checked every half minute, so the outage limit counts from about an outage's start. */
  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
  void keepFresh() {
    tokens();
  }

  /** A token matched, but the copy of the tokens has gone unchecked against the shared database for longer than the limit. */
  public static class Unavailable extends RuntimeException {
    Unavailable() {
      super("audit API tokens unconfirmed for too long");
    }
  }

  /**
   * The active token matching an {@code Authorization: Bearer} value, recording its use; else null
   * (unknown, revoked or expired). Whether its creator may still read the audit trail is for the
   * caller to check.
   *
   * @throws Unavailable when the token would be accepted, but the tokens could not be checked
   *     against the shared database for longer than {@code DSP_TOKEN_OUTAGE_LIMIT} (P2-CLU-03: it
   *     may have been revoked on another replica meanwhile)
   */
  public Token authenticate(String presented) {
    if (presented == null || !presented.startsWith(PREFIX) || presented.length() > 200) return null;
    byte[] hash = AuditJson.sha256Hex(presented).getBytes(StandardCharsets.US_ASCII);
    for (Token t : tokens()) {
      if (!MessageDigest.isEqual(hash, t.hash().getBytes(StandardCharsets.US_ASCII))) continue;
      Instant now = Instant.now();
      if (t.revokedAt() != null || t.expired(now)) return null;
      if (shared != null) {
        long limit = shared.outageLimit().toMillis();
        if (limit > 0 && System.nanoTime() - confirmedNanos.get() > java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(limit)) throw new Unavailable();
        // The use is recorded when the database answers again: no pull waits for it meanwhile.
        if (lastCheckFailed) return t;
      }
      // Recorded by one pull at a time: with a slow write, the others go on (found in review: they queued behind it).
      if (!stale(t, now) || !recordingUse.tryLock()) return t;
      try {
        return recordUse(t);
      } finally {
        recordingUse.unlock();
      }
    }
    return null;
  }

  private static boolean stale(Token t, Instant now) {
    return t.lastUsedAt() == null || Duration.between(Instant.parse(t.lastUsedAt()), now).compareTo(LAST_USED_RESOLUTION) >= 0;
  }

  /** Records a token's use (at most once a minute: the only part of a pull that takes the lock). */
  private synchronized Token recordUse(Token seen) {
    int i = -1;
    for (int k = 0; k < tokens.size(); k++) {
      if (tokens.get(k).id().equals(seen.id())) i = k;
    }
    if (i < 0) return seen;
    Token t = tokens.get(i);
    // Another pull may have recorded it meanwhile.
    if (!stale(t, Instant.now())) return t;
    String at = AuditLog.now();
    try {
      if (shared != null) {
        changeShared(list -> list.replaceAll(x -> x.id().equals(t.id()) ? x.used(at) : x));
        return tokens.stream().filter(x -> x.id().equals(t.id())).findFirst().orElse(t);
      }
      tokens.set(i, t.used(at));
      try {
        save();
      } catch (IOException e) {
        tokens.set(i, t);
        throw e;
      }
      publish();
    } catch (IOException e) {
      log.warn("Could not record the last use of audit API token {}: {}", LogSafe.of(t.name()), LogSafe.of(e.getMessage()));
    }
    return tokens.get(i);
  }

  private static View view(Token t) {
    String status = t.revokedAt() != null ? "revoked" : t.expired(Instant.now()) ? "expired" : "active";
    return new View(t.id(), t.name(), t.prefix(), t.createdBy(), t.createdAt(), t.expiresAt(), t.lastUsedAt(), t.revokedAt(), t.revokedBy(),
        status, "active".equals(status));
  }
}
