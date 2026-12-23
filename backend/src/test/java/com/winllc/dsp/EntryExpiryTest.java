package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.Attribute;
import com.unboundid.ldap.sdk.Control;
import com.unboundid.ldap.sdk.Entry;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.unboundid.ldap.sdk.SearchRequest;
import com.unboundid.ldap.sdk.controls.SimplePagedResultsControl;
import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.expiry.EntryExpiryService;
import com.winllc.dsp.ldap.Directories;
import com.winllc.dsp.service.EntryService;
import com.winllc.dsp.webhooks.WebhookService;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.mockito.Mockito;
import com.winllc.dsp.ldap.EmbeddedDirectory;
import com.winllc.dsp.model.FormDefinition;
import com.winllc.dsp.model.FormField;
import com.winllc.dsp.service.Mailer;
import com.winllc.dsp.service.RecordingMailSender;
import java.net.URI;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mail.MailSendException;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Entry expiry: a date field, the sponsor told before the end date (mail, the entry.expiring
 * event, the audit), and the sponsor extending the entry within the definition's limit.
 */
class EntryExpiryTest extends ApiTestSupport {
  static final String CAROL = "uid=carol,ou=people," + B;
  static final LocalDate TODAY = LocalDate.of(2026, 11, 25);

  @Autowired EntryExpiryService expiry;
  @Autowired io.micrometer.core.instrument.MeterRegistry meters;
  @Autowired Mailer mailer;
  @Autowired com.winllc.dsp.service.LoginThrottle throttle;
  @Autowired EntryService entries;
  @Autowired Directories directories;
  @Autowired WebhookService webhooks;
  @Autowired AuditLog audit;
  @Autowired Cluster cluster;

  @org.junit.jupiter.api.BeforeEach
  void noLockouts() {
    // Other tests lock users out on purpose (AuditLogTest: carol); a negative window drops every count.
    throttle.sweep(-1);
  }

  @AfterEach
  void realClock() {
    expiry.useClock(Clock.systemUTC());
  }

  /** The person form gains an end date (carLicense here: any string attribute). */
  void addEndDate() {
    store.update(d -> {
      List<FormDefinition> forms = new ArrayList<>();
      for (FormDefinition f : d.forms) {
        if (!f.id().equals("form-person")) {
          forms.add(f);
          continue;
        }
        List<FormField> fields = new ArrayList<>(f.fields());
        fields.add(new FormField("f-end", "carLicense", "Ends on", null, "text", false, false, false, false, "date", null, null, null, null,
            null, "Organization", null));
        forms.add(new FormDefinition(f.id(), f.name(), f.description(), f.objectClasses(), f.rdnAttribute(), fields, f.createdAt(),
            f.updatedAt()));
      }
      d.forms = forms;
      return null;
    });
  }

  Map<String, Object> staffInput() throws Exception {
    JsonNode d = body(login("admin").get("/api/admin/definitions")).valueStream().filter(x -> x.get("id").asString().equals("def-staff"))
        .findFirst().orElseThrow();
    @SuppressWarnings("unchecked")
    Map<String, Object> in = new HashMap<>(mapper.convertValue(d, Map.class));
    in.keySet().removeAll(List.of("id", "createdAt", "updatedAt"));
    return in;
  }

  void setAlice(String end) throws Exception {
    URI url = URI.create(embedded.url());
    try (LDAPConnection c = new LDAPConnection(url.getHost(), url.getPort(), EmbeddedDirectory.SERVICE_DN, EmbeddedDirectory.SERVICE_PASSWORD)) {
      c.modify(ALICE, new Modification(ModificationType.REPLACE, "carLicense", end),
          new Modification(ModificationType.REPLACE, "manager", CAROL));
    }
  }

  LDAPConnection connection() throws LDAPException {
    URI url = URI.create(embedded.url());
    return new LDAPConnection(url.getHost(), url.getPort(), EmbeddedDirectory.SERVICE_DN, EmbeddedDirectory.SERVICE_PASSWORD);
  }

  /** Staff entries end on carLicense, sponsored by their manager, told 7 days ahead; today is TODAY. */
  void staffEndOnADate() throws Exception {
    addEndDate();
    Map<String, Object> def = staffInput();
    def.put("expiry", Map.of("dateAttribute", "carLicense", "sponsorAttribute", "manager", "warnDays", 7, "maxExtensionDays", 30));
    MvcResult saved = login("admin").put("/api/admin/definitions/def-staff", def);
    assertThat(status(saved)).as(saved.getResponse().getContentAsString()).isEqualTo(200);
    expiry.useClock(Clock.fixed(Instant.parse("2026-11-25T08:00:00Z"), ZoneOffset.UTC));
  }

  /** {@code n} contractors, Temp 1 to Temp n, ending on {@code end}, sponsored by Carol. */
  void contractors(int n, LocalDate end) throws LDAPException {
    try (LDAPConnection c = connection()) {
      for (int i = 1; i <= n; i++) {
        c.add(new Entry("uid=temp" + i + ",ou=people," + B, new Attribute("objectClass", "top", "person", "organizationalPerson", "inetOrgPerson"),
            new Attribute("uid", "temp" + i), new Attribute("cn", "Temp " + i), new Attribute("sn", "Temp"),
            new Attribute("carLicense", end.toString()), new Attribute("manager", CAROL)));
      }
    }
  }

  /** Searches of the end date answered at most so many entries at a time. */
  final AtomicInteger limited = new AtomicInteger();

  /**
   * As Active Directory (MaxPageSize) and OpenLDAP (sizelimit) do, a directory that answers
   * searches of the end date with at most {@code n} entries at a time: a search in pages gets pages
   * of {@code n}, one without stops at {@code n}.
   */
  InMemoryOperationInterceptor answeringAtMost(int n) {
    return new InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(InMemoryInterceptedSearchRequest request) throws LDAPException {
        if (!request.getRequest().getFilter().toString().toLowerCase(Locale.ROOT).contains("carlicense")) return;
        limited.incrementAndGet();
        SearchRequest r = request.getRequest().duplicate();
        Control c = r.getControl(SimplePagedResultsControl.PAGED_RESULTS_OID);
        if (c != null) {
          SimplePagedResultsControl paged = new SimplePagedResultsControl(c.getOID(), c.isCritical(), c.getValue());
          r.replaceControl(new SimplePagedResultsControl(Math.min(paged.getSize(), n), paged.getCookie(), c.isCritical()));
        } else {
          r.setSizeLimit(r.getSizeLimit() == 0 ? n : Math.min(r.getSizeLimit(), n));
        }
        request.setRequest(r);
      }
    };
  }

  @Test
  void everyEntryEndingSoonIsNoticedWhenTheDirectoryAnswersAtMost100AtATime() throws Exception {
    staffEndOnADate();
    contractors(250, TODAY.plusDays(3));
    AtomicInteger sponsorReads = new AtomicInteger();
    InMemoryOperationInterceptor atMost100 = answeringAtMost(100);
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(InMemoryInterceptedSearchRequest request) throws LDAPException {
        // A sponsor's address is read with a search based at their entry.
        if (request.getRequest().getBaseDN().equalsIgnoreCase(CAROL)) sponsorReads.incrementAndGet();
        atMost100.processSearchRequest(request);
      }
    });

    EntryExpiryService.Run run = expiry.run();

    // Before: the run read the first 100, noticed those, and said nothing of the rest.
    assertThat(run.notified()).isEqualTo(250);
    // The directory answered the run 100 entries at a time: three pages at least.
    assertThat(limited.get()).isGreaterThanOrEqualTo(3);
    assertThat(run.failed()).isZero();
    assertThat(run.incomplete()).isZero();
    // Carol's address is read once for the run, not once per entry she sponsors.
    assertThat(sponsorReads.get()).isEqualTo(1);
    // Carol's list of the entries she sponsors is read in pages too.
    assertThat(body(login("carol").get("/api/sponsored"))).hasSize(250);
  }

  @Test
  void aNoticeThatFailsDoesNotStopTheOthers() throws Exception {
    staffEndOnADate();
    contractors(5, TODAY.plusDays(2));
    // Something unexpected goes wrong while one of the notices is sent. (A mail server that fails is
    // not this case: the real Mailer answers false for it, see the next test.)
    Mailer failing = Mockito.mock(Mailer.class);
    Mockito.when(failing.send(Mockito.anyList(), Mockito.anyString(), Mockito.anyString())).thenAnswer(call -> {
      if (call.<String>getArgument(1).startsWith("Temp 3 ")) throw new IllegalStateException("Connection reset");
      return true;
    });
    EntryExpiryService withFailingMail = new EntryExpiryService(store, entries, directories, failing, webhooks, audit, cluster);
    withFailingMail.useClock(Clock.fixed(Instant.parse("2026-11-25T08:00:00Z"), ZoneOffset.UTC));

    EntryExpiryService.Run run = withFailingMail.run();

    // Before: the run stopped at the failure, and the entries after it were not noticed until the next day.
    Mockito.verify(failing, Mockito.times(5)).send(Mockito.anyList(), Mockito.anyString(), Mockito.anyString());
    assertThat(run.failed()).isEqualTo(1);
    assertThat(run.notified()).isEqualTo(4);
    assertThat(run.mailed()).isEqualTo(4);
  }

  /**
   * P2-TEST-11: the mail server drops the connection while one of the notices is sent, with the
   * real Mailer and mail switched on. That is not a failed notice: its event and its audit record
   * still go out and say the sponsor was not mailed, the others are mailed, and the next day's
   * run mails her again (the entry is still within its warning days).
   */
  @Test
  void aMailServerThatFailsForOneNoticeLeavesThatOneUnmailed() throws Exception {
    staffEndOnADate();
    contractors(5, TODAY.plusDays(2));
    RecordingMailSender server = new RecordingMailSender();
    server.failWith(m -> {
      try {
        return m.getSubject().startsWith("Temp 3 ") ? new MailSendException("Connection reset") : null;
      } catch (jakarta.mail.MessagingException e) {
        throw new IllegalStateException(e);
      }
    });
    EntryExpiryService withMail = new EntryExpiryService(store, entries, directories, server.mailer("portal@example.test"), webhooks, audit, cluster);
    withMail.useClock(Clock.fixed(Instant.parse("2026-11-25T08:00:00Z"), ZoneOffset.UTC));

    EntryExpiryService.Run run = withMail.run();

    assertThat(run.notified()).isEqualTo(5);
    assertThat(run.mailed()).isEqualTo(4);
    assertThat(run.failed()).isZero();
    assertThat(server.sent).hasSize(4);
    for (jakarta.mail.internet.MimeMessage m : server.sent) {
      assertThat(m.getAllRecipients()).extracting(Object::toString).containsExactly("carol@example.com");
      assertThat(m.getSubject()).doesNotStartWith("Temp 3 ").endsWith(" ends in 2 days");
    }
    List<String> notices = auditOutputOfThisTest().lines().filter(l -> l.contains("\"action\":\"entry.expiring\"")).toList();
    assertThat(notices).hasSize(5);
    assertThat(notices).filteredOn(l -> l.contains("uid=temp3,")).singleElement().asString().contains("\"mailed\":false");
    assertThat(notices).filteredOn(l -> !l.contains("uid=temp3,")).hasSize(4).allMatch(l -> l.contains("\"mailed\":true"));

    // The server is back the next day: the run mails the sponsor of every entry again, Temp 3's too.
    server.failWith(m -> null);
    server.sent.clear();
    withMail.useClock(Clock.fixed(Instant.parse("2026-11-26T08:00:00Z"), ZoneOffset.UTC));
    assertThat(withMail.run().mailed()).isEqualTo(5);
    assertThat(server.sent).extracting(m -> m.getSubject()).contains("Temp 3 ends in 1 day");
  }

  @Test
  void sponsorsAreToldAndExtendTheirEntriesWithinTheLimit() throws Exception {
    addEndDate();
    Client admin = login("admin");
    // The date field must be a date, the sponsor a DN field.
    Map<String, Object> def = staffInput();
    def.put("expiry", Map.of("dateAttribute", "title", "sponsorAttribute", "manager"));
    assertThat(status(admin.put("/api/admin/definitions/def-staff", def))).isEqualTo(400);
    def.put("expiry", Map.of("dateAttribute", "carLicense", "sponsorAttribute", "manager", "warnDays", 7, "maxExtensionDays", 30));
    MvcResult saved = admin.put("/api/admin/definitions/def-staff", def);
    assertThat(status(saved)).as(saved.getResponse().getContentAsString()).isEqualTo(200);

    expiry.useClock(Clock.fixed(Instant.parse("2026-11-25T08:00:00Z"), ZoneOffset.UTC));
    setAlice(TODAY.plusDays(3).toString());

    mailer.clear();
    EntryExpiryService.Run run = expiry.run();
    assertThat(run.notified()).isEqualTo(1);
    assertThat(mailer.recent()).hasSize(1);
    Mailer.Sent sent = mailer.recent().get(0);
    assertThat(sent.to()).containsExactly("carol@example.com");
    assertThat(sent.subject()).contains("in 3 days");
    assertThat(auditOutputOfThisTest()).contains("\"action\":\"entry.expiring\"");
    // Ten days away: not yet.
    setAlice(TODAY.plusDays(10).toString());
    assertThat(expiry.run().notified()).isZero();
    setAlice(TODAY.plusDays(3).toString());

    // Carol sponsors Alice; Alice sponsors nobody.
    Client carol = login("carol");
    // One plain search, not a paged scan that waits behind long reads for a permit (P2-ENT-03).
    long scans = meters.find("ens.dsp.ldap.operation").tag("operation", "scan").timers().stream()
        .mapToLong(io.micrometer.core.instrument.Timer::count).sum();
    JsonNode mine = body(carol.get("/api/sponsored"));
    assertThat(meters.find("ens.dsp.ldap.operation").tag("operation", "scan").timers().stream()
        .mapToLong(io.micrometer.core.instrument.Timer::count).sum() - scans).isZero();
    assertThat(mine).hasSize(1);
    assertThat(mine.get(0).get("dn").asString()).isEqualToIgnoringCase(ALICE);
    assertThat(mine.get(0).get("daysLeft").asLong()).isEqualTo(3);
    assertThat(body(login("alice").get("/api/sponsored"))).isEmpty();

    Map<String, Object> renew = new HashMap<>(Map.of("definitionId", "def-staff", "dn", ALICE));
    renew.put("date", TODAY.plusDays(31).toString());
    assertThat(status(carol.post("/api/sponsored/renew", renew))).as("past the limit").isEqualTo(400);
    renew.put("date", TODAY.plusDays(1).toString());
    assertThat(status(carol.post("/api/sponsored/renew", renew))).as("never shortened").isEqualTo(409);
    renew.put("date", TODAY.plusDays(30).toString());
    assertThat(status(login("alice").post("/api/sponsored/renew", renew))).as("not the sponsor").isEqualTo(403);
    MvcResult ok = carol.post("/api/sponsored/renew", renew);
    assertThat(status(ok)).as(ok.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(body(ok).get("endDate").asString()).isEqualTo(TODAY.plusDays(30).toString());
    JsonNode entry = body(admin.get("/api/directories/def-staff/entry" + q(ALICE)));
    assertThat(entry.toString()).contains(TODAY.plusDays(30).toString());
    assertThat(auditOutputOfThisTest()).contains("\"via\":\"sponsor-renewal\"");
    // Thirty days away now: no notice.
    mailer.clear();
    assertThat(expiry.run().notified()).isZero();
  }

  /**
   * P2-ENT-10: a renewal added its date and removed the one it had read, as two value-level
   * changes; the removal of a value that is no longer there does nothing, so of two renewals from
   * the same date both took effect and the entry had two end dates (carLicense takes several).
   */
  @Test
  void ofTwoRenewalsAtOnceTheSecondIsRefused() throws Exception {
    staffEndOnADate();
    setAlice(TODAY.plusDays(3).toString());
    Client carol = login("carol");
    // Another renewal lands between this one's read of the entry and its write.
    java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean();
    embedded.intercept(new com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor() {
      @Override
      public void processModifyRequest(com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyRequest request) throws LDAPException {
        if (!com.winllc.dsp.ldap.Dns.equal(request.getRequest().getDN(), ALICE) || !once.compareAndSet(false, true)) return;
        try (LDAPConnection c = connection()) {
          c.modify(ALICE, new Modification(ModificationType.REPLACE, "carLicense", TODAY.plusDays(20).toString()));
        }
      }
    });
    MvcResult second;
    try {
      second = carol.post("/api/sponsored/renew", Map.of("definitionId", "def-staff", "dn", ALICE, "date", TODAY.plusDays(25).toString()));
    } finally {
      embedded.intercept(null);
    }
    assertThat(once).isTrue();
    assertThat(status(second)).as(second.getResponse().getContentAsString()).isEqualTo(409);
    try (LDAPConnection c = connection()) {
      assertThat(c.getEntry(ALICE, "carLicense").getAttributeValues("carLicense")).containsExactly(TODAY.plusDays(20).toString());
    }
    // Asked again, from what is there now, it is extended; an entry left with two dates by the
    // earlier releases gets the one.
    try (LDAPConnection c = connection()) {
      c.modify(ALICE, new Modification(ModificationType.ADD, "carLicense", TODAY.plusDays(21).toString()));
    }
    MvcResult again = carol.post("/api/sponsored/renew", Map.of("definitionId", "def-staff", "dn", ALICE, "date", TODAY.plusDays(25).toString()));
    assertThat(status(again)).as(again.getResponse().getContentAsString()).isEqualTo(200);
    try (LDAPConnection c = connection()) {
      assertThat(c.getEntry(ALICE, "carLicense").getAttributeValues("carLicense")).containsExactly(TODAY.plusDays(25).toString());
    }
  }
}
