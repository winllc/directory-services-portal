package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.info.BuildProperties;
import tools.jackson.databind.JsonNode;

/**
 * What the build says about itself (P2-INF-06): one version, the build's, in /api/info and in
 * every audit event; and a build time that is when the build ran, which the maintenance of
 * perpetual licenses is checked against.
 */
class BuildVersionTest extends ApiTestSupport {
  @Autowired BuildProperties build;

  @Test
  void theInfoEndpointAndTheAuditEventsReportTheBuildsVersion() throws Exception {
    // A build that is not a release calls itself 0.0.0-dev; a release build is given its version
    // (-Drelease.version), and this test then sees that one.
    String expected = System.getProperty("release.version", "0.0.0-dev");
    assertThat(build.getVersion()).isEqualTo(expected);
    assertThat(body(anonymous(get("/api/info"))).get("version").asString()).isEqualTo(expected);

    Client admin = login("admin");
    JsonNode event = body(admin.get("/api/admin/audit?limit=1&action=auth.login")).get("events").get(0);
    assertThat(event.get("version").asString()).isEqualTo(expected);
  }

  @Test
  void theBuildTimeIsWhenTheBuildRan() {
    // Not the fixed date newer Maven versions give archives (1980-02-01): a release dated 1980 is
    // covered by every perpetual license's maintenance.
    assertThat(build.getTime()).isAfter(Instant.parse("2026-01-01T00:00:00Z")).isBefore(Instant.now().plusSeconds(60));
  }
}
