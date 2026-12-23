package com.winllc.dsp.groups;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.LDAPException;
import com.winllc.dsp.audit.AuditJson;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.SharedDocuments;
import com.winllc.dsp.cluster.SharedJsonList;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.util.LogSafe;
import com.winllc.dsp.web.ApiException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Requests to join groups: in {@code group-access-requests.json} in the data directory, or with the
 * shared database one row each in {@code dsp_access_request} (Flyway V15). Open requests are kept
 * until decided or cancelled; closed ones for {@link #KEEP_FOR}, at most {@link #KEEP_CLOSED} of
 * them (the oldest go first). Requests their requester withdrew are counted apart, a few for each
 * requester ({@link #KEEP_WITHDRAWN_EACH}, {@link #KEEP_WITHDRAWN} in all): asking and withdrawing
 * needs nobody's decision, so one user could otherwise push everyone's decided requests out of the
 * kept history (P2-GRP-11). The audit trail keeps every request and decision for good.
 *
 * <p>Before the table, the shared database kept every request in one document
 * ({@value #DOCUMENT}), read whole by every replica and written whole on every change, a few
 * megabytes at the {@link #KEEP_CLOSED} limit (GRP-13). At startup the document is imported into
 * the table and removed. A replica still on the older release during a rolling upgrade then sees no
 * requests (the document is gone), and a request it records writes the document again: replicas on
 * this release import it at their next read, at most every {@code DSP_CONFIG_REFRESH}.
 */
@Component
public class AccessRequests {
  private static final Logger log = LoggerFactory.getLogger(AccessRequests.class);
  static final String DOCUMENT = "group-access-requests";
  static final String FILE = "group-access-requests.json";
  /** The shared document saying that the data directory's file was imported into the table. */
  static final String IMPORTED = "group-access-requests-imported";
  /** The shared document that keeps the requests an import could not put in the table, as they were stored. */
  static final String NOT_IMPORTED = "group-access-requests-not-imported";
  static final Duration KEEP_FOR = Duration.ofDays(365);
  static final int KEEP_CLOSED = 5_000;
  /** The withdrawn requests kept for one requester, and for everyone together. */
  static final int KEEP_WITHDRAWN_EACH = 20;
  static final int KEEP_WITHDRAWN = 1_000;
  /** The limits in use: the constants, lower in tests. */
  private volatile int keepClosed = KEEP_CLOSED;
  private volatile int keepWithdrawnEach = KEEP_WITHDRAWN_EACH;
  private volatile int keepWithdrawn = KEEP_WITHDRAWN;

  /** Other limits than the constants, for tests of what is kept; {@link #defaultLimits} puts the constants back. */
  public void limits(int closed, int withdrawnEach, int withdrawn) {
    keepClosed = closed;
    keepWithdrawnEach = withdrawnEach;
    keepWithdrawn = withdrawn;
  }

  public void defaultLimits() {
    limits(KEEP_CLOSED, KEEP_WITHDRAWN_EACH, KEEP_WITHDRAWN);
  }

  /**
   * Who closed a request that no user decided: the portal itself (the group is gone, or the
   * governance console never confirmed the request). The key is a word a login may also be, so
   * what tells the two apart is the pair with the name, written only by {@link #closeByPortal}
   * and never listed as a user's own decision ({@link #decided}; P2-GRP-12).
   */
  static final String PORTAL_KEY = "system";
  static final String PORTAL_NAME = "Directory Services Portal";

  public static final String PENDING = "pending";
  public static final String APPROVED = "approved";
  public static final String REJECTED = "rejected";
  public static final String CANCELLED = "cancelled";
  /** Nobody answered within the definition's {@code requestExpiryDays}. */
  public static final String EXPIRED = "expired";
  /**
   * The {@code governanceState} of a governed request recorded here before it is sent to the
   * console (its {@code governanceId} still empty), so the duplicate and open-request checks come
   * first (GRP-04).
   */
  public static final String SUBMITTING = "submitting";

  /**
   * A request by {@code requester} (their {@code SessionUser.key()}; {@code requesterDn},
   * {@code requesterName} for display) to be added to {@code groupDn} of {@code definitionId} as
   * {@code member} (their DN, or their login name for memberUid groups). {@code expiredAfterDays}:
   * for an expired request, how long it had waited. {@code until}: the last day of the access
   * asked for (a day, UTC, as {@code yyyy-MM-dd}; none: no end asked); {@code grantedUntil}: the
   * end date an approval gave the membership (none: no end). Fields added after the first release
   * are objects, so requests stored without them are still read. In governed mode
   * {@code governanceId} is the request's id in the governance console and {@code governanceState}
   * its state there, as last read.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Request(String id, String definitionId, String groupDn, String groupName, String requester, String requesterDn,
      String requesterName, String member, String reason, String status, String createdAt, String decidedAt, String decidedBy,
      String decidedByName, String note, Integer expiredAfterDays, String until, String grantedUntil, String governanceId,
      String governanceState) {

    public boolean pending() {
      return PENDING.equals(status);
    }

    /**
     * When the request was closed (when it was made, while it is open), to order requests by. The
     * stored texts must not be compared as text: an instant on a whole second is written without
     * a fraction ("...:10Z") and so sorts after every other instant of that second ("...:10.250Z").
     */
    /** Withdrawn by the one who asked: closed without anyone's decision. */
    public boolean withdrawn() {
      return CANCELLED.equals(status) && requester != null && requester.equals(decidedBy);
    }

    /** Closed by the portal itself, not by a user ({@link AccessRequests#closeByPortal}). */
    public boolean byPortal() {
      return PORTAL_KEY.equals(decidedBy) && PORTAL_NAME.equals(decidedByName);
    }

    public Instant closedAt() {
      return Instant.parse(decidedAt != null ? decidedAt : createdAt);
    }

    Request reopened() {
      return new Request(id, definitionId, groupDn, groupName, requester, requesterDn, requesterName, member, reason, PENDING, createdAt, null,
          null, null, null, null, until, null, governanceId, governanceState);
    }

    Request closed(String newStatus, String at, String by, String byName, String withNote, String withGrantedUntil) {
      return new Request(id, definitionId, groupDn, groupName, requester, requesterDn, requesterName, member, reason, newStatus, createdAt, at,
          by, byName, withNote, null, until, withGrantedUntil, governanceId, governanceState);
    }

    Request expired(String at, int afterDays) {
      return new Request(id, definitionId, groupDn, groupName, requester, requesterDn, requesterName, member, reason, EXPIRED, createdAt, at,
          null, null, null, afterDays, until, null, governanceId, governanceState);
    }

    Request mirrored(String state) {
      return new Request(id, definitionId, groupDn, groupName, requester, requesterDn, requesterName, member, reason, status, createdAt,
          decidedAt, decidedBy, decidedByName, note, expiredAfterDays, until, grantedUntil, governanceId, state);
    }

    Request governedAs(String id2, String state) {
      return new Request(id, definitionId, groupDn, groupName, requester, requesterDn, requesterName, member, reason, status, createdAt,
          decidedAt, decidedBy, decidedByName, note, expiredAfterDays, until, grantedUntil, id2, state);
    }

    /** The same request of a person whose entry was renamed: what approving it adds, and who asked, under the new DN. */
    Request renamed(String newMember, String newRequesterDn) {
      return new Request(id, definitionId, groupDn, groupName, requester, newRequesterDn, requesterName, newMember, reason, status, createdAt,
          decidedAt, decidedBy, decidedByName, note, expiredAfterDays, until, grantedUntil, governanceId, governanceState);
    }

    Request inGroup(String dn, String name) {
      return new Request(id, definitionId, dn, name, requester, requesterDn, requesterName, member, reason, status, createdAt, decidedAt,
          decidedBy, decidedByName, note, expiredAfterDays, until, grantedUntil, governanceId, governanceState);
    }

    /** Decided in the governance console rather than by the group's owners. */
    public boolean governed() {
      return governanceId != null;
    }

    /** Governed, and recorded here but not (yet) in the console. */
    public boolean submitting() {
      return governed() && SUBMITTING.equals(governanceState);
    }
  }

  /** A page of a group's closed requests, and how many it has in all. */
  public record History(List<Request> items, int total) {}

  /** Where the requests are kept: the file (alone) or the table (shared database). */
  private interface Store {
    List<Request> all();

    List<Request> where(Predicate<Request> filter, String sql, Object... args);

    int countPendingOf(String requester);

    List<OpenGroup> pendingOfOthers(String requester);

    Request find(String id);

    void add(Request r, int maxPendingPerUser);

    Request close(String id, UnaryOperator<Request> closing);

    Request update(String id, UnaryOperator<Request> change, String sqlSet, Object... args);

    void discard(String id);

    int regroup(String definitionId, String groupDn, String newDn, String newName);

    void reopen(Request closed);

    History history(String definitionId, String groupDn, int offset, int limit);

    void clear();
  }

  private final Store store;
  private final Clock clock;

  @Autowired
  public AccessRequests(PortalProperties props, JsonMapper mapper, Cluster cluster) {
    this(Path.of(props.getDataDir()).toAbsolutePath().resolve(FILE), mapper, cluster, Clock.systemUTC());
  }

  AccessRequests(Path file, JsonMapper mapper, Cluster cluster, Clock clock) {
    this.clock = clock;
    this.store = cluster.shared() ? new TableStore(file, mapper, cluster) : new FileStore(file, mapper, cluster);
  }

  private String now() {
    return clock.instant().truncatedTo(ChronoUnit.MILLIS).toString();
  }

  /** The SHA-256 of the normalized group DN: what the table finds a group's requests by. */
  static String groupKey(String groupDn) {
    String normal;
    try {
      normal = new DN(groupDn).toNormalizedString();
    } catch (LDAPException e) {
      normal = groupDn.toLowerCase(Locale.ROOT);
    }
    return AuditJson.sha256Hex(normal);
  }

  /** Every kept request, newest first. */
  public List<Request> list() {
    return store.all();
  }

  /** The open requests, newest first. */
  public List<Request> pending() {
    return store.where(Request::pending, "status = 'pending'");
  }

  /**
   * A group with open requests that are decided here (not in the governance console), and how
   * many of them there are.
   */
  public record OpenGroup(String definitionId, String groupDn, int count) {}

  /** How many open requests a requester has, without reading them (P2-GRP-01). */
  public int countPendingOf(String requester) {
    return store.countPendingOf(requester);
  }

  /**
   * The groups with open requests of others that their owners decide (governed requests are left
   * out), each with the number of such requests: what the navigation's counter needs, without the
   * requests themselves (P2-GRP-01).
   */
  public List<OpenGroup> pendingOfOthers(String requester) {
    return store.pendingOfOthers(requester);
  }

  /** The open requests of a requester ({@code SessionUser.key()}), newest first. */
  public List<Request> pendingOf(String requester) {
    return store.where(r -> r.pending() && r.requester().equals(requester), "status = 'pending' AND requester = ?", requester);
  }

  /** A requester's kept requests, open and closed, newest first. */
  public List<Request> ofRequester(String requester) {
    return store.where(r -> r.requester().equals(requester), "requester = ?", requester);
  }

  /** The open requests for a group of a definition, newest first. */
  public List<Request> pendingIn(String definitionId, String groupDn) {
    return store.where(r -> r.pending() && r.definitionId().equals(definitionId) && Dns.equal(r.groupDn(), groupDn),
        "status = 'pending' AND definition_id = ? AND group_key = ?", definitionId, groupKey(groupDn));
  }

  /** The open requests for a group, in any definition, newest first. */
  public List<Request> pendingInGroup(String groupDn) {
    return store.where(r -> r.pending() && Dns.equal(r.groupDn(), groupDn), "status = 'pending' AND group_key = ?", groupKey(groupDn));
  }

  /** The open requests decided in the governance console, newest first. */
  public List<Request> pendingGoverned() {
    return store.where(r -> r.pending() && r.governed(), "status = 'pending' AND governance_id IS NOT NULL");
  }

  /**
   * Approved and rejected requests, newest first: all of them ({@code decidedBy} null), or those a
   * user decided here: never a governed one, decided in the console, nor one the portal closed,
   * whatever the user's login is.
   */
  public List<Request> decided(String decidedBy) {
    Predicate<Request> decided = r -> APPROVED.equals(r.status()) || REJECTED.equals(r.status());
    if (decidedBy == null) return store.where(decided, "status IN ('approved', 'rejected')");
    return store.where(decided.and(r -> !r.governed() && !r.byPortal() && decidedBy.equals(r.decidedBy())),
        "status IN ('approved', 'rejected') AND governance_id IS NULL AND decided_by = ? "
            + "AND NOT (decided_by = ? AND decided_by_name IS NOT DISTINCT FROM ?)", decidedBy, PORTAL_KEY, PORTAL_NAME);
  }

  /** A page of a group's closed requests, the most recently closed first. */
  public History history(String definitionId, String groupDn, int offset, int limit) {
    return store.history(definitionId, groupDn, Math.max(0, offset), Math.max(1, limit));
  }

  /** Every kept request matching {@code filter}, newest first (reads them all: for tests and small lists). */
  public List<Request> list(Predicate<Request> filter) {
    return list().stream().filter(filter).toList();
  }

  public Request find(String id) {
    return store.find(id);
  }

  /** Adds a pending request, unless the requester already has one for the group (409). */
  public Request add(String definitionId, String groupDn, String groupName, String requester, String requesterDn, String requesterName,
      String member, String reason, int maxPendingPerUser) {
    return add(definitionId, groupDn, groupName, requester, requesterDn, requesterName, member, reason, null, maxPendingPerUser);
  }

  /** As above, for access until the end of {@code until} (a day as {@code yyyy-MM-dd}; null: no end asked). */
  public Request add(String definitionId, String groupDn, String groupName, String requester, String requesterDn, String requesterName,
      String member, String reason, String until, int maxPendingPerUser) {
    return add(definitionId, groupDn, groupName, requester, requesterDn, requesterName, member, reason, until, maxPendingPerUser, null, null);
  }

  /** As above, for a request the governance console decides ({@code governanceId}). */
  public Request add(String definitionId, String groupDn, String groupName, String requester, String requesterDn, String requesterName,
      String member, String reason, String until, int maxPendingPerUser, String governanceId, String governanceState) {
    Request r = new Request("req-" + UUID.randomUUID(), definitionId, groupDn, groupName, requester, requesterDn, requesterName, member, reason,
        PENDING, now(), null, null, null, null, null, until, null, governanceId, governanceState);
    store.add(r, maxPendingPerUser);
    return r;
  }

  /** The checks before a request is added, on the requester's open requests. */
  static void admit(List<Request> mine, Request r, int maxPendingPerUser) {
    if (mine.stream().anyMatch(x -> x.definitionId().equals(r.definitionId()) && Dns.equal(x.groupDn(), r.groupDn()))) {
      throw new ApiException(HttpStatus.CONFLICT, "You already asked to join this group");
    }
    if (mine.size() >= maxPendingPerUser) {
      throw new ApiException(HttpStatus.CONFLICT, "You have " + mine.size() + " open requests; wait for some to be decided first");
    }
  }

  /** Closes a pending request (409 when it was decided or cancelled meanwhile); returns it closed. */
  public Request close(String id, String status, String by, String byName, String note) {
    return close(id, status, by, byName, note, null);
  }

  /** Closes a pending request as the portal itself: no user decided it ({@link #PORTAL_KEY}). */
  public Request closeByPortal(String id, String status, String note) {
    return closeAs(id, status, PORTAL_KEY, PORTAL_NAME, note, null);
  }

  /**
   * As above; {@code grantedUntil}: the end date an approval gives the membership (null: none).
   * The portal's own pair of key and name is its alone: a user whose login and display name are
   * that pair is recorded under the login, so what reads as closed by the portal was.
   */
  public Request close(String id, String status, String by, String byName, String note, String grantedUntil) {
    return closeAs(id, status, by, PORTAL_KEY.equals(by) && PORTAL_NAME.equals(byName) ? by : byName, note, grantedUntil);
  }

  private Request closeAs(String id, String status, String by, String byName, String note, String grantedUntil) {
    String at = now();
    return store.close(id, r -> r.closed(status, at, by, byName, note, grantedUntil));
  }

  /**
   * Closes a pending request as expired at {@code at}, after {@code afterDays} without an answer
   * (409 when it was decided or cancelled meanwhile, so one caller only expires it).
   */
  public Request expire(String id, Instant at, int afterDays) {
    return store.close(id, r -> r.expired(at.truncatedTo(ChronoUnit.MILLIS).toString(), afterDays));
  }

  /**
   * With the shared database: the older releases' document is looked for at the next read, not a
   * minute after an import that failed (for tests; a running portal tries again by itself).
   */
  public void importAtNextRead() {
    if (store instanceof TableStore table) table.documentCheckedAt.set(0);
  }

  /** Records the state a governed request has in the console, while it is still pending here. */
  public Request mirror(String id, String state) {
    return store.update(id, r -> r.mirrored(state), "governance_state = ?", state);
  }

  /** Records the console's id and state for a request {@linkplain #SUBMITTING being submitted}; null when it went meanwhile. */
  public Request attach(String id, String governanceId, String state) {
    return store.update(id, r -> r.governedAs(governanceId, state), "governance_id = ?, governance_state = ?", governanceId, state);
  }

  /** Forgets a request {@linkplain #SUBMITTING being submitted} that the console refused: it never was one. */
  public void discard(String id) {
    store.discard(id);
  }

  /** An open request of a person whose entry was renamed: it adds them, and names them, under the new DN; null when it is no longer open. */
  public Request renamed(String id, String member, String requesterDn) {
    return store.update(id, r -> r.renamed(member, requesterDn), "member = ?, requester_dn = ?", member, requesterDn);
  }

  /** Moves the open requests for a group to its new DN (and name) after a rename; returns how many. */
  public int regroup(String definitionId, String groupDn, String newDn, String newName) {
    return store.regroup(definitionId, groupDn, newDn, newName);
  }

  /**
   * Puts a request {@link #close} just closed back to pending (the decision could not be carried
   * out), unless it changed since.
   */
  public void reopen(Request closed) {
    store.reopen(closed);
  }

  /** Removes every request (tests reset the portal's state with it). */
  public void clear() {
    store.clear();
  }

  /** Whether a closed request is past what is kept: older than {@link #KEEP_FOR}. */
  private boolean tooOld(Request r, Instant cutoff) {
    return !r.pending() && r.decidedAt() != null && Instant.parse(r.decidedAt()).isBefore(cutoff);
  }

  // ---------------------------------------------------------------------------------------------
  // Alone: the file, read whole and written whole (as before this release).
  // ---------------------------------------------------------------------------------------------

  private final class FileStore implements Store {
    private final SharedJsonList<Request> requests;

    FileStore(Path file, JsonMapper mapper, Cluster cluster) {
      this.requests = new SharedJsonList<>(DOCUMENT, file, mapper, cluster, new TypeReference<List<Request>>() {});
    }

    @Override
    public List<Request> all() {
      return requests.list().reversed();
    }

    @Override
    public List<Request> where(Predicate<Request> filter, String sql, Object... args) {
      return all().stream().filter(filter).toList();
    }

    @Override
    public int countPendingOf(String requester) {
      int n = 0;
      for (Request r : requests.list()) if (r.pending() && r.requester().equals(requester)) n++;
      return n;
    }

    @Override
    public List<OpenGroup> pendingOfOthers(String requester) {
      java.util.Map<String, int[]> counts = new java.util.LinkedHashMap<>();
      java.util.Map<String, Request> first = new java.util.HashMap<>();
      for (Request r : requests.list()) {
        if (!r.pending() || r.governed() || r.requester().equals(requester)) continue;
        String key = r.definitionId() + "\u0000" + groupKey(r.groupDn());
        counts.computeIfAbsent(key, k -> new int[1])[0]++;
        first.putIfAbsent(key, r);
      }
      List<OpenGroup> out = new ArrayList<>(counts.size());
      counts.forEach((key, n) -> out.add(new OpenGroup(first.get(key).definitionId(), first.get(key).groupDn(), n[0])));
      return out;
    }

    @Override
    public Request find(String id) {
      return requests.list().stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
    }

    @Override
    public void add(Request r, int maxPendingPerUser) {
      change(list -> {
        admit(list.stream().filter(x -> x.pending() && x.requester().equals(r.requester())).toList(), r, maxPendingPerUser);
        list.add(r);
      });
    }

    @Override
    public Request close(String id, UnaryOperator<Request> closing) {
      Request[] out = new Request[1];
      change(list -> {
        for (int i = 0; i < list.size(); i++) {
          Request r = list.get(i);
          if (!r.id().equals(id)) continue;
          if (!r.pending()) throw new ApiException(HttpStatus.CONFLICT, "This request was already " + r.status());
          out[0] = closing.apply(r);
          list.set(i, out[0]);
          return;
        }
        throw ApiException.notFound("Request not found");
      });
      return out[0];
    }

    @Override
    public Request update(String id, UnaryOperator<Request> change, String sqlSet, Object... args) {
      Request[] out = new Request[1];
      change(list -> {
        for (int i = 0; i < list.size(); i++) {
          Request r = list.get(i);
          if (r.id().equals(id) && r.pending()) {
            out[0] = change.apply(r);
            list.set(i, out[0]);
            return;
          }
        }
      });
      return out[0];
    }

    @Override
    public void discard(String id) {
      change(list -> list.removeIf(r -> r.id().equals(id) && r.submitting() && r.pending()));
    }

    @Override
    public int regroup(String definitionId, String groupDn, String newDn, String newName) {
      int[] moved = {0};
      change(list -> {
        // As in the table: a requester with an open request for the new DN keeps the one they have there.
        Set<String> askedThere = new HashSet<>();
        for (Request r : list) {
          if (r.pending() && r.definitionId().equals(definitionId) && Dns.equal(r.groupDn(), newDn)) askedThere.add(r.requester());
        }
        for (int i = 0; i < list.size(); i++) {
          Request r = list.get(i);
          if (r.pending() && r.definitionId().equals(definitionId) && Dns.equal(r.groupDn(), groupDn) && !askedThere.contains(r.requester())) {
            list.set(i, r.inGroup(newDn, newName != null ? newName : r.groupName()));
            moved[0]++;
          }
        }
      });
      return moved[0];
    }

    @Override
    public void reopen(Request closed) {
      change(list -> {
        // As in the table: one who asked again meanwhile has that request open.
        if (list.stream().anyMatch(r -> r.pending() && r.requester().equals(closed.requester()) && r.definitionId().equals(closed.definitionId())
            && Dns.equal(r.groupDn(), closed.groupDn()))) {
          return;
        }
        for (int i = 0; i < list.size(); i++) {
          if (list.get(i).equals(closed)) {
            list.set(i, closed.reopened());
            return;
          }
        }
      });
    }

    @Override
    public History history(String definitionId, String groupDn, int offset, int limit) {
      List<Request> closed = all().stream().filter(r -> !r.pending() && r.definitionId().equals(definitionId) && Dns.equal(r.groupDn(), groupDn))
          .sorted(Comparator.comparing(Request::closedAt).reversed()).toList();
      int from = Math.min(offset, closed.size());
      return new History(closed.subList(from, Math.min(from + limit, closed.size())), closed.size());
    }

    @Override
    public void clear() {
      try {
        requests.change(List::clear);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    /**
     * Applies a change and prunes. An {@link ApiException} from the change (a conflict) leaves the
     * list as it was and is thrown afterwards: thrown inside, the shared store would report it as a
     * storage failure.
     */
    private void change(Consumer<List<Request>> change) {
      ApiException[] refused = new ApiException[1];
      try {
        requests.change(list -> {
          List<Request> before = List.copyOf(list);
          try {
            change.accept(list);
          } catch (ApiException e) {
            refused[0] = e;
            list.clear();
            list.addAll(before);
            return;
          }
          prune(list);
        });
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      if (refused[0] != null) throw refused[0];
    }

    /**
     * Drops closed requests past {@link #KEEP_FOR}; then the withdrawn ones beyond the newest few of
     * their requester and of everyone; then the oldest other closed ones beyond {@link #KEEP_CLOSED}.
     */
    private void prune(List<Request> list) {
      Instant cutoff = clock.instant().minus(KEEP_FOR);
      list.removeIf(r -> tooOld(r, cutoff));
      Set<String> drop = new HashSet<>();
      java.util.Map<String, Integer> ofRequester = new java.util.HashMap<>();
      int kept = 0;
      // Newest first; of two closed in the same millisecond, the one stored later (the list is kept oldest first).
      List<Request> withdrawn = new ArrayList<>(list.stream().filter(Request::withdrawn).toList());
      java.util.Collections.reverse(withdrawn);
      withdrawn.sort(Comparator.comparing(Request::closedAt).reversed());
      for (Request r : withdrawn) {
        if (ofRequester.merge(r.requester(), 1, Integer::sum) > keepWithdrawnEach || ++kept > keepWithdrawn) drop.add(r.id());
      }
      List<Request> closed = list.stream().filter(r -> !r.pending() && !r.withdrawn()).sorted(Comparator.comparing(Request::closedAt)).toList();
      for (int i = 0; i < closed.size() - keepClosed; i++) drop.add(closed.get(i).id());
      if (!drop.isEmpty()) list.removeIf(r -> drop.contains(r.id()));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // With the shared database: one row per request.
  // ---------------------------------------------------------------------------------------------

  private final class TableStore implements Store {
    private static final String COLUMNS = "id, definition_id, group_dn, group_name, requester, requester_dn, requester_name, member, reason, "
        + "status, created_at, decided_at, decided_by, decided_by_name, note, expired_after_days, until, granted_until, governance_id, "
        + "governance_state";
    private static final String SELECT = "SELECT " + COLUMNS + " FROM dsp_access_request";
    /** How every list is ordered: newest first, as the requests were made. */
    private static final String NEWEST_FIRST = " ORDER BY seq DESC";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final SharedDocuments documents;
    private final Cluster cluster;
    private final JsonMapper mapper;
    private final Path file;
    private final long refreshMillis;
    private final AtomicLong documentCheckedAt = new AtomicLong();
    /** A savepoint inside the transaction that is open: what fails in it leaves that one usable. */
    private final TransactionTemplate nested;
    /** The data directory's file is still to be imported: the document's import failed at the start. */
    private volatile boolean filePending;
    /** How long after a failed import of the document the next one is tried. */
    private static final long RETRY_MILLIS = 60_000;

    TableStore(Path file, JsonMapper mapper, Cluster cluster) {
      this.jdbc = cluster.jdbc();
      this.tx = cluster.tx();
      this.documents = cluster.documents();
      this.cluster = cluster;
      this.mapper = mapper;
      this.file = file;
      this.refreshMillis = documents.refresh().toMillis();
      this.nested = new TransactionTemplate(tx.getTransactionManager());
      this.nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
      try {
        importDocument();
      } catch (RuntimeException e) {
        // The portal starts without them (P2-GRP-03: it did not start at all); reads try again.
        // The file waits too: it may be an older copy of what the document holds.
        log.error("Could not import the group access requests of the shared document {} into dsp_access_request: {}. The portal starts"
            + " without them; the import is tried again every minute.", DOCUMENT, LogSafe.of(e.getMessage()));
        filePending = true;
        retryLater();
        return;
      }
      importFile();
    }

    private static Timestamp ts(String instant) {
      return instant == null ? null : Timestamp.from(Instant.parse(instant));
    }

    /** Text as PostgreSQL can hold it: without U+0000, which no text column takes. */
    private static String text(String value) {
      return value == null || value.indexOf('\u0000') < 0 ? value : value.replace("\u0000", "");
    }

    private static String instant(ResultSet rs, String column) throws SQLException {
      Timestamp t = rs.getTimestamp(column);
      return t == null ? null : t.toInstant().truncatedTo(ChronoUnit.MILLIS).toString();
    }

    private static Request row(ResultSet rs, int i) throws SQLException {
      return new Request(rs.getString("id"), rs.getString("definition_id"), rs.getString("group_dn"), rs.getString("group_name"),
          rs.getString("requester"), rs.getString("requester_dn"), rs.getString("requester_name"), rs.getString("member"),
          rs.getString("reason"), rs.getString("status"), instant(rs, "created_at"), instant(rs, "decided_at"), rs.getString("decided_by"),
          rs.getString("decided_by_name"), rs.getString("note"), rs.getObject("expired_after_days", Integer.class), rs.getString("until"),
          rs.getString("granted_until"), rs.getString("governance_id"), rs.getString("governance_state"));
    }

    private static Object[] values(Request r) {
      return new Object[] {text(r.id()), text(r.definitionId()), groupKey(r.groupDn()), text(r.groupDn()), text(r.groupName()),
          text(r.requester()), text(r.requesterDn()), text(r.requesterName()), text(r.member()), text(r.reason()), text(r.status()),
          ts(r.createdAt()), ts(r.decidedAt()), text(r.decidedBy()), text(r.decidedByName()), text(r.note()), r.expiredAfterDays(),
          text(r.until()), text(r.grantedUntil()), text(r.governanceId()), text(r.governanceState())};
    }

    private static final String INSERT = "INSERT INTO dsp_access_request (id, definition_id, group_key, group_dn, group_name, requester, "
        + "requester_dn, requester_name, member, reason, status, created_at, decided_at, decided_by, decided_by_name, note, expired_after_days, "
        + "until, granted_until, governance_id, governance_state) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    /**
     * Imports the requests of the older releases' shared document, in their order, and removes it,
     * under the document's lock: a replica on the older release writing it at the same time comes
     * before (and is imported) or after (and is imported at a later read). A request already in the
     * table (same id), or a second open request of a requester for one group, is left out.
     */
    private void importDocument() {
      if (documents.version(DOCUMENT) == 0) return;
      int[] imported = {0, 0};
      documents.update(DOCUMENT, current -> {
        if (current == null) return null;
        List<Request> stored;
        try {
          stored = mapper.readValue(current, new TypeReference<List<Request>>() {});
        } catch (RuntimeException e) {
          log.error("Could not read the shared {} to import it: {}; it is left as it is", DOCUMENT, LogSafe.of(e.getMessage()));
          return current;
        }
        imported[0] = stored.size();
        imported[1] = insertAll(stored);
        return null;
      });
      if (imported[0] > 0 || imported[1] > 0) {
        log.info("Imported {} of {} group access request(s) from the shared document {} into dsp_access_request", imported[1], imported[0],
            DOCUMENT);
      }
      documents.createIfAbsent(IMPORTED, "{\"from\":\"" + DOCUMENT + "\"}");
      retireFile();
    }

    /**
     * Imports the file of an installation that ran alone before, once (recorded in a shared document).
     *
     * <p>A replica without the file has nothing to import and records nothing: another replica may
     * hold the file. Releases that did record "0 requests imported" in that case (P2-GRP-07) made
     * the replica with the file skip it and set it aside; that marker is therefore not final, and
     * the file, also where it was set aside, is imported after all.
     */
    private void importFile() {
      SharedDocuments.Doc marker = documents.get(IMPORTED);
      Path source = file;
      if (marker.exists()) {
        if (!nothingImported(marker.content())) {
          retireFile();
          return;
        }
        source = Files.exists(file) ? file : retired();
      }
      if (!Files.exists(source)) return;
      Path from = source;
      try {
        List<Request> stored = mapper.readValue(Files.readString(from, StandardCharsets.UTF_8), new TypeReference<List<Request>>() {});
        tx.executeWithoutResult(status -> {
          cluster.lockForTransaction("dsp_access_request:import");
          SharedDocuments.Doc now = documents.get(IMPORTED);
          if (now.exists() && !nothingImported(now.content())) return;
          int n = insertAll(stored);
          String record = "{\"from\":\"" + FILE + "\",\"requests\":" + n + "}";
          if (!now.exists()) documents.createIfAbsent(IMPORTED, record);
          else if (n > 0) documents.put(IMPORTED, record);
          if (n > 0) log.info("Imported {} group access request(s) from {} into dsp_access_request", n, from);
        });
        retireFile();
      } catch (IOException | RuntimeException e) {
        log.error("Could not import {}: {}", from, LogSafe.of(e.getMessage()));
      }
    }

    /** Whether the marker records an import of the file that brought nothing (see {@link #importFile}). */
    private boolean nothingImported(String marker) {
      try {
        var node = mapper.readTree(marker);
        return FILE.equals(node.path("from").asString("")) && node.path("requests").asInt(-1) == 0;
      } catch (RuntimeException e) {
        return false;
      }
    }

    private Path retired() {
      return file.resolveSibling(file.getFileName() + ".imported");
    }

    /**
     * Renames the data directory's file once its requests are in the table, so that an older
     * release started on this database (a rollback) doesn't import that old copy again.
     */
    private void retireFile() {
      if (!Files.exists(file)) return;
      try {
        Files.move(file, retired(), StandardCopyOption.REPLACE_EXISTING);
      } catch (IOException e) {
        log.warn("Could not rename {} after importing it: {}", file, LogSafe.of(e.getMessage()));
      }
    }

    /**
     * Inserts requests in their order, in one batch, leaving out those the table already has (and
     * any without the fields every request has); returns how many were added. One request the
     * table can't take (a date that can't be read, a value too long for its column) doesn't stop
     * the others: the batch is then done one by one, and what is refused is logged and kept, as it
     * was stored, in the shared document {@link #NOT_IMPORTED}.
     */
    private int insertAll(List<Request> stored) {
      List<Request> wanted = new ArrayList<>();
      List<Object[]> rows = new ArrayList<>();
      List<Request> refused = new ArrayList<>();
      for (Request r : stored) {
        if (r.id() == null || r.definitionId() == null || r.groupDn() == null || r.requester() == null || r.status() == null
            || r.createdAt() == null) {
          continue;
        }
        try {
          rows.add(values(r));
          wanted.add(r);
        } catch (RuntimeException e) {
          refuse(r, e, refused);
        }
      }
      int added = 0;
      try {
        Integer batch = nested.execute(status -> {
          int n = 0;
          for (int one : jdbc.batchUpdate(INSERT + " ON CONFLICT DO NOTHING", rows)) n += Math.max(one, 0);
          return n;
        });
        added = batch == null ? 0 : batch;
      } catch (DataAccessException e) {
        log.warn("Group access requests could not be imported in one batch ({}): importing them one by one", LogSafe.of(e.getMessage()));
        for (int i = 0; i < rows.size(); i++) {
          Object[] row = rows.get(i);
          try {
            Integer one = nested.execute(status -> jdbc.update(INSERT + " ON CONFLICT DO NOTHING", row));
            added += one == null ? 0 : Math.max(one, 0);
          } catch (DataIntegrityViolationException refusal) {
            // The row itself: anything else (the database, the table) fails the import as a whole.
            refuse(wanted.get(i), refusal, refused);
          }
        }
      }
      keep(refused);
      return added;
    }

    private void refuse(Request r, Exception why, List<Request> refused) {
      refused.add(r);
      log.error("Group access request {} (of {} for {}) could not be put into dsp_access_request and is left out: {}. It is kept in the"
          + " shared document {}", LogSafe.of(r.id()), LogSafe.of(r.requester()), LogSafe.of(r.groupDn()), LogSafe.of(why.getMessage()),
          NOT_IMPORTED);
    }

    /** Adds what an import refused to {@link #NOT_IMPORTED}, in the transaction of the import. */
    private void keep(List<Request> refused) {
      if (refused.isEmpty()) return;
      documents.update(NOT_IMPORTED, current -> {
        List<Request> kept = new ArrayList<>();
        if (current != null) {
          try {
            kept.addAll(mapper.readValue(current, new TypeReference<List<Request>>() {}));
          } catch (RuntimeException unreadable) {
            log.warn("The shared document {} could not be read and is replaced: {}", NOT_IMPORTED, LogSafe.of(unreadable.getMessage()));
          }
        }
        Set<String> ids = new HashSet<>();
        for (Request r : kept) ids.add(r.id());
        for (Request r : refused) if (ids.add(r.id())) kept.add(r);
        return mapper.writeValueAsString(kept);
      });
    }

    /** At most every {@code DSP_CONFIG_REFRESH}: imports what a replica on the older release wrote. */
    private void adopt() {
      long now = System.currentTimeMillis();
      long checked = documentCheckedAt.get();
      if (now - checked < refreshMillis || !documentCheckedAt.compareAndSet(checked, now)) return;
      try {
        importDocument();
        if (filePending) {
          filePending = false;
          importFile();
        }
      } catch (RuntimeException e) {
        // Not at every read: a document that can't be imported would be tried, and logged, every 2 seconds.
        retryLater();
        log.warn("Could not check for group access requests written by an older release (tried again in a minute): {}",
            LogSafe.of(e.getMessage()));
      }
    }

    /** Puts the next check of the document {@link #RETRY_MILLIS} from now. */
    private void retryLater() {
      documentCheckedAt.set(System.currentTimeMillis() + Math.max(0, RETRY_MILLIS - refreshMillis));
    }

    private List<Request> query(String where, Object... args) {
      adopt();
      return jdbc.query(SELECT + (where.isEmpty() ? "" : " WHERE " + where) + NEWEST_FIRST, TableStore::row, args);
    }

    @Override
    public List<Request> all() {
      return query("");
    }

    @Override
    public List<Request> where(Predicate<Request> filter, String sql, Object... args) {
      return query(sql, args);
    }

    @Override
    public int countPendingOf(String requester) {
      adopt();
      Integer n = jdbc.queryForObject("SELECT count(*) FROM dsp_access_request WHERE status = 'pending' AND requester = ?", Integer.class,
          text(requester));
      return n == null ? 0 : n;
    }

    @Override
    public List<OpenGroup> pendingOfOthers(String requester) {
      adopt();
      return jdbc.query("SELECT definition_id, min(group_dn), count(*) FROM dsp_access_request"
          + " WHERE status = 'pending' AND governance_id IS NULL AND requester <> ? GROUP BY definition_id, group_key",
          (rs, i) -> new OpenGroup(rs.getString(1), rs.getString(2), rs.getInt(3)), text(requester));
    }

    @Override
    public Request find(String id) {
      adopt();
      // No request has such an id, and the database refuses the character in a parameter.
      if (id == null || id.indexOf('\u0000') >= 0) return null;
      List<Request> rows = jdbc.query(SELECT + " WHERE id = ?", TableStore::row, id);
      return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * The requester's open requests are read and the new one written in one transaction, under a
     * lock on the requester, so two replicas can't both admit one past the limit.
     */
    @Override
    public void add(Request r, int maxPendingPerUser) {
      try {
        tx.executeWithoutResult(status -> {
          cluster.lockForTransaction("dsp_access_request:" + r.requester());
          admit(jdbc.query(SELECT + " WHERE status = 'pending' AND requester = ?", TableStore::row, r.requester()), r, maxPendingPerUser);
          jdbc.update(INSERT, values(r));
        });
      } catch (DuplicateKeyException e) {
        throw new ApiException(HttpStatus.CONFLICT, "You already asked to join this group");
      }
      prune();
    }

    @Override
    public Request close(String id, UnaryOperator<Request> closing) {
      Request current = find(id);
      if (current == null) throw ApiException.notFound("Request not found");
      if (!current.pending()) throw new ApiException(HttpStatus.CONFLICT, "This request was already " + current.status());
      Request closed = closing.apply(current);
      int n = jdbc.update("UPDATE dsp_access_request SET status = ?, decided_at = ?, decided_by = ?, decided_by_name = ?, note = ?, "
          + "expired_after_days = ?, granted_until = ? WHERE id = ? AND status = 'pending'", closed.status(), ts(closed.decidedAt()),
          text(closed.decidedBy()), text(closed.decidedByName()), text(closed.note()), closed.expiredAfterDays(), closed.grantedUntil(), id);
      if (n == 0) {
        Request now = find(id);
        if (now == null) throw ApiException.notFound("Request not found");
        throw new ApiException(HttpStatus.CONFLICT, "This request was already " + now.status());
      }
      prune();
      return closed;
    }

    @Override
    public Request update(String id, UnaryOperator<Request> change, String sqlSet, Object... args) {
      Object[] all = new Object[args.length + 1];
      for (int i = 0; i < args.length; i++) all[i] = args[i] instanceof String value ? text(value) : args[i];
      all[args.length] = id;
      List<Request> rows = jdbc.query("UPDATE dsp_access_request SET " + sqlSet + " WHERE id = ? AND status = 'pending' RETURNING " + COLUMNS,
          TableStore::row, all);
      return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public void discard(String id) {
      jdbc.update("DELETE FROM dsp_access_request WHERE id = ? AND status = 'pending' AND governance_id IS NOT NULL AND governance_state = ?", id,
          SUBMITTING);
    }

    /**
     * Moves the group's open requests; one whose requester already has an open request for the new
     * DN (it existed before) stays where it was, as the table holds one open request per requester
     * and group.
     */
    @Override
    public int regroup(String definitionId, String groupDn, String newDn, String newName) {
      String newKey = groupKey(newDn);
      return jdbc.update("UPDATE dsp_access_request r SET group_dn = ?, group_name = COALESCE(?, group_name), group_key = ? "
          + "WHERE status = 'pending' AND definition_id = ? AND group_key = ? AND NOT EXISTS (SELECT 1 FROM dsp_access_request o "
          + "WHERE o.status = 'pending' AND o.requester = r.requester AND o.definition_id = r.definition_id AND o.group_key = ?)", text(newDn),
          text(newName), newKey, definitionId, groupKey(groupDn), newKey);
    }

    @Override
    public void reopen(Request closed) {
      try {
        int n = jdbc.update("UPDATE dsp_access_request SET status = 'pending', decided_at = NULL, decided_by = NULL, decided_by_name = NULL, "
            + "note = NULL, expired_after_days = NULL, granted_until = NULL WHERE id = ? AND status = ? AND decided_at IS NOT DISTINCT FROM ? "
            + "AND decided_by IS NOT DISTINCT FROM ? AND note IS NOT DISTINCT FROM ? AND granted_until IS NOT DISTINCT FROM ?", closed.id(),
            closed.status(), ts(closed.decidedAt()), closed.decidedBy(), closed.note(), closed.grantedUntil());
        if (n == 0) log.info("Request {} was not reopened: it changed since it was closed", closed.id());
      } catch (DuplicateKeyException e) {
        // The requester asked again meanwhile: that request is the open one.
        log.info("Request {} was not reopened: {} has asked again for the group since", closed.id(), LogSafe.of(closed.requester()));
      }
    }

    @Override
    public History history(String definitionId, String groupDn, int offset, int limit) {
      adopt();
      String key = groupKey(groupDn);
      Integer total = jdbc.queryForObject("SELECT count(*) FROM dsp_access_request WHERE status <> 'pending' AND definition_id = ? AND group_key = ?",
          Integer.class, definitionId, key);
      List<Request> items = jdbc.query(SELECT + " WHERE status <> 'pending' AND definition_id = ? AND group_key = ? "
          + "ORDER BY COALESCE(decided_at, created_at) DESC, seq DESC LIMIT ? OFFSET ?", TableStore::row, definitionId, key, limit, offset);
      return new History(items, total == null ? 0 : total);
    }

    @Override
    public void clear() {
      jdbc.update("DELETE FROM dsp_access_request");
    }

    /** A request its requester withdrew ({@link Request#withdrawn}). */
    private static final String WITHDRAWN = "status = 'cancelled' AND decided_by IS NOT DISTINCT FROM requester";

    /**
     * Drops closed requests past {@link #KEEP_FOR}; then the withdrawn ones beyond the newest few of
     * their requester and of everyone; then the oldest other closed ones beyond {@link #KEEP_CLOSED}.
     */
    private void prune() {
      jdbc.update("DELETE FROM dsp_access_request WHERE status <> 'pending' AND decided_at < ?", Timestamp.from(clock.instant().minus(KEEP_FOR)));
      // "every" counts only what the requester's own limit keeps, as the file store does: a
      // requester's withdrawals past that limit take nobody else's place among those kept.
      jdbc.update("DELETE FROM dsp_access_request WHERE id IN (SELECT id FROM (SELECT id, own, "
          + "count(*) FILTER (WHERE own <= ?) OVER (ORDER BY closed DESC, seq DESC) AS every FROM (SELECT id, seq, "
          + "COALESCE(decided_at, created_at) AS closed, "
          + "row_number() OVER (PARTITION BY requester ORDER BY COALESCE(decided_at, created_at) DESC, seq DESC) AS own "
          + "FROM dsp_access_request WHERE " + WITHDRAWN + ") w) k WHERE own > ? OR every > ?)", keepWithdrawnEach, keepWithdrawnEach,
          keepWithdrawn);
      jdbc.update("DELETE FROM dsp_access_request WHERE id IN (SELECT id FROM dsp_access_request WHERE status <> 'pending' "
          + "AND NOT (" + WITHDRAWN + ") ORDER BY COALESCE(decided_at, created_at) DESC, seq DESC OFFSET ?)", keepClosed);
    }
  }
}
