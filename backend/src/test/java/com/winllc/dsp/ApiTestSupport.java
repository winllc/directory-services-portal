package com.winllc.dsp;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.winllc.dsp.ldap.EmbeddedDirectory;
import com.winllc.dsp.model.CustomSchema;
import com.winllc.dsp.store.ConfigStore;
import com.winllc.dsp.store.DemoConfigSeeder;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.session.Session;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Boots the whole application against the embedded LDAP server. Directory data and portal
 * configuration are reset to the demo state before every test, and the license to a full one
 * signed with the ENS test key (see {@link TestLicensing}; a test may install another).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestLicensing.Config.class)
abstract class ApiTestSupport {
  static final String B = "dc=example,dc=com";
  static final String ALICE = "uid=alice,ou=people," + B;
  /** The ENS_AUDIT_FILE output of the test context (checked for secrets). */
  static final java.nio.file.Path AUDIT_FILE = java.nio.file.Path.of(tempDir(), "ens", "audit.jsonl");

  @Autowired com.winllc.dsp.audit.AuditLog auditForOutput;

  /**
   * The ENS_AUDIT_FILE output so far, once the events stored are written to it: the outputs are
   * written on a thread of their own (AUD-09).
   */
  String auditOutput() throws java.io.IOException {
    org.assertj.core.api.Assertions.assertThat(auditForOutput.flushOutputs(java.time.Duration.ofSeconds(10))).as("audit outputs written").isTrue();
    return java.nio.file.Files.readString(AUDIT_FILE);
  }

  @Autowired com.winllc.dsp.audit.AuditProperties auditProperties;

  /**
   * The audit outputs are appenders on the JVM-wide {@code ens.audit} logger, set up by each
   * application context as it starts. A context of another test class started after this one
   * (ManagementPortTest, with no audit file) leaves the logger without {@link #AUDIT_FILE}: set this
   * context's outputs up again when that happened.
   */
  @BeforeEach
  void auditOutputsOfThisContext() {
    if (org.slf4j.LoggerFactory.getILoggerFactory() instanceof ch.qos.logback.classic.LoggerContext ctx
        && !(ctx.getLogger(com.winllc.dsp.audit.AuditLog.LOGGER).getAppender("ENS_AUDIT_FILE") instanceof ch.qos.logback.core.FileAppender<?> file
            && AUDIT_FILE.toAbsolutePath().toString().equals(file.getFile()))) {
      new com.winllc.dsp.audit.AuditOutputs(auditProperties);
    }
  }

  @Autowired MockMvc mvc;
  @Autowired JsonMapper mapper;
  /** The sessions kept in the shared database (when there is one). */
  @Autowired ObjectProvider<JdbcIndexedSessionRepository> sharedSessions;
  @Autowired ConfigStore store;
  @Autowired EmbeddedDirectory embedded;
  @Autowired com.winllc.dsp.service.EntryListCache entryLists;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) throws IOException {
    registry.add("portal.directory-mode", () -> "memory");
    registry.add("portal.data-dir", () -> tempDir());
    registry.add("portal.seed-demo-config", () -> "true");
    // As deployed behind the web proxy: X-Forwarded-* handled by Spring's ForwardedHeaderFilter.
    registry.add("server.forward-headers-strategy", () -> "framework");
    registry.add("ens.audit.file", AUDIT_FILE::toString);
  }

  private static String tempDir() {
    try {
      return Files.createTempDirectory("dsp-test").toString();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Answers like Active Directory for {@code dn}'s {@code attribute}: {@code size} values per range
   * ({@code member;range=0-1499}), and the rest when asked for {@code member;range=N-*}, the last
   * range ending in "-*".
   */
  protected void answerInRanges(String dn, String attribute, int size) {
    String prefix = attribute.toLowerCase(java.util.Locale.ROOT) + ";range=";
    embedded.intercept(new com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest request) {
        java.util.List<String> attrs = new java.util.ArrayList<>();
        int start = 0;
        for (String a : request.getRequest().getAttributeList()) {
          String l = a.toLowerCase(java.util.Locale.ROOT);
          if (l.startsWith(prefix)) {
            start = Integer.parseInt(l.substring(prefix.length(), l.indexOf('-')));
            attrs.add(attribute);
          } else {
            attrs.add(a);
          }
        }
        com.unboundid.ldap.sdk.SearchRequest copy = request.getRequest().duplicate();
        copy.setAttributes(attrs);
        request.setRequest(copy);
        request.setProperty("rangeStart", start);
      }

      @Override
      public void processSearchEntry(com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchEntry entry) {
        var e = entry.getSearchEntry();
        if (!com.winllc.dsp.ldap.Dns.equal(e.getDN(), dn) || !e.hasAttribute(attribute)) return;
        int start = entry.getProperty("rangeStart") instanceof Integer i ? i : 0;
        String[] values = e.getAttributeValues(attribute);
        int end = Math.min(values.length, start + size);
        com.unboundid.ldap.sdk.Entry copy = e.duplicate();
        copy.removeAttribute(attribute);
        copy.addAttribute(attribute + ";range=" + start + "-" + (end >= values.length ? "*" : String.valueOf(end - 1)),
            java.util.Arrays.copyOfRange(values, start, end));
        entry.setSearchEntry(copy);
      }
    });
  }

  @BeforeEach
  void resetState() throws IOException {
    TestLicensing.use(TestLicenses.full());
    embedded.reset();
    // Lists kept from before the reset are of another directory.
    entryLists.clear();
    DemoConfigSeeder.DemoConfig demo = DemoConfigSeeder.load(mapper);
    store.update(d -> {
      DemoConfigSeeder.apply(demo, d);
      d.customSchema = CustomSchema.empty();
      d.schemaCache = null;
      return null;
    });
  }

  /** The session cookie of Spring Session (the shared database). */
  static final String SESSION_COOKIE = "DSP_SESSION";

  static String q(String dn) {
    // Encode like the browser's encodeURIComponent (spaces as %20, not "+").
    return "?dn=" + java.net.URLEncoder.encode(dn, StandardCharsets.UTF_8).replace("+", "%20");
  }

  /**
   * An authenticated client. URLs are used verbatim (query strings must already be encoded). Its
   * session is the container's, or with the shared database (Spring Session) the session cookie.
   */
  final class Client {
    final MockHttpSession session;
    final JsonNode user;
    private Cookie cookie;

    Client(MockHttpSession session, Cookie cookie, JsonNode user) {
      this.session = session;
      this.cookie = cookie;
      this.user = user;
    }

    Client(MockHttpSession session, JsonNode user) {
      this(session, null, user);
    }

    /** An attribute of the client's session, in the container or in the shared database. */
    Object sessionAttribute(String name) {
      if (session != null) return session.getAttribute(name);
      String id = new String(Base64.getDecoder().decode(cookie.getValue()), StandardCharsets.UTF_8);
      Session shared = sharedSessions.getObject().findById(id);
      return shared == null ? null : shared.getAttribute(name);
    }

    MvcResult send(MockHttpServletRequestBuilder req) throws Exception {
      if (session != null) req.session(session);
      if (cookie != null) req.cookie(cookie);
      MvcResult r = mvc.perform(req).andReturn();
      Cookie set = r.getResponse().getCookie(SESSION_COOKIE);
      if (session == null && set != null) cookie = set.getMaxAge() == 0 ? null : set;
      return r;
    }

    MvcResult get(String url) throws Exception {
      return send(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(java.net.URI.create(url)));
    }

    MvcResult post(String url, Object body) throws Exception {
      return send(json(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(java.net.URI.create(url)), body));
    }

    MvcResult put(String url, Object body) throws Exception {
      return send(json(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(java.net.URI.create(url)), body));
    }

    MvcResult del(String url) throws Exception {
      return send(delete(java.net.URI.create(url)).header("X-DSP-Request", "1"));
    }
  }

  MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder req, Object body) throws Exception {
    return req.header("X-DSP-Request", "1").contentType(MediaType.APPLICATION_JSON)
        .content(body instanceof String s ? s : mapper.writeValueAsString(body == null ? Map.of() : body));
  }

  Client login(String username) throws Exception {
    MvcResult r = mvc.perform(json(post("/api/auth/login"), Map.of("username", username, "password", "password"))).andReturn();
    if (r.getResponse().getStatus() != 200) {
      throw new AssertionError("login failed for " + username + ": " + r.getResponse().getContentAsString());
    }
    return new Client((MockHttpSession) r.getRequest().getSession(false), r.getResponse().getCookie(SESSION_COOKIE), body(r).get("user"));
  }

  /**
   * The value of a request that may run as a background job: a 200 body as is, or for a 202 the
   * job's result once it has finished.
   */
  JsonNode awaitResult(Client c, MvcResult r) throws Exception {
    if (status(r) != 202) {
      if (status(r) != 200) throw new AssertionError(status(r) + ": " + r.getResponse().getContentAsString());
      return body(r);
    }
    String id = body(r).get("job").get("id").asString();
    for (int i = 0; i < 600; i++) {
      JsonNode job = body(c.get("/api/jobs/" + id));
      String st = job.get("status").asString();
      if (st.equals("succeeded")) return body(c.get("/api/jobs/" + id + "/result")).get("result");
      if (st.equals("failed") || st.equals("cancelled")) throw new AssertionError("job " + st + ": " + job);
      Thread.sleep(50);
    }
    throw new AssertionError("job did not finish");
  }

  JsonNode body(MvcResult r) throws Exception {
    String s = r.getResponse().getContentAsString();
    return s.isEmpty() ? mapper.nullNode() : mapper.readTree(s);
  }

  static int status(MvcResult r) {
    return r.getResponse().getStatus();
  }

  MvcResult anonymous(MockHttpServletRequestBuilder req) throws Exception {
    return mvc.perform(req).andReturn();
  }

  static MockHttpServletRequestBuilder anonGet(String url) {
    return get(url);
  }

  static MockHttpServletRequestBuilder anonPut(String url) {
    return put(url);
  }
}
