# Remediation Plan

Audit date: 2026-12-12, revision `5792c26`.

**Status:** Batch A (items 1.2, 1.5, 1.7, 1.9, 1.10 and 2.1) and Batch B (items 1.1, 1.3, 1.4, 1.6 and 1.8) were approved and implemented on 2026-12-12; see [Implementation log](#implementation-log) at the end. Phase 1 is complete. All other items are still proposals awaiting approval. No source code was changed during the audit itself.

**Batching:** Each item below is meant as a small, independently testable batch that adds regression tests, and is benchmarked where relevant (benchmark IDs B-n are in [TESTING_AND_BENCHMARK_PLAN.md](TESTING_AND_BENCHMARK_PLAN.md)).

**Effort:** S is under 1 day, M is 1–3 days, L is more than 3 days, for one engineer familiar with the codebase.

**Benefit:** stated qualitatively. Numbers appear only where they were measured.

## Phase 1: Critical bugs and security vulnerabilities

| # | Item (findings) | Change | Depends on | Effort | Expected benefit | Regression risk | Acceptance criteria |
|---|---|---|---|---|---|---|---|
| 1.1 | Bounded user regex (MET-01, MET-02, ENT-07, ANA-06) | Option (b), no dependency: refuse repetition counts > 999 and quantified empty-matchable groups in `SafeRegex.compile`; cap input at 4 KB; per-widget regex budget (2 s) and per-job deadline; cancel check every 32 entries; at most `threads/2` running metrics jobs per user. `FormValidator` and analyses use a cached `SafeRegex`. Option (a), RE2/J, only if a new dependency is approved | — | M | Removes a demonstrated one-request denial of service on the metrics pool | Medium (some patterns refused) | The MET-01 pattern returns 400 at compile time. A corpus of pathological patterns completes within 1 s each. Four hostile evaluate calls do not block a benign one. All existing metrics and analysis tests pass |
| 1.2 | Anonymous audit flood (AUD-04) | Collapse anonymous denials by actor prefix (/24, /64) + reason, with a path sample and `distinctPaths` count; overflow keys; truncate `path` and UA to 512 | — | S–M | Removes the anonymous path to disk exhaustion of the fail-closed audit | Low | 500 distinct-path anonymous POSTs produce at most 2 audit lines. Authenticated denials are unchanged (existing `AccessDenials` tests) |
| 1.3 | Sign-in admission control (SEC-01, SEC-03) | Per-address token bucket on `/api/auth/login`, `/consent`, `/x509` and auto sign-in (configurable, default e.g. 30/min); validate the username before counting; hashed, capped throttle keys; collapsed lockout audits; second counter per address across usernames; NFKC + `Locale.ROOT`; nginx `limit_req` on `/api/auth/` | 1.2 (shared limiter helpers) | M | Bounds heap and audit growth from anonymous sign-in traffic; makes password spraying harder | Low–Medium (NAT populations; make it configurable) | 10k distinct usernames from one address: map size ≤ cap, 429 after N, at most 1 audit line per key per window. Existing `LoginThrottle`/`AuthService` tests pass |
| 1.4 | Binary attribute corruption (ENT-01) | Base64-decode binary attributes on every write path (`add`, `modify`, `modifyValues`, diffs); detect binary via schema syntax; 400 on invalid base64 | — | M | Stops silent corruption of photos and certificates | Medium | New byte-for-byte round-trip test (create, update, LDIF import, LDIF export). The `EntryChangesTest` jpegPhoto test still passes |
| 1.5 | Readiness probe resilience (SEC-02, SEC-04) | Parallel pings with a 2 s total deadline and 10 s cached result; DOWN only when the primary or all directories are down; fix `enabled.get(0)`; `InfoController` stamps after the ping, with single-flight | — | S | Prevents a full outage caused by one unreachable secondary directory | Low | With a black-holed second directory, `/readyz` answers within 2.5 s with UP + `degraded`. `/api/info` p99 under 1 s during an outage |
| 1.6 | Self-service takeover (ENT-02) | Refuse self-service matching when the matched attribute is writable by the user through any WRITE grant on a definition containing their own entry; recommend immutable keys | — | M | Closes a privilege escalation across definitions | Medium | Scenario test from SECURITY_REPORT returns 403. The existing `SelfMatchCheck` tests pass |
| 1.7 | Modal focus (FE-01) | Ref-based `onClose` and `dismissible`; effect dependencies `[open]` | — | S | Stops silent wrong membership changes and truncated notes | Low | New component tests for MembersCard, DecisionDialog, RequestAccessDialog, ImportDialog and MemberEndDateDialog pass. The a11y e2e suite passes |
| 1.8 | Admin-group self-service guard (GRP-02) | `privileged(def, dn)` refusing join, request, member, owner and end-date actions on configured admin groups unless the actor is admin; config warning | — | S–M | Defense in depth against self-promotion to admin | Low | Test: an open filter matching `cn=directory-admins` gives `POST /join` 403 |
| 1.9 | CI audit gate (BUILD-01) | Lockfile patch bump of react-router(-dom) to ≥ 7.18.5 and ws to ≥ 8.23.0 | — | S | CI `web-test` job passes again | Low | `npm audit --omit=dev --audit-level=high` exits 0; typecheck, Vitest and a11y e2e pass |
| 1.10 | Syslog hang and deadlock (AUD-05, AUD-07) | `setSoTimeout` + keepalive before the handshake; non-synchronized `abort()`; generation-checked forwarder loop; forward-only cursor | — | S | Prevents a silent stop of audit forwarding and of retention, and a hung shutdown | Low | Test with a silent server socket: connect fails within the timeout and `stop()` returns within 5 s |

## Phase 2: High-impact performance improvements

| # | Item (findings) | Change | Depends on | Effort | Expected benefit | Regression risk | Acceptance criteria |
|---|---|---|---|---|---|---|---|
| 2.1 | Scheduler pool (JOB-07, GRP-10 part, AUD-12) | `spring.task.scheduling.pool.size: 4` and `thread-name-prefix`; dedicated executor for the job heartbeat | — | S | Long tasks no longer stall the heartbeat, which other replicas use to declare jobs dead | Low | Thread dump shows 4 scheduler threads. A test where a 60 s task runs while the heartbeat keeps a 2 s cadence |
| 2.2 | LDAP pool hygiene (ENT-06, MET-14) | `setCreateIfNecessary(false)`, `setMaxWaitTimeMillis`, health check, max connection age, `abandonOnTimeout`, scan retry, cookie release on early exit; Micrometer pool gauges | — | M | Removes connection churn (≈195 extra connections in 10 s measured at 32 users) and post-idle scan failures | Medium (the pool becomes a real cap; document `LDAP_POOL_SIZE`) | B-1: server-side connection count equals the pool size under 32-user load. p95 at least as good as the baseline (§2.1 of PERFORMANCE_REPORT) |
| 2.3 | Entry list quick win (ENT-08) | Minimum 2–3 characters per search term; per-session sorted-DN cache (30–60 s) so paging does not re-read | — | S–M | Page 2+ stops costing a 1000-entry read | Low | B-1: page 2..N latency is independent of the 1000-entry read. Unit test on cache invalidation on write |
| 2.4 | Entry list proper (ENT-08) | SSS + VLV when advertised; paged-cookie fallback; honest "more than N" totals | 2.3 | L | Correct global sorting and access beyond 1000 entries | Medium | Test with 3000 entries: page 50 is the globally correct slice. B-1 shows no regression |
| 2.5 | Governance in search (GRP-01, GRP-14) | Remove per-row governance calls from `list()`; negative cache + circuit breaker + shorter timeouts + bounded cache; evaluate open and request filters against displayed entries | — | M | Group search no longer depends on console latency | Low–Medium | B-5: with a console stub sleeping 15 s, `GET /api/groups?q=a` answers in under 3 s |
| 2.6 | Batched DN lookups (ENT-03, GRP-12, ANA-03) | Group by parent; ONE-level OR-of-RDN searches in chunks; bounded parallel fallback | — | M | Saving a large group goes from 5000 round trips to about 5000/chunk | Medium | B-4: at most 10 searches for 1000 DNs; identical validation results |
| 2.7 | Webhook diff (HOOK-01) | Hash-set diff; compute deliveries before the audit transaction; `batchUpdate` insert | — | S–M | The audit lock is no longer held during O(n²) work | Low | B-7: diff of 10k vs 10k members in under 200 ms; outputs identical on random data |
| 2.8 | Metrics aggregation (MET-03, MET-04, MET-07, MET-08, MET-09, MET-05) | Sparse matrix; aggregator merge + distinct cap; overflow-safe span + per-widget catch; bounded timeline; fast timestamp path; in-flight single-flight | 1.1 | M | Bounded CPU and memory per dashboard; no full-dashboard failure from one widget | Low–Medium | Old and new results identical on a fixture corpus. 48-widget × 100k-distinct heap test under a set budget. `accountExpires` widget renders |
| 2.9 | Audit search (AUD-02, AUD-03, AUD-06, AUD-16) | Keyset paging (`before`, `hasMore`) with the old params kept; raw-line prefilter; semaphore + 20 s budget; SQL push-down + migration V14 index `(event_month, seq)`; History scan budget; streaming export; verify as a background job | — | M | Audit page cost no longer grows with history size | Medium (API and UI paging) | B-3: newest-page p95 under 300 ms at 1M events. Existing audit tests pass. Old `page` parameter still works |
| 2.10 | Audit prune locking (AUD-01, AUD-15) | Snapshot under the read lock; delete whole expired files without reading; two-phase partial rewrite; chunked JDBC prune | 2.9 helpful | M | Removes the daily app-wide stall | Medium (integrity) | Append every 5 ms during prune and search: max append latency under 100 ms. `verify()` intact. Chain tests pass |

## Phase 3: Reliability and scalability improvements

| # | Item (findings) | Change | Depends on | Effort | Expected benefit | Regression risk | Acceptance criteria |
|---|---|---|---|---|---|---|---|
| 3.1 | DB timeouts (DB-01, CLU-03, DB-04) | Default `socketTimeout`, `tcpKeepAlive`, `statement_timeout`, `idle_in_transaction_session_timeout`; JdbcTemplate query timeout; leak detection; TCP keepalive on the leader connection; document `sslmode=verify-full` | — | S | A replica no longer hangs forever on half-open DB connections | Low–Medium | Testcontainers + Toxiproxy: requests fail within 30 s and recover. Leader failover in under 1 min after a host is cut off |
| 3.2 | I/O out of global monitors (JOB-01, CLU-01, LIC-02, LIC-03, SEC-15/AUD-18, AUD-08) | `ConcurrentHashMap` + mirror I/O outside locks; status-only job reads; snapshot caches for API tokens, license and audit tokens; fair lock before borrowing a connection for the audit append | 3.1 | M | Removes single-lock throughput caps and stall propagation | Medium | Concurrency tests: 100 parallel `/api/v1` requests with the DB delayed by 200 ms show no serialization. Job polling latency unaffected by a 30 MB remote result |
| 3.3 | Job memory (JOB-02/ANA-04, JOB-03, JOB-04, JOB-05, JOB-06, JOB-08, ANA-01, ANA-02) | Findings in the result store, jobs keep summaries; byte budget; replace draft runs; `future.cancel`; bounded queue + 429; publish only background jobs; mirror forget on eviction; flag after write; per-user cap; compare hashes; two-pass dnExists | 3.2 | M–L | Bounded heap regardless of analysis size and count | Medium | B-8: 30 consecutive analysis runs keep post-GC heap bounded. Cancelled queued imports release payloads |
| 3.4 | Expiry correctness (ENT-04, GRP-06, GRP-07, GRP-08, GRP-23) | Paged scan + server-side date window + truncation log + per-entry isolation; confirm deletion before dropping end dates; `EntryChanged` listener; verified rollback; per-record try/catch | 2.1 | M | Sponsors and owners reliably notified; end dates not silently lost | Low–Medium | Server size limit 100 with 250 dated entries: all notified. Fault-injection tests |
| 3.5 | Governed request lifecycle (GRP-04, GRP-05, GRP-09, GRP-25) | Reserve locally before console submit with an idempotency key; ShedLock refresh job; close on 404; reviewer ownership check; sweep orphaned requests | — | M | No orphan or stuck requests | Medium | Tests with a console stub for duplicate, 404 and unknown states |
| 3.6 | Webhook throughput (HOOK-02, HOOK-03, HOOK-04, HOOK-06) | Parallel per-webhook sending with connection reuse; continuous drain; DB-clock leases; per-delivery isolation; byte-sized file cap | 2.7 | M | Bulk imports no longer drop or delay webhooks for an hour | Low | B-7b: 10k deliveries drained within the target time against a local receiver |
| 3.7 | Data durability (ENT-12/CLU-07, LIC-04, ANA-09, CLU-06, AUD-10, AUD-11, AUD-17) | fsync + `.bak` fallback; unique temp files; locked delete; head snapshot in verify; retention not blocked by future-dated events + alert; UDP size cap | — | S–M | Startup and audit integrity survive crashes and clock skew | Low | Crash-simulation tests (truncated files); concurrent verify test |
| 3.8 | Rolling-upgrade safety (CLU-02, AUD-13, AUD-14, INF-05) | Refuse writes of newer documents, or keep unknown fields; resumable chunked migrations off the constructor; `{host}` audit file name; `preStop` sleep | — | M | Zero-downtime upgrades without data loss | Medium | Mixed-version test (old and new image) against one DB: no field loss. Migration test with 5M audit rows within the probe budget |
| 3.9 | Optimistic concurrency (ENT-11, GRP-15, ENT-23) | Assertion control on modify; 409 + ETag/If-Match; filter check in `changeValues` | — | M | No silent lost updates | Medium | Two interleaved updates: the second gets 409 |
| 3.10 | Frontend reliability (FE-02, FE-03, FE-05, FE-06, FE-08, FE-13) | As in BUG_REPORT | 1.7 | S–M | No infinite polling or lost or duplicate submissions | Low | Component tests listed in TESTING plan §2 |
| 3.11 | Remaining security hardening (SEC-05, SEC-06, SEC-07, SEC-09, SEC-10, SEC-14, SEC-16, ENT-05, ENT-14, HOOK-05, LIC-05, MET-15, GRP-18, GRP-20, GRP-21) | As in SECURITY_REPORT | 1.3 | M–L total | Defense in depth | Low–Medium per item | Per-item tests in SECURITY_REPORT |

## Phase 4: Dependency and architectural improvements

| # | Item | Change | Depends on | Effort | Expected benefit | Regression risk | Acceptance criteria |
|---|---|---|---|---|---|---|---|
| 4.1 | Access requests and end dates as tables (GRP-13/CLU-05, GRP-03, GRP-24) | Flyway tables with a partial unique index; paginated queries; file-mode indexed maps | 3.1 | L | Removes whole-document rewrites and O(N×M) scans | Medium (data migration) | Migration tests from existing JSON documents; B-6 |
| 4.2 | Audit write path (AUD-09, AUD-20, AUD-21) | Persistent channel with group commit; ordered emitter thread; cached FileStore | 2.10 | M | Higher audit throughput; sign-in latency independent of stdout | Medium | B-2: audited-write throughput at least the baseline; ordering tests |
| 4.3 | Route-level code splitting (FE-07) + nginx compression (FE-18) | `lazy()` route groups, vendor chunk, chunk-error reload; verify and fix `gzip_types` | — | M | Smaller initial download for non-admin users; vendor cached across deploys | Low–Medium | Build report shows the chunks; Playwright LCP before and after (B-9); a11y e2e passes |
| 4.4 | Client/server validation parity (FE-04, FE-12, ENT-22) | Shared fixture tests in both engines; server-side lint for patterns; DN parser fixes + tests | — | M | Consistent validation | Medium | Parity fixture tests green in Vitest and JUnit |
| 4.5 | Java dependency scanning | Add an OWASP dependency-check or `trivy fs` step for `backend/` in CI (images are already scanned) | — | S | Visibility of Java CVEs before image build | Low | CI job reports findings |
| 4.6 | JVM and runtime flags (INF-04) | `-XX:+ExitOnOutOfMemoryError` in Docker, Helm and systemd; `MemoryMax=` in the native unit | — | S | Clean restart on OOM instead of a half-alive JVM | Low | OOM test in a container shows a restart |
| 4.7 | License clock guard (LIC-01) | DB-clock ratchet with bounded raise; audited admin reset; gauge and banner (vendor library: coordinate with its owner) | — | M | No permanent READ_ONLY after a clock fault | Medium | Clock-jump unit tests |

## Phase 5: Lower-priority technical debt

| # | Items | Effort | Notes |
|---|---|---|---|
| 5.1 | ENT-13, ENT-17, MET-10/ENT-19, MET-16, ANA-05, ANA-07, ANA-08, GRP-11, GRP-22, DB-02, DB-03, AUD-19, JOB-08 | M total | Small efficiency fixes. Verify DB-02 indexes with `EXPLAIN (ANALYZE)` on a populated test DB before adding them |
| 5.2 | ENT-15 (`Locale.ROOT` everywhere + ArchUnit rule), ENT-16, ENT-18, ENT-20, ENT-21, GRP-16, GRP-17, GRP-19, MET-12, MET-13, SEC-08, SEC-11, SEC-12, SEC-13, SEC-17 | M total | Correctness edge cases |
| 5.3 | FE-09, FE-10, FE-11, FE-14, FE-15, FE-17, polling consolidation (duplicate `/api/info` and `/api/license` on first load) | S–M total | UX polish |
| 5.4 | INF-06 (demo server writes into `backend/data`), INF-07, INF-08, MET-17, MET-18, ANA-10, HOOK-07, AUD-22, SEC-18 items, GRP-26, INF-09, INF-10 | S each | Documentation and process |

## Suggested first implementation batches (after approval)

1. **Batch A (Phase 1 quick wins, low risk, about 2–3 days):** 1.2, 1.5, 1.7, 1.9, 1.10, 2.1. These are all small and independently testable, and four of them (1.2, 1.7, 1.9, 2.1) were confirmed at runtime or in tests.
2. **Batch B (Phase 1 core, about 4–6 days):** 1.1, 1.3, 1.4, 1.6, 1.8.
3. **Batch C (Phase 2 performance):** 2.2, 2.3, 2.5, 2.6, 2.7, with B-1, B-4, B-5 and B-7 benchmark comparisons.

Each batch ends with the same checks that CI runs:
- `cd backend && ./mvnw -B test`, with Docker available so that the 40 PostgreSQL Testcontainers tests run;
- `npm run typecheck`, `npm test -w web` and `npm run build -w web` from the repository root;
- `npm run test:a11y -w web`. Benchmarks are compared against the baselines in PERFORMANCE_REPORT §2.

## Implementation log

### Batch A (2026-12-12)

Each item was implemented with regression tests. Where a test could run against the code before the fix, it was run there first and shown to fail.

| Item | What changed | Deviations from the plan |
|---|---|---|
| 1.2 (AUD-04) | `AccessDenials`: anonymous denials are collapsed per network block (`util/AddressBlocks`: /24 or /64) and reason, whatever the path. The closing event carries `network`, `paths` (up to 5 samples) and `distinctPaths`. With the window map full, new anonymous blocks share one window per reason (`anyAddress`), and refused pull-API tokens share `token\|*`. Path and User-Agent are cut to 512 characters. Signed-in users keep one window per path | `distinctPaths` is exact up to 64 and then flagged `distinctPathsCapped`, so each window stays small (the plan's example said 500). The per-address limiter and nginx `limit_req` are part of 1.3 (Batch B) |
| 1.5 (SEC-02, SEC-04) | New `ldap/DirectoryReachability`: parallel pings, at most one in flight per directory, a 2 s wait per caller, and no new wait for a ping already running longer than that. The readiness indicator rechecks UP results each time and reuses DOWN results for 10 s. `/api/info` reuses any result for 10 s, counted from when the ping ended | Readiness keeps its documented rule, DOWN only when **no** directory answers (the plan said "primary or all"), to preserve behaviour. The `enabled.get(0)` part of SEC-02 was wrong and needed no change (see the correction in SECURITY_REPORT). `/api/admin/directories` (admin only) still pings sequentially |
| 1.7 (FE-01) | `Modal` keeps `onClose` and `dismissible` in refs; the focus effect depends on `open` only | Dedicated tests cover MembersCard and DecisionDialog plus the shared `Modal`; the other dialogs share the same fix |
| 1.9 (BUILD-01) | `web/package.json`: `react-router-dom` `^7.18.5` (locked at 7.18.5, the first fixed release). Lockfile: `ws` 8.23.2 (dev-only, via jsdom) | npm now installs react-router(-dom) under `web/node_modules` instead of the root |
| 1.10 (AUD-05, AUD-07) | `SyslogForwarder`: `SO_TIMEOUT` and keepalive before connecting and before the TLS handshake, and an unsynchronized `abort()`. `AuditForwarder`: a volatile delivery thread checked by the loop (`thread == self`), `stop()` aborts the send in progress and does not wait on `close()` if the thread outlives it. `AuditState.setCursor` only moves forward | Found while testing: `stop()` synchronized on the forwarder, which `SyslogForwarder.send` also locks, so `stop()` could not even begin while a send was stuck. Start and stop now use a separate lock. No watchdog was added: the socket timeouts bound every blocking call |
| 2.1 (JOB-07) | `spring.task.scheduling.pool.size: 4` and `thread-name-prefix: scheduling-` in `application.yml` (override with `SPRING_TASK_SCHEDULING_POOL_SIZE`). The shared-jobs heartbeat (`JobService.syncShared`) runs on its own `jobs-heartbeat` thread, which logs and carries on after any error, as `@Scheduled` did | Scheduled tasks can now run at the same time as each other. They already ran alongside request threads and other replicas, and they use cluster locks |

**Verification** (2026-12-12, in this container; no Docker, so the 40 PostgreSQL Testcontainers tests were skipped and are left to CI):

- **Tests first run against the old code.**
  - `modal-focus.test.tsx`: 4 of 5 failed. The non-dismissible test passes either way.
  - `AuditForwarderTest`: both tests failed.
  - `SyslogForwarderTest.stopReturnsWhileASendIsStuckInTheHandshake`: hung in `stop()` until the 600 s guard ended the run. This is the deadlock described above.
  - The AUD-04 reproduction (500 anonymous POSTs to distinct paths) wrote 500 audit lines (380,390 bytes) before the fix.
- **Backend** (`./mvnw -B -o test`): 495 tests, 0 failures, 0 errors, 40 skipped (Docker only), BUILD SUCCESS. That is 19 more tests than before, and the run used the final code, including the heartbeat error guard. The baseline before Batch A was 476 tests, 0 failures, 40 skipped.
- **Frontend.**
  - `npm run typecheck`: passes.
  - `npm test -w web`: 19 files, 116 tests pass (baseline 111).
  - `npm run build -w web`: passes; the `index` chunk is 665.33 kB (188.20 kB gzip).
- **Dependency gate.** `npm audit --omit=dev --audit-level=high` exits 0. A full `npm audit` reports 0 vulnerabilities.
- **Accessibility e2e** (`web/e2e/a11y.spec.ts`): 66 of 66 pass, light and dark, against the demo server and `vite preview`. The repository pins `@playwright/test` 1.56.1, whose browser build is not installed here, so the run used a scratch copy of `playwright.config.ts` that changes only the Chromium executable path, the output folders and traces (off). The repository config was not changed.
- **Runtime, AUD-04** (demo server, 500 anonymous `POST /api/x<i>` to distinct paths, all 403 `csrf`): 1 audit line (780 bytes) at once, then 1 collapsed event when the window closed: `count` 499, `network` `127.0.0.0/24`, 5 sample paths, `distinctPaths` 64, `distinctPathsCapped` true. Before: 500 lines.
- **Runtime, readiness.** `/readyz` answered 200 in 75 ms with the directory healthy. With a directory that accepts connections and never answers, the new tests assert:
  - single directory: `/readyz` returns 503 in under 4 s, and `/api/info` returns `connected: false` in under 1 s;
  - a second directory that never answers: the portal stays 200 UP with `degraded`, and that directory is DOWN with "No answer within 2000 ms", in under 4 s.

  These are the assertion bounds, inside the 5 s probe timeout. Exact latencies were not recorded, so the plan's 2.5 s and p99 criteria are not shown here.
- **Not verified here.**
  - The shared-database heartbeat thread (`jobs-heartbeat`) under PostgreSQL. `SharedStoreTest` needs Docker, and it calls `syncShared` directly, so the 2 s timing on the new thread is still to be observed (thread dump or job-mirror timestamps on a shared-database deployment).
  - A 60 s task alongside the heartbeat. `SchedulingTest` shows that a blocked scheduled task does not hold up another on the 4-thread pool.
  - Real syslog/TLS collectors.
  - A real Active Directory or OpenLDAP that black-holes traffic. The tests block the in-memory server's root DSE reads instead.


### Batch B (2026-12-12)

Each item was implemented with regression tests. Where a test could run against the code before the fix, it was run there first and shown to fail. No dependency was added: RE2/J (option (a) of 1.1) was not used.

| Item | What changed | Deviations from the plan |
|---|---|---|
| 1.1 (MET-01, MET-02, ENT-07, ANA-06) | New `util/RegexCheck`, a small parser behind `SafeRegex.compile`. It refuses repetition counts above 1000. It also refuses a repeated part that can match without reading a character, and patterns with more than 16 ways of matching nothing. Back-references, nested classes, the comments flag and a few rare constructs are refused with a reason. What compiles is the checked, canonical form. `SafeRegex` has a 4 096-character input limit and a 50 ms budget per match. A pattern too deep for the engine's stack fails as a limit (`TooComplexException`), not as a `StackOverflowError`. Metrics: each chart's regex matches share a 2 s budget (`ValueTransform`). A job stops at its next checkpoint after `JOBS_METRICS_TIMEOUT_MINUTES` (default 10). Cancellation and the time limit are checked every 32 entries. Each user has at most half the metrics threads, and their other jobs wait in a per-user queue. Forms: `FormValidator` compiles each pattern once (bounded cache) and the drop-down value set once per check. `FormLinter` refuses new patterns the checks refuse. Analyses report values that hit a limit as "could not be checked" | The plan said "refuse quantified empty-matchable groups". A structural check was needed because a simple scan missed cases (alternations of empty choices, lookarounds). Patterns stored before the change (form fields) are compiled as written and logged once. They still have the budget and input limit, so existing forms keep working. A user's extra metrics jobs wait their turn rather than getting a 429. The 2 s budget is per chart, not per widget type. Unbounded lookbehind is still allowed, as Java bounds it itself |
| 1.3 (SEC-01, SEC-03) | New `service/SignInLimiter`: a per-address token bucket (`LOGIN_RATE_LIMIT_PER_MINUTE`, default 30, 0 turns it off) on `/api/auth/login`, `/x509`, `/consent` and the certificate auto sign-in in `/api/auth/me`. IPv6 is counted by /64. Uses `ApiRateLimiter`, so it is shared through the database when the store is shared. A refusal is 429 with `Retry-After`. It is audited once per window per network and method (`AccessDenials.signInRefused`). An hourly warning fires when a private address hits the limit, which suggests `WEB_TRUSTED_PROXIES` is missing. `AuthService`: invalid user names and passwords are refused before anything is counted. The lockout key uses NFKC + `Locale.ROOT`. "Too many failed attempts" is audited once per lockout. `LoginThrottle`: keys are SHA-256 hashed and capped at 50 000; expired counts are dropped first. nginx: `limit_req` on the three sign-in paths (`WEB_SIGN_IN_LIMIT_PER_MINUTE`, default 60, 0 turns it off), answering the API's JSON 429. Helm values (with schema), docker-compose and READMEs updated | The per-address bucket is the "second counter per address across usernames"; there is no separate failure counter per address. The per-account progressive delay was **not** implemented: the existing per (address, user) lockout stays. Consent has its own bucket, so reading the banner never uses up sign-in attempts. nginx allows twice the API's rate, so the API's message and audit normally apply first. The proxy warning comes at runtime, when it applies, not at startup. The test profile sets the limit to 0, and `SignInLimitTest` turns it on |
| 1.4 (ENT-01) | `LdapDirectory`: a longer list of binary attributes (photos, certificates, CRLs, `objectGUID`, `objectSid`, ...). New `LdapDirectory.modification(...)` and `decode(...)` turn base64 into bytes for those attributes, and `add()` decodes them too. `EntryService`: binary field values are checked and made canonical in `validate()`, so line wrapping alone is not a change and invalid base64 is a 400 with the field named. Replace, add and delete of values (and LDIF import, which goes through them) write the bytes | Binary attributes are recognized from the list, not from schema syntax OIDs. `LdapDirectory.modify` and `modifyValues` still take raw bytes (callers and tests pass bytes), and the service decodes before calling them. Values already stored as base64 text are not repaired: an administrator has to re-upload them |
| 1.6 (ENT-02) | `EntryService.findSelf`: before matching by an attribute other than the DN, it checks whether the user can change that attribute on their own entry through another, writable definition. That means the same directory, their entry in its base, scope and filter, a form field for the attribute writable on update, and WRITE access. If so, self-service in that definition answers 403 with a message naming both definitions and suggesting the DN or `entryUUID` | A user with WRITE on the self-service definition itself is not refused (they can edit those entries anyway). If the directory cannot say whether the entry is in the other definition, the user is refused (fails closed), with a debug log |
| 1.8 (GRP-02) | `GroupService.privileged(dn)`: the `ADMIN_GROUPS` of every directory, plus SSO admin groups given as DNs. On such a group, only an administrator or someone with WRITE on the definition can approve a request (checked before the request is closed, so it stays open), add members (owner, join, bulk), set an end date, change owners, or delete or create the group as a container owner. Others get 403. These groups are never shown as open, and the group page does not offer owner changes or deletion to those refused. A startup warning is logged when an open-group filter matches an administrators' group | Asking to join is still allowed (an administrator can decide). Editors of the definition are exempt, as they can already change the group in the directory editor. Removing members (leave, expiry, owner removal) is not guarded. **Found while implementing:** an owner of the groups' unit could delete the administrators' group and create it again with themselves as a member. That is now refused too. The configuration warning is logged at startup, not shown in the admin UI |

**Verification** (2026-12-12, in this container; no Docker, so the 40 PostgreSQL Testcontainers tests were skipped and are left to CI):

- **Tests first run against the old code.**
  - `MetricsTest.aPatternThatWouldPinAMetricsThreadIsRefusedAndChartsCarryOn` failed: the pattern was accepted and pinned a thread.
  - `EntryChangesTest.binaryValuesAreWrittenAsTheBytesTheirBase64Encodes` failed: the directory stored the base64 text (`/9j/4AAQ...`) instead of the bytes.
  - `SelfMatchTakeoverTest.aUserWhoCanChangeTheMatchedAttributeElsewhereIsNotMatchedByIt` failed: the other person's entry was listed as the user's own.
  - `GroupsTest.anAdministratorsGroupIsNeverJoinedOrGrantedThroughGroupAccess` failed: the admin group was shown as open.
  - The sign-in tests were not run against the old code; the audit had already reproduced that behaviour (SEC-01).
- **Backend** (`./mvnw -B -o test`): 526 tests, 0 failures, 0 errors, 40 skipped (Docker only), BUILD SUCCESS. That is 31 more tests than after Batch A (495).
- **nginx** (`nginx` 1.24 installed in the container, templates rendered by `web/nginx/entrypoint.sh`): `nginx -t` passes for limits 60, 0 and `007`, and for the mTLS template. Against a stub API with the limit at 3:
  - four sign-ins got 200, then 429 with the JSON body and the usual security headers;
  - `/api/auth/x509` was limited too;
  - `/api/auth/me`, sign-out and other API calls were not limited;
  - the nested location kept the parent's header handling (`Forwarded` dropped, the certificate header cleared, the proxy secret set).
  - `shellcheck -S warning entrypoint.sh` passes.
- **Helm** (3.16.4): `helm lint` passes. `helm template` renders `LOGIN_RATE_LIMIT_PER_MINUTE` and `WEB_SIGN_IN_LIMIT_PER_MINUTE`; the schema refuses negative values; every `ci/*.yaml` renders.
- **Runtime, B-10** (demo server, `A11yDemoServer`; 4 hostile evaluate requests from a reader, then 1 benign one from an administrator): each hostile widget was refused in 7–78 ms with "Repetition counts above 1000 are not allowed", the benign count answered in 15 ms, and the server process was at 0.0% CPU afterwards. Before: the benign job stayed queued for over 15 s with 4 threads at about 90–100% CPU. `(?:(?:\z){1000}){1000}`, chained `(?:$|$)` groups and `(a*)*b` were refused too, and `@(.*)` gave the expected `example.com` row.
- **Runtime, B-12** (same server, `LOGIN_RATE_LIMIT_PER_MINUTE=30`):
  - 300 sign-ins with distinct names: 30 × 401, 270 × 429 (`Retry-After: 2`), +31 audit lines in 0.99 s. Before: 300 × 401 and +300 lines.
  - 200 sign-ins for one name: 1 × 401, 199 × 429, +1 line. Before: +201 lines.
  - When the 60 s window closed, one collapsed `auth.login` event recorded the 468 refusals.
  - The throttle's map size was not measured at runtime; `LoginThrottleTest` covers the cap.
- **Frontend:** not changed in Batch B (the web image changed only in its nginx configuration), so the frontend suites were not run again.
- **Not verified here.**
  - The rate limiter in shared-database mode (`dsp_rate_limit`) with several replicas. It needs PostgreSQL; `ApiRateLimiter`'s shared path is unchanged and covered by the Docker tests in CI.
  - The web image build with the real nginx base image (CI builds it).
  - Binary attributes against a real Active Directory (`objectGUID`, `thumbnailPhoto`) or OpenLDAP (`userCertificate;binary`). The tests use the in-memory server.
  - Metrics timings on production-sized directories. The 2 s, 50 ms and 10-minute limits are settings, not measured optimums.
