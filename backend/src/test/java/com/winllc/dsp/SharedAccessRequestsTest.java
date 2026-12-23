package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.SharedDocuments;
import com.winllc.dsp.cluster.SharedJsonList;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.groups.AccessRequests;
import com.winllc.dsp.groups.AccessRequests.Request;
import com.winllc.dsp.web.ApiException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import net.javacrumbs.shedlock.core.LockProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;

/**
 * Access requests with the shared database are rows of {@code dsp_access_request} (GRP-13): the
 * document the older releases kept them in is imported, and the rules the whole-list store kept
 * (one open request per requester and group, a limit of open requests, one decision each, what is
 * kept of closed ones) hold across replicas. Where both stores can answer, they answer alike.
 */
@SharedDatabaseTest
class SharedAccessRequestsTest extends ApiTestSupport {
  static final String DOCUMENT = "group-access-requests";
  static final String IMPORTED = "group-access-requests-imported";
  static final String NOT_IMPORTED = "group-access-requests-not-imported";
  static final String ENGINEERING = "cn=engineering,ou=groups," + B;
  static final String SALES = "cn=sales,ou=groups," + B;
  static final String SALES_EMEA = "cn=sales-emea,ou=groups," + B;

  @DynamicPropertySource
  static void sharedDatabase(DynamicPropertyRegistry registry) {
    SharedDatabaseSupport.register(registry);
  }

  @Autowired ApplicationContext context;
  @Autowired JdbcTemplate jdbc;
  @Autowired SharedDocuments documents;
  @Autowired AccessRequests requests;
  @TempDir Path dir;

  @BeforeEach
  void noRequests() {
    requests.clear();
    jdbc.update("DELETE FROM dsp_document WHERE name IN (?, ?, ?)", DOCUMENT, IMPORTED, NOT_IMPORTED);
    requests.importAtNextRead();
  }

  /** Another replica: the same database, its own id. */
  Cluster otherReplica() {
    return new Cluster(context.getBeanProvider(JdbcTemplate.class), context.getBeanProvider(TransactionTemplate.class),
        context.getBeanProvider(SharedDocuments.class), context.getBeanProvider(LockProvider.class));
  }

  PortalProperties dataIn(Path path) throws Exception {
    Files.createDirectories(path);
    PortalProperties props = new PortalProperties();
    props.setDataDir(path.toString());
    return props;
  }

  /** The other replica's requests, with its own data directory. */
  AccessRequests onOtherReplica() throws Exception {
    return new AccessRequests(dataIn(dir.resolve("other")), mapper, otherReplica());
  }

  /** Requests kept in a file, as an installation without the database keeps them. */
  AccessRequests alone() throws Exception {
    return new AccessRequests(dataIn(dir.resolve("alone-" + System.nanoTime())), mapper, Cluster.standalone());
  }

  static String person(String uid) {
    return "uid=" + uid + ",ou=people," + B;
  }

  Request ask(AccessRequests store, String uid, String group, int maxPending) {
    String name = group.substring(3, group.indexOf(','));
    return store.add("def-groups", group, name, "default:" + uid, person(uid), uid, person(uid), "please", maxPending);
  }

  static Request stored(String id, String uid, String group, String status, Instant created, Instant decided) {
    return new Request(id, "def-groups", group, group.substring(3, group.indexOf(',')), "default:" + uid, person(uid), uid, person(uid), null,
        status, created.toString(), decided == null ? null : decided.toString(), decided == null ? null : "default:carol",
        decided == null ? null : "Carol Chen", null, null, null, null, null, null);
  }

  /** Runs the tasks at the same moment; returns what each gave, or the status and message it was refused with. */
  static List<String> together(List<Callable<String>> tasks) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<String>> done = new ArrayList<>();
      for (Callable<String> task : tasks) {
        done.add(pool.submit(() -> {
          start.await();
          try {
            return task.call();
          } catch (ApiException e) {
            return e.status().value() + " " + e.getMessage();
          }
        }));
      }
      start.countDown();
      List<String> out = new ArrayList<>();
      for (Future<String> f : done) out.add(f.get());
      return out;
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void theOlderReleasesDocumentIsImportedInItsOrderAndRemoved() throws Exception {
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    // As the older release kept them: the oldest first, nulls left out, a governed request with
    // the console's id and one still being submitted (an empty id).
    Request approved = new Request("req-a", "def-groups", ENGINEERING, "engineering", "default:dave", person("dave"), "Dave Diaz", person("dave"),
        "On call", AccessRequests.APPROVED, now.minus(Duration.ofDays(40)).toString(), now.minus(Duration.ofDays(39)).plusMillis(250).toString(),
        "default:carol", "Carol Chen", "Welcome", null, "2031-12-31", "2031-12-31", null, null);
    Request expired = new Request("req-b", "def-groups", SALES, "sales", "default:erin", null, null, person("erin"), null, AccessRequests.EXPIRED,
        now.minus(Duration.ofDays(30)).plusMillis(100).toString(), now.minus(Duration.ofDays(20)).toString(), null, null, null, 10, null, null,
        null, null);
    Request governed = new Request("req-c", "def-groups", ENGINEERING, "engineering", "default:george", person("george"), "George", person("george"),
        "Audit", AccessRequests.PENDING, now.minus(Duration.ofDays(2)).toString(), null, null, null, null, null, null, null, "gov-17",
        "awaiting-approval");
    Request submitting = new Request("req-d", "def-groups", SALES, "sales", "default:dave", person("dave"), "Dave Diaz", person("dave"), null,
        AccessRequests.PENDING, now.minus(Duration.ofDays(1)).plusMillis(999).toString(), null, null, null, null, null, null, null, "",
        AccessRequests.SUBMITTING);
    // Damaged by hand: no requester. It is left out.
    Request damaged = new Request("req-e", "def-groups", SALES, "sales", null, null, null, null, null, AccessRequests.PENDING,
        now.toString(), null, null, null, null, null, null, null, null, null);
    List<Request> inTheDocument = List.of(approved, expired, governed, submitting, damaged);
    documents.put(DOCUMENT, mapper.writeValueAsString(inTheDocument));

    AccessRequests started = onOtherReplica();
    assertThat(started.list()).containsExactly(submitting, governed, expired, approved);
    assertThat(documents.get(DOCUMENT).exists()).isFalse();
    assertThat(documents.get(IMPORTED).exists()).isTrue();
    // Every replica reads the same rows.
    assertThat(requests.pending()).containsExactly(submitting, governed);
    assertThat(requests.pendingGoverned()).containsExactly(submitting, governed);
    assertThat(requests.find("req-d").submitting()).isTrue();
    assertThat(requests.pendingOf("default:dave")).containsExactly(submitting);
    assertThat(requests.ofRequester("default:dave")).containsExactly(submitting, approved);
    assertThat(requests.decided(null)).containsExactly(approved);
    assertThat(requests.decided("default:carol")).containsExactly(approved);
    assertThat(requests.history("def-groups", "CN=Engineering, ou=groups," + B, 0, 10).items()).containsExactly(approved);
  }

  @Test
  void whatAReplicaOnTheOlderReleaseWritesIsImportedAtTheNextRead() throws Exception {
    // The older release kept the requests through this shared list, on this document: its code.
    SharedJsonList<Request> older = new SharedJsonList<>(DOCUMENT, dir.resolve("older").resolve("group-access-requests.json"), mapper,
        otherReplica(), new TypeReference<List<Request>>() {});
    Request mine = ask(requests, "dave", ENGINEERING, 10);
    // During a rolling upgrade, the older replicas see no requests: the document is gone.
    assertThat(older.list()).isEmpty();
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    Request its = stored("req-older", "erin", SALES, AccessRequests.PENDING, now, null);
    older.change(list -> list.add(its));
    assertThat(documents.get(DOCUMENT).exists()).isTrue();

    assertThat(requests.pending()).containsExactlyInAnyOrder(mine, its);
    assertThat(documents.get(DOCUMENT).exists()).isFalse();
    assertThat(older.list()).isEmpty();

    // A document holding a copy of a request already here (an older replica that had read it
    // before the import): the request this release has is the one kept.
    Request itsCopy = new Request(mine.id(), mine.definitionId(), mine.groupDn(), mine.groupName(), mine.requester(), mine.requesterDn(),
        mine.requesterName(), mine.member(), mine.reason(), AccessRequests.CANCELLED, mine.createdAt(), now.toString(), null, null, null, null,
        null, null, null, null);
    documents.put(DOCUMENT, mapper.writeValueAsString(List.of(itsCopy)));
    assertThat(requests.find(mine.id())).isEqualTo(mine);
    assertThat(documents.get(DOCUMENT).exists()).isFalse();
  }

  /**
   * P2-GRP-03: an older release took a reason with U+0000 in it (legal in the JSON document);
   * PostgreSQL takes it in no text column. Before: the import failed and the portal did not start.
   */
  @Test
  void aStoredRequestWithACharacterTheDatabaseRefusesIsImportedWithoutIt() throws Exception {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    Request good = stored("req-good", "dave", ENGINEERING, AccessRequests.PENDING, now.minusSeconds(60), null);
    Request poisoned = new Request("req-nul", "def-groups", SALES, "sales", "default:erin", person("erin"), "Erin\u0000 Evans", person("erin"),
        "please\u0000 now", AccessRequests.REJECTED, now.minusSeconds(30).toString(), now.toString(), "default:carol", "Carol Chen",
        "no\u0000 budget", null, null, null, null, null);
    documents.put(DOCUMENT, mapper.writeValueAsString(List.of(good, poisoned)));
    assertThat(documents.get(DOCUMENT).content()).contains("\\u0000");

    AccessRequests started = onOtherReplica();
    assertThat(started.list()).extracting(Request::id).containsExactly("req-nul", "req-good");
    Request imported = started.find("req-nul");
    assertThat(imported.reason()).isEqualTo("please now");
    assertThat(imported.note()).isEqualTo("no budget");
    assertThat(imported.requesterName()).isEqualTo("Erin Evans");
    assertThat(documents.get(DOCUMENT).exists()).isFalse();
    assertThat(documents.get(NOT_IMPORTED).exists()).isFalse();

    // The same in what this release writes: a console's id or state, a directory's name.
    Request mine = ask(requests, "frank", SALES, 10);
    assertThat(requests.mirror(mine.id(), "in\u0000review").governanceState()).isEqualTo("inreview");
    assertThat(requests.close(mine.id(), AccessRequests.REJECTED, "default:carol", "Carol\u0000 Chen", "not\u0000 now").note())
        .isEqualTo("not\u0000 now");
    assertThat(requests.find(mine.id()).note()).isEqualTo("not now");
    assertThat(requests.find(mine.id()).decidedByName()).isEqualTo("Carol Chen");
    // No request has such an id: not found, where the database refused the question.
    assertThat(requests.find("req\u0000-good")).isNull();
  }

  /** One request the table cannot take (too long an id, a date nobody can read) is left out and kept; the others are imported. */
  @Test
  void aRequestTheTableCannotTakeIsLeftOutAndKeptAndTheOthersAreImported() throws Exception {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    Request first = stored("req-1", "dave", ENGINEERING, AccessRequests.PENDING, now.minusSeconds(120), null);
    Request tooLong = stored("x".repeat(150), "erin", SALES, AccessRequests.PENDING, now.minusSeconds(90), null);
    Request noDate = new Request("req-3", "def-groups", SALES, "sales", "default:frank", person("frank"), "frank", person("frank"), null,
        AccessRequests.PENDING, "yesterday", null, null, null, null, null, null, null, null, null);
    Request last = stored("req-4", "george", SALES, AccessRequests.PENDING, now, null);
    documents.put(DOCUMENT, mapper.writeValueAsString(List.of(first, tooLong, noDate, last)));

    AccessRequests started = onOtherReplica();
    assertThat(started.list()).containsExactly(last, first);
    assertThat(documents.get(DOCUMENT).exists()).isFalse();
    assertThat(mapper.readValue(documents.get(NOT_IMPORTED).content(), new TypeReference<List<Request>>() {}))
        .containsExactlyInAnyOrder(tooLong, noDate);

    // Written again by a replica on the older release: still one copy of each is kept, and the rest is imported.
    Request later = stored("req-5", "dave", SALES, AccessRequests.PENDING, now.plusSeconds(1), null);
    documents.put(DOCUMENT, mapper.writeValueAsString(List.of(tooLong, later)));
    assertThat(requests.pending()).containsExactly(later, last, first);
    assertThat(documents.get(DOCUMENT).exists()).isFalse();
    assertThat(mapper.readValue(documents.get(NOT_IMPORTED).content(), new TypeReference<List<Request>>() {}))
        .containsExactlyInAnyOrder(tooLong, noDate);
  }

  /** An import that fails as a whole (the database, not a row) leaves the document, and the portal starts; it is tried again later. */
  @Test
  void anImportThatFailsDoesNotStopTheStartAndIsTriedAgain() throws Exception {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    Request waiting = stored("req-1", "dave", ENGINEERING, AccessRequests.PENDING, now, null);
    documents.put(DOCUMENT, mapper.writeValueAsString(List.of(waiting)));
    jdbc.execute("CREATE FUNCTION dsp_test_refuse() RETURNS trigger AS $$ BEGIN RAISE EXCEPTION 'not now'; END $$ LANGUAGE plpgsql");
    jdbc.execute("CREATE TRIGGER dsp_test_refuse BEFORE INSERT ON dsp_access_request FOR EACH ROW EXECUTE FUNCTION dsp_test_refuse()");
    AccessRequests started;
    try {
      started = onOtherReplica();
      assertThat(started.list()).isEmpty();
      assertThat(documents.get(DOCUMENT).exists()).isTrue();
      assertThat(documents.get(NOT_IMPORTED).exists()).isFalse();
    } finally {
      jdbc.execute("DROP TRIGGER dsp_test_refuse ON dsp_access_request");
      jdbc.execute("DROP FUNCTION dsp_test_refuse()");
    }
    // Not at every read: a document that can't be imported is tried again a minute later.
    assertThat(started.list()).isEmpty();
    assertThat(documents.get(DOCUMENT).exists()).isTrue();
    started.importAtNextRead();
    assertThat(started.list()).containsExactly(waiting);
    assertThat(documents.get(DOCUMENT).exists()).isFalse();
  }

  @Test
  void aFileFromBeforeTheDatabaseIsImportedOnceAndPutAside() throws Exception {
    Path data = dir.resolve("data");
    Files.createDirectories(data);
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    Path file = data.resolve("group-access-requests.json");
    Files.writeString(file, mapper.writeValueAsString(List.of(stored("req-1", "dave", ENGINEERING, AccessRequests.PENDING, now, null),
        stored("req-2", "erin", SALES, AccessRequests.REJECTED, now.minusSeconds(60), now))));

    AccessRequests started = new AccessRequests(dataIn(data), mapper, otherReplica());
    assertThat(started.list()).extracting(Request::id).containsExactly("req-2", "req-1");
    assertThat(file).doesNotExist();
    assertThat(data.resolve("group-access-requests.json.imported")).exists();

    // A copy found by a later start (a data directory restored from a backup) is not imported again.
    Files.writeString(file, mapper.writeValueAsString(List.of(stored("req-3", "frank", SALES, AccessRequests.PENDING, now, null))));
    new AccessRequests(dataIn(data), mapper, otherReplica());
    assertThat(requests.find("req-3")).isNull();
    assertThat(file).doesNotExist();
  }

  /**
   * P2-GRP-07: of the replicas of an installation that ran alone before, only one has the file. A
   * replica without it that starts first has nothing to say about the import; it used to record
   * "0 requests imported", and the replica with the file then skipped it and set it aside.
   */
  @Test
  void aReplicaWithoutTheFileDoesNotKeepTheReplicaWithItFromImporting() throws Exception {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    new AccessRequests(dataIn(dir.resolve("no-file")), mapper, otherReplica());
    assertThat(documents.get(IMPORTED).exists()).as("nothing was imported, so nothing is recorded").isFalse();

    Path data = dir.resolve("with-file");
    Files.createDirectories(data);
    Path file = data.resolve("group-access-requests.json");
    Files.writeString(file, mapper.writeValueAsString(List.of(stored("req-1", "dave", ENGINEERING, AccessRequests.PENDING, now, null),
        stored("req-2", "erin", SALES, AccessRequests.REJECTED, now.minusSeconds(60), now))));
    AccessRequests started = new AccessRequests(dataIn(data), mapper, otherReplica());
    assertThat(started.list()).extracting(Request::id).containsExactly("req-2", "req-1");
    assertThat(file).doesNotExist();
  }

  /** P2-GRP-07, where it already happened: the marker of the earlier releases says 0, and the file was set aside unread. */
  @Test
  void aFileSetAsideBecauseOfAnEmptyImportIsImportedAfterAll() throws Exception {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    documents.put(IMPORTED, "{\"from\":\"group-access-requests.json\",\"requests\":0}");
    Path data = dir.resolve("set-aside");
    Files.createDirectories(data);
    Path aside = data.resolve("group-access-requests.json.imported");
    Files.writeString(aside, mapper.writeValueAsString(List.of(stored("req-1", "dave", ENGINEERING, AccessRequests.PENDING, now, null))));

    AccessRequests started = new AccessRequests(dataIn(data), mapper, otherReplica());
    assertThat(started.list()).extracting(Request::id).containsExactly("req-1");
    assertThat(documents.get(IMPORTED).content()).contains("\"requests\":1");

    // Once: the request is withdrawn and pruned by hand; the next start does not bring it back.
    jdbc.update("DELETE FROM dsp_access_request WHERE id = 'req-1'");
    new AccessRequests(dataIn(data), mapper, otherReplica());
    assertThat(requests.find("req-1")).isNull();

    // A marker that says requests were imported, or one of the shared document's import, stays final.
    documents.put(IMPORTED, "{\"from\":\"group-access-requests\"}");
    Path other = dir.resolve("other-aside");
    Files.createDirectories(other);
    Files.writeString(other.resolve("group-access-requests.json.imported"),
        mapper.writeValueAsString(List.of(stored("req-9", "frank", SALES, AccessRequests.PENDING, now, null))));
    new AccessRequests(dataIn(other), mapper, otherReplica());
    assertThat(requests.find("req-9")).isNull();
  }

  /**
   * P2-GRP-11: asking and withdrawing needs nobody's decision, so withdrawn requests have a count
   * of their own (a few for each requester, and a total) and never push decisions out of the kept
   * history. Decisions keep their limit. Both stores alike; the limits lowered, the rule the same.
   */
  @Test
  void withdrawnRequestsDoNotPushDecisionsOutOfTheKeptHistory() throws Exception {
    for (AccessRequests store : List.of(requests, alone())) {
      store.limits(30, 3, 8);
      try {
        Request approved = ask(store, "erin", SALES, 5);
        store.close(approved.id(), AccessRequests.APPROVED, "default:carol", "Carol Chen", null);
        // Dave asks and withdraws more often than the whole history has room for.
        List<String> daves = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
          Request r = ask(store, "dave", ENGINEERING, 5);
          store.close(r.id(), AccessRequests.CANCELLED, "default:dave", "dave", null);
          daves.add(r.id());
        }
        // Before: the approved request was the oldest of 41 closed ones and was dropped.
        assertThat(store.history("def-groups", SALES, 0, 10).items()).extracting(Request::id).containsExactly(approved.id());
        // His newest few are kept, so his own list and the group's history still show what he did.
        assertThat(store.list(Request::withdrawn)).extracting(Request::id).containsExactly(daves.get(39), daves.get(38), daves.get(37));

        // Many requesters: the withdrawn ones have a total of their own.
        for (int i = 0; i < 10; i++) {
          Request r = ask(store, "user" + i, SALES_EMEA, 5);
          store.close(r.id(), AccessRequests.CANCELLED, "default:user" + i, "user" + i, null);
        }
        assertThat(store.list(Request::withdrawn)).hasSize(8).allMatch(r -> r.requester().startsWith("default:user"));
        assertThat(store.find(approved.id())).isNotNull();

        // A request someone else cancelled (the governance console) is a decision, not a withdrawal.
        Request governed = ask(store, "dave", SALES, 5);
        store.close(governed.id(), AccessRequests.CANCELLED, "governance", "Governance", null);
        assertThat(store.find(governed.id()).withdrawn()).isFalse();

        // Decisions keep their own limit: the oldest go first.
        for (int i = 0; i < 33; i++) {
          Request r = ask(store, "asker" + i, SALES, 5);
          store.close(r.id(), AccessRequests.REJECTED, "default:carol", "Carol Chen", "No");
        }
        assertThat(store.list(r -> !r.pending() && !r.withdrawn())).hasSize(30);
        assertThat(store.find(approved.id())).isNull();
        assertThat(store.list(Request::withdrawn)).hasSize(8);
      } finally {
        store.defaultLimits();
      }
    }
  }

  /**
   * One requester's withdrawals beyond the few kept for them take nobody else's place: the total
   * counts what the requester's own limit keeps. The table counted every withdrawn row, so one
   * person asking and withdrawing a thousand times removed everyone else's withdrawn requests from
   * their lists; the file store never did. Both stores alike.
   */
  @Test
  void oneRequestersManyWithdrawalsDoNotRemoveTheOthers() throws Exception {
    for (AccessRequests store : List.of(requests, alone())) {
      store.limits(30, 2, 4);
      try {
        List<String> others = new ArrayList<>();
        for (String uid : List.of("erin", "bob", "carol")) {
          Request r = ask(store, uid, SALES, 5);
          store.close(r.id(), AccessRequests.CANCELLED, "default:" + uid, uid, null);
          others.add(r.id());
        }
        List<String> daves = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
          Request r = ask(store, "dave", ENGINEERING, 5);
          store.close(r.id(), AccessRequests.CANCELLED, "default:dave", "dave", null);
          daves.add(r.id());
        }
        // Dave's newest two, and the two newest of the others: four in all.
        assertThat(store.list(Request::withdrawn)).extracting(Request::id)
            .containsExactly(daves.get(11), daves.get(10), others.get(2), others.get(1));
      } finally {
        store.defaultLimits();
      }
    }
  }

  /**
   * P2-GRP-12: what the portal closed is nobody's decision, whatever a user's login is, in either
   * store; so is a row an earlier release wrote, which has the same key and name.
   */
  @Test
  void whatThePortalClosedIsNoUsersDecisionInEitherStore() throws Exception {
    for (AccessRequests store : List.of(requests, alone())) {
      Request byPortal = ask(store, "dave", SALES, 5);
      store.closeByPortal(byPortal.id(), AccessRequests.REJECTED, "The group was deleted.");
      // What an earlier release wrote has the same key and name.
      Request earlierRelease = ask(store, "erin", SALES, 5);
      store.closeByPortal(earlierRelease.id(), AccessRequests.REJECTED, "The group was deleted.");
      // A user whose login is "system" decided this one, under their own name.
      Request own = ask(store, "dave", ENGINEERING, 5);
      store.close(own.id(), AccessRequests.APPROVED, "system", "Sy Stem", null);
      // And one whose name was not recorded.
      Request unnamed = ask(store, "erin", ENGINEERING, 5);
      store.close(unnamed.id(), AccessRequests.REJECTED, "system", null, null);
      // And a user who has the portal's name too: the pair is the portal's alone, so theirs is
      // recorded under the login.
      Request namesake = ask(store, "bob", ENGINEERING, 5);
      store.close(namesake.id(), AccessRequests.REJECTED, "system", "Directory Services Portal", null);

      assertThat(store.decided("system")).extracting(Request::id).containsExactlyInAnyOrder(own.id(), unnamed.id(), namesake.id());
      assertThat(store.decided(null)).extracting(Request::id)
          .containsExactlyInAnyOrder(byPortal.id(), earlierRelease.id(), own.id(), unnamed.id(), namesake.id());
      assertThat(store.find(byPortal.id()).byPortal()).isTrue();
      assertThat(store.find(own.id()).byPortal()).isFalse();
      assertThat(store.find(namesake.id()).byPortal()).isFalse();
    }
  }

  @Test
  void aRequesterHasOneOpenRequestPerGroupWhicheverReplicaTheyAsk() throws Exception {
    AccessRequests other = onOtherReplica();
    List<Callable<String>> clicks = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      AccessRequests on = i % 2 == 0 ? requests : other;
      String group = i % 2 == 0 ? ENGINEERING : "CN=Engineering, OU=Groups," + B;
      clicks.add(() -> {
        ask(on, "dave", group, 10);
        return "added";
      });
    }
    List<String> outcomes = together(clicks);
    assertThat(outcomes).filteredOn("added"::equals).hasSize(1);
    assertThat(outcomes).filteredOn(o -> o.equals("409 You already asked to join this group")).hasSize(7);
    assertThat(requests.pendingOf("default:dave")).hasSize(1);
  }

  @Test
  void theLimitOfOpenRequestsHoldsAcrossReplicas() throws Exception {
    AccessRequests other = onOtherReplica();
    List<Callable<String>> asks = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      AccessRequests on = i % 2 == 0 ? requests : other;
      String group = "cn=team" + i + ",ou=groups," + B;
      asks.add(() -> {
        ask(on, "dave", group, 3);
        return "added";
      });
    }
    List<String> outcomes = together(asks);
    assertThat(outcomes).filteredOn("added"::equals).hasSize(3);
    assertThat(outcomes).filteredOn(o -> o.startsWith("409 You have 3 open requests")).hasSize(7);
    assertThat(requests.pendingOf("default:dave")).hasSize(3);
  }

  @Test
  void aRequestIsDecidedOnce() throws Exception {
    AccessRequests other = onOtherReplica();
    Request open = ask(requests, "dave", ENGINEERING, 10);
    List<String> outcomes = together(List.of(
        () -> requests.close(open.id(), AccessRequests.APPROVED, "default:carol", "Carol Chen", null).status(),
        () -> other.close(open.id(), AccessRequests.REJECTED, "default:admin", "Ada Admin", "No").status()));
    String decided = outcomes.stream().filter(o -> !o.startsWith("409")).findFirst().orElseThrow();
    assertThat(outcomes).containsExactlyInAnyOrder(decided, "409 This request was already " + decided);
    assertThat(requests.find(open.id()).status()).isEqualTo(decided);

    assertThatThrownBy(() -> requests.expire(open.id(), Instant.now(), 7)).isInstanceOfSatisfying(ApiException.class,
        e -> assertThat(e.status().value()).isEqualTo(409));
    assertThatThrownBy(() -> requests.close("req-missing", AccessRequests.APPROVED, "default:carol", "Carol Chen", null))
        .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(404));
  }

  /** The requesters of a list, in its order. */
  static List<String> who(List<Request> list) {
    return list.stream().map(r -> r.requester() + "@" + r.groupName() + ":" + r.status()).toList();
  }

  @Test
  void aGroupsPastRequestsArePagedTheMostRecentlyClosedFirstInBothStores() throws Exception {
    List<Integer> order = new ArrayList<>();
    for (int i = 0; i < 25; i++) order.add(i);
    Collections.shuffle(order, new Random(7));
    Instant base = Instant.now().minus(Duration.ofDays(10)).truncatedTo(ChronoUnit.SECONDS);
    List<String> expected = new ArrayList<>();
    for (int minute = 24; minute >= 0; minute--) expected.add("default:user" + order.indexOf(minute) + "@engineering:expired");

    for (AccessRequests store : List.of(requests, alone())) {
      for (int i = 0; i < 25; i++) {
        Request r = ask(store, "user" + i, ENGINEERING, 10);
        // Closed in another order than they were made; half on a whole second.
        store.expire(r.id(), base.plus(Duration.ofMinutes(order.get(i))).plusMillis(i % 2 == 0 ? 0 : 250), 7);
      }
      // Neither an open request nor another group's closed one is in the group's history.
      ask(store, "waiting", ENGINEERING, 10);
      Request elsewhere = ask(store, "user0", SALES, 10);
      store.close(elsewhere.id(), AccessRequests.REJECTED, "default:carol", "Carol Chen", null);

      AccessRequests.History first = store.history("def-groups", "CN=Engineering,ou=groups," + B, 0, 10);
      assertThat(first.total()).isEqualTo(25);
      assertThat(who(first.items())).containsExactlyElementsOf(expected.subList(0, 10));
      AccessRequests.History third = store.history("def-groups", ENGINEERING, 20, 10);
      assertThat(third.total()).isEqualTo(25);
      assertThat(who(third.items())).containsExactlyElementsOf(expected.subList(20, 25));
      assertThat(store.history("def-groups", ENGINEERING, 30, 10).items()).isEmpty();
    }
  }

  @Test
  void closedRequestsBeyondWhatIsKeptAreRemoved() throws Exception {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    List<Request> stored = new ArrayList<>();
    stored.add(stored("req-ancient", "old", SALES, AccessRequests.APPROVED, now.minus(Duration.ofDays(401)), now.minus(Duration.ofDays(400))));
    // Open requests are kept however old.
    stored.add(stored("req-waiting", "patient", SALES, AccessRequests.PENDING, now.minus(Duration.ofDays(400)), null));
    for (int i = 0; i < 5_003; i++) {
      Instant decided = now.minus(Duration.ofDays(300)).plusSeconds(i);
      stored.add(stored("req-" + i, "u" + i, ENGINEERING, AccessRequests.REJECTED, decided.minusSeconds(30), decided));
    }
    documents.put(DOCUMENT, mapper.writeValueAsString(stored));
    assertThat(requests.find("req-ancient")).isNotNull();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_access_request WHERE status <> 'pending'", Integer.class)).isEqualTo(5_004);

    ask(requests, "newcomer", ENGINEERING, 10);

    assertThat(jdbc.queryForObject("SELECT count(*) FROM dsp_access_request WHERE status <> 'pending'", Integer.class)).isEqualTo(5_000);
    assertThat(requests.find("req-ancient")).isNull();
    assertThat(List.of("req-0", "req-1", "req-2").stream().map(requests::find)).containsOnlyNulls();
    assertThat(requests.find("req-3")).isNotNull();
    assertThat(requests.find("req-waiting").pending()).isTrue();
  }

  @Test
  void aRenamedGroupTakesItsOpenRequestsInBothStores() throws Exception {
    for (AccessRequests store : List.of(requests, alone())) {
      Request dave = ask(store, "dave", SALES, 10);
      Request george = ask(store, "george", SALES, 10);
      // George had asked for a group of the new name before (a stale request): he keeps that one.
      Request georgeThere = ask(store, "george", SALES_EMEA, 10);
      Request decided = ask(store, "erin", SALES, 10);
      store.close(decided.id(), AccessRequests.REJECTED, "default:carol", "Carol Chen", null);
      Request otherDefinition = store.add("def-other", SALES, "sales", "default:dave", person("dave"), "dave", person("dave"), null, 10);

      assertThat(store.regroup("def-groups", "CN=Sales, ou=groups," + B, SALES_EMEA, "sales-emea")).isEqualTo(1);
      assertThat(store.find(dave.id()).groupDn()).isEqualTo(SALES_EMEA);
      assertThat(store.find(dave.id()).groupName()).isEqualTo("sales-emea");
      assertThat(store.find(george.id()).groupDn()).isEqualTo(SALES);
      assertThat(store.find(decided.id()).groupDn()).isEqualTo(SALES);
      assertThat(store.find(otherDefinition.id()).groupDn()).isEqualTo(SALES);
      assertThat(store.pendingIn("def-groups", SALES_EMEA)).extracting(Request::id).containsExactlyInAnyOrder(dave.id(), georgeThere.id());
      assertThat(store.pendingInGroup(SALES)).extracting(Request::id).containsExactlyInAnyOrder(george.id(), otherDefinition.id());

      // Without a new name, the name stays.
      assertThat(store.regroup("def-groups", SALES_EMEA, "cn=sales-apac,ou=groups," + B, null)).isEqualTo(2);
      assertThat(store.find(dave.id()).groupName()).isEqualTo("sales-emea");
    }
  }

  @Test
  void aDecisionThatCouldNotBeCarriedOutIsReopenedUnlessItChangedInBothStores() throws Exception {
    for (AccessRequests store : List.of(requests, alone())) {
      Request open = ask(store, "dave", ENGINEERING, 10);
      Request approved = store.close(open.id(), AccessRequests.APPROVED, "default:carol", "Carol Chen", "ok", "2031-01-31");
      store.reopen(approved);
      assertThat(store.find(open.id())).isEqualTo(open);

      // A copy of an earlier decision doesn't reopen a later one.
      Request rejected = store.close(open.id(), AccessRequests.REJECTED, "default:admin", "Ada Admin", "no");
      store.reopen(approved);
      assertThat(store.find(open.id())).isEqualTo(rejected);

      // Nor a request whose requester has asked again since.
      Request again = ask(store, "dave", ENGINEERING, 10);
      store.reopen(rejected);
      assertThat(store.find(open.id())).isEqualTo(rejected);
      assertThat(store.pendingOf("default:dave")).containsExactly(again);
    }
  }

  @Test
  void aGovernedRequestBeingSubmittedIsAttachedOrForgottenInBothStores() throws Exception {
    for (AccessRequests store : List.of(requests, alone())) {
      Request sent = store.add("def-groups", ENGINEERING, "engineering", "default:dave", person("dave"), "dave", person("dave"), null, null, 10, "",
          AccessRequests.SUBMITTING);
      Request refused = store.add("def-groups", SALES, "sales", "default:dave", person("dave"), "dave", person("dave"), null, null, 10, "",
          AccessRequests.SUBMITTING);
      assertThat(store.find(sent.id()).submitting()).isTrue();

      Request attached = store.attach(sent.id(), "gov-42", "awaiting-approval");
      assertThat(attached.governanceId()).isEqualTo("gov-42");
      assertThat(store.find(sent.id())).isEqualTo(attached);
      // Only a request still being submitted is forgotten.
      store.discard(sent.id());
      store.discard(refused.id());
      assertThat(store.find(sent.id())).isNotNull();
      assertThat(store.find(refused.id())).isNull();

      assertThat(store.mirror(sent.id(), "escalated").governanceState()).isEqualTo("escalated");
      store.close(sent.id(), AccessRequests.APPROVED, "governance", "Governance", null);
      assertThat(store.mirror(sent.id(), "closed")).isNull();
      assertThat(store.attach(sent.id(), "gov-43", "x")).isNull();
      assertThat(store.find(sent.id()).governanceState()).isEqualTo("escalated");
    }
  }

  @Test
  void bothStoresListTheSameRequestsInTheSameOrder() throws Exception {
    AccessRequests table = requests;
    AccessRequests file = alone();
    Random random = new Random(42);
    List<String> users = List.of("dave", "erin", "frank", "george", "hana");
    List<String> groups = List.of(ENGINEERING, SALES, SALES_EMEA, "cn=hr,ou=groups," + B);
    List<String> deciders = List.of("default:carol", "default:admin");
    for (int step = 0; step < 300; step++) {
      String user = users.get(random.nextInt(users.size()));
      String group = groups.get(random.nextInt(groups.size()));
      int action = random.nextInt(4);
      String decider = deciders.get(random.nextInt(deciders.size()));
      boolean governed = random.nextInt(5) == 0;
      int pick = random.nextInt(1_000);
      String status = random.nextInt(4) == 0 ? AccessRequests.CANCELLED : action == 2 ? AccessRequests.APPROVED : AccessRequests.REJECTED;
      List<String> outcomes = new ArrayList<>();
      for (AccessRequests store : List.of(table, file)) {
        try {
          if (action <= 1) {
            if (governed) {
              store.add("def-groups", group, "g", "default:" + user, person(user), user, person(user), null, null, 4, "gov-" + step, "open");
            } else {
              ask(store, user, group, 4);
            }
          } else {
            List<Request> mine = store.pendingOf("default:" + user);
            if (mine.isEmpty()) {
              outcomes.add("nothing open");
              continue;
            }
            store.close(mine.get(pick % mine.size()).id(), status, decider, decider, null);
          }
          outcomes.add("done");
        } catch (ApiException e) {
          outcomes.add(e.status().value() + " " + e.getMessage());
        }
      }
      assertThat(outcomes.get(0)).as("step %d", step).isEqualTo(outcomes.get(1));
    }
    List<Function<AccessRequests, List<Request>>> lists = List.of(AccessRequests::list, AccessRequests::pending,
        s -> s.pendingOf("default:dave"), s -> s.ofRequester("default:erin"), s -> s.pendingIn("def-groups", "CN=Sales,ou=groups," + B),
        s -> s.pendingInGroup(ENGINEERING), AccessRequests::pendingGoverned, s -> s.decided(null), s -> s.decided("default:carol"),
        s -> s.history("def-groups", SALES_EMEA, 0, 50).items());
    for (Function<AccessRequests, List<Request>> list : lists) {
      assertThat(who(list.apply(table))).isEqualTo(who(list.apply(file)));
    }
    assertThat(table.list()).isNotEmpty();
  }
}
