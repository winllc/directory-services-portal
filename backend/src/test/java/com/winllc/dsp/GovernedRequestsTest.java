package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.winllc.dsp.groups.AccessRequests;
import com.winllc.dsp.groups.GovernanceClient;
import com.winllc.dsp.groups.GovernanceContract;
import com.winllc.dsp.groups.GroupAccessJobs;
import com.winllc.dsp.groups.MembershipExpiries;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.service.LoginThrottle;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Requests to join groups stay in step with what happens to them (GRP-04, GRP-05, GRP-09,
 * GRP-25): a governed request is recorded before the console has it, and followed after it, even
 * when nobody looks; owners are found through every group they are in; and a request for a group
 * deleted or renamed elsewhere doesn't wait for good.
 */
class GovernedRequestsTest extends ApiTestSupport {
  static final String SALES = "cn=sales,ou=groups," + B;
  static final String HR = "cn=hr,ou=groups," + B;
  static final String GROUPS_OU = "ou=groups," + B;
  static final String DAVE = "uid=dave,ou=people," + B;
  static final String GEORGE = "uid=george,ou=people," + B;

  @Autowired AccessRequests requests;
  @Autowired GroupAccessJobs jobs;
  @Autowired MembershipExpiries expiries;
  @Autowired LdapDirectory directory;
  @Autowired LoginThrottle throttle;
  @Autowired GovernanceClient governance;
  @Autowired com.winllc.dsp.groups.GroupService groupService;

  /** The stand-in governance console: what it was sent, and how it answers. */
  HttpServer console;
  final List<String> posted = new CopyOnWriteArrayList<>();
  final List<String> keys = new CopyOnWriteArrayList<>();
  final AtomicReference<String> remoteState = new AtomicReference<>("pending_approval");
  final AtomicInteger submitStatus = new AtomicInteger(200);
  /** The detail the console gives with a request's state, as JSON text (escapes and all). */
  final AtomicReference<String> remoteDetail = new AtomicReference<>("");
  /** The console forgot g-1 (it answers "not found" for it). */
  final AtomicBoolean forgot = new AtomicBoolean();
  /** Not the console at all: every path is "not found" (a wrong address). */
  final AtomicBoolean wrongConsole = new AtomicBoolean();
  /** The console takes a submission and the connection ends before its answer. */
  final AtomicBoolean dropAnswer = new AtomicBoolean();
  /** How long the console takes to say where a request stands (ms). */
  final AtomicInteger stateDelay = new AtomicInteger();

  @BeforeEach
  void fresh() {
    requests.clear();
    expiries.clearAll();
    throttle.sweep(-1);
    groupService.forgetRefreshState();
    groupService.resendAfter(Duration.ofSeconds(30));
  }

  @AfterEach
  void noConsole() {
    if (console == null) return;
    var props = governance.properties();
    props.setUrl(null);
    props.setToken(null);
    props.setTokenFile(null);
    props.setPortalUrl(null);
    props.setSystems(null);
    props.setRequestOpenDays(180);
    governance.forget();
    console.stop(0);
    console = null;
  }

  void startConsole() throws Exception {
    console = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    console.createContext("/api/v1/governance/", ex -> {
      String path = ex.getRequestURI().getPath();
      String query = java.net.URLDecoder.decode(String.valueOf(ex.getRequestURI().getRawQuery()), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
      int status = 200;
      String answer;
      if (wrongConsole.get()) {
        status = 404;
        answer = "{\"error\":\"not_found\",\"message\":\"no such path\"}";
      } else if (path.endsWith("/entitlements/lookup")) {
        // The answers of the written contract (src/test/resources/governance).
        answer = query.contains("cn=sales") ? GovernanceContract.answer("lookup-requestable") : GovernanceContract.answer("lookup-unknown");
      } else if (path.equals("/api/v1/governance/requests") && "POST".equals(ex.getRequestMethod())) {
        posted.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        keys.add(String.valueOf(ex.getRequestHeaders().getFirst("Idempotency-Key")));
        if (dropAnswer.get()) {
          ex.close();
          return;
        }
        status = submitStatus.get();
        answer = status == 200 ? GovernanceContract.answer("request-submitted") : "{\"error\":\"invalid\",\"message\":\"Not now\"}";
      } else if (path.equals("/api/v1/governance/requests/g-1/state") && !forgot.get()) {
        try {
          Thread.sleep(stateDelay.get());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        answer = "{\"id\":\"g-1\",\"state\":\"" + remoteState.get() + "\",\"detail\":\"" + remoteDetail.get() + "\"}";
      } else {
        status = 404;
        answer = "{\"error\":\"not_found\",\"message\":\"no such request\"}";
      }
      byte[] b = answer.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(status, b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    console.start();
    var props = governance.properties();
    props.setUrl("http://127.0.0.1:" + console.getAddress().getPort());
    props.setToken("sdt_portal-token");
    props.setPortalUrl("https://governance.example");
    props.setSystems("*=sys-1");
    governance.forget();
  }

  /**
   * P2-GRP-14: the token was read before the directory was looked at, and a file that can't be read
   * was an exception: every group page of every directory answered 500, governed or not. Now a
   * directory that is not governed never needs the token; a governed one stays governed, shows its
   * groups, and can't send a request until the file is back.
   */
  @Test
  void aTokenFileThatCantBeReadFailsNoGroupPage() throws Exception {
    startConsole();
    var props = governance.properties();
    props.setToken(null);
    props.setTokenFile(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "no-such-token-" + System.nanoTime()).toString());
    Client dave = login("dave");

    // Another directory is governed, this one is not: its pages work, and a request is the portal's own.
    props.setSystems("elsewhere=sys-1");
    governance.forget();
    assertThat(status(dave.get("/api/groups?definition=def-groups"))).isEqualTo(200);
    assertThat(status(dave.get("/api/groups/def-groups/group" + q(SALES)))).isEqualTo(200);
    MvcResult own = ask(dave, "cn=engineering,ou=groups," + B);
    assertThat(status(own)).as(own.getResponse().getContentAsString()).isBetween(200, 201);
    assertThat(requests.pending()).hasSize(1).allMatch(r -> r.governanceId() == null);
    assertThat(posted).isEmpty();
    requests.clear();

    // This directory is governed: still governed, so a request is not decided in the portal instead.
    props.setSystems("*=sys-1");
    governance.forget();
    assertThat(props.configured()).isTrue();
    assertThat(props.token()).isNull();
    assertThat(status(dave.get("/api/groups?definition=def-groups"))).isEqualTo(200);
    // As whenever the console can't be asked: the group is shown without a request button, and a
    // request is refused; it is not taken as the portal's own to decide.
    MvcResult shown = dave.get("/api/groups/def-groups/group" + q(SALES));
    assertThat(status(shown)).isEqualTo(200);
    assertThat(body(shown).get("group").get("requestable").asBoolean()).isFalse();
    MvcResult governed = ask(dave, SALES);
    assertThat(status(governed)).as(governed.getResponse().getContentAsString()).isEqualTo(403);
    assertThat(posted).isEmpty();
    assertThat(requests.pending()).isEmpty();
    // The console itself answers 502 for what must reach it.
    assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> governance.state("g-1")))
        .isInstanceOfSatisfying(com.winllc.dsp.web.ApiException.class, e -> assertThat(e.status().value()).isEqualTo(502));
  }

  MvcResult ask(Client c, String group) throws Exception {
    return c.post("/api/groups/def-groups/requests" + q(group), Map.of("reason", "Quarterly forecast"));
  }

  String asked(Client c, String group) throws Exception {
    MvcResult r = ask(c, group);
    assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(201);
    return body(r).get("id").asString();
  }

  @Test
  void aSecondClickOrOneRequestTooManyNeverReachesTheConsole() throws Exception {
    startConsole();
    Client dave = login("dave");
    String id = asked(dave, SALES);
    assertThat(posted).hasSize(1);
    // The portal's id goes along, so a console that honours it makes one request of a retry.
    assertThat(keys).containsExactly(id);
    assertThat(requests.find(id).governanceId()).isEqualTo("g-1");

    // Before: sent to the console first, then refused here; the console kept a request nobody sees.
    MvcResult again = ask(dave, SALES);
    assertThat(status(again)).isEqualTo(409);
    assertThat(posted).hasSize(1);

    // At the cap of open requests too.
    requests.clear();
    for (int i = 0; i < 25; i++) {
      requests.add("def-groups", "cn=team-" + i + ",ou=groups," + B, "team-" + i, "dave", DAVE, "Dave", DAVE, null, null, 25, null, null);
    }
    assertThat(status(ask(dave, SALES))).isEqualTo(409);
    assertThat(posted).hasSize(1);
  }

  @Test
  void aRequestTheConsoleRefusesLeavesNothingBehind() throws Exception {
    startConsole();
    Client dave = login("dave");
    submitStatus.set(400);
    MvcResult refused = ask(dave, SALES);
    assertThat(status(refused)).isEqualTo(400);
    assertThat(requests.list()).isEmpty();
    // Asking again works once the console takes it.
    submitStatus.set(200);
    asked(dave, SALES);
    assertThat(requests.list()).hasSize(1);
  }

  /** P2-GRP-03: the console's detail becomes the note; control characters in it are dropped (U+0000 stopped the refresh with the shared database). */
  @Test
  void theConsolesDetailLosesItsControlCharacters() throws Exception {
    startConsole();
    String id = asked(login("dave"), SALES);
    remoteState.set("rejected");
    remoteDetail.set("No budget\\u0000\\u0007 this quarter.\\nAsk again\\tin May\\u009b");
    assertThat(jobs.refreshRequests(Instant.now())).isEqualTo(1);
    assertThat(requests.find(id).status()).isEqualTo(AccessRequests.REJECTED);
    assertThat(requests.find(id).note()).isEqualTo("No budget this quarter.\nAsk again\tin May");
  }

  /**
   * P2-GRP-10: "My requests" asked the console about each open governed request in turn, up to 10 s
   * each, while the page waited. Now it waits no longer than a list of groups does, and shows
   * what is stored for a request the console was too slow for.
   */
  @Test
  void myRequestsDoesNotWaitForASlowConsole() throws Exception {
    startConsole();
    Client dave = login("dave");
    String id = asked(dave, SALES);
    remoteState.set("in_review");
    stateDelay.set(3000);
    long t0 = System.nanoTime();
    MvcResult slow = dave.get("/api/groups/requests?scope=mine");
    Duration took = Duration.ofNanos(System.nanoTime() - t0);
    assertThat(status(slow)).isEqualTo(200);
    assertThat(took).isLessThan(Duration.ofMillis(2500));
    assertThat(body(slow).get(0).get("request").get("governanceState").asString()).isEqualTo("pending_approval");

    // The console is quick again: the state is read on view, as before.
    stateDelay.set(0);
    Thread.sleep(3200);
    MvcResult quick = dave.get("/api/groups/requests?scope=mine");
    assertThat(body(quick).get(0).get("request").get("governanceState").asString()).isEqualTo("in_review");
    assertThat(requests.find(id).governanceState()).isEqualTo("in_review");

    remoteState.set("completed");
    MvcResult again = dave.get("/api/groups/requests?scope=mine");
    assertThat(body(again).get(0).get("request").get("status").asString()).isEqualTo(AccessRequests.APPROVED);
  }

  @Test
  void theConsolesDecisionIsFollowedThoughTheRequesterNeverLooks() throws Exception {
    startConsole();
    String id = asked(login("dave"), SALES);
    assertThat(jobs.refreshRequests(Instant.now())).isZero();
    assertThat(requests.find(id).governanceState()).isEqualTo("pending_approval");
    remoteState.set("in_review");
    assertThat(jobs.refreshRequests(Instant.now())).isZero();
    assertThat(requests.find(id).governanceState()).isEqualTo("in_review");

    // Before: approved in the console, still open here until Dave opened "My requests".
    remoteState.set("completed");
    assertThat(jobs.refreshRequests(Instant.now())).isEqualTo(1);
    assertThat(requests.find(id).status()).isEqualTo(AccessRequests.APPROVED);
    assertThat(requests.find(id).decidedBy()).isEqualTo("governance");
  }

  @Test
  void aRequestTheConsoleNoLongerHasIsClosedOnlyOnceItIsTheRightConsole() throws Exception {
    startConsole();
    Client dave = login("dave");
    String id = asked(dave, SALES);

    // Every path "not found": a wrong address, not a forgotten request. Kept, whoever looks.
    wrongConsole.set(true);
    governance.forget();
    assertThat(jobs.refreshRequests(Instant.now())).isZero();
    assertThat(body(dave.get("/api/groups/requests?scope=mine")).get(0).get("request").get("status").asString()).isEqualTo(AccessRequests.PENDING);
    assertThat(requests.find(id).pending()).isTrue();

    // The console answers for the group but no longer has the request. Before: open for good.
    wrongConsole.set(false);
    forgot.set(true);
    governance.forget();
    assertThat(jobs.refreshRequests(Instant.now())).isEqualTo(1);
    AccessRequests.Request closed = requests.find(id);
    assertThat(closed.status()).isEqualTo(AccessRequests.CANCELLED);
    assertThat(closed.note()).isEqualTo("The governance console no longer has this request.");
    // Dave can ask again.
    forgot.set(false);
    asked(dave, SALES);
  }

  @Test
  void aRequestNeverConfirmedByTheConsoleIsCancelledAfterAWhile() throws Exception {
    startConsole();
    Client dave = login("dave");
    // As left when the portal stopped between recording a request and the console's answer.
    AccessRequests.Request r = requests.add("def-groups", SALES, "sales", "dave", DAVE, "Dave", DAVE, "x", null, 25, "",
        AccessRequests.SUBMITTING);
    JsonNode mine = body(dave.get("/api/groups/requests?scope=mine")).get(0);
    assertThat(mine.get("governanceUrl").isNull()).isTrue();
    MvcResult cancel = dave.post("/api/groups/requests/" + r.id() + "/cancel", Map.of());
    assertThat(status(cancel)).isEqualTo(409);
    assertThat(cancel.getResponse().getContentAsString()).contains("still being sent");

    // Just recorded: its submission may still be on its way, so it is not sent again yet.
    assertThat(jobs.refreshRequests(Instant.now())).isZero();
    assertThat(posted).isEmpty();
    // The console has no answer for it either (P2-GRP-09: it is asked again, under the same key).
    submitStatus.set(503);
    assertThat(jobs.refreshRequests(Instant.now().plus(Duration.ofMinutes(5)))).isZero();
    assertThat(requests.find(r.id()).pending()).isTrue();
    assertThat(jobs.refreshRequests(Instant.now().plus(Duration.ofMinutes(11)))).isEqualTo(1);
    assertThat(requests.find(r.id()).status()).isEqualTo(AccessRequests.CANCELLED);
    assertThat(requests.find(r.id()).note()).isEqualTo("It could not be sent to the governance console.");
    assertThat(keys).isNotEmpty().containsOnly(r.id());
  }

  /**
   * P2-GRP-09: the console took a submission and the answer was lost. The record was forgotten,
   * so the user's next try was a second request under a new key, and the first one unknown to
   * the portal. Now the record stays and is sent again as the same request.
   */
  @Test
  void aSubmissionWithoutAnAnswerIsSentAgainAsTheSameRequest() throws Exception {
    startConsole();
    Client dave = login("dave");
    dropAnswer.set(true);
    MvcResult lost = ask(dave, SALES);
    assertThat(status(lost)).isEqualTo(502);
    assertThat(lost.getResponse().getContentAsString()).contains("kept and sent again");
    assertThat(requests.pending()).hasSize(1);
    AccessRequests.Request kept = requests.pending().get(0);
    assertThat(kept.submitting()).isTrue();
    assertThat(keys).containsExactly(kept.id());

    // A second click is still not a second submission.
    dropAnswer.set(false);
    assertThat(status(ask(dave, SALES))).isEqualTo(409);
    assertThat(posted).hasSize(1);

    // Once the first submission has ended for sure, asking again sends that request again.
    groupService.resendAfter(Duration.ZERO);
    MvcResult again = ask(dave, SALES);
    assertThat(status(again)).as(again.getResponse().getContentAsString()).isEqualTo(201);
    assertThat(body(again).get("id").asString()).isEqualTo(kept.id());
    assertThat(keys).containsExactly(kept.id(), kept.id());
    assertThat(requests.list()).hasSize(1);
    assertThat(requests.find(kept.id()).governanceId()).isEqualTo("g-1");
    assertThat(requests.find(kept.id()).submitting()).isFalse();
  }

  /** P2-GRP-09: the requester does not have to try again; the job sends it, and a refusal then closes it with the console's answer. */
  @Test
  void theJobSendsAnUnansweredSubmissionAgain() throws Exception {
    startConsole();
    Client dave = login("dave");
    dropAnswer.set(true);
    assertThat(status(ask(dave, SALES))).isEqualTo(502);
    String id = requests.pending().get(0).id();
    dropAnswer.set(false);
    governance.forget();
    assertThat(jobs.refreshRequests(Instant.now().plusSeconds(60))).isZero();
    assertThat(keys).containsExactly(id, id);
    assertThat(posted.get(1)).isEqualTo(posted.get(0));
    assertThat(requests.find(id).governanceId()).isEqualTo("g-1");
    assertThat(requests.find(id).pending()).isTrue();
    assertThat(auditOutputOfThisTest()).contains("\"sentAgain\":true");

    // The same, with a console that refuses it when asked again.
    requests.clear();
    dropAnswer.set(true);
    assertThat(status(ask(dave, SALES))).isEqualTo(502);
    String second = requests.pending().get(0).id();
    dropAnswer.set(false);
    submitStatus.set(400);
    governance.forget();
    assertThat(jobs.refreshRequests(Instant.now().plusSeconds(60))).isEqualTo(1);
    AccessRequests.Request closed = requests.find(second);
    assertThat(closed.status()).isEqualTo(AccessRequests.CANCELLED);
    assertThat(closed.note()).isEqualTo("The governance console refused this request.");
    assertThat(closed.byPortal()).isTrue();
  }

  /**
   * P2-GRP-13: one "not found" was enough to cancel a request once the console knew its group, so
   * a console that answers so for every request for a while (a token rotated with another scope, a
   * restored database) cancelled up to 200 per run. Now it takes the same answer in two runs.
   */
  @Test
  void oneNotFoundDoesNotCancelARequest() throws Exception {
    startConsole();
    String id = asked(login("dave"), SALES);
    forgot.set(true);
    assertThat(jobs.refreshRequests(Instant.now())).isZero();
    assertThat(requests.find(id).pending()).isTrue();
    // The console has it again: forgotten, so a later "not found" counts as the first.
    forgot.set(false);
    assertThat(jobs.refreshRequests(Instant.now())).isZero();
    forgot.set(true);
    assertThat(jobs.refreshRequests(Instant.now())).isZero();
    assertThat(requests.find(id).pending()).isTrue();
    assertThat(jobs.refreshRequests(Instant.now().plusSeconds(1))).isEqualTo(1);
    assertThat(requests.find(id).status()).isEqualTo(AccessRequests.CANCELLED);
  }

  /**
   * P2-GRP-13: a request the console ended in a state the portal does not close on stayed open
   * for ever: it counted toward the requester's open requests and kept them from asking again.
   */
  @Test
  void aRequestOpenLongerThanTheConsoleCanTakeIsClosed() throws Exception {
    startConsole();
    Client dave = login("dave");
    String id = asked(dave, SALES);
    remoteState.set("expired");
    assertThat(jobs.refreshRequests(Instant.now())).isZero();
    assertThat(requests.find(id).governanceState()).isEqualTo("expired");
    assertThat(requests.find(id).pending()).isTrue();
    assertThat(jobs.refreshRequests(Instant.now().plus(Duration.ofDays(179)))).isZero();

    // Switched off: open for as long as the console says nothing final.
    governance.properties().setRequestOpenDays(0);
    assertThat(jobs.refreshRequests(Instant.now().plus(Duration.ofDays(400)))).isZero();
    governance.properties().setRequestOpenDays(180);

    assertThat(jobs.refreshRequests(Instant.now().plus(Duration.ofDays(181)))).isEqualTo(1);
    AccessRequests.Request closed = requests.find(id);
    assertThat(closed.status()).isEqualTo(AccessRequests.CANCELLED);
    assertThat(closed.note()).isEqualTo("The governance console did not decide it in 180 days.");
    assertThat(closed.byPortal()).isTrue();
    // Dave can ask again.
    remoteState.set("pending_approval");
    asked(dave, SALES);
  }

  @Test
  void anOwnerThroughTheirFiftyFirstGroupSeesAndDecidesTheRequest() throws Exception {
    for (int i = 0; i < 60; i++) {
      directory.add("cn=crew-" + i + "," + GROUPS_OU, Map.of("objectClass", List.of("top", "groupOfNames"), "cn", List.of("crew-" + i), "member",
          List.of(GEORGE)));
    }
    Client george = login("george");
    SessionUser user = (SessionUser) ((SecurityContext) george.sessionAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY))
        .getAuthentication().getPrincipal();
    List<String> crews = user.groups().stream().filter(g -> g.startsWith("cn=crew-")).toList();
    assertThat(crews).hasSize(60);
    assertThat(user.groups().indexOf(crews.get(55))).isGreaterThanOrEqualTo(50);
    // Sales is owned by George's 56th group only (and its unit by his 57th).
    directory.modify(SALES, List.of(new Modification(ModificationType.REPLACE, "owner", crews.get(55))));
    String id = asked(login("dave"), SALES);

    // Before: only his first 50 groups counted; he neither saw the request nor could decide it.
    List<String> review = new ArrayList<>();
    body(george.get("/api/groups/requests?scope=review")).forEach(v -> review.add(v.get("request").get("id").asString()));
    assertThat(review).containsExactly(id);
    assertThat(body(george.get("/api/groups/requests/summary")).get("toReview").asInt()).isEqualTo(1);
    MvcResult approved = george.post("/api/groups/requests/" + id + "/approve", Map.of());
    assertThat(status(approved)).as(approved.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(directory.get(SALES, List.of("member")).values("member")).anyMatch(DAVE::equalsIgnoreCase);
  }

  /**
   * P2-GRP-12: a request the portal itself closed is nobody's decision. A user whose login is the
   * word the portal is recorded under does not find it among the requests they decided, and still
   * finds the ones they did decide.
   */
  @Test
  void aUserNamedSystemDoesNotSeeTheRequestsThePortalClosed() throws Exception {
    String people = "ou=people," + B;
    directory.add("uid=system," + people, Map.of("objectClass", List.of("top", "person", "organizationalPerson", "inetOrgPerson"),
        "uid", List.of("system"), "cn", List.of("Sy Stem"), "sn", List.of("Stem"), "userPassword", List.of("password")));
    try {
      String forSales = asked(login("dave"), SALES);
      String forHr = asked(login("dave"), HR);
      // The user named "system" owns HR and rejects the request for it.
      directory.modify(HR, List.of(new Modification(ModificationType.REPLACE, "owner", "uid=system," + people)));
      Client system = login("system");
      MvcResult rejected = system.post("/api/groups/requests/" + forHr + "/reject", Map.of("note", "Not now"));
      assertThat(status(rejected)).as(rejected.getResponse().getContentAsString()).isEqualTo(200);
      // Sales is deleted in the editor: the portal closes its request.
      assertThat(status(login("admin").del("/api/directories/groups/entry" + q(SALES)))).isEqualTo(204);
      AccessRequests.Request closed = requests.find(forSales);
      assertThat(closed.status()).isEqualTo(AccessRequests.REJECTED);
      assertThat(closed.byPortal()).isTrue();
      assertThat(closed.decidedByName()).isEqualTo("Directory Services Portal");

      List<String> decided = new ArrayList<>();
      body(system.get("/api/groups/requests?scope=decided")).forEach(v -> decided.add(v.get("request").get("id").asString()));
      assertThat(decided).containsExactly(forHr);
      // One recorded by an earlier release, or by a replica still on it, is the portal's all the same.
      assertThat(requests.decided("system")).extracting(AccessRequests.Request::id).containsExactly(forHr);
      // An administrator sees every decision, the portal's among them.
      List<String> all = new ArrayList<>();
      body(login("admin").get("/api/groups/requests?scope=decided")).forEach(v -> all.add(v.get("request").get("id").asString()));
      assertThat(all).contains(forHr, forSales);
    } finally {
      directory.delete("uid=system," + people);
    }
  }

  @Test
  void aGroupDeletedInTheEditorClosesItsRequestsAndOneRenamedKeepsThem() throws Exception {
    String forSales = asked(login("dave"), SALES);
    String forHr = asked(login("dave"), HR);
    Client admin = login("admin");

    MvcResult renamed = admin.put("/api/directories/groups/entry" + q(HR), Map.of("values", Map.of("cn", List.of("people-ops"))));
    assertThat(status(renamed)).as(renamed.getResponse().getContentAsString()).isEqualTo(200);
    String peopleOps = body(renamed).get("dn").asString();
    // Before: left under the old name, a group that no longer exists.
    assertThat(requests.find(forHr).pending()).isTrue();
    assertThat(requests.find(forHr).groupDn()).isEqualTo(peopleOps);

    assertThat(status(admin.del("/api/directories/groups/entry" + q(SALES)))).isEqualTo(204);
    // Before: open for good.
    AccessRequests.Request closed = requests.find(forSales);
    assertThat(closed.status()).isEqualTo(AccessRequests.REJECTED);
    assertThat(closed.note()).isEqualTo("The group was deleted.");
    JsonNode event = body(admin.get("/api/admin/audit?action=group.access-rejected")).get("events").get(0);
    assertThat(event.get("actor").get("type").asString()).isEqualTo("system");
    assertThat(event.get("details").get("request").asString()).isEqualTo(forSales);
    assertThat(event.get("details").get("via").asString()).isEqualTo("group-change");

    // Carol, an owner of the renamed group, approves under its new name.
    directory.modify(peopleOps, List.of(new Modification(ModificationType.REPLACE, "owner", "uid=carol,ou=people," + B)));
    MvcResult approved = login("carol").post("/api/groups/requests/" + forHr + "/approve", Map.of());
    assertThat(status(approved)).as(approved.getResponse().getContentAsString()).isEqualTo(200);
  }

  @Test
  void approvingARequestForAGroupDeletedOutsideThePortalClosesIt() throws Exception {
    String id = asked(login("dave"), SALES);
    directory.delete(SALES);

    MvcResult approved = login("admin").post("/api/groups/requests/" + id + "/approve", Map.of());
    // Before: 404, and the request opened again, to fail the same way next time.
    assertThat(status(approved)).as(approved.getResponse().getContentAsString()).isEqualTo(409);
    assertThat(approved.getResponse().getContentAsString()).contains("no longer exists");
    AccessRequests.Request closed = requests.find(id);
    assertThat(closed.status()).isEqualTo(AccessRequests.REJECTED);
    assertThat(closed.note()).isEqualTo("The group no longer exists.");
  }
}
