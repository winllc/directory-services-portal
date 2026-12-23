package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * P2-TEST-13 (gap 5): who may call each endpoint, checked against every handler method the API
 * has, not against examples. An endpoint is an administrator's by its path ({@code /api/admin/}),
 * or it is in one of the three lists below; one that is in none fails the first test, so whoever
 * adds an endpoint outside {@code /api/admin} decides here who may call it. The other tests then
 * hold every endpoint to its class: no session, no answer; no administrator, no answer under
 * {@code /api/admin}; and a browser session is not a token.
 *
 * <p>Not covered: the sign-on routes Spring Security answers itself ({@code /api/auth/sso/**}) and
 * the actuator endpoints, neither of which is a handler method; and what a signed-in user may do
 * inside an endpoint (the grants), which the feature tests cover.
 */
class EndpointInventoryTest extends ApiTestSupport {
  @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

  /** Answer without a session: sign-in and sign-out, what the login page needs, health, the API's description. */
  static final Set<String> PUBLIC = endpoints("""
      POST /api/auth/consent
      POST /api/auth/login
      POST /api/auth/logout
      GET /api/auth/me
      GET /api/auth/sso/saml/logout
      POST /api/auth/x509
      GET /api/health
      GET /api/info
      GET /api/v1/openapi
      GET /api/v1/openapi.yaml
      GET /error
      """);

  /** Authenticated by a token of their own (an API token, an audit pull token); a browser session does not open them. */
  static final Set<String> TOKEN = endpoints("""
      GET /api/audit/events
      GET /api/v1/directories
      GET /api/v1/directories/{id}
      GET /api/v1/directories/{id}/entries
      POST /api/v1/directories/{id}/entries
      DELETE /api/v1/directories/{id}/entry
      GET /api/v1/directories/{id}/entry
      PATCH /api/v1/directories/{id}/entry
      GET /api/v1/directories/{id}/members
      POST /api/v1/directories/{id}/members
      """);

  /** Any signed-in user may call them; what the user may see or change is decided inside (grants, ownership). */
  static final Set<String> SIGNED_IN = endpoints("""
      GET /api/definitions
      GET /api/definitions/{id}
      GET /api/directories/{id}/entries
      POST /api/directories/{id}/entries
      DELETE /api/directories/{id}/entry
      GET /api/directories/{id}/entry
      PUT /api/directories/{id}/entry
      POST /api/directories/{id}/export
      POST /api/directories/{id}/import
      GET /api/directories/{id}/members
      POST /api/directories/{id}/members
      POST /api/directories/{id}/members/export
      GET /api/directories/{id}/options/{fieldId}
      GET /api/groups
      GET /api/groups/containers
      GET /api/groups/directories
      GET /api/groups/mine
      GET /api/groups/requests
      POST /api/groups/requests/decide
      GET /api/groups/requests/summary
      POST /api/groups/requests/{id}/approve
      POST /api/groups/requests/{id}/cancel
      POST /api/groups/requests/{id}/reject
      DELETE /api/groups/{definitionId}/group
      GET /api/groups/{definitionId}/group
      POST /api/groups/{definitionId}/group
      GET /api/groups/{definitionId}/group/form
      GET /api/groups/{definitionId}/group/history
      GET /api/groups/{definitionId}/group/options/{fieldId}
      GET /api/groups/{definitionId}/group/requests
      POST /api/groups/{definitionId}/join
      POST /api/groups/{definitionId}/leave
      GET /api/groups/{definitionId}/members
      POST /api/groups/{definitionId}/members
      POST /api/groups/{definitionId}/members/export
      POST /api/groups/{definitionId}/members/until
      POST /api/groups/{definitionId}/owners
      GET /api/groups/{definitionId}/people
      POST /api/groups/{definitionId}/people/resolve
      POST /api/groups/{definitionId}/requests
      GET /api/jobs
      POST /api/jobs/seen
      DELETE /api/jobs/{id}
      GET /api/jobs/{id}
      POST /api/jobs/{id}/cancel
      GET /api/jobs/{id}/result
      GET /api/license
      GET /api/me/entries
      PUT /api/me/{id}/entry
      GET /api/metrics/dashboards
      GET /api/metrics/dashboards/{id}
      GET /api/metrics/dashboards/{id}/results
      POST /api/metrics/evaluate
      GET /api/metrics/overview/{id}
      GET /api/metrics/sources
      GET /api/metrics/summary
      GET /api/sponsored
      POST /api/sponsored/renew
      """);

  enum Access { PUBLIC, TOKEN, SIGNED_IN, ADMIN }

  static Set<String> endpoints(String block) {
    Set<String> out = new LinkedHashSet<>();
    for (String line : block.split("\\R")) {
      if (!line.isBlank()) out.add(line.strip());
    }
    return out;
  }

  /** The class of an endpoint ("GET /api/x"), or null when nobody has decided. */
  static Access classify(String endpoint) {
    String path = endpoint.substring(endpoint.indexOf(' ') + 1);
    if (path.startsWith("/api/admin/")) return Access.ADMIN;
    if (PUBLIC.contains(endpoint)) return Access.PUBLIC;
    if (TOKEN.contains(endpoint)) return Access.TOKEN;
    if (SIGNED_IN.contains(endpoint)) return Access.SIGNED_IN;
    return null;
  }

  /** Every handler method, as "METHOD pattern" (a mapping for all methods counts as GET). */
  Map<String, String> inventory() {
    Map<String, String> out = new TreeMap<>();
    for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mappings.getHandlerMethods().entrySet()) {
      Set<RequestMethod> methods = e.getKey().getMethodsCondition().getMethods();
      for (String pattern : e.getKey().getPathPatternsCondition().getPatternValues()) {
        for (RequestMethod m : methods.isEmpty() ? Set.of(RequestMethod.GET) : methods) {
          out.put(m + " " + pattern, e.getValue().getBeanType().getSimpleName() + "." + e.getValue().getMethod().getName());
        }
      }
    }
    return out;
  }

  List<String> endpointsOf(Access access) {
    return inventory().keySet().stream().filter(e -> classify(e) == access).toList();
  }

  /** The endpoint with placeholders for its path variables, an empty JSON body where one is read, and the header writes need. */
  static MockHttpServletRequestBuilder request(String endpoint) {
    String method = endpoint.substring(0, endpoint.indexOf(' '));
    String path = endpoint.substring(endpoint.indexOf(' ') + 1).replaceAll("\\{[^}]*\\}", "x");
    MockHttpServletRequestBuilder r = MockMvcRequestBuilders.request(HttpMethod.valueOf(method), URI.create(path)).header("X-DSP-Request", "1");
    if (!method.equals("GET") && !method.equals("DELETE")) r.contentType(MediaType.APPLICATION_JSON).content("{}");
    return r;
  }

  String error(MvcResult r) throws Exception {
    String text = r.getResponse().getContentAsString();
    return text.startsWith("{") && body(r).has("error") ? body(r).get("error").asString() : text;
  }

  @Test
  void everyEndpointHasBeenGivenAClass() {
    Map<String, String> inventory = inventory();
    assertThat(inventory).as("the handler methods of the API").hasSizeGreaterThan(100);
    List<String> undecided = new ArrayList<>();
    inventory.forEach((endpoint, handler) -> {
      if (classify(endpoint) == null) undecided.add(endpoint + " (" + handler + ")");
    });
    assertThat(undecided).as("Endpoints nobody has classified. Decide who may call each: put an administrator's under /api/admin/, "
        + "or add it to PUBLIC, TOKEN or SIGNED_IN in this test").isEmpty();

    Set<String> listed = new TreeSet<>(PUBLIC);
    listed.addAll(TOKEN);
    listed.addAll(SIGNED_IN);
    assertThat(listed).as("each endpoint is in one list").hasSize(PUBLIC.size() + TOKEN.size() + SIGNED_IN.size());
    assertThat(listed).as("listed endpoints that no longer exist, or that are under /api/admin/ and so an administrator's whatever a list says")
        .allMatch(e -> inventory.containsKey(e) && !e.contains(" /api/admin/"));
  }

  /** Without this the inventory could be satisfied by a rule that classifies everything. */
  @Test
  void anEndpointNobodyListedHasNoClass() {
    assertThat(classify("GET /api/reports/everything")).isNull();
    assertThat(classify("POST /api/definitions")).as("another method of a listed path").isNull();
    assertThat(classify("GET /api/admin/anything")).isEqualTo(Access.ADMIN);
    assertThat(classify("GET /api/administration")).as("not under /api/admin/").isNull();
  }

  @Test
  void withoutASessionOnlyThePublicEndpointsAnswer() throws Exception {
    List<String> wrong = new ArrayList<>();
    for (String endpoint : inventory().keySet()) {
      Access access = classify(endpoint);
      if (access == null || access == Access.TOKEN) continue;
      MvcResult r = mvc.perform(request(endpoint)).andReturn();
      boolean refused = status(r) == 401 && error(r).equals("Authentication required");
      if (refused == (access == Access.PUBLIC)) wrong.add(endpoint + " -> " + status(r) + " " + error(r));
    }
    assertThat(wrong).as("anonymous: 401 \"Authentication required\" on every signed-in and administrator endpoint, and on no public one").isEmpty();
  }

  @Test
  void aUserWhoIsNoAdministratorIsRefusedOnEveryAdministratorEndpoint() throws Exception {
    Client alice = login("alice");
    List<String> administrators = endpointsOf(Access.ADMIN);
    assertThat(administrators).hasSizeGreaterThan(50);
    List<String> wrong = new ArrayList<>();
    for (String endpoint : administrators) {
      MvcResult r = alice.send(request(endpoint));
      if (status(r) != 403 || !error(r).equals("Administrator access required")) wrong.add(endpoint + " -> " + status(r) + " " + error(r));
    }
    assertThat(wrong).as("a signed-in user without the role: 403 before anything is read").isEmpty();
  }

  /** A session authenticates the signed-in endpoints: reads only, so that nothing is changed by the placeholders. */
  @Test
  void aSessionIsWhatTheSignedInEndpointsAsk() throws Exception {
    Client alice = login("alice");
    List<String> wrong = new ArrayList<>();
    for (String endpoint : endpointsOf(Access.SIGNED_IN)) {
      if (!endpoint.startsWith("GET ")) continue;
      MvcResult r = alice.send(request(endpoint));
      if (status(r) == 401 || (status(r) == 403 && error(r).equals("Administrator access required"))) wrong.add(endpoint + " -> " + status(r) + " " + error(r));
    }
    assertThat(wrong).as("a signed-in user is neither asked to sign in nor asked for the administrator role").isEmpty();
  }

  @Test
  void aBrowserSessionDoesNotOpenTheTokenEndpoints() throws Exception {
    Client admin = login("admin");
    List<String> tokens = endpointsOf(Access.TOKEN);
    assertThat(tokens).isNotEmpty();
    List<String> wrong = new ArrayList<>();
    for (String endpoint : tokens) {
      MvcResult anonymous = mvc.perform(request(endpoint)).andReturn();
      MvcResult withSession = admin.send(request(endpoint));
      if (status(anonymous) != 401 || status(withSession) != 401) {
        wrong.add(endpoint + " -> anonymous " + status(anonymous) + ", an administrator's session " + status(withSession));
      }
    }
    assertThat(wrong).as("401 without a token, whoever is signed in").isEmpty();
  }
}
