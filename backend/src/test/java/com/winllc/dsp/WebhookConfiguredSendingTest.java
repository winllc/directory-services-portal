package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.webhooks.UrlGuard;
import com.winllc.dsp.webhooks.WebhookSender;
import com.winllc.dsp.webhooks.WebhookService;
import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;

/**
 * P2-TEST-10: the webhook service is one bean for every test class that shares the default
 * context, and the webhook tests point it at receivers on this machine. They used to leave it
 * that way, so what a later class sent to depended on which class ran before it, and the guard the
 * settings make was never asked through the API by any test.
 */
class WebhookConfiguredSendingTest extends ApiTestSupport {
  @Autowired WebhookService service;

  /** Whatever ran before: the guard in use is the configured one, which allows no address of this machine or of a private network. */
  @Test
  void theConfiguredGuardRefusesThisMachineAndPrivateAddresses() throws Exception {
    Client admin = login("admin");
    for (String url : List.of("https://localhost:9443/hook", "https://127.0.0.1:9443/hook", "https://[::1]/hook", "https://169.254.169.254/latest/meta-data",
        "https://10.0.0.5/hook")) {
      MvcResult r = admin.post("/api/admin/webhooks", Map.of("name", "inside", "url", url, "events", List.of("entry.changed")));
      assertThat(status(r)).as(url).isEqualTo(400);
      assertThat(body(r).get("details").has("url")).as(url).isTrue();
    }
    assertThat(body(admin.get("/api/admin/webhooks"))).as("no webhook was saved").noneMatch(w -> w.get("name").asString().equals("inside"));
  }

  @Test
  void aTestsOwnSendingIsReplacedByTheConfiguredOne() throws Exception {
    Client admin = login("admin");
    UrlGuard configured = service.guard();
    service.use(new UrlGuard(List.of("localhost"), host -> new InetAddress[] {InetAddress.getLoopbackAddress()}),
        new WebhookSender(SSLContext.getDefault(), Duration.ofSeconds(2), Duration.ofSeconds(5)));
    try {
      assertThat(service.guard()).isNotSameAs(configured);
      // With a test's guard, this machine is a receiver like any other.
      MvcResult allowed = admin.post("/api/admin/webhooks", Map.of("name", "local", "url", "https://localhost:9443/hook", "events", List.of("entry.changed")));
      assertThat(status(allowed)).isEqualTo(201);
    } finally {
      service.useConfigured();
      // Webhooks outlive a test (the context is shared): remove this test's.
      for (var w : body(admin.get("/api/admin/webhooks"))) admin.del("/api/admin/webhooks/" + w.get("id").asString());
    }
    assertThat(service.guard()).isSameAs(configured);
    MvcResult refused = admin.post("/api/admin/webhooks", Map.of("name", "local", "url", "https://localhost:9443/hook", "events", List.of("entry.changed")));
    assertThat(status(refused)).isEqualTo(400);
  }
}
