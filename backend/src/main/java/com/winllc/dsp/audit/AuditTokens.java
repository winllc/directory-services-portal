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
  private final SharedDocuments shared;
  private final List<Token> tokens = new ArrayList<>();
  /** Expiry given to tokens of an earlier version, by id. */
  private final Map<String, String> firstSeen = new HashMap<>();
  private long version;

  @org.springframework.beans.factory.annotation.Autowired
  public AuditTokens(AuditLog audit, JsonMapper mapper, Cluster cluster) {
    this(audit.store().dir().resolve(FILE), mapper, cluster.shared() ? cluster.documents() : null);
  }

  AuditTokens(Path file, JsonMapper mapper, SharedDocuments shared) {
    this.file = file;
    this.mapper = mapper;
    this.shared = shared;
    synchronized (this) {
      load();
      storeUpgradeExpiries(!firstSeen.isEmpty());
    }
  }

  private void load() {
    if (shared != null) {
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

  /** With the shared database: reads the tokens again when another replica changed them. */
  private void sync() {
    if (shared == null) return;
    try {
      if (shared.version(DOCUMENT) != version) use(shared.get(DOCUMENT));
    } catch (RuntimeException e) {
      log.warn("Could not check the shared audit API tokens for changes: {}", LogSafe.of(e.getMessage()));
    }
  }

  /** Applies a change to the latest shared tokens and stores them (shared database only). */
  private void changeShared(Consumer<List<Token>> change) throws IOException {
    try {
      use(shared.update(DOCUMENT, current -> {
        List<Token> list = current == null ? new ArrayList<>() : parse(current);
        change.accept(list);
        return mapper.writeValueAsString(list);
      }));
    } catch (RuntimeException e) {
      throw new IOException("Could not store the audit API tokens: " + e.getMessage(), e);
    }
  }

  private void save() throws IOException {
    // Forced to disk before and after the move: a crash can't leave the token list empty.
    DurableFiles.write(file, mapper.writeValueAsString(tokens).getBytes(StandardCharsets.UTF_8));
  }

  public synchronized List<View> list() {
    sync();
    return tokens.stream().map(AuditTokens::view).toList().reversed();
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
        save();
      }
      return view(tokens.get(i));
    }
    return null;
  }

  /**
   * The active token matching an {@code Authorization: Bearer} value, recording its use; else null
   * (unknown, revoked or expired). Whether its creator may still read the audit trail is for the
   * caller to check.
   */
  public synchronized Token authenticate(String presented) {
    if (presented == null || !presented.startsWith(PREFIX) || presented.length() > 200) return null;
    sync();
    byte[] hash = AuditJson.sha256Hex(presented).getBytes(StandardCharsets.US_ASCII);
    for (int i = 0; i < tokens.size(); i++) {
      Token t = tokens.get(i);
      if (!MessageDigest.isEqual(hash, t.hash().getBytes(StandardCharsets.US_ASCII))) continue;
      Instant now = Instant.now();
      if (t.revokedAt() != null || t.expired(now)) return null;
      boolean stale = t.lastUsedAt() == null || Duration.between(Instant.parse(t.lastUsedAt()), now).compareTo(LAST_USED_RESOLUTION) >= 0;
      if (stale) {
        String at = AuditLog.now();
        try {
          if (shared != null) {
            changeShared(list -> list.replaceAll(x -> x.id().equals(t.id()) ? x.used(at) : x));
            return tokens.stream().filter(x -> x.id().equals(t.id())).findFirst().orElse(t);
          }
          tokens.set(i, t.used(at));
          save();
        } catch (IOException e) {
          log.warn("Could not record the last use of audit API token {}: {}", LogSafe.of(t.name()), LogSafe.of(e.getMessage()));
        }
      }
      return tokens.get(i);
    }
    return null;
  }

  private static View view(Token t) {
    String status = t.revokedAt() != null ? "revoked" : t.expired(Instant.now()) ? "expired" : "active";
    return new View(t.id(), t.name(), t.prefix(), t.createdBy(), t.createdAt(), t.expiresAt(), t.lastUsedAt(), t.revokedAt(), t.revokedBy(),
        status, "active".equals(status));
  }
}
