# Security Report

Audit date: 2026-12-12, revision `5792c26`. Paths are relative to `backend/src/main/java/com/winllc/dsp/` unless they start with `web/`, `deploy/` or `com/enssolutions/`. Conventions are as in [BUG_REPORT.md](BUG_REPORT.md).

**Remediation status:** the findings below describe revision `5792c26`. Fixed since, with regression tests (see the Implementation log in [REMEDIATION_PLAN.md](REMEDIATION_PLAN.md)): Batch A fixed AUD-04, SEC-02 and SEC-04. Batch B fixed MET-01, SEC-01, SEC-03, ENT-02, ENT-07 and GRP-02. Batch B also added a guard this report did not list: a pattern deep enough to overflow the regex engine's stack is now refused (`SafeRegex.TooComplexException`). For GRP-02, it now also covers an owner of the groups' organizational unit deleting an administrators' group and creating it again with themselves as a member. Batch H fixed SEC-05, SEC-06, SEC-09, SEC-10, SEC-16, ENT-05, ENT-14, MET-15 and GRP-18. For GRP-18 the recorded decider stays `governance` (it is part of the API); a governed request no longer counts as decided by any local user. For ENT-05, a reader can still ask for the label of a value guessed exactly. Batch I fixed SEC-07, SEC-14, HOOK-05, GRP-20, GRP-21 and LIC-05, which completes item 3.11. For HOOK-05 it also blocks Azure's 168.63.129.16, which this report did not list. For GRP-20, an http console address is still accepted for a loopback host, or with `GOVERNANCE_ALLOW_HTTP=true`. For SEC-07 there is no background refresh of a CRL before its next update; the first sign-in after that waits for the download, within the check's 15 s. For SEC-14, private addresses stay allowed for certificates' responders (on-premises CAs). Batch J fixed SEC-15 (= AUD-18): an audit pull takes no lock and makes no database query for a wrong token; the per-address failure limiter was not added, since a failed attempt now costs one hash and tokens are 256-bit random. For DB-04, Batch J logs a startup warning when the database host is not local and `sslmode=verify-full` is not set, and the README recommends it; `verify-full` is not enforced by default (it would stop existing deployments without the server's CA configured). Batch L added a weekly and per-pull-request scan of the API jar's Java libraries (item 4.5; see *Vulnerable dependency review*), and fixed a CI check that could never fail (the web tier's actuator check was negated with `!`, which `bash -e` ignores). Batch P fixed SEC-08, SEC-11, SEC-12, SEC-13 and SEC-17. For SEC-11, a sign-in that loses a race with another sign-in of the same user can be ended right after it succeeded (the limit is checked again once each session is saved). For SEC-17, an unknown name now binds to a DN no entry has, so both answers cost a search and a bind; no time floor was added, so a directory that hashes passwords slowly can still answer an existing name later. The line numbers below refer to the audited revision.

This was a defensive review.
- **Approach:** Runtime checks ran only against a local demo server on synthetic data. No external systems were contacted, and no exploit code beyond minimal reproductions was written.
- **Redaction:** No credentials, tokens or production data appear in this report. Demo passwords from the public demo seed are not repeated here.

**Confirmed vs potential:**
- *Confirmed* findings were reproduced on the demo server, or are certain from the code and were re-checked by the lead auditor.
- *High confidence* findings rest on strong code evidence without runtime validation.
- *Potential* findings depend on deployment or configuration and need validation.

## Summary

| ID | Title | Severity | Confidence |
|---|---|---|---|
| MET-01 | One authenticated reader can permanently pin all metrics threads at 100% CPU with a 34-character regex (bypasses the SafeRegex time limit) | **Critical** | **Confirmed (runtime)** |
| AUD-04 | Unauthenticated audit-log flooding: each rejected request to a new path writes one fsync'd audit event, so the audit disk fills and the fail-closed audit then blocks all sign-ins and changes | High | **Confirmed (runtime)** |
| SEC-01 | Sign-in endpoints have no request-rate limit; every attempt (including locked-out ones) writes a throttle entry and an fsync'd audit event | High | High (partly reproduced) |
| SEC-02 | Readiness health check pings directories sequentially with a 10 s timeout against a 5 s probe timeout, so one unreachable directory makes every replica unready | High | High confidence |
| ENT-02 | A user with WRITE on a definition containing their own entry can change the attribute used for self-service matching and take over another person's entry in a different definition | High | High confidence (config-dependent) |
| SEC-03 | Lockout is keyed by (address, username): bypassed by address rotation, and becomes a targeted lockout when behind a proxy not listed in `trustedProxies` | Medium | High |
| SEC-05 | SSO pending-request store can be filled anonymously, blocking SSO sign-in; unbounded in shared mode | Medium | High |
| SEC-06 | Audit pull tokens never expire and are not re-checked against the creator's admin rights | Medium | Confirmed (code) |
| SEC-07 | OCSP/CRL fetches on request threads with no single-flight and no negative cache: memory and thread exhaustion | Medium | High |
| SEC-04 | `/api/info` reachability cache never hits during an outage, so each anonymous call blocks a thread for ~10 s | Medium | Confirmed (code) |
| ENT-05 | READ-only users can enumerate any drop-down source, including subtrees outside their definition | Medium | Confirmed (code) |
| ENT-07 | Admin-defined field patterns are matched with no time budget (ReDoS), compiled per value | Medium | High |
| GRP-02 | Portal admin groups are not excluded from group self-service: a broad open filter or owner value lets a user make themselves portal admin | Medium | Potential (config) |
| BUILD-01 | react-router 7.18.4 has two high advisories (not reachable in this client-only app), but the CI `npm audit --omit=dev --audit-level=high` gate fails | Medium | Confirmed |
| SEC-08 … SEC-17, ENT-14, ENT-24, GRP-18, GRP-20, GRP-21, HOOK-05, DB-04, LIC-05, MET-15 | Low-severity items (table below) | Low | various |
| SEC-18, GRP-26, INF-09, INF-10 | Hardening notes | Info | |

---

## Critical

### MET-01: The SafeRegex time limit can be bypassed; any reader can pin the metrics pool forever

1. **ID:** MET-01
2. **Title:** A zero-width repeated group never reads a character, so `SafeRegex`'s deadline (checked only in `charAt`) is never consulted. One request pins a metrics thread at 100% CPU forever, and four requests stop all dashboards for all users until restart.
3. **Category:** Denial of service / resource exhaustion (authenticated, low privilege)
4. **Severity:** Critical (severe resource exhaustion, application-wide loss of the metrics feature, needs a restart)
5. **Confidence:** Confirmed at runtime
6. **Location:** `util/SafeRegex.java:43-75` (`Deadline.charAt` is the only deadline check), `metrics/ValueTransform.java:55, 86-89` (`transform=regex`), `metrics/MetricWidget.java:38-39` (`transformArg` up to 500 chars), `web/MetricsController.java:171-179` (`POST /api/metrics/evaluate`)
7. **Component:** `SafeRegex`, `ValueTransform`, `MetricEngine`, `JobService` metrics pool
8. **Description:** In JDK 21, `(?:X){n}` with min == max compiles to `Pattern$GroupCurly`. Its loop over required repetitions has no guard against zero-length iterations. With `X = \z`, the engine iterates up to 2^31 × 2^31 times at the end of each input without ever calling `CharSequence.charAt`, so the `Deadline` wrapper never throws.
9. **Root cause:** A time budget enforced by counting character reads; the backtracking engine can loop without reading.
10. **Reproduce (performed on the local demo server):**
    1. Standalone: `SafeRegex.compile("(?:(?:\\z){2147483647}){2147483647}", false, false).extract("abc")` was still running after 10,000 ms (budget 50 ms). The control `(a+)+$` returned in 3 ms.
    2. As the non-admin demo user `alice` (READ on Staff), `POST /api/metrics/evaluate` with one `distribution` widget on `mail`, `transform: "regex"`, `transformArg` = the pattern above. The response was 202 with a running job. 20 s later the job was still running; `POST /api/jobs/{id}/cancel` returned 200, but the job stayed running; thread `jobs-metrics-2` was at 99.9% CPU.
    3. Three more such requests (different titles) gave all 4 `jobs-metrics-*` threads at 81–91% CPU. An admin's trivial `count` widget then stayed `queued`.
11. **Execution path:** `MetricsController.evaluate` → `JobService.runOrWait` (metrics pool) → `MetricEngine.evaluate` → `DataSources.scan` consumer → `Aggregator$Distribution.add` → `buckets` → `ValueTransform.apply` → `SafeRegex.extract` → `Matcher.find` → `Pattern$GroupCurly.match` (loop). Captured stack:
    ```
    at java.util.regex.Pattern$End.match(Pattern.java:3872)
    at java.util.regex.Pattern$GroupCurly.match(Pattern.java:4702)
    at java.util.regex.Pattern$GroupCurly.match(Pattern.java:4702)
    at java.util.regex.Matcher.find(Matcher.java:787)
    at com.winllc.dsp.util.SafeRegex.extract(SafeRegex.java:51)
    at com.winllc.dsp.metrics.ValueTransform.apply(ValueTransform.java:87)
    at com.winllc.dsp.metrics.Aggregator$Distribution.buckets(Aggregator.java:121)
    ```
12. **Impact:**
    - Metrics, dashboards and the overview stop working for everyone, and 4 CPU cores are consumed until the JVM restarts.
    - Each stuck scan also holds an LDAP connection.
    - Cancellation cannot stop it: the cancel check is in the scan loop, not in the regex.
    - Analyses use `SafeRegex` too (admin-only), and are equally affected.
13. **Under load:** Not load-dependent; 4 requests suffice (the per-user limit is 5).
14. **Code excerpt:**
    ```java
    public char charAt(int index) {
      // Backtracking re-reads the same few characters, so count reads rather than positions.
      if ((++reads & 0x3ff) == 0 && System.nanoTime() > deadline) throw new TimeoutException();
      return inner.charAt(index);
    }
    ```
15. **Remediation (choose one):**
    - **(a) Recommended:** evaluate user-supplied patterns with a linear-time engine such as RE2/J (`com.google.re2j`). It supports capture groups, rejects backreferences and lookaround, and limits repetition counts to 1000. This adds one small dependency, so it needs approval.
    - **(b) No new dependency:** reject patterns at compile time that contain a `{n}` / `{n,m}` count above 1000, or a quantified group that can match the empty string. Detect the latter by compiling the group alone and testing `matcher("").matches()`. Also run regex evaluation on a separate thread with `Future.get(timeout)` and abandon it, with the thread marked as poisoned and replaced, and cap input length at 4 KB.
    - **In both cases:** add MET-02's per-widget and per-job budget, and make the per-user running-job limit lower than the pool size.
16. **Proposed change, option (b) sketch:**
    ```java
    private static final java.util.regex.Pattern BIG_REPEAT = java.util.regex.Pattern.compile("\\{\\s*(\\d{4,})");
    static void rejectPathological(String regex) {
      if (BIG_REPEAT.matcher(regex).find()) throw new IllegalArgumentException("Repetition counts above 999 are not allowed");
      // plus: for each quantified group, Pattern.compile(group).matcher("").matches() -> refuse
    }
    ```
17. **Effort:** M
18. **Regression risk:** Medium. Some existing patterns may be refused; option (a) drops backreferences and lookaround.
19. **Validation:**
    - Unit test `assertTimeoutPreemptively(Duration.ofSeconds(1), () -> re.extract("abc"))` for the pattern above and a corpus of known pathological patterns.
    - API test: four such evaluate requests return 400 (pattern refused), or complete within the budget, and a concurrent benign evaluate succeeds.
20. **Evidence:** Runtime results and stack above. Reviewer bytecode analysis of `Pattern$GroupCurly` (no zero-length guard in the `cmin` loop).

---

## High

### AUD-04: Unauthenticated audit-log flooding

1. **ID:** AUD-04
2. **Title:** `AccessDenials` collapses denials per (actor, path, reason), so an anonymous client varying the path writes one fsync'd audit event per request. Collapse windows keep up to ~32 KB of path and User-Agent each.
3. **Category:** DoS / resource exhaustion / log integrity
4. **Severity:** High. The audit log is fail-closed: once free disk drops below the minimum, every sign-in and change is refused. The SIEM is also flooded, and real events are pushed out of the 2M-event search window.
5. **Confidence:** Confirmed at runtime
6. **Location:** `audit/AccessDenials.java:81-123` (`denied`, `collapse`), `config/RequestHeaderCsrfFilter.java:38-42` (CSRF 403 for any non-GET `/api/**` without the header)
7. **Component:** `AccessDenials`, `RequestHeaderCsrfFilter`
8. **Description:**
   - The collapse key is `anon:<ip>|<uri>|<reason>`, so each new URI opens a new window and writes the event immediately.
   - The window cap (10,000) only redirects new windows once 10,000 are open, and windows expire after 60 s.
   - For `tokenRefused`, `whenFull == key`, so that cap never applies.
9. **Root cause:** The collapse key includes an attacker-controlled path, and there is no per-client admission limit before the audited denial.
10. **Reproduce (performed):** 500 anonymous `POST /api/x<i>` requests without `X-DSP-Request` gave 500 × 403 in 1.21 s. The audit file grew by 500 lines and 380,390 bytes (~760 B per event, ~413 events/s from one sequential client). Control: 500 POSTs to one path gave 1 line.
11. **Execution path:** nginx → main chain → `RequestHeaderCsrfFilter` → `AccessDenials.denied` → `collapse` → `recordFirst` → `AuditLog.record` → `FileAuditStore.write` (synchronized, DSYNC)
12. **Impact:**
    - About 15–20 GB/day of audit from one client (estimate from the measured rate). Disk exhaustion, then fail-closed refusal of all audited actions.
    - Audit writes serialize, so legitimate sign-ins slow down.
    - SIEM cost and noise.
13. **Under load:** Linear in attacker request rate, and limited only by fsync throughput.
14. **Code excerpt:**
    ```java
    String actorKey = user != null ? "user:" + user.key() : "anon:" + request.getRemoteAddr();
    String path = request.getRequestURI();
    collapse(actorKey + "|" + path + "|" + reason, actorKey + "|*|" + reason, new Window(...));
    ```
15. **Remediation:**
    - Key anonymous windows by `actor|reason` only, keeping a sample of up to 5 paths and a `distinctPaths` count in the event details.
    - Key anonymous actors by /24 (IPv4) or /64 (IPv6) prefix.
    - Use `"overflow|" + reason` as the full-map key, and `"token|*"` for `tokenRefused`.
    - Truncate `path` and `userAgent` to 512 characters in `Window`.
    - Add a per-address limiter (reuse `ApiRateLimiter`) and nginx `limit_req` for `/api/`.
16. **Proposed change:** `collapse((user != null ? actorKey + "|" + path : actorKey) + "|" + reason, ...)`, plus the `Window` field truncation.
17. **Effort:** S–M
18. **Regression risk:** Low. Authenticated users keep per-path detail; anonymous denials become aggregated.
19. **Validation:** Repeat the reproduction: 500 distinct-path anonymous POSTs in a minute must produce at most 2 audit lines (first plus repeats), and the event must carry `distinctPaths: 500`.
20. **Evidence:** Runtime numbers above.

### SEC-01: Sign-in endpoints have no request-rate limit

1. **ID:** SEC-01
2. **Title:** `POST /api/auth/login` (permitAll) records a throttle entry and an fsync'd audit event for every attempt, including names that fail validation and attempts after lockout. There is no per-client limit, and nginx has no `limit_req`.
3. **Category:** DoS / brute-force resistance
4. **Severity:** High
5. **Confidence:** High confidence (code), partly reproduced
6. **Location:** `service/AuthService.java:96` (key uses the raw username), `:101` (`recordFailure` before the username regex at `:109`), `:102-105` (locked-out attempts still audited), `:116`; `service/LoginThrottle.java:23` (unbounded `ConcurrentHashMap`), `:41-56`; `web/AuthController.java:60-74`; `web/nginx/templates/*.template`
7. **Component:** `AuthService.login`, `LoginThrottle`
8. **Description:** Each attempt:
   - inserts a throttle entry keyed by an attacker-chosen username of up to 256 chars, kept for the 15-minute window;
   - writes a synchronous audit event;
   - for a syntactically valid name, runs an LDAP search and possibly a bind.

   The per-(address, username) lockout does not stop username rotation.
9. **Root cause:** No admission control comes before the persistent or expensive work.
10. **Reproduce (performed, demo):**
    1. 300 anonymous logins with distinct usernames: 300 × 401 and 300 audit lines (~7/s from one sequential client).
    2. 200 logins for one username: 8 × 401 then 192 × 429, and still 201 audit lines; every locked-out attempt is audited.
    3. The reviewer's claim that each `POST /api/auth/consent` writes an audit event was **not** reproduced (0 audit lines for 200 calls). Each call does create a server-side session.
11. **Execution path:** see ARCHITECTURE_REVIEW §6.1
12. **Impact:**
    - Heap growth of about 0.5 KB per key for 15 minutes (estimate: ~450 MB at 1k req/s).
    - Audit disk growth (same consequence as AUD-04).
    - Serialized fsyncs slow every audited action.
    - In shared mode, `dsp_login_failure` write amplification.
13. **Under load:** Linear in attacker rate.
14. **Code excerpt:**
    ```java
    String throttleKey = clientKey + "|" + dir.id() + "|" + username.toLowerCase();
    int count = throttle.recordFailure(throttleKey, windowMs());
    if (count > maxFailures) {
      event.anonymous(attempted).denied("Too many failed attempts");
      throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, ...);
    }
    ```
15. **Remediation:**
    - A per-address token bucket before any other work (reuse `ApiRateLimiter`; for example 30 attempts per minute, configurable) on `/api/auth/login`, `/api/auth/consent`, `/api/auth/x509` and auto sign-in.
    - Validate `USERNAME` before `recordFailure`.
    - Hash and cap throttle keys (for example 100k entries).
    - Collapse repeated "Too many failed attempts" audits per key per window.
    - nginx `limit_req_zone $binary_remote_addr zone=auth:10m rate=10r/s;` with `burst=20 nodelay` on `/api/auth/`.
16. **Proposed change:**
    ```java
    long wait = limiter.acquireShared("login:" + clientKey, props.getLogin().getRequestsPerMinute());
    if (wait > 0) throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "Too many sign-in attempts", Map.of("retryAfter", wait));
    ```
17. **Effort:** M
18. **Regression risk:** Low–Medium. A limit that is too tight blocks users behind NAT, so make it configurable.
19. **Validation:** 10k distinct usernames from one address: the map stays bounded, responses are 429 after N, and there is at most 1 audit line per key per window.
20. **Evidence:** Runtime numbers above; code excerpt.

### SEC-02: Readiness probe fails on every replica when one directory is unreachable

1. **ID:** SEC-02 (includes INF-03)
2. **Title:** `ldapHealthIndicator` is part of the readiness group. It pings every enabled directory sequentially, each with the 10 s LDAP timeout and no overall deadline or cache. The Helm readiness probe times out after 5 s.
3. **Category:** Availability (security impact: an attacker or outage affecting one secondary directory takes the whole portal out of service)
4. **Severity:** High
5. **Confidence:** High confidence (code + configuration verified by the lead)
6. **Location:** `config/Observability.java:40-75` (sequential loop 53-66); `backend/src/main/resources/application.yml:66-67` (`readiness: include: readinessState,ldap,auditLog,diskSpace`); `LDAP_TIMEOUT_MS` default 10000; `deploy/helm/directory-services-portal/values.yaml` (readiness `timeoutSeconds: 5`, `failureThreshold: 3`)
7. **Component:** Readiness health group
8. **Description:** The indicator is designed to report UP while at least one directory is UP ("degraded"). With a directory that accepts TCP but never answers, each ping takes about 10 s, so the probe times out at 5 s and all replicas are marked unready together.
9. **Root cause:** Synchronous, sequential dependency checks on the probe path, with timeouts longer than the probe's.
10. **Reproduce:** Configure two directories and point the second at a black-holed address (for example a firewall DROP rule). `curl -m 5 /readyz` times out, and Kubernetes removes all endpoints.
11. **Execution path:** kubelet → `/readyz` → `HealthEndpoint` → `ldapHealthIndicator` → `LdapDirectory.ping()` → `getRootDSE` on the pool
12. **Impact:** A full outage (no ready endpoints) although the primary directory is healthy.
13. **Under load:** Independent of load.
14. **Code excerpt:**
    ```java
    for (Directories.Directory d : directories.all()) {
      ...
      try { d.ldap().ping(); one.put("status", "UP"); up++; }
      catch (RuntimeException e) { one.put("status", "DOWN"); ... }
    ```
15. **Remediation:**
    - Ping all directories in parallel with a total deadline (for example 2 s), and cache the result for about 10 s.
    - Report readiness DOWN only when the *primary* directory, or every directory, is unreachable.
16. **Proposed change:** `CompletableFuture.allOf(...).get(2, SECONDS)` over `supplyAsync(() -> ping(d), healthPool)`. Directories that do not answer in time count as DOWN.
17. **Effort:** S
18. **Regression risk:** Low
19. **Validation:** Test with a directory URL pointing at a non-answering socket server: `/readyz` answers within 2.5 s with UP plus `degraded: true`.
20. **Evidence:** Code and configuration excerpts (lead re-read).

    *Correction (during remediation):* an earlier version of this entry also said that `enabled.get(0)` throws when the single directory is disabled. That is wrong: `Directories.enabled()` always contains the primary directory, so the list is never empty.

### ENT-02: Self-service match takeover via a normal WRITE grant

1. **ID:** ENT-02
2. **Title:** `SelfMatchCheck` refuses self-service matching only when the matched user attribute is *self-editable*. A user who can edit that attribute through an ordinary WRITE grant on their own entry can set it to another person's value and gain self-service write access to that person's entry in a different definition.
3. **Category:** Broken access control / privilege escalation
4. **Severity:** High (configuration-dependent)
5. **Confidence:** High confidence (code; the lead re-read the check). Not reproduced, because it needs a specific multi-definition configuration.
6. **Location:** `schema/SelfMatchCheck.java:33-36` (`selfEditable` looks only at `f.selfEditable()`), `:51-80`; `service/EntryService.java:1027-1082` (self-service entry resolution reads the user's attribute live)
7. **Component:** `SelfMatchCheck`, `EntryService` self-service (`/api/me/...`)
8. **Description:**
   - A helpdesk user D has WRITE on "People", whose form includes `mail`, and D's own entry is in People.
   - Definition "HR" matches entries to users by `entry.mail == user.mail`, and D has no grant on HR.
   - D sets their own `mail` to `alice@example.com` through the People editor. `/api/me/entries` then lists Alice's HR entry as D's, and `PUT /api/me/<hr>/entry` succeeds.
9. **Root cause:** The safety check models only the self-service editing path, not every way a user can write their own entry.
10. **Reproduce:** As described in item 8, on a test configuration.
11. **Execution path:** `PUT /api/directories/people/entry` (own entry, `mail`) → `GET /api/me/entries` → `EntryService` self-service resolution → `PUT /api/me/{hr}/entry`
12. **Impact:** Writes to another person's HR or self-service record without authorization.
13. **Under load:** Not applicable.
14. **Code excerpt:**
    ```java
    private static boolean selfEditable(List<FormField> fields, String attribute, SchemaIndex index) {
      ...
      return fields.stream().anyMatch(f -> f.selfEditable() && !f.readOnly() && key(f.attribute(), index).equals(wanted));
    }
    ```
15. **Remediation:**
    - Treat a match attribute as unsafe if it is writable through any writable definition whose base overlaps the user search base. Do this check at runtime as well, by refusing self-service when the user currently has WRITE on a definition containing their own entry whose form has the match attribute.
    - Prefer immutable match keys (`entryUUID`, `objectGUID`, DN) and recommend them in the UI.
16. **Proposed change:** Add `SelfMatchCheck.writableByUser(user, attribute)`, which checks `PermissionService.effectiveAccess` over definitions that contain the user's DN, and call it in the self-service resolution.
17. **Effort:** M
18. **Regression risk:** Medium (existing deployments relying on mail matching may lose self-service for users who also hold WRITE grants).
19. **Validation:** Integration test reproducing item 8; expect 403 after the fix.
20. **Evidence:** Code excerpt; reviewer scenario.

---

## Medium

| ID | Title and root cause | Location | Remediation | Effort / risk |
|---|---|---|---|---|
| SEC-03 | The lockout key is (address, directory, username). Rotating addresses (an IPv6 /64) gives unlimited guesses. With the Helm default `trustedProxies: []` behind an ingress, every user shares the ingress address, so anyone can lock out a named account. `toLowerCase()` uses the default locale | `service/AuthService.java:96`; `web/AuthController.java:70` | Two counters: per account with progressive delay (no hard third-party lock), and per address across usernames. Normalize with NFKC + `Locale.ROOT`. Warn at startup when `trustedProxies` is empty and requests come from private addresses | M / Medium |
| SEC-05 | The SSO pending-request store (cap 10,000, 10-minute lifetime, 600 starts per minute per address) can be filled anonymously, so SSO sign-in is refused for everyone. Shared mode has no cap | `sso/SsoStateStore.java:64-85`; `sso/SsoSecurity.java:462-468`; `sso/SsoRequests.java:36, 108` | Lifetime 3–5 minutes; per-address cap with eviction of the oldest; evict instead of refusing when full; same caps in shared mode; lower the start rate | M / Low |
| SEC-06 | Audit pull tokens (`ensat_`) never expire and are not re-checked against the creator's admin rights. An admin whose rights come from an IdP group (meant to be time-limited) can mint permanent audit-read credentials | `audit/AuditTokens.java:42-43, 181-210`; `web/AdminAuditController.java:225-236` | Required `expiresAt` (default maximum 90 days); re-check the owner with a 60 s cache; refuse creation from IdP-admin sessions or tie expiry to the admin lifetime; migrate existing tokens to now + 90 days | M / Medium |
| SEC-07 | Revocation checking runs on the request thread, with no single-flight and no caching of UNKNOWN results. Concurrent misses each download CRLs of up to 32 MB (≈3× in transient heap); unreachable responders hold threads 15 s or more. Any certificate holder can repeat this through `/x509` or auto sign-in | `x509/RevocationChecker.java:62, 136-166, 269-289`; `x509/RevocationFetcher.java:29-76` | Single-flight per URI with a deadline; cache UNKNOWN for 60 s; total deadline per check; bounded streaming parse; background refresh before `nextUpdate` | M / Low–Medium |
| SEC-04 | `InfoController.reach()` stamps its 10 s cache with a time taken before the ping. When the ping takes the full 10 s timeout, the entry is already expired, so it never hits during an outage, and there is no single-flight. Each anonymous `/api/info` blocks a thread for ~10 s | `web/InfoController.java:26, 79-92` | Stamp after the ping; single-flight; cache failures | S / Low |
| ENT-05 | Only users *without* READ are limited to option labels. READ users can list and search any drop-down source, including subtrees outside the definition (for example `{cn} ({mail})` over the whole tree) | `service/EntryService.java:467-506` | Require the right to edit the field for `q`/list; others get labels only | S / Low |
| ENT-07 | Admin-defined field patterns are matched with `Pattern.compile("^(?:"+p+")$")` per value with no time budget; `maxLength` is optional. Triggered by every write, self-service save and import row (same as ANA-06) | `service/FormValidator.java:92-100` | A cached `SafeRegex` (after the MET-01 fix) with a timeout that becomes a validation error; default maximum length; `FormLinter` uses `SafeRegex` | S / Low |
| GRP-02 | Admin rights come from group membership and are refreshed at once. Group access skips the write check (via `reason`), and there is no deny-list for the portal admin groups (default `cn=directory-admins,ou=groups,<base>`). An open filter matching it lets anyone `POST /join` and become portal admin, as does an owner value on it | `groups/GroupService.java:1009-1024, 548-554, 585-591`; `service/AuthService.java:216` | `privileged(def, dn)` check against all configured admin groups (directory + SSO); refuse join, request, member, owner, end-date and approval actions on them unless the actor is admin; warn in the config check when a filter matches an admin group | S–M / Low |
| BUILD-01 | `npm audit` reports react-router 7.18.4 [GHSA-2rq8-3rm6-2w8f (SSR route-manifest DoS) and GHSA-qhgm-jj2j-75wj (turbo-stream prototype pollution), fixed in 7.18.5] and ws 8.22.0 (dev-only, via jsdom; GHSA-37g9-w4hg-h9qr). Neither react-router issue is reachable: the app uses a client-only declarative `BrowserRouter` with no SSR and no turbo-stream. But the CI step `npm audit --omit=dev --audit-level=high` exits 1, so the `web-test` job fails on every push | `package-lock.json`; `.github/workflows/ci.yml` (web job) | Lockfile bump of `react-router`/`react-router-dom` to ≥ 7.18.5 (patch release) and `ws` ≥ 8.23.0; run typecheck, unit and e2e tests | S / Low |

## Low

| ID | Title | Location | Remediation |
|---|---|---|---|
| SEC-08 | Catch-all error handler turns framework 4xx errors into 500 with an ERROR stack trace, which anonymous clients can trigger at will (log flooding, misleading monitoring) | `web/ApiErrorHandler.java:129-133` | Honour `ErrorResponse` / `ResponseStatusException` status codes before the catch-all |
| SEC-09 | `establish()` rotates the session id but keeps every attribute, so `IDP_ADMIN` and SAML logout state survive a sign-in as a different user on the same browser session; the next user can be promoted to admin at the first group refresh | `service/SessionService.java:118-136, 193`; `sso/SsoSignIn.java:182-187` | Start a clean session at sign-in and carry over only the consent flag |
| SEC-10 | `GET /api/auth/me` performs X.509 auto sign-in (a state change on GET), which cross-site requests can trigger. With a per-user session limit, the user's real session can be evicted | `web/AuthController.java:125-149` | Auto sign-in only on same-origin requests (`Sec-Fetch-Site: same-origin`) or via POST |
| SEC-11 | Session-registry race lets `ENS_SESSION_MAX_PER_USER` be exceeded (see BUG_REPORT) | `service/SessionService.java:242-321` | Atomic `compute`; flush before counting |
| SEC-12 | Placeholder substitution is applied repeatedly to its own output (see BUG_REPORT) | `service/AuthService.java:49-59` | Single-pass replacement |
| SEC-13 | The `SsoStateStore` deserialization filter allows all of `java.base` and `org.springframework.security.**`, unlike the tight session allow-list. Exploitation needs DB write access | `sso/SsoStateStore.java:31-32, 152-159` | Narrow it to the exact classes stored |
| SEC-14 | The revocation fetcher checks the address, then connects with a second DNS lookup (rebinding window); loopback and private targets are allowed, and redirects are followed | `x509/RevocationFetcher.java:29-56, 80-94` | Connect to the vetted address; refuse host-changing redirects; block loopback by default; optional allow-list |
| SEC-15 (= AUD-18) | Audit pull endpoint has no failed-token limit; `authenticate()` is globally synchronized and does a DB sync on every `ensat_` attempt, so floods serialize legitimate SIEM pulls | `web/AuditEventsController.java:39-47`; `audit/AuditTokens.java:181-208` | Volatile token snapshot refreshed every 2 s; compare outside the lock; per-address failure limiter |
| SEC-16 | API token creation saves the token before auditing it and never calls `requireWritable()`, so an unaudited, active token can be left behind if the audit fails | `integration/AdminApiTokensController.java:70-104` | `requireWritable()` first; revoke on audit failure |
| SEC-17 | Response timing reveals whether a username exists (an existing user adds a bind) | `service/AuthService.java:107-110` | Perform a dummy bind for unknown users, or add a constant-time floor |
| ENT-14 | `sanitize()` misses attribute options and aliases (`userPassword;x`); hidden attributes are accepted as search, drop-down or sort attributes, which allows a substring oracle on password hashes for admins who misconfigure a form | `service/EntryService.java:248-254, 352-365` | Use `isHidden(k)` in `sanitize`; reject hidden attributes in `DefinitionInput` and `FormLinter` |
| ENT-24 | Server diagnostic messages returned to clients; LDAP result codes 53 and 3 mapped to 502; bind password never reloaded; meters registered per operation | `config/DirectoryProperties.java:213`; `ldap/LdapDirectory.java:278-291` | Generic client messages (keep the details in logs); map 53 to 403 or 409 and 3 to 504 |
| GRP-18 | Console decisions are recorded as decided by "governance": a local user whose login name is `governance` sees all of them through `scope=decided` | `groups/GroupService.java:266-268, 1104-1106` | Use a sentinel actor `system:governance` |
| GRP-20 | Governance client: token file re-read on every check; crashes on a reply without an id; unbounded response body; raw errors shown to users; `http` allowed | `groups/GovernanceProperties.java:45-54, 85-90`; `GovernanceClient.java:64-99, 136` | Cache the token by mtime; cap the body; generic messages; require https |
| GRP-21 | Owners can add any valid DN as a member (not just people); names and mail of arbitrary DNs are read with the service account | `groups/GroupService.java:585-591, 523-541, 737-743` | Require `People.byDn` for adds by non-editors; resolve names only under the user base |
| HOOK-05 | Webhook metadata blocklist misses `fd20:ce::254`, `169.254.170.23`, `fd00:ec2::23`; the save-time DNS lookup has no timeout | `webhooks/UrlGuard.java:153-176`; `AdminWebhooksController.java:275` | Add those addresses (or all of `fd00::/8` metadata ranges); resolve with a timeout |
| DB-04 | TLS to PostgreSQL is not enforced (driver default `sslmode=prefer`) | `cluster/SharedDatabase.java:57-63` | Default to `sslmode=verify-full` unless explicitly overridden; document it |
| LIC-05 | License upload reads an unbounded `@RequestBody byte[]` before the 64 KB check (admin only) | `web/LicenseController.java:59-62, 75-83` | `readNBytes(MAX+1)`; 413 when `Content-Length` > MAX |
| MET-15 | A reused job result skips the read-access re-check (up to 60 s, or 15 min for background jobs), so a revoked user can still see cached aggregate results | `jobs/JobService.java:107-111, 141-156`; `web/MetricsController.java:171-179, 206-213` | Re-check access to each widget's definition before returning a reused result |

## Informational / hardening

| ID | Note |
|---|---|
| SEC-18 | (1) Any configured directory's admin user and group lists make portal-wide admins, so a less-trusted secondary directory can mint admins. (2) Revocation is checked only at sign-in, and intermediate CAs are never checked (`ONLY_END_ENTITY`). (3) Group refresh keeps the old rights when the directory is down (documented; bounded by the absolute admin lifetime). (4) `LoginThrottle.locked()` is dead code. (5) `SecretBox.seal` stores a value that already starts with `dspenc:v1:` unencrypted; reject such input at the admin API. (6) The `/api/audit/**` chain is `permitAll()`, so future endpoints there would be public; restrict it to `GET /api/audit/events`. (7) `X509_EDGE_TERMINATION=true` relies entirely on the edge proxy overwriting the certificate header |
| GRP-26 | Owning an OU means full control of every group directly in it (delete, then re-create the same DN with yourself added). Document this, or limit deletion |
| INF-09 | Two Jackson generations on the classpath (3.x for the app, 2.21.8 via OpenSAML). This doubles the CVE surface to track; no action until OpenSAML moves |
| INF-10 | `.trivyignore` entries for krb5 CVEs carry a review date of 2026-12-15, 3 days after this audit. Re-review them on schedule |

## Controls verified as sound

The security reviewer read these paths fully, and the lead auditor spot-checked them.

- **Session fixation:** the session id is rotated on all five sign-in paths: password, X.509, X.509 auto sign-in, OIDC and SAML.
- **CSRF:** the `X-DSP-Request` header is required on every non-GET `/api` method except the SAML ACS, which has its own state and replay protection. There is no CORS configuration. The session cookie is HttpOnly and SameSite=Strict.
- **Secure cookie flag:** set on direct TLS. Behind a TLS-terminating proxy it is set only when `ENS_COOKIE_SECURE=true` (default `false`). The Helm chart sets this automatically with TLS (`server.cookieSecure: auto`). `docker-compose.yml` sets `"false"`, so a compose-based production deployment behind TLS must set it explicitly; documentation item.
- **SSO:**
  - OIDC state and the SAML request are single-use and bound to a cookie.
  - IdP-initiated SAML is refused and assertion replay is blocked.
  - Post-SSO redirects use fixed paths, so there is no open redirect.
- **Injection:**
  - LDAP: all filters are built through the UnboundID filter factories or `Filter.encodeValue`. User-supplied extra filters are parsed and checked attribute by attribute, and extensible match without an attribute is refused.
  - SQL: every statement is parameterized.
  - Frontend: there is no `dangerouslySetInnerHTML` and no `eval`. Link URLs are restricted to http(s), mailto and tel. A strict CSP is set in nginx.
- **Tokens:** API and audit tokens are 256-bit random values, stored as SHA-256 and compared in constant time, and never logged.
- **Webhook SSRF guard:** checks the resolved address bytes (including IPv4-in-IPv6 forms), connects to the checked address, follows no redirects, verifies TLS hostnames and strips CR/LF from headers.
- **Proxy headers:** the X.509 proxy secret is compared in constant time and accepted only from trusted proxies. nginx overwrites `X-Forwarded-For`, the proxy secret and the certificate header, and clears `Forwarded` and `X-Forwarded-Prefix/Port`.
- **Shared-session deserialization:** goes through a tight allow-list.
- **SecretBox:** AES-GCM with a random nonce per value, bound to its record through AAD.
- **Authorization:**
  - Enforced on the server for every entry, group, metrics, import, export and admin endpoint.
  - DN namespace confinement (BASE search with the definition filter); no mass assignment, since only writable form fields are accepted.
- **CSV export:** guarded against formula injection.
- **Logs:** no secrets are logged, and `LogSafe` sanitizes user values.

## Vulnerable dependency review

| Package | Version | Advisory | Reachable? | Action |
|---|---|---|---|---|
| react-router / react-router-dom | 7.18.4 | GHSA-2rq8-3rm6-2w8f, GHSA-qhgm-jj2j-75wj (high) | No (client-only BrowserRouter, no SSR or turbo-stream) | Patch bump to 7.18.5 (BUILD-01) |
| ws (dev, via jsdom) | 8.22.0 | GHSA-37g9-w4hg-h9qr | No (tests only) | Bump to 8.23.0 |
| Java dependencies | see ARCHITECTURE_REVIEW §2 | Not scanned during the audit (no vulnerability database offline). *Correction (Batch L):* CI's Trivy image scan already covered them, since it reads the libraries in the API image's jar; the audit described it as an image-only control. Batch L ran the pinned Trivy here on the jar: 145 Java packages, no known vulnerability of any severity | — | **Done (Batch L, item 4.5):** `.github/workflows/dependencies.yml` scans the jar's libraries on every pull request and push to `main`, without waiting for the image build, and every Monday, so an advisory against an unchanged library is caught without a push |
