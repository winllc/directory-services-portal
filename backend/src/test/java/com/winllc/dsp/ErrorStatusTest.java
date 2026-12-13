package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

/** A client's mistake is answered with its 4xx status, not a 500 logged as a failure (SEC-08). */
class ErrorStatusTest extends ApiTestSupport {
  @Test
  void aContentTypeTheApiDoesntReadIs415() throws Exception {
    Client admin = login("admin");
    MvcResult r = admin.send(post(URI.create("/api/admin/grants")).header("X-DSP-Request", "1").contentType("text/plain")
        .content("definitionId=def-devices".getBytes(StandardCharsets.UTF_8)));
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(415);
    assertThat(body(r).get("error").asString()).isEqualTo("Unsupported Media Type");
  }

  @Test
  void aValueOfTheWrongTypeIs400() throws Exception {
    Client admin = login("admin");
    MvcResult r = admin.get("/api/admin/audit?page=abc");
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(400);
    assertThat(body(r).get("error").asString()).isEqualTo("Invalid value for \"page\"");
  }
}
