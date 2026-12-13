package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * The license screen's side of the recorded clock time (LIC-01): administrators see when licenses
 * are checked as of a later time than the clock's, and reset it, audited; others can't.
 */
class LicenseClockApiTest extends ApiTestSupport {
  static final String RESET = "/api/admin/license/clock-reset";
  static final Path RECORDED = TestLicensing.STATE.resolve("latest-time-seen");

  @AfterEach
  void putTheClockBack() throws Exception {
    Files.createDirectories(TestLicensing.STATE);
    Files.writeString(RECORDED, Instant.now().truncatedTo(ChronoUnit.MILLIS) + "\n");
  }

  static Instant recordAhead() throws Exception {
    Instant ahead = Instant.now().plus(Duration.ofDays(730)).truncatedTo(ChronoUnit.MILLIS);
    Files.createDirectories(TestLicensing.STATE);
    Files.writeString(RECORDED, ahead + "\n");
    return ahead;
  }

  @Test
  void administratorsSeeTheRecordedTimeAheadAndResetIt() throws Exception {
    Client admin = login("admin");
    assertThat(body(admin.get("/api/license")).get("details").has("clock")).isFalse();
    Instant ahead = recordAhead();

    JsonNode clock = body(admin.get("/api/license")).get("details").get("clock");
    assertThat(Instant.parse(clock.get("recorded").asString())).isEqualTo(ahead);
    assertThat(Instant.parse(clock.get("checkedAs").asString())).isEqualTo(ahead.minus(Duration.ofDays(1)));
    assertThat(body(login("alice").get("/api/license")).has("details")).isFalse();
    assertThat(status(login("alice").post(RESET, null))).isEqualTo(403);
    assertThat(Files.readString(RECORDED).trim()).isEqualTo(ahead.toString());

    Instant before = Instant.now();
    MvcResult r = admin.post(RESET, null);
    assertThat(status(r)).isEqualTo(200);
    JsonNode reset = body(r);
    assertThat(Instant.parse(reset.get("recorded").asString())).isEqualTo(ahead);
    assertThat(Instant.parse(reset.get("now").asString())).isBetween(before.truncatedTo(ChronoUnit.MILLIS), Instant.now());
    assertThat(reset.get("message").asString()).contains("licenses are checked against the clock again.");
    assertThat(reset.get("license").get("details").has("clock")).isFalse();
    assertThat(Instant.parse(Files.readString(RECORDED).trim())).isBefore(Instant.now().plusSeconds(1));
    assertThat(body(admin.get("/api/license")).get("details").has("clock")).isFalse();

    String audit = Files.readString(AUDIT_FILE);
    assertThat(audit).contains("\"action\":\"license.clock-reset\"").contains(ahead.toString());

    // Nothing left to reset.
    MvcResult again = admin.post(RESET, null);
    assertThat(status(again)).isEqualTo(409);
    assertThat(body(again).get("code").asString()).isEqualTo("license_clock_not_ahead");
  }

  @Test
  void itWorksWhileThePortalIsReadOnly() throws Exception {
    TestLicensing.use(TestLicenses.license().expired().sign());
    Client admin = login("admin");
    assertThat(body(admin.post("/api/admin/grants", java.util.Map.of())).get("code").asString()).isEqualTo("license_read_only");
    // Reachable (not refused as read-only): here there is nothing to reset.
    MvcResult r = admin.post(RESET, null);
    assertThat(status(r)).isEqualTo(409);
    assertThat(body(r).get("code").asString()).isEqualTo("license_clock_not_ahead");
  }
}
