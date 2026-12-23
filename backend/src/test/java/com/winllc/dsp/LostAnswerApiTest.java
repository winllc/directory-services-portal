package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedAddResult;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedDeleteResult;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyDNRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyDNResult;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyResult;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.winllc.dsp.service.EntryChanged;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.context.event.ApplicationEventMulticaster;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * P2-ENT-01 at the API: a change the directory made, whose answer was lost with the connection,
 * is answered, audited and passed on (webhooks, list caches) as the change it was. It used to be
 * sent a second time and the second's refusal reported: 409 or 404, an audit event with outcome
 * "failure", and no event for webhooks.
 */
class LostAnswerApiTest extends ApiTestSupport {
  @Autowired ApplicationEventMulticaster multicaster;

  /** Writes the directory was asked to make while the connections were being dropped after each. */
  final AtomicInteger written = new AtomicInteger();

  @AfterEach
  void normal() {
    embedded.intercept(null);
  }

  /** From now on the directory makes each write and then loses every connection before it answers. */
  void loseTheAnswerOfEveryWrite() {
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processAddResult(InMemoryInterceptedAddResult result) {
        lose();
      }

      @Override
      public void processModifyResult(InMemoryInterceptedModifyResult result) {
        lose();
      }

      @Override
      public void processModifyDNResult(InMemoryInterceptedModifyDNResult result) {
        lose();
      }

      @Override
      public void processDeleteResult(InMemoryInterceptedDeleteResult result) {
        lose();
      }

      private void lose() {
        written.incrementAndGet();
        embedded.dropConnections();
      }
    });
  }

  List<EntryChanged> changesDuring(java.util.concurrent.Callable<?> action) throws Exception {
    List<EntryChanged> changes = new CopyOnWriteArrayList<>();
    ApplicationListener<ApplicationEvent> listener = e -> {
      if (e instanceof PayloadApplicationEvent<?> p && p.getPayload() instanceof EntryChanged c) changes.add(c);
    };
    multicaster.addApplicationListener(listener);
    try {
      action.call();
    } finally {
      multicaster.removeApplicationListener(listener);
    }
    return changes;
  }

  /** Audit events about one entry since {@code start}, newest first. */
  List<JsonNode> eventsAbout(String dn, Instant start) throws Exception {
    List<JsonNode> out = new ArrayList<>();
    for (JsonNode e : body(login("admin").get("/api/admin/audit?category=data&limit=200")).get("events")) {
      if (Instant.parse(e.get("time").asString()).isBefore(start)) continue;
      if (e.get("target") != null && !e.get("target").isNull() && dn.equalsIgnoreCase(e.get("target").get("id").asString())) out.add(e);
    }
    return out;
  }

  @Test
  void changesWhoseAnswerWasLostAreAnsweredAuditedAndPassedOnAsMade() throws Exception {
    Client admin = login("admin");
    Instant start = Instant.now().minusMillis(5);
    String dn = "uid=lost,ou=people," + B;
    String renamed = "uid=lost.again,ou=people," + B;
    loseTheAnswerOfEveryWrite();

    MvcResult[] answer = new MvcResult[1];
    List<EntryChanged> created = changesDuring(() -> answer[0] = admin.post("/api/directories/staff/entries",
        Map.of("values", Map.of("uid", "lost", "givenName", "Lo", "sn", "St", "cn", "Lo St", "mail", "lost@example.com"))));
    assertThat(status(answer[0])).as(answer[0].getResponse().getContentAsString()).isEqualTo(201);
    assertThat(created).extracting(EntryChanged::operation).containsExactly(EntryChanged.CREATE);

    List<EntryChanged> updated = changesDuring(() -> answer[0] = admin.put("/api/directories/staff/entry" + q(dn),
        Map.of("values", Map.of("title", "Found"))));
    assertThat(status(answer[0])).as(answer[0].getResponse().getContentAsString()).isEqualTo(200);
    assertThat(texts(body(answer[0]).get("attributes").get("title"))).containsExactly("Found");
    assertThat(updated).extracting(EntryChanged::operation).containsExactly(EntryChanged.UPDATE);

    List<EntryChanged> moved = changesDuring(() -> answer[0] = admin.put("/api/directories/staff/entry" + q(dn),
        Map.of("values", Map.of("uid", "lost.again"))));
    assertThat(status(answer[0])).as(answer[0].getResponse().getContentAsString()).isEqualTo(200);
    assertThat(body(answer[0]).get("dn").asString()).isEqualTo(renamed);
    assertThat(moved).isNotEmpty().allSatisfy(c -> assertThat(c.dn()).isEqualTo(renamed));

    List<EntryChanged> deleted = changesDuring(() -> answer[0] = admin.del("/api/directories/staff/entry" + q(renamed)));
    assertThat(status(answer[0])).as(answer[0].getResponse().getContentAsString()).isEqualTo(204);
    assertThat(deleted).extracting(EntryChanged::operation).containsExactly(EntryChanged.DELETE);

    embedded.intercept(null);
    // Each change reached the directory once (a rename with other changes is two writes at most).
    assertThat(written.get()).isBetween(4, 5);
    assertThat(status(admin.get("/api/directories/staff/entry" + q(renamed)))).isEqualTo(404);
    // The audit trail says what happened: nothing "failed" for changes that were made.
    List<JsonNode> events = new ArrayList<>(eventsAbout(dn, start));
    events.addAll(eventsAbout(renamed, start));
    assertThat(events).extracting(e -> e.get("action").asString()).contains("entry.create", "entry.update", "entry.delete");
    assertThat(events).allSatisfy(e -> assertThat(e.get("outcome").asString()).as(e.toString()).isEqualTo("success"));
  }

  /**
   * Found in review: other values are saved, then the rename gets no answer and is not there when
   * the portal looks. The answer and the audit event said "the entry was not renamed ... The entry
   * is now (the old name)", with nothing marking the outcome as unknown; the rename may still arrive.
   */
  @Test
  void aRenameWithoutAnAnswerAfterOtherChangesWereSavedIsReportedAsNotKnown() throws Exception {
    Client admin = login("admin");
    Instant start = Instant.now().minusMillis(5);
    String dn = "uid=half,ou=people," + B;
    String wanted = "uid=half.moved,ou=people," + B;
    MvcResult created = admin.post("/api/directories/staff/entries",
        Map.of("values", Map.of("uid", "half", "givenName", "Ha", "sn", "Lf", "cn", "Ha Lf", "mail", "half@example.com")));
    assertThat(status(created)).as(created.getResponse().getContentAsString()).isEqualTo(201);
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processModifyDNRequest(InMemoryInterceptedModifyDNRequest request) throws LDAPException {
        // What a client sees of a rename the server never answered.
        throw new LDAPException(ResultCode.TIMEOUT, "no answer");
      }
    });
    MvcResult r = admin.put("/api/directories/staff/entry" + q(dn), Map.of("values", Map.of("uid", "half.moved", "title", "Kept")));
    embedded.intercept(null);

    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(503);
    assertThat(body(r).get("code").asString()).isEqualTo("partially_saved");
    String message = body(r).get("error").asString();
    // Before: "... but the entry was not renamed: ... The entry is now uid=half,...".
    assertThat(message).contains("whether the entry was renamed is not known").contains(dn).contains(wanted + " if the rename arrived")
        .doesNotContain("was not renamed");
    JsonNode event = eventsAbout(dn, start).stream().filter(e -> e.get("action").asString().equals("entry.update")).findFirst().orElseThrow();
    assertThat(event.get("details").get("outcome").asString()).isEqualTo("unconfirmed");
    assertThat(event.get("details").get("partial").asString()).startsWith("whether it was renamed is not known");
    assertThat(event.get("details").get("title.new").asString()).isEqualTo("Kept");
    admin.del("/api/directories/staff/entry" + q(dn));
  }

  static List<String> texts(JsonNode array) {
    List<String> out = new ArrayList<>();
    if (array != null) array.forEach(n -> out.add(n.asString()));
    return out;
  }
}
