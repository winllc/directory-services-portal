package com.winllc.dsp.service;

import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.model.AccessLevel;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.PermissionGrant;
import com.winllc.dsp.model.SessionUser;
import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.LDAPException;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;

/** Computes a user's effective access to a directory definition. */
public final class PermissionService {
  private PermissionService() {}

  /**
   * Whether a grant applies to the user. The grant's subject lives in the grant's directory, or the
   * definition's ({@code definitionDirectory}) when the grant names none; {@code sameDirectory}
   * compares directory references (aliases such as "default" resolved). A user of another directory
   * never matches, whatever their name or DN.
   */
  public static boolean matches(PermissionGrant grant, SessionUser user, String definitionDirectory, BiPredicate<String, String> sameDirectory) {
    String subjectDirectory = grant.directory() != null ? grant.directory() : definitionDirectory;
    if (!sameDirectory.test(subjectDirectory, user.directory())) return false;
    return matches(grant, user);
  }

  /** Whether the grant's subject is the user or one of their groups, by name and DN alone. */
  public static boolean matches(PermissionGrant grant, SessionUser user) {
    return matches(grant, user, groupKeys(user));
  }

  /** As above, with the user's groups as {@link #groupKeys} gives them. */
  private static boolean matches(PermissionGrant grant, SessionUser user, Set<String> groups) {
    String subject = dnKey(grant.subject());
    if ("user".equals(grant.subjectType())) {
      return grant.subject().equalsIgnoreCase(user.username()) || (subject != null && subject.equals(dnKey(user.dn())));
    }
    return subject != null && groups.contains(subject);
  }

  /*
   * ENT-17: every access check compared each of the user's groups with each grant by parsing both
   * DNs (300 groups and 150 grants: some 90,000 parses for one list of directories). A DN's
   * normalized form is now parsed once and kept (it depends on the string alone, so the cache is
   * shared by every user), and the user's groups are put in a set once per check. Same result as
   * Dns.equal: UnboundID compares DNs by their normalized form; a value that isn't a DN matches nothing.
   */
  static final int MAX_KEYS = 20_000;
  private static final ConcurrentHashMap<String, Optional<String>> KEYS = new ConcurrentHashMap<>();

  /** The DN's normalized form (as {@link DN#equals} compares it); null for null or a value that isn't a DN. */
  static String dnKey(String dn) {
    if (dn == null) return null;
    Optional<String> key = KEYS.get(dn);
    if (key == null) {
      String normalized;
      try {
        normalized = new DN(dn).toNormalizedString();
      } catch (LDAPException e) {
        normalized = null;
      }
      key = Optional.ofNullable(normalized);
      // Bounded: emptied when full (the entries are cheap to compute again), so DNs never seen again don't pile up.
      if (KEYS.size() >= MAX_KEYS) KEYS.clear();
      KEYS.put(dn, key);
    }
    return key.orElse(null);
  }

  /** How many normalized DNs are kept (for tests). */
  static int keptKeys() {
    return KEYS.size();
  }

  /** The normalized DNs of the user's groups. */
  private static Set<String> groupKeys(SessionUser user) {
    List<String> groups = user.groups() == null ? List.of() : user.groups();
    Set<String> keys = new HashSet<>(groups.size() * 2);
    for (String g : groups) {
      String key = dnKey(g);
      if (key != null) keys.add(key);
    }
    return keys;
  }

  /**
   * Administrators get full access; otherwise the highest matching user/group grant, plus read
   * when everyone may read. Read-only (white pages) definitions are always capped at read.
   */
  public static AccessLevel effectiveAccess(SessionUser user, DirectoryDefinition def, List<PermissionGrant> grants) {
    return effectiveAccess(user, def, grants, java.util.Objects::equals);
  }

  /** As above; {@code sameDirectory} compares directory references (see {@link #matches(PermissionGrant, SessionUser, String, BiPredicate)}). */
  public static AccessLevel effectiveAccess(SessionUser user, DirectoryDefinition def, List<PermissionGrant> grants,
      BiPredicate<String, String> sameDirectory) {
    AccessLevel access = AccessLevel.NONE;
    if (user.isAdmin()) {
      access = AccessLevel.WRITE;
    } else {
      if (def.everyoneCanRead()) access = AccessLevel.READ;
      Set<String> groups = null;
      for (PermissionGrant g : grants) {
        if (!g.definitionId().equals(def.id())) continue;
        String subjectDirectory = g.directory() != null ? g.directory() : def.directory();
        if (!sameDirectory.test(subjectDirectory, user.directory())) continue;
        if (groups == null) groups = groupKeys(user);
        if (matches(g, user, groups)) access = AccessLevel.max(access, AccessLevel.parse(g.access()));
      }
    }
    if (def.readOnly() && access == AccessLevel.WRITE) access = AccessLevel.READ;
    return access;
  }
}
