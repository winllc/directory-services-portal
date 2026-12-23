package com.winllc.dsp.integration;

import com.winllc.dsp.audit.AuditJson;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.SharedJsonList;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.util.LogSafe;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tokens for the integration API ({@code /api/v1}): {@code dspat_} plus 32 random bytes, base64url.
 * An administrator creates one with scopes, an expiry and optionally a list of directories; its
 * value is shown once and only its SHA-256 is kept (in {@code api-tokens.json} in the data
 * directory, or the shared database's {@value #DOCUMENT} document). Requests made with it act as
 * its creator, with the creator's current rights narrowed by the token's scopes and directories.
 */
@Component
public class ApiTokens {
  private static final Logger log = LoggerFactory.getLogger(ApiTokens.class);
  public static final String PREFIX = "dspat_";
  static final String DOCUMENT = "api-tokens";
  static final String FILE = "api-tokens.json";
  private static final Duration LAST_USED_RESOLUTION = Duration.ofMinutes(1);
  private static final SecureRandom RANDOM = new SecureRandom();

  /** As stored: {@code hash} is the SHA-256 (hex) of the whole token; the token itself is never kept. */
  public record Token(String id, String name, String hash, String prefix, List<String> scopes, List<String> definitionIds,
      String createdBy, String createdByDn, String createdAt, String expiresAt, Integer rateLimitPerMinute, String lastUsedAt,
      String revokedAt, String revokedBy, String createdByDirectory) {

    /** {@code createdByDirectory}: the creator's directory (null for tokens of earlier versions: the primary one). */
    public Token(String id, String name, String hash, String prefix, List<String> scopes, List<String> definitionIds, String createdBy,
        String createdByDn, String createdAt, String expiresAt, Integer rateLimitPerMinute, String lastUsedAt, String revokedAt, String revokedBy) {
      this(id, name, hash, prefix, scopes, definitionIds, createdBy, createdByDn, createdAt, expiresAt, rateLimitPerMinute, lastUsedAt, revokedAt,
          revokedBy, null);
    }

    Token used(String at) {
      return new Token(id, name, hash, prefix, scopes, definitionIds, createdBy, createdByDn, createdAt, expiresAt, rateLimitPerMinute, at,
          revokedAt, revokedBy, createdByDirectory);
    }

    Token revoked(String at, String by) {
      return new Token(id, name, hash, prefix, scopes, definitionIds, createdBy, createdByDn, createdAt, expiresAt, rateLimitPerMinute,
          lastUsedAt, at, by, createdByDirectory);
    }

    boolean expired(Instant now) {
      return expiresAt != null && !now.isBefore(Instant.parse(expiresAt));
    }
  }

  /** What administrators see: never the hash. {@code status} is active, expired or revoked. */
  public record View(String id, String name, String prefix, List<String> scopes, List<String> definitionIds, String createdBy,
      String createdAt, String expiresAt, Integer rateLimitPerMinute, String lastUsedAt, String revokedAt, String revokedBy, String status) {}

  /** A new token: {@code secret} is its value, returned this once. */
  public record Created(View token, String secret) {}

  /** The outcome of presenting a token: the token when it may be used, else why not. */
  public record Check(Token token, String problem) {
    public boolean ok() {
      return problem == null;
    }
  }

  private final SharedJsonList<Token> tokens;
  /** One request at a time records a token's last use; the others don't wait for it (P2-CLU-03). */
  private final java.util.concurrent.locks.ReentrantLock recordingUse = new java.util.concurrent.locks.ReentrantLock();
  private final Clock clock;

  @org.springframework.beans.factory.annotation.Autowired
  public ApiTokens(PortalProperties props, JsonMapper mapper, Cluster cluster) {
    this(Path.of(props.getDataDir()).toAbsolutePath().resolve(FILE), mapper, cluster, Clock.systemUTC());
  }

  ApiTokens(Path file, JsonMapper mapper, Cluster cluster, Clock clock) {
    this.tokens = new SharedJsonList<>(DOCUMENT, file, mapper, cluster, new TypeReference<List<Token>>() {});
    this.clock = clock;
  }

  private String now() {
    return clock.instant().truncatedTo(ChronoUnit.MILLIS).toString();
  }

  public List<View> list() {
    Instant now = clock.instant();
    return tokens.list().stream().map(t -> view(t, now)).toList().reversed();
  }

  public View find(String id) {
    Instant now = clock.instant();
    return tokens.list().stream().filter(t -> t.id().equals(id)).findFirst().map(t -> view(t, now)).orElse(null);
  }

  public Created create(String name, List<String> scopes, List<String> definitionIds, Duration lifetime, Integer rateLimit, String createdBy,
      String createdByDn) throws IOException {
    return create(name, scopes, definitionIds, lifetime, rateLimit, createdBy, createdByDn, null);
  }

  /** A token acting as its creator: {@code createdBy} / {@code createdByDn} in {@code createdByDirectory}. */
  public Created create(String name, List<String> scopes, List<String> definitionIds, Duration lifetime, Integer rateLimit, String createdBy,
      String createdByDn, String createdByDirectory) throws IOException {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    String secret = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    Token t = new Token(UUID.randomUUID().toString(), name, AuditJson.sha256Hex(secret), secret.substring(0, PREFIX.length() + 6),
        List.copyOf(scopes), List.copyOf(definitionIds), createdBy, createdByDn, now.toString(), now.plus(lifetime).toString(), rateLimit,
        null, null, null, createdByDirectory);
    tokens.change(list -> list.add(t));
    return new Created(view(t, now), secret);
  }

  /** Revokes a token; returns it, or null when there is no such token. */
  public View revoke(String id, String by) throws IOException {
    String at = now();
    tokens.change(list -> list.replaceAll(t -> t.id().equals(id) && t.revokedAt() == null ? t.revoked(at, by) : t));
    return find(id);
  }

  /** A token that matches, but can't be accepted: the copy of the tokens has gone unchecked against the database for too long. */
  public static final String UNAVAILABLE = "unavailable";

  /**
   * With the shared database, the copy of the tokens is checked against the database when a
   * request reads it. Checked here too, so that a quiet replica's copy is never much older than
   * the start of an outage, and {@code DSP_TOKEN_OUTAGE_LIMIT} counts from about then
   * (P2-CLU-03): one query for a version every half minute.
   */
  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
  void keepFresh() {
    tokens.list();
  }

  /**
   * Checks a presented token (the value after {@code Bearer }), recording its use when it is valid.
   * Compared by hash in constant time; the value itself is never logged or kept.
   *
   * <p>P2-CLU-03: a replica that could not reach the database went on accepting a token revoked on
   * another one for as long as that lasted (a failed check left the old copy in use, as good as
   * new). Now a token that would be accepted is refused ({@link #UNAVAILABLE}: 503, not 401) once
   * the copy has gone unchecked for longer than {@code DSP_TOKEN_OUTAGE_LIMIT}. And recording the
   * last use no longer queues every request behind a database that doesn't answer: it is left for
   * later while the checks fail, and one request at a time does it.
   */
  public Check check(String presented) {
    if (presented == null || !presented.startsWith(PREFIX) || presented.length() > 200) return new Check(null, "unknown");
    byte[] hash = AuditJson.sha256Hex(presented).getBytes(StandardCharsets.US_ASCII);
    Instant now = clock.instant();
    for (Token t : tokens.list()) {
      if (!MessageDigest.isEqual(hash, t.hash().getBytes(StandardCharsets.US_ASCII))) continue;
      if (t.revokedAt() != null) return new Check(t, "revoked");
      if (t.expired(now)) return new Check(t, "expired");
      if (tokens.unconfirmedTooLong()) return new Check(t, UNAVAILABLE);
      boolean stale = t.lastUsedAt() == null || Duration.between(Instant.parse(t.lastUsedAt()), now).compareTo(LAST_USED_RESOLUTION) >= 0;
      if (stale && !tokens.lastCheckFailed() && recordingUse.tryLock()) {
        String at = now();
        try {
          tokens.change(list -> list.replaceAll(x -> x.id().equals(t.id()) ? x.used(at) : x));
        } catch (IOException e) {
          log.warn("Could not record the last use of API token {}: {}", LogSafe.of(t.name()), LogSafe.of(e.getMessage()));
        } finally {
          recordingUse.unlock();
        }
      }
      return new Check(t, null);
    }
    return new Check(null, "unknown");
  }

  static View view(Token t, Instant now) {
    String status = t.revokedAt() != null ? "revoked" : t.expired(now) ? "expired" : "active";
    return new View(t.id(), t.name(), t.prefix(), t.scopes(), t.definitionIds(), t.createdBy(), t.createdAt(), t.expiresAt(),
        t.rateLimitPerMinute(), t.lastUsedAt(), t.revokedAt(), t.revokedBy(), status);
  }
}
