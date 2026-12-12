package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.winllc.dsp.model.SessionUser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Audit pull tokens expire; tokens of earlier versions get an expiry when the portal is upgraded. */
class AuditTokensTest {
  final JsonMapper mapper = JsonMapper.builder().build();
  @TempDir Path dir;

  static final SessionUser ADMIN = new SessionUser("admin", "uid=admin,ou=people,dc=example,dc=com", "Admin", null, List.of(), true, "password", null);

  @Test
  void aTokenWorksUntilItExpiresAndKnowsItsCreator() throws Exception {
    AuditTokens tokens = new AuditTokens(dir.resolve(AuditTokens.FILE), mapper, null);
    AuditTokens.Created made = tokens.create("SIEM", ADMIN, Duration.ofDays(30));
    assertThat(Instant.parse(made.token().expiresAt())).isCloseTo(Instant.now().plus(Duration.ofDays(30)), within(1, ChronoUnit.MINUTES));
    assertThat(made.token().status()).isEqualTo("active");
    AuditTokens.Token t = tokens.authenticate(made.secret());
    assertThat(t.createdBy()).isEqualTo("admin");
    assertThat(t.createdByDn()).isEqualTo(ADMIN.dn());

    // Past its expiry (written by another replica, or simply time passing): refused, and listed as expired.
    String json = Files.readString(dir.resolve(AuditTokens.FILE), StandardCharsets.UTF_8).replace(made.token().expiresAt(), "2026-01-01T00:00:00Z");
    Files.writeString(dir.resolve(AuditTokens.FILE), json, StandardCharsets.UTF_8);
    AuditTokens again = new AuditTokens(dir.resolve(AuditTokens.FILE), mapper, null);
    assertThat(again.authenticate(made.secret())).isNull();
    assertThat(again.list()).singleElement().satisfies(v -> {
      assertThat(v.status()).isEqualTo("expired");
      assertThat(v.active()).isFalse();
    });
  }

  @Test
  void tokensOfAnEarlierVersionExpireNinetyDaysAfterTheUpgrade() throws Exception {
    // As written before tokens had an expiry, creator DN or directory.
    String secret = AuditTokens.PREFIX + "legacy-token-value-legacy-token-value-legacy";
    String legacy = "[{\"id\":\"t1\",\"name\":\"Old SIEM\",\"hash\":\"" + AuditJson.sha256Hex(secret) + "\",\"prefix\":\"ensat_legacy\","
        + "\"createdBy\":\"admin\",\"createdAt\":\"2025-01-01T00:00:00Z\",\"lastUsedAt\":null,\"revokedAt\":null,\"revokedBy\":null}]";
    Files.writeString(dir.resolve(AuditTokens.FILE), legacy, StandardCharsets.UTF_8);

    AuditTokens tokens = new AuditTokens(dir.resolve(AuditTokens.FILE), mapper, null);
    // Still works: it is not cut off by the upgrade, nor by its age.
    AuditTokens.Token t = tokens.authenticate(secret);
    assertThat(t).isNotNull();
    assertThat(t.createdByDn()).isNull();
    Instant expires = Instant.parse(t.expiresAt());
    assertThat(expires).isCloseTo(Instant.now().plus(AuditTokens.UPGRADE_LIFETIME), within(1, ChronoUnit.MINUTES));
    // Stored, so a restart doesn't push it back.
    JsonNode stored = mapper.readTree(Files.readString(dir.resolve(AuditTokens.FILE), StandardCharsets.UTF_8));
    assertThat(stored.get(0).get("expiresAt").asString()).isEqualTo(t.expiresAt());
    AuditTokens restarted = new AuditTokens(dir.resolve(AuditTokens.FILE), mapper, null);
    assertThat(restarted.list().get(0).expiresAt()).isEqualTo(t.expiresAt());
  }
}
