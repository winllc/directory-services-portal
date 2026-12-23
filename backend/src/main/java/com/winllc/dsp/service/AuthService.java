package com.winllc.dsp.service;

import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.SearchScope;
import com.winllc.dsp.audit.AuditEvent;
import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.config.DirectoryProperties;
import com.winllc.dsp.ldap.Directories;
import com.winllc.dsp.ldap.DirectoryException;
import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.model.DirectoryEntry;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.util.LogSafe;
import com.winllc.dsp.web.ApiException;
import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Authenticates users against a directory: finds the user's DN with the service account, verifies
 * the password with a bind, then resolves groups and administrator status. Each directory has its
 * own user search, groups and administrators; a signed-in user is (directory, DN).
 */
@Service
public class AuthService {
  private static final Logger log = LoggerFactory.getLogger(AuthService.class);
  private static final Pattern USERNAME = Pattern.compile("^[\\p{L}\\p{N}._@+-]{1,128}$");

  private final Directories directories;
  private final PortalProperties props;
  private final AuditLog audit;
  private final LoginThrottle throttle;

  public AuthService(Directories directories, PortalProperties props, AuditLog audit, LoginThrottle throttle) {
    this.directories = directories;
    this.props = props;
    this.audit = audit;
    this.throttle = throttle;
  }

  private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile("\\{\\{([A-Za-z0-9_]+)}}");

  /**
   * Substitute placeholders with filter-escaped values and parse. In one pass: a value that itself
   * holds a placeholder ({@code {{dn}}} as a user name) is not expanded again (SEC-12); a
   * placeholder without a value stays as written.
   */
  public static Filter template(String template, Map<String, String> values) {
    String f = PLACEHOLDER.matcher(template).replaceAll(m -> {
      String v = values.get(m.group(1));
      return java.util.regex.Matcher.quoteReplacement(v == null ? m.group() : Filter.encodeValue(v));
    });
    try {
      return Filter.create(f);
    } catch (LDAPException e) {
      throw new IllegalStateException("Invalid filter template: " + template, e);
    }
  }

  public String findUserDn(Directories.Directory dir, String username) {
    DirectoryProperties c = dir.config();
    Filter filter = template(c.getUserFilter(), Map.of("username", username));
    List<DirectoryEntry> found = dir.ldap().search(c.effectiveUserSearchBase(), SearchScope.SUB, filter, 2, List.of("1.1")).entries();
    return found.size() == 1 ? found.get(0).dn() : null;
  }

  /** Password sign-in to the primary directory. */
  public SessionUser login(String username, String password, String clientKey) {
    return login(null, username, password, clientKey);
  }

  /**
   * Audited as {@code auth.login} (method password): a failure names the attempted user as an
   * anonymous actor, and the failure that reaches the limit ({@code LOGIN_MAX_FAILURES} within
   * {@code LOGIN_LOCKOUT_WINDOW}) also records {@code auth.lockout}. Of the attempts refused after
   * that, only the first in the window is recorded. The success is recorded before the session
   * exists, so a sign-in that can't be audited fails.
   *
   * <p>{@code clientKey}: whom the lockout counts against ({@link SignInLimiter#clientKey}).
   */
  public SessionUser login(String directoryId, String username, String password, String clientKey) {
    // The attempted name is recorded as typed (truncated): it is what an investigation searches for.
    String attempted = username.length() > 128 ? username.substring(0, 128) : username;
    AuditLog.Draft event = audit.event("auth.login").target("user", attempted, null).detail("method", "password");
    if (!props.isPasswordLoginEnabled()) {
      event.anonymous(attempted).denied("Password sign-in is disabled");
      throw ApiException.forbidden("Password sign-in is disabled");
    }
    // The directory the user chose on the login page (none: the primary one); an unknown or
    // disabled one is refused before any password is tried.
    Directories.Directory dir = directories.find(directoryId).filter(directories::enabled).orElse(null);
    if (dir == null) {
      event.anonymous(attempted).detail("directory", directoryId).denied("Unknown or disabled directory");
      throw ApiException.badRequest("That directory is not available for sign-in", Map.of("directory", "Not available"));
    }
    event.directory(dir.id());
    // A name no directory user can have is never looked up, and not counted: counting it would
    // keep a failure count for every string a client makes up.
    if (!USERNAME.matcher(username).matches() || password.isEmpty()) {
      event.anonymous(attempted).failed("Unknown user");
      throw new ApiException(HttpStatus.UNAUTHORIZED, "Invalid username or password");
    }
    // Per directory: the same name in two directories is two users.
    String throttleKey = clientKey + "|" + dir.id() + "|" + throttleName(username);
    int maxFailures = Math.max(1, props.getLogin().getMaxFailures());
    // Counted before the password is tried, in one atomic step: concurrent attempts can't all
    // pass the check, so no more than LOGIN_MAX_FAILURES passwords are tried per window. A
    // success clears the count; an attempt the directory couldn't answer is not counted.
    int count = throttle.recordFailure(throttleKey, windowMs());
    if (count > maxFailures) {
      // The first refusal in the window is recorded; the rest add nothing to the trail.
      if (count == maxFailures + 1) event.anonymous(attempted).denied("Too many failed attempts");
      throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "Too many failed login attempts. Try again later.");
    }
    String dn;
    boolean ok;
    DirectoryException refusedBind = null;
    try {
      dn = findUserDn(dir, username);
      try {
        if (dn != null) {
          ok = dir.ldap().authenticate(dn, password);
        } else {
          // An unknown name costs what a wrong password does, a bind on a new connection (SEC-17):
          // otherwise the time of the answer tells which names exist. No entry has this DN.
          dir.ldap().authenticate(decoyDn(dir), password);
          ok = false;
        }
      } catch (DirectoryException e) {
        if (e.code() == DirectoryException.Code.UNAVAILABLE) throw e;
        // The directory answered the bind, with something other than "wrong password": an account
        // it locked or inactivated, an expired password, a policy. For whoever is signing in that
        // is a failed sign-in like any other: counted, audited, and answered in the same words
        // (P2-SEC-04). What the directory said is kept in the audit event, not sent to the caller.
        ok = false;
        refusedBind = e;
      }
    } catch (DirectoryException e) {
      // The directory could not be asked (down, unreachable, or the lookup itself failed): not the
      // caller's doing, so not counted. Its own words name hosts, ports and the LDAP library, and
      // this endpoint answers anyone: they go to the log, the caller gets a fixed sentence.
      throttle.undo(throttleKey);
      log.warn("Sign-in could not ask directory {}: {} ({})", LogSafe.of(dir.id()), LogSafe.of(e.getMessage()), e.code());
      event.anonymous(attempted).failed("The directory could not be asked");
      throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, SIGN_IN_UNAVAILABLE, "directory_unavailable");
    } catch (RuntimeException e) {
      throttle.undo(throttleKey);
      throw e;
    }
    if (!ok) {
      if (refusedBind != null && dn != null) {
        String said = refusedBind.getMessage() == null ? "" : refusedBind.getMessage();
        event.anonymous(attempted).detail("directoryAnswer", said.length() > 300 ? said.substring(0, 300) : said)
            .failed("Bind refused by the directory (" + refusedBind.code() + ")");
      } else {
        event.anonymous(attempted).failed(dn == null ? "Unknown user" : "Wrong password");
      }
      if (count == maxFailures) {
        long minutes = Math.max(1, windowMs() / 60_000);
        audit.event("auth.lockout").anonymous(attempted).target("user", attempted, null).severity(AuditEvent.ALERT)
            .detail("method", "password").detail("failures", count).detail("windowMinutes", minutes)
            .denied("Too many failed sign-in attempts: further attempts from this address are refused for " + minutes + " minutes");
      }
      throw new ApiException(HttpStatus.UNAUTHORIZED, "Invalid username or password");
    }
    throttle.clear(throttleKey);
    SessionUser user = buildUser(dir, dn, username, "password", null);
    event.by(user).target("user", user.dn(), user.displayName()).success();
    return user;
  }

  /** What a caller is told when the directory could not be asked; nothing of the directory's own answer. */
  public static final String SIGN_IN_UNAVAILABLE = "Sign-in is unavailable at the moment. Try again shortly.";

  /** The RDN of the DN an unknown user's password is tried against; random per process, so no entry has it. */
  private static final String DECOY_RDN = "cn=dsp-no-such-user-" + java.util.UUID.randomUUID();

  private static String decoyDn(Directories.Directory dir) {
    String base = dir.config().effectiveUserSearchBase();
    return base == null || base.isBlank() ? DECOY_RDN : DECOY_RDN + "," + base;
  }

  /**
   * The user name as the lockout counts it: compatibility-normalized (NFKC) and lower-cased
   * without regard to the server's locale, as directories compare names, so spellings the
   * directory takes for one user share one count.
   */
  static String throttleName(String username) {
    return Normalizer.normalize(username, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
  }

  private long windowMs() {
    return props.getLogin().getLockoutWindow().toMillis();
  }

  @Scheduled(fixedDelay = 60_000)
  void sweepFailures() {
    throttle.sweep(windowMs());
  }

  public SessionUser buildUser(Directories.Directory dir, String dn, String username, String authMethod, String certificateSubject) {
    DirectoryEntry entry = dir.ldap().get(dn, userAttributes(dir));
    return toUser(dir, entry, dn, username, authMethod, certificateSubject, false);
  }

  /** The user's directory while it is configured and enabled, else null. */
  private Directories.Directory directoryOf(SessionUser user) {
    return directories.find(user.directory()).filter(directories::enabled).orElse(null);
  }

  /** Account-lock attributes: 389-DS/Red Hat DS, Active Directory, and the password policy overlay. */
  static final List<String> LOCK_ATTRIBUTES = List.of("nsAccountLock", "userAccountControl", "pwdAccountLockedTime");
  private static final int ACCOUNTDISABLE = 0x2;

  /** A re-read user, or why their account may not be used (then {@code user} is null). */
  public record Checked(SessionUser user, String locked) {}

  /**
   * The signed-in user as the directory has them now (groups and administrator status read again),
   * or why the account may not be used: the directory marks it disabled or locked
   * ({@code nsAccountLock: true}, Active Directory's ACCOUNTDISABLE flag in userAccountControl,
   * or a {@code pwdAccountLockedTime}). Null when the entry no longer exists.
   *
   * @throws RuntimeException when the directory can't be read: the caller keeps the user as they are
   */
  public Checked refreshActive(SessionUser user) {
    // A directory no longer configured or enabled (license) has no users: as if the entry were gone.
    Directories.Directory dir = directoryOf(user);
    if (dir == null) return null;
    // Known by name alone (an audit API token of an earlier version): found as at sign-in.
    String dn = user.dn() != null ? user.dn() : findUserDn(dir, user.username());
    if (dn == null) return null;
    List<String> attrs = new java.util.ArrayList<>(userAttributes(dir));
    attrs.addAll(LOCK_ATTRIBUTES);
    DirectoryEntry entry = dir.ldap().get(dn, attrs);
    if (entry == null) return null;
    String locked = lockReason(entry);
    if (locked != null) return new Checked(null, locked);
    return new Checked(toUser(dir, entry, dn, user.username(), user.authMethod(), user.certificateSubject(), true), null);
  }

  static String lockReason(DirectoryEntry entry) {
    if ("true".equalsIgnoreCase(entry.first("nsAccountLock"))) return "nsAccountLock";
    String uac = entry.first("userAccountControl");
    if (uac != null) {
      try {
        if ((Long.parseLong(uac.trim()) & ACCOUNTDISABLE) != 0) return "userAccountControl ACCOUNTDISABLE";
      } catch (NumberFormatException e) {
        return "unreadable userAccountControl";
      }
    }
    if (!entry.values("pwdAccountLockedTime").isEmpty()) return "pwdAccountLockedTime";
    return null;
  }

  private static List<String> userAttributes(Directories.Directory dir) {
    return List.of("cn", "displayName", "mail", dir.config().getUsernameAttribute(), "memberOf");
  }

  /** {@code strict}: a failed group lookup fails, instead of leaving the user with only memberOf. */
  private SessionUser toUser(Directories.Directory dir, DirectoryEntry entry, String dn, String username, String authMethod,
      String certificateSubject, boolean strict) {
    DirectoryProperties c = dir.config();
    String ua = c.getUsernameAttribute();
    Set<String> groups = new LinkedHashSet<>(entry == null ? List.of() : entry.values("memberOf"));
    if (c.getGroupFilter() != null && !c.getGroupFilter().isBlank()) {
      try {
        Filter filter = template(c.getGroupFilter(), Map.of("dn", dn, "username", username));
        dir.ldap().search(c.effectiveGroupSearchBase(), SearchScope.SUB, filter, 1000, List.of("1.1"))
            .entries()
            .forEach(g -> groups.add(g.dn()));
      } catch (RuntimeException e) {
        if (strict) throw e;
        log.warn("Group lookup failed: {}", e.getMessage());
      }
    }
    String canonical = entry != null && entry.first(ua) != null ? entry.first(ua) : username;
    // Each directory names its own administrators (of the whole portal).
    boolean isAdmin = c.adminUserList().stream().anyMatch(u -> u.equalsIgnoreCase(canonical))
        || c.adminGroupList().stream().anyMatch(g -> groups.stream().anyMatch(ug -> Dns.equal(ug, g)));
    String displayName = entry == null ? canonical
        : entry.first("displayName") != null ? entry.first("displayName")
        : entry.first("cn") != null ? entry.first("cn") : canonical;
    return new SessionUser(canonical, entry != null ? entry.dn() : dn, displayName, entry == null ? null : entry.first("mail"), List.copyOf(groups), isAdmin,
        authMethod, certificateSubject, dir.id());
  }
}
