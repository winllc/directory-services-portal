package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.unboundid.ldif.LDIFReader;
import com.winllc.dsp.integration.IntegrationProperties;
import com.winllc.dsp.transfer.Csv;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/** CSV and LDIF export and import, and bulk membership changes. */
class TransferTest extends ApiTestSupport {
  static final String ENGINEERING = "cn=engineering,ou=groups," + B;

  @Autowired IntegrationProperties props;
  @Autowired com.winllc.dsp.ldap.LdapDirectory directory;

  @AfterEach
  void limits() {
    props.getTransfer().setImportMaxRows(5000);
    props.getTransfer().setImportMaxBytes(5 * 1024 * 1024);
    props.getTransfer().setExportMaxEntries(10_000);
  }

  private MvcResult importFile(Client c, String url, String contentType, String text) throws Exception {
    return c.send(post(URI.create(url)).header("X-DSP-Request", "1").contentType(contentType).content(text.getBytes(StandardCharsets.UTF_8)));
  }

  private JsonNode imported(Client c, String url, String contentType, String text) throws Exception {
    return awaitResult(c, importFile(c, url, contentType, text));
  }

  private List<String> actions(Client admin, String action) throws Exception {
    List<String> out = new ArrayList<>();
    body(admin.get("/api/admin/audit?action=" + action + "&pageSize=200")).get("events").forEach(e -> out.add(e.get("target").get("id").asString()));
    return out;
  }

  @Test
  void exportsSearchResultsAsCsvWithAFormulaGuard() throws Exception {
    Client admin = login("admin");
    assertThat(status(admin.put("/api/directories/staff/entry" + q(ALICE), Map.of("values", Map.of("title", "=HYPERLINK(\"http://x\")"))))).isEqualTo(200);
    MvcResult r = admin.post("/api/directories/staff/export?format=csv", null);
    assertThat(status(r)).isEqualTo(200);
    assertThat(r.getResponse().getHeader("Content-Disposition")).startsWith("attachment").contains("staff-").contains(".csv");
    assertThat(r.getResponse().getContentType()).startsWith("text/csv");
    String csv = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
    assertThat(csv).startsWith(Csv.BOM + "dn,uid,");
    assertThat(csv).doesNotContainIgnoringCase("userPassword").doesNotContain("\n=").doesNotContain(",=");
    assertThat(csv).contains("\"'=HYPERLINK(\"\"http://x\"\")\"");
    int rows = csv.split("\r\n").length - 1;
    assertThat(Integer.parseInt(r.getResponse().getHeader("X-DSP-Export-Count"))).isEqualTo(rows).isGreaterThan(3);
    // A search narrows the export.
    String one = admin.post("/api/directories/staff/export?q=alice", null).getResponse().getContentAsString(StandardCharsets.UTF_8);
    assertThat(one.split("\r\n")).hasSize(2);
    assertThat(actions(admin, "data.exported")).contains("def-staff");
    // Readers export; people without access don't.
    Client alice = login("alice");
    assertThat(status(alice.post("/api/directories/devices/export", null))).isEqualTo(200);
    assertThat(status(alice.post("/api/directories/partners/export", null))).isEqualTo(403);
  }

  @Test
  void exportsNeedTheCsrfHeader() throws Exception {
    Client admin = login("admin");
    long before = actions(admin, "data.exported").stream().filter("def-staff"::equals).count();
    // What another site could send with the victim's cookie: a link or image (GET), or a form post
    // (no custom header). Neither exports, and nothing is recorded as exported.
    assertThat(status(admin.get("/api/directories/staff/export?format=csv"))).isEqualTo(405);
    assertThat(status(admin.get("/api/directories/groups/members/export" + q(ENGINEERING)))).isEqualTo(405);
    for (String url : List.of("/api/directories/staff/export", "/api/directories/groups/members/export" + q(ENGINEERING))) {
      MvcResult r = admin.send(post(URI.create(url)).header("Origin", "https://attacker.example").header("Sec-Fetch-Site", "cross-site")
          .contentType("application/x-www-form-urlencoded").content("format=csv"));
      assertThat(status(r)).as(url).isEqualTo(403);
      assertThat(r.getResponse().getContentAsString()).doesNotContain("uid=");
    }
    assertThat(actions(admin, "data.exported").stream().filter("def-staff"::equals).count()).isEqualTo(before);
    // The portal's own request (with the header) works.
    assertThat(status(admin.post("/api/directories/staff/export?format=csv", null))).isEqualTo(200);
    assertThat(actions(admin, "data.exported").stream().filter("def-staff"::equals).count()).isEqualTo(before + 1);
  }

  @Test
  void exportsLdifThatReadsBack() throws Exception {
    Client admin = login("admin");
    MvcResult r = admin.post("/api/directories/devices/export?format=ldif", null);
    assertThat(r.getResponse().getHeader("Content-Disposition")).contains(".ldif");
    String ldif = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
    int count = 0;
    try (LDIFReader reader = new LDIFReader(new ByteArrayInputStream(ldif.getBytes(StandardCharsets.UTF_8)))) {
      for (var e = reader.readEntry(); e != null; e = reader.readEntry()) {
        assertThat(e.getDN()).endsWith("ou=devices," + B);
        assertThat(e.hasAttribute("objectClass")).isTrue();
        count++;
      }
    }
    assertThat(count).isEqualTo(Integer.parseInt(r.getResponse().getHeader("X-DSP-Export-Count"))).isPositive();
  }

  /**
   * The export writes the dn through the formula guard like every cell, so a DN that holds ";="
   * carries an apostrophe in the file. The import took the dn cell as it stood and looked for an
   * entry of that name: an export could not be imported again (P2-ENT-06, found in review).
   */
  @Test
  void anExportedDnThatNeededAGuardIsFoundAgainOnImport() throws Exception {
    Client admin = login("admin");
    String dn = "cn=LT\\;=77,ou=devices," + B;
    assertThat(status(admin.post("/api/directories/devices/entries", Map.of("values",
        Map.of("cn", "LT;=77", "acmeDeviceSerial", "SN-GUARD", "acmeDeviceType", "Laptop", "acmeDeviceStatus", "In stock"))))).isEqualTo(201);
    String csv = admin.post("/api/directories/devices/export", null).getResponse().getContentAsString(StandardCharsets.UTF_8);
    assertThat(csv).contains("cn=LT\\;'=77,ou=devices");

    JsonNode run = imported(admin, "/api/directories/devices/import", "text/csv", csv);
    assertThat(run.get("failed").asInt()).as(run.toString()).isZero();
    assertThat(run.get("created").asInt()).isZero();
    assertThat(run.get("unchanged").asInt()).isEqualTo(run.get("rows").size());
    assertThat(status(admin.del("/api/directories/devices/entry" + q(dn)))).isIn(200, 204);
  }

  @Test
  void importsCsvWithADryRunFirst() throws Exception {
    Client admin = login("admin");
    String csv = admin.post("/api/directories/devices/export", null).getResponse().getContentAsString(StandardCharsets.UTF_8);
    List<List<String>> lines = new ArrayList<>();
    Csv.parse(csv, 1000, new boolean[1]).forEach(rec -> lines.add(new ArrayList<>(rec.cells())));
    // Change one device's asset tag, add a new device (no dn: named by its cn), and a bad row.
    List<String> cols = lines.get(0);
    lines.get(1).set(cols.indexOf("acmeAssetTag"), "TAG-CHANGED");
    List<String> fresh = new ArrayList<>(java.util.Collections.nCopies(cols.size(), ""));
    fresh.set(cols.indexOf("cn"), "LT-7777");
    fresh.set(cols.indexOf("acmeDeviceSerial"), "SN-7777");
    fresh.set(cols.indexOf("acmeDeviceType"), "Laptop");
    fresh.set(cols.indexOf("acmeDeviceStatus"), "In stock");
    lines.add(fresh);
    List<String> bad = new ArrayList<>(fresh);
    bad.set(cols.indexOf("cn"), "LT-8888");
    bad.set(cols.indexOf("acmeDeviceType"), "Toaster");
    lines.add(bad);
    StringBuilder out = new StringBuilder();
    lines.forEach(l -> Csv.row(out, l));
    String file = out.toString();

    int importsBefore = actions(admin, "data.imported").size();
    JsonNode dry = imported(admin, "/api/directories/devices/import?dryRun=true", "text/csv", file);
    assertThat(dry.get("dryRun").asBoolean()).isTrue();
    assertThat(dry.get("created").asInt()).isEqualTo(1);
    assertThat(dry.get("updated").asInt()).isEqualTo(1);
    assertThat(dry.get("failed").asInt()).isEqualTo(1);
    assertThat(dry.get("unchanged").asInt()).isEqualTo(lines.size() - 4);
    JsonNode badRow = dry.get("rows").get(lines.size() - 2);
    assertThat(badRow.get("operation").asString()).isEqualTo("error");
    assertThat(badRow.get("details").toString()).contains("Toaster");
    assertThat(dry.get("rows").get(0).get("attributes").toString()).contains("acmeAssetTag");
    // Nothing was written.
    assertThat(status(admin.get("/api/directories/devices/entry" + q("cn=LT-7777,ou=devices," + B)))).isEqualTo(404);
    assertThat(actions(admin, "data.imported")).hasSize(importsBefore);

    JsonNode run = imported(admin, "/api/directories/devices/import", "text/csv", file);
    assertThat(run.get("created").asInt()).isEqualTo(1);
    assertThat(run.get("updated").asInt()).isEqualTo(1);
    assertThat(status(admin.get("/api/directories/devices/entry" + q("cn=LT-7777,ou=devices," + B)))).isEqualTo(200);
    String changedDn = run.get("rows").get(0).get("dn").asString();
    JsonNode changed = body(admin.get("/api/directories/devices/entry" + q(changedDn)));
    assertThat(changed.get("attributes").get("acmeassettag").get(0).asString()).isEqualTo("TAG-CHANGED");
    // Audited per entry, and the import as a whole.
    assertThat(actions(admin, "entry.create")).contains("cn=LT-7777,ou=devices," + B);
    assertThat(actions(admin, "entry.update")).contains(changedDn);
    assertThat(actions(admin, "data.imported")).hasSize(importsBefore + 1).first().isEqualTo("def-devices");
    // An exported file imports unchanged.
    String again = admin.post("/api/directories/devices/export", null).getResponse().getContentAsString(StandardCharsets.UTF_8);
    JsonNode same = imported(admin, "/api/directories/devices/import?dryRun=true", "text/csv", again);
    assertThat(same.get("unchanged").asInt()).isEqualTo(same.get("total").asInt());
  }

  @Test
  void importedEntriesNameTheRequestAndFailedRowsAreAWarning() throws Exception {
    Client admin = login("admin");
    // One good row, one the schema refuses (an unknown device type).
    String file = "cn,acmeDeviceSerial,acmeDeviceType,acmeDeviceStatus\r\nLT-6161,SN-6161,Laptop,In stock\r\nLT-6162,SN-6162,Toaster,In stock\r\n";
    MvcResult started = admin.send(post(URI.create("/api/directories/devices/import")).header("X-DSP-Request", "1").header("User-Agent", "import-test/1")
        .contentType("text/csv").content(file.getBytes(StandardCharsets.UTF_8)));
    JsonNode run = awaitResult(admin, started);
    assertThat(run.get("created").asInt()).isEqualTo(1);
    assertThat(run.get("failed").asInt()).isEqualTo(1);

    JsonNode imported = body(admin.get("/api/admin/audit?action=data.imported&pageSize=1")).get("events").get(0);
    JsonNode created = null;
    for (JsonNode e : body(admin.get("/api/admin/audit?action=entry.create&pageSize=50")).get("events")) {
      if (e.get("target").get("id").asString().equals("cn=LT-6161,ou=devices," + B)) created = e;
    }
    assertThat(created).as("entry.create for the imported entry").isNotNull();
    // The entry's event names where the import came from, as the import's own event does (INF-07):
    // the job ran on another thread, where these were missing.
    assertThat(created.get("source").isObject()).as("source of %s", created).isTrue();
    assertThat(created.get("source").get("userAgent").asString()).isEqualTo("import-test/1");
    assertThat(created.get("source").get("ip").asString()).isNotBlank();
    assertThat(created.get("requestId").asString()).isNotBlank().isEqualTo(imported.get("requestId").asString());
    assertThat(created.get("session").asString()).isNotBlank().isEqualTo(imported.get("session").asString());
    assertThat(created.get("actor").get("id").asString()).isEqualTo(imported.get("actor").get("id").asString());
    // An import with failed rows is a warning with the count, not a plain success (INF-08). The
    // outcome stays "success": the other rows were written, and the schema has three outcomes.
    assertThat(imported.get("outcome").asString()).isEqualTo("success");
    assertThat(imported.get("severity").asString()).isEqualTo("warning");
    assertThat(imported.get("reason").asString()).isEqualTo("1 of 2 rows failed");
    assertThat(imported.get("details").get("failed").asInt()).isEqualTo(1);

    // A clean import is still a plain success.
    String clean = "cn,acmeDeviceSerial,acmeDeviceType,acmeDeviceStatus\r\nLT-6163,SN-6163,Laptop,In stock\r\n";
    assertThat(imported(admin, "/api/directories/devices/import", "text/csv", clean).get("failed").asInt()).isZero();
    JsonNode cleanEvent = body(admin.get("/api/admin/audit?action=data.imported&pageSize=1")).get("events").get(0);
    assertThat(cleanEvent.get("severity").asString()).isNotEqualTo("warning");
    assertThat(cleanEvent.get("reason") == null || cleanEvent.get("reason").isNull()).isTrue();
  }

  @Test
  void refusesUnknownColumnsOversizedFilesAndReaders() throws Exception {
    Client admin = login("admin");
    MvcResult unknown = importFile(admin, "/api/directories/devices/import", "text/csv", "cn,shoeSize\r\nLT-1,44\r\n");
    assertThat(status(unknown)).isEqualTo(400);
    assertThat(body(unknown).get("error").asString()).contains("shoeSize");

    props.getTransfer().setImportMaxRows(1);
    assertThat(status(importFile(admin, "/api/directories/devices/import", "text/csv", "cn\r\nA\r\nB\r\n"))).isEqualTo(400);
    props.getTransfer().setImportMaxBytes(10);
    assertThat(status(importFile(admin, "/api/directories/devices/import", "text/csv", "cn\r\nLT-123456789\r\n"))).isEqualTo(413);
    props.getTransfer().setImportMaxBytes(5 * 1024 * 1024);

    // alice may read devices, not write them.
    Client alice = login("alice");
    assertThat(status(importFile(alice, "/api/directories/devices/import?dryRun=true", "text/csv", "cn\r\nLT-1\r\n"))).isEqualTo(403);
    // The CSRF header is required.
    MvcResult noHeader = mvc.perform(post("/api/directories/devices/import").session(admin.session).contentType("text/csv").content("cn\r\nX\r\n"))
        .andReturn();
    assertThat(status(noHeader)).isEqualTo(403);
  }

  /**
   * P2-ENT-07: of two values for a field that takes one, the first was imported and the other
   * dropped; neither the dry run nor the import said so.
   */
  @Test
  void anLdifRecordWithTwoValuesForASingleValuedFieldIsRefused() throws Exception {
    Client admin = login("admin");
    String dn = "cn=LT-7001,ou=devices," + B;
    String ldif = "dn: " + dn + "\ncn: LT-7001\nacmeDeviceSerial: SN-7001\nacmeDeviceSerial: SN-7001-B\nacmeDeviceType: Laptop\n"
        + "acmeDeviceStatus: In stock\n";
    JsonNode dry = imported(admin, "/api/directories/devices/import?format=ldif&dryRun=true", "text/plain", ldif);
    assertThat(dry.get("failed").asInt()).isEqualTo(1);
    assertThat(dry.get("rows").get(0).toString()).contains("accepts a single value");
    JsonNode run = imported(admin, "/api/directories/devices/import?format=ldif", "text/plain", ldif);
    assertThat(run.get("created").asInt()).isZero();
    assertThat(run.get("failed").asInt()).isEqualTo(1);
    assertThat(status(admin.get("/api/directories/devices/entry" + q(dn)))).isEqualTo(404);
  }

  /** A file of {@code n} new devices, LT-{@code from+1} onward. */
  private static String devices(int from, int n) {
    StringBuilder file = new StringBuilder("cn,acmeDeviceSerial,acmeDeviceType,acmeDeviceStatus\r\n");
    for (int i = 1; i <= n; i++) file.append("LT-").append(from + i).append(",SN-").append(from + i).append(",Laptop,In stock\r\n");
    return file.toString();
  }

  /**
   * P2-ENT-07: the import's own event was written after the last row only, so an import that was
   * cancelled left entries behind, each with its event, and no record of the import itself.
   */
  @Test
  void anImportThatIsCancelledIsStillOnRecord() throws Exception {
    Client admin = login("admin");
    java.util.concurrent.atomic.AtomicReference<String> job = new java.util.concurrent.atomic.AtomicReference<>();
    java.util.concurrent.CountDownLatch known = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.atomic.AtomicInteger adds = new java.util.concurrent.atomic.AtomicInteger();
    embedded.intercept(new com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor() {
      @Override
      public void processAddResult(com.unboundid.ldap.listener.interceptor.InMemoryInterceptedAddResult result) {
        if (!result.getRequest().getDN().toLowerCase(java.util.Locale.ROOT).startsWith("cn=lt-91") || adds.incrementAndGet() != 3) return;
        try {
          // Cancelled while the third row is being written: the fourth is not tried.
          if (known.await(10, java.util.concurrent.TimeUnit.SECONDS)) admin.post("/api/jobs/" + job.get() + "/cancel", null);
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      }
    });
    try {
      MvcResult started = importFile(admin, "/api/directories/devices/import", "text/csv", devices(9100, 40));
      assertThat(status(started)).isEqualTo(202);
      job.set(body(started).get("job").get("id").asString());
      known.countDown();
      String status = "";
      for (int i = 0; i < 400 && !status.equals("cancelled") && !status.equals("succeeded") && !status.equals("failed"); i++) {
        Thread.sleep(50);
        status = body(admin.get("/api/jobs/" + job.get())).get("status").asString();
      }
      assertThat(status).isEqualTo("cancelled");
    } finally {
      embedded.intercept(null);
    }
    assertThat(status(admin.get("/api/directories/devices/entry" + q("cn=LT-9103,ou=devices," + B)))).isEqualTo(200);
    assertThat(status(admin.get("/api/directories/devices/entry" + q("cn=LT-9104,ou=devices," + B)))).isEqualTo(404);
    JsonNode event = body(admin.get("/api/admin/audit?action=data.imported&pageSize=1")).get("events").get(0);
    assertThat(event.get("details").get("stopped").asString()).isEqualTo("cancelled");
    assertThat(event.get("details").get("rows").asInt()).isEqualTo(40);
    assertThat(event.get("details").get("tried").asInt()).isEqualTo(3);
    assertThat(event.get("details").get("created").asInt()).isEqualTo(3);
    assertThat(event.get("severity").asString()).isEqualTo("warning");
    assertThat(event.get("reason").asString()).isEqualTo("Stopped (cancelled) after 3 of 40 rows");
  }

  /**
   * P2-ENT-07: with the directory not answering, every remaining row was still tried, each waiting
   * for the directory in turn, up to the import's limit of rows.
   */
  @Test
  void anImportGivesUpOnADirectoryThatDoesNotAnswer() throws Exception {
    Client admin = login("admin");
    java.util.Set<String> asked = java.util.concurrent.ConcurrentHashMap.newKeySet();
    embedded.intercept(new com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest request)
          throws com.unboundid.ldap.sdk.LDAPException {
        String base = request.getRequest().getBaseDN().toLowerCase(java.util.Locale.ROOT);
        if (!base.startsWith("cn=lt-93")) return;
        asked.add(base);
        throw new com.unboundid.ldap.sdk.LDAPException(com.unboundid.ldap.sdk.ResultCode.UNAVAILABLE, "shutting down");
      }
    });
    JsonNode run;
    try {
      run = imported(admin, "/api/directories/devices/import", "text/csv", devices(9300, 12));
    } finally {
      embedded.intercept(null);
    }
    assertThat(asked).hasSize(5);
    assertThat(run.get("failed").asInt()).isEqualTo(12);
    assertThat(run.get("rows").get(4).get("error").asString()).doesNotContain("Not tried");
    for (int i = 5; i < 12; i++) assertThat(run.get("rows").get(i).get("error").asString()).startsWith("Not tried: the directory did not answer");
    JsonNode event = body(admin.get("/api/admin/audit?action=data.imported&pageSize=1")).get("events").get(0);
    assertThat(event.get("details").get("failed").asInt()).isEqualTo(12);
    assertThat(event.get("details").has("stopped")).isFalse();
  }

  @Test
  void importsLdifEntriesAndRefusesChangeRecords() throws Exception {
    Client admin = login("admin");
    String ldif = """
        dn: cn=LT-5555,ou=devices,dc=example,dc=com
        objectClass: top
        objectClass: acmeDevice
        cn: LT-5555
        acmeDeviceSerial: SN-5555
        acmeDeviceType: Laptop
        acmeDeviceStatus: In stock
        createTimestamp: 20260101000000Z

        dn: cn=LT-0001,ou=devices,dc=example,dc=com
        changetype: modify
        replace: acmeAssetTag
        acmeAssetTag: X
        -

        dn: cn=wrong,ou=elsewhere,dc=example,dc=com
        cn: wrong
        """;
    JsonNode r = imported(admin, "/api/directories/devices/import?format=ldif", "text/plain", ldif);
    assertThat(r.get("created").asInt()).isEqualTo(1);
    assertThat(r.get("failed").asInt()).isEqualTo(2);
    assertThat(r.get("rows").get(0).get("ignored").toString()).contains("createTimestamp");
    assertThat(r.get("rows").get(1).get("error").asString()).contains("changetype: add");
    assertThat(r.get("rows").get(2).get("operation").asString()).isEqualTo("error");
    assertThat(status(admin.get("/api/directories/devices/entry" + q("cn=LT-5555,ou=devices," + B)))).isEqualTo(200);
  }

  @Test
  void theNamingValueOfAMultiValuedRdnIsItsOwn() throws Exception {
    // An entry named by two values; the import has no cn line, so cn comes from the DN, whose first value is the serial's (ENT-21).
    String dn = "acmeDeviceSerial=SN-7101+cn=LT-7101,ou=devices," + B;
    directory.add(dn, Map.of("objectClass", List.of("top", "acmeDevice"), "cn", List.of("LT-7101"), "acmeDeviceSerial", List.of("SN-7101"),
        "acmeDeviceType", List.of("Laptop"), "acmeDeviceStatus", List.of("In stock")));
    String ldif = "dn: " + dn + "\nacmeDeviceStatus: In use\n";
    Client admin = login("admin");
    JsonNode r = imported(admin, "/api/directories/devices/import?format=ldif", "text/plain", ldif);
    assertThat(r.get("updated").asInt()).as(r.toString()).isEqualTo(1);
    // Only the status changed: before, the update also set cn to the serial.
    assertThat(r.get("rows").get(0).get("attributes").toString()).as(r.toString()).isEqualTo("[\"acmeDeviceStatus\"]");
    JsonNode e = body(admin.get("/api/directories/devices/entry" + q(dn)));
    assertThat(e.get("attributes").get("cn").toString()).isEqualTo("[\"LT-7101\"]");
    assertThat(e.get("attributes").get("acmedevicestatus").toString()).isEqualTo("[\"In use\"]");
  }

  @Test
  void refusesLdifValuesGivenAsUrls() throws Exception {
    Client admin = login("admin");
    int importsBefore = actions(admin, "data.imported").size();
    java.nio.file.Path secret = java.nio.file.Files.createTempFile("dsp-secret", ".txt");
    java.nio.file.Files.writeString(secret, "TOP-SECRET-CONTENT");
    for (String value : List.of("description:< " + secret.toUri(), "description:\n < " + secret.toUri(), "description:< https://example.com/x")) {
      String ldif = "dn: cn=LT-6666,ou=devices,dc=example,dc=com\ncn: LT-6666\nacmeDeviceSerial: SN-6666\nacmeDeviceType: Laptop\n"
          + "acmeDeviceStatus: In stock\n" + value + "\n";
      MvcResult r = importFile(admin, "/api/directories/devices/import?format=ldif&dryRun=true", "text/plain", ldif);
      assertThat(status(r)).as(value).isEqualTo(400);
      assertThat(body(r).get("error").asString()).contains("URL");
      MvcResult run = importFile(admin, "/api/directories/devices/import?format=ldif", "text/plain", ldif);
      assertThat(status(run)).isEqualTo(400);
    }
    assertThat(status(admin.get("/api/directories/devices/entry" + q("cn=LT-6666,ou=devices," + B)))).isEqualTo(404);
    assertThat(actions(admin, "data.imported")).hasSize(importsBefore);
  }

  @Test
  void changesMembersOfALargeGroupValueByValue() throws Exception {
    Client admin = login("admin");
    // A group of 2,000 members (more than Active Directory returns without ranges).
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 2000; i++) many.add("uid=user" + i + ",ou=people," + B);
    many.add(ALICE);
    directory.modify(ENGINEERING, List.of(new com.unboundid.ldap.sdk.Modification(com.unboundid.ldap.sdk.ModificationType.REPLACE, "member",
        many.toArray(String[]::new))));
    MvcResult r = admin.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("add", List.of("uid=bob,ou=people," + B), "remove", List.of(ALICE)));
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(body(r).get("added").size()).isEqualTo(1);
    assertThat(body(r).get("removed").size()).isEqualTo(1);
    List<String> after = directory.get(ENGINEERING, List.of("member")).values("member");
    assertThat(after).hasSize(2001).contains("uid=bob,ou=people," + B).doesNotContain(ALICE).contains("uid=user1999,ou=people," + B);
    // Audited as values added and removed, not the whole list.
    JsonNode event = body(admin.get("/api/admin/audit?action=entry.update&pageSize=5")).get("events").get(0);
    assertThat(event.get("details").get("change").asString()).isEqualTo("values");
    assertThat(event.get("details").get("member.new").asString()).isEqualTo("uid=bob,ou=people," + B);
  }

  @Test
  void largeMemberListsAreComparedOnceEach() throws Exception {
    Client admin = login("admin");
    // 6,000 members; removing 2,000 compared each pair before (12 million DN comparisons).
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 6_000; i++) many.add("uid=user" + i + ",ou=people," + B);
    directory.modify(ENGINEERING, List.of(new com.unboundid.ldap.sdk.Modification(com.unboundid.ldap.sdk.ModificationType.REPLACE, "member",
        many.toArray(String[]::new))));
    // Written differently from the stored values (case, spaces): still the same members.
    List<String> remove = new ArrayList<>();
    for (int i = 0; i < 2_000; i++) remove.add("UID=user" + i + ", ou=People, DC=example, DC=com");
    long start = System.nanoTime();
    MvcResult r = admin.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("remove", remove));
    long millis = (System.nanoTime() - start) / 1_000_000;
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(body(r).get("removed").size()).isEqualTo(2_000);
    assertThat(millis).as("milliseconds").isLessThan(15_000);
    List<String> after = directory.get(ENGINEERING, List.of("member")).values("member");
    assertThat(after).hasSize(4_000).contains("uid=user2000,ou=people," + B).doesNotContain("uid=user1999,ou=people," + B);

    // The form: the same list in another spelling plus one new member changes just that one.
    List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    embedded.intercept(new com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor() {
      @Override
      public void processModifyRequest(com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyRequest request) {
        request.getRequest().getModifications().forEach(m -> seen.add(m.getModificationType() + " " + m.getValues().length));
      }
    });
    List<String> form = new ArrayList<>(after.stream().map(v -> v.toUpperCase(java.util.Locale.ROOT)).toList());
    form.add(ALICE);
    start = System.nanoTime();
    MvcResult saved = admin.put("/api/directories/groups/entry" + q(ENGINEERING), Map.of("values", Map.of("member", form)));
    millis = (System.nanoTime() - start) / 1_000_000;
    assertThat(status(saved)).as(saved.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(seen).containsExactly("ADD 1");
    assertThat(millis).as("milliseconds").isLessThan(15_000);
  }

  /** {@code n} more people (uid=extraN), DNs returned in order. */
  private List<String> addPeople(int n) {
    List<String> dns = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      Map<String, List<String>> a = new java.util.LinkedHashMap<>();
      a.put("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"));
      a.put("uid", List.of("extra" + i));
      a.put("cn", List.of("Extra " + i));
      a.put("sn", List.of("E" + i));
      String dn = "uid=extra" + i + ",ou=people," + B;
      directory.add(dn, a);
      dns.add(dn);
    }
    return dns;
  }

  @Test
  void groupsOfMoreThan200MembersAreValidatedInFull() throws Exception {
    Client admin = login("admin");
    List<String> people = addPeople(450);
    List<String> before = directory.get(ENGINEERING, List.of("member")).values("member");
    // A member the drop down doesn't offer (no such entry) that the group already has.
    String ghost = "uid=ghost,ou=people," + B;
    directory.modify(ENGINEERING, List.of(new com.unboundid.ldap.sdk.Modification(com.unboundid.ldap.sdk.ModificationType.ADD, "member", ghost)));

    // The form: every one of 250 new members is looked up (the drop down's options are people).
    List<String> members = new ArrayList<>(before);
    members.add(ghost);
    members.addAll(people.subList(0, 250));
    MvcResult form = admin.put("/api/directories/groups/entry" + q(ENGINEERING), Map.of("values", Map.of("member", members)));
    assertThat(status(form)).as(form.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(directory.get(ENGINEERING, List.of("member")).values("member")).hasSize(before.size() + 251).contains(ghost, people.get(249));
    // A value that is not an option, past the 200th, is still refused.
    List<String> bad = new ArrayList<>(members);
    bad.addAll(people.subList(250, 450));
    bad.add(bad.size() - 10, "uid=nobody,ou=people," + B);
    MvcResult refused = admin.put("/api/directories/groups/entry" + q(ENGINEERING), Map.of("values", Map.of("member", bad)));
    assertThat(status(refused)).isEqualTo(400);
    assertThat(body(refused).get("details").get("member").asString()).contains("uid=nobody");

    // In bulk: 200 more at once, then the same with one that is not an option.
    MvcResult bulk = admin.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("add", people.subList(250, 450)));
    assertThat(status(bulk)).as(bulk.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(body(bulk).get("added").size()).isEqualTo(200);
    directory.modify(ENGINEERING, List.of(new com.unboundid.ldap.sdk.Modification(com.unboundid.ldap.sdk.ModificationType.DELETE, "member",
        people.subList(0, 450).toArray(String[]::new))));
    MvcResult all = admin.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("add", people));
    assertThat(status(all)).as(all.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(body(all).get("added").size()).isEqualTo(450);
  }

  /** Returns engineering's members in ranges of two, as Active Directory does past 1,500 values. */
  private void rangedEngineering() {
    embedded.intercept(new com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor() {
      @Override
      public void processSearchEntry(com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchEntry entry) {
        var e = entry.getSearchEntry();
        if (!com.winllc.dsp.ldap.Dns.equal(e.getDN(), ENGINEERING) || !e.hasAttribute("member")) return;
        String[] values = e.getAttributeValues("member");
        com.unboundid.ldap.sdk.Entry copy = e.duplicate();
        copy.removeAttribute("member");
        copy.addAttribute("member;range=0-1", java.util.Arrays.copyOf(values, Math.min(2, values.length)));
        entry.setSearchEntry(copy);
      }
    });
  }

  private void rangedEngineering(int size) {
    answerInRanges(ENGINEERING, "member", size);
  }

  @Test
  void membersReturnedInRangesAreReadAndExportedInFull() throws Exception {
    Client admin = login("admin");
    List<String> seven = new ArrayList<>();
    for (int i = 0; i < 7; i++) seven.add("uid=user" + i + ",ou=people," + B);
    directory.modify(ENGINEERING, List.of(new com.unboundid.ldap.sdk.Modification(com.unboundid.ldap.sdk.ModificationType.REPLACE, "member",
        seven.toArray(String[]::new))));
    // Ranges of three: 0-2, 3-5, 6-*.
    rangedEngineering(3);

    JsonNode members = body(admin.get("/api/directories/groups/members" + q(ENGINEERING)));
    List<String> read = new ArrayList<>();
    members.get("members").forEach(m -> read.add(m.asString()));
    assertThat(read).containsExactlyInAnyOrderElementsOf(seven);

    MvcResult export = admin.post("/api/directories/groups/members/export" + q(ENGINEERING), null);
    assertThat(export.getResponse().getHeader("X-DSP-Export-Count")).isEqualTo("7");
    assertThat(export.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("uid=user0,").contains("uid=user6,");

    // The owners' page of members.
    JsonNode page = body(admin.get("/api/groups/def-groups/members" + q(ENGINEERING)));
    assertThat(page.get("total").asInt()).isEqualTo(7);
    assertThat(page.get("partial").asBoolean()).isFalse();
  }

  @Test
  void editingAGroupInTheFormSendsOnlyTheMembersThatChanged() throws Exception {
    Client admin = login("admin");
    List<com.unboundid.ldap.sdk.Modification> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    embedded.intercept(new com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor() {
      @Override
      public void processModifyRequest(com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyRequest request) {
        if (com.winllc.dsp.ldap.Dns.equal(request.getRequest().getDN(), ENGINEERING)) seen.addAll(request.getRequest().getModifications());
      }
    });
    String bob = "uid=bob,ou=people," + B;
    String carol = "uid=carol,ou=people," + B;
    MvcResult r = admin.put("/api/directories/groups/entry" + q(ENGINEERING), Map.of("values", Map.of("member", List.of(ALICE, carol, bob))));
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(seen).extracting(m -> m.getModificationType()).containsExactlyInAnyOrder(com.unboundid.ldap.sdk.ModificationType.ADD,
        com.unboundid.ldap.sdk.ModificationType.DELETE);
    assertThat(seen).allMatch(m -> m.getAttributeName().equals("member"));
    assertThat(seen.stream().filter(m -> m.getModificationType() == com.unboundid.ldap.sdk.ModificationType.ADD).findFirst().orElseThrow().getValues())
        .containsExactly(bob);
    assertThat(seen.stream().filter(m -> m.getModificationType() == com.unboundid.ldap.sdk.ModificationType.DELETE).findFirst().orElseThrow().getValues())
        .containsExactly("uid=fatima,ou=people," + B);
  }

  @Test
  void aGroupReadInRangesIsNeverReplacedByTheFormOrAnImport() throws Exception {
    Client admin = login("admin");
    List<String> before = directory.get(ENGINEERING, List.of("member")).values("member");
    rangedEngineering();
    String bob = "uid=bob,ou=people," + B;
    MvcResult form = admin.put("/api/directories/groups/entry" + q(ENGINEERING), Map.of("values", Map.of("member", List.of(bob))));
    assertThat(status(form)).isEqualTo(409);
    assertThat(body(form).get("code").asString()).isEqualTo("ranged_values");
    StringBuilder csv = new StringBuilder();
    Csv.row(csv, List.of("dn", "member"));
    Csv.row(csv, List.of(ENGINEERING, bob));
    JsonNode run = imported(admin, "/api/directories/groups/import", "text/csv", csv.toString());
    assertThat(run.get("failed").asInt()).isEqualTo(1);
    assertThat(run.get("rows").get(0).get("error").asString()).contains("too many values");
    // The bulk change still works: it sends just the new value.
    MvcResult bulk = admin.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("add", List.of(bob)));
    assertThat(status(bulk)).as(bulk.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(body(bulk).get("partial").asBoolean()).isTrue();
    embedded.intercept(null);
    assertThat(directory.get(ENGINEERING, List.of("member")).values("member")).containsAll(before).contains(bob).hasSize(before.size() + 1);
  }

  /**
   * P2-ENT-11: only the three member attributes were guarded. Any other attribute the directory
   * returns in ranges looked empty, and a value added in the form replaced them all.
   */
  @Test
  void anyAttributeReadInRangesIsNeverReplacedByTheForm() throws Exception {
    Client admin = login("admin");
    String dn = "cn=engineering,ou=groups," + B;
    try (var c = new com.unboundid.ldap.sdk.LDAPConnection(java.net.URI.create(embedded.url()).getHost(), java.net.URI.create(embedded.url()).getPort(),
        com.winllc.dsp.ldap.EmbeddedDirectory.SERVICE_DN, com.winllc.dsp.ldap.EmbeddedDirectory.SERVICE_PASSWORD)) {
      c.modify(dn, new com.unboundid.ldap.sdk.Modification(com.unboundid.ldap.sdk.ModificationType.REPLACE, "description", "One", "Two", "Three"));
    }
    try {
      embedded.intercept(new com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor() {
        @Override
        public void processSearchEntry(com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchEntry entry) {
          var e = entry.getSearchEntry();
          if (!com.winllc.dsp.ldap.Dns.equal(e.getDN(), ENGINEERING) || !e.hasAttribute("description")) return;
          com.unboundid.ldap.sdk.Entry copy = e.duplicate();
          copy.removeAttribute("description");
          copy.addAttribute("description;range=0-1", "One", "Two");
          entry.setSearchEntry(copy);
        }
      });
      MvcResult form = admin.put("/api/directories/groups/entry" + q(ENGINEERING), Map.of("values", Map.of("description", List.of("Four"))));
      assertThat(status(form)).as(form.getResponse().getContentAsString()).isEqualTo(409);
      assertThat(body(form).get("code").asString()).isEqualTo("ranged_values");
      // Sent back as the form showed it (empty) with nothing else changed: not a change, and no error.
      MvcResult same = admin.put("/api/directories/groups/entry" + q(ENGINEERING), Map.of("values", Map.of("description", List.of())));
      assertThat(status(same)).as(same.getResponse().getContentAsString()).isEqualTo(200);
    } finally {
      embedded.intercept(null);
    }
    assertThat(directory.get(ENGINEERING, List.of("description")).values("description")).containsExactlyInAnyOrder("One", "Two", "Three");
    // Left as other tests expect it.
    try (var c = new com.unboundid.ldap.sdk.LDAPConnection(java.net.URI.create(embedded.url()).getHost(), java.net.URI.create(embedded.url()).getPort(),
        com.winllc.dsp.ldap.EmbeddedDirectory.SERVICE_DN, com.winllc.dsp.ldap.EmbeddedDirectory.SERVICE_PASSWORD)) {
      c.modify(dn, new com.unboundid.ldap.sdk.Modification(com.unboundid.ldap.sdk.ModificationType.REPLACE, "description", "Engineering department"));
    }
  }

  @Test
  void changesAndExportsGroupMembersInBulk() throws Exception {
    Client admin = login("admin");
    List<String> add = List.of("uid=bob,ou=people," + B, "uid=dave,ou=people," + B, "uid=erin,ou=people," + B);
    long updatesBefore = actions(admin, "entry.update").stream().filter(ENGINEERING::equals).count();
    MvcResult r = admin.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("add", add, "remove", List.of(ALICE)));
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(body(r).get("added").size()).isEqualTo(3);
    assertThat(body(r).get("removed").size()).isEqualTo(1);
    // One audited change of the group (other tests in this context also change it).
    assertThat(actions(admin, "entry.update").stream().filter(ENGINEERING::equals).count()).isEqualTo(updatesBefore + 1);

    String csv = admin.post("/api/directories/groups/members/export" + q(ENGINEERING), null).getResponse().getContentAsString(StandardCharsets.UTF_8);
    assertThat(csv).startsWith(Csv.BOM + "member\r\n").contains("\"uid=bob,ou=people,dc=example,dc=com\"").doesNotContain(ALICE);
    String ldif = admin.post("/api/directories/groups/members/export" + q(ENGINEERING) + "&format=ldif", null).getResponse().getContentAsString();
    assertThat(ldif).contains("dn: " + ENGINEERING).contains("member: uid=bob");

    // A reader can't change members.
    Client alice = login("alice");
    assertThat(status(alice.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("add", List.of(ALICE))))).isEqualTo(403);
    props.getTransfer().setBulkMaxMembers(2);
    try {
      assertThat(status(admin.post("/api/directories/groups/members" + q(ENGINEERING), Map.of("add", add)))).isEqualTo(400);
    } finally {
      props.getTransfer().setBulkMaxMembers(5000);
    }
  }

  @Test
  void csvCellsRoundTrip() {
    for (String v : List.of("plain", "=1+1", "+44 20 7946 0000", "-5", "@user", "a,b", "say \"hi\"", "two\nlines", "'quoted", " =1+1",
        "\t=cmd", "\n@x", "  -2+3")) {
      StringBuilder sb = new StringBuilder();
      Csv.row(sb, List.of(v));
      boolean[] over = {false};
      String parsed = Csv.parse(sb.toString(), 10, over).get(0).cells().get(0);
      assertThat(Csv.unguard(parsed)).as(v).isEqualTo(v);
      if (v.strip().startsWith("=") || v.startsWith("+") || v.strip().startsWith("@") || v.startsWith("\t") || v.equals("  -2+3")) {
        assertThat(parsed).as(v).startsWith("'");
      }
    }
    assertThat(Csv.cell("-5")).isEqualTo("-5");
    // Only an apostrophe the guard could have added is removed.
    assertThat(Csv.unguard("'plain")).isEqualTo("'plain");
    assertThat(Csv.unguard("'=x")).isEqualTo("=x");
    List<String> values = List.of("a|b", "c\\d", "e");
    assertThat(Csv.split(Csv.join(values))).isEqualTo(values);
  }
}
