package com.winllc.dsp.web;

import com.winllc.dsp.audit.AccessDenials;
import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.audit.AuditStore;
import com.winllc.dsp.audit.AuditTokens;
import com.winllc.dsp.integration.ApiTokenOwners;
import com.winllc.dsp.util.LogSafe;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.Writer;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The SIEM pull API: {@code GET /api/audit/events?after=<seq>&limit=<1..1000>} with
 * {@code Authorization: Bearer ensat_…}. Returns the stored lines after the cursor in seq order, as
 * NDJSON by default or {@code {"events":[…],"next":<seq>}} for {@code Accept: application/json}
 * (the lines are embedded verbatim, so their hashes can be checked).
 *
 * <p>No session, no CSRF header and no license needed (its own security filter chain, outside the
 * license interceptor): the audit trail stays readable while the portal is unlicensed or read-only.
 * Pulls are not audited (that would loop); the token's last use is recorded instead. A wrong,
 * revoked or expired token is recorded as a failed {@code auth.login}, collapsed per source address.
 * The token's creator must still be an administrator by the directory (read again at most once a
 * minute): the pull is refused (401) once they are not, and answered 503 while the directory can't
 * be read (a SIEM keeps its cursor and retries, so nothing is lost).
 *
 * <p>When retention removed events after the cursor before they were read, the answer carries
 * {@code X-Audit-Pruned-Through: <seq>}: the events after the cursor through that one are gone.
 */
@RestController
public class AuditEventsController {
  private static final Logger log = LoggerFactory.getLogger(AuditEventsController.class);
  private final AuditLog audit;
  private final AuditTokens tokens;
  private final AccessDenials denials;

  private final ApiTokenOwners owners;

  public AuditEventsController(AuditLog audit, AuditTokens tokens, AccessDenials denials, ApiTokenOwners owners) {
    this.audit = audit;
    this.tokens = tokens;
    this.denials = denials;
    this.owners = owners;
  }

  @GetMapping("/api/audit/events")
  public void events(@RequestParam(required = false) String after, @RequestParam(required = false) String limit,
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    String auth = request.getHeader("Authorization");
    String presented = auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) ? auth.substring(7).trim() : null;
    AuditTokens.Token token;
    try {
      token = tokens.authenticate(presented);
    } catch (AuditTokens.Unavailable e) {
      response.setHeader("Retry-After", "30");
      throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
          "Audit API tokens can't be checked right now: the portal's database has not answered for too long. Try again shortly.", "store_unavailable");
    }
    if (token == null) {
      if (presented != null) denials.tokenRefused(request);
      response.setHeader("WWW-Authenticate", "Bearer realm=\"ens-audit\"");
      throw new ApiException(HttpStatus.UNAUTHORIZED, "A valid audit API token is required");
    }
    ApiTokenOwners.Owner owner;
    try {
      owner = owners.resolve("audit-token:" + token.id(), token.createdBy(), token.createdByDn(), token.createdByDirectory());
    } catch (RuntimeException e) {
      log.warn("Could not read the creator of audit API token {} from the directory: {}", LogSafe.of(token.name()), LogSafe.of(e.getMessage()));
      throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "The directory is unavailable; try again shortly");
    }
    if (owner.user() == null || !owner.user().isAdmin()) {
      String problem = owner.user() == null ? owner.problem() : "not_admin";
      String message = "missing".equals(problem) ? "The user who created this audit API token no longer exists"
          : "disabled".equals(problem) ? "The account of the user who created this audit API token is disabled or locked"
          : "The user who created this audit API token is no longer an administrator";
      denials.denied(request, "audit_token_owner_" + problem, message);
      response.setHeader("WWW-Authenticate", "Bearer realm=\"ens-audit\", error=\"invalid_token\"");
      throw new ApiException(HttpStatus.UNAUTHORIZED, message);
    }
    long afterSeq = parse(after, 0, 0, Long.MAX_VALUE, "after");
    int max = (int) parse(limit, 500, 1, 1000, "limit");
    List<AuditStore.Stored> events = audit.store().readAfter(afterSeq, max);
    long next = events.isEmpty() ? afterSeq : events.get(events.size() - 1).seq();
    // Events after the cursor that retention removed before they were read: said in a header (the
    // body is as before), and logged, rather than skipped without a word (AUD-22). Read only when
    // the page doesn't start right after the cursor.
    if (!events.isEmpty() && events.get(0).seq() > afterSeq + 1) {
      AuditStore.PrunedThrough pruned = audit.store().prunedThrough();
      if (pruned != null && pruned.seq() > afterSeq) {
        response.setHeader("X-Audit-Pruned-Through", String.valueOf(pruned.seq()));
        if (afterSeq > 0) {
          log.warn("Audit API token {} asked for the events after {}, but retention removed the events through {} before it read them",
              LogSafe.of(token.name()), afterSeq, pruned.seq());
        }
      }
    }
    String accept = request.getHeader("Accept");
    boolean json = accept != null && accept.contains("application/json") && !accept.contains("application/x-ndjson");
    response.setCharacterEncoding("UTF-8");
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("X-Audit-Next", String.valueOf(next));
    Writer w = response.getWriter();
    if (json) {
      response.setContentType("application/json");
      w.write("{\"events\":[");
      for (int i = 0; i < events.size(); i++) {
        if (i > 0) w.write(',');
        w.write(events.get(i).line());
      }
      w.write("],\"next\":" + next + "}");
    } else {
      response.setContentType("application/x-ndjson");
      for (AuditStore.Stored s : events) w.write(s.line() + "\n");
    }
    w.flush();
  }

  private static long parse(String value, long dflt, long min, long max, String name) {
    if (value == null || value.isBlank()) return dflt;
    try {
      long v = Long.parseLong(value.trim());
      if (v < min || v > max) throw ApiException.badRequest("Invalid " + name);
      return v;
    } catch (NumberFormatException e) {
      throw ApiException.badRequest("Invalid " + name);
    }
  }
}
