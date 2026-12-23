package com.winllc.dsp.groups;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.winllc.dsp.web.ApiException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * P2-TEST-11: the real client against the written contract (src/test/resources/governance). Each
 * exchange file says what the portal asks of its client, what must go over the wire for it, what
 * the console answers and what the client makes of that. The files are written by hand from the
 * client; this test keeps client and files in step, and is where a captured exchange from a real
 * console is checked once one is put in their place.
 */
class GovernanceContractTest {
  static final JsonMapper MAPPER = JsonMapper.builder().build();
  static final String TOKEN = "sdt_contract-test";

  static Stream<String> exchanges() {
    return GovernanceContract.names().stream();
  }

  /** How what arrived differs from the exchange's request; empty when it is the request. */
  static List<String> differences(JsonNode expected, HttpExchange got, String body) {
    List<String> out = new java.util.ArrayList<>();
    if (!expected.get("method").asString().equals(got.getRequestMethod())) out.add("method " + got.getRequestMethod());
    if (!expected.get("path").asString().equals(got.getRequestURI().getPath())) out.add("path " + got.getRequestURI().getPath());
    Map<String, String> query = new LinkedHashMap<>();
    String raw = got.getRequestURI().getRawQuery();
    if (raw != null && !raw.isEmpty()) {
      for (String pair : raw.split("&")) {
        int eq = pair.indexOf('=');
        query.put(URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8),
            eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
      }
    }
    Map<String, String> wanted = new LinkedHashMap<>();
    expected.get("query").properties().forEach(e -> wanted.put(e.getKey(), e.getValue().asString()));
    if (!wanted.equals(query)) out.add("query " + query + " and not " + wanted);
    expected.get("headers").properties().forEach(e -> {
      String sent = got.getRequestHeaders().getFirst(e.getKey());
      if (!e.getValue().asString().equals(sent)) out.add("header " + e.getKey() + ": " + sent);
    });
    if (expected.has("body")) {
      JsonNode sent;
      try {
        sent = MAPPER.readTree(body);
      } catch (RuntimeException e) {
        sent = null;
      }
      if (!expected.get("body").equals(sent)) out.add("body " + body);
    } else {
      if (!body.isEmpty()) out.add("a body where none is expected: " + body);
      if (got.getRequestHeaders().getFirst("Content-Type") != null) out.add("a Content-Type without a body");
      if (got.getRequestHeaders().getFirst("Idempotency-Key") != null) out.add("an Idempotency-Key on a read");
    }
    return out;
  }

  /** What the client makes of the call: its result's fields, or the error people see. */
  static Map<String, Object> ask(GovernanceClient client, JsonNode call) {
    Map<String, Object> out = new LinkedHashMap<>();
    try {
      switch (call.get("method").asString()) {
        case "lookup" -> {
          GovernanceClient.Lookup l = client.lookup(call.get("system").asString(), call.get("dn").asString());
          out.put("id", l.id());
          out.put("known", l.known());
          out.put("requestable", l.requestable());
          out.put("managedBy", l.managedBy());
        }
        case "submit" -> {
          GovernanceClient.Remote r = client.submit(call.get("login").asString(), call.get("entitlement").asString(), call.get("reason").asString(),
              call.get("until").isNull() ? null : call.get("until").asString(), call.get("key").asString());
          out.put("id", r.id());
          out.put("state", r.state());
          out.put("detail", r.detail());
        }
        case "state" -> {
          GovernanceClient.Remote r = client.state(call.get("id").asString());
          out.put("id", r.id());
          out.put("state", r.state());
          out.put("detail", r.detail());
        }
        default -> throw new IllegalArgumentException("A call the client does not have: " + call.get("method").asString());
      }
    } catch (ApiException e) {
      out.clear();
      out.put("error", e.status().value());
      out.put("message", e.getMessage());
    }
    return out;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("exchanges")
  void theClientSendsTheRequestAndReadsTheAnswer(String name) throws Exception {
    JsonNode x = GovernanceContract.exchange(name);
    assertThat(List.of("about", "recorded", "call", "request", "response", "portal")).as("the parts of %s", name).allMatch(x::has);
    List<String> wrong = new CopyOnWriteArrayList<>();
    List<String> arrived = new CopyOnWriteArrayList<>();
    HttpServer console = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    console.createContext("/", got -> {
      String body = new String(got.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      arrived.add(got.getRequestMethod() + " " + got.getRequestURI());
      wrong.addAll(differences(x.get("request"), got, body));
      byte[] answer = MAPPER.writeValueAsBytes(x.get("response").get("body"));
      got.getResponseHeaders().add("Content-Type", "application/json");
      got.sendResponseHeaders(x.get("response").get("status").asInt(), answer.length);
      got.getResponseBody().write(answer);
      got.close();
    });
    console.start();
    try {
      GovernanceProperties props = new GovernanceProperties();
      props.setUrl("http://127.0.0.1:" + console.getAddress().getPort());
      props.setToken(TOKEN);
      props.setSystems("*=sys-1");
      GovernanceClient client = new GovernanceClient(props, MAPPER);

      Map<String, Object> result = ask(client, x.get("call"));

      assertThat(arrived).as("one request for one call").hasSize(1);
      assertThat(wrong).as("what the client sent for %s, against the file's request", arrived).isEmpty();
      assertThat(MAPPER.<JsonNode>valueToTree(result)).as("what the client made of the answer").isEqualTo(x.get("portal"));
    } finally {
      console.stop(0);
    }
  }

  @Test
  void everyCallOfTheClientHasAnExchangeAndNoneClaimsToBeRecorded() {
    Set<String> calls = new TreeSet<>();
    for (String name : GovernanceContract.names()) {
      JsonNode x = GovernanceContract.exchange(name);
      calls.add(x.get("call").get("method").asString());
      // Written by hand until someone captures a real exchange; the README says how to mark one.
      assertThat(x.get("recorded").isNull() || !x.get("recorded").asString().isBlank()).as("recorded of %s: null, or where it was captured", name).isTrue();
    }
    assertThat(calls).as("the client's calls: a lookup, a submission, a request's state").containsExactly("lookup", "state", "submit");
  }

  /** Without this, a comparison that accepts anything would pass every file. */
  @Test
  void aRequestThatDiffersFromTheFileIsNamed() throws Exception {
    JsonNode x = GovernanceContract.exchange("request-submitted");
    List<String> wrong = new CopyOnWriteArrayList<>();
    HttpServer console = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    console.createContext("/", got -> {
      wrong.addAll(differences(x.get("request"), got, new String(got.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
      byte[] answer = MAPPER.writeValueAsBytes(x.get("response").get("body"));
      got.sendResponseHeaders(200, answer.length);
      got.getResponseBody().write(answer);
      got.close();
    });
    console.start();
    try {
      GovernanceProperties props = new GovernanceProperties();
      props.setUrl("http://127.0.0.1:" + console.getAddress().getPort());
      props.setToken("sdt_another-token");
      props.setSystems("*=sys-1");
      // Another user, another key and an end date the file does not have.
      new GovernanceClient(props, MAPPER).submit("bob", "e-sales", "Quarter close", "2027-01-31", "req-9999");
    } finally {
      console.stop(0);
    }
    assertThat(wrong).hasSize(3);
    assertThat(wrong).anyMatch(w -> w.startsWith("header Authorization")).anyMatch(w -> w.startsWith("header Idempotency-Key"))
        .anyMatch(w -> w.startsWith("body ") && w.contains("bob") && w.contains("ends_at"));
  }
}
