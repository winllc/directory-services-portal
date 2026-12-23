package com.winllc.dsp.groups;

import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.SearchScope;
import com.winllc.dsp.audit.AuditEvent;
import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.ldap.Directories;
import com.winllc.dsp.ldap.DirectoryException;
import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.ldap.LdapDirectory;
import com.winllc.dsp.model.AccessLevel;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.DirectoryEntry;
import com.winllc.dsp.model.FormDefinition;
import com.winllc.dsp.model.FormField;
import com.winllc.dsp.model.GroupAccess;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.model.SubjectSearchResult;
import com.winllc.dsp.service.DirectoryOptions;
import com.winllc.dsp.service.EntryService;
import com.winllc.dsp.service.FormValidator;
import com.winllc.dsp.service.Memberships;
import com.winllc.dsp.service.EntryChanged;
import com.winllc.dsp.service.People;
import com.winllc.dsp.store.ConfigStore;
import com.winllc.dsp.transfer.Csv;
import com.winllc.dsp.util.LogSafe;
import com.winllc.dsp.web.ApiException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.stereotype.Service;

/**
 * Self-service group access (see {@link GroupAccess}): people look up the groups of definitions
 * that have it enabled, in the LDAP directory they signed in to, and ask to join; a group's owners
 * (its owner attribute names them, or a group they belong to) and anyone who may edit the
 * definition decide, and manage the group's members; groups the definition marks open are joined
 * without asking. Looking groups up needs no grant on the
 * definition: only names, descriptions and owners are shown, and the member list only to those who
 * manage the group.
 *
 * <p>Membership changes go through {@link Memberships} (value-level adds and deletes, the form's
 * validation, the {@code entry.update} audit event and the {@code group.membership_changed}
 * webhook). An owner without write access to the definition changes only their own groups, and
 * the audit event says so ({@code details.via}).
 *
 * <p>A membership the portal grants may have an end date (a whole day, UTC; see
 * {@link MembershipExpiries}): asked for with a request, shortened by the approver, set by an owner,
 * or the directory's longest membership. {@link #expireMemberships} removes the member when it has
 * passed.
 *
 * <p>Where the definition names the attribute that lists the owners of an organizational unit
 * ({@link GroupAccess#containerOwnerAttribute}), those owners create groups directly in their unit
 * and delete the groups directly in it, without write access to the definition
 * ({@link #createGroup}, {@link #deleteGroup}).
 *
 * <p>In governed mode ({@link GovernanceProperties}) requests for groups of a governed directory go
 * to the governance console, on the requester's behalf: its approval workflow decides, not the
 * group's owners, whose approve and reject answer 409. Groups governance doesn't let people ask
 * for (not requestable, or computed by a rule) are shown as closed to requests, and no group of a
 * governed directory is joined without a request. A request's state in the console is mirrored
 * into the portal's record when its requester lists their requests; the portal doesn't expire it.
 */
@Service
public class GroupService {
  private static final Logger log = LoggerFactory.getLogger(GroupService.class);
  /** Most groups a lookup returns. */
  static final int SEARCH_LIMIT = 100;
  /**
   * How long a group list waits for governance to say which groups take requests; groups it hasn't
   * answered for by then aren't offered (as when it can't be reached), and its later answers are
   * kept for the next list.
   */
  static final java.time.Duration GOVERNANCE_BUDGET = java.time.Duration.ofMillis(1_500);
  /** Most groups read per definition for the groups someone owns (reviewing requests). */
  static final int SCAN_LIMIT = 1_000;
  static final int MEMBERS_PAGE = 25;
  static final int HISTORY_PAGE = 20;
  static final int MAX_OWNERS_SHOWN = 20;
  static final int MAX_PENDING_PER_USER = 25;
  static final int MAX_REASON = 1_000;
  /** Most of the user's own groups an owner filter names. */
  private static final int MAX_OWNER_GROUPS = 50;

  public static final String VIA_REQUEST = "group-access-request";
  public static final String VIA_OWNER = "group-owner";
  public static final String VIA_LEAVE = "group-leave";
  /** Someone joined an open group, without approval. */
  public static final String VIA_JOIN = "group-join";
  /** The portal removed a member whose end date had passed. */
  public static final String VIA_EXPIRED = "group-membership-expired";
  /** A record whose member isn't in the group is kept this long: its membership may just be on its way. */
  static final Duration EXPIRY_GRACE = Duration.ofMinutes(10);
  /** A member that could not be removed is tried again after this long. */
  static final Duration EXPIRY_RETRY = Duration.ofHours(24);
  /** An owner without write access changed the group's owners. */
  public static final String VIA_OWNERS = "group-owners";
  /** Most requests decided by one call. */
  static final int MAX_DECISIONS = 50;
  /** Most lines of a pasted list of people looked up at once. */
  static final int MAX_PASTED = 200;
  /** Most owners added or removed in one change. */
  static final int MAX_OWNER_CHANGES = 20;
  /** The owner of an organizational unit created a group in it, or deleted one of its groups. */
  public static final String VIA_CONTAINER_OWNER = "group-container-owner";
  /** Most organizational units listed for one user in a definition. */
  static final int MAX_CONTAINERS = 50;
  /**
   * The object classes of entries that hold others (organizational units and the like): the owner
   * attribute counts on these only, never on a person, a device or a group that happens to have it.
   */
  static final List<String> CONTAINER_CLASSES = List.of("organizationalUnit", "organization", "container", "domain", "builtinDomain",
      "locality", "country", "nsContainer");
  /** The note on a request closed because its group was deleted. */
  static final String GROUP_DELETED = "The group was deleted.";
  /** Who closed a request the portal closed by itself. */
  static final String PORTAL = AccessRequests.PORTAL_NAME;
  /** How a request closed because its group went elsewhere in the portal was closed. */
  static final String VIA_GROUP_CHANGE = "group-change";
  static final String GROUP_GONE = "The group no longer exists.";
  static final String GOVERNANCE_GONE = "The governance console no longer has this request.";
  static final String NOT_SUBMITTED = "It could not be sent to the governance console.";
  /** What the requester is told when the console gave no answer to a submission (P2-GRP-09). */
  static final String KEPT = "The governance console didn't confirm your request. It is kept and sent again within a few minutes; you don't need to ask again";
  static final String NO_DECISION = "The governance console did not decide it in %d days.";
  /** A governed request still not in the console this long after it was made never will be. */
  static final Duration SUBMIT_TIMEOUT = Duration.ofMinutes(10);
  /** Governed requests whose state is read from the console per refresh, the longest-waiting first. */
  static final int REFRESH_BATCH = 200;
  private static final String NOT_CONTAINER_OWNER = "Only an owner of an organizational unit can create groups in it";

  /** {@code maxMembershipDays}: the longest membership the portal grants here (null: no limit). */
  public record GroupDirectory(String id, String name, String slug, String icon, boolean requireReason, boolean allowLeave,
      Integer maxMembershipDays) {}

  /**
   * A group as listed. {@code member}: the user belongs to it; {@code owner}: its owner attribute
   * names the user (or a group of theirs); {@code canManage}: owner, or may edit the definition;
   * {@code requestable}: it takes requests; {@code open}: and can be joined at once, without
   * approval; {@code pendingRequestId}: the user's open request; {@code memberUntil}: the last day
   * of the user's membership, when the portal granted it for a limited time.
   */
  public record GroupSummary(String definitionId, String definitionName, String dn, String name, String description, boolean member,
      boolean owner, boolean canManage, boolean requestable, boolean open, String pendingRequestId, String memberUntil) {}

  /** A member as listed for those who manage the group: {@code until} is the membership's last day, if it has one. */
  public record Member(String value, String dn, String name, String until) {}

  /** A person or group named by a group (owner, member), with the name the directory gives it. */
  public record Person(String value, String dn, String name) {}

  public record GroupList(List<GroupSummary> groups, boolean truncated) {}

  /**
   * {@code memberCount} is null when the directory returned the members in part (Active Directory,
   * over 1,500). {@code canManageOwners}: the viewer may add and remove the group's owners.
   * {@code canDelete}: the viewer owns the organizational unit the group is in, and may delete it.
   */
  public record GroupDetail(GroupSummary group, List<Person> owners, boolean moreOwners, Integer memberCount, String memberAttribute,
      boolean requireReason, boolean allowLeave, int pendingRequests, boolean canManageOwners, Integer maxMembershipDays, boolean canDelete) {}

  /** An organizational unit (or other container) the user owns: they may create groups directly in it. */
  public record Container(String definitionId, String definitionName, String dn, String name) {}

  /**
   * The form of a new group, for the owner of an organizational unit. {@code prefill}: the values
   * (by attribute, lower case) a new group gets unless the creator gives others: the creator as
   * its owner and, where a member is required, its first member.
   */
  public record NewGroupForm(FormDefinition form, Map<String, List<String>> prefill) {}

  public record CreatedGroup(String definitionId, String dn, String name) {}

  public record MemberPage(List<Member> items, int total, int page, int pageSize, boolean partial) {}

  /** A pasted line that named one person: {@code value} is what the member attribute holds; {@code member}: already in the group. */
  public record FoundPerson(String line, String value, String dn, String name, boolean member) {}

  /** A pasted line that several people match (their names, the first few). */
  public record AmbiguousLine(String line, List<String> matches) {}

  /** A pasted list of people, looked up: who was found, the lines nobody matches, and those several people match. */
  public record ResolvedPeople(List<FoundPerson> found, List<String> notFound, List<AmbiguousLine> ambiguous) {}

  /**
   * How one request of several decided together fared: {@code ok} with its new {@code status}, or
   * the {@code error} and HTTP {@code code} deciding it alone would have answered.
   */
  public record DecisionOutcome(String id, boolean ok, String status, String error, Integer code) {}

  /** A group's members as CSV; {@code truncated}: the group has more than the export's limit. */
  public record MemberExport(String content, int count, boolean truncated, String groupName) {}

  /**
   * A request as shown: {@code canDecide} when the viewer may approve or reject it;
   * {@code governanceUrl} where a governed request is followed in the governance console.
   */
  public record RequestView(AccessRequests.Request request, String definitionName, boolean canDecide, String governanceUrl) {
    public RequestView(AccessRequests.Request request, String definitionName, boolean canDecide) {
      this(request, definitionName, canDecide, null);
    }
  }

  /** A page of a group's closed requests, newest first. */
  public record RequestHistory(List<RequestView> items, int total, int page, int pageSize) {}

  public record Summary(int toReview, int myPending) {}

  private final ConfigStore store;
  private final EntryService entries;
  private final Memberships memberships;
  private final Directories directories;
  private final AccessRequests requests;
  private final MembershipExpiries expiries;
  /** Groups {@link #deleteGroup} is deleting (definition id | normalized DN): it closes their requests itself. */
  private final Set<String> deleting = java.util.concurrent.ConcurrentHashMap.newKeySet();
  /** Where the next {@link #refreshRequests} starts, so every governed request has its turn. */
  private final java.util.concurrent.atomic.AtomicInteger refreshFrom = new java.util.concurrent.atomic.AtomicInteger();
  /**
   * How long after a governed request was recorded its submission may be sent again: past the
   * console client's own time-out for it, so a second click still isn't a second submission.
   */
  private volatile Duration resendAfter = Duration.ofSeconds(30);
  /** Open governed requests the console answered "not found" for, and the run that first saw it (P2-GRP-13). */
  private final Map<String, Instant> notFound = new java.util.concurrent.ConcurrentHashMap<>();
  private final AuditLog audit;
  private final GovernanceClient governance;

  public GroupService(ConfigStore store, EntryService entries, Memberships memberships, Directories directories, AccessRequests requests,
      MembershipExpiries expiries, AuditLog audit, GovernanceClient governance) {
    this.store = store;
    this.entries = entries;
    this.memberships = memberships;
    this.directories = directories;
    this.requests = requests;
    this.expiries = expiries;
    this.audit = audit;
    this.governance = governance;
  }

  // ---------------------------------------------------------------------------
  // Governed mode
  // ---------------------------------------------------------------------------

  /**
   * With the shared database: runs work outside the transaction in force, each of its writes in
   * a transaction of its own (null alone, and in tests that build the service by hand).
   */
  private org.springframework.transaction.support.TransactionTemplate outside;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setCluster(com.winllc.dsp.cluster.Cluster cluster) {
    if (cluster == null || !cluster.shared()) return;
    var t = new org.springframework.transaction.support.TransactionTemplate(Objects.requireNonNull(cluster.tx().getTransactionManager()));
    t.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    this.outside = t;
  }

  /** Single sign-on settings, for administrators' groups given as DNs; none in some tests. */
  private com.winllc.dsp.sso.SsoProperties sso;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setSso(com.winllc.dsp.sso.SsoProperties sso) {
    this.sso = sso;
  }

  /** Portal settings, for PROTECTED_GROUPS; none in tests that build the service by hand. */
  private com.winllc.dsp.config.PortalProperties portal;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setPortal(com.winllc.dsp.config.PortalProperties portal) {
    this.portal = portal;
  }

  /**
   * The groups whose members are portal administrators, as DNs: every configured directory's
   * {@code ADMIN_GROUPS}, the single sign-on administrators' groups given as DNs, and
   * {@code PROTECTED_GROUPS}.
   */
  private List<String> administratorGroups() {
    List<String> out = new ArrayList<>();
    for (Directories.Directory d : directories.all()) d.config().adminGroupList().stream().filter(Dns::isValid).forEach(out::add);
    if (sso != null) {
      for (com.winllc.dsp.sso.SsoProperties.Provider p : List.of(sso.getOidc(), sso.getSaml())) {
        p.adminGroupList().stream().filter(Dns::isValid).forEach(out::add);
      }
    }
    if (portal != null) portal.protectedGroupList().stream().filter(Dns::isValid).forEach(out::add);
    return out;
  }

  /**
   * Whether membership of {@code groupDn} itself makes a portal administrator: an administrators'
   * group of a configured directory ({@code ADMIN_GROUPS}), a single sign-on administrators' group
   * given as a DN, or one of {@code PROTECTED_GROUPS}. Groups nested in one: {@link #privileged(DirectoryDefinition, String)}.
   */
  boolean privileged(String groupDn) {
    return administratorGroups().stream().anyMatch(g -> Dns.equal(g, groupDn));
  }

  /*
   * P2-GRP-06: a user is an administrator when one of their groups is an administrators' group, and
   * their groups are their memberOf values plus what LDAP_GROUP_FILTER finds. Where either follows
   * nesting (389 Directory Server and FreeIPA memberOf; a chain rule in the filter on Active
   * Directory), the members of a group nested in an administrators' group are administrators too,
   * and the guard compared the group's DN with the configured list only. It now asks the directory
   * about the group what sign-in asks about a user: the group's memberOf values, and the group
   * filter with the group's DN. An answer is kept for a minute.
   *
   * It asks the same of the groups found, level by level (found in review): where neither memberOf
   * nor the filter follows nesting, a group two levels below an administrators' group was not
   * seen, while single sign-on with an identity provider that sends nested groups makes its
   * members administrators all the same. The walk stops at NESTED_DEPTH levels and NESTED_GROUPS
   * groups.
   */
  static final long NESTED_TTL_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
  static final int MAX_NESTED = 10_000;
  static final int NESTED_DEPTH = 5;
  static final int NESTED_GROUPS = 50;
  /** Directory id | normalized group DN to {when the answer lapses (nanoTime), 1 when nested}. */
  private final java.util.concurrent.ConcurrentHashMap<String, long[]> nested = new java.util.concurrent.ConcurrentHashMap<>();

  /** Forgets which groups are nested in an administrators' group (tests change that in the directory). */
  public void forgetNestedGroups() {
    nested.clear();
  }

  /** Whether one of {@code groups} (the groups an entry belongs to) is an administrators' group. */
  private static boolean anyAdministrators(Collection<String> groups, List<String> administrators) {
    return groups.stream().anyMatch(g -> administrators.stream().anyMatch(a -> Dns.equal(a, g)));
  }

  /**
   * Whether the directory reports {@code groupDn} as a member of an administrators' group, as
   * sign-in would for a user. The directory not answering is the caller's to handle.
   */
  private boolean nestedInAdministrators(DirectoryDefinition def, String groupDn, List<String> administrators) {
    Directories.Directory dir = directories.forDefinition(def);
    String key = dir.id() + "|" + normal(groupDn);
    long now = System.nanoTime();
    long[] kept = nested.get(key);
    if (kept != null && kept[0] - now > 0) return kept[1] == 1;
    boolean answer = false;
    Set<String> seen = new HashSet<>();
    seen.add(normal(groupDn));
    List<String> level = List.of(groupDn);
    int asked = 0;
    boolean cut = false;
    for (int depth = 0; depth < NESTED_DEPTH && !level.isEmpty() && !answer && !cut; depth++) {
      List<String> above = new ArrayList<>();
      for (String g : level) {
        if (asked++ >= NESTED_GROUPS) {
          cut = true;
          break;
        }
        Set<String> groups = groupsOfGroup(dir, g, administrators);
        if (anyAdministrators(groups, administrators)) {
          answer = true;
          break;
        }
        for (String parent : groups) if (Dns.isValid(parent) && seen.add(normal(parent))) above.add(parent);
      }
      level = above;
    }
    if (!answer && (cut || !level.isEmpty())) {
      log.warn("{} has more groups above it than are followed ({} levels, {} groups): none of those looked at is an administrators' group",
          LogSafe.of(groupDn), NESTED_DEPTH, NESTED_GROUPS);
    }
    if (nested.size() >= MAX_NESTED) nested.clear();
    nested.put(key, new long[] {now + NESTED_TTL_NANOS, answer ? 1 : 0});
    return answer;
  }

  /** The groups the directory reports {@code groupDn} as a member of, as sign-in finds a user's: memberOf, and the group filter. */
  private static Set<String> groupsOfGroup(Directories.Directory dir, String groupDn, List<String> administrators) {
    Set<String> groups = new LinkedHashSet<>();
    DirectoryEntry entry = dir.ldap().get(groupDn, List.of("memberOf"));
    if (entry != null) groups.addAll(entry.values("memberOf"));
    String filter = dir.config().getGroupFilter();
    // Only a filter that finds groups by their member's DN can find a group's groups.
    if (!anyAdministrators(groups, administrators) && filter != null && filter.contains("{{dn}}")) {
      Filter f = com.winllc.dsp.service.AuthService.template(filter, Map.of("dn", groupDn));
      dir.ldap().search(dir.config().effectiveGroupSearchBase(), SearchScope.SUB, f, 1000, List.of("1.1")).entries().forEach(g -> groups.add(g.dn()));
    }
    return groups;
  }

  /**
   * Whether membership of {@code groupDn} makes a portal administrator: an administrators' group
   * ({@link #privileged(String)}), or a group the directory reports as nested in one. Throws what
   * the directory throws when it cannot say.
   */
  boolean privileged(DirectoryDefinition def, String groupDn) {
    List<String> administrators = administratorGroups();
    if (administrators.isEmpty()) return false;
    if (administrators.stream().anyMatch(g -> Dns.equal(g, groupDn))) return true;
    return nestedInAdministrators(def, groupDn, administrators);
  }

  /** As {@link #privileged(DirectoryDefinition, String)}, for what a page offers: a directory that cannot say counts as yes. */
  private boolean privilegedOrUnknown(DirectoryDefinition def, String groupDn) {
    try {
      return privileged(def, groupDn);
    } catch (RuntimeException e) {
      log.debug("Could not tell whether {} is nested in an administrators' group: {}", LogSafe.of(groupDn), LogSafe.of(String.valueOf(e.getMessage())));
      return true;
    }
  }

  /**
   * Warns, once the portal has started, when one governance system serves several directories:
   * requests name the user by login only ({@code on_behalf_of}, as the console expects), so two
   * directories' users with the same login are the same person to the console (GRP-19).
   */
  @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
  void warnAboutSharedGovernanceSystems() {
    try {
      List<String> ids = directories.all().stream().filter(d -> directories.available(d.id())).map(Directories.Directory::id).toList();
      governance.properties().sharedSystems(ids).forEach((system, dirs) -> log.warn("Governance system {} serves the directories {}: requests "
          + "name the user by login alone, so their logins must be unique across them, or be the same people", LogSafe.of(system),
          LogSafe.of(String.join(", ", dirs))));
    } catch (RuntimeException e) {
      log.debug("Could not check the governance systems: {}", e.toString());
    }
  }

  /**
   * Warns, once the portal has started, about open-group filters that match an administrators'
   * group: joining it is refused ({@link #requireUnprivileged}), but the filter says otherwise.
   */
  @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
  void warnAboutOpenAdministratorGroups() {
    List<String> admin = new ArrayList<>();
    try {
      for (Directories.Directory d : directories.all()) d.config().adminGroupList().stream().filter(Dns::isValid).forEach(admin::add);
      if (sso != null) {
        for (com.winllc.dsp.sso.SsoProperties.Provider p : List.of(sso.getOidc(), sso.getSaml())) {
          p.adminGroupList().stream().filter(Dns::isValid).forEach(admin::add);
        }
      }
      for (DirectoryDefinition def : store.snapshot().definitions) {
        if (!def.groupAccess() || def.groups() == null || def.groups().openFilter() == null || !directories.available(def.directory())) continue;
        Filter of = openFilter(def);
        for (String dn : admin) {
          if (!Dns.isUnder(dn, def.baseDn(), true)) continue;
          try {
            if (entries.matchesInNamespace(def, dn, of)) {
              log.warn("Group access: the open-group filter of \"{}\" matches {}, whose members are portal administrators. Joining it"
                  + " is refused all the same; narrow the filter so it says so.", LogSafe.of(def.name()), LogSafe.of(dn));
            }
          } catch (RuntimeException e) {
            // Outside the namespace, or the directory can't say: nothing to warn about.
          }
        }
      }
    } catch (RuntimeException e) {
      log.debug("Could not check the open-group filters against the administrators' groups: {}", LogSafe.of(e.getMessage()));
    }
  }

  /**
   * Group access (owners, joining, approving requests, end dates) never decides who administers the
   * portal: on an administrators' group, or a group nested in one ({@link #privileged(DirectoryDefinition, String)}),
   * only an administrator, or someone who may write the group's directory anyway, makes those changes.
   */
  private void requireUnprivileged(SessionUser user, DirectoryDefinition def, String groupDn) {
    if (user != null && (user.isAdmin() || canEdit(user, def))) return;
    if (!privileged(def, groupDn)) return;
    throw ApiException.forbidden("This group makes its members portal administrators: only an administrator can add members to it,"
        + " change its owners or its members' end dates");
  }

  /** The governance system of the definition's directory, or null when it isn't governed. */
  private String governedSystem(DirectoryDefinition def) {
    return governance.properties().systemFor(entries.directoryId(def));
  }

  /** Whether governance lets people ask for the group (true when the directory isn't governed). */
  private boolean governanceAllows(DirectoryDefinition def, String dn) {
    String system = governedSystem(def);
    if (system == null) return true;
    try {
      return governance.lookup(system, dn).requestable();
    } catch (ApiException e) {
      // The console can't answer: no request button rather than one that fails.
      return false;
    }
  }

  private RequestView view(AccessRequests.Request r, String definitionName, boolean canDecide) {
    return new RequestView(r, definitionName, canDecide && !r.governed(),
        r.governed() && !r.submitting() ? governance.properties().requestLink(r.governanceId()) : null);
  }

  /**
   * The user's own requests with the governed ones that are open brought in step with the console
   * (P2-GRP-10): asked about together, within the time a list of groups gets. One the console
   * doesn't answer for in time is shown as stored (the next look or the refresh job catches it
   * up); it used to be one call after another, up to 10 s each, while the page waited.
   */
  private List<AccessRequests.Request> mineInStep(SessionUser user) {
    List<AccessRequests.Request> own = requests.ofRequester(user.key());
    List<String> open = own.stream().filter(r -> r.governed() && r.pending() && !r.submitting()).map(AccessRequests.Request::governanceId).toList();
    if (open.isEmpty() || !governance.properties().enabled()) return own;
    Map<String, GovernanceClient.Remote> states;
    try {
      states = governance.states(open, GOVERNANCE_BUDGET);
    } catch (RuntimeException e) {
      // The console's address is not usable (see the log): shown as stored.
      return own;
    }
    if (states.isEmpty()) return own;
    List<AccessRequests.Request> out = new ArrayList<>(own.size());
    for (AccessRequests.Request r : own) {
      GovernanceClient.Remote remote = r.governed() && r.pending() && !r.submitting() ? states.get(r.governanceId()) : null;
      out.add(remote == null ? r : mirror(r, remote));
    }
    return out;
  }

  /**
   * Brings the portal's record of a governed request in step with its state in the console:
   * completed is approved, rejected, failed and cancelled close it; anything else is mirrored.
   * Which other states the console ends a request in is not known here, so a request left in one
   * stays open until {@link #refreshRequests} closes it for its age (P2-GRP-13).
   */
  private AccessRequests.Request mirror(AccessRequests.Request r, GovernanceClient.Remote remote) {
    String note = remote.detail() == null || remote.detail().isBlank() ? null : withoutControls(remote.detail());
    try {
      return switch (remote.state()) {
        case "completed" -> requests.close(r.id(), AccessRequests.APPROVED, "governance", "Governance", note);
        case "rejected", "failed" -> requests.close(r.id(), AccessRequests.REJECTED, "governance", "Governance", note);
        case "cancelled" -> requests.close(r.id(), AccessRequests.CANCELLED, "governance", "Governance", note);
        default -> {
          AccessRequests.Request m = remote.state().equals(r.governanceState()) ? r : requests.mirror(r.id(), remote.state());
          yield m == null ? r : m;
        }
      };
    } catch (ApiException e) {
      // Closed meanwhile (409): the stored one is current.
      AccessRequests.Request now = requests.find(r.id());
      return now == null ? r : now;
    }
  }

  // ---------------------------------------------------------------------------
  // Definitions and the user's relation to a group
  // ---------------------------------------------------------------------------

  /** Definitions with group access in the user's directory (only there can they be a member). */
  public List<DirectoryDefinition> definitions(SessionUser user) {
    return store.snapshot().definitions.stream()
        .filter(d -> d.groupAccess() && directories.available(d.directory()) && directories.same(d.directory(), user.directory()))
        .toList();
  }

  public List<GroupDirectory> directoriesFor(SessionUser user) {
    return definitions(user).stream().map(d -> new GroupDirectory(d.id(), d.name(), d.slug(), d.icon(), d.groups().requireReason(),
        d.groups().allowLeave(), maxDays(d))).toList();
  }

  /** A definition with group access the user can use (404 otherwise: it isn't theirs to know about). */
  DirectoryDefinition definition(SessionUser user, String id) {
    return definitions(user).stream().filter(d -> d.id().equals(id) || d.slug().equals(id)).findFirst()
        .orElseThrow(() -> ApiException.notFound("No such group directory"));
  }

  /**
   * A definition with group access, for managing requests: also in another directory when the
   * user may edit it (administrators review every directory's requests).
   */
  private DirectoryDefinition managedDefinition(SessionUser user, String id) {
    DirectoryDefinition def = store.snapshot().definitions.stream().filter(d -> d.id().equals(id)).findFirst().orElse(null);
    if (def == null || !def.groupAccess() || !directories.available(def.directory())) throw ApiException.notFound("No such group directory");
    return def;
  }

  private FormField memberField(DirectoryDefinition def) {
    return memberships.field(entries.form(def), def.groups().memberAttribute());
  }

  /** The value naming the user in the member attribute: their DN, or their login name (memberUid). */
  static String memberValue(SessionUser user, FormField field) {
    return Memberships.dnValued(field) ? user.dn() : user.username();
  }

  private static Filter memberFilter(SessionUser user, FormField field) {
    return Filter.createEqualityFilter(field.attribute(), memberValue(user, field));
  }

  /**
   * {@code attr} names the user, or one of their groups: one filter per {@value #MAX_OWNER_GROUPS}
   * of their groups, so a member of many groups has all of them counted (GRP-09).
   */
  private static List<Filter> namedBy(String attr, SessionUser user) {
    List<String> groups = List.copyOf(user.groups());
    List<Filter> out = new ArrayList<>();
    int from = 0;
    do {
      List<Filter> any = new ArrayList<>(List.of(Filter.createEqualityFilter(attr, user.dn())));
      groups.subList(from, Math.min(groups.size(), from + MAX_OWNER_GROUPS)).forEach(g -> any.add(Filter.createEqualityFilter(attr, g)));
      out.add(any.size() == 1 ? any.get(0) : Filter.createORFilter(any));
      from += MAX_OWNER_GROUPS;
    } while (from < groups.size());
    return out;
  }

  private static boolean names(List<String> owners, SessionUser user) {
    return owners.stream().anyMatch(o -> Dns.equal(o, user.dn()) || user.groups().stream().anyMatch(g -> Dns.equal(g, o)));
  }

  private boolean canEdit(SessionUser user, DirectoryDefinition def) {
    return entries.access(user, def).atLeast(AccessLevel.WRITE);
  }

  private static Integer maxDays(DirectoryDefinition def) {
    return def.groups().maxMembership() > 0 ? def.groups().maxMembership() : null;
  }

  private static LocalDate today() {
    return LocalDate.now(ZoneOffset.UTC);
  }

  /** The last day a membership granted on {@code today} may have. */
  private static LocalDate latest(DirectoryDefinition def, LocalDate today) {
    int max = def.groups().maxMembership();
    return today.plusDays(max > 0 ? max : GroupAccess.MAX_MEMBERSHIP_DAYS);
  }

  /**
   * The end date asked for ({@code yyyy-MM-dd}; null when none is): today or a later day, no later
   * than the directory's longest membership allows.
   */
  private static LocalDate endDate(DirectoryDefinition def, String until, LocalDate today) {
    if (until == null || until.isBlank()) return null;
    LocalDate date;
    try {
      date = LocalDate.parse(until.trim());
    } catch (DateTimeParseException e) {
      throw ApiException.badRequest("The end date is not a date", Map.of("until", "Use a date like " + today.plusDays(30)));
    }
    if (date.isBefore(today)) throw ApiException.badRequest("The end date has passed", Map.of("until", "Choose today or a later day"));
    LocalDate latest = latest(def, today);
    if (date.isAfter(latest)) {
      int max = def.groups().maxMembership();
      throw ApiException.badRequest("The end date is too far away",
          Map.of("until", "No later than " + latest + (max > 0 ? ": this directory grants at most " + max + " days" : "")));
    }
    return date;
  }

  /** The end date of a membership granted today: the one chosen, else the directory's longest (none without a limit). */
  private static LocalDate granted(DirectoryDefinition def, LocalDate chosen, LocalDate today) {
    if (chosen != null) return chosen;
    return def.groups().maxMembership() > 0 ? latest(def, today) : null;
  }

  private Filter requestFilter(DirectoryDefinition def) {
    return filter(def, def.groups().requestFilter(), "request");
  }

  /** The filter of the groups joined without approval; null: none is. */
  private Filter openFilter(DirectoryDefinition def) {
    return filter(def, def.groups().openFilter(), "open-group");
  }

  private static Filter filter(DirectoryDefinition def, String f, String what) {
    if (f == null) return null;
    try {
      return Filter.create(f);
    } catch (LDAPException e) {
      throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "The group directory \"" + def.name() + "\" has an invalid " + what + " filter");
    }
  }

  private static String normal(String dn) {
    try {
      return new com.unboundid.ldap.sdk.DN(dn).toNormalizedString();
    } catch (LDAPException e) {
      return dn.toLowerCase(Locale.ROOT);
    }
  }

  private List<String> displayAttributes(DirectoryDefinition def) {
    List<String> attrs = new ArrayList<>(List.of(def.titleAttribute(), "description", def.groups().ownerAttributeOrDefault()));
    return attrs.stream().distinct().toList();
  }

  private static String title(DirectoryDefinition def, DirectoryEntry e) {
    String t = e.first(def.titleAttribute());
    return t != null ? t : Dns.rdnValue(e.dn());
  }

  private Map<String, String> myPending(SessionUser user) {
    Map<String, String> out = new HashMap<>();
    for (AccessRequests.Request r : requests.pendingOf(user.key())) {
      out.put(r.definitionId() + "|" + normal(r.groupDn()), r.id());
    }
    return out;
  }

  // ---------------------------------------------------------------------------
  // Lookup
  // ---------------------------------------------------------------------------

  /** Groups matching {@code q} (all when blank) in one definition, or every one the user can use. */
  public GroupList search(SessionUser user, String q, String definitionId) {
    List<DirectoryDefinition> defs = definitionId == null || definitionId.isBlank() ? definitions(user) : List.of(definition(user, definitionId));
    return list(user, defs, q, false);
  }

  /** The groups the user belongs to. */
  public GroupList mine(SessionUser user) {
    return list(user, definitions(user), null, true);
  }

  private GroupList list(SessionUser user, List<DirectoryDefinition> defs, String q, boolean onlyMine) {
    Map<String, String> pending = myPending(user);
    List<GroupSummary> out = new ArrayList<>();
    boolean truncated = false;
    // A group nested in an administrators' group is not offered for joining either: by its memberOf
    // here (read with the list, no further search); joining asks the directory in full.
    List<String> administrators = administratorGroups();
    for (DirectoryDefinition def : defs) {
      FormField member = memberField(def);
      Map<String, String> until = new HashMap<>();
      for (MembershipExpiries.Expiry x : expiries.ofMember(def.id(), memberValue(user, member))) until.put(normal(x.groupDn()), x.until());
      boolean editor = canEdit(user, def);
      String system = governedSystem(def);
      boolean governed = system != null;
      List<String> wanted = displayAttributes(def);
      if (!administrators.isEmpty()) {
        wanted = new ArrayList<>(wanted);
        wanted.add("memberOf");
      }
      var found = entries.searchInNamespace(def, q, onlyMine ? memberFilter(user, member) : null, SEARCH_LIMIT, wanted);
      truncated |= found.truncated();
      // Membership and the request and open-group filters, for the groups shown only (GRP-14).
      List<String> shown = found.entries().stream().map(DirectoryEntry::dn).toList();
      Set<String> mine = onlyMine ? shown.stream().map(GroupService::normal).collect(java.util.stream.Collectors.toSet())
          : entries.matchingInNamespace(def, shown, memberFilter(user, member));
      Filter rf = requestFilter(def);
      Set<String> requestable = rf == null ? null : entries.matchingInNamespace(def, shown, rf);
      Filter of = governed ? null : openFilter(def);
      Set<String> open = of == null ? Set.of() : entries.matchingInNamespace(def, shown, of);
      // Governance, asked once for the groups that need it, within a time budget (GRP-01).
      Map<String, GovernanceClient.Lookup> governance = governed ? this.governance.lookupAll(system, shown.stream()
          .filter(dn -> !mine.contains(normal(dn)) && (requestable == null || requestable.contains(normal(dn)))).toList(), GOVERNANCE_BUDGET)
          : Map.of();
      for (DirectoryEntry e : found.entries()) {
        String key = normal(e.dn());
        boolean isMember = mine.contains(key);
        boolean owner = names(e.values(def.groups().ownerAttributeOrDefault()), user);
        // A group governance didn't answer for in time isn't offered, as when it can't be reached.
        boolean allowed = isMember || !governed || (governance.containsKey(e.dn()) && governance.get(e.dn()).requestable());
        boolean takesRequests = (requestable == null || requestable.contains(key)) && allowed;
        out.add(new GroupSummary(def.id(), def.name(), e.dn(), title(def, e), e.first("description"), isMember, owner, owner || editor,
            takesRequests, takesRequests && !governed && open.contains(key) && !privileged(e.dn())
                && !anyAdministrators(e.values("memberOf"), administrators), pending.get(def.id() + "|" + key),
            isMember ? until.get(key) : null));
      }
    }
    out.sort(Comparator.comparing(GroupSummary::name, String.CASE_INSENSITIVE_ORDER).thenComparing(GroupSummary::definitionName));
    if (out.size() > SEARCH_LIMIT) {
      truncated = true;
      out = new ArrayList<>(out.subList(0, SEARCH_LIMIT));
    }
    return new GroupList(out, truncated);
  }

  /** One group, with its owners and how many members it has. */
  public GroupDetail detail(SessionUser user, String definitionId, String dn) {
    DirectoryDefinition def = definition(user, definitionId);
    FormField member = memberField(def);
    String ownerAttr = def.groups().ownerAttributeOrDefault();
    List<String> attrs = new ArrayList<>(displayAttributes(def));
    attrs.add(member.attribute());
    DirectoryEntry e = entries.readInNamespace(def, dn, attrs);
    String key = member.attribute().toLowerCase(Locale.ROOT);
    boolean partial = e.attributes().keySet().stream().anyMatch(k -> k.startsWith(key + ";range="));
    List<String> values = e.values(member.attribute());
    String mine = memberValue(user, member);
    boolean isMember = partial ? entries.matchesInNamespace(def, e.dn(), memberFilter(user, member))
        : values.stream().anyMatch(v -> Memberships.dnValued(member) ? Dns.equal(v, mine) : v.equalsIgnoreCase(mine));
    List<String> owners = e.values(ownerAttr);
    boolean owner = names(owners, user);
    boolean canManage = owner || canEdit(user, def);
    Filter rf = requestFilter(def);
    boolean requestable = (rf == null || entries.matchesInNamespace(def, e.dn(), rf)) && (isMember || governanceAllows(def, e.dn()));
    Filter of = openFilter(def);
    // An administrators' group is never joined at once, whatever the open-group filter says.
    boolean joinable = requestable && governedSystem(def) == null && of != null && entries.matchesInNamespace(def, e.dn(), of)
        && !privilegedOrUnknown(def, e.dn());
    String pending = myPending(user).get(def.id() + "|" + normal(e.dn()));
    int open = canManage ? requests.pendingIn(def.id(), e.dn()).size() : 0;
    MembershipExpiries.Expiry ends = isMember ? expiries.find(def.id(), e.dn(), mine) : null;
    GroupSummary summary = new GroupSummary(def.id(), def.name(), e.dn(), title(def, e), e.first("description"), isMember, owner, canManage,
        requestable, joinable, pending, ends == null ? null : ends.until());
    List<Person> ownerList = people(def, owners.stream().limit(MAX_OWNERS_SHOWN).toList(), true);
    // What requireUnprivileged refuses isn't offered either.
    boolean guarded = !(user.isAdmin() || canEdit(user, def)) && privilegedOrUnknown(def, e.dn());
    return new GroupDetail(summary, ownerList, owners.size() > MAX_OWNERS_SHOWN, partial ? null : values.size(), member.attribute(),
        def.groups().requireReason(), def.groups().allowLeave(), open, canManage && def.groups().ownersManage() && !guarded, maxDays(def),
        ownsContainer(user, def, parentOf(e.dn())) && !guarded);
  }

  /**
   * Names for DN values read from the definition's directory, {@value LdapDirectory#DN_BATCH} at
   * a time; values that aren't DNs (memberUid) keep their value as the name. Only people's names
   * are read (entries under the user search base that the sign-in filter matches): any other DN
   * (a nested group, an entry an owner named) is shown by its RDN, so a group's owners can't read
   * the names of arbitrary entries with the portal's service account (GRP-21).
   */
  private List<Person> people(DirectoryDefinition def, List<String> values, boolean dnValued) {
    Directories.Directory dir = directories.forDefinition(def);
    Map<String, DirectoryEntry> found = dnValued ? peopleByDn(dir, values, List.of("displayName", "cn")) : Map.of();
    List<Person> out = new ArrayList<>();
    for (String v : values) {
      if (!dnValued || !Dns.isValid(v)) {
        out.add(new Person(v, null, v));
        continue;
      }
      DirectoryEntry p = found.get(v);
      String name = p == null ? null : p.first("displayName") != null ? p.first("displayName") : p.first("cn");
      out.add(new Person(v, v, name != null ? name : Dns.rdnValue(v)));
    }
    return out;
  }

  /**
   * The people among DN values: entries under the user search base that the sign-in filter
   * matches, read {@value LdapDirectory#DN_BATCH} at a time (GRP-21). Values that aren't such a
   * person, or can't be read, are left out.
   */
  static Map<String, DirectoryEntry> peopleByDn(Directories.Directory dir, List<String> values, List<String> attributes) {
    String base = dir.config().effectiveUserSearchBase();
    List<String> under = values.stream().filter(v -> v != null && Dns.isValid(v) && Dns.isUnder(v, base, false)).distinct().toList();
    Map<String, DirectoryEntry> out = new HashMap<>();
    if (under.isEmpty()) return out;
    Filter person = People.userFilter(dir.config(), "*");
    for (int from = 0; from < under.size(); from += LdapDirectory.DN_BATCH) {
      List<String> chunk = under.subList(from, Math.min(under.size(), from + LdapDirectory.DN_BATCH));
      Map<String, DirectoryEntry> found;
      try {
        found = dir.ldap().findByDn(chunk, person, attributes);
      } catch (DirectoryException e) {
        continue;
      }
      for (String v : chunk) {
        DirectoryEntry p = found.get(LdapDirectory.normalDn(v));
        if (p != null) out.put(v, p);
      }
    }
    return out;
  }

  /**
   * Members a group's owner adds must be people of the directory (GRP-21): a person's DN under the
   * user search base, or (memberUid) a person's login name. Who may edit the directory's entries
   * adds any valid value, nested groups included.
   */
  private void requirePeople(DirectoryDefinition def, FormField member, List<String> adding) {
    if (adding.isEmpty()) return;
    // Over the limit: Memberships refuses it, before any directory is read for it.
    if (adding.size() > memberships.maxPerChange()) return;
    Directories.Directory dir = directories.forDefinition(def);
    Set<String> people = Memberships.dnValued(member)
        ? peopleByDn(dir, adding, List.of("1.1")).keySet()
        : membersByLogin(dir, adding, List.of(dir.config().getUsernameAttribute())).keySet();
    List<String> not = adding.stream().filter(v -> !people.contains(v)).limit(5).toList();
    if (!not.isEmpty()) {
      throw ApiException.badRequest(not.stream().map(v -> "\"" + (v.length() > 80 ? v.substring(0, 80) + "..." : v) + "\"")
          .collect(java.util.stream.Collectors.joining(", ")) + (not.size() == 1 ? " is not a person" : " are not people") + " of this directory");
    }
  }

  // ---------------------------------------------------------------------------
  // Managing a group (owners, editors)
  // ---------------------------------------------------------------------------

  /** The group's entry, when the user manages it (owner or editor); 403 otherwise. */
  private DirectoryEntry managed(SessionUser user, DirectoryDefinition def, String dn) {
    DirectoryEntry e = entries.readInNamespace(def, dn, List.of(def.titleAttribute(), def.groups().ownerAttributeOrDefault()));
    if (!names(e.values(def.groups().ownerAttributeOrDefault()), user) && !canEdit(user, def)) {
      throw ApiException.forbidden("Only the group's owners can do this");
    }
    return e;
  }

  /** A page of the group's members, filtered by {@code q} (value or name), for those who manage it. */
  public MemberPage members(SessionUser user, String definitionId, String dn, String q, int page) {
    DirectoryDefinition def = definition(user, definitionId);
    managed(user, def, dn);
    FormField member = memberField(def);
    // Every member, also of a group the directory returns in ranges (Active Directory, over 1,500).
    DirectoryEntry e = directories.forDefinition(def).ldap().withAllValues(entries.readInNamespace(def, dn, List.of(member.attribute())),
        member.attribute());
    String key = member.attribute().toLowerCase(Locale.ROOT);
    boolean partial = e.attributes().keySet().stream().anyMatch(k -> k.startsWith(key + ";range="));
    String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
    List<String> values = e.values(member.attribute()).stream().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    // Filtered by value (a DN's RDN holds the name, e.g. uid=alice); names are read for the page shown.
    List<String> matching = needle.isEmpty() ? values : values.stream().filter(v -> v.toLowerCase(Locale.ROOT).contains(needle)).toList();
    int p = Math.max(1, page);
    // In long: a huge page number overflowed int and failed with a 500 (GRP-17); past the end is an empty page.
    int from = (int) Math.min((long) (p - 1) * MEMBERS_PAGE, matching.size());
    List<String> shown = matching.subList(from, Math.min(from + MEMBERS_PAGE, matching.size()));
    Map<String, String> until = new HashMap<>();
    for (MembershipExpiries.Expiry x : expiries.ofGroup(def.id(), e.dn())) until.put(normal(x.member()), x.until());
    List<Member> items = people(def, shown, Memberships.dnValued(member)).stream()
        .map(m -> new Member(m.value(), m.dn(), m.name(), until.get(normal(m.value())))).toList();
    return new MemberPage(items, matching.size(), p, MEMBERS_PAGE, partial);
  }

  /**
   * Adds and removes members of a group the user manages. The members added belong to it until
   * the end of {@code until} (a day; none: the directory's longest membership, or for good without
   * one, which also forgets an end date they had).
   */
  public Memberships.Change changeMembers(SessionUser user, String definitionId, String dn, List<String> add, List<String> remove, String until) {
    DirectoryDefinition def = definition(user, definitionId);
    DirectoryEntry e = managed(user, def, dn);
    boolean editor = canEdit(user, def);
    if (!editor) requirePeople(def, memberField(def), distinct(add));
    LocalDate today = today();
    LocalDate ends = distinct(add).isEmpty() ? null : granted(def, endDate(def, until, today), today);
    return changeWithEndDate(user, def, e.dn(), title(def, e), add, remove, ends, editor ? null : VIA_OWNER);
  }

  /**
   * Sets, changes or (with none) clears the end date of a member of a group the user manages.
   * Where the directory limits memberships, a member's end date can't be cleared.
   */
  public Member setMemberUntil(SessionUser user, String definitionId, String dn, String member, String until) {
    DirectoryDefinition def = definition(user, definitionId);
    DirectoryEntry e = managed(user, def, dn);
    requireUnprivileged(user, def, e.dn());
    FormField field = memberField(def);
    String value = member == null ? "" : member.trim();
    if (value.isEmpty() || !entries.matchesInNamespace(def, e.dn(), Filter.createEqualityFilter(field.attribute(), value))) {
      throw ApiException.notFound("Not a member of this group");
    }
    LocalDate ends = endDate(def, until, today());
    int max = def.groups().maxMembership();
    if (ends == null && max > 0) {
      throw ApiException.badRequest("Memberships here have an end date", Map.of("until", "Required: this directory grants at most " + max + " days"));
    }
    MembershipExpiries.Expiry old = expiries.find(def.id(), e.dn(), value);
    AuditLog.Draft event = audit.event("group.membership-end-date").by(user).definition(def.id()).directory(entries.directoryId(def))
        .target("group", e.dn(), title(def, e)).detail("member", value)
        .changes(List.of(new AuditEvent.Change("until", old == null ? List.of() : List.of(old.until()), ends == null ? List.of() : List.of(ends.toString()))));
    if (ends == null) forgetEndDates(def.id(), e.dn(), List.of(value));
    else expiries.set(identified(def, List.of(record(def, e.dn(), title(def, e), value, ends, user))));
    event.success();
    return new Member(value, null, value, ends == null ? null : ends.toString());
  }

  private static MembershipExpiries.Expiry record(DirectoryDefinition def, String groupDn, String groupName, String member, LocalDate until,
      SessionUser by) {
    return new MembershipExpiries.Expiry(def.id(), groupDn, groupName, member, until.toString(), by == null ? null : by.key(),
        Instant.now().truncatedTo(ChronoUnit.MILLIS).toString(), null);
  }

  /*
   * P2-GRP-05: an end date is kept by the member's DN. A member renamed or moved outside the portal
   * (a move between organizational units after a change of department is routine) has a new DN, a
   * directory with referential integrity writes it into the group, and the hourly run then found
   * the recorded DN gone and forgot the end date without a word: the membership never ended. The
   * member's stable id (the first of these the directory gives) is now kept with the end date, so
   * the run finds the entry under its new DN and moves the end date; an end date that is forgotten
   * all the same is audited.
   */
  static final List<String> STABLE_IDS = List.of("entryUUID", "nsUniqueId", "objectGUID");

  /** "attribute=value" of the first stable id the entry carries (objectGUID base64, as it is read); null without one. */
  private static String stableId(DirectoryEntry e) {
    if (e == null) return null;
    for (String a : STABLE_IDS) {
      String v = e.first(a);
      if (v != null && !v.isBlank()) return a + "=" + v;
    }
    return null;
  }

  /** The stable ids of those of {@code members} that are entries, by normalized DN; none when the directory doesn't answer. */
  private Map<String, String> stableIds(DirectoryDefinition def, Collection<String> members) {
    List<String> dns = members.stream().filter(Dns::isValid).toList();
    if (dns.isEmpty()) return Map.of();
    try {
      Map<String, String> out = new HashMap<>();
      directories.forDefinition(def).ldap().findByDn(dns, null, STABLE_IDS).forEach((key, entry) -> {
        String id = stableId(entry);
        if (id != null) out.put(key, id);
      });
      return out;
    } catch (RuntimeException e) {
      log.debug("Could not read the stable ids of {} members of a group in {}: {}", dns.size(), def.name(), LogSafe.of(String.valueOf(e.getMessage())));
      return Map.of();
    }
  }

  /** The records with their members' stable ids, where the directory gives them (the hourly run adds those missing). */
  private List<MembershipExpiries.Expiry> identified(DirectoryDefinition def, List<MembershipExpiries.Expiry> records) {
    Map<String, String> ids = stableIds(def, records.stream().filter(x -> x.memberId() == null).map(MembershipExpiries.Expiry::member).toList());
    if (ids.isEmpty()) return records;
    return records.stream().map(x -> {
      String id = x.memberId() == null ? ids.get(normal(x.member())) : null;
      return id == null ? x : x.withMemberId(id);
    }).toList();
  }

  /** The DN of the one entry with this stable id ("attribute=value") in the definition's directory; null when none, several, or it can't be asked. */
  private String currentDn(DirectoryDefinition def, String memberId) {
    int eq = memberId.indexOf('=');
    if (eq < 1 || memberId.startsWith(PORTAL_ID)) return null;
    String attribute = memberId.substring(0, eq);
    String value = memberId.substring(eq + 1);
    try {
      Directories.Directory dir = directories.forDefinition(def);
      Filter f = "objectGUID".equalsIgnoreCase(attribute) ? Filter.createEqualityFilter(attribute, java.util.Base64.getDecoder().decode(value))
          : Filter.createEqualityFilter(attribute, value);
      List<DirectoryEntry> found = dir.ldap().search(dir.config().getBaseDn(), SearchScope.SUB, f, 2, List.of("1.1")).entries();
      if (found.size() > 1) throw new CannotTell("more than one entry has " + attribute + " " + value);
      return found.isEmpty() ? null : found.get(0).dn();
    } catch (CannotTell e) {
      throw e;
    } catch (RuntimeException e) {
      // Not "no such entry": the search itself failed (a time-out, a limit, no connection). The caller
      // keeps the end date and asks again at its next run; it used to drop it, and the membership
      // then never ended.
      throw new CannotTell("the directory could not be searched by " + attribute + ": " + e.getMessage());
    }
  }

  /** The entry behind a stable id could not be determined: neither "there" nor "gone". */
  private static final class CannotTell extends RuntimeException {
    CannotTell(String message) {
      super(message);
    }
  }

  /**
   * Forgets the end dates of these members of a group, and with each the other half of a rename
   * the portal followed (the same grant, kept under the member's earlier DN, see
   * {@link #rebaseEndDates}). Forgetting only the record named left that half behind, and the hourly
   * run, finding it under a DN the group no longer holds, moved it to the member's current DN:
   * an end date that had been cleared came back.
   */
  private void forgetEndDates(String definitionId, String groupDn, Collection<String> members) {
    if (members.isEmpty()) return;
    List<MembershipExpiries.Expiry> held = expiries.ofGroup(definitionId, groupDn);
    if (held.isEmpty()) return;
    Set<String> named = new HashSet<>();
    for (String m : members) named.add(normal(m));
    Set<String> grants = new HashSet<>();
    for (MembershipExpiries.Expiry x : held) if (x.memberId() != null && named.contains(normal(x.member()))) grants.add(x.memberId());
    List<String> all = new ArrayList<>(members);
    for (MembershipExpiries.Expiry x : held) {
      if (x.memberId() != null && grants.contains(x.memberId()) && !named.contains(normal(x.member()))) all.add(x.member());
    }
    expiries.clear(definitionId, groupDn, all);
  }

  /**
   * An id the portal gives a time-limited membership it could read no stable id for when the
   * member was renamed here, so that the two records a rename leaves (old and new DN) are known as
   * one grant. Not an attribute: nothing is looked up by it, and a stable id replaces it once the
   * group holds one of the two.
   */
  private static final String PORTAL_ID = "portal=";

  /** Whether two records of one group are one grant under two member values: what a rename in the portal leaves behind. */
  private static boolean sameGrant(MembershipExpiries.Expiry a, MembershipExpiries.Expiry b) {
    return a.memberId() != null && a.memberId().equals(b.memberId());
  }

  /**
   * A record whose member value the group no longer holds. The other half of a rename the portal
   * followed (it keeps the end date under both DNs) just goes. A member whose entry was renamed
   * or moved outside the portal is found by its stable id: the end date moves to the DN the group
   * holds now and is returned. Otherwise the member was removed elsewhere: the end date is dropped,
   * audited. Null unless the end date moved.
   */
  private MembershipExpiries.Expiry followMember(DirectoryDefinition def, MembershipExpiries.Expiry x, Set<String> present,
      List<MembershipExpiries.Expiry> records) {
    if (records.stream().anyMatch(y -> y != x && present.contains(normal(y.member())) && sameGrant(x, y))) {
      expiries.remove(x);
      return null;
    }
    String now = x.memberId() == null ? null : currentDn(def, x.memberId());
    if (now == null || Dns.equal(now, x.member()) || !present.contains(normal(now))) {
      drop(def, x, "member no longer in the group");
      return null;
    }
    // An end date set for the new DN meanwhile is the one that counts.
    if (expiries.find(def.id(), x.groupDn(), now) != null) {
      expiries.remove(x);
      return null;
    }
    MembershipExpiries.Expiry moved = x.withMember(now);
    expiries.set(List.of(moved));
    expiries.remove(x);
    try {
      audit.event("group.membership-end-date").system().definition(def.id()).directory(entries.directoryId(def))
          .target("group", x.groupDn(), x.groupName()).detail("member", now).detail("previousMember", x.member())
          .detail("why", "member renamed in the directory").detail("until", x.until()).success();
    } catch (RuntimeException e) {
      log.warn("Moved the end date of {} in {} to {}, but could not audit it: {}", LogSafe.of(x.member()), LogSafe.of(x.groupDn()), LogSafe.of(now),
          LogSafe.of(e.getMessage()));
    }
    return moved;
  }

  /**
   * Changes a group's members for a caller that has authorized it ({@code via}, as for
   * {@link Memberships#change}), keeping the portal's end dates in step: members added get
   * {@code until} (none: an end date they had is forgotten), members removed lose theirs. The end
   * dates are recorded before the group changes, so a membership never outlasts what was granted
   * because recording failed; when the directory refuses the change they are put back.
   */
  private Memberships.Change changeWithEndDate(SessionUser user, DirectoryDefinition def, String groupDn, String groupName, List<String> add,
      List<String> remove, LocalDate until, String via) {
    List<String> adding = distinct(add);
    List<String> removing = distinct(remove);
    // Removing (leaving, expiry) takes rights away; adding through group access must not grant them.
    if (!adding.isEmpty()) requireUnprivileged(user, def, groupDn);
    String attribute = memberField(def).attribute();
    if (until == null) {
      Memberships.Change change = memberships.change(user, def, groupDn, attribute, add, remove, via);
      List<String> forget = new ArrayList<>(adding);
      forget.addAll(removing);
      forgetEndDates(def.id(), groupDn, forget);
      return change;
    }
    Map<String, MembershipExpiries.Expiry> before = new HashMap<>();
    for (MembershipExpiries.Expiry x : expiries.ofGroup(def.id(), groupDn)) before.put(normal(x.member()), x);
    expiries.set(identified(def, adding.stream().map(v -> record(def, groupDn, groupName, v, until, user)).toList()));
    Memberships.Change change;
    try {
      change = memberships.change(user, def, groupDn, attribute, add, remove, via);
    } catch (RuntimeException e) {
      // The directory may have made the change all the same (its answer lost to a timeout, or a
      // failure after the write): read the group again (GRP-08). Done: so be it, the end dates stay.
      // A refusal of the portal's own (ApiException) comes before any write: nothing to check.
      boolean uncertain = !(e instanceof ApiException) && !(adding.isEmpty() && removing.isEmpty());
      Set<String> present = uncertain ? presentMembers(def, groupDn, attribute) : null;
      if (present != null && adding.stream().allMatch(v -> present.contains(normal(v))) && removing.stream().noneMatch(v -> present.contains(normal(v)))) {
        log.warn("Changing the members of {} reported an error, but the directory has the change: kept ({})", LogSafe.of(groupDn),
            LogSafe.of(e.getMessage()));
        change = new Memberships.Change(groupDn, attribute, adding, removing, false);
      } else {
        // Not done: end dates are taken back for members the group doesn't have. Those it can't be
        // told about stay; the daily run drops them if the member never shows up.
        List<String> absent = !uncertain ? adding : present == null ? List.of() : adding.stream().filter(v -> !present.contains(normal(v))).toList();
        expiries.clear(def.id(), groupDn, absent.stream().filter(v -> !before.containsKey(normal(v))).toList());
        expiries.set(adding.stream().map(v -> before.get(normal(v))).filter(x -> x != null).toList());
        throw e;
      }
    }
    Set<String> added = new TreeSet<>(adding.stream().map(GroupService::normal).toList());
    forgetEndDates(def.id(), groupDn, removing.stream().filter(v -> !added.contains(normal(v))).toList());
    try {
      audit.event("group.membership-end-date").by(user).definition(def.id()).directory(entries.directoryId(def)).target("group", groupDn, groupName)
          .detail("members", String.join("; ", adding.stream().limit(20).toList())).detail("count", adding.size())
          .detail("until.new", until.toString()).detail("via", via).success();
    } catch (RuntimeException e) {
      // The group has changed (and that is audited): the caller must not undo its own work over this.
      log.error("Could not record the end date {} set in {}: {}", until, LogSafe.of(groupDn), LogSafe.of(e.getMessage()));
    }
    return change;
  }

  /**
   * Whether the group has {@code member} now; false when that can't be told. A DN is matched by
   * the directory, which reads no values (GRP-11: the whole member list was read, and each value
   * parsed, for every approval); a login name (memberUid) is compared as before, ignoring case.
   */
  private boolean hasMember(DirectoryDefinition def, String groupDn, FormField field, String member) {
    if (!Memberships.dnValued(field) || !Dns.isValid(member)) {
      Set<String> present = presentMembers(def, groupDn, field.attribute());
      return present != null && present.contains(normal(member));
    }
    try {
      return entries.matchesInNamespace(def, groupDn, Filter.createEqualityFilter(field.attribute(), member));
    } catch (RuntimeException e) {
      return false;
    }
  }

  /** The group's members (normalized) as the directory has them now; null when that can't be told. */
  private Set<String> presentMembers(DirectoryDefinition def, String groupDn, String attribute) {
    try {
      LdapDirectory ldap = directories.forDefinition(def).ldap();
      DirectoryEntry g = ldap.get(groupDn, List.of(attribute));
      if (g == null) return null;
      g = ldap.withAllValues(g, attribute);
      String key = attribute.toLowerCase(Locale.ROOT);
      if (g.attributes().keySet().stream().anyMatch(k -> k.startsWith(key + ";range="))) return null;
      return new TreeSet<>(g.values(attribute).stream().map(GroupService::normal).toList());
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * Members' entries by login value (memberUid), as the sign-in filter finds them: one search for
   * an OR of {@value LdapDirectory#DN_BATCH} values' filters, the entries matched back to values
   * by the filter itself (the first one found for each, as a search for that value alone would).
   */
  static Map<String, DirectoryEntry> membersByLogin(Directories.Directory dir, List<String> values, List<String> attributes) {
    Map<String, DirectoryEntry> out = new HashMap<>();
    // The entries' attributes the sign-in filter tests, so it can be applied to them here.
    Set<String> read = new java.util.LinkedHashSet<>(attributes);
    read.addAll(com.winllc.dsp.ldap.Filters.attributes(People.userFilter(dir.config(), "x")));
    read.remove(com.winllc.dsp.ldap.Filters.EVERY_ATTRIBUTE);
    List<String> requested = List.copyOf(read);
    for (int from = 0; from < values.size(); from += LdapDirectory.DN_BATCH) {
      List<String> chunk = values.subList(from, Math.min(values.size(), from + LdapDirectory.DN_BATCH));
      Map<String, Filter> filters = new LinkedHashMap<>();
      for (String v : chunk) filters.putIfAbsent(v, People.userFilter(dir.config(), Filter.encodeValue(v)));
      LdapDirectory.Result found;
      try {
        found = dir.ldap().search(dir.config().effectiveUserSearchBase(), com.unboundid.ldap.sdk.SearchScope.SUB,
            Filter.createORFilter(List.copyOf(filters.values())), chunk.size() * 2 + 10, requested);
      } catch (DirectoryException e) {
        continue;
      }
      List<com.unboundid.ldap.sdk.Entry> entries = found.entries().stream().map(GroupService::sdkEntry).toList();
      // Read alone below: values the search may have cut short, or whose filter can't be applied here.
      List<String> unsure = new ArrayList<>();
      for (Map.Entry<String, Filter> f : filters.entrySet()) {
        DirectoryEntry p = null;
        boolean known = !found.truncated();
        for (int i = 0; i < entries.size(); i++) {
          try {
            if (f.getValue().matchesEntry(entries.get(i))) {
              p = found.entries().get(i);
              break;
            }
          } catch (LDAPException e) {
            known = false;
            break;
          }
        }
        if (p != null) out.put(f.getKey(), p);
        else if (!known) unsure.add(f.getKey());
      }
      for (String v : unsure) {
        try {
          List<DirectoryEntry> one = dir.ldap().search(dir.config().effectiveUserSearchBase(), com.unboundid.ldap.sdk.SearchScope.SUB,
              filters.get(v), 1, attributes).entries();
          if (!one.isEmpty()) out.put(v, one.get(0));
        } catch (DirectoryException e) {
          // Exported by its value alone.
        }
      }
    }
    return out;
  }

  private static com.unboundid.ldap.sdk.Entry sdkEntry(DirectoryEntry e) {
    com.unboundid.ldap.sdk.Entry out = new com.unboundid.ldap.sdk.Entry(e.dn());
    e.attributes().forEach((name, values) -> out.addAttribute(name, values.toArray(String[]::new)));
    return out;
  }

  /**
   * Adds people to and removes values (people or groups) from the group's owners, for those who
   * manage it, when its directory lets owners do so. The group keeps at least one owner.
   */
  public Memberships.Change changeOwners(SessionUser user, String definitionId, String dn, List<String> add, List<String> remove) {
    DirectoryDefinition def = definition(user, definitionId);
    DirectoryEntry e = managed(user, def, dn);
    if (!def.groups().ownersManage()) throw ApiException.forbidden("This directory's owners can't change a group's owners");
    requireUnprivileged(user, def, e.dn());
    String attr = def.groups().ownerAttributeOrDefault();
    FormField field = entries.form(def).fields().stream().filter(f -> f.multiValued() && f.attribute().equalsIgnoreCase(attr)).findFirst()
        .orElseThrow(() -> ApiException.badRequest("This directory's form has no field for the owner attribute (" + attr + ")"));
    List<String> present = e.values(attr);
    List<String> toAdd = distinct(add).stream().filter(v -> present.stream().noneMatch(p -> sameOwner(p, v))).toList();
    List<String> wanted = distinct(remove);
    List<String> toRemove = present.stream().filter(p -> wanted.stream().anyMatch(v -> sameOwner(p, v))).toList();
    if (toAdd.isEmpty() && toRemove.isEmpty()) throw ApiException.badRequest("Nothing to add or remove");
    Directories.Directory dir = directories.forDefinition(def);
    for (String v : toAdd) {
      if (People.byDn(dir, v) == null) throw ApiException.badRequest("\"" + (v.length() > 80 ? v.substring(0, 80) + "..." : v) + "\" is not a person of this directory");
    }
    if (present.size() - toRemove.size() + toAdd.size() < 1) throw ApiException.badRequest("A group keeps at least one owner: add another one first");
    // keepOne: two owners removing each other at once must not leave the group with none (GRP-15).
    EntryService.ValueChange c = entries.changeValues(user, def, e.dn(), field, toAdd, toRemove, true, canEdit(user, def) ? null : VIA_OWNERS, true);
    return new Memberships.Change(c.dn(), c.attribute(), c.added(), c.removed(), c.partial());
  }

  private static boolean sameOwner(String a, String b) {
    return Dns.isValid(a) && Dns.isValid(b) ? Dns.equal(a, b) : a.equalsIgnoreCase(b);
  }

  private static List<String> distinct(List<String> values) {
    return values == null ? List.of() : values.stream().filter(v -> v != null && !v.isBlank()).map(String::trim).distinct().toList();
  }

  /** People of the group's directory to add, for those who manage it: {@code value} is what the member attribute holds. */
  public List<Person> findPeople(SessionUser user, String definitionId, String dn, String q) {
    DirectoryDefinition def = definition(user, definitionId);
    managed(user, def, dn);
    boolean dnValued = Memberships.dnValued(memberField(def));
    List<Person> out = new ArrayList<>();
    for (SubjectSearchResult r : People.search(directories.forDefinition(def), q, 20)) {
      out.add(new Person(dnValued ? r.dn() : r.id(), r.dn(), r.label()));
    }
    return out;
  }

  /**
   * The group's members as CSV for those who manage it (at most {@code max}, by value): name, login,
   * e-mail, DN and the membership's end date, read from the group's directory. Cells are guarded
   * against spreadsheet formulas ({@link Csv}); the export is audited as {@code data.exported}.
   */
  public MemberExport exportMembers(SessionUser user, String definitionId, String dn, int max) {
    DirectoryDefinition def = definition(user, definitionId);
    DirectoryEntry group = managed(user, def, dn);
    FormField member = memberField(def);
    boolean dnValued = Memberships.dnValued(member);
    Directories.Directory dir = directories.forDefinition(def);
    List<String> values = dir.ldap().withAllValues(entries.readInNamespace(def, group.dn(), List.of(member.attribute())), member.attribute())
        .values(member.attribute()).stream().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    List<String> exported = values.stream().limit(Math.max(1, max)).toList();
    Map<String, String> until = new HashMap<>();
    for (MembershipExpiries.Expiry x : expiries.ofGroup(def.id(), group.dn())) until.put(normal(x.member()), x.until());
    String login = dir.config().getUsernameAttribute();
    List<String> attributes = List.of("displayName", "cn", login, "mail");
    // The members' entries, many a search (GRP-12): a member not found, or not readable, is exported by its value alone.
    // Only people's entries are read (GRP-21): any other DN is exported by its value.
    Map<String, DirectoryEntry> people = dnValued ? peopleByDn(dir, exported, attributes) : membersByLogin(dir, exported, attributes);
    StringBuilder out = new StringBuilder(Csv.BOM);
    Csv.row(out, List.of("name", "login", "mail", "dn", "until"));
    for (String v : exported) {
      DirectoryEntry p = people.get(v);
      String name = p == null ? null : p.first("displayName") != null ? p.first("displayName") : p.first("cn");
      String uid = p != null && p.first(login) != null ? p.first(login) : dnValued ? "" : v;
      Csv.row(out, List.of(name != null ? name : dnValued ? Dns.rdnValue(v) : v, uid, p == null || p.first("mail") == null ? "" : p.first("mail"),
          p != null ? p.dn() : dnValued ? v : "", until.getOrDefault(normal(v), "")));
    }
    boolean truncated = values.size() > exported.size();
    audit.event("data.exported").by(user).definition(def.id()).directory(entries.directoryId(def)).target("entry", group.dn(), title(def, group))
        .detail("format", "csv").detail("members", exported.size()).detail("attribute", member.attribute()).detail("truncated", truncated ? true : null)
        .detail("via", canEdit(user, def) ? null : VIA_OWNER).success();
    return new MemberExport(out.toString(), exported.size(), truncated, title(def, group));
  }

  /**
   * Looks up a pasted list of people for those who manage the group: each line is a login name, an
   * e-mail address or a DN, and must name exactly one person of the group's directory. Blank and
   * repeated lines are skipped; a person named twice is listed once.
   */
  public ResolvedPeople resolvePeople(SessionUser user, String definitionId, String dn, List<String> lines) {
    DirectoryDefinition def = definition(user, definitionId);
    DirectoryEntry group = managed(user, def, dn);
    FormField member = memberField(def);
    boolean dnValued = Memberships.dnValued(member);
    Directories.Directory dir = directories.forDefinition(def);
    Set<String> members = new TreeSet<>();
    for (String v : dir.ldap().withAllValues(entries.readInNamespace(def, group.dn(), List.of(member.attribute())), member.attribute())
        .values(member.attribute())) {
      members.add(normal(v));
    }
    List<FoundPerson> found = new ArrayList<>();
    List<String> notFound = new ArrayList<>();
    List<AmbiguousLine> ambiguous = new ArrayList<>();
    Set<String> seen = new TreeSet<>();
    for (String line : distinct(lines)) {
      List<SubjectSearchResult> matches;
      if (Dns.isValid(line) && line.contains("=")) {
        SubjectSearchResult p = People.byDn(dir, line);
        matches = p == null ? List.of() : List.of(p);
      } else {
        matches = People.exact(dir, line, 5);
      }
      if (matches.isEmpty()) {
        notFound.add(line);
      } else if (matches.size() > 1) {
        ambiguous.add(new AmbiguousLine(line, matches.stream().map(SubjectSearchResult::label).toList()));
      } else if (seen.add(normal(matches.get(0).dn()))) {
        SubjectSearchResult p = matches.get(0);
        String value = dnValued ? p.dn() : p.id();
        found.add(new FoundPerson(line, value, p.dn(), p.label(), members.contains(normal(value))));
      }
    }
    return new ResolvedPeople(found, notFound, ambiguous);
  }

  // ---------------------------------------------------------------------------
  // Organizational units: their owners create and delete the groups directly in them
  // ---------------------------------------------------------------------------

  /**
   * The containers of the definition's namespace whose owner attribute names the user, or one of
   * their groups; null where the definition names no such attribute (or can't be written through).
   */
  private static List<Filter> containerFilters(SessionUser user, DirectoryDefinition def) {
    String attr = def.groups().containerOwner();
    if (attr == null || def.readOnly()) return null;
    Filter container = Filter.createORFilter(CONTAINER_CLASSES.stream().map(c -> Filter.createEqualityFilter("objectClass", c)).toList());
    return namedBy(attr, user).stream().map(named -> Filter.createANDFilter(container, named)).toList();
  }

  /**
   * Up to {@code limit} containers of the definition the user owns: its base DN's entry and, with
   * scope sub, the containers below it.
   */
  private List<DirectoryEntry> ownedContainers(SessionUser user, DirectoryDefinition def, int limit) {
    List<Filter> filters = containerFilters(user, def);
    if (filters == null) return List.of();
    Map<String, DirectoryEntry> out = new LinkedHashMap<>();
    for (Filter owned : filters) {
      if (out.size() >= limit) break;
      try {
        for (DirectoryEntry e : directories.forDefinition(def).ldap()
            .search(def.baseDn(), "one".equals(def.scope()) ? SearchScope.BASE : SearchScope.SUB, owned, limit, List.of("1.1")).entries()) {
          if (out.size() < limit) out.putIfAbsent(normal(e.dn()), e);
        }
      } catch (DirectoryException e) {
        if (e.code() == DirectoryException.Code.NO_SUCH_OBJECT) return List.of();
        throw e;
      }
    }
    return List.copyOf(out.values());
  }

  /**
   * Whether the user owns this container of the definition's namespace, as the directory says now.
   * False for anything else (no such entry, outside the namespace, not a container, no owner
   * attribute set): the caller answers all of them alike.
   */
  private boolean ownsContainer(SessionUser user, DirectoryDefinition def, String dn) {
    List<Filter> filters = containerFilters(user, def);
    if (filters == null || !Dns.isValid(dn) || !Dns.isUnder(dn, def.baseDn(), false)) return false;
    if ("one".equals(def.scope()) && !Dns.equal(dn, def.baseDn())) return false;
    try {
      for (Filter owned : filters) {
        if (!directories.forDefinition(def).ldap().search(dn, SearchScope.BASE, owned, 1, List.of("1.1")).entries().isEmpty()) return true;
      }
      return false;
    } catch (DirectoryException e) {
      if (e.code() == DirectoryException.Code.NO_SUCH_OBJECT) return false;
      throw e;
    }
  }

  /** The entry a group is directly in; null for a DN without a parent. */
  private static String parentOf(String dn) {
    return Dns.isValid(dn) ? Dns.parse(dn).getParentString() : null;
  }

  /** The organizational units the user owns, by definition: where they may create groups. */
  public List<Container> containers(SessionUser user) {
    List<Container> out = new ArrayList<>();
    for (DirectoryDefinition def : definitions(user)) {
      try {
        for (DirectoryEntry e : ownedContainers(user, def, MAX_CONTAINERS)) out.add(new Container(def.id(), def.name(), e.dn(), Dns.rdnValue(e.dn())));
      } catch (DirectoryException e) {
        // The page still lists the groups: only creating is not offered for this directory now.
        log.warn("Could not look up the organizational units of {}: {}", LogSafe.of(def.name()), LogSafe.of(e.getMessage()));
      }
    }
    out.sort(Comparator.comparing(Container::name, String.CASE_INSENSITIVE_ORDER).thenComparing(Container::dn, String.CASE_INSENSITIVE_ORDER));
    return out;
  }

  /** The definition, when the user owns one of its organizational units; 403 otherwise. */
  private DirectoryDefinition forContainerOwner(SessionUser user, String definitionId) {
    DirectoryDefinition def = definition(user, definitionId);
    if (ownedContainers(user, def, 1).isEmpty()) throw ApiException.forbidden(NOT_CONTAINER_OWNER);
    return def;
  }

  /**
   * What a new group gets unless its creator says otherwise (by attribute, lower case): the creator
   * as its owner and, where the form or the object classes require a member, as its first member.
   */
  private Map<String, List<String>> creatorValues(SessionUser user, DirectoryDefinition def, FormDefinition form) {
    Map<String, List<String>> out = new LinkedHashMap<>();
    out.put(def.groups().ownerAttributeOrDefault(), List.of(user.dn()));
    FormField member = memberField(def);
    if (member.required() || entries.requiredByClasses(def, form, member.attribute())) {
      out.put(member.attribute().toLowerCase(Locale.ROOT), List.of(memberValue(user, member)));
    }
    return out;
  }

  /** The definition's form for a new group, for someone who owns one of its organizational units. */
  public NewGroupForm newGroupForm(SessionUser user, String definitionId) {
    DirectoryDefinition def = forContainerOwner(user, definitionId);
    FormDefinition form = entries.form(def);
    return new NewGroupForm(form, creatorValues(user, def, form));
  }

  /** A drop down's options of that form (as the directory editor's), for someone who owns one of the definition's organizational units. */
  public DirectoryOptions.Page newGroupOptions(SessionUser user, String definitionId, String fieldId, String q, List<String> values) {
    return entries.optionPageInNamespace(forContainerOwner(user, definitionId), fieldId, q, values);
  }

  /**
   * Creates a group directly in an organizational unit the user owns, from the definition's form:
   * its validation, the definition's filter, the {@code entry.create} audit event
   * ({@code details.via} {@value #VIA_CONTAINER_OWNER}) and the webhook apply as for an editor. The
   * creator becomes the group's owner (where the form has the owner field, or the object classes
   * allow the attribute) and, where a member is required, its first member, unless the values
   * name others. Any other parent is refused (403), whatever it is.
   */
  public CreatedGroup createGroup(SessionUser user, String definitionId, String container, Map<String, Object> values) {
    DirectoryDefinition def = definition(user, definitionId);
    String parent = container == null ? "" : container.trim();
    if (!ownsContainer(user, def, parent)) throw ApiException.forbidden(NOT_CONTAINER_OWNER);
    FormDefinition form = entries.form(def);
    Map<String, Object> input = new LinkedHashMap<>();
    if (values != null) values.forEach((k, v) -> input.put(k.toLowerCase(Locale.ROOT), v));
    // The creator becomes a member: never of a group that makes its members administrators.
    List<String> named = FormValidator.normalize(input.get(form.rdnAttribute().toLowerCase(Locale.ROOT)));
    if (!named.isEmpty() && Dns.isValid(parent)) {
      String dn = null;
      try {
        dn = Dns.build(form.rdnAttribute(), named.get(0), parent);
      } catch (RuntimeException notADn) {
        // Not a valid name: the form's validation says so.
      }
      if (dn != null) requireUnprivileged(user, def, dn);
    }
    Map<String, List<String>> extra = new LinkedHashMap<>();
    creatorValues(user, def, form).forEach((attribute, mine) -> {
      if (!FormValidator.normalize(input.get(attribute)).isEmpty()) return;
      boolean onForm = form.fields().stream()
          .anyMatch(f -> f.attribute().equalsIgnoreCase(attribute) && FormValidator.isWritable(form, f, FormValidator.Mode.CREATE));
      if (onForm) input.put(attribute, mine);
      // Not a field of the form: set all the same, where the group's object classes take it.
      else if (entries.allowedByClasses(def, form, attribute)) extra.put(attribute, mine);
    });
    DirectoryEntry created = entries.create(user, def, parent, input, VIA_CONTAINER_OWNER, extra);
    return new CreatedGroup(def.id(), created.dn(), title(def, created));
  }

  /**
   * Deletes a group for an owner of the organizational unit it is directly in (the directory is
   * asked now; an owner of a unit further up doesn't count): the usual {@code entry.delete} audit
   * event ({@code details.via} {@value #VIA_CONTAINER_OWNER}) and webhook. The group's open
   * requests are then closed as rejected, with a note saying why, and its end dates dropped.
   */
  public void deleteGroup(SessionUser user, String definitionId, String dn) {
    DirectoryDefinition def = definition(user, definitionId);
    DirectoryEntry e = entries.readInNamespace(def, dn, List.of(def.titleAttribute()));
    if (!ownsContainer(user, def, parentOf(e.dn()))) throw ApiException.forbidden("Only an owner of the group's organizational unit can delete it");
    // Deleting an administrators' group, then creating it again, would change who administers the portal.
    requireUnprivileged(user, def, e.dn());
    String name = title(def, e);
    // Its requests are closed here, as this user's decision; not by the change listener as the system's.
    String key = def.id() + "|" + normal(e.dn());
    deleting.add(key);
    try {
      entries.remove(user, def, e.dn(), VIA_CONTAINER_OWNER);
      try {
        closeRequestsOf(def, e.dn(), name, user, GROUP_DELETED, VIA_CONTAINER_OWNER);
        expiries.clear(def.id(), e.dn(), expiries.ofGroup(def.id(), e.dn()).stream().map(MembershipExpiries.Expiry::member).toList());
      } catch (RuntimeException failed) {
        // The group is gone (and that is audited): what is left over must not fail the delete.
        log.error("Deleted {}, but could not close its open requests or drop its end dates: {}", LogSafe.of(e.dn()), LogSafe.of(failed.getMessage()));
      }
    } finally {
      deleting.remove(key);
    }
  }

  /**
   * Closes the open requests for a group that is gone, as rejected with {@code note}: by
   * {@code user}, or by the portal when null. Each is recorded ({@code group.access-rejected});
   * one decided or withdrawn meanwhile is left alone. Returns how many were closed.
   */
  private int closeRequestsOf(DirectoryDefinition def, String groupDn, String groupName, SessionUser user, String note, String via) {
    int closed = 0;
    for (AccessRequests.Request r : requests.pendingIn(def.id(), groupDn)) {
      try {
        if (user != null) requests.close(r.id(), AccessRequests.REJECTED, user.key(), displayName(user), note);
        else requests.closeByPortal(r.id(), AccessRequests.REJECTED, note);
      } catch (ApiException decided) {
        // Decided or withdrawn meanwhile: nothing left to close.
        continue;
      }
      closed++;
      AuditLog.Draft event = audit.event("group.access-rejected");
      (user != null ? event.by(user) : event.system()).definition(def.id()).directory(entries.directoryId(def))
          .target("group", groupDn, groupName != null ? groupName : r.groupName()).detail("request", r.id())
          .detail("requester", r.requesterDn() != null ? r.requesterDn() : r.requester()).detail("note", note).detail("via", via).success();
    }
    return closed;
  }

  // ---------------------------------------------------------------------------
  // Joining and leaving
  // ---------------------------------------------------------------------------

  /** A control character other than a tab or a line break: nothing a person types, and not every store holds them (U+0000). */
  private static boolean control(char c) {
    return Character.isISOControl(c) && c != '\t' && c != '\n' && c != '\r';
  }

  /**
   * A reason or a note as text. A vertical tab or a form feed becomes a line break (office
   * applications paste one for a line break within a paragraph); other control characters are
   * refused.
   */
  private static String plainText(String field, String value) {
    if (value == null) return null;
    String text = value.indexOf('\u000B') < 0 && value.indexOf('\f') < 0 ? value : value.replace('\u000B', '\n').replace('\f', '\n');
    for (int i = 0; i < text.length(); i++) {
      if (control(text.charAt(i))) {
        throw ApiException.badRequest("The " + field + " contains a character that is not accepted", Map.of(field, "Control characters are not accepted"));
      }
    }
    return text;
  }

  /** Text from another system (the governance console's detail), without its control characters. */
  static String withoutControls(String value) {
    StringBuilder out = null;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (control(c)) {
        if (out == null) out = new StringBuilder(value.length()).append(value, 0, i);
      } else if (out != null) {
        out.append(c);
      }
    }
    return out == null ? value : out.toString();
  }

  /** Asks to join a group (it must take requests, and the user mustn't be a member already). */
  public AccessRequests.Request request(SessionUser user, String definitionId, String dn, String reason) {
    return request(user, definitionId, dn, reason, null);
  }

  /** As above, for access until the end of {@code until} (a day; none: no end asked, the directory's limit applies). */
  public AccessRequests.Request request(SessionUser user, String definitionId, String dn, String reason, String until) {
    DirectoryDefinition def = definition(user, definitionId);
    GroupAccess settings = def.groups();
    // Before trim(), which would take such characters off the ends and leave "" for a reason.
    String given = plainText("reason", reason);
    String why = given == null || given.isBlank() ? null : given.trim();
    if (why != null && why.length() > MAX_REASON) throw ApiException.badRequest("The reason is too long", Map.of("reason", "At most " + MAX_REASON + " characters"));
    if (why == null && settings.requireReason()) throw ApiException.badRequest("Say why you need access", Map.of("reason", "Required"));
    LocalDate ends = endDate(def, until, today());
    String asked = ends == null ? null : ends.toString();
    GroupDetail d = detail(user, def.id(), dn);
    AuditLog.Draft event = audit.event("group.access-requested").by(user).definition(def.id()).directory(entries.directoryId(def))
        .target("group", d.group().dn(), d.group().name());
    if (d.group().member()) throw new ApiException(HttpStatus.CONFLICT, "You are already a member of this group");
    if (!d.group().requestable()) throw ApiException.forbidden("This group doesn't take requests");
    if (d.group().open()) throw new ApiException(HttpStatus.CONFLICT, "This group is open: join it without a request");
    FormField member = memberField(def);
    String system = governedSystem(def);
    if (system == null) {
      AccessRequests.Request r = requests.add(def.id(), d.group().dn(), d.group().name(), user.key(), user.dn(), displayName(user),
          memberValue(user, member), why, asked, MAX_PENDING_PER_USER);
      event.detail("request", r.id()).detail("reason", why).detail("until", asked).detail("governed", false).success();
      return r;
    }
    // Governed: the console's workflow decides, asked on the user's behalf. Recorded here first, so
    // a second click, a retry or one request too many is refused before the console has it (GRP-04).
    GovernanceClient.Lookup found = governance.lookup(system, d.group().dn());
    if (found.id() == null || !found.requestable()) throw ApiException.forbidden("This group doesn't take requests");
    AccessRequests.Request reserved;
    try {
      reserved = requests.add(def.id(), d.group().dn(), d.group().name(), user.key(), user.dn(), displayName(user),
          memberValue(user, member), why, asked, MAX_PENDING_PER_USER, "", AccessRequests.SUBMITTING);
    } catch (ApiException e) {
      // The user's own request for this group, whose submission got no answer: sent again as that
      // request, under its key, not as a new one (P2-GRP-09). One just recorded is a second click.
      AccessRequests.Request kept = e.status() == HttpStatus.CONFLICT ? unanswered(user.key(), def.id(), d.group().dn(), Instant.now()) : null;
      if (kept == null) throw e;
      reserved = kept;
    }
    GovernanceClient.Remote remote;
    try {
      remote = governance.submit(user.username(), found.id(), reasonFor(reserved), reserved.until(), reserved.id());
    } catch (ApiException e) {
      if (e.status() != HttpStatus.BAD_GATEWAY) {
        // Refused: it never was a request.
        requests.discard(reserved.id());
        throw e;
      }
      // No answer, or none the portal can use: the console may have the request all the same.
      // Forgetting it here, as before, made the user's next try a second request under a new key,
      // and left the first unknown to the portal. It stays, and is sent again under its key.
      event.detail("request", reserved.id()).detail("reason", reserved.reason()).detail("until", reserved.until()).detail("governed", true)
          .failed("No answer from the governance console; kept, to be sent again");
      throw new ApiException(HttpStatus.BAD_GATEWAY, KEPT);
    } catch (RuntimeException e) {
      requests.discard(reserved.id());
      throw e;
    }
    AccessRequests.Request r = requests.attach(reserved.id(), remote.id(), remote.state());
    if (r == null) r = reserved;
    event.detail("request", r.id()).detail("reason", r.reason()).detail("until", r.until()).detail("governed", true)
        .detail("governanceRequest", remote.id()).success();
    return r;
  }

  /** The reason a governed request goes to the console with: the requester's, or a fixed one (the console wants one). */
  private static String reasonFor(AccessRequests.Request r) {
    return r.reason() != null ? r.reason() : "Asked in the Directory Services Portal to join " + r.groupName();
  }

  /**
   * The requester's open request for the group that is recorded but not confirmed by the console,
   * and old enough for its submission to have ended; null when there is none.
   */
  private AccessRequests.Request unanswered(String requester, String definitionId, String groupDn, Instant now) {
    Instant before = now.minus(resendAfter);
    return requests.pendingOf(requester).stream()
        .filter(r -> r.submitting() && r.definitionId().equals(definitionId) && Dns.equal(r.groupDn(), groupDn))
        .filter(r -> !Instant.parse(r.createdAt()).isAfter(before)).findFirst().orElse(null);
  }

  /** For tests: how long after a request was recorded its submission may be sent again. */
  public void resendAfter(Duration d) {
    resendAfter = d;
  }

  /** As after a restart: what the job remembers between its runs is forgotten (for tests). */
  public void forgetRefreshState() {
    notFound.clear();
  }

  /**
   * Sends a request that is recorded but not confirmed by the console again, under the same key
   * (P2-GRP-09): TRUE when the console now has it, FALSE when it refused it (the request is closed
   * with the refusal as its note), null when there was no answer again.
   */
  private Boolean sendAgain(AccessRequests.Request r) {
    DirectoryDefinition def = store.snapshot().definitions.stream().filter(d -> d.id().equals(r.definitionId())).findFirst().orElse(null);
    String system = def == null ? null : governedSystem(def);
    if (system == null) return null;
    try {
      GovernanceClient.Lookup found = governance.lookup(system, r.groupDn());
      if (found.id() == null || !found.requestable()) throw ApiException.forbidden("This group doesn't take requests");
      // The requester's key is their login, after the directory's id where there are several (SessionUser.key).
      String dir = entries.directoryId(def);
      String login = dir != null && r.requester().startsWith(dir + ":") ? r.requester().substring(dir.length() + 1) : r.requester();
      GovernanceClient.Remote remote = governance.submit(login, found.id(), reasonFor(r), r.until(), r.id());
      if (requests.attach(r.id(), remote.id(), remote.state()) != null) {
        audit.event("group.access-requested").system().definition(def.id()).directory(dir).target("group", r.groupDn(), r.groupName())
            .detail("request", r.id()).detail("requester", r.requesterDn() != null ? r.requesterDn() : r.requester())
            .detail("reason", r.reason()).detail("until", r.until()).detail("governed", true).detail("governanceRequest", remote.id())
            .detail("sentAgain", true).success();
      }
      return Boolean.TRUE;
    } catch (ApiException e) {
      if (e.status() == HttpStatus.BAD_GATEWAY) return null;
      try {
        requests.closeByPortal(r.id(), AccessRequests.CANCELLED, e.getMessage() + ".");
      } catch (ApiException decided) {
        // Recorded or closed meanwhile.
      }
      return Boolean.FALSE;
    } catch (RuntimeException e) {
      log.warn("Could not send group access request {} to the governance console again: {}", r.id(), LogSafe.of(e.getMessage()));
      return null;
    }
  }

  /**
   * Adds the user to an open group at once (it must take requests and match the directory's
   * open-group filter), for the directory's longest membership when it has one. A request the user
   * made before the group was opened is withdrawn.
   */
  public Memberships.Change join(SessionUser user, String definitionId, String dn) {
    DirectoryDefinition def = definition(user, definitionId);
    GroupDetail d = detail(user, def.id(), dn);
    if (d.group().member()) throw new ApiException(HttpStatus.CONFLICT, "You are already a member of this group");
    if (!d.group().open()) throw ApiException.forbidden("This group can't be joined without its owners' approval");
    Memberships.Change change = changeWithEndDate(user, def, d.group().dn(), d.group().name(), List.of(memberValue(user, memberField(def))),
        List.of(), granted(def, null, today()), VIA_JOIN);
    if (d.group().pendingRequestId() != null) {
      try {
        cancel(user, d.group().pendingRequestId());
      } catch (ApiException e) {
        // Decided meanwhile: nothing left to withdraw.
      }
    }
    return change;
  }

  /** Withdraws the user's own open request. */
  public AccessRequests.Request cancel(SessionUser user, String id) {
    AccessRequests.Request r = requests.find(id);
    if (r == null || !r.requester().equals(user.key())) throw ApiException.notFound("Request not found");
    if (r.submitting()) throw new ApiException(HttpStatus.CONFLICT, "This request is still being sent to the governance portal; try again in a minute");
    if (r.governed()) {
      throw new ApiException(HttpStatus.CONFLICT, "This request is handled in the governance portal; cancel it there: "
          + governance.properties().requestLink(r.governanceId()));
    }
    AccessRequests.Request closed = requests.close(id, AccessRequests.CANCELLED, user.key(), displayName(user), null);
    audit.event("group.access-cancelled").by(user).definition(r.definitionId()).target("group", r.groupDn(), r.groupName())
        .detail("request", r.id()).success();
    return closed;
  }

  /** Removes the user from a group, when its directory lets members leave. */
  public Memberships.Change leave(SessionUser user, String definitionId, String dn) {
    DirectoryDefinition def = definition(user, definitionId);
    if (!def.groups().allowLeave()) throw ApiException.forbidden("Ask the group's owners to remove you");
    FormField member = memberField(def);
    DirectoryEntry e = entries.readInNamespace(def, dn, List.of(def.titleAttribute()));
    if (!entries.matchesInNamespace(def, e.dn(), memberFilter(user, member))) throw new ApiException(HttpStatus.CONFLICT, "You are not a member of this group");
    return changeWithEndDate(user, def, e.dn(), title(def, e), List.of(), List.of(memberValue(user, member)), null, VIA_LEAVE);
  }

  // ---------------------------------------------------------------------------
  // Reviewing requests
  // ---------------------------------------------------------------------------

  /**
   * Whether the user may decide requests: editors of the definition, and the owners of each group
   * as {@link #managed} tells them (every group of the user counts), each group read once (GRP-09).
   */
  private final class Reviewer {
    final SessionUser user;
    final Map<String, Boolean> editors = new HashMap<>();
    final Map<String, Boolean> owns = new HashMap<>();
    final Map<String, DirectoryDefinition> defs = new LinkedHashMap<>();

    Reviewer(SessionUser user) {
      this.user = user;
      store.snapshot().definitions.stream().filter(DirectoryDefinition::groupAccess).forEach(d -> defs.put(d.id(), d));
    }

    boolean editor(DirectoryDefinition def) {
      return editors.computeIfAbsent(def.id(), k -> canEdit(user, def));
    }

    /**
     * Reads who owns the groups of {@code open} in a few searches, so {@link #canDecide} does not
     * read one group per request (P2-GRP-01). A definition whose groups cannot be read this way is
     * left to {@link #canDecide}, group by group.
     */
    void prepare(List<AccessRequests.Request> open) {
      Map<String, List<String>> groups = new LinkedHashMap<>();
      for (AccessRequests.Request r : open) {
        if (r.governed() || r.requester().equals(user.key())) continue;
        if (!owns.containsKey(r.definitionId() + "|" + normal(r.groupDn()))) groups.computeIfAbsent(r.definitionId(), k -> new ArrayList<>()).add(r.groupDn());
      }
      groups.forEach((id, dns) -> {
        DirectoryDefinition def = defs.get(id);
        if (def == null || !directories.available(def.directory()) || editor(def) || !directories.same(def.directory(), user.directory())) return;
        String attr = def.groups().ownerAttributeOrDefault();
        try {
          Map<String, DirectoryEntry> read = entries.readManyInNamespace(def, dns, List.of(attr));
          for (String dn : dns) {
            DirectoryEntry e = read.get(normal(dn));
            owns.put(def.id() + "|" + normal(dn), e != null && names(e.values(attr), user));
          }
        } catch (ApiException | DirectoryException e) {
          // read one by one below
        }
      });
    }

    boolean canDecide(AccessRequests.Request r) {
      DirectoryDefinition def = defs.get(r.definitionId());
      if (def == null || !directories.available(def.directory())) return false;
      if (editor(def)) return true;
      if (!directories.same(def.directory(), user.directory())) return false;
      return owns.computeIfAbsent(def.id() + "|" + normal(r.groupDn()), k -> {
        String attr = def.groups().ownerAttributeOrDefault();
        try {
          return names(entries.readInNamespace(def, r.groupDn(), List.of(attr)).values(attr), user);
        } catch (ApiException | DirectoryException e) {
          return false;
        }
      });
    }

    String name(String definitionId) {
      DirectoryDefinition def = defs.get(definitionId);
      return def == null ? null : def.name();
    }
  }

  /**
   * Requests: {@code mine} (the user's own), {@code review} (open requests the user may decide,
   * never their own), {@code decided} (approved and rejected ones the user decided; administrators:
   * all of them).
   */
  public List<RequestView> requests(SessionUser user, String scope) {
    Reviewer reviewer = new Reviewer(user);
    List<RequestView> out = new ArrayList<>();
    switch (scope == null ? "mine" : scope) {
      case "mine" -> {
        for (AccessRequests.Request r : mineInStep(user)) out.add(view(r, reviewer.name(r.definitionId()), false));
      }
      case "review" -> {
        // Governed requests are decided in the governance console, not by owners.
        List<AccessRequests.Request> open = requests.pending();
        reviewer.prepare(open);
        for (AccessRequests.Request r : open) {
          if (r.governed() || r.requester().equals(user.key())) continue;
          if (reviewer.canDecide(r)) out.add(new RequestView(r, reviewer.name(r.definitionId()), true));
        }
      }
      case "decided" -> {
        // A governed request is decided in the console, recorded as decided by "governance": never
        // by a local user, even one whose login name is "governance" (GRP-18). Nor is one the
        // portal closed a decision of a user whose login is "system" (P2-GRP-12).
        for (AccessRequests.Request r : requests.decided(user.isAdmin() ? null : user.key())) {
          out.add(view(r, reviewer.name(r.definitionId()), false));
        }
      }
      default -> throw ApiException.badRequest("Unknown scope");
    }
    return out;
  }

  /** Open requests in a group, for those who manage it. */
  public List<RequestView> groupRequests(SessionUser user, String definitionId, String dn) {
    DirectoryDefinition def = definition(user, definitionId);
    DirectoryEntry e = managed(user, def, dn);
    return requests.pendingIn(def.id(), e.dn()).stream()
        .map(r -> view(r, def.name(), !r.requester().equals(user.key()))).toList();
  }

  /**
   * A page of the group's past requests (approved, rejected, withdrawn, expired), the most recently
   * closed first, for those who manage it. As long as the portal keeps them: a year, at most
   * {@value AccessRequests#KEEP_CLOSED}.
   */
  public RequestHistory groupHistory(SessionUser user, String definitionId, String dn, int page) {
    DirectoryDefinition def = definition(user, definitionId);
    DirectoryEntry e = managed(user, def, dn);
    int p = Math.max(1, page);
    AccessRequests.History closed = requests.history(def.id(), e.dn(), (int) Math.min((long) (p - 1) * HISTORY_PAGE, Integer.MAX_VALUE),
        HISTORY_PAGE);
    List<RequestView> items = closed.items().stream().map(r -> view(r, def.name(), false)).toList();
    return new RequestHistory(items, closed.total(), p, HISTORY_PAGE);
  }

  /**
   * The navigation's counter, asked for by every signed-in page once a minute. The user's own open
   * requests are counted without being read, the others' are read as groups with a number, and
   * who owns those groups is read once for everyone and kept {@link #OWNERS_KEPT} (P2-GRP-01:
   * every call loaded every open request and read one group per request from the directory, for
   * each user). Who may decide is as {@link Reviewer#canDecide} says for each request.
   */
  public Summary summary(SessionUser user) {
    int mine = requests.countPendingOf(user.key());
    Map<String, List<AccessRequests.OpenGroup>> byDefinition = new LinkedHashMap<>();
    for (AccessRequests.OpenGroup g : requests.pendingOfOthers(user.key())) {
      byDefinition.computeIfAbsent(g.definitionId(), k -> new ArrayList<>()).add(g);
    }
    if (byDefinition.isEmpty()) return new Summary(0, mine);
    Reviewer reviewer = new Reviewer(user);
    int review = 0;
    for (Map.Entry<String, List<AccessRequests.OpenGroup>> e : byDefinition.entrySet()) {
      DirectoryDefinition def = reviewer.defs.get(e.getKey());
      if (def == null || !directories.available(def.directory())) continue;
      if (reviewer.editor(def)) {
        for (AccessRequests.OpenGroup g : e.getValue()) review += g.count();
        continue;
      }
      if (!directories.same(def.directory(), user.directory())) continue;
      Map<String, List<String>> owners = ownersOfOpen(def, e.getValue());
      for (AccessRequests.OpenGroup g : e.getValue()) {
        List<String> named = owners.get(normal(g.groupDn()));
        if (named != null && names(named, user)) review += g.count();
      }
    }
    return new Summary(review, mine);
  }

  /** How long the owners of the groups with open requests are kept for the navigation's counter. */
  static final Duration OWNERS_KEPT = Duration.ofSeconds(30);
  /** Owner values kept per definition at most; with more they are read for each call. */
  static final int MAX_OWNERS_KEPT = 50_000;

  /** The owner values of a definition's groups with open requests, as read at {@code readAtNanos}. */
  private record KnownOwners(long readAtNanos, DirectoryDefinition def, Map<String, List<String>> byGroup) {}

  private final Map<String, KnownOwners> openOwners = new java.util.concurrent.ConcurrentHashMap<>();

  /** Forgets the owners kept for the navigation's counter (tests change them in the directory). */
  public void forgetOpenOwners() {
    openOwners.clear();
  }

  /**
   * The owner attribute's values of each of {@code groups} (by normalized DN; none for a group
   * that is gone), read {@value LdapDirectory#DN_BATCH} groups a search and kept for
   * {@link #OWNERS_KEPT}: shared by every user's counter, so the directory is asked once per
   * definition in that time and not once per user. A group that is not known yet is read at once.
   * Deciding a request reads the group itself, as before.
   */
  private Map<String, List<String>> ownersOfOpen(DirectoryDefinition def, List<AccessRequests.OpenGroup> groups) {
    String attr = def.groups().ownerAttributeOrDefault();
    long now = System.nanoTime();
    KnownOwners known = openOwners.get(def.id());
    if (known == null || now - known.readAtNanos() > OWNERS_KEPT.toNanos() || !known.def().equals(def)) {
      known = new KnownOwners(now, def, Map.of());
    }
    List<String> missing = new ArrayList<>();
    for (AccessRequests.OpenGroup g : groups) if (!known.byGroup().containsKey(normal(g.groupDn()))) missing.add(g.groupDn());
    if (missing.isEmpty()) return known.byGroup();
    Map<String, DirectoryEntry> read;
    try {
      read = entries.readManyInNamespace(def, missing, List.of(attr));
    } catch (ApiException | DirectoryException e) {
      if (unavailable(e)) return known.byGroup(); // the directory is down: nothing new is counted, and it is asked again next time
      // One group that cannot be read (a referral, an access rule on it) fails the search for all of them: read them one
      // by one, so the others are still counted. The one that fails counts for nobody until the kept owners are read again.
      read = new HashMap<>();
      for (String dn : missing) {
        try {
          read.put(normal(dn), entries.readInNamespace(def, dn, List.of(attr)));
        } catch (ApiException | DirectoryException one) {
          if (unavailable(one)) return known.byGroup();
        }
      }
    }
    Map<String, List<String>> next = new HashMap<>(known.byGroup());
    for (String dn : missing) {
      DirectoryEntry e = read.get(normal(dn));
      next.put(normal(dn), e == null ? List.of() : List.copyOf(e.values(attr)));
    }
    long values = 0;
    for (List<String> v : next.values()) values += v.size();
    if (values <= MAX_OWNERS_KEPT) openOwners.put(def.id(), new KnownOwners(known.readAtNanos(), def, next));
    else openOwners.remove(def.id());
    return next;
  }

  private static boolean unavailable(RuntimeException e) {
    return e instanceof DirectoryException d && d.code() == DirectoryException.Code.UNAVAILABLE;
  }

  /**
   * Approves (adding the requester to the group) or rejects an open request. Only the group's
   * owners and those who may edit its definition decide, and never on their own request. The
   * request stays open when the group can't be changed (e.g. the directory refused it).
   */
  public AccessRequests.Request decide(SessionUser user, String id, boolean approve, String note) {
    return decide(user, id, approve, note, null);
  }

  /**
   * As above. An approval may shorten the access: {@code until} (a day) is no later than the day
   * asked for. Without it the membership ends when the requester asked, else after the directory's
   * longest membership, else never.
   */
  public AccessRequests.Request decide(SessionUser user, String id, boolean approve, String note, String until) {
    return decide(user, id, approve, note, until, new Reviewer(user));
  }

  /** As above, with the reviewer's rights worked out once for several decisions ({@link #decideAll}). */
  private AccessRequests.Request decide(SessionUser user, String id, boolean approve, String note, String until, Reviewer reviewer) {
    AccessRequests.Request r = requests.find(id);
    if (r == null || (!r.requester().equals(user.key()) && !reviewer.canDecide(r))) throw ApiException.notFound("Request not found");
    if (r.requester().equals(user.key())) throw ApiException.forbidden("You can't decide your own request");
    if (!r.pending()) throw new ApiException(HttpStatus.CONFLICT, "This request was already " + r.status());
    if (r.governed() || governedSystem(managedDefinition(user, r.definitionId())) != null) {
      String link = r.governed() ? governance.properties().requestLink(r.governanceId()) : governance.properties().requestLink("");
      throw new ApiException(HttpStatus.CONFLICT, "Requests for this group are decided in the governance portal: " + link);
    }
    String given = plainText("note", note);
    String why = given == null || given.isBlank() ? null : given.trim();
    if (why != null && why.length() > MAX_REASON) throw ApiException.badRequest("The note is too long", Map.of("note", "At most " + MAX_REASON + " characters"));
    DirectoryDefinition def = managedDefinition(user, r.definitionId());
    // Refused before the request is closed: it stays open for an administrator to decide.
    if (approve) requireUnprivileged(user, def, r.groupDn());
    LocalDate ends = approve ? approvedUntil(def, r, until) : null;
    // Added to the group since they asked (by an editor or an owner, with or without an end date):
    // the approval leaves that membership as it is, rather than giving it this request's end date
    // or taking its end date away (GRP-16). When the group can't be read, as before.
    boolean alreadyMember = approve && hasMember(def, r.groupDn(), memberField(def), r.member());
    String granted = ends == null || alreadyMember ? null : ends.toString();
    AuditLog.Draft event = audit.event(approve ? "group.access-approved" : "group.access-rejected").by(user).definition(def.id())
        .directory(entries.directoryId(def)).target("group", r.groupDn(), r.groupName()).detail("request", r.id())
        .detail("requester", r.requesterDn() != null ? r.requesterDn() : r.requester()).detail("note", why).detail("until", granted);
    if (alreadyMember) event.detail("alreadyMember", true);
    // Closed first (409 when it was cancelled or decided meanwhile), so the group is changed only for
    // a request this decision closed; reopened when the directory refuses the change.
    AccessRequests.Request closed = requests.close(id, approve ? AccessRequests.APPROVED : AccessRequests.REJECTED, user.key(), displayName(user), why,
        granted);
    if (approve && !alreadyMember) {
      try {
        changeWithEndDate(user, def, r.groupDn(), r.groupName(), List.of(r.member()), List.of(), ends, VIA_REQUEST);
      } catch (RuntimeException e) {
        requests.reopen(closed);
        if (notFound(e) && groupGone(def, r.groupDn())) {
          // Reopened, it would wait for a group that no longer exists (GRP-25): closed, and said so.
          closeRequestsOf(def, r.groupDn(), r.groupName(), user, GROUP_GONE, VIA_REQUEST);
          throw new ApiException(HttpStatus.CONFLICT, "The group no longer exists, so this request was closed");
        }
        throw e;
      }
    }
    event.success();
    return closed;
  }

  private static boolean notFound(RuntimeException e) {
    return (e instanceof ApiException a && a.status() == HttpStatus.NOT_FOUND)
        || (e instanceof DirectoryException d && d.code() == DirectoryException.Code.NO_SUCH_OBJECT);
  }

  /** The directory has no entry {@code dn} (any more); false when that can't be told. */
  private boolean groupGone(DirectoryDefinition def, String dn) {
    try {
      return directories.forDefinition(def).ldap().get(dn, List.of("1.1")) == null;
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * Approves or rejects several requests with one note. Each is decided on its own, exactly as
   * {@link #decide} would (the same rights, never the user's own request, the same audit events):
   * one that can't be decided doesn't stop the others, and is answered with its reason.
   */
  public List<DecisionOutcome> decideAll(SessionUser user, List<String> ids, boolean approve, String note) {
    List<DecisionOutcome> out = new ArrayList<>();
    // One reviewer for them all: each decision read the group's owners again, for up to 50 requests (GRP-22).
    Reviewer reviewer = new Reviewer(user);
    for (String id : distinct(ids)) {
      try {
        out.add(new DecisionOutcome(id, true, decide(user, id, approve, note, null, reviewer).status(), null, null));
      } catch (ApiException e) {
        out.add(new DecisionOutcome(id, false, null, e.getMessage(), e.status().value()));
      } catch (RuntimeException e) {
        log.warn("Could not decide group access request {}: {}", LogSafe.of(id), LogSafe.of(e.getMessage()));
        out.add(new DecisionOutcome(id, false, null, e instanceof DirectoryException ? e.getMessage() : "The request could not be decided", 500));
      }
    }
    return out;
  }

  /** The end date an approval today gives the request's membership (null: none); see {@link #decide}. */
  private static LocalDate approvedUntil(DirectoryDefinition def, AccessRequests.Request r, String until) {
    LocalDate today = today();
    LocalDate asked = r.until() == null ? null : LocalDate.parse(r.until());
    LocalDate chosen = endDate(def, until, today);
    if (chosen != null && asked != null && chosen.isAfter(asked)) {
      throw ApiException.badRequest("The access asked for can be shortened, not extended", Map.of("until", "No later than " + asked + ", the day asked for"));
    }
    LocalDate ends = granted(def, chosen != null ? chosen : asked, today);
    // Asked for before the directory's limit was lowered: the limit holds.
    if (ends != null && ends.isAfter(latest(def, today))) ends = latest(def, today);
    if (ends != null && ends.isBefore(today)) {
      throw new ApiException(HttpStatus.CONFLICT, "Access was asked for until " + ends + ", which has passed: reject the request");
    }
    return ends;
  }

  /**
   * Removes the members whose end date has passed, as of {@code now} (days are UTC): each is the
   * usual {@code entry.update} (by the system, {@code details.via} {@value #VIA_EXPIRED}, with the
   * membership webhook) and a {@code group.membership-expired} event; returns how many were
   * removed. A record whose member is no longer in the group (removed elsewhere) is dropped, and so
   * are the records of a group the directory no longer has, or of a definition that is gone (each
   * dropped end date audited). A group the directory still has but the definition no longer shows
   * (its filter or base changed) keeps its end dates. A member that can't be removed (the directory
   * refuses, the group would be left empty) is recorded as a failure and tried again a day later;
   * one group or record that fails doesn't stop the others (GRP-06, GRP-23).
   */
  public int expireMemberships(Instant now) {
    LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
    Map<String, DirectoryDefinition> defs = new HashMap<>();
    store.snapshot().definitions.forEach(d -> defs.put(d.id(), d));
    Map<String, List<MembershipExpiries.Expiry>> byGroup = new LinkedHashMap<>();
    for (MembershipExpiries.Expiry x : expiries.all()) byGroup.computeIfAbsent(x.definitionId() + "|" + normal(x.groupDn()), k -> new ArrayList<>()).add(x);
    int removed = 0;
    for (List<MembershipExpiries.Expiry> records : byGroup.values()) {
      MembershipExpiries.Expiry first = records.get(0);
      try {
        removed += expireMemberships(defs.get(first.definitionId()), records, today, now);
      } catch (RuntimeException e) {
        log.warn("Could not end the time-limited memberships of {}: {}", LogSafe.of(first.groupDn()), LogSafe.of(e.toString()));
      }
    }
    return removed;
  }

  /** {@link #expireMemberships(Instant)} for one group's records. */
  private int expireMemberships(DirectoryDefinition def, List<MembershipExpiries.Expiry> records, LocalDate today, Instant now) {
    MembershipExpiries.Expiry first = records.get(0);
    if (def == null || def.groups() == null) {
      for (MembershipExpiries.Expiry x : records) drop(def, x, def == null ? "directory deleted" : "group access turned off");
      return 0;
    }
    if (!directories.available(def.directory())) return 0;
    FormField field;
    try {
      field = memberField(def);
    } catch (RuntimeException e) {
      log.warn("Can't end memberships in {}: its form has no member field ({}); the end dates are kept", def.name(), LogSafe.of(e.getMessage()));
      return 0;
    }
    Set<String> present;
    try {
      DirectoryEntry e = directories.forDefinition(def).ldap().withAllValues(entries.readInNamespace(def, first.groupDn(), List.of(field.attribute())),
          field.attribute());
      String key = field.attribute().toLowerCase(Locale.ROOT);
      // Null: the directory returned the members in part, so who is absent isn't known.
      present = e.attributes().keySet().stream().anyMatch(k -> k.startsWith(key + ";range=")) ? null
          : new TreeSet<>(e.values(field.attribute()).stream().map(GroupService::normal).toList());
    } catch (ApiException e) {
      if (e.status() != HttpStatus.NOT_FOUND) return 0;
      // Not in the definition: dropped only when the directory has no such entry any more.
      DirectoryEntry raw = directories.forDefinition(def).ldap().get(first.groupDn(), List.of("1.1"));
      if (raw == null) {
        for (MembershipExpiries.Expiry x : records) drop(def, x, "group deleted");
      } else {
        log.warn("{} has end dates for {} members but is outside {} (its filter or base may have changed); they are kept until it is back",
            LogSafe.of(first.groupDn()), records.size(), def.name());
      }
      return 0;
    } catch (RuntimeException e) {
      log.warn("Could not read {} to end its time-limited memberships: {}", LogSafe.of(first.groupDn()), LogSafe.of(e.getMessage()));
      return 0;
    }
    // The stable ids of members recorded without one (before ids were kept, or while the directory didn't give them).
    if (Memberships.dnValued(field)) {
      Map<String, Long> shared = new HashMap<>();
      for (MembershipExpiries.Expiry x : records) if (x.memberId() != null) shared.merge(x.memberId(), 1L, Long::sum);
      List<MembershipExpiries.Expiry> unidentified = records.stream()
          .filter(x -> x.memberId() == null || (x.memberId().startsWith(PORTAL_ID) && shared.get(x.memberId()) == 1))
          .filter(x -> present == null || present.contains(normal(x.member()))).toList();
      if (!unidentified.isEmpty()) {
        Map<String, String> ids = stableIds(def, unidentified.stream().map(MembershipExpiries.Expiry::member).toList());
        Map<MembershipExpiries.Expiry, String> found = new LinkedHashMap<>();
        for (MembershipExpiries.Expiry x : unidentified) {
          String id = ids.get(normal(x.member()));
          if (id != null) found.put(x, id);
        }
        try {
          expiries.identify(found);
        } catch (RuntimeException e) {
          log.debug("Could not keep the stable ids of the members of {}: {}", LogSafe.of(first.groupDn()), LogSafe.of(String.valueOf(e.getMessage())));
        }
      }
    }
    int removed = 0;
    for (MembershipExpiries.Expiry recorded : records) {
      try {
        boolean due = recorded.untilDate().isBefore(today);
        boolean absent = present != null && !present.contains(normal(recorded.member()));
        // A record just written waits for its membership (it is recorded first).
        if (absent && !due && recorded.grantedAt() != null && !Instant.parse(recorded.grantedAt()).isBefore(now.minus(EXPIRY_GRACE))) continue;
        if (!absent && (!due || triedLately(recorded, now))) continue;
        // One replica at a time acts on a record, and reads it again first (P2-GRP-18). The job's
        // lock is freed after half an hour, so a run that takes longer is joined by the next
        // replica's: both then removed the member (the directory accepts removing a value that has
        // just gone), and the end of one membership was audited and sent to webhooks twice.
        Expired[] outcome = {Expired.KEPT};
        if (!expiries.exclusively(recorded, () -> outcome[0] = act(def, field, recorded, absent, present, records, due, now))) continue;
        if (outcome[0] == Expired.REMOVED) removed++;
        // The directory or the audit store did not answer: the group's other members would each wait
        // for the same time-out. They are all tried again at the next run (P2-GRP-08).
        if (outcome[0] == Expired.LATER) break;
      } catch (CannotTell e) {
        log.warn("Kept the end date of {} in {} as it is, to look again at the next run: the group no longer holds that member, and {}",
            LogSafe.of(recorded.member()), LogSafe.of(recorded.groupDn()), LogSafe.of(e.getMessage()));
      } catch (RuntimeException e) {
        log.warn("Could not act on the end date of {} in {}: {}", LogSafe.of(recorded.member()), LogSafe.of(recorded.groupDn()), LogSafe.of(e.toString()));
      }
    }
    return removed;
  }

  private static boolean triedLately(MembershipExpiries.Expiry x, Instant now) {
    return x.lastAttempt() != null && Instant.parse(x.lastAttempt()).isAfter(now.minus(EXPIRY_RETRY));
  }

  /** What {@link #expireMemberships} does with one record that needs something done, as the only replica acting on it. */
  private Expired act(DirectoryDefinition def, FormField field, MembershipExpiries.Expiry recorded, boolean absent, Set<String> present,
      List<MembershipExpiries.Expiry> records, boolean due, Instant now) {
    MembershipExpiries.Expiry x = recorded;
    if (absent) {
      // Another replica acted on it since this run read the records: nothing is left to do here.
      MembershipExpiries.Expiry current = expiries.find(x.definitionId(), x.groupDn(), x.member());
      if (current == null || !current.until().equals(x.until())) return Expired.KEPT;
      // Renamed or moved outside the portal: the end date follows; removed elsewhere: dropped, audited (P2-GRP-05).
      x = followMember(def, x, present, records);
      if (x == null) return Expired.KEPT;
    }
    if (!due || triedLately(x, now)) return Expired.KEPT;
    return expire(def, field, x, now);
  }

  /**
   * Keeps end dates (and open requests, see {@link #followRequests}) in step with changes made
   * elsewhere in the portal: the entry editor, the bulk
   * tool, the integration API, imports (GRP-07). A member removed loses their end date, so if they
   * are added again they don't inherit it; a group renamed or deleted takes its members' end dates
   * along; a member renamed keeps theirs under the new DN too (whether the directory rewrites the
   * groups' references to them or not, the daily run drops whichever the group doesn't hold).
   * Done once the change's audit event is stored, and never fails the change.
   */
  @EventListener
  public void onEntryChanged(EntryChanged change) {
    // A change made through the portal may be to a group's owners: the counter reads them again.
    openOwners.remove(change.definitionId());
    Runnable follow = () -> {
      try {
        followEndDates(change);
      } catch (RuntimeException e) {
        log.warn("Could not update the end dates of memberships after the change of {}: {}", LogSafe.of(change.dn()), LogSafe.of(e.toString()));
      }
      try {
        followRequests(change);
      } catch (RuntimeException e) {
        log.warn("Could not update the open requests for {} after its change: {}", LogSafe.of(change.dn()), LogSafe.of(e.toString()));
      }
    };
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      // With the shared database, inside the audit event's transaction: after it, either way (the
      // directory has the change whatever becomes of the transaction). Its connection is still
      // bound then, so what is written must leave it: each write commits on its own, as it would
      // outside any transaction (Spring's advice for work done after completion).
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCompletion(int status) {
          try {
            if (outside != null) outside.executeWithoutResult(s -> follow.run());
            else follow.run();
          } catch (RuntimeException e) {
            log.warn("Could not follow the change of {}: {}", LogSafe.of(change.dn()), LogSafe.of(e.toString()));
          }
        }
      });
    } else {
      follow.run();
    }
  }

  /**
   * A group deleted elsewhere in the portal (the entry editor, the bulk tool, the integration API)
   * has its open requests closed, so they don't wait for good; one renamed keeps them, under its
   * new DN (GRP-25). Every group definition of the directory counts, not only the changed one's.
   */
  void followRequests(EntryChanged c) {
    boolean deleted = EntryChanged.DELETE.equals(c.operation());
    boolean renamed = c.previousDn() != null && !c.previousDn().isBlank() && !Dns.equal(c.previousDn(), c.dn());
    if (!deleted && !renamed) return;
    if (renamed) {
      rebaseRequests(c);
      return;
    }
    List<AccessRequests.Request> open = requests.pendingInGroup(c.dn());
    if (open.isEmpty()) return;
    Set<String> defIds = new java.util.HashSet<>(open.stream().map(AccessRequests.Request::definitionId).toList());
    for (DirectoryDefinition def : store.snapshot().definitions) {
      if (!defIds.contains(def.id()) || def.groups() == null) continue;
      if (!def.id().equals(c.definitionId()) && !Objects.equals(entries.directoryId(def), c.directory())) continue;
      if (!deleting.contains(def.id() + "|" + normal(c.dn()))) closeRequestsOf(def, c.dn(), c.name(), null, GROUP_DELETED, VIA_GROUP_CHANGE);
    }
  }

  /**
   * An entry was renamed or moved in the portal: the open requests for the groups at or below it
   * move to their new DNs, and those of the people at or below it will add them under theirs
   * (P2-GRP-05; before, only the requests for a renamed group itself moved, so one for a group in
   * a renamed organizational unit waited for a group that was "gone", and approving one of a
   * renamed person tried to add the DN they no longer have).
   */
  private void rebaseRequests(EntryChanged c) {
    Map<String, DirectoryDefinition> defs = new HashMap<>();
    for (DirectoryDefinition d : store.snapshot().definitions) {
      if (d.groups() != null && (d.id().equals(c.definitionId()) || Objects.equals(entries.directoryId(d), c.directory()))) defs.put(d.id(), d);
    }
    if (defs.isEmpty()) return;
    // Each group once, by the DN its requests carry.
    Map<String, AccessRequests.Request> groups = new LinkedHashMap<>();
    for (AccessRequests.Request r : requests.pending()) {
      if (!defs.containsKey(r.definitionId())) continue;
      String member = r.member() != null && Dns.isValid(r.member()) ? Dns.rebase(r.member(), c.previousDn(), c.dn()) : null;
      String requesterDn = r.requesterDn() != null ? Dns.rebase(r.requesterDn(), c.previousDn(), c.dn()) : null;
      if (member != null || requesterDn != null) {
        requests.renamed(r.id(), member != null ? member : r.member(), requesterDn != null ? requesterDn : r.requesterDn());
      }
      if (Dns.rebase(r.groupDn(), c.previousDn(), c.dn()) != null) groups.putIfAbsent(r.definitionId() + "\n" + normal(r.groupDn()), r);
    }
    for (AccessRequests.Request r : groups.values()) {
      String to = Dns.rebase(r.groupDn(), c.previousDn(), c.dn());
      int moved = requests.regroup(r.definitionId(), r.groupDn(), to, Dns.equal(r.groupDn(), c.previousDn()) ? c.name() : r.groupName());
      if (moved > 0) log.info("Moved {} open request(s) for {} to its new name {}", moved, LogSafe.of(r.groupDn()), LogSafe.of(to));
    }
  }

  void followEndDates(EntryChanged c) {
    boolean renamed = c.previousDn() != null && !c.previousDn().isBlank() && !Dns.equal(c.previousDn(), c.dn());
    if (renamed) rebaseEndDates(c);
    DirectoryDefinition def = store.snapshot().definitions.stream().filter(d -> d.id().equals(c.definitionId())).findFirst().orElse(null);
    if (def == null || def.groups() == null) return;
    if (EntryChanged.DELETE.equals(c.operation())) {
      expiries.clear(def.id(), c.dn(), expiries.ofGroup(def.id(), c.dn()).stream().map(MembershipExpiries.Expiry::member).toList());
      return;
    }
    String attribute;
    try {
      attribute = memberField(def).attribute();
    } catch (RuntimeException e) {
      return;
    }
    for (AuditEvent.Change ch : c.changes()) {
      if (!ch.attribute().equalsIgnoreCase(attribute)) continue;
      // A group may just have been put into, or taken out of, another one: what was kept about nesting is asked again.
      nested.clear();
      // As the editor records it (the lists before and after) or a bulk change (removed, added).
      Set<String> after = new TreeSet<>(ch.after().stream().map(GroupService::normal).toList());
      List<String> gone = ch.before().stream().filter(v -> !after.contains(normal(v))).toList();
      forgetEndDates(def.id(), c.dn(), gone);
    }
  }

  /**
   * An entry was renamed or moved in the portal: the end dates of the groups and of the members at
   * or below it follow (P2-GRP-05; before, only the entry itself, and a group only through the
   * definition it was renamed in). A group's records move to its new DN. A member's are kept under
   * both DNs, as one grant ({@link #sameGrant}): whether the directory rewrites the groups'
   * references to them or not, the hourly run lets go of the one the group doesn't hold.
   */
  private void rebaseEndDates(EntryChanged c) {
    Map<String, DirectoryDefinition> defs = new HashMap<>();
    for (DirectoryDefinition d : store.snapshot().definitions) {
      if (d.id().equals(c.definitionId()) || Objects.equals(entries.directoryId(d), c.directory())) defs.put(d.id(), d);
    }
    // Most renames are of a person or a group, with nothing below: their records are found by key. Only an entry with
    // entries below it (an organizational unit) takes a pass over every record.
    List<MembershipExpiries.Expiry> candidates;
    if (mayHaveEntriesBelow(c)) {
      candidates = expiries.all();
    } else {
      candidates = new ArrayList<>(expiries.ofMemberAnywhere(c.previousDn()));
      for (DirectoryDefinition d : defs.values()) if (d.groups() != null) candidates.addAll(expiries.ofGroup(d.id(), c.previousDn()));
    }
    List<MembershipExpiries.Expiry> add = new ArrayList<>();
    List<MembershipExpiries.Expiry> gone = new ArrayList<>();
    // The two records of a renamed member, where no id says yet that they are one grant: [the old one, the new one].
    List<MembershipExpiries.Expiry[]> pairs = new ArrayList<>();
    for (MembershipExpiries.Expiry x : candidates) {
      if (!defs.containsKey(x.definitionId())) continue;
      String group = Dns.rebase(x.groupDn(), c.previousDn(), c.dn());
      String member = Dns.isValid(x.member()) ? Dns.rebase(x.member(), c.previousDn(), c.dn()) : null;
      if (group == null && member == null) continue;
      MembershipExpiries.Expiry here = group == null ? x
          : x.withGroup(group, Dns.equal(x.groupDn(), c.previousDn()) && c.name() != null ? c.name() : x.groupName());
      if (group != null) gone.add(x);
      if (member == null) {
        add.add(here);
      } else if (x.memberId() != null) {
        if (group != null) add.add(here);
        add.add(here.withMember(member));
      } else {
        pairs.add(new MembershipExpiries.Expiry[] {here, here.withMember(member)});
      }
    }
    if (!pairs.isEmpty()) {
      // The member's stable id under the new DN, or one of the portal's own where the directory gives none.
      Map<String, Map<String, String>> ids = new HashMap<>();
      for (MembershipExpiries.Expiry[] pair : pairs) {
        Map<String, String> known = ids.computeIfAbsent(pair[1].definitionId(), id -> stableIds(defs.get(id),
            pairs.stream().filter(q -> q[1].definitionId().equals(id)).map(q -> q[1].member()).toList()));
        String id = known.get(normal(pair[1].member()));
        if (id == null) id = PORTAL_ID + java.util.UUID.randomUUID();
        add.add(pair[0].withMemberId(id));
        add.add(pair[1].withMemberId(id));
      }
    }
    if (add.isEmpty()) return;
    expiries.set(add);
    for (MembershipExpiries.Expiry x : gone) expiries.clear(x.definitionId(), x.groupDn(), x.member());
    log.info("{} was renamed to {}: the end dates of {} time-limited membership(s) at or below it follow", LogSafe.of(c.previousDn()),
        LogSafe.of(c.dn()), add.size());
  }

  /** Whether the renamed entry has entries below it; true when the directory can't say. */
  private boolean mayHaveEntriesBelow(EntryChanged c) {
    try {
      return !directories.require(c.directory()).ldap().search(c.dn(), SearchScope.ONE, Filter.createPresenceFilter("objectClass"), 1, List.of("1.1"))
          .entries().isEmpty();
    } catch (RuntimeException e) {
      return true;
    }
  }

  /** Forgets an end date whose group or directory is gone, recording it ({@code group.membership-end-date}, by the system). */
  private void drop(DirectoryDefinition def, MembershipExpiries.Expiry x, String why) {
    if (!expiries.remove(x)) return;
    try {
      audit.event("group.membership-end-date").system().definition(x.definitionId()).directory(def == null ? null : entries.directoryId(def))
          .target("group", x.groupDn(), x.groupName()).detail("member", x.member()).detail("why", why)
          .changes(List.of(new AuditEvent.Change("until", List.of(x.until()), List.of()))).success();
    } catch (RuntimeException e) {
      log.warn("Dropped the end date {} of {} in {} ({}), but could not audit it: {}", x.until(), LogSafe.of(x.member()), LogSafe.of(x.groupDn()),
          why, LogSafe.of(e.getMessage()));
    }
  }

  /** Removes one member whose end date has passed; false when they were not removed. */
  /** What became of one due membership: {@code LATER} when the try said nothing about the membership itself. */
  private enum Expired { REMOVED, KEPT, LATER }

  /**
   * Whether a failed removal says nothing about the membership: the directory was not reached or
   * did not answer, or the audit store or the database was not available. Such a failure is not
   * held against the record ({@link #EXPIRY_RETRY} is for removals the directory refuses, which
   * would be refused again an hour later): the next run tries it again (P2-GRP-08).
   */
  static boolean passing(RuntimeException e) {
    if (e instanceof DirectoryException d) return d.code() == DirectoryException.Code.UNAVAILABLE;
    return e instanceof com.winllc.dsp.audit.AuditUnavailableException || e instanceof org.springframework.dao.DataAccessException;
  }

  private Expired expire(DirectoryDefinition def, FormField field, MembershipExpiries.Expiry x, Instant now) {
    // Changed meanwhile (an owner extended it): not this record's to act on any more.
    MembershipExpiries.Expiry current = expiries.find(x.definitionId(), x.groupDn(), x.member());
    if (current == null || !current.until().equals(x.until())) return Expired.KEPT;
    AuditLog.Draft event = audit.event("group.membership-expired").system().definition(def.id()).directory(entries.directoryId(def))
        .target("group", x.groupDn(), x.groupName()).detail("member", x.member()).detail("until", x.until());
    try {
      Memberships.Change change = memberships.change(null, def, x.groupDn(), field.attribute(), List.of(), List.of(x.member()), VIA_EXPIRED);
      expiries.remove(x);
      if (change.removed().isEmpty() && !change.partial()) return Expired.KEPT;
      event.success();
      return Expired.REMOVED;
    } catch (RuntimeException e) {
      boolean later = passing(e);
      if (!later) expiries.attempted(x, now);
      log.warn("Could not remove {} from {} after its end date {}{}: {}", LogSafe.of(x.member()), LogSafe.of(x.groupDn()), x.until(),
          later ? "; it is tried again at the next run" : "", LogSafe.of(e.getMessage()));
      event.failed(e.getMessage());
      return later ? Expired.LATER : Expired.KEPT;
    }
  }

  /**
   * Brings open governed requests in step with the governance console without waiting for their
   * requesters to look (GRP-05); returns how many were closed. A request recorded here but not
   * confirmed by the console (its submission got no answer, or the portal stopped meanwhile) is
   * sent again under the same key (P2-GRP-09); one still not confirmed {@link #SUBMIT_TIMEOUT}
   * after it was made is cancelled, so the requester can ask again. The others' states are read,
   * at most {@link #REFRESH_BATCH} per run, taking turns. One the console answers "not found" for
   * is cancelled only when it answered so in an earlier run of this instance too (P2-GRP-13), and
   * once the console is known to be the right one: it answered another request's state in this
   * run, or knows the group; so neither a wrong console address nor a token that briefly can't
   * read the requests closes them all. A request open longer than GOVERNANCE_REQUEST_OPEN_DAYS
   * is closed: the console may have ended it in a state the portal doesn't know as final. The run
   * stops when the console can't be reached.
   */
  public int refreshRequests(Instant now) {
    int closed = 0;
    List<AccessRequests.Request> governed = requests.pendingGoverned();
    boolean console = governance.properties().enabled();
    for (AccessRequests.Request r : governed) {
      if (!r.submitting()) continue;
      Instant made = Instant.parse(r.createdAt());
      // Just recorded: its submission may still be on its way.
      if (made.isAfter(now.minus(resendAfter))) continue;
      Boolean again = console ? sendAgain(r) : null;
      if (again != null) {
        if (!again) closed++;
        continue;
      }
      if (made.isAfter(now.minus(SUBMIT_TIMEOUT))) continue;
      try {
        requests.closeByPortal(r.id(), AccessRequests.CANCELLED, NOT_SUBMITTED);
        closed++;
        log.warn("Cancelled group access request {} by {}: it was never confirmed by the governance console (if the console has it, it is "
            + "decided there all the same)", r.id(), LogSafe.of(r.requester()));
      } catch (ApiException decided) {
        // Sent and recorded meanwhile.
      }
    }
    List<AccessRequests.Request> sent = new ArrayList<>(governed.stream().filter(r -> !r.submitting()).toList());
    notFound.keySet().retainAll(sent.stream().map(AccessRequests.Request::id).collect(java.util.stream.Collectors.toSet()));
    // Open longer than the console can take to decide: it may have ended in a state the portal
    // does not know as final, and would stay open here for ever (P2-GRP-13).
    int days = governance.properties().getRequestOpenDays();
    if (days > 0) {
      for (java.util.Iterator<AccessRequests.Request> i = sent.iterator(); i.hasNext();) {
        AccessRequests.Request r = i.next();
        if (Instant.parse(r.createdAt()).plus(days, ChronoUnit.DAYS).isAfter(now)) continue;
        i.remove();
        try {
          requests.closeByPortal(r.id(), AccessRequests.CANCELLED, String.format(Locale.ROOT, NO_DECISION, days));
          closed++;
          log.warn("Closed governed group access request {} ({}): open for {} days, last state in the console \"{}\"", r.id(),
              LogSafe.of(r.governanceId()), days, LogSafe.of(r.governanceState()));
        } catch (ApiException decided) {
          // Closed meanwhile.
        }
      }
    }
    if (sent.isEmpty() || !console) return closed;
    int from = Math.floorMod(refreshFrom.getAndAdd(REFRESH_BATCH), sent.size());
    List<AccessRequests.Request> batch = new ArrayList<>();
    for (int i = 0; i < Math.min(REFRESH_BATCH, sent.size()); i++) batch.add(sent.get((from + i) % sent.size()));
    List<AccessRequests.Request> missing = new ArrayList<>();
    boolean answered = false;
    for (AccessRequests.Request r : batch) {
      GovernanceClient.Remote remote;
      try {
        remote = governance.state(r.governanceId());
      } catch (ApiException e) {
        if (e.status() == HttpStatus.NOT_FOUND) {
          missing.add(r);
          continue;
        }
        if (e.status() == HttpStatus.BAD_GATEWAY) {
          log.warn("Could not refresh governed group access requests: {}", LogSafe.of(e.getMessage()));
          break;
        }
        continue;
      }
      answered = true;
      notFound.remove(r.id());
      if (!mirror(r, remote).pending()) closed++;
    }
    int first = 0;
    int gone = 0;
    for (AccessRequests.Request r : missing) {
      // Not on one answer: a token that can't read the requests for a while (rotated with another
      // scope), or a console restored from a backup, answers so for all of them (P2-GRP-13).
      Instant since = notFound.putIfAbsent(r.id(), now);
      if (since == null || !since.isBefore(now)) {
        first++;
        continue;
      }
      if (!answered && !consoleKnowsGroup(r)) {
        log.warn("The governance console answered \"not found\" for request {} ({}); kept open, as the console's address may be wrong",
            LogSafe.of(r.governanceId()), r.id());
        continue;
      }
      try {
        requests.close(r.id(), AccessRequests.CANCELLED, "governance", "Governance", GOVERNANCE_GONE);
        closed++;
        gone++;
      } catch (ApiException decided) {
        // Closed meanwhile.
      }
      notFound.remove(r.id());
    }
    if (first > 0) {
      log.warn("The governance console answered \"not found\" for {} open request(s); they are cancelled at the next run if it still does", first);
    }
    if (gone > 0) log.warn("Cancelled {} group access request(s) the governance console no longer has", gone);
    return closed;
  }

  /** The governance console knows the request's group: it is the console the request was sent to. */
  private boolean consoleKnowsGroup(AccessRequests.Request r) {
    try {
      DirectoryDefinition def = store.snapshot().definitions.stream().filter(d -> d.id().equals(r.definitionId())).findFirst().orElse(null);
      String system = def == null ? null : governedSystem(def);
      return system != null && governance.lookup(system, r.groupDn()).id() != null;
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * Closes the open requests nobody answered within their definition's {@code requestExpiryDays},
   * as of {@code now}, recording {@code group.access-expired} for each; returns how many. A request
   * decided or withdrawn meanwhile is left alone, so each is expired (and recorded) once.
   */
  public int expireRequests(Instant now) {
    Map<String, DirectoryDefinition> defs = new HashMap<>();
    store.snapshot().definitions.stream().filter(DirectoryDefinition::groupAccess).forEach(d -> defs.put(d.id(), d));
    int expired = 0;
    for (AccessRequests.Request r : requests.pending()) {
      // A governed request is decided, and timed out, in the governance console.
      if (r.governed()) continue;
      DirectoryDefinition def = defs.get(r.definitionId());
      int days = def == null ? 0 : def.groups().requestExpiry();
      if (days <= 0 || Instant.parse(r.createdAt()).plus(days, ChronoUnit.DAYS).isAfter(now)) continue;
      try {
        requests.expire(r.id(), now, days);
      } catch (ApiException e) {
        continue;
      }
      audit.event("group.access-expired").system().definition(def.id()).directory(entries.directoryId(def))
          .target("group", r.groupDn(), r.groupName()).detail("request", r.id())
          .detail("requester", r.requesterDn() != null ? r.requesterDn() : r.requester()).detail("afterDays", days).success();
      expired++;
    }
    return expired;
  }

  private static String displayName(SessionUser user) {
    return user.displayName() != null && !user.displayName().isBlank() ? user.displayName() : user.username();
  }
}
