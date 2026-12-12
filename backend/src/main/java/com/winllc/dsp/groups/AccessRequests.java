package com.winllc.dsp.groups;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.SharedJsonList;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.web.ApiException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Requests to join groups: in {@code group-access-requests.json} in the data directory, or the
 * shared database's {@value #DOCUMENT} document. Open requests are kept until decided or cancelled;
 * closed ones for {@link #KEEP_FOR}, at most {@link #KEEP_CLOSED} of them (the oldest go first).
 * The audit trail keeps every request and decision for good.
 */
@Component
public class AccessRequests {
  static final String DOCUMENT = "group-access-requests";
  static final String FILE = "group-access-requests.json";
  static final Duration KEEP_FOR = Duration.ofDays(365);
  static final int KEEP_CLOSED = 5_000;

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

  private final SharedJsonList<Request> requests;
  private final Clock clock;

  @org.springframework.beans.factory.annotation.Autowired
  public AccessRequests(PortalProperties props, JsonMapper mapper, Cluster cluster) {
    this(Path.of(props.getDataDir()).toAbsolutePath().resolve(FILE), mapper, cluster, Clock.systemUTC());
  }

  AccessRequests(Path file, JsonMapper mapper, Cluster cluster, Clock clock) {
    this.requests = new SharedJsonList<>(DOCUMENT, file, mapper, cluster, new TypeReference<List<Request>>() {});
    this.clock = clock;
  }

  private String now() {
    return clock.instant().truncatedTo(ChronoUnit.MILLIS).toString();
  }

  /** Every kept request, newest first. */
  public List<Request> list() {
    return requests.list().reversed();
  }

  public List<Request> list(Predicate<Request> filter) {
    return list().stream().filter(filter).toList();
  }

  public Request find(String id) {
    return requests.list().stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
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
    store(list -> {
      List<Request> mine = list.stream().filter(x -> x.pending() && x.requester().equals(requester)).toList();
      if (mine.stream().anyMatch(x -> x.definitionId().equals(definitionId) && com.winllc.dsp.ldap.Dns.equal(x.groupDn(), groupDn))) {
        throw new ApiException(HttpStatus.CONFLICT, "You already asked to join this group");
      }
      if (mine.size() >= maxPendingPerUser) {
        throw new ApiException(HttpStatus.CONFLICT, "You have " + mine.size() + " open requests; wait for some to be decided first");
      }
      list.add(r);
    });
    return r;
  }

  /** Closes a pending request (409 when it was decided or cancelled meanwhile); returns it closed. */
  public Request close(String id, String status, String by, String byName, String note) {
    return close(id, status, by, byName, note, null);
  }

  /** As above; {@code grantedUntil}: the end date an approval gives the membership (null: none). */
  public Request close(String id, String status, String by, String byName, String note, String grantedUntil) {
    String at = now();
    return close(id, r -> r.closed(status, at, by, byName, note, grantedUntil));
  }

  /**
   * Closes a pending request as expired at {@code at}, after {@code afterDays} without an answer
   * (409 when it was decided or cancelled meanwhile, so one caller only expires it).
   */
  public Request expire(String id, Instant at, int afterDays) {
    return close(id, r -> r.expired(at.truncatedTo(ChronoUnit.MILLIS).toString(), afterDays));
  }

  private Request close(String id, java.util.function.UnaryOperator<Request> closing) {
    Request[] out = new Request[1];
    store(list -> {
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

  /** Records the state a governed request has in the console, while it is still pending here. */
  public Request mirror(String id, String state) {
    Request[] out = new Request[1];
    store(list -> {
      for (int i = 0; i < list.size(); i++) {
        Request r = list.get(i);
        if (r.id().equals(id) && r.pending()) {
          out[0] = r.mirrored(state);
          list.set(i, out[0]);
          return;
        }
      }
    });
    return out[0];
  }

  /** Records the console's id and state for a request {@linkplain #SUBMITTING being submitted}; null when it went meanwhile. */
  public Request attach(String id, String governanceId, String state) {
    Request[] out = new Request[1];
    store(list -> {
      for (int i = 0; i < list.size(); i++) {
        Request r = list.get(i);
        if (r.id().equals(id) && r.pending()) {
          out[0] = r.governedAs(governanceId, state);
          list.set(i, out[0]);
          return;
        }
      }
    });
    return out[0];
  }

  /** Forgets a request {@linkplain #SUBMITTING being submitted} that the console refused: it never was one. */
  public void discard(String id) {
    store(list -> list.removeIf(r -> r.id().equals(id) && r.submitting() && r.pending()));
  }

  /** Moves the open requests for a group to its new DN (and name) after a rename; returns how many. */
  public int regroup(String definitionId, String groupDn, String newDn, String newName) {
    int[] moved = {0};
    store(list -> {
      for (int i = 0; i < list.size(); i++) {
        Request r = list.get(i);
        if (r.pending() && r.definitionId().equals(definitionId) && com.winllc.dsp.ldap.Dns.equal(r.groupDn(), groupDn)) {
          list.set(i, r.inGroup(newDn, newName != null ? newName : r.groupName()));
          moved[0]++;
        }
      }
    });
    return moved[0];
  }

  /**
   * Puts a request {@link #close} just closed back to pending (the decision could not be carried
   * out), unless it changed since.
   */
  public void reopen(Request closed) {
    store(list -> {
      for (int i = 0; i < list.size(); i++) {
        if (list.get(i).equals(closed)) {
          list.set(i, closed.reopened());
          return;
        }
      }
    });
  }

  /**
   * Applies a change and prunes. An {@link ApiException} from the change (a conflict) leaves the
   * list as it was and is thrown afterwards: thrown inside, the shared store would report it as a
   * storage failure.
   */
  private void store(java.util.function.Consumer<List<Request>> change) {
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

  /** Removes every request (tests reset the portal's state with it). */
  public void clear() {
    try {
      requests.change(List::clear);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Drops closed requests past {@link #KEEP_FOR}, then the oldest closed ones beyond {@link #KEEP_CLOSED}. */
  private void prune(List<Request> list) {
    Instant cutoff = clock.instant().minus(KEEP_FOR);
    list.removeIf(r -> !r.pending() && r.decidedAt() != null && Instant.parse(r.decidedAt()).isBefore(cutoff));
    List<Request> closed = list.stream().filter(r -> !r.pending()).sorted(Comparator.comparing(Request::closedAt)).toList();
    for (int i = 0; i < closed.size() - KEEP_CLOSED; i++) list.remove(closed.get(i));
  }
}
