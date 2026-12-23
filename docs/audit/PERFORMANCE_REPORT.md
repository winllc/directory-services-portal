# Performance, Scalability, Memory and Concurrency Report

Audit date: 2026-12-12, revision `5792c26`. Paths are relative to `backend/src/main/java/com/winllc/dsp/` unless they start with `web/`, `deploy/` or `backend/src/main/resources/`. Conventions are as in [BUG_REPORT.md](BUG_REPORT.md).

**Remediation status:** the findings below describe revision `5792c26`. Batch A fixed AUD-05 and JOB-07. Batch B fixed MET-02 and ANA-06, and the MET-01 hang that MET-02 builds on. Batch C fixed ENT-06, MET-14, HOOK-01, AUD-01, AUD-06 and AUD-15, and addressed AUD-02 (newest pages no longer read the whole history), AUD-03 (early stop, no index), ENT-08 (performance side, for pages after the first) and AUD-16 (single integrity check only). Batch D fixed GRP-01, GRP-14, ENT-03, GRP-12, ANA-03 (the lookups; ANA-02's memory side remains), MET-03, MET-05, MET-08 and MET-09, and capped MET-04 at 20,000 distinct values per chart. Batch F fixed HOOK-02, HOOK-06, JOB-04, ANA-01 and ANA-02 (the memory side), and addressed JOB-02 (a saved run's job keeps its summary, and each user one finished draft result; no byte budget). Batch G (item 2.4) completed ENT-08: each list page is one directory search for its own entries, sorted by the directory where it can, otherwise by the portal up to 10,000 matches; this costs throughput against the old 1,000-entry read (B-1 after Batch G), and the cap is the setting that trades it back. It also fixed paged scans stopping at about half their limit on OpenLDAP. Batch J fixed DB-01 (statement, idle-transaction and socket timeouts, 30 s / 60 s / 45 s by default), CLU-03 (keepalives free a vanished instance's locks in about a minute; measured 60 s against more than 181 s), JOB-01, CLU-01, LIC-02, LIC-03 and AUD-08 (waiting audit writers share one connection; a held lock fails an append in 5 s). Batch K fixed AUD-13 (the audit conversion and import run after the server is live, commit every 10,000 events and carry on after a stop; with 2,000,000 events the server was live after 7.6 s instead of 40.2 s, and the conversion holds one month at a time), AUD-14 (`{host}` in the audit file path; the chart refuses a shared file without it when two API pods can run at once) and INF-05 (a 5 s `preStop` sleep in both deployments with longer grace periods, and nginx stopped with `SIGQUIT` so that requests in flight finish). Batch L fixed INF-04: `-XX:+ExitOnOutOfMemoryError` in the API image, the Helm chart (unless `api.javaOpts` says otherwise) and the systemd unit, which also caps the whole service at `MemoryMax=90%` of the host; no heap dump by default. Batch M fixed AUD-09 and AUD-21. In file mode, concurrent audit writers now share one sync on the open month file. At 16 threads on this disk that gave 22,000 events/s against 7,200 before; with a modelled 2 ms sync, 3,300 against 387 (B-2, on the store). The free-space check asks the audit directory's own file system. Batch N fixed FE-07 and FE-18. The administration and metrics pages are fetched when first opened, so the JavaScript a user's first page loads went from 191.6 kB to 148.1 kB gzip. Through nginx, in a throttled Chromium, it went from 230.0 kB to 149.4 kB on the network, and the home page was ready in 4.10 s instead of 4.53 s (B-9). An administration page opened first is ready about 0.26 s later, because its own chunk is one more round trip. Compression was already on for scripts with upstream nginx's MIME table; it now runs at level 5, and hashed files are sent with `immutable`. Batch O fixed GRP-03, GRP-24 and GRP-13/CLU-05. With 20,000 end dates in a file, adding 1,000 took 150–191 ms instead of 37.2 s, and clearing 5,000 members took 60–72 ms instead of 156.5 s (B-6). With the shared database, access requests are rows of a table: an add took about 5 ms instead of 97 ms with 5,050 requests kept, a decision about 3–4 ms instead of 77 ms. Reading the open requests became a query, 0.4–0.8 ms against 0.25 ms from memory. Batch Q (item 5.1) fixed DB-02, DB-03, JOB-08, GRP-11, GRP-22, MET-10/ENT-19, MET-16, ANA-05, ANA-07, ENT-13, ENT-17 and AUD-19. With 20,006 jobs in a local PostgreSQL, the job queries every replica runs every 2 s took 0.007–0.19 ms instead of 7.7–17.5 ms; access checks for a list of 30 directories, for a user in 300 groups, 0.75 ms instead of 62 ms; one member change in a 5,000-member group 42–51 ms instead of 63–67 ms. AUD-19 was partly wrong: Splunk batches already shared one connection, except with `insecure`, which made a new TLS context per batch. ANA-08 was not changed: the proposed search without lower-case copies was measured slower. Batch R (item 5.3) fixed FE-11 and FE-14. With the schema at 1,500 attribute types and 280 object classes and the CPU slowed 4×, a keystroke in the schema filter took a median of 32–72 ms over 9 runs, against 80–104 ms over 6 before, and long tasks while typing fell from 509–698 ms to 0–280 ms; the slowest keystroke varied too much between runs to compare (B-13). Moving a chart in the dashboard editor no longer asks for every chart again. The duplicate first-load requests were not reproduced (correction under API GETs per full page load). Batch S (item 5.4) added random spacing to webhook retries (HOOK-07), so deliveries that failed together are no longer all retried in the same second. Each fix has regression tests; see the Implementation log in [REMEDIATION_PLAN.md](REMEDIATION_PLAN.md). The measurements in this report were taken before those fixes. B-1 and B-3 were repeated after Batch C, B-4 and B-5 were measured in tests after Batch D, B-7b and B-8 after Batch F, B-1 again after Batch G (also against a local OpenLDAP 2.6), B-9 before and after Batch N, B-6 and the request store before and after Batch O, B-4's member change before and after Batch Q, and B-13 (new) before and after Batch R; the results are in that log and in TESTING_AND_BENCHMARK_PLAN §3.3.

**Important:** every number in this report was measured in this audit's environment, which is described in §1, or is marked as an estimate or hypothesis. No number is extrapolated into a promised improvement.

**Second pass (2026-12-22):** the audit was run again on revision `2d1cf59` (release `v0.0.15`), after all the batches below were merged. Its results are in the "Second pass" section of this document; several first-pass fixes were found incomplete (see REMEDIATION_PLAN.md, "First-pass items re-opened by the second pass").

## 1. Measurement environment and its limits

| Item | Value |
|---|---|
| Host | Cloud container, 4 vCPU, 16 GB RAM, Linux 6.18 |
| JVM | OpenJDK 21.0.13. The demo server ran under `spring-boot:test-run` with `-Xmx1g` and **`-XX:TieredStopAtLevel=1` (C1 JIT only, set by the Maven plugin)**, plus JFR (`settings=profile`) and GC logging |
| Directory | The **embedded UnboundID InMemoryDirectoryServer in the same JVM** (`A11yDemoServer`, `portal.directory-mode=memory`), seeded with demo data plus about 27,500 synthetic people imported through the portal's CSV import |
| Persistence | File mode (`DATA_DIR`), no PostgreSQL. **Docker is unavailable, so the 40 PostgreSQL Testcontainers tests and all shared-DB (multi-replica) behaviour could not be run** |
| Load tool | Python `http.client` thread pool (no k6, JMeter or Gatling available offline). Scripts are in TESTING_AND_BENCHMARK_PLAN |
| Browser | Playwright 1.56.1 Chromium (headless) against `vite preview` + the demo API |

Consequences:
- Absolute latencies are pessimistic: C1-only code, and directory CPU charged to the same process.
- The embedded directory's simple-paged-results implementation is very slow on large result sets: scanning 27,529 entries took 13,585 ms with pageSize 500 (56 pages), 1,583 ms with pageSize 5000, and 426 ms unpaged.

  That slowness is a test artifact and is **not** reported as a portal defect. It dominates the metrics recount numbers (27 s), so those numbers are not used to judge the portal.

## 2. Measurements (baseline)

### 2.1 Backend HTTP latency (demo server, file mode)

| Endpoint | Concurrency | Throughput | p50 | p95 | p99 | Notes |
|---|---|---|---|---|---|---|
| `GET /api/directories/def-staff/entries?page=1&pageSize=50` (20k entries) | 1 | — | 144–183 ms | ~215 ms | — | Reads up to 1000 entries per call (ENT-08) |
| same | 8 | 27.9 req/s | 280 ms | 401 ms | — | CPU bound |
| same | 32 | 25.3 req/s | 1,251 ms | 1,631 ms | 2,011 ms | Saturated; throughput does not grow with concurrency |
| `GET /api/auth/me` | 32 | 1,744 req/s | 15 ms | — | — | Session + JSON only |
| `GET /api/definitions` | 32 | 1,605 req/s | 16 ms | — | — | Permission evaluation |
| Audit search, newest page, 12,645 events (16.9 MB) | 1 | — | 792 ms | — | — | Linear scan + JSON parse per line (AUD-02) |
| Audit search, newest page, 27,652 events (37.3 MB) | 1 | — | 1,708 ms | — | — | ~2.2× the events, ~2.2× the time |
| Audit free-text `q` search | 1 | — | 641 ms → 1,450 ms | — | — | 12.6k → 27.7k events |
| Sign-in during 4 concurrent audit searches | 1 | — | 221 ms → 399 ms | — | — | CPU contention, not lock waits |
| Metrics summary (cache hit) | 1 | — | 2–6 ms | — | — | |
| Metrics recount (`refresh=true`), ~55k entries | 1 | — | ~27 s | — | — | Dominated by the embedded-server paging artifact (§1) |
| CSV import 5,000 rows | 1 | ~250–300 entries/s | 17–20 s per file | — | — | In-memory directory |
| Anonymous `POST /api/x<i>` without CSRF header | 1 (sequential) | 413 req/s | — | — | — | Each produced one audit event (AUD-04) |
| Anonymous `POST /api/auth/login` (distinct usernames) | 1 (sequential) | ~7 req/s | — | — | — | Each produced one audit event (SEC-01) |

### 2.2 CPU profile (JFR, list endpoint at 32 users)

| Share | Where |
|---|---|
| 64.8% | Embedded LDAP server (filter evaluation; top self frame `CaseIgnoreStringMatchingRule.normalizeInternal` at 22.5%) |
| 18.9% | Portal code (`EntryService.list` sort and sanitize, DN handling) |
| 13.5% | Tomcat, Jackson serialization |
| 2.9% | Audit |

### 2.3 Memory and GC

- G1 with a 1 GB heap: about 1,000 young pauses in 13 minutes of mixed load.
  - Maximum pause 10 ms; 0 full GCs; 5.4 s total pause time.
  - Live set after GC about 281 MB, including the 55k entries held by the embedded directory.
  - No growth trend was seen during the session.
- Browser: 150 client-side navigations across all main pages gave a JS heap of 7.6 → 7.7 → 7.3 MB (after GC). No detached-listener growth, and no console errors.

### 2.4 Threads and pools (thread dump)

| Pool | Size | Observation |
|---|---|---|
| Spring `@Scheduled` | **1 thread** (`scheduling-1`) for 11 scheduled methods | No `spring.task.scheduling.pool.size`; Spring Boot 4.1.1 defaults to 1 (JOB-07) |
| `jobs-metrics-*` | 4 | Fixed pool, unbounded `LinkedBlockingQueue` |
| `jobs-analysis-*` | 2 | Same |
| `dsp-webhooks` | 1 | Sender |
| Tomcat | 200 max | Default |
| LDAP pool | 10 per directory | **Churn confirmed:** during 10 s at 32 users, connection ids went from 78 to 273 (≈195 extra connections opened and closed) while the pool stayed at 10 (ENT-06) |

### 2.5 Frontend

| Metric | Value |
|---|---|
| JS bundle | One chunk: 665.23 kB raw / 188.16 kB gzip (Vite warns: over 500 kB) |
| CSS | 48.99 kB / 10.41 kB gzip |
| API GETs per full page load | 10–12. The 8 shell queries are info, auth/me, license, jobs, definitions, groups/directories, sponsored and request summary. The first load after sign-in fetches `/api/info` and `/api/license` twice each. **Correction (Batch R):** not reproduced with the production build of this revision or of the current one; each is asked for once after sign-in, and `/api/info` once more, anonymously, on the sign-in page. The count was probably taken on the development server (`StrictMode`; not verified) |
| `/admin/audit` until network idle | 2.2 s (backend audit search) |
| Polling | `/api/jobs` every 15 s idle and 1.5 s while a job is active, **also in hidden tabs**; request summary every 60 s; license every 5 min; audit every 30 s (license and audit pause in hidden tabs) |

### 2.6 Not measured (with reproducible instructions in TESTING_AND_BENCHMARK_PLAN)

- Multi-replica and PostgreSQL behaviour (no Docker): CLU-*, DB-*, JOB-01/04/07 cluster effects, AUD-03, AUD-08, AUD-15, LIC-03.
- Real AD or OpenLDAP: server-side size limits, ranged retrieval, LDAPS handshake cost of pool churn, SSS/VLV.
- C2-compiled steady-state throughput, k6 p99 at sustained load, Lighthouse, LCP and INP. Lighthouse is not installed; Playwright navigation timings are given instead.

---

## 3. High-severity performance and scalability findings (full format)

MET-01 (Critical: a regex that never ends pins the metrics threads) is described in full in [SECURITY_REPORT.md](SECURITY_REPORT.md), because any authenticated reader can trigger it. It is also the most severe resource-exhaustion issue in this report.

### ENT-03: DN drop-down validation makes one LDAP round trip per value, sequentially

1. **ID:** ENT-03
2. **Title:** `DirectoryOptions.lookup` resolves each DN value with its own BASE search, one after another, on the request thread
3. **Category:** Performance / LDAP N+1
4. **Severity:** High
5. **Confidence:** Confirmed (code); latency not measured on a real directory.
6. **Location:** `service/DirectoryOptions.java:191-214`. Callers in `service/EntryService.java:514-541` (`resolveOptions`, up to 5000 values), `:899` (bulk member changes, up to 5000), and the option-label endpoint (200 per GET, available to any READ user).
7. **Component:** `DirectoryOptions.lookup`
8. **Description:** Saving a group whose `member` field is a DN drop-down validates every member with one `search(dn, BASE, filter, 1, attrs)`.
9. **Root cause:** Values are looked up one at a time instead of in a batch.
10. **Reproduce:** Edit a group with 5,000 members and change one; count LDAP operations with the SDK's `LDAPConnectionPoolStatistics`, or enable access logging on the directory server.
11. **Execution path:** `PUT /api/directories/{id}/entry` → `EntryService.update` → `validate` → `resolveOptions` → `DirectoryOptions.lookup` → 5000 × `LdapDirectory.search`
12. **Impact:** At an estimated 1–10 ms per round trip, that is 5–50 s per save, holding a Tomcat thread and a pooled LDAP connection, with a likely nginx `proxy_read_timeout` (120 s) failure on WAN links.
13. **Under load:** O(members) per save. Concurrent saves of large groups exhaust the LDAP pool, which leads to the overflow churn in ENT-06.
14. **Excerpt:**
    ```java
    for (String v : wanted) {
      ...
      hit = directory.search(v, SearchScope.BASE, base, 1, attributes(src)).entries();
    ```
15. **Remediation:** Group values by parent DN. For each parent, run one ONE-level search with an OR of RDN equality filters (chunks of about 100–200), then match results by normalized DN. If entries can sit at different depths, use bounded parallelism (for example 8 concurrent lookups) as a fallback.
16. **Proposed change:** `lookup()` → `Map<String parent, List<RDN>>` → `search(parent, ONE, and(base, or(rdn equality...)), chunk.size(), attrs)`.
17. **Effort:** M
18. **Regression risk:** Medium. RDN escaping and multi-valued RDNs need care.
19. **Validation:** A test with an operation interceptor on InMemoryDirectoryServer, asserting at most 10 searches for 1000 DNs. Benchmark B-4.
20. **Evidence:** Code. Related: GRP-12 (member CSV export does one call per member) and ANA-03 (5000 sequential dnExists lookups) share the root cause.

### ENT-08: Entry list reads 1000 entries to show 25 (performance side)

Fully described in BUG_REPORT (ENT-08). Performance facts (measured):
- Each page, sort or search change re-reads up to 1000 entries and sorts them in memory, a 40× amplification for the default `pageSize=25`.
- 32 concurrent users gave 25.3 req/s with p50 1,251 ms and p99 2,011 ms. In this environment 64.8% of the CPU went to the directory.
- Free-text search ANDs a substring filter for every term (up to 5) across up to 20 attributes, with no minimum length. A 1-character query forces a near-full scan on the directory server (`EntryService.java:352-365`).
- **Quick win (S):** require at least 2–3 characters per term, and cache the sorted DN list per (session, definition, q, sort) for 30–60 s.

### ENT-06: The LDAP connection pool churns connections and has no health check, age limit or wait bound (Medium, Confirmed at runtime)

- **Location:** `ldap/LdapDirectory.java:145-147, 255-262, 380-416`.
- **Root cause:** `new LDAPConnectionPool(serverSet, bind, 1, poolSize)` keeps UnboundID's defaults:
  - `createIfNecessary=true`: when all 10 connections are busy, each extra request opens a new connection (TCP + TLS + bind) and closes it afterwards.
  - `maxWaitTimeMillis=0`.
  - No health check and `maxConnectionAge=0`: AD drops idle connections after 900 s. Pool operations retry, but `scan()` takes a raw `getConnection()` and does not retry, so the first export or analysis after an idle period fails with 503.
  - `abandonOnTimeout=false`. The paged-search cookie is not released when a scan stops early (MET-14).
- **Measured:** about 195 extra connections in 10 s at 32 users.
- **Fix:**
  - `setCreateIfNecessary(false)` and `setMaxWaitTimeMillis(timeout)`.
  - `setHealthCheck(new GetEntryLDAPConnectionPoolHealthCheck("", timeout, false, true, false, true, false))` and `setMaxConnectionAgeMillis(600_000)`.
  - `setAbandonOnTimeout(true)`; response timeout = server time limit + 2 s.
  - Retry `scan()` once when nothing has been delivered yet.
  - Export pool statistics as Micrometer gauges.
- **Effort / risk:** M / Medium. The pool size becomes a real cap, so size it, and document `LDAP_POOL_SIZE`.
- **Validation:** Benchmark B-1 with a 32-user load; the server's connection-id delta should equal the pool size.

### GRP-01: Group search makes up to 100 sequential governance HTTP lookups per definition

1. **ID:** GRP-01
2. **Title:** Governed mode: each group search result calls `governanceAllows()`, which is a blocking HTTP lookup with 10 s connect and 10 s request timeouts, and failures are not cached
3. **Category:** Performance / availability / external dependency
4. **Severity:** High
5. **Confidence:** Confirmed (code)
6. **Location:** `groups/GroupService.java:474` (loop), `:233-244` (`governanceAllows`); `groups/GovernanceClient.java:31-32` (TTL 5 min, TIMEOUT 10 s), `:46` (unbounded `ConcurrentHashMap` cache), `:106-115` (only successes are cached)
7. **Component:** `GroupService.list`, `GovernanceClient.lookup`
8. **Description:** For every non-member group in the up-to-100 displayed results, `list()` calls `governance.lookup(system, dn)`. When the console is slow or down, every search costs up to 100 × 10 s, and every debounced keystroke in the UI starts a new search.
9. **Root cause:** Per-row remote calls in a list endpoint, with no negative caching, circuit breaker or overall time budget.
10. **Reproduce:** Point the governance base URL at a host that accepts TCP but never answers (or a stub that sleeps 15 s), then open `/groups` and type a query.
11. **Execution path:** `GroupsPage` (300 ms debounce) → `GET /api/groups?q=` → `GroupService.list` → for each definition: 3 × `dnsMatching` (1000-DN scans), `searchInNamespace` (100), and then, for each result, `governanceAllows` → `HttpClient.send`.
12. **Impact:** A slow console makes group search hang. A few dozen users typing can tie up Tomcat's 200 threads, so the whole application stops responding.
13. **Under load:** Threads blocked ≈ users × in-flight searches, each held for up to 1,000 s in the worst case.
14. **Excerpt:**
    ```java
    boolean takesRequests = (requestable == null || requestable.contains(key)) && (isMember || governanceAllows(def, e.dn()));
    ...
    return governance.lookup(system, dn).requestable();
    ```
15. **Remediation:**
    - Do not call governance from `list()`. Show "request" and resolve requestability on the detail page or on click, or use one bulk lookup if the console offers it.
    - Add a negative cache (for example 60 s), a circuit breaker (open after N failures), shorter timeouts (about 2 s connect, 4 s request), and a bounded LRU cache.
16. **Proposed change:** Replace `governanceAllows(def, e.dn())` in `list()` with the cached value only (`governance.cachedRequestable(system, dn).orElse(null)`), and compute it on demand in `detail()`.
17. **Effort:** M
18. **Regression risk:** Low–Medium. The search list may show an optimistic request button.
19. **Validation:** A stubbed console that sleeps 15 s; `GET /api/groups?q=a` must answer in under 3 s.
20. **Evidence:** Code excerpt (lead re-read). Measured shell: the search path performs 3 DN scans of up to 1000 entries per definition even when governance is off (GRP-14).

### GRP-03: File-mode membership end-date store is O(N×M) with DN parsing, and rewrites the whole file under one lock

1. **ID:** GRP-03
2. **Title:** `MembershipExpiries` in file mode compares every record against every changed member with up to 4 DN parses per comparison, and rewrites the whole JSON file per operation while holding the `SharedJsonList` monitor
3. **Category:** Performance / scalability / lock contention
4. **Severity:** High (file mode, the default single-instance deployment)
5. **Confidence:** Confirmed (code, per the reviewer); not measured
6. **Location:** `groups/MembershipExpiries.java:62-64` (`same()`), `:152-237`; `cluster/SharedJsonList.java:93-117`
7. **Component:** `MembershipExpiries.set/clear/remove`
8. **Description:**
   - `same()` normalizes three DNs (`normal()` parses) on every call.
   - `clear()` evaluates every record against every member, twice.
   - `set()` runs `removeIf` over the whole list for each record.
   - Every change serializes and rewrites the whole file while holding the list's monitor.
   - With 20k records, adding 1,000 members is about 2×10^7 comparisons; deleting a group with 5k records is about 10^8, twice.
9. **Root cause:** A list-of-records data structure with no indexes, plus whole-document persistence.
10. **Reproduce:** Seed 20k end-date records and add 1,000 members with end dates; time the request.
11. **Execution path:** Group access approve, join or end-date change → `MembershipExpiries` → `SharedJsonList.change` → file rewrite.
12. **Impact:** Seconds to minutes per operation, and all group-access operations serialize behind one monitor.
13. **Under load:** Quadratic in records × members.
14. **Excerpt:**
    ```java
    boolean same(String definition, String group, String value) {
      return definitionId.equals(definition) && normal(groupDn).equals(normal(group)) && normal(member).equals(normal(value));
    }
    ```
15. **Remediation:** Key records by a hash id (as the DB path already does), and keep in-memory maps by id and by (definition, group). Normalize DNs once when storing. Batch removals.
16. **Proposed change:** Store `normalizedGroup` and `normalizedMember` in `Expiry`, and keep a `Map<String key, Expiry>` index beside the list.
17. **Effort:** M
18. **Regression risk:** Medium (data migration of the file format, which needs a backward-compatible reader).
19. **Validation:** Benchmark B-6 (20k records, 1,000-member add) under 1 s, with identical results before and after.
20. **Evidence:** Code (reviewer). The lead verified the `same()` excerpt.

### HOOK-01: Webhook fan-out runs a quadratic member diff inside the audit transaction

1. **ID:** HOOK-01
2. **Title:** `WebhookService.events()` diffs member lists with nested `noneMatch` and two DN parses per comparison, inside the audit transaction that holds the cluster-wide audit lock
3. **Category:** Performance / lock contention
4. **Severity:** High
5. **Confidence:** High confidence. The code was verified by the lead; runtime was not measured.
6. **Location:** `webhooks/WebhookService.java:412-457` (`events`), `:241-283` (`queue` inside a savepoint); `audit/JdbcAuditStore.java:141-167` (`append` takes the advisory lock, then runs `alongside`)
7. **Component:** `WebhookService.queue/events`, `JdbcAuditStore.append`
8. **Description:** When at least one webhook is enabled, every entry change computes `group.membership_changed` events by comparing each `after` value against every `before` value (and the reverse), with `Dns.equal` parsing both DNs every time. One INSERT is issued per delivery. All of this runs inside `tx.execute` after `pg_advisory_xact_lock` (shared mode), or inside the audit writer (file mode).
9. **Root cause:** An O(n²) algorithm with expensive comparisons, placed in a critical section.
10. **Reproduce:** Enable one webhook. Bulk change 2,500 adds and 2,500 removes on a 5k-member group (about 12.5M comparisons, each with two DN parses), and meanwhile measure sign-in latency on another replica.
11. **Execution path:** `EntryService.update` / `changeValues` → `AuditLog.record(alongside=webhooks.queue)` → `JdbcAuditStore.append` → `events()`
12. **Impact:** Every audited action cluster-wide (sign-ins, edits) waits for the diff. Waiting threads hold pool connections, so the 10-connection pool runs out (AUD-08).
13. **Under load:** Quadratic in group size, and it serializes the whole cluster.
14. **Excerpt:**
    ```java
    List<String> added = ch.after().stream().filter(v -> ch.before().stream().noneMatch(b -> same(b, v, dn))).toList();
    private static boolean same(String a, String b, boolean dn) { return dn ? Dns.equal(a, b) || a.equalsIgnoreCase(b) : a.equalsIgnoreCase(b); }
    ```
15. **Remediation:**
    - Build `HashSet`s of normalized keys (reuse `EntryService.valueKey`) for an O(n) diff.
    - Compute deliveries before entering the audit transaction; inside it, insert them with one `jdbc.batchUpdate`.
16. **Proposed change:**
    ```java
    Set<String> beforeKeys = ch.before().stream().map(v -> EntryService.valueKey(v, dn)).collect(toSet());
    Set<String> afterKeys = ch.after().stream().map(v -> EntryService.valueKey(v, dn)).collect(toSet());
    ```
    `added` = values of `after` whose key is not in `beforeKeys`, and `removed` the reverse.
17. **Effort:** S–M
18. **Regression risk:** Low
19. **Validation:**
    - Unit test: diff of 10k vs 10k members in under 200 ms, with results identical to the current implementation on random data.
    - Benchmark B-7.
20. **Evidence:** Code excerpt; call site in `queue()` inside `inTransaction` (lead re-read).

### AUD-01: Retention prune holds the audit store's exclusive lock for the whole scan and rewrite

1. **ID:** AUD-01
2. **Title:** `FileAuditStore.prune()` takes the write lock and then scans all prunable files and rewrites the partly expired one. All audited requests (every write takes the read lock), and every search, wait behind it.
3. **Category:** Concurrency / availability
4. **Severity:** High
5. **Confidence:** Confirmed (code; lead re-read). Not timed.
6. **Location:** `audit/FileAuditStore.java:62` (`ReentrantReadWriteLock`, non-fair), `:186-223` (`write` takes `readLock`), `:371-391` (`scanNewestFirst` holds `readLock` for the whole scan), `:585-654` (`prune` holds `writeLock`)
7. **Component:** `FileAuditStore.prune`, `AuditLifecycle` (daily 03:17)
8. **Description:**
   - In a non-fair `ReentrantReadWriteLock`, a waiting writer blocks new readers.
   - Prune first waits for any running search, which can take seconds to minutes (AUD-02). Then it scans and rewrites while every `write()` waits: sign-in, entry changes, access-denied events and SIEM pulls, with no timeout.
   - With retention under one month, the partly expired file is the live month file.
9. **Root cause:** A coarse exclusive lock around long I/O.
10. **Reproduce:**
    1. `ENS_AUDIT_RETENTION_DAYS=7`; about 3M events in the current month.
    2. Start an unfiltered audit search, trigger retention, then sign in. The sign-in hangs until the prune finishes.
11. **Execution path:** `AuditLifecycle` (scheduler) → `AuditLog.prune` → `FileAuditStore.prune`. In parallel: `AuthService.login` → `AuditLog.record` → `FileAuditStore.write` (blocked).
12. **Impact:** A daily application-wide stall of every audited action; minutes long on the first prune after retention is enabled.
13. **Under load:** Stall time grows with the size of the retained history.
14. **Excerpt:**
    ```java
    public Pruned prune(Predicate<Stored> prunable) throws IOException {
      lock.writeLock().lock();
      try {
        long head = headSeq();
        ...
        scanOldestFirst(s -> { ... });
    ```
15. **Remediation:**
    - Snapshot file sizes and positions under the read lock, then scan without any lock.
    - Delete fully expired month files without reading them.
    - Do the partial-file prune in two phases: copy the kept lines from [0, L) without the exclusive lock, then take the write lock only to append [L, size), `force`, and `ATOMIC_MOVE`.
    - Longer term: daily files, so retention becomes a file delete.
16. **Proposed change:** As in item 15. Keep the hash-chain continuity check, `verify()`, unchanged.
17. **Effort:** M
18. **Regression risk:** Medium (audit integrity), covered by the existing chain tests plus concurrent-append tests.
19. **Validation:** Append every 5 ms during a prune and a scan. Maximum append latency should stay under 100 ms, and `verify()` must report the chain intact.
20. **Evidence:** Code (lead re-read). The linear search cost in AUD-02 was measured.

### AUD-02: Every audit search page scans and JSON-parses up to 2M events

1. **ID:** AUD-02
2. **Title:** `AuditSearch.page` keeps scanning after the page is full in order to compute `total`, parsing every line. Every page, filter change or refresh repeats the scan.
3. **Category:** Performance / scalability
4. **Severity:** High
5. **Confidence:** Confirmed (measured linear growth)
6. **Location:** `audit/AuditSearch.java:53-80`; `web/AdminAuditController.java:59-78`; default `ENS_AUDIT_QUERY_MAX_SCAN=2,000,000`; retention default `ENS_AUDIT_RETENTION_DAYS=0` (keep forever)
7. **Component:** `AuditSearch.page`
8. **Description:**
   - Every matching event is counted, and every non-q-filtered line is parsed with Jackson `readTree`, newest first, until the end of the store or the max-scan.
   - Offset paging over a live newest-first stream shifts between requests, so rows are duplicated or skipped.
   - There is no concurrency limit and no deadline. nginx gives 504 at 120 s, and react-query retries twice.
9. **Root cause:** `total` is computed exactly; there is no index; filtering is done in the JVM.
10. **Reproduce (performed):** the newest page took 792 ms at 12,645 events and 1,708 ms at 27,652 events.
11. **Execution path:** `AuditPage` → `GET /api/admin/audit?...&page=` → `AuditSearch.page` → `FileAuditStore.scanNewestFirst` (holds the read lock for the whole scan; see AUD-01)
12. **Impact:**
    - At the measured ~60 µs per event, 1M events means about 60 s per page. Estimated by extrapolation, not measured.
    - Admin audit pages become unusable, and searches block retention (AUD-01).
13. **Under load:** Linear in retained events × concurrent searches. CPU-bound.
14. **Excerpt:**
    ```java
    audit.store().scanNewestFirst(monthFilter(query), s -> {
      if (++scanned[0] > max) { truncated[0] = true; ...; return false; }
      ...
      JsonNode n = parse(s.line());
      if (n == null || !match.test(n)) return true;
      total[0]++;
      if (total[0] > skip && out.size() < pageSize) out.add(n);
      return true;
    });
    ```
15. **Remediation:**
    - Keyset paging (`before=<seq>`): stop at pageSize + 1 and return `hasMore` instead of an exact total.
    - Prefilter raw lines on fields before parsing. The field order in `AuditJson` is fixed, so substring checks such as `"action":"x"` work.
    - `Semaphore(2)` (429 when busy) and a 20 s budget.
    - In JDBC mode, push filters down to SQL (AUD-03).
16. **Proposed change:**
    - Add an optional `before` parameter to `/api/admin/audit`, and keep `page` for compatibility.
    - The UI switches to "Load older".
17. **Effort:** M
18. **Regression risk:** Medium (API and UI paging change; keep the old parameters working).
19. **Validation:** Benchmark B-3. The newest page must not depend on store size: 1M events should give p95 under 300 ms.
20. **Evidence:** Measurements in §2.1.

### AUD-03: The JDBC audit scan with a `from` filter reads the whole table

- **Severity:** High. **Confidence:** Confirmed by code (lead re-read); not run because there is no PostgreSQL.
- **Location:** `audit/JdbcAuditStore.java:184-197`; `db/migration/V1__shared_store.sql:49-54` (no `event_month` index).
- **Root cause:** The month filter is applied in Java with `continue`, so rows outside the window never reach the visitor and do not count toward max-scan. The loop pages down `seq` to the start of the table: 20M rows means about 20k queries and the whole table transferred.
- **Fix:**
  - Pass from and to to SQL (`WHERE seq < ? AND event_month >= ?`).
  - Add migration `V14`: `CREATE INDEX dsp_audit_event_month_seq ON dsp_audit_event(event_month, seq)`.
  - At minimum, stop once a full page of rows is older than `from`.
- **Effort / risk:** S–M / Low.
- **Test:** A Testcontainers test with 100k rows across 12 months; a search with `from` = last month issues at most N queries.

### JOB-01: JobService holds one global lock across DB calls

- **Severity:** High (shared mode). **Confidence:** High; the code was verified by the lead.
- **Location:** `jobs/JobService.java:143-181, 235-299` (`synchronized` `recent`, `list`, `get`, `forTarget`, `start`); `JobMirror.java:88-91, 161-170`.
- **Root cause:** `get()` for a job owned by another replica calls `mirror.find(id, true)`, which reads and deserializes the full `result_json` (tens of MB for analyses) inside `synchronized(this)`. Every job poll (1–1.5 s per tab), findings page and CSV download on that replica waits. MET-11 is the same issue.
- **Fix:**
  - Use a `ConcurrentHashMap` for the jobs.
  - Do mirror I/O outside the lock.
  - `get()` reads status only (`find(id, false)`); results are loaded lazily by the result endpoints, through a size-bounded cache.
- **Effort / risk:** M / Medium.
- **Test:** Two replicas; poll a 30 MB remote result while measuring `/api/jobs` latency on the same replica.

### JOB-02: Finished job results stay in memory 24 h with only a count cap

- **Severity:** High. **Confidence:** High. ANA-04 (analysis copies) is merged here.
- **Location:**
  - `jobs/JobService.java:66-83, 215-229`: `retain` = `JOBS_RETAIN_MINUTES` (1440); `maxJobs` = max(50, cfg), default 500.
  - `web/AdminAnalysisController.java:173-201`
  - `jobs/JobMirror.java:56-64`
- **Root cause:**
  - Draft analysis runs are not deduplicated, so each "Run" keeps the full result, up to `max-issues` (50,000) findings, at about 30–50 MB each for quality analyses and up to about 150 MB for compares.
  - Copies also exist in the result store's 4-entry cache and in `dsp_job.result_json`.
  - The only cap is the number of jobs, not their size.
- **Impact:** An admin iterating 20–30 analysis runs can exhaust the default 1536 Mi container (estimate).
- **Fix:**
  - Store findings in `AnalysisResultStore` keyed by job id, and keep only `withoutFindings()` in the job.
  - Add a byte budget for retained results.
  - Replace a user's previous draft run.
- **Effort / risk:** M / Medium.
- **Test:** 30 consecutive runs on 100k entries; heap after GC stays bounded (benchmark B-8).

### DB-01: No socket, statement or idle-transaction timeouts on the shared database

- **Severity:** High (shared mode). **Confidence:** High; the code was verified by the lead.
- **Location:** `cluster/SharedDatabase.java:56-84`. Only `maximumPoolSize` and `connectionTimeout = 10 s` are set.
- **Root cause:** The PostgreSQL driver defaults to `socketTimeout=0` (wait forever). No `statement_timeout`, no `idle_in_transaction_session_timeout`, no JdbcTemplate query timeout, and no Hikari leak detection. A half-open TCP connection during a failover or network partition blocks threads forever. Several of those threads hold Java monitors (`ConfigStore.refresh`, `SharedJsonList`, `JobService`, `JobMirror`, the single scheduler thread), so the whole replica hangs while liveness still reports UP.
- **Fix:**
  - Set defaults in code that the URL can override: `socketTimeout=30`, `tcpKeepAlive=true`, `options=-c statement_timeout=15000 -c idle_in_transaction_session_timeout=30000`.
  - `JdbcTemplate.setQueryTimeout(15)`.
  - `config.setLeakDetectionThreshold(30_000)`.
  - Document these in the README's High-availability section.
- **Effort / risk:** S / Low–Medium (long-running migrations or prunes need their own, longer timeouts).
- **Test:** Testcontainers + Toxiproxy `timeout` toxic; requests fail within 30 s and the replica recovers.

### AUD-05: Syslog TLS forwarder can hang forever and deadlock shutdown

- **Severity:** High. **Confidence:** High; the code was verified by the lead.
- **Location:** `audit/SyslogForwarder.java:203-223` (`startHandshake()` runs before `setSoTimeout`), `:110`, `:226`; `AuditForwarder.java:80-96`.
- **Root cause:**
  - A peer that accepts TCP but never answers the handshake blocks the forwarder thread forever, inside the synchronized `send()`. Examples: `tls` configured against a plain-TCP port, a stuck load balancer, a network partition.
  - No exception is thrown, so no delivery-failed alert is raised.
  - `deliveredByAll` is pinned, which blocks retention (AUD-11).
  - `stop()`, then `interrupt()`, does not unblock the socket. The synchronized `close()` then blocks Spring shutdown and the leader hand-over.
- **Fix:**
  - `plain.setSoTimeout(t); plain.setKeepAlive(true)` before connecting, and `tls.setSoTimeout(t)` before the handshake.
  - A non-synchronized `abort()` that closes the raw socket, called by `stop()` before `join`.
  - A watchdog that marks a stalled send as failed.
- **Effort / risk:** S / Low.
- **Test:** A server socket that accepts and never writes; `connect()` must throw within `timeoutMillis`, and `stop()` returns within 5 s.

### MET-02: No overall budget for user-controlled work in a metrics job

- **Severity:** High. **Confidence:** Confirmed (code + runtime, together with MET-01).
- **Location:**
  - `util/SafeRegex.java:200, 243`: the budget is 50 ms per *match*.
  - `metrics/MetricEngine.java:124-133`.
  - `jobs/JobContext.java:48-55`: cancellation is checked every 256 entries.
  - `jobs/JobService.java:85-92, 168-173`: per-user limit 5, metrics pool 4.
- **Root cause:**
  - Even with MET-01 fixed, a backtracking pattern that stays just under 50 ms per value costs entries × values × widgets × 50 ms. For example, 100k × 48 × 50 ms is days of CPU.
  - Cancellation is checked only every 256 entries, which can be minutes apart.
  - A single user may hold all 4 metrics threads.
- **Fix:**
  - A total regex budget per widget (for example 2 s) checked in `ValueTransform.apply`, which fails only that widget.
  - A per-job deadline.
  - A cancel check every 32 entries.
  - At most `max(1, threads/2)` running metrics jobs per user.
- **Effort / risk:** M / Low–Medium.

### MET-03: The split-distribution "Other" cell costs folded rows × folded series

- **Severity:** High (CPU exhaustion reachable by any reader). **Confidence:** Confirmed by code (lead re-read).
- **Location:** `metrics/Aggregator.java:199-216`.
- **Root cause:** For the "Other" row and "Other" series, the code loops over every folded row key × every folded series key, and allocates `new long[1]` per lookup. A `uid` distribution split by `mail` on 100k entries is about 10^10 lookups.
- **Fix:** Map row and series keys to column indexes once, iterate only the cells that exist, and sum into a `long[][]`. The cost becomes proportional to the number of cells present. Use one shared zero constant instead of allocating.
- **Effort / risk:** S / Low.
- **Test:** Old and new implementations give the same output on random data; a 50k × 50k benchmark finishes in under 1 s.

### MET-04 / ANA-01 / ANA-02: Memory grows with distinct values and references

| ID | Sev | Conf | Location | Root cause | Fix (effort) |
|---|---|---|---|---|---|
| MET-04 | High | Confirmed | `metrics/Aggregator.java:92-96, 130-149`; `MetricEngine.java:100-117` | Each distribution aggregator keeps every distinct value in `counts`, `labels` and `cells`, roughly 100–200 B each. There can be up to 48 widgets per scan, and duplicate widgets get separate aggregators. 48 × `uid` over 100k entries is an estimated 0.5–1 GB | Merge aggregators with the same `computeKey`; cap distinct values (for example 20k) with an overflow count and warning, or use Space-Saving top-k (M) |
| ANA-01 | High | Confirmed | `analysis/AnalysisService.java:174, 211-242` | Compare keeps every value of up to 50 attribute pairs per entry per source (up to 6 sources), an estimated ~350 MB for 2 × 100k entries. `member` values are unbounded | Keep a 128-bit hash of the normalized values plus a small display sample per attribute; re-read raw values only for differing keys (M) |
| ANA-02 | High | Confirmed | `analysis/AnalysisService.java:409-410, 476-509, 543-580` | `dnExists` and `unique` keep one holder record per value (for example 10k groups × 500 members = 5M records) although only 5000 DNs are ever looked up | Two passes: collect distinct DNs up to the cap, then re-scan and report (M) |

All three are reachable only by administrators (analyses) or readers (metrics). In each case memory grows with directory size, not with request volume.

---

## 4. Medium-severity performance findings

| ID | Title | Location | Root cause → fix | Effort / risk |
|---|---|---|---|---|
| MET-05 | Metrics cache stampede | `metrics/MetricEngine.java:104-113, 265-273`; `JobService.java:143-166` | The cache is filled only after a scan, and dedup is per owner, so N users run identical scans and `refresh=true` bypasses both layers → in-flight `CompletableFuture` map (safe: the key is user-independent and access checks run first); ignore refresh when the cached result is under 10 s old | M / Low |
| MET-06 | Request threads wait 2 s behind an unbounded job queue | `JobService.java:85-92, 107-118` | `newFixedThreadPool` with unbounded queue + `runOrWait` → bounded `ThreadPoolExecutor` with 429; skip the wait when saturated | S–M / Low |
| MET-08 | Timeline builds every period before the 1000 cap | `metrics/Aggregator.java:300-309` | Sentinel dates (1601, 9999) with day buckets give ~3M `LocalDate`s per widget → start at `max(first, last-(keep-1))` and sum earlier counts with `headMap` | S / Low |
| MET-09 | Per-entry timestamp parse builds a `SimpleDateFormat` and takes the JVM-wide `TimeZone.getTimeZone` lock | `metrics/ValueTransform.java:122-127` | → fast path for `...Z` values: `LocalDate.of(y,m,d)` from the first 8 characters | S / Low |
| MET-10 | `DataSources.sizes` grows without bound, keyed by user-supplied filters (= ENT-19) | `service/DataSources.java:49, 150-167` | → bounded LRU (1000) or key by base filter only | S / Low |
| ANA-03 | dnExists makes up to 5000 sequential lookups | `analysis/AnalysisService.java:481-499` | → bounded parallel lookups, or one paged scan of the referenced base into a set; exit all loops at the cap | S–M / Low |
| ANA-05 | Cluster: each findings page or poll re-downloads the whole result | `analysis/AnalysisResultStore.java:130-154` | `SELECT content` runs before the version check → check `SharedDocuments.version()` first; upsert without reading | S / Low |
| ANA-06 | Form-rule checks rebuild a 2000-option set per entry and compile the pattern per value | `service/FormValidator.java:57-61, 92-99`; `AnalysisService.java:530-533` | → build the set and a `SafeRegex` once per check (see ENT-07 for the ReDoS aspect) | S / Low |
| ENT-09 | Import does every check twice per row (5+ LDAP operations + 2× lookups) | `transfer/EntryTransfer.java:336-412` | exists → preview → create/update → reuse the loaded entry; skip preview when not a dry run; batch drop-down resolution per file | M / Medium |
| ENT-10 | Export buffers all entries, then the whole file, on the request thread (~4× the data size) | `transfer/EntryTransfer.java:104-143`; `web/TransferController.java:62-91` | → `StreamingResponseBody` from the paged scan, or a background job writing to a temp file | M / Medium |
| ENT-13 | Failed schema reads retried on every call; ~1 MB AD schema stored inside the config document | `schema/SchemaService.java:73-101` | → 60 s negative cache + single-flight; move the schema to its own document | S–M / Low |
| ENT-17 | Access checks re-parse group DNs per (user group × grant); `selfOverview` re-reads the user per definition | `service/EntryService.java:171-177, 1084-1102` | 300 groups × 150 grants ≈ 90k parses per `/api/definitions` → normalize once; memoize per request | S / Low |
| GRP-10 | Group expiry job reads every group that has records, hourly, on the single scheduler thread; ShedLock `lockAtMostFor` 30 min with no keep-alive | `GroupService.java:1244-1310`; `GroupAccessJobs.java:57-67` | → only groups with due records (`expires_on <= ?`); one batched change per group; time budget | M / Low |
| GRP-11 | Large groups: detail, each members page, paste-resolve and each single change read and DN-parse the whole member list | `GroupService.java:494-500, 562-567, 771-774`; `EntryService.java:885-895` | → membership via `matchesInNamespace(memberFilter)`; counts lazily; cache keyed on `modifyTimestamp` | M / Low |
| GRP-12 | Member CSV export: one LDAP call per member (up to 10,000), sequential, on the request thread | `GroupService.java:719-757` | → chunked OR-filter searches; background job | M / Low |
| GRP-13 | All access requests in one JSON document (3–15 MB), rewritten on every change; `list()` is synchronized with a DB version check, polled by every user every 60 s (= CLU-05) | `groups/AccessRequests.java:100-128, 231-267`; `SharedJsonList.java:78-117` | → a dedicated table with a partial unique index (requester, definition, group) where status = 'pending'; pagination; summary cache | L / Medium |
| GRP-14 | Group search runs 3 extra 1000-DN scans per definition | `GroupService.java:406-410, 459-476` | → evaluate the request and open filters against the 100 displayed entries | S / Low |
| JOB-04 | Every quick metrics job is copied to `dsp_job` with its result (3 writes behind one lock) and never read | `JobService.java:158-213, 359-361`; `JobMirror.java:51-77` | → publish only background jobs | S / Low |
| JOB-07 | **Single scheduler thread** for 11 tasks (runtime confirmed). Entry expiry with SMTP, audit retention and group expiry block the 2 s job heartbeat, so other replicas mark this replica's running jobs FAILED after ~30 s (merges GRP-10 part, AUD-12, INF-01) | `PortalApplication.java:16`; `JobService.java:368-392`; `JobMirror.java:38-42, 146-157` | → `spring.task.scheduling.pool.size: 4` (plus thread-name prefix); move the heartbeat to its own `ScheduledExecutorService` | S / Low |
| JOB-08 | 4 metrics threads shared by all users, 5 jobs allowed per user; the per-user limit is not atomic across replicas | `JobService.java:78-80, 158-176, 301-307` | → per-user cap within the pool; conditional insert for the cross-replica limit | S–M / Low |
| CLU-01 | `SharedJsonList.list()` does a DB version query under `synchronized` on every API-token check (and every access-request read) | `cluster/SharedJsonList.java:93-96`; `integration/ApiTokens.java:140-144` | All integration API requests serialize on one DB round trip, and hang with DB-01 → immutable snapshot refreshed at most every 2 s by one thread (as `ConfigStore` already does) | S / Low |
| CLU-03 | The leader advisory lock outlives a crashed or partitioned host for up to ~2 h (OS TCP keepalive), stopping audit forwarding | `cluster/ClusterLeader.java:101-130` | → `SET tcp_keepalives_idle/interval/count` and `tcp_user_timeout` on the leader connection, or a lease row | S / Low |
| AUD-08 (= CLU-04) | JDBC audit append holds a pool connection while waiting for the advisory lock; starves the 10-connection pool shared with Spring Session | `audit/JdbcAuditStore.java:141-167`; `SharedDatabase.java:67-68` | → fair in-JVM lock before borrowing a connection; better, a group-commit writer thread; `SET LOCAL lock_timeout='5s'` | M / Medium |
| AUD-06 | Entry "History" scans the whole audit history plus O(R²) DN comparisons on every request | `audit/AuditSearch.java:158-201` | → incremental rename index, or apply the scan budget | M / Low |
| AUD-09 | File mode: per-event open + DSYNC write + close under a global monitor, with stdout and rolling-file emit inside it (~1 event per fsync) | `audit/FileAuditStore.java:186-229` | → persistent `FileChannel` with group `force()`; ordered emitter thread | M / Medium |
| AUD-13 | Startup migrations run in the `AuditLog` constructor: legacy migration holds everything in heap; the file→DB import runs in one transaction, which can exceed the 190 s startup probe and cause a crash loop | `audit/AuditMigration.java:47-88`; `AuditLog.java:86-99`; `JdbcAuditStore.java:65-101` | → streaming merge; 10k-row resumable batches from an `ApplicationRunner` with readiness DOWN | M / Medium |
| AUD-14 | Replicas on an RWX PVC share one rolling audit file; multi-JVM Logback appends and rollovers corrupt or lose lines | `audit/AuditOutputs.java:232-255`; Helm `values.yaml:509-520`, `_helpers.tpl:299-300` | → `{host}` placeholder in `ENS_AUDIT_FILE` as the Helm default, or refuse the combination | S / Low |
| AUD-15 | JDBC prune streams all prunable rows to the JVM, then runs one giant DELETE (WAL bloat; can exceed the 1 h ShedLock lease) | `audit/JdbcAuditStore.java:220-245` | → 10k-row chunks, one transaction each | S–M / Low |
| AUD-16 | Export buffers up to 100k lines and re-parses for CSV; `verify` runs synchronously in the request; no single-flight | `audit/AuditSearch.java:81-106`; `AdminAuditController.java:90-130, 166-186` | → stream from `long[]` seqs; run verify as a background job with a guard | M / Low |
| LIC-02 | `LicenseManager.current()` is a globally synchronized hot path; the file store stats and reads the revisions file on every call (several calls per request); an I/O error returns 500 on all API requests | `com/enssolutions/license/LicenseManager.java:182-201, 393-402, 466-479`; `license/LicenseInterceptor.java:87` | → volatile snapshot with TTL (2 s); refresh with `tryLock` while others serve the stale snapshot | M / Low |
| LIC-03 | During a DB outage, the fallback revision is not cached, so each `current()` makes 2–3 DB attempts (10 s Hikari timeout each) inside the monitor | `LicenseManager.java:413-418, 466-491`; `JdbcLicenseStore.java:354-366` | → cache the fallback; short license-specific timeout | S / Low |
| HOOK-02 | Webhook delivery manages a few per second per replica (1 thread, 20 per run, `Connection: close`, 2 s pause); the file outbox drops events on bulk imports | `WebhookService.java:88-99, 140-145, 513-543`; `WebhookSender.java:147`; `FileDeliveries.java:35, 84-92` | → parallel sends per webhook, connection reuse, keep draining while work remains, size the cap in bytes | M / Low |
| DB-02 | Missing indexes for queries that run every 2 s on every replica (`dsp_job` by replica, by status/updated_at, by finished_at), the webhook purge and postpone, and the login-failure sweep | `db/migration/V1__shared_store.sql:58-98`; `V3__webhook_deliveries.sql:20-21` | → migration `V14` with partial indexes (verify with `EXPLAIN` first, see TESTING plan) | S / Low |
| DB-03 | The rate limiter writes one hot row on every *rejected* request | `integration/ApiRateLimiter.java:127-134, 197-215` | → local token bucket in front, synchronize to the DB periodically | M / Low |
| SEC-04 | `/api/info` reachability cache never hits during a directory outage (TTL measured from before the 10 s ping), with no single-flight | `web/InfoController.java:26, 79-92` | → stamp after the ping; single-flight; cache failures (details in SECURITY_REPORT) | S / Low |
| SEC-07 | OCSP/CRL fetches on the request thread with no single-flight and no negative cache; up to 32 MB CRLs downloaded concurrently | `x509/RevocationChecker.java:62, 136-166, 269-289` | (details in SECURITY_REPORT) | M / Low |
| FE-07 | No route-level code splitting: a single 665 kB chunk (188 kB gzip); admin and metrics code is shipped to every user | `web/src/App.tsx`; `web/vite.config.ts` | → `lazy()` for `/admin/*` and `/metrics/*`; vendor chunk; reload once on a chunk-load error (see FRONTEND_PLUGIN_AUDIT) | M / Low–Medium |

## 5. Low-severity and informational performance items

| ID | Title | Location | Fix |
|---|---|---|---|
| MET-14 | Paged search not abandoned on early exit (server paging state stays on a pooled connection) | `ldap/LdapDirectory.java:389-416` | Final request with size 0 and the last cookie |
| MET-16 | Repeated per-entry work (base DN parse per entry, double DN parse, allocation per lookup; the scan continues after all widgets fail) | `service/DataSources.java:158, 164`; `metrics/ValueTransform.java:76-84` | Parse once; stop when every widget in the group has failed |
| ANA-07 | Compare/quality: regex compiled per value, DNs parsed twice, display values built eagerly, compare loop cannot be cancelled | `analysis/AnalysisService.java:176-194, 252-321, 430, 587` | Static patterns; cancel check every 4096 keys |
| ANA-08 | Each findings page lowercases three strings per finding | `analysis/AnalysisFindings.java:208-241` | `regionMatches(true, ...)` or a cached lowercase index |
| ENT-19 | (= MET-10) | | |
| GRP-24 | DB end-date store: one statement per row, no batching or transaction | `groups/MembershipExpiries.java:152-180` | `batchUpdate` in one transaction |
| HOOK-06 | `FileDeliveries` rewrites the whole file each run, O(n) scans | `webhooks/FileDeliveries.java:60-92, 124-162` | Append-only log + compaction |
| AUD-19 | Splunk HEC disconnects after every batch (new TLS handshake per 100 events); trust-all context rebuilt per batch | `audit/SplunkHecForwarder.java:98-132` | Singleton `java.net.http.HttpClient` |
| AUD-21 | `writable()` calls `Files.getFileStore` on every check (parses the mount table; can hang on stale NFS) | `audit/FileAuditStore.java:107-114` | Cache the FileStore, or use `File.getUsableSpace()` |
| DB-05 | Fixed 10-connection pool per replica; the leader pins one | `cluster/SharedDatabase.java:67-68`; `ClusterLeader.java:111-115` | Document sizing (pool ≥ metrics + analysis threads + expected concurrent audited requests) |
| FE-11 | SchemaPage filters, sorts and redraws the whole schema on every keystroke (not measured) | `web/src/pages/admin/SchemaPage.tsx:276-287` | `useDeferredValue` + memoized sorted lists |
| FE-14 | Dashboard editor re-evaluates every widget on reorder (query key = whole widget array) | `web/src/api/hooks.ts:99, 694-699` | Order-independent key |
| FE-18 | nginx `gzip_types` lacks `text/javascript`; hashed assets have no `immutable` | `web/nginx/templates/default.conf.template:30-31, 85-88` | Verify with `curl -sI -H 'Accept-Encoding: gzip'`; add the type (Potential) |
| INF-04 | No `-XX:+ExitOnOutOfMemoryError` or heap-dump flag in Dockerfile, Helm or systemd; native unit uses `MaxRAMPercentage=75` of host RAM with no `MemoryMax=` | `deploy/package/docker/*`, `deploy/package/native/*`, Helm values | Add `-XX:+ExitOnOutOfMemoryError` (container restarts cleanly); set `MemoryMax=` in the unit |
| INF-05 | No `preStop` delay in Helm; endpoint-removal race on rolling updates gives a few 502s | Helm deployment template | `preStop: sleep 5`; keep `server.shutdown=graceful` |
| Polling | `/api/jobs` polled in hidden tabs every 15 s (1.5 s while active); duplicate `/api/info` and `/api/license` on first load (not reproduced in Batch R: see above) | `web/src/api/hooks.ts:548-549` | Background polling only while a job is active; share the query |

## 6. Cross-layer amplification (traced)

| Workflow | Origin | Amplification chain | Root fix |
|---|---|---|---|
| Directory browsing | Page click or sort change in `DirectoryPage` | 1 click → 1 request → up to 1000 entries read and sorted → 25 shown (40×), repeated every click with no caching; under concurrency the pool overflows and each request adds a TCP/TLS/bind (ENT-06) | Server-side sort and paging, or a sorted-DN cache (ENT-08) |
| Group search (governed) | Each debounced keystroke (300 ms) | 1 keystroke → per definition 3 × 1000-DN scans + 100-entry search + up to 100 sequential governance HTTP calls (10 s each, failures uncached) | Remove per-row governance calls (GRP-01) and the extra scans (GRP-14) |
| Large group save with webhooks | One form save | 5000 members → 5000 sequential BASE lookups (ENT-03) → O(n²) diff with DN parsing inside the cluster-wide audit lock (HOOK-01) → one INSERT per delivery → every other replica's audited actions wait | Batch lookups; hash diff outside the lock; batch insert |
| Metrics dashboard expiry | N users open a dashboard after cache expiry | N identical full scans (MET-05), each limited only by the 4-thread pool; UI polls each job every 1 s (FE-02, forever on 404) | Single-flight per key; stop polling on error |
| Anonymous traffic | Any unauthenticated client | 1 request to a random `/api` path → 1 fsync'd audit event (~760 B) under a global lock (AUD-04, measured 413/s from one loop) → disk fills → fail-closed audit refuses every sign-in and change | Collapse per actor + reason; per-IP limiter (AUD-04, SEC-01) |
| Audit page | Admin opens or filters the audit page | Each page, filter or refresh → full scan + JSON parse (AUD-02) holding the read lock → retention prune waits → all audited writes wait (AUD-01) | Keyset paging + lock restructuring |

## 7. Unverified performance hypotheses

These need the environment described in TESTING_AND_BENCHMARK_PLAN.

1. On AD or OpenLDAP over LDAPS, the pool churn in ENT-06 costs more than the search itself. Expected, because a TLS handshake plus bind is usually several round trips. Measure with B-1 against a real server.
2. `JobMirror.publish` of large analysis results (tens of MB of JSON) produces noticeable GC pressure and WAL volume in shared mode (JOB-04, ANA-05).
3. `AccessRequests` document size of 3–15 MB at the 5000-history cap (GRP-13) makes the 60 s summary poll a measurable DB and CPU load with hundreds of users. *Batch O:* the document is gone; the summary reads the open requests with one query on a partial index. Measured: 2.37 MB for 5,050 requests (5,000 closed), not 3–15 MB. Load from hundreds of users was not measured.
4. AUD-09: file-mode audit throughput of about 1 event per fsync limits sign-in throughput on network storage (NFS/EFS). Not measured; the container disk is local. *Batch M:* measured on the store with each sync modelled as a 2 ms sleep. The old code made 387 events/s at 16 threads, about one per sync; the new code made 3,300. Not measured on real network storage.
5. MET-09: `TimeZone.getTimeZone` lock contention appears only with several concurrent metrics jobs on C2-compiled code.

## 8. Recommended optimizations (ordered by value ÷ risk)

1. **MET-01 + MET-02** (Critical): bounded regex execution and a job budget. This stops one user from taking down metrics for everyone.
2. **AUD-04 + SEC-01**: collapse anonymous denials and rate-limit sign-in, so anonymous traffic cannot fill the audit disk.
3. **JOB-07**: scheduler pool size (configuration only).
4. **ENT-06**: LDAP pool settings (configuration in code), plus pool metrics.
5. **DB-01**: database timeouts (configuration in code).
6. **ENT-08 quick win**: minimum query length plus a sorted-DN cache. Then SSS/VLV.
7. **GRP-01**: remove per-row governance calls.
8. **HOOK-01, ENT-03, MET-03**: algorithmic fixes (hash diff, batched lookups, sparse matrix).
9. **AUD-02 / AUD-01 / AUD-03**: keyset audit paging, prune restructuring, the SQL push-down and index.
10. **JOB-01 / JOB-02 / CLU-01 / LIC-02**: remove I/O from global monitors, and bound retained results by size.
11. **FE-07**: route-level code splitting. *Done in Batch N.*

## Second pass (2026-12-22, revision `2d1cf59`, release `v0.0.15`)

Sections 1 to 8 above describe revision `5792c26` and the fixes made since. This section is the second audit pass over the merged code. Conventions are as above; finding identifiers start with `P2-`.

**Remediation status (2026-12-22, Batch P2-A, code commit `fe8d667`):** P2-JOB-02 is fixed (with P2-JOB-01, in SECURITY_REPORT). The findings below describe the code as audited. Details, deviations and what was not verified are in REMEDIATION_PLAN.md, "Batch P2-A"; each fixed finding carries a "Remediation" line.

**Batch P2-B (2026-12-23, code commit `0e47ca6`):** P2-GRP-01 and P2-AUD-02 (the two High findings of this report), P2-AUD-04, P2-ENT-03, P2-ENT-04, P2-FEC-02 and P2-FEC-03 (Medium), and P2-ENT-05 and P2-ENT-08 (Low) are fixed; each finding below carries a Remediation line with the numbers measured before and after on this machine. See REMEDIATION_PLAN "Batch P2-B" and TESTING_AND_BENCHMARK_PLAN §7.9.

**Batch P2-C (2026-12-23, code commits `94442fd` and `11fbba6`):** no finding of this report was in the batch. Two of its changes add directory reads and were kept small: a write of a time-limited membership reads the members' stable ids in one batched search, and the administrators' group guard reads a group's nesting once a minute per group.

**Batch P2-D (2026-12-23, code commit `82b3e05`):** two Low findings of this report are fixed with regression tests: P2-JOB-08 (a time limit for analyses and a time budget per pattern check) and P2-JOB-09 (no database call under the job lock). No benchmark of this report changes: the batch's other changes are on failure paths. One cost was added on purpose: an unanswered directory write is followed by one read of the entry.

**Batch P2-E (2026-12-23, code commits `7cdfada`, `6dfe9d8` and `3d871d8`):** six findings of this report are fixed with regression tests: P2-CLU-01 and P2-CLU-02 (webhook outbox), P2-GRP-02 and P2-GRP-10 (governance client), P2-FEC-07 and P2-FEP-04 (abandoned computations and searches). Measurement M-5 was repeated on the same data: claiming due deliveries next to a backlog of 200,000 for a dead receiver went from 146 ms to 5.9 ms, and one failed attempt from 3,037 ms and 478 MB of WAL to 0.5 ms and 27 kB (`TESTING_AND_BENCHMARK_PLAN.md` §7.12).

**Batch P2-F (2026-12-23, code commit `bf5dcdc` and `1925291`):** the eight deployment findings of this report are fixed (R2-3.6): P2-INF-02 (the web tier gets replicas, a disruption budget and a spread in the HA setup), P2-INF-03 (container logs bounded), P2-INF-04 (G1 with 60% of the limit as heap, chosen from four measured configurations, M-6), P2-INF-07 (the exit-on-out-of-memory flag stays), P2-INF-08 (readiness on the user port), P2-INF-14 (time to stop), P2-INF-15 (compression behind an HTTP/1.0 or `Via` proxy) and P2-INF-17 (nginx's temporary files limited). Two of them have a measured cost that is recorded with the finding: the smaller heap under G1 (less memory for a chart job, slower exports in the test), and an API thread held by a large download to a slow client. The chart changes are rendered and linted, the nginx changes measured through a local nginx; **the image, the Docker and Podman settings and a cluster were not run**.

**Batch P2-H (2026-12-23, code commit `0b7c0e0`):** the two Informational findings of this report in R2-5.2, P2-GRP-15, P2-GRP-16, were looked at again and are left as they are, each with its reason in its remediation line: the measured cost is small at the store's caps, and the results are correct with any number of replicas.

**Batch P2-I (2026-12-23, code commits `aa145b8` to `84553d8`):** the one frontend finding of this report in R2-5.3, P2-FEP-10, is fixed: the permissions matrix has a row per person and directory and one look-up per cell. Its rendering time with thousands of grants was not measured, before or after. The build grew by 9,193 bytes of JavaScript (705,090 to 714,283, 1.3 %); P2-FEC-17's measurements of the entry chunks are in TESTING_AND_BENCHMARK_PLAN §7.16.

**Batch P2-J (2026-12-23, code commits `003bd83` to `f86ead6`):** no finding of this report was in the batch. Three things bear on performance. The plans of the four job statements every replica runs every two seconds are now asserted from the product's own SQL (`JobMirrorPlansTest`: a condition on the index, no sequential scan), so a change to a statement that loses its index fails a test. The per-record lock of P2-GRP-18 uses one more pooled connection while a membership's end is acted on, one at a time per replica. The test run itself holds at most 45 database connections at once where it held 96, and leaves no databases behind.

### P2.1 Measurement environment and its limits

- One cloud VM: 4 vCPUs, 15 GB RAM, Linux 6.18, JDK 21.0.13, no Docker. Load generator, servers and the embedded directory share the machine, so absolute numbers are low and noisy; ratios between two revisions run side by side are the result.
- Two demo servers (`A11yDemoServer`, `-Xmx1g`), one built from the first-audit revision `5792c26` and one from `2d1cf59`, each with the same 20,008 synthetic people (fixed random seed) in the embedded in-memory directory and about 20,200 audit events.
- The embedded directory supports server-side sort and virtual list view, but its cost for them is not that of OpenLDAP, 389 Directory Server or Active Directory. Nothing here measures a real directory, a network between the tiers, TLS, or a remote PostgreSQL.
- The harness is in TESTING_AND_BENCHMARK_PLAN.md, second pass.

### P2.2 Measurements

**M-1 Entry list, both revisions side by side (B-1).** 12 s per cell, two rounds (both shown, separated by a semicolon), no errors in any run. The machine was otherwise idle.

| Request | Users | First-audit code `5792c26`: requests/s, p50, p95 | Current code `2d1cf59`: requests/s, p50, p95 | p50, current ÷ first |
|---|---|---|---|---|
| Page 1 | 1 | 13.6, 73 ms, 79 ms; 10.2, 100 ms, 119 ms | 5.0, 200 ms, 216 ms; 3.5, 272 ms, 335 ms | 2.7×; 2.7× |
| Page 1 | 8 | 51.1, 158 ms, 215 ms; 45.7, 174 ms, 248 ms | 19.5, 408 ms, 524 ms; 15.6, 514 ms, 633 ms | 2.6×; 3.0× |
| Page 1 | 32 | 37.6, 847 ms, 1108 ms; 48.2, 661 ms, 846 ms | 17.9, 1767 ms, 3159 ms; 16.8, 1858 ms, 3159 ms | 2.1×; 2.8× |
| Page 2 | 8 | 32.5, 251 ms, 332 ms; 55.4, 145 ms, 194 ms | 14.4, 560 ms, 732 ms; 18.1, 432 ms, 575 ms | 2.2×; 3.0× |
| Page 1 sorted by `sn` | 8 | 39.7, 199 ms, 282 ms; 51.0, 157 ms, 217 ms | 11.9, 678 ms, 812 ms; 18.2, 434 ms, 548 ms | 3.4×; 2.8× |
| Page 30 | 8 | 40.2, 197 ms, 271 ms; 50.0, 156 ms, 225 ms | 17.0, 465 ms, 621 ms; 17.4, 455 ms, 587 ms | 2.4×; 2.9× |

The current code is 2.1 to 3.4 times slower per page on this directory. The first-audit code read at most 1,000 entries and showed "1,000" as the total with the order right only within those; the current code asks the directory for a sorted window of all 20,008 matches for every page and shows the true total. This is the trade-off recorded for Batch G (the plan's "no slowdown" target was not met), now measured against the old code on one machine instead of against numbers from another machine. It is a recorded decision, not a new finding. Two findings sit next to it: P2-ENT-03 (the portal-sorted path waits behind background scans) and P2-ENT-08 (the kept list order).

**M-2 Audit search, both revisions side by side (B-5), about 20,200 events, file store, median of 5.** Taken while four reviewers were also using the machine.

| Request | First-audit code | Current code |
|---|---|---|
| Page 1, exact total | 1,018 ms | 1,007 ms |
| Page 1 as the audit page asks (`exactTotal=false`) | 895 ms | 26.5 ms (501 events read) |
| Page 5 as the audit page asks | 908 ms | 36.1 ms (701 events read) |
| Text search matching one entry | 827 ms | 955 ms (20,224 events read) |
| Text search matching nothing | 892 ms | 970 ms |
| Filter by action (`auth.login`) | 955 ms | 830 ms |
| Filter by an actor with no events | 948 ms | 1,128 ms |

The AUD-02 fix holds for what it targeted, the unfiltered page (about 34 times faster on page 1). Every search that must read the whole store costs the same as before, about 45–55 µs an event. P2-AUD-02 explains most of that cost.

**M-3 The file store's backward reader (P2-AUD-02).** A harness on the compiled `FileAuditStore.ReverseLines`, 100,000 lines of 885 bytes (84 MB), three rounds: 2,375–2,487 ms backwards (24 µs a line); a forward `BufferedReader` over the same file: 98–159 ms.

**M-4 Request counter (P2-GRP-01).** 60 groups each with one open request, a third demo server with the metrics port: `GET /api/groups/requests/summary` as an ordinary user made 60.0 directory searches per call (median 17.8 ms on the in-memory directory); as an administrator 0 searches (3.4 ms). The page refetches it every 60 s for every signed-in user.

**M-5 Shared webhook outbox (P2-CLU-01).** On a scratch PostgreSQL 16 database with 200,000 waiting deliveries for one receiver: the statement that reschedules the backlog rewrote all rows in 2,753 ms and produced 222 MB of write-ahead log; the claim query took 584 ms with a sequential scan and a sort.

**M-6 Collector chosen by the JVM (P2-INF-04).** In a memory cgroup on this machine: limit 1,536 MiB → "Using Serial", heap 1,152 MiB; 1,792 MiB → G1; 2,048 MiB → G1; with one CPU → Serial. Pause lengths were not measured.

**M-6, completed in Batch P2-F (2026-12-23): pause lengths under the default limit.** The demo server in a memory cgroup of 1,536 MiB (4 vCPUs, JDK 21.0.13), 20,008 people, 180 s of load after a warm-up: six sessions paging a sorted list, two exporting the directory, one exporting the audit trail, and a probe asking `/api/info` every 50 ms.

| JVM options | Pauses (count, total) | Longest pause | Full collections | Probe p99 / max | List pages a second | Exports a second | Peak memory of the cgroup |
|---|---|---|---|---|---|---|---|
| the JVM's choice (serial), heap 75% (before) | 2,157, 47.8 s | 435 ms | 36 | 354 ms / 460 ms | 7.7 | 0.5 | 1,106 MiB |
| G1, heap 75% | 921, 8.4 s | 21.5 ms | none | 35.5 ms / 56.5 ms | 8.2 | 0.3 | 1,487 MiB |
| **G1, heap 60% (now the default)** | 1,002, 8.9 s | 21.9 ms | none | 35.9 ms / 53.4 ms | 7.6 | 0.3 | 1,311 MiB |
| Parallel, heap 75% | 1,653, 19.3 s | 328 ms | 25 | 33.7 ms / 293 ms | 12.1 | 0.6 | 1,536 MiB (the limit) |

No request failed in any run. The serial collector stopped every request for up to 0.4 s, 36 times in three minutes; G1 has no such stall. G1 with the previous heap share came within 49 MiB of the limit, so the share was lowered to 60%. What the choice costs: exports ran at 0.3 a second instead of 0.5, and a chart job may use 58 MB instead of 72 MB at this limit. The parallel collector had the highest throughput but stalls like the serial one and ran at the limit. One synthetic load on one machine; method and reproduction in TESTING_AND_BENCHMARK_PLAN §7.13.

**M-7 Hostile input re-checks (B-10, B-11).** The four first-pass hostile patterns are refused in 6–17 ms; two backtracking-prone patterns that are accepted ran as background jobs in 4.5–5.6 s over 20,008 people, the same as a benign pattern, and the server was idle afterwards. 500 anonymous rejected requests from one address took 0.85 s and added 1 audit event. The patterns of P2-SEC-01 and the routes of P2-AUD-01 are not covered by those two checks, which is how both got through.

**M-8 Final comparison, three revisions side by side (Stage 9, 2026-12-23).** The first audit's code (`5792c26`), the released code (`2d1cf59`, `v0.0.15`, the second pass's baseline) and the final code (`f86ead6`), each started with `-Xmx1152m`, the embedded directory and the file stores, and loaded with the same 20,008 people. Nothing else ran on the machine; the first round began right after the imports. Method and commands: TESTING_AND_BENCHMARK_PLAN §7.18.

*Entry list (B-1).* 12 s per cell, the three servers one after the other, two rounds (both shown, separated by a semicolon). No request failed.

| Request | Users | First audit `5792c26`: requests/s, p50, p95 | Released `2d1cf59` (`v0.0.15`): requests/s, p50, p95 | Final `f86ead6`: requests/s, p50, p95 | p50, final ÷ released | p50, final ÷ first audit |
|---|---|---|---|---|---|---|
| Page 1 | 1 | 16.6, 59 ms, 69 ms; 17.6, 57 ms, 61 ms | 5.7, 175 ms, 235 ms; 6.0, 172 ms, 180 ms | 5.4, 176 ms, 279 ms; 6.1, 170 ms, 176 ms | 1.01×; 0.99× | 3.0×; 3.0× |
| Page 1 | 8 | 65.8, 122 ms, 162 ms; 69.4, 114 ms, 156 ms | 20.2, 360 ms, 685 ms; 24.3, 328 ms, 416 ms | 15.9, 445 ms, 770 ms; 23.0, 348 ms, 434 ms | 1.24×; 1.06× | 3.6×; 3.1× |
| Page 1 | 32 | 53.5, 592 ms, 767 ms; 48.1, 656 ms, 928 ms | 24.2, 1304 ms, 2249 ms; 24.2, 1318 ms, 2226 ms | 23.1, 1339 ms, 2314 ms; 24.0, 1311 ms, 2330 ms | 1.03×; 0.99× | 2.3×; 2.0× |
| Page 2 | 8 | 60.6, 132 ms, 181 ms; 58.7, 137 ms, 184 ms | 23.5, 343 ms, 443 ms; 24.7, 324 ms, 403 ms | 23.5, 350 ms, 428 ms; 24.0, 336 ms, 423 ms | 1.02×; 1.04× | 2.7×; 2.5× |
| Page 1 sorted by `sn` | 8 | 70.0, 115 ms, 154 ms; 68.9, 116 ms, 159 ms | 23.4, 346 ms, 433 ms; 23.2, 347 ms, 440 ms | 24.1, 333 ms, 421 ms; 24.2, 335 ms, 421 ms | 0.96×; 0.97× | 2.9×; 2.9× |
| Page 30 | 8 | 69.7, 114 ms, 155 ms; 68.3, 117 ms, 157 ms | 24.3, 333 ms, 431 ms; 24.0, 336 ms, 439 ms | 23.7, 340 ms, 419 ms; 24.2, 324 ms, 428 ms | 1.02×; 0.96× | 3.0×; 2.8× |

Against the release the final code is within 6 % in eleven of the twelve pairs; the twelfth (page 1 with 8 users, first round) is 24 % slower and 6 % in the second round, which is run-to-run spread, not a change: the second pass did not touch the path that asks the directory for a sorted page. Against the first audit it is two to three and a half times slower per page, as measured in M-1: the first audit's list read at most 1,000 entries and showed "1,000" as the total; the list now pages over all 20,008 in order. **The cost on a real directory server is still unmeasured** (P2.5, the unverified hypotheses): with a sort index it may be far lower, without one higher.

*Audit search (B-5), file store, about 20,140 events, median of 5 calls, two rounds.*

| Search | First audit `5792c26` | Released `2d1cf59` | Final `f86ead6` |
|---|---|---|---|
| Page 1, exact total | 673; 596 ms | 707; 644 ms | 130; 120 ms |
| Page 1 as the audit page asks | 667; 642 ms | 19; 19 ms | 4.8; 5.2 ms |
| Page 5 as the audit page asks | 673; 644 ms | 28; 27 ms | 5.7; 5.2 ms |
| Text matching one entry | 577; 546 ms | 613; 604 ms | 85; 85 ms |
| Text matching nothing | 597; 628 ms | 597; 648 ms | 76; 87 ms |
| Action auth.login | 637; 669 ms | 584; 590 ms | 48; 48 ms |
| Actor with no events | 593; 598 ms | 715; 627 ms | 112; 122 ms |

A search that has to read the whole store is five to fourteen times faster than in either earlier version (Batch P2-B: the file store is read backwards in 64 KB blocks, where it used to be read a byte at a time). The first audit's code read the whole store for every page; the release already stopped early for the unfiltered page, and the final code is about four times faster again there.

*Common requests, one user.*

| Request (median of 15, two rounds) | First audit | Released | Final |
|---|---|---|---|
| Who am I | 1.0; 1.0 ms | 1.2; 1.1 ms | 1.1; 1.0 ms |
| Portal info | 1.2; 1.0 ms | 1.1; 1.1 ms | 1.2; 1.3 ms |
| Definitions | 1.4; 1.3 ms | 1.3; 1.2 ms | 1.4; 1.2 ms |
| My groups | 69; 68 ms | 54; 54 ms | 54; 51 ms |
| Requests to review (navigation badge) | 1.1; 1.1 ms | 1.2; 1.0 ms | 1.2; 1.0 ms |
| Background tasks | 1.0; 1.1 ms | 1.2; 1.3 ms | 1.2; 1.0 ms |
| Entry search by text, 1 match | 63; 67 ms | 72; 72 ms | 64; 63 ms |
| Entry search by text, several matches | 67; 66 ms | 65; 72 ms | 68; 66 ms |
| Admin: definitions | 1.3; 1.0 ms | 1.3; 1.3 ms | 1.1; 1.3 ms |
| Admin: forms | 1.4; 1.5 ms | 1.4; 1.1 ms | 1.5; 1.2 ms |
| Admin: grants | 1.1; 0.9 ms | 1.2; 1.1 ms | 1.3; 1.0 ms |
| One entry | 1.7; 1.7 ms | 2.1; 1.9 ms | 2.0; 1.9 ms |
| Group search by text | 71; 70 ms | 72; 71 ms | 73; 76 ms |
| Metrics home | 1.0; 1.0 ms | 1.3; 1.2 ms | 1.4; 1.2 ms |

No request changed beyond its run-to-run spread, except "My groups", which is about a fifth faster than at the first audit.

*Start-up.* Time from starting the process to the first healthy answer, three starts each, one server at a time: final 4.10, 4.05 and 4.22 s; released 4.01, 4.02 and 4.13 s; first audit 3.99, 3.99 and 4.14 s. Unchanged. (This is the demo configuration; a start against a database also runs the migrations.)

*Memory.* After the same sequence (the imports, the entry-list cells, the audit searches, the common requests) the final server held 968 MB resident, the released one 1,133 MB and the first audit's 1,061 MB, with no full collection on the final and the released server and one on the first audit's. The three did not do the same amount of work (each cell runs for a fixed time, and the first audit's list answers about three times as many requests), so this shows only that nothing grew out of proportion.

*What ends the process or stalls it.* The two Critical reproductions of this pass were repeated on the final and the released server; results in TESTING_AND_BENCHMARK_PLAN §7.18. On the released code one chart request ends the process and four chart requests occupy every chart thread for minutes; on the final code the first is answered in 133 to 173 ms and the others are refused in 3 to 9 ms.

**Not measured in this pass:** B-2 to B-4, B-6 to B-9 and B-12 were not repeated (the first pass's before-and-after numbers stand); JFR and GC logs (GC logs were read later, for M-6 in Batch P2-F); anything in a browser; Interaction to Next Paint; any real directory, database over a network, or multi-server setup.

### P2.3 Findings (summary)

| ID | Finding | Severity | Confidence | Against the first audit | Effort |
|---|---|---|---|---|---|
| P2-AUD-02 | File-mode audit search reads backwards one synchronized byte at a time, so search, History and export run out of their 20 s at about half a million events | High | Confirmed | Fix incomplete (AUD-02); the code predates the first audit | S |
| P2-GRP-01 | The navigation's request counter loads every open request and reads one group per open request from the directory, for every signed-in user, every minute | High | Confirmed | Regression of the GRP-09 fix | M |
| P2-JOB-02 | One request of 48 split breakdowns holds about 390 MB; four metrics threads exceed the default heap, so two non-admin users can end the server process | High | Confirmed (reviewer's run; not re-run by the lead) | Fix incomplete (MET-04) | M |
| P2-AUD-04 | An entry's History reads the whole store twice and shares one 20 s budget between the two passes | Medium | Confirmed (reviewer's measurement) | Fix incomplete (AUD-06) | M |
| P2-CLU-01 | With the shared database, a dead receiver's backlog is rewritten whole at every attempt and sorted whole at every claim, and waiting deliveries never expire | Medium | Confirmed | New (Batch F follow-up; DB-02 decision in Batch Q) | M |
| P2-CLU-02 | Without the database, one dead receiver fills the outbox for everyone, and the outbox is written whole under the lock that request threads need | Medium | Confirmed | Fix incomplete (HOOK-02, HOOK-06) | S–M |
| P2-ENT-03 | Opening a list the portal sorts, and every user's "sponsored entries" query, wait up to 60 s behind background reads and then fail with 503 | Medium | Confirmed | Regression (Batches C and G together) | S–M |
| P2-ENT-04 | A drop-down label template takes quadratic time in the length of a directory value: one long value makes each option search cost seconds to minutes of CPU | Medium | Confirmed (reviewer's probe) | First-pass gap | S |
| P2-FEC-02 | Editing an entry with a large multi-valued field (a group with thousands of members) freezes the tab: the dirty check is quadratic and runs twice per render | Medium | Confirmed | First-pass gap | S |
| P2-FEC-03 | A field pattern the server accepts can freeze the browser tab on Save: the browser's copy of the check has no backtracking guard | Medium | Confirmed | Fix incomplete (ENT-07) | S |
| P2-FEC-07 | Superseded background computations are never cancelled: after five quick changes on a slow directory the explorer is refused with 429, and abandoned charts announce themselves later | Medium | High confidence | New (related to FE-06, FE-14) | M |
| P2-FEP-04 | Each audit filter change starts a server scan that cannot be cancelled; two abandoned ones use up the search limiter and the filter the user wants gets 429 with no retry | Medium | High confidence | Consequence of the AUD-02 fix | S (client), M (server) |
| P2-GRP-02 | Governance timeouts do not cover the response body: a stalled answer hangs threads, and leaks the lookup permits and the breaker's probe for good | Medium | Confirmed | Fix incomplete (GRP-01, GRP-20) | S |
| P2-INF-02 | The high-availability setup leaves the web tier a single point of failure | Medium | Confirmed | New | S |
| P2-INF-03 | Container logs grow without bound in the Docker package and the compose files | Medium | High confidence | First-pass gap | S |
| P2-INF-04 | With the default limits the API containers run the serial collector; nothing chooses a collector, and the first pass measured G1 | Medium | Confirmed | New | S (flag), M (with the memory measurement) |
| P2-ENT-05 | Schema import: 1,000 spaces after the word "objectclass" cost 4 s, 2,000 cost 20 s; the 2,000,000-character limit allows a request that never finishes | Low | Confirmed (reviewer's probe) | First-pass gap | S |
| P2-ENT-08 | The kept list order holds ten full lists; above 100,000 matches nothing is kept and every page sorts again | Low | Confirmed (reviewer's probe) | New (Batches C and G) | S |
| P2-FEP-10 | Permissions matrix merges same-named subjects of different LDAP directories into one row, and its rendering is O(subjects × definitions × grants) | Low | Confirmed | First-pass gap | S |
| P2-GRP-10 | "My requests" asks the console about each open governed request in turn on the request thread | Low | Confirmed | First-pass gap | S |
| P2-INF-07 | The chart drops `-XX:+ExitOnOutOfMemoryError` when `api.javaOpts` merely mentions another OutOfMemoryError option | Low | Confirmed | Fix incomplete (INF-04) | S |
| P2-INF-08 | By default the API's probes test the management port, not the port that serves users | Low | Confirmed | New | S |
| P2-INF-14 | Docker and Podman give the API 10 seconds to stop; its graceful shutdown allows 30 | Low | High confidence | Fix incomplete (INF-05) | S |
| P2-INF-15 | Compression is off for requests that arrive through an HTTP/1.0 or `Via`-adding proxy | Low | Confirmed | Fix incomplete (FE-18) | S |
| P2-INF-17 | nginx's temporary files live on a `tmpfs` that counts against the web container's 256 MB (compose); the chart's scratch volumes have no size limit | Low | Potential | New | S |
| P2-JOB-08 | Analysis and import jobs have no time budget, and the pattern rule spends up to 50 ms per value with no limit per run | Low | High confidence | First-pass gap | S |
| P2-JOB-09 | Two early exits of `JobService.start` still delete shared rows while holding the service lock | Low | Confirmed by code analysis | Fix incomplete (JOB-01) | S |
| P2-GRP-15 | Request table: every add and decision runs two full scans to prune; the history and "decided" queries scan the table (measured, acceptable at today's caps) | Informational | Confirmed | New (Batch O) | S |
| P2-GRP-16 | Group jobs run once per replica per period; expired members are removed one at a time, each with a full read of the group | Informational | Confirmed | First-pass gap | – |

### P2.4 Cross-layer chains found in this pass

1. **Navigation badge → per-user directory reads (P2-GRP-01).** `Layout` polls the request summary every 60 s for every signed-in user → `GroupService.summary` loads every open request → `Reviewer.canDecide` reads one group per request. Cost per minute is users × open requests directory reads. Before Batch E the same check was truncated (GRP-09); the fix removed the truncation without adding a batch read.
2. **Abandoned requests are never cancelled (P2-FEP-04, P2-FEC-07).** A filter change on the audit page, or an edit in the chart explorer, starts a server computation; the browser drops its interest but the server keeps scanning. Two abandoned audit scans hold both search slots for up to 20 s each, and the search the user wants gets 429. P2-AUD-02 lengthens each scan, which widens the window.
3. **One chart request → process exit (P2-JOB-01, P2-JOB-02).** One HTTP request → one job → one aggregator call that allocates values² cells for one entry, with no budget check inside the entry → heap exhausted → `-XX:+ExitOnOutOfMemoryError` ends the process (added by INF-04, correctly) → every user's requests fail until the restart, and the request can be sent again.
4. **Export truncation is invisible end to end (P2-AUD-03, P2-FEP-03).** The search budget cuts the scan → the controller sets no header for that case → the page says "Exported N events" → the `audit.exported` event records the same count. Nothing along the way says the file is incomplete.

### P2.5 Unverified performance hypotheses

- P2-AUD-04's cut-off near 1.3 million rows with the shared database is extrapolated from 400,000 rows on a loopback database.
- P2-JOB-08 (no time budget for analysis and import jobs) is code reading plus a 50 ms per-match measurement.
- P2-CLU-01 and P2-CLU-02 describe a receiver that stays down for hours; the per-statement costs are measured, the hours are arithmetic.
- The cost of server-side sorted pages on a real directory (M-1) is unknown. Measure it before deciding between the two list defaults.

### P2.6 Findings (full format)

Evidence lines name throwaway probe programs and sessions (`ProbeX`, `p3`, "session 2"). Those were written against the compiled classes or the demo server and were not committed; each finding's "What happens" gives the inputs needed to repeat it, and the testing plan's second-pass section has runnable reproductions for the Critical and High findings. The line "Classification (lead)" is the audit's rating; where a reviewer's own line differs, the lead's line applies.

#### P2-AUD-02: File-mode audit search reads backwards one synchronized byte at a time, so search, History and export run out of their 20 s at about half a million events

- **Classification (lead):** severity **High**, confidence **Confirmed**, effort S. Fix incomplete (AUD-02); the code predates the first audit.
- **Status:** first-pass gap (the reader is older than `5792c26`); fix incomplete for AUD-02 (its measured per-event cost was put
- **Remediation:** **Fixed in Batch P2-B** (`0e47ca6`): `ReverseLines` cuts lines out of 64 KB blocks. B-17 (100,000 lines of 885 bytes): 2,336–2,386 ms before, 72–118 ms now (forwards: 91–152 ms). A search that stops at its limit returns `continueBefore`, and `beforeSeq` continues below it (the page: **Search further back**); the file store enters the right file by bisection. Events outside a time range are skipped by comparing the time as text before parsing. Rare-match searches over 100,000 events: 3.3–3.6 s before, 0.35–0.67 s now.
  down to JSON parsing and the exact total; the reader was not looked at).
- **Category / Severity / Confidence:** Performance, scalability / **High** / **Confirmed** by measurement (`ProbeScanRate`,
  `ProbeReverse`, `ProbeHistoryCost`).
- **Location:** `audit/FileAuditStore.java:762-812` (`ReverseLines`, `previous()` at `:775`, `reversed.write(b)` at `:792`), used by
  `scanNewestFirst` at `:609`; callers `audit/AuditSearch.java:93,127` and `:276` (`namesOf`).
- **What happens:** every search that is not answered by the newest few hundred events walks the files backwards through
  `ReverseLines.previous()`. For each byte of each line it calls `ByteArrayOutputStream.write(int)` (a synchronized method), then
  copies the buffer, reverses it in place and decodes it. On a 400,000-event store (363 MB, 908 bytes a line):

  | Read | Time |
  |---|---|
  | newest-first, visitor does nothing | 10.5–11.0 s (27 µs a line, about 33 MB/s) |
  | oldest-first, visitor does nothing | 1.9–2.3 s |
  | newest-first + JSON parse of every line | 12.1–13.0 s (parsing adds about 1.5–2 s) |
  | `ReverseLines` alone, the file read end to end | 11.3 s |
  | a reader that finds the newlines in each block and decodes each line from the block | 0.50–0.62 s, identical lines and order |

  So about four fifths of a deep search is the reader, not parsing or matching. With the 20 s budget added in Batch C, a search
  with a filter that matches rarely is cut after roughly 0.6–0.7 million events of this size on this machine; the entry History
  (two passes, see P2-AUD-04) was cut at 400,000 events and showed 42–50 of 80 matches; a text search over the same store took
  13.4–14.7 s. Events older than that reach cannot be found from the audit page at all: an end time (`to`) does not skip newer
  files, there is no "before seq" parameter, and the page's hint ("Narrow it with a start time to search further back") only
  shortens the range. Each such search also holds one of the two search slots for up to 20 s; a third search waits 5 s and gets 429.
- **Root cause:** byte-at-a-time accumulation into a synchronized stream in a loop that runs once per stored byte.
- **Impact:** grows linearly with retained history (retention default is "keep for ever"); file mode is the default deployment.
  The shared-database store reads the same 400,000 events newest-first in 1.6–1.8 s, so the two modes differ sixfold for the same
  query. The first pass measured 792 ms at 12,645 events (about 60 µs an event) and the Implementation log 0.9 s at 20,000; both
  are consistent with this reader being the cost.
- **Code excerpt** (`FileAuditStore.java`, `ReverseLines`; `…` marks lines left out):
  ```java
        byte b = block[--index];
        if (b == '\n') {
          if (any || position + index + 1 < file.length()) return line();
          continue; // the file's final newline
        }
        reversed.write(b);
        any = true;
  …
    private String line() {
      byte[] bytes = reversed.toByteArray();
      for (int i = 0, j = bytes.length - 1; i < j; i++, j--) {
  ```
- **Recommended fix:** keep the 64 KB blocks, but search each block backwards for `'\n'` and build the line with
  `new String(block, from, len, UTF_8)`; when a block has no newline left, move the partial line to the end of the buffer and read
  the block before it in front. The prototype `SlicingReverseLines` below (about 60 lines) does this, keeps
  the same contract (final newline ignored, `\r` stripped, a file without a final newline) and returned the same 400,000 lines in
  the same order. Two cheap additions once the reader is fixed: compare `AuditStore.timeOf(line)` with `from`/`to` as text before
  parsing (ISO instants sort as text), and add a `beforeSeq` parameter so a cut search can be continued.
- **Effort / Regression risk:** S / Low (one private class with an existing contract; the property test below pins it).
- **Regression test or measurement:** unit test comparing the new reader with `Files.readAllLines` reversed on files with: no
  final newline, CRLF, empty lines, a line longer than a block, multi-byte characters across a block edge. Benchmark: the
  400,000-event store above; target under 1.5 s for a newest-first scan with a no-op visitor and under 4 s for a rare-match search.
- **Evidence:** probes above; `git show 5792c26:…/FileAuditStore.java` has the same `reversed.write(b)`.
- **Lead verification:** Measured by the lead with a separate harness on the compiled class: `FileAuditStore.ReverseLines` read 100,000 lines of 885 bytes backwards in 2,375–2,487 ms (24 µs a line); a forward `BufferedReader` read the same file in 98–159 ms. This matches the lead's HTTP measurements (every search that has to scan about 20,200 events takes 0.83–1.13 s on both the first-audit code and the current code). The reviewer's 400,000-event runs and the prototype reader (0.5–0.6 s) were not re-run.
- **Proposed code (prototype, not yet in the repository; same contract as `ReverseLines`):**

  ```java
  static final class SlicingReverseLines implements Closeable {
    private final RandomAccessFile file;
    private final long length;
    private byte[] block = new byte[64 * 1024];
    private long position; // file offset of block[0]
    private int end;       // bytes of block not yet returned: block[0, end)
    private boolean first = true;

    SlicingReverseLines(Path f) throws IOException {
      file = new RandomAccessFile(f.toFile(), "r");
      length = file.length();
      position = length;
    }

    String previous() throws IOException {
      for (;;) {
        // The last newline before `end`: the line after it is whole in the block.
        int nl = -1;
        for (int i = end - 1; i >= 0; i--) {
          if (block[i] == '\n') {
            nl = i;
            break;
          }
        }
        if (nl >= 0) {
          int from = nl + 1;
          int len = end - from;
          end = nl;
          if (len == 0 && first) { // the file's final newline
            first = false;
            continue;
          }
          first = false;
          return line(from, len);
        }
        if (position == 0) {
          if (end == 0) return null;
          int len = end;
          end = 0;
          first = false;
          String s = line(0, len);
          return s;
        }
        // No newline in what is left: read the block before it, keeping the partial line at the end.
        int n = (int) Math.min(64 * 1024, position);
        if (end + n > block.length) block = java.util.Arrays.copyOf(block, Math.max(block.length * 2, end + n));
        System.arraycopy(block, 0, block, n, end);
        position -= n;
        file.seek(position);
        file.readFully(block, 0, n);
        end += n;
      }
    }

    private String line(int from, int len) {
      if (len > 0 && block[from + len - 1] == '\r') len--;
      return new String(block, from, len, StandardCharsets.UTF_8);
    }

    @Override
    public void close() throws IOException {
      file.close();
    }
  }
  ```

#### P2-GRP-01: The navigation's request counter loads every open request and reads one group per open request from the directory, for every signed-in user, every minute

- **Classification (lead):** severity **High**, confidence **Confirmed**, effort M. Regression of the GRP-09 fix.
- **Status:** regression of GRP-09 (its fix replaced one owner search per definition with one read per group). The Batch O note for GRP-13 ("the plan's summary cache was not needed: the summary is one query on a partial index") is wrong about the cost.
- **Remediation:** **Fixed in Batch P2-B** (`0e47ca6`): the counter asks the request store for the user's own open requests (a count) and for the others' open requests grouped by group, and reads the owners of those groups in one search per definition, kept 30 s per API instance for everyone and dropped by any change made through the portal; the review list reads the owners in one search per definition too. Measured in `GroupsTest.theRequestCounterReadsTheDirectoryOnceForEveryone` (63 open requests on 60 groups): 61 directory searches per call before, 1 on the first call and 0 on the following ones now; the review list 63 before, 1 now. Deciding a request still reads the group itself.
- **Category / Severity / Confidence:** Performance, scalability / **High** (Medium while fewer than about 20 groups have open requests) / Confirmed by code analysis. The per-call count of directory reads was not measured.
- **Location:** `groups/GroupService.java:1508` (`summary`), `:1433` (`Reviewer.canDecide`); `groups/AccessRequests.java:218` (`pending`); `web/src/api/hooks.ts:1162` (`useGroupRequestSummary`), used in `web/src/components/Layout.tsx:89` on every page.
- **What happens:**
  1. Every visible tab of every user who sees a group directory calls `GET /api/groups/requests/summary` every 60 s, and again after each group change that user makes.
  2. `summary` loads all open requests, with all 20 columns (reason included). There is no limit: up to 25 per requester.
  3. For each request that is not the user's own and not governed, `canDecide` runs. An editor of the definition is answered from a map. Everyone else in the same directory, which is most users, causes one LDAP BASE search per distinct group, in sequence on the request thread.
  4. So one call by an ordinary user costs G directory reads, where G is the number of groups with an open request. Nothing is cached between calls.
- **Root cause:** the counter is computed by materialising the list and checking ownership group by group. Before the GRP-09 fix the check was one search per definition (`owned.computeIfAbsent(def.id(), k -> dnsMatching(def, null, ownerFilter(user, def)))` at `5792c26`).
- **Impact:** U visible tabs × G groups directory reads a minute, plus U queries a minute that each return every open request.
  - 200 users and 50 groups: 10,000 reads a minute.
  - 1,000 users and 300 groups: 300,000 a minute (5,000 a second). The LDAP pool is 10 connections with `setCreateIfNecessary(false)` (`ldap/LdapDirectory.java:307-313`), so at a few milliseconds a read the pool saturates and every directory operation of the portal queues for up to `LDAP_TIMEOUT_MS`.
  - It reinforces itself: a slow directory means slower approvals, more open requests, more reads.
  - Measured on the local PostgreSQL with 2,000 open rows: the `pending()` query takes 1.26 ms and 170 buffers, and returns 2,000 full rows (about 0.7 KB each in my data) per call.
- **Code excerpt:**
  ```java
  public Summary summary(SessionUser user) {
    Reviewer reviewer = new Reviewer(user);
    int review = 0;
    int mine = 0;
    for (AccessRequests.Request r : requests.pending()) {
      if (r.requester().equals(user.key())) mine++;
      else if (!r.governed() && reviewer.canDecide(r)) review++;
    }
    return new Summary(review, mine);
  }
  ```
  ```java
  return owns.computeIfAbsent(def.id() + "|" + normal(r.groupDn()), k -> {
    String attr = def.groups().ownerAttributeOrDefault();
    try {
      return names(entries.readInNamespace(def, r.groupDn(), List.of(attr)).values(attr), user);
  ```
- **Recommended fix:**
  1. Count the user's own open requests with a count query (`WHERE status = 'pending' AND requester = ?`, served by `dsp_access_request_open`).
  2. Read the open requests of others grouped: `SELECT definition_id, group_dn, count(*) ... WHERE status = 'pending' AND governance_id IS NULL AND requester <> ? GROUP BY definition_id, group_key, group_dn`.
  3. Decide ownership per definition in batches with the existing `entries.matchingInNamespace(def, groupDns, <owner filter for the user>)` (`LdapDirectory.findByDn`, 100 DNs a search). Batches, not a limit, so GRP-09's truncation does not come back.
  4. Keep the result per user for 30 to 60 s, dropped when that user decides a request.
- **Effort / Regression risk:** M / Low to Medium (the owner rule must stay that of `managed()`).
- **Regression test:** with the in-memory directory and an operation counter, create 60 groups with one open request each, from different users. A user who owns none calls the summary: expect at most 2 searches (today 60, by the code). An owner of 3 of them gets `toReview = 3`.
- **Evidence:** code read at HEAD and at `5792c26`; frontend hook; `EXPLAIN` in probe 4.
- **Lead verification:** Measured by the lead: with 60 groups holding one open request each, one call by an ordinary user made 60.0 LDAP searches (median 17.8 ms on the in-memory directory); an administrator's call made none (3.4 ms). Code read at `GroupService.summary` and `Reviewer.canDecide`; the 60 s refetch at `web/src/api/hooks.ts:1162`.

#### P2-JOB-02: One request of 48 split breakdowns holds about 390 MB; four metrics threads exceed the default heap, so two non-admin users can end the server process

- **Classification (lead):** severity **High**, confidence **Confirmed (reviewer's run; not re-run by the lead)**, effort M. Fix incomplete (MET-04).
- **Status:** fix incomplete for MET-04. The implementation log records that "memory with 48 widgets over 100k distinct values (MET-04)" was not measured.
- **Remediation:** **Fixed in Batch P2-A** (`fe8d667`): the charts of one scan are paid for from one memory budget, and charts that differ only in how the result is cut share one aggregator. On this machine the four-request run took 9.4–9.8 s with no growth in resident memory, against 20.8–21.7 s and a peak of 1,565–1,654 MB before; the reviewer's process exit was not reproduced on the old code with this variant of the run (TESTING_AND_BENCHMARK_PLAN §7.8).
- **Category / Severity / Confidence:** resource exhaustion (memory) / **High** / **Confirmed**, by a JVM probe and an end-to-end run. It needs two users (or two accounts) and a readable directory with 20,000 or more entries; it needs no special data.
- **Location:** `metrics/Aggregator.java:94-168` (one `Distribution` per widget, each with its own `counts`, `labels`, `cells`, `seriesTotals`, `seriesLabels`); `metrics/MetricEngine.java:166-185` (widgets share an aggregator only when their whole `computeKey()` is equal); `metrics/MetricWidget.java:71-75` (`limit`, `sort` and `includeMissing` are part of that key); `web/MetricsController.java:53` (`MAX_WIDGETS = 48`); `jobs/JobService.java:124` (`maxMetricsPerUser = max(1, threads / 2)`).
- **What happens:**
  1. A request may carry 48 widgets. Widgets that differ only in `limit` (1 to 100), `sort` or `includeMissing` count as different, so each gets its own aggregator although they accumulate exactly the same data.
  2. Each breakdown of one high-cardinality attribute split by another (`uid` by `mail`) keeps up to 20,000 row keys, a `HashMap` per row, 20,000 series keys and their labels: about 8 MB. 48 of them: 391 MB (measured), reached once the directory has 20,000 entries.
  3. A user may have two metrics jobs on the pool, and the pool has four threads. Two users therefore hold 4 × 391 MB = 1.56 GB at once, against a default heap of 1,152 MB.
- **Root cause:** the cap from MET-04 is per aggregator. Nothing bounds the sum over one job's aggregators or over the jobs that run at once, and presentation settings (`limit`, `sort`, `includeMissing`) multiply the aggregators.
- **Impact, and how it grows:** linear in widgets per request (48) × concurrent metrics jobs (4), reached at 20,000 entries and constant above that. One user alone stays just inside the default heap (peak about 1.1 GB of 1.15 GB in my run, on a JVM that also held the embedded demo directory), so ordinary heavy use by a second person at that moment is enough. Raising `JOBS_METRICS_THREADS` raises the requirement in step.
- **Code excerpt** (`MetricEngine.java:165-176`):
  ```java
          Aggregator agg = build(source, w, values);
          String key = w.computeKey() + "@" + version;
          Cached hit = refresh ? null : cached(key);
          if (hit != null) {
            out.put(ids[i], Outcome.ok(hit.result()));
            continue;
          }
          Integer twin = computing.putIfAbsent(key, i);
          if (twin != null) {
            sameAs.put(i, twin);
            continue;
          }
  ```
- **Recommended fix:**
  1. Share the accumulation between widgets that differ only in how the result is cut: key the aggregator by definition, filter, attribute, transform, split and split transform, and apply `limit`, `sort` and `includeMissing` in `finish()`. The 48 variants then cost one aggregator.
  2. Add a budget per job for tracked keys and cells across all its aggregators (the same mechanism as P2-JOB-01), and fail the charts that exceed it with a clear message.
  3. Derive the defaults from the heap: with 1,152 MB, four jobs of up to 390 MB cannot all be admitted.
- **Effort / regression risk:** M / Medium (the engine's grouping and caching change; `AggregatorTest.theSplitMatrixMatchesCountingEachEntry` already checks the arithmetic that must stay the same).
- **Regression test or measurement:** `ProbeWide 100001 48 mail` before and after: 391 MB should fall to the cost of one aggregator (about 8 MB). A `MetricsEngineTest` case: 48 widgets differing only in `limit` build one aggregator and return 48 results equal to those computed one by one.
- **Evidence:**
  - `ProbeWide`: `100001 entries, 48 breakdowns of uid split by mail: 5283 ms, heap held by the aggregators +391 MB`; `25000 entries ... +391 MB`; without the split `+93 MB`.
  - End to end (session 4): demo portal, default settings, heap 1,152 MB, 25,000 people added; the demo definition `def-whitepages` is readable by every signed-in user. Two non-administrator demo users each sent two requests of 48 such breakdowns at once (keys kept distinct with `limit` and `sort`). All four answered 202; the heap climbed from 930 MB to 1,175 MB in 35 s; 44 s after the requests the log ended with `Terminating due to java.lang.OutOfMemoryError: Java heap space`, exit code 3.
  - Session 5: One of them alone with five such requests: two ran at a time, three waited, all five succeeded, heap peak 1,109 MB. The per-user cap holds; the total does not.
  - Caveat: the embedded directory lives in the same JVM in these runs (about 230 MB in use at rest, garbage included). A production JVM has that much more room; 1.56 GB still does not fit.
- **Lead verification:** Not re-run by the lead. Accepted on the reviewer's end-to-end run (two non-administrators, two requests each of 48 split breakdowns over 25,000 entries: the process exited after 44 s) because it shares its mechanism with P2-JOB-01, which the lead reproduced. The lead read `MetricsEngine`'s aggregator key and the per-user job cap.

#### P2-AUD-04: An entry's History reads the whole store twice and shares one 20 s budget between the two passes

- **Classification (lead):** severity **Medium**, confidence **Confirmed (reviewer's measurement)**, effort M. Fix incomplete (AUD-06).
- **Status:** fix incomplete for AUD-06 (the O(R²) comparison is gone; the full pre-scan on every request remains, and the
- **Remediation:** **Fixed in Batch P2-B** (`0e47ca6`): the rename pairs are kept between requests (`AuditRenames`) and only events newer than the last one read are read again; a pruned or replaced store starts over. History of one entry over 100,000 events: 6.7 s before, 0.58–0.61 s now (1.05 s for the first request, which reads the renames); over 400,000 events 2.4–2.6 s (3.8 s the first time). If the renames cannot all be read in time the page says so (`renamesIncomplete`) and the next request goes on reading.
  Implementation log's "linear, within the search budget" does not state what that does to the result).
- **Category / Severity / Confidence:** Performance and functional (incomplete result) / **Medium** / **Confirmed** by measurement
  (`ProbeHistoryCost`, `ProbeJdbcHistory`).
- **Location:** `audit/AuditSearch.java:253` (`matcher` calls `namesOf(t, deadline)`), `:272-297` (`namesOf`), `:82` and `:119` (the
  deadline), `:93-98` (the main scan checks the same deadline).
- **What happens:** for a target that is a DN, `namesOf` first scans the store newest to oldest for rename events (it cannot stop
  early: any older line may hold a rename), then the real search scans again. Both use the same deadline.
  - File store, 400,000 events: History took the full 20 s and returned `truncated` with 42–50 of the 80 matches; the same search
    with the target as plain text took 13.4–14.7 s and was complete.
  - Shared database, 400,000 rows, local server: 5.7–6.0 s against 3.3–4.0 s for the text search. Linear growth puts the cut near
    1.3 million rows on a loopback database; with a network between API and database, earlier (not measured).
  - When the pre-scan itself is cut (deadline or `ENS_AUDIT_QUERY_MAX_SCAN`), it returns a partial rename map without any flag.
    If the main scan then finishes early (page full with `exactTotal=false`), the page is not marked `truncated` although events
    under an earlier name may be missing.
  - Each History click holds one of the two search slots for the whole time.
- **Root cause:** the rename map is rebuilt from the whole store on every request and is not given its own, visible budget.
- **Impact:** grows with retained history; History is the most common deep search (it is linked from every entry page).
- **Code excerpt** (`AuditSearch.java`):
  ```java
    audit.store().scanNewestFirst(null, s -> {
      if (++read[0] > max || ((read[0] & 255) == 0 && System.nanoTime() > deadline)) return false;
      if (!s.line().contains("\"previousDn\":")) return true;
  ```
- **Recommended fix:** keep the rename map in memory with the seq it was built through, and on each History request read only the
  events after that seq (`store.readAfter` in pages, checking `contains("\"previousDn\":")`); rebuild when the pruned-through
  marker passes the start. The first build runs once, outside the search budget of a request (or with its own budget and a
  `renamesIncomplete` flag on the page when it could not finish). Memory is one small entry per rename event.
- **Effort / Regression risk:** M / Low–Medium (cache invalidation on prune and on a store replaced under it; shared mode sees
  other replicas' renames through `readAfter`).
- **Regression test or measurement:** counting store wrapper: a second History request after N new events reads N events for
  renames, not the store; rename recorded by "another replica" (inserted directly) is followed; benchmark above: History within
  10 % of the text search.
- **Evidence:** probes above; code read.
- **Lead verification:** Not re-run by the lead. Depends on P2-AUD-02: fix the reader first, then re-measure.

#### P2-CLU-01: With the shared database, a dead receiver's backlog is rewritten whole at every attempt and sorted whole at every claim, and waiting deliveries never expire

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort M. New (Batch F follow-up; DB-02 decision in Batch Q).
- **Status:** new (the mechanism came with the HOOK-03 follow-up in Batch F; DB-02 in Batch Q measured `postpone` at
  0.28 ms on a table with almost nothing pending and decided against an index)
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): a failing receiver is held as a whole instead of its backlog being rewritten. Migration V18 adds the table `dsp_webhook_hold` (one row per held webhook, with the time the hold ends) and the partial index `dsp_webhook_delivery_claim`. After a failed connection `JdbcDeliveries` writes the hold and records the tried delivery in place (its attempts, error and next time); the deliveries behind it are not touched. The claim goes webhook by webhook through the index (a skip scan) and leaves held webhooks out. Deliveries older than `WEBHOOK_MAX_AGE` (new, default 72 h; 0: no limit) are failed by an hourly pass (at most 50,000 a run), audited once per webhook and pass as `webhook.delivery-expired`. Cancelling a webhook's waiting deliveries (disable, delete) is batched: 5,000 before the request is answered, the rest after. Measured with M-5 repeated on PostgreSQL 16 (200,000 deliveries waiting for one dead receiver, 200 due for 20 healthy webhooks): the claim 146 ms (200,000 rows filtered out) before, 5.9 ms after; one failed attempt 3,037 ms and 478 MB of WAL before, 0.36 ms for the hold plus 0.16 ms for the delivery and 27 kB of WAL after. Tests (PostgreSQL): `SharedStoreTest.theDeliveryTableSkipsWebhooksWhenClaimingAndHoldsAWebhookAsAWhole`, `.aLargeBacklogForADeadReceiverIsLeftAloneWithTheSharedOutbox`, `.deliveriesThatWaitedTooLongAreFailedAndAuditedWithTheSharedOutbox`. After the independent review (implementation log): the hold lasts one back-off step from the end of the failed attempt (it was shortened by the attempt's duration), the expiry pass leaves a delivery alone that a replica is sending at that moment, the rest of a cancelled backlog is cancelled on a thread of its own (it waited for the delivery thread, which is busy for as long as anything is due), and a new signing secret ends a hold as a new URL does; tests `SharedStoreTest.theHoldCountsFromTheEndOfTheAttemptWithTheSharedOutbox`, `.expiryPassesOverADeliveryAnotherReplicaIsSending`, `.aCancelledBacklogDoesNotWaitForTheDeliveryThreadWithTheSharedOutbox`, `.aDeliveryBeingClaimedIsPassedOverByAnotherReplicaAtOnce`.
- **Category / Severity / Confidence:** Performance, scalability, database load / **Medium** (grows to High once a backlog
  passes a few hundred thousand rows, e.g. a bulk import while a receiver is down) / **Confirmed** by probe 1 for the
  costs, by code analysis for the control flow
- **Location:** `webhooks/JdbcDeliveries.java:57-69` (`enqueue`, no bound), `:72-85` (`claim`), `:88-97` (`postpone`),
  `:116-119` (`cancel`), `:122-124` (`purge`); `webhooks/WebhookService.java:722-768` (`attempt`), `:774-789`
  (`recordFailure`), `:700-720` (`attemptSafely`), `:617-632` (`Run.next`);
  `backend/src/main/resources/db/migration/V3__webhook_deliveries.sql` (indexes `(status, next_attempt_at)` and
  `(webhook_id, created_at)` only)
- **What happens.** A receiver stops answering (down, firewall, expired certificate) while entries keep changing. Nobody
  has to do anything unusual; a bulk import while it is down makes it large quickly.
  1. Every change inserts one row per subscribed event. `JdbcDeliveries.enqueue` has no limit and `purge` deletes only
     `status <> 'pending'`, so the dead webhook's pending rows accumulate without bound.
  2. Each attempt that gets no answer calls `postpone`, one `UPDATE` that moves **every** pending row of that webhook to
     the tried delivery's new time. The tried delivery goes through 8 attempts in about 10 h 43 min, is marked failed,
     and the rest are postponed once more by 6 h to 7.2 h (`recordFailure` returns `retryAt(at, 8, …)` also when it gives
     up). So the backlog loses one delivery per 17 to 20 hours and is rewritten 8 times in that time.
     Measured: 200,000 rows: 2.8 to 3.3 s, **380 MB of WAL** and +158 MB of table and index size per call;
     1,000,000 rows: **23.7 s** with `fsync=off`, i.e. at the 30 s `statement_timeout` on real storage.
  3. `postpone` leaves all those rows with the *same* `next_attempt_at`. When they come due, `claim` (called with
     `LIMIT 1`, once per delivery, inside the run's monitor) orders by `next_attempt_at, created_at, id`; the only usable
     index gives the first key, so PostgreSQL sorts the whole tie group to pick one row.
     Measured: 200,000 tied rows: 220 ms per claim and a 14 MB external sort; 1,000,000: 0.9 s and a 70 MB sort; 40
     claim+record pairs in a row at 1,000,000: **1.9 s per delivery**. Draining a backlog is therefore quadratic: about
     6 hours of sorting for 200,000 deliveries and days for a million, however fast the receiver answers.
  4. While the dead webhook's rows are due and the webhook is in the run's `busy`/`done` set, every other sender's claim
     (`webhook_id NOT IN (…)`) walks past all of them: 64 ms at 200,000 and 441 ms at 1,000,000 (1,000,000 rows "Removed
     by Filter"). `Run.next()` is `synchronized`, so healthy webhooks wait behind these claims.
  5. Past the statement timeout, `postpone` throws. `attemptSafely` catches it, records the failure a second time and
     returns `Outcome.ANSWERED`, so the webhook is not put aside for the run and its other deliveries are not postponed:
     each run then tries the next waiting delivery and runs the 30 s `UPDATE` again (cancelled each time after doing most
     of its work), and when the tried delivery was on its last attempt `webhook.delivery-failed` is audited twice.
     This step is by code analysis; I did not run the service against a million rows.
  6. The administrator's way out, disabling or deleting the webhook, runs `cancel`: the same whole-backlog `UPDATE`, on the
     request thread, after the webhook document was already changed.
- **Root cause:** the receiver's back-off is stored per delivery row instead of per webhook, the claim's order is not
  backed by an index, and nothing bounds or ages out pending deliveries.
- **Impact and growth:** linear WAL and bloat per attempt in the backlog size, quadratic drain time, and other webhooks'
  latency tied to the largest backlog. Every replica runs its own delivery loop, so the claim cost is paid per replica.
- **Code excerpt** (`JdbcDeliveries.java`):
  ```java
  String target = "COALESCE((SELECT t.next_attempt_at FROM dsp_webhook_delivery t WHERE t.id = ? AND t.status = 'pending'), " + NOW_PLUS + ")";
  return jdbc.update("UPDATE dsp_webhook_delivery SET next_attempt_at = " + target + " WHERE webhook_id = ? AND id <> ? AND status = 'pending'"
      + " AND next_attempt_at < " + target, triedId, in, webhookId, triedId, triedId, in);
  ```
  ```java
  + "SELECT id FROM dsp_webhook_delivery WHERE status = 'pending' AND next_attempt_at <= " + NOW_PLUS + " " + skipped
  + "ORDER BY next_attempt_at, created_at, id LIMIT ? FOR UPDATE SKIP LOCKED) RETURNING " + COLUMNS, JdbcDeliveries::row, args.toArray());
  ```
  `WebhookService.attemptSafely`: `return Outcome.ANSWERED;` after any `RuntimeException`, including one thrown by
  `deliveries.postpone(w.id(), d.id(), next)`.
- **Recommended fix:**
  1. Keep the back-off per webhook: a small table `dsp_webhook_hold (webhook_id PRIMARY KEY, until TIMESTAMPTZ)` written
     by one upsert instead of `postpone`'s rewrite, and claim per webhook the service is not holding (it knows the enabled
     ids): `WHERE webhook_id = ? AND status = 'pending' AND next_attempt_at <= now() ORDER BY next_attempt_at, created_at, id LIMIT 1 FOR UPDATE SKIP LOCKED`
     with `CREATE INDEX … ON dsp_webhook_delivery (webhook_id, next_attempt_at, created_at, id) WHERE status = 'pending'`.
     As a first step the index `(next_attempt_at, created_at, id) WHERE status = 'pending'` alone took the 200,000-row
     claim from 220 ms to **0.38 ms** in the probe (it does not help the `NOT IN` walk or the rewrite).
  2. Bound the backlog: fail pending deliveries older than a setting (say `WEBHOOK_MAX_AGE`, 72 h) in the hourly purge,
     one audit event with the count, and disable (audited, shown in the list) a webhook that has had no answer for that long.
  3. In `attemptSafely`, return `NO_ANSWER` when the failure came after the send, so a failed `postpone` still puts the
     webhook aside for the run; make `cancel` work in batches off the request thread.
- **Effort / regression risk:** M / Medium (delivery order and back-off tests need re-running; the migration must build its
  index `CONCURRENTLY` or accept a write lock on a table that may be large)
- **Regression test or measurement:** a PostgreSQL test that queues 50,000 deliveries for a webhook whose receiver refuses
  connections and 10 for a healthy one, then asserts (a) rows changed per failed attempt stay constant, (b) `EXPLAIN` of
  the claim shows no Sort node over the backlog, (c) the healthy webhook's 10 deliveries arrive within a few seconds,
  (d) after the age limit the backlog is failed and audited once. Re-run probe 1's `EXPLAIN (ANALYZE, BUFFERS)`.
- **Evidence:** probe 1 (plans show `Incremental Sort … Pre-sorted Groups: 1 Sort Method: external merge Disk: 14112kB`
  over `rows=200001`, and `Rows Removed by Filter: 1000000`); the code read as cited; `REMEDIATION_PLAN.md` Batch Q row
  DB-02 ("No index for the webhook purge and postpone … 3.3 ms … 0.28 ms") and the Batch F follow-up on the shared back-off.
- **Lead verification:** Reproduced by the lead in SQL on a table of 200,000 pending rows of 600 characters: the `postpone`-shaped `UPDATE` took 2,753 ms and wrote 222 MB of WAL; the claim's `SELECT` took 584 ms (sequential scan of 200,000 rows, external merge sort of 14,112 kB). Local PostgreSQL 16 with `fsync=off`, on a machine busy with other work, so real storage is slower.

#### P2-CLU-02: Without the database, one dead receiver fills the outbox for everyone, and the outbox is written whole under the lock that request threads need

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S–M. Fix incomplete (HOOK-02, HOOK-06).
- **Status:** fix incomplete for HOOK-02 / HOOK-06 (the caps and the 2 s flush are theirs; the README documents the cap
  but not that it is shared, nor how long a dead receiver holds it)
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): `FileDeliveries` holds a failing webhook in memory (for one back-off step from the end of the failed attempt) and records the tried delivery in place, so a dead receiver's backlog is not rewritten at each attempt; its limits on the number and size of waiting deliveries are shared among the enabled webhooks when there is more than one, so one dead receiver fills its own share and the others keep queueing; the outbox file is written after the lock is released, so queueing an event does not wait for the disk; deliveries expire as with the database. Tests: `WebhookLimitsTest.theFileOutboxSharesItsRoomAmongWebhooks`, `.writingTheFileDoesNotHoldUpQueueing`, `.theFileOutboxSkipsWebhooksWhenClaimingAndHoldsAWebhookAsAWhole`, `WebhooksTest.oneWebhooksBacklogLeavesRoomForAnothers`, `.theDeliveryLogShowsTheHoldAndATestEventEndsIt`, `.deliveriesThatWaitedTooLongAreFailedAndAudited`, `.aLargeBacklogForADeadReceiverIsLeftAlone`, and after the review `.theHoldCountsFromTheEndOfTheAttempt`, `.aCancelledBacklogDoesNotWaitForTheDeliveryThread`, `.changingTheAddressOrTheSecretEndsTheHold`.
- **Category / Severity / Confidence:** Reliability (lost events), performance / **Medium** / **Confirmed** by probe 3
- **Location:** `webhooks/FileDeliveries.java:127-143` (`enqueue`, the check on line 135), `:111-124` (`flush`);
  `webhooks/WebhookService.java:537-561` (`drainSafely` flushes every 2 s while runs follow each other), `:774-789`
- **What happens:**
  1. Receiver X is down. Its deliveries stay pending; as in P2-CLU-01 the backlog loses one delivery per 17 to 20 hours.
  2. The limits (100,000 deliveries or 33,554,432 payload characters) count all webhooks together. In the probe, X's
     backlog of **56,129** deliveries of about 600 characters reached the size limit.
  3. From then on `enqueue` refuses every new delivery, for every webhook: the probe's healthy webhook got `0` accepted,
     also after X had been postponed by 6 hours. Each refusal is logged and `webhook.delivery-dropped` is audited at most
     once a minute; nothing says which webhook holds the space. This lasts until an administrator disables or deletes X
     (and see P2-CLU-05 for when that is refused).
  4. While the outbox is that full, every claim, record or enqueue marks it dirty and the next flush serializes all of it
     and fsyncs inside `synchronized flush()`: **719 ms for a 51 MB file** in the probe, during which an `enqueue` from a
     request thread waited up to **323 ms** (the queueing of a change's deliveries runs on the thread that saves the
     entry). On slower storage both numbers grow with the fsync.
- **Root cause:** a global cap with no per-webhook share and no age limit; a whole-file rewrite under the store's monitor.
- **Impact and growth:** every integration loses events because of one; the loss continues for as long as the dead
  webhook stays enabled. Flush cost is linear in the outbox size and paid every 2 s while deliveries are worked on.
- **Code excerpt** (`FileDeliveries.enqueue`):
  ```java
  if (pending.size() >= maxPending || pendingChars + chars(d) > maxPendingChars) break;
  ```
- **Recommended fix:** count per webhook (for example each may hold at most half of both limits, or refuse only the
  webhook that is over its share and keep accepting the others); apply the same age limit and auto-disable as in
  P2-CLU-01; name the webhook holding the most in the `webhook.delivery-dropped` event. For the flush: take the snapshot
  (`new ArrayList<>(…)`) under the monitor and serialize and fsync outside it (one flusher at a time), as Batch J did for
  other stores.
- **Effort / regression risk:** S to M / Low
- **Regression test:** in `WebhookLimitsTest`: fill the outbox with one webhook's deliveries, then assert that another
  webhook's delivery is accepted and delivered; assert that `enqueue` returns within a few milliseconds while a flush of
  a full outbox is in progress (a `JsonMapper` wrapped to block in `writeValue`).
- **Evidence:** probe 3 output: `dead webhook's deliveries accepted before the outbox refused: 56129`, `healthy
  webhook's delivery accepted now: 0`, `after the dead webhook was postponed 6 h, healthy webhook's delivery accepted: 0`,
  `flush of the full outbox: 719 ms, file 51 MB`, `request-thread enqueue() issued 30 ms into a flush waited up to: 323 ms`.
- **Lead verification:** Code read by the lead (`FileDeliveries.enqueue`: one cap for all webhooks, under the store's monitor); the numbers are the reviewer's probe.

#### P2-ENT-03: Opening a list the portal sorts, and every user's "sponsored entries" query, wait up to 60 s behind background reads and then fail with 503

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S–M. Regression (Batches C and G together).
- **Status:** regression of ENT-08 and ENT-06 taken together: Batch C (`c7febdb`) added the scan permits and kept two connections back "so that page views and saves still get one"; Batch G (`ed8452e`, the ENT-08 fix) then made page one of a portal-sorted list a scan, and Batch E (`2a447bd`) did the same for the sponsored-entries query.
- **Remediation:** **Fixed in Batch P2-B** (`0e47ca6`): a scan someone waits for (`LdapDirectory.scanNow`: the portal-sorted list) takes a free background permit at once, else one of its own (one connection of a pool of three or more), and waits no longer than `LDAP_TIMEOUT_MS`; the sponsored-entries query is one plain search and scans only when it is cut short. With every background permit held, the list scan answered at once in `LdapPoolTest`; on the code before it failed with "The directory is busy with other long reads".
- **Category / Severity / Confidence:** Performance, availability / Medium / Confirmed by probe at the `LdapDirectory` level (`p1/PermitProbe.java`); the callers by code analysis.
- **Location:** `backend/src/main/java/com/winllc/dsp/ldap/LdapDirectory.java:439-448` (`scan`); `service/EntryService.java:513` (`sortHere`, reached from `list` at 448); `expiry/EntryExpiryService.java:226` (`sponsored`); `web/src/components/Layout.tsx:92-97`.
- **What happens:** `scan` takes one of `LDAP_POOL_SIZE - 2` fair permits (8 by default; 1 with a pool of 2 or 3) and waits for it up to six times the LDAP time-out, 60 s by default. Metrics and analysis jobs (4 + 2 threads by default, minutes each on a large directory), exports (on request threads) and the daily expiry run hold these permits for as long as they read. Two interactive paths now need one too:
  - page one of every list the directory does not sort itself. `docs/audit/REMEDIATION_PLAN.md` records that a stock OpenLDAP has no ordering rule for `cn`, `sn`, `uid`, `mail` and the other usual columns, so on OpenLDAP that is every list; page one is never served from `EntryListCache`;
  - `GET /api/sponsored`, which the page layout requests for every signed-in user when the licence has the entry editor or self service (stale after 5 minutes), and which scans once per definition of the user's directory that has entry expiry (none configured: no scan).

  While the permits are taken these requests park a servlet thread for up to 60 s and then answer 503 "The directory is busy with other long reads". Reads and saves of single entries are not affected.
- **Root cause:** One permit pool for background reads and interactive ones, with a wait sized for background work.
- **Impact and growth:** With the defaults it takes eight concurrent long reads (for example four dashboard jobs, two analyses and two exports), with `LDAP_POOL_SIZE=3` a single one. The number of parked request threads grows with signed-in users (one layout query each) and list views; Tomcat's default is 200 threads, and no other limit is configured in `application.yml`. A stalled directory lengthens it: a scan that gets no first entry within its 62 s response time-out is tried once more on a new connection (`LdapDirectory.java:465`; unlike `sortedPage`, a time-out is not excluded), holding its permit for about two minutes.
- **Code excerpt:**
  ```java
      int timeLimit = Math.max(1, settings.timeoutMs() / 1000) * 6;
      boolean permitted;
      try {
        permitted = scanPermits.tryAcquire(timeLimit, TimeUnit.SECONDS);
  ```
  ```java
    boolean truncated = ldap.scan(def.baseDn(), scope, filter, List.of(byDn ? "1.1" : sortAttr), sortMax, e -> {
  ```
- **Recommended fix:** Give interactive scans permits of their own (the two connections the pool already keeps back) and a wait no longer than `LDAP_TIMEOUT_MS`, so they are never queued behind jobs and fail fast. Read the sponsored entries with a plain `search` and fall back to the paged scan only when it is cut short. Do not retry a scan after a client-side time-out.
- **Effort / Regression risk:** S–M / Low.
- **Regression test or measurement:** In `LdapPoolTest`: pool of 10, eight scans blocked in their consumer; assert that the list's sort scan (the new interactive entry point) completes, and that it fails within the LDAP time-out when its own permits are taken. Load: repeat the first pass's benchmark B-1 (32 users) for page one on OpenLDAP while six metrics or analysis jobs and two exports run; record p99 and the 503 count before and after.
- **Evidence:** `p1/PermitProbe.java` (time-out 1 s, so the wait is 6 s instead of 60 s; output as printed):
  ```
  pool=10, long scans running=8
    search (an entry read, a save's read): 1 entry in 8 ms
    short scan (page 1 of a portal-sorted list): UNAVAILABLE http=503 after 6003 ms: The directory is busy with other long reads; try again shortly
  pool=10, long scans running=7
    search (an entry read, a save's read): 1 entry in 8 ms
    short scan (page 1 of a portal-sorted list): 10 entries in 11 ms
  pool=3, long scans running=1
    search (an entry read, a save's read): 1 entry in 12 ms
    short scan (page 1 of a portal-sorted list): UNAVAILABLE http=503 after 6004 ms: The directory is busy with other long reads; try again shortly
  ```
- **Lead verification:** The lead re-ran the reviewer's probe: with a pool of 10 and 8 long scans running, a short scan failed with 503 after 6,003 ms at a 1 s timeout (60 s at the default 10 s); with 7 long scans it took 9 ms; with a pool of 3, one long scan was enough.

#### P2-ENT-04: A drop-down label template takes quadratic time in the length of a directory value: one long value makes each option search cost seconds to minutes of CPU

- **Classification (lead):** severity **Medium**, confidence **Confirmed (reviewer's probe)**, effort S. First-pass gap.
- **Status:** first-pass gap (code older than 5792c26; ENT-07 bounded the patterns administrators type, not this fixed one).
- **Remediation:** **Fixed in Batch P2-B** (`0e47ca6`): runs of white space are made one space before the separators are tidied, the patterns are compiled once, and a value over 500 characters is cut in a label. 16,000 spaces: 1,695 ms before, under 1 ms now; 1,000,000 spaces: under 1 ms. `LabelTemplateTest` compares 200,000 random labels with the earlier clean-up.
- **Category / Severity / Confidence:** Performance, denial of service / Medium / Confirmed by probe for the cost (`p3`, `p7`); who can store such a value depends on the directory and the forms.
- **Location:** `backend/src/main/java/com/winllc/dsp/service/DirectoryOptions.java:105-121` (`applyTemplate`), called for every entry by `options` (127).
- **What happens:** For a drop-down with a label template (the demo configuration has one, `{cn} ({uid})`), each option's label is built from directory values and then cleaned with five `replaceAll` calls. The second, `\s+([,;:])`, retries from every position of a run of white space, so a value holding N white-space characters costs about N²/2 steps. A value of that kind can be written through the portal: `FormValidator.normalize` trims only the ends, a field has no length limit unless the form sets `maxLength`, and the entry API sets none on a value (`EntryRequests.Update` is `@NotNull Map<String, Object> values`). OpenLDAP and 389 Directory Server do not enforce upper bounds on string values; Active Directory does (not verified on any of them). Anyone who may edit an attribute that a template shows (their own `cn`, `displayName`, `title` in self service, for instance) can then make every computation of that drop-down's options slow: listing, searching (each new typed text is a cache miss) and the validation of a saved value that is that entry (`lookup` builds its label the same way). Not run end to end: it needs the Spring context.
- **Root cause:** A backtracking expression applied to unbounded, user-influenced text on a request thread; the patterns are also compiled again for each option.
- **Impact and growth:** Measured 0.5 s at 8,000 characters, 2.3 s at 16,000, 9.2 s at 32,000, 37 s at 64,000, for one label. Each request pins one core for that long; a few concurrent ones take the API's CPUs.
- **Code excerpt:**
  ```java
    return sb.toString()
        .replaceAll("\\(\\s*\\)|\\[\\s*]|<\\s*>", "")
        .replaceAll("\\s+([,;:])", "$1")
  ```
- **Recommended fix:** Collapse white space first (`\s{2,}` to one space), which makes every later step linear, or write the clean-up as one pass over the characters; cut each placeholder value to a few hundred characters before use; compile the patterns once.
- **Effort / Regression risk:** S / Low (the existing label tests pin the output).
- **Regression test or measurement:** `DirectoryOptions.applyTemplate("{cn} ({mail})", entry)` with `cn` = "a" + 100,000 spaces + "b" finishes within 100 ms and returns `a b (m@example.com)`.
- **Evidence:** `p3/.../RegexCost.java`:
  ```
  applyTemplate("{cn} ({mail})"), cn = 'a' + N spaces + 'b':
    N=  8000:    537 ms     N= 16000:   2328 ms     N= 32000:   9204 ms     N= 64000:  37219 ms
  ```
  `p7/Which.java` attributes it to the one expression (16,000 characters: `\s+([,;:])` 2,130 ms, each of the other four 0 to 1 ms).
- **Lead verification:** Not re-run by the lead. The measured cost (0.5 s at 8,000 white-space characters, 37 s at 64,000, for one label) is the reviewer's; who can store such a value depends on the directory and the forms.

#### P2-FEC-02: Editing an entry with a large multi-valued field (a group with thousands of members) freezes the tab: the dirty check is quadratic and runs twice per render

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap (code older than `5792c26`). The first pass treated large groups on the server (ENT-03, GRP-11, HOOK-01) but not in the browser.
- **Remediation:** **Fixed in Batch P2-B** (`0e47ca6`): `normalizeValues` de-duplicates with a set, and the form's two comparisons run once per change of what they compare (`useMemo`). 5,000 values: 238 ms before, 1.5 ms now; 20,000: 3,173 ms before, 11.5 ms now; 50,000: 15 ms.
- **Category / Severity / Confidence:** Performance, browser hang / Medium / Confirmed for the cost of the function (timed probe of the real `normalizeValues`); that it runs on every render of the form is conclusive code reading. Not measured in a browser.
- **Location:** `shared/src/validation.ts:386-396` (`normalizeValues`); `web/src/components/EntryForm.tsx:29-33` (`sameValues`), `:126` (`changedElsewhere`), `:139` (`dirty`).
- **What happens:** The demo configuration's group form has `member` as a multi-valued field (`f-member`), so the entry page's edit form holds every member DN. On every render of `EntryForm` (every keystroke in any field, since all values live in one state object), `changedElsewhere` and `dirty` each call `sameValues` for every field, and `sameValues` calls `normalizeValues` on both sides. `normalizeValues` removes duplicates with `out.includes(s)`, a linear search per value. With n members that is four quadratic passes per keystroke.
- **Root cause:** `Array.includes` used for de-duplication (the server's `FormValidator.normalize` uses a `LinkedHashSet`); the two comparisons are recomputed on every render instead of being memoized on their inputs.
- **Impact:** Measured for one `sameValues` call, and per render (two calls):

  | Members | one `sameValues` | per `EntryForm` render |
  |---|---|---|
  | 200 | 1.1 ms | 2 ms |
  | 1,000 | 7 ms | 14 ms |
  | 5,000 | 365 ms | 0.73 s |
  | 20,000 | 20.2 s | 40 s |
  | 50,000 | 112 s | 225 s |

  At 5,000 members, typing in the group's description field lags by about 0.7 s per character. At 20,000 the tab is unresponsive for tens of seconds as soon as Edit is pressed. On top of that the form renders one chip per member on every render, without memoization (not measured).
- **Code excerpt:**
  ```ts
  // shared/src/validation.ts
  const s = String(v).trim();
  if (s !== '' && !out.includes(s)) out.push(s);
  // EntryForm.tsx
  const changedElsewhere = mode !== 'create' && form.fields.some((f) => !sameValues(latest[f.attribute.toLowerCase()] ?? [], initial[f.attribute.toLowerCase()] ?? []));
  ...
  const dirty = form.fields.some((f) => !sameValues(values[f.attribute.toLowerCase()] ?? [], initial[f.attribute.toLowerCase()] ?? []));
  ```
- **Recommended fix:** (1) De-duplicate with a `Set` in `normalizeValues` (keeps order, same result). (2) `useMemo` for `changedElsewhere` on `[form, latest, initial, mode]` and for `dirty` on `[form, values, initial]`. (3) Consider not rendering a member field with more than a few hundred values as chips in the form at all; `MembersCard` already exists for that.
- **Effort / Regression risk:** S for (1) and (2) / Low. (3) is M.
- **Regression test or measurement:** Unit test: `normalizeValues` on 50,000 distinct DNs returns within 100 ms. Browser measurement for the lead: open a group with 5,000 members in edit mode, type 10 characters in another field, record the longest task in the Performance panel before and after.
- **Evidence:** `evidence-values-quadratic.txt` (table above).
- **Lead verification:** Code read by the lead (`normalizeValues` de-duplicates with `Array.includes`); the timings are the reviewer's, in Node, not in a browser.

#### P2-FEC-03: A field pattern the server accepts can freeze the browser tab on Save: the browser's copy of the check has no backtracking guard

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. Fix incomplete (ENT-07).
- **Status:** fix incomplete for ENT-07 / item 1.1 (the server got an input cap and a 50 ms budget; the browser runs the same pattern unbounded)
- **Remediation:** **Fixed in Batch P2-B** (`0e47ca6`): The browser runs a pattern only on values short enough that every way of matching them can be tried in a bounded number of steps (`steps` in `shared/src/validation.ts`, 10 million; `browserPatternLimit`): any value up to 4,096 characters for most patterns, a few hundred characters for one with three open counts, and none for an open count inside another or many in a row; it also refuses a repeated part that can match nothing and what `RegexCheck` refuses (counts above 1000, too many ways of matching nothing, lookbehinds without a small fixed window). `([A-Za-z]+ ?)+` on a 27-character value it refuses: 495 ms before (doubling with every character or two), not run now. The first version of this fix refused only nested counts; the review of the batch timed patterns without nesting at 11 to 57 seconds on values of 120 to 4,000 characters (`\d*\d*\d*\d*\d*\d*x`, `^(.*),(.*),(.*),(.*);$`), which is what the step bound closes: the worst value each of 37 patterns is now run on takes 64 ms at most on this machine. The form editor says when a pattern is checked on save only, or as it is typed only up to a length under 256 characters.
- **Category / Severity / Confidence:** Reliability, browser hang with loss of typed input / Medium / Confirmed by probe (Node 22, the same V8 engine as Chrome; not run in a browser).
- **Location:** `shared/src/validation.ts:278-289` (`browserPattern`), `:453-454` (`validateFieldValues`); called from `web/src/components/EntryForm.tsx:156` on submit. Server side for contrast: `util/SafeRegex.java` (`MAX_INPUT_LENGTH = 4096`, `MATCH_BUDGET_NANOS = 50_000_000L`).
- **What happens:** An administrator gives a field a pattern with a repeated group that can split its input in many ways. These are common idioms, and `SafeRegex.compile` (what `FormLinter` calls on save) accepts them. A user then types an ordinary value that does not match (for example a name with a digit or a hyphen at the end) and presses Save. `EntryForm.submit` calls `validateFormValues`, which runs `re.test(v)` synchronously on the main thread.
- **Root cause:** `RegexCheck` only refuses repeated parts that can match the empty string. Nested or ambiguous repetition is allowed, which is safe on the server because of the time budget, but `browserPattern` compiles the translated pattern to a plain `RegExp`.
- **Impact:** Measured time of one `validateFieldValues` call:

  | Pattern (accepted on save) | 25 chars | 27 chars | 29 chars |
  |---|---|---|---|
  | `([A-Za-z]+ ?)+` | 181 ms | 602 ms | 2,510 ms |
  | `(\w+\s?)+` | 195 ms | 753 ms | 2,746 ms |
  | `(a+)+` | 148 ms | 592 ms | 2,348 ms |

  Time roughly quadruples for every two more characters, so a 40-character value takes on the order of an hour. The tab is dead and whatever was typed in the form is lost. The same value sent to the server is answered within 50 ms with "could not be checked". Only the user's own tab is affected.
- **Code excerpt:**
  ```ts
  const re = browserPattern(field.pattern);
  if (re && !re.test(v)) return `"${v}" does not match the required format for ${field.label}`;
  ```
- **Recommended fix:** Make `translate` treat a quantified group that itself contains a quantifier or an alternation as not portable (throw `NotPortable`), so that such a pattern is "checked when the entry is saved" by the server, which has the budget. The form editor already shows that as a lint warning. This skips some harmless patterns in the browser (for example `[a-z0-9]+(-[a-z0-9]+)*`), which only moves their check to the server. Also skip the browser check for values longer than the server's 4,096 characters. A Web Worker with a timeout would be exact but is much more code.
- **Effort / Regression risk:** S / Low (the server check is unchanged and authoritative).
- **Regression test:** vitest: `validateFieldValues` with pattern `([A-Za-z]+ ?)+` and a 60-character non-matching value returns within 50 ms; `browserPattern('([A-Za-z]+ ?)+')` is `null`; the parity fixture still passes.
- **Evidence:** `evidence-redos.txt`; `ReProbe.java` output: `(a+)+`, `([a-z]+)*`, `(\w+\s?)+`, `(a|aa)+`, `([A-Za-z]+ ?)+`, `(x+x+)+y` all "accepted on save".
- **Lead verification:** Timed by the lead in Node 22: `([A-Za-z]+ ?)+` on a 29-character value that does not match took 2,456 ms (27 characters: 642 ms).

#### P2-FEC-07: Superseded background computations are never cancelled: after five quick changes on a slow directory the explorer is refused with 429, and abandoned charts announce themselves later

- **Classification (lead):** severity **Medium**, confidence **High confidence**, effort M. New (related to FE-06, FE-14).
- **Status:** new. Related to FE-06 and FE-14, which fixed where a result is written and what triggers a request, not what happens to the requests left behind.
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): a chart computation that became a background job is cancelled when the page has moved on from it: `useBackgroundQuery` (option `cancelAbandoned`) posts `/api/jobs/{id}/cancel` and marks the job seen (so it is not announced) when its chart was replaced by another, or, in the chart dialog, when the dialog is closed. It is left alone while another part of the page still shows the same chart, once it has finished, and when the explorer is left (its notification leads back there). Before it cancels, the tab asks the browser's other tabs whether one of them is waiting for the same job (the server gives equal requests of one person one job, and a cancel ends it for all of them): a tab that shows it answers and the job is left running; with no answer within a quarter of a second, or in a browser without `BroadcastChannel`, it is cancelled. Tests: `web/src/api/__tests__/request-cancel.test.tsx` (seven cases on charts: five quick changes leave one job running; three on tabs).
- **Category / Severity / Confidence:** Performance and resource use, request cancellation / Medium / High confidence: code analysis of the client and of `JobService`; not executed. The page reviewer may report the same from `ExplorerPage`; the root is in `hooks.ts`.
- **Location:** `web/src/api/client.ts:43-55` (`request` takes no `AbortSignal`); `web/src/api/hooks.ts:655-700` (`useBackgroundQuery`), `:773-778` (`useEvaluate`). Server: `jobs/JobService.java` (`runOrWait`, `start`, `maxActivePerUser`, default 5: `JOBS_MAX_ACTIVE_PER_USER`), `application.yml` `wait-millis` 2000.
- **What happens:** In the explorer and the dashboard editor's chart dialog, each settled change (400 ms debounce) of an option the server reads posts `/api/metrics/evaluate` under a new query key. If the directory is large enough that an evaluation outlasts 2 s, it becomes a background job. When the user changes the chart again:
  1. the query key changes; the previous request is not aborted (no signal is passed to `fetch`) and the previous job is not cancelled;
  2. the previous job keeps scanning the directory and counts against the user's five active jobs;
  3. the sixth change inside the scan time is answered 429 "You already have 5 computations running. Wait for one to finish, or cancel one." The query has `retry: false`, so the error stays until the user changes something again;
  4. the page stopped watching the superseded jobs (`watchJob` cleanup), so when each finishes `JobsMenu` raises a "… is ready" toast for a configuration the user abandoned.
- **Root cause:** No cancellation path from a superseded query to its request or its job.
- **Impact:** Grows with directory size (only evaluations slower than `wait-millis` are affected) and with the number of people exploring: each can keep five full scans running that nobody will look at. Type-ahead searches (`useOptionSearch`) have the same property on a smaller scale: every superseded keystroke's LDAP search runs to completion.
- **Code excerpt:**
  ```ts
  const res = await fetch(url, {
    method,
    headers,
    credentials: 'same-origin',
    body: ...
  });
  ...
  useEffect(() => (pending ? watchJob(pending.id) : undefined), [pending]);
  ```
- **Recommended fix:** (1) Let `request` take `signal` and pass TanStack's `({ signal })` through in the query functions, at least for `useEvaluate`, `useOptionSearch` and the list queries. (2) In `useBackgroundQuery`, for callers that opt in (`useEvaluate`), when the pending job changes or the component unmounts while the job is still active, post `/api/jobs/{id}/cancel` as a background request and mark it seen. Dashboards and saved analyses should not opt in: their jobs are meant to survive navigation.
- **Effort / Regression risk:** M / Medium (a job joined by a second tab showing the same chart would be cancelled for both; acceptable for ad-hoc charts, or check `target.type === 'evaluate'`).
- **Regression test or measurement:** vitest in `metrics-keep.test.tsx` style: first evaluate answers 202, change the widget, expect a POST to `/api/jobs/<id>/cancel`. Measurement for the lead: against a directory with a scan time above 2 s, make six attribute changes within the scan time in the explorer; before the fix the sixth shows the 429 and five toasts follow.
- **Evidence:** code read as listed; `JobService.start`: `long active = activeHere(user.key()) + activeElsewhere; if (active >= maxActivePerUser) { ... throw tooMany(active); }`.
- **Lead verification:** Not executed; same root as P2-FEP-04.

#### P2-FEP-04: Each audit filter change starts a server scan that cannot be cancelled; two abandoned ones use up the search limiter and the filter the user wants gets 429 with no retry

- **Classification (lead):** severity **Medium**, confidence **High confidence**, effort S (client), M (server). Consequence of the AUD-02 fix.
- **Status:** new consequence of the first-pass fix AUD-02 (Batch C added the limiter of 2 concurrent searches, 5 s wait, 20 s budget; the docs do not state what it does to search-as-you-type).
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): the audit page's search can be abandoned. The page sends an id of its browser tab with each search (`X-DSP-Search-Scope`); `AuditSearch` ends an older search of the same user and scope when a newer one starts (it checks every 256 events and while it waits for a place), frees its place and answers it 409 `superseded`. The browser's requests for the audit search, the entry list and the type-ahead search carry the query's abort signal. A text filter starts a search half a second after the last keystroke (300 ms before). When both places are taken the page asks again twice (after 1.5 s and 3 s) before it says so and offers **Try again**. The notice and its button stay, with the keyboard focus, while a retry runs. Searches that nothing can replace (exports, an entry's history, API clients) keep their place in the line while they wait. Tests: `AuditSearchTest.aNewerSearchOfTheSamePageReplacesTheOlderOne`, `.searchesWithoutAScopeAreServedInTheOrderTheyCame`, `AuditSearchScopeTest` (2), assertions in `AuditLogTest`, four cases in `request-cancel.test.tsx`, two in `audit.test.tsx`.
- **Category / Severity / Confidence:** Reliability, search-as-you-type / **Medium** / **High confidence** (mechanism from code on both sides; the timing needs a large audit log, so not run).
- **Location:** `web/src/pages/admin/AuditPage.tsx:279` (300 ms debounce), `:435` (`<ErrorAlert error={audit.error} />`); `web/src/api/hooks.ts:532-539` (`useAudit`, no `signal`; `api/client.ts` has no abort support at all); `web/src/main.tsx:16` (4xx never retried); backend `audit/AuditSearch.java:46-62, 152-166` (`limited`).
- **What happens:** on a large audit log a filter that matches few events scans until 2,000,000 events or 20 s.
  1. The administrator types an actor name with a pause after "jo", "john", "john.s" (each pause over 300 ms), or changes Category, Action and Outcome one after the other. Each change is a new query key, so three requests are sent; none of the earlier ones is cancelled, and the server would not notice a cancelled request anyway.
  2. The first two hold both places of the semaphore for up to 20 s each. The third, the one the user wants, waits 5 s and is answered 429 "Other audit searches are running; try again in a moment".
  3. 4xx answers are not retried (`retry: … !(status >= 400 && status < 500)`), the page keeps the previous rows (`placeholderData`) under the error, and there is no "Try again": the user has to change a filter away and back. A second administrator and the export share the same two places (the token-authenticated event feed in `AuditEventsController` does not go through `AuditSearch`; not affected).
- **Root cause:** the limiter treats every search as wanted; the page produces unwanted ones on every keystroke group and cannot withdraw them.
- **Impact:** intermittent "busy" errors on the audit page exactly when the log is large; grows with audit size and with the number of administrators searching or exporting. Per replica (the semaphore is per instance), so behaviour also differs with replica count.
- **Recommended fix (client):** treat 429 with code `busy` as retryable for this query (`retry: (n, e) => e instanceof ApiError && e.status === 429 && n < 3`, `retryDelay` 2–5 s) and add a "Try again" button next to the error (`audit.refetch()`); lengthen the debounce for the text filters or search on Enter. **(server, for the audit slice):** let a newer search of the same session supersede its older one (a per-session token checked inside the scan loop), which is what frees the place.
- **Effort / Regression risk:** S client, M server / Low.
- **Regression test / lead repro:** with an audit table of a few million rows (or `AuditSearch.budgetNanos` raised and a slow store in a test), open `/admin/audit`, type three different rare actor names 1 s apart; expect the third to show the 429 text after about 5 s. After the fix: the third result appears without an error.
- **Evidence:** read `AuditPage.tsx`, `useAudit`, `client.ts` (no `signal`), `main.tsx`, `AuditSearch.limited`, `AdminAuditController` (page and export both go through `limited`).
- **Lead verification:** Not run: it needs an audit log of millions of events. Same root as P2-FEC-07 (no request cancellation in the API client).

#### P2-GRP-02: Governance timeouts do not cover the response body: a stalled answer hangs threads, and leaks the lookup permits and the breaker's probe for good

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. Fix incomplete (GRP-01, GRP-20).
- **Status:** fix incomplete for GRP-01 and GRP-20 (the timeouts, the 16-permit limit and the breaker came with those fixes).
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): `GovernanceClient` reads the response body under the call's deadline (`CappedBody`), with a backstop 2 s later that closes the connection, so a console that sends its headers and then stalls fails at the time-out (4 s for a lookup) like one that never answers; the permit of a list lookup and the breaker's probe are given back on every path. Tests: `GovernanceClientTest.anAnswerThatStallsHalfWayFailsLikeAnyOther`, `.stalledLookupsOfAListGiveTheirPermitsBack`, `.aProbeWhoseAnswerStallsDoesNotKeepTheBreakerShut`.
- **Category / Severity / Confidence:** Reliability, resource exhaustion / **Medium** / Confirmed by probe 1.
- **Location:** `groups/GovernanceClient.java:173` (`request`: `.timeout(timeout)`), `:205` (`send`), `:336-354` (`start`), `:140-145` (`admitted`).
- **What happens:** on JDK 21 the request timeout ends when the response headers arrive. If the console, a proxy or the network then stops delivering the body without closing the connection:
  1. `http.send` never returns. This affects `lookup` (a group's page and the request form), `submit`, and `state` ("My requests" and the refresh job).
  2. In `lookupAll` the `whenComplete` that releases the permit never runs. After 16 such lookups `inFlight.tryAcquire()` always fails, so every list shows every uncached governed group as not requestable until the process restarts.
  3. A stalled call is never counted as a failure, so the breaker does not open. If it was open and the stalled call was its probe, `probing` stays true and `admitted()` answers false for every caller, even after the console recovers.
  4. The refresh job hangs on one of the four scheduler threads. With `fixedDelay` it never runs again on that replica.
- **Root cause:** `HttpRequest.timeout` is the only deadline, and `CappedBody` has none of its own.
- **Impact:** needs a connection that goes quiet mid-response (a firewall dropping state, a pod killed without a reset, an overloaded proxy). Each occurrence costs a thread or a permit permanently, so the damage accumulates with uptime.
- **Code excerpt:**
  ```java
  res = http.send(request(method, path, body, timeout, idempotencyKey), CappedBody.handler(MAX_ANSWER_BYTES));
  ```
  ```java
  if (!inFlight.tryAcquire()) return null;
  ...
  http.sendAsync(request("GET", lookupPath(system, dn), null, LOOKUP_TIMEOUT, null), CappedBody.handler(MAX_ANSWER_BYTES))
      .whenComplete((res, err) -> {
        pending.remove(key, f);
        inFlight.release();
  ```
- **Recommended fix:** give the body its own deadline, so both paths fail like any other I/O error:
  ```java
  static HttpResponse.BodyHandler<String> handler(int max, Duration within) {
    return info -> {
      CappedBody b = new CappedBody(max, info.headers().firstValueAsLong("Content-Length").orElse(-1));
      CompletableFuture.delayedExecutor(within.toMillis(), TimeUnit.MILLISECONDS).execute(b::tooSlow);
      return b;
    };
  }
  private void tooSlow() {   // HttpTimeoutException is an IOException: send() counts it as a failure
    if (body.completeExceptionally(new HttpTimeoutException("its answer did not finish in time")) && subscription != null) subscription.cancel();
  }
  ```
  (`subscription` should then be volatile.) As a second guard, bound the synchronous path with `sendAsync(...).get(timeout + 1 s)` and cancel the future on timeout.
- **Effort / Regression risk:** S / Low.
- **Regression test:** a stub that sends headers and part of a body, then stalls. `lookup` must throw within the lookup timeout plus a margin. After 16 stalled lookups in `lookupAll`, a later `lookupAll` must open new connections. A stalled probe must not leave `admitted()` false once the breaker's time has passed.
- **Evidence:** probe 1 (results under Coverage); the production image is `ubi9/openjdk-21-runtime` (`backend/Dockerfile`).
- **Lead verification:** The lead re-ran the reviewer's probe: a lookup with a 4 s timeout had not returned after 20 s; the second list call opened no connection; 0 of 16 permits were left.

#### P2-INF-02: The high-availability setup leaves the web tier a single point of failure

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. New.
- **Status:** new (the README claim and the HA values were not examined in the first pass).
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): the chart's `dsp.spread` helper gives a workload with more than one replica a soft spread over nodes (`ScheduleAnyway`; the operator's `topologySpreadConstraints` replace it); `templates/pdb.yaml` renders a PodDisruptionBudget for the web tier too (`web.podDisruptionBudget`); `ci/ha-values.yaml` runs two web replicas; `NOTES.txt` warns when several API replicas sit behind one web replica; the README sentence is corrected. CI's step "Check the availability defaults" asserts two budgets, two web replicas and the spread for the HA values, and no spread rule for one replica. A warning and not a refusal, so that installations that run one web replica today still upgrade. Checked with `helm template`; no cluster.
- **Category / Severity / Confidence:** Availability / Medium / Confirmed (render).
- **Location:** `deploy/helm/directory-services-portal/values.yaml` (`web.replicaCount: 1`, `affinity: {}`,
  `topologySpreadConstraints: []`), `templates/pdb.yaml`, `ci/ha-values.yaml`, chart `README.md`
  ("Several API replicas (high availability)").
- **What happens:** With the documented HA values the API runs 3 replicas with a rolling update and a
  PodDisruptionBudget. Every request still passes through the web tier, which keeps 1 replica, has no
  PodDisruptionBudget and no spread rule. The README says the result is that "upgrades and node drains
  don't interrupt the portal".
- **Root cause:** The HA work covered the API only. `pdb.yaml` is rendered for the API alone
  (`{{- if gt (int .Values.api.replicaCount) 1 }}`), and nothing derives the web tier's replica count,
  budget or spread from the API's.
- **Impact:** A drain of the node that runs the web pod, or its failure, takes the whole portal down while
  three healthy API pods run. On a drain the outage lasts until a new web pod is ready elsewhere. On a
  node failure it lasts until the pod is evicted, which by Kubernetes' default tolerations
  (`node.kubernetes.io/unreachable`, 300 s) is about five minutes. Nothing guarantees that the three API
  pods are on different nodes either (only the scheduler's soft default spreading), so the failure of
  one node can still take all of them; a PodDisruptionBudget covers drains, not failures.
- **Code excerpt:**
  ```yaml
  # values.yaml
  # The web tier is stateless and may run more than one replica.
  replicaCount: 1
  ```
  ```
  # chart README
  With more than one replica the chart renders a PodDisruptionBudget (`api.podDisruptionBudget`)
  and, ... a `RollingUpdate` strategy ..., so
  upgrades and node drains don't interrupt the portal.
  ```
- **Recommended fix:**
  1. Render a web PodDisruptionBudget when `web.replicaCount > 1`, and set `web.replicaCount: 2` in
     `ci/ha-values.yaml` and the README's "Step 2".
  2. Default soft spread for both workloads when they have more than one replica
     (`topologySpreadConstraints` on `kubernetes.io/hostname`, `whenUnsatisfiable: ScheduleAnyway`), with
     the existing values as overrides.
  3. Fail or warn in NOTES when `api.replicaCount > 1` and `web.replicaCount == 1`.
  4. Correct the README sentence until then.
  The nginx sign-in limit is counted per web pod, so two web pods double the web tier's effective
  limit; the API's own limiter is unaffected.
- **Effort / regression risk:** S / low (defaults for single-replica installs unchanged).
- **Regression test:** CI: `helm template -f ci/ha-values.yaml` must contain two PodDisruptionBudgets and
  a web Deployment with `replicas: 2`.
- **Evidence:** Probe 5.

---
- **Lead verification:** Read by the lead: `web.replicaCount: 1`, `pdb.yaml` renders for the API only, and the chart README says node drains don't interrupt the portal.

#### P2-INF-03: Container logs grow without bound in the Docker package and the compose files

- **Classification (lead):** severity **Medium**, confidence **High confidence**, effort S. First-pass gap.
- **Status:** first-pass gap.
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): the repository's compose files give every service `max-size` (`LOG_MAX_SIZE`, default 100m). In the Docker/Podman package `engine.sh` reads the engine's log driver and adds `docker-compose.logging.yml` (Docker `json-file`: `LOG_MAX_SIZE` 50m in `LOG_MAX_FILES` 5 files) or `docker-compose.logging.podman.yml` (Podman `k8s-file`: one file of `LOG_MAX_SIZE`); another driver is left alone, and `LOG_ROTATION=off` keeps the engine's settings. The package README and the settings template say that lines older than the rotation are gone from `./portal.sh logs`. An overlay instead of a block in the compose file, so that a driver the operator chose is not replaced. CI checks the merged configuration of the package for both engines and inspects the log configuration of the running containers on Podman. **Not run here** (no container engine): `docker compose config` accepts the files with each overlay.
- **Category / Severity / Confidence:** Reliability / Medium / High confidence (Docker's default
  behaviour; not run, no daemon).
- **Location:** `deploy/package/docker/docker-compose.yml`, `docker-compose.yml`, `docker-compose.demo.yml`
  (no `logging:` key on any service); `web/nginx/nginx.conf` (`access_log /dev/stdout main;`);
  `application.yml` (`stdout: ${ENS_AUDIT_STDOUT:true}`); `deploy/package/docker/README.md`
  ("Requirements: Linux with about 2 GB of disk").
- **What happens:** The API writes its log and, by default, every audit event as a JSON line to stdout;
  nginx writes one access-log line per request to stdout (the web client polls in the background, so an
  open tab produces lines continuously). Docker Engine's default `json-file` driver keeps all of it in
  one file per container and never rotates unless `max-size` is set. The compose files set no logging
  options, and neither `README.md` nor the package README mentions log rotation.
- **Root cause:** The deployment relies on the engine's defaults; the Helm path is covered by the
  kubelet's rotation, the native path by journald, the Docker path by nothing.
- **Impact:** On a long-running host `/var/lib/docker/containers/*/*-json.log` grows until the disk is
  full. With Docker's default layout the named volumes are on the same filesystem, so the data volume
  fills with it: the audit store can no longer append and readiness fails (`auditLog`, `diskSpace`;
  what audited actions then do was not checked in this slice). The package README points operators at
  `./portal.sh logs api` for the audit lines ("audit events are raw JSON lines on it"), so truncating the
  file by hand to recover discards that copy. Podman with the
  journald driver is bounded by journald; Podman's `k8s-file` driver is unbounded by default as well.
- **Code excerpt:**
  ```yaml
  # deploy/package/docker/docker-compose.yml (api service; web is the same)
  restart: unless-stopped
  env_file: .env
  ...
  read_only: true
  tmpfs:
    - /tmp
  mem_limit: ${API_MEMORY_LIMIT:-1536m}
  ```
- **Recommended fix:** Add bounded logging to both services in all three compose files, sized from
  `.env`, for example `logging: { driver: "${LOG_DRIVER:-json-file}", options: { max-size:
  "${LOG_MAX_SIZE:-50m}", max-file: "${LOG_MAX_FILES:-5}" } }`, and document in the package README that
  audit events on stdout are subject to that rotation, so a forwarder must keep up or
  `ENS_AUDIT_FILE` (which rolls daily and at 100 MB, kept `ENS_AUDIT_FILE_KEEP` days) should be used.
  Check that podman-compose passes the options (CI already runs two podman-compose versions).
- **Effort / regression risk:** S / low. An operator who relied on unbounded history loses lines older
  than the rotation; say so in the upgrade notes.
- **Regression test:** CI package job: `docker inspect -f '{{json .HostConfig.LogConfig}}'` on both
  containers shows `max-size`.
- **Evidence:** `grep -n "logging\|max-size" deploy/package/docker/docker-compose.yml docker-compose*.yml`
  finds nothing; `grep -i "log rotation\|max-size\|log-opt\|json-file"` over `README.md`, the package
  README and `docs/audit` finds nothing.

---
- **Lead verification:** Not run (no Docker here). That no compose file sets `logging:` was searched for by the reviewer.

#### P2-INF-04: With the default limits the API containers run the serial collector; nothing chooses a collector, and the first pass measured G1

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S (flag), M (with the memory measurement). New.
- **Status:** new.
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): G1 is named and the heap is 60% of the memory limit (`-XX:+UseG1GC -XX:MaxRAMPercentage=60.0`) in the image's `JAVA_OPTS`, the chart's default `api.javaOpts`, the systemd unit and the package's settings template, which say why. The decision follows four measured configurations under a 1,536 MiB limit (M-6 below: longest pause 435 ms with the serial collector, 22 ms with G1). G1 with the previous 75% peaked at 1,487 MiB of the limit, so the heap share was lowered with it; the cost is recorded in M-6. CI checks in the built image that the JVM under a 1,536 MiB limit reports G1 and the 60% heap. A `JAVA_OPTS` set by an operator is used unchanged.
- **Category / Severity / Confidence:** Performance (JVM) / Medium / High confidence for the mechanism
  (HotSpot ergonomics; probe 8 shows the non-server-class choice), impact not measured.
- **Location:** `backend/Dockerfile` (`JAVA_OPTS`), `deploy/helm/.../values.yaml` (`api.javaOpts`,
  `api.resources.limits.memory: 1536Mi`), `deploy/package/docker/docker-compose.yml`
  (`mem_limit: ${API_MEMORY_LIMIT:-1536m}`), `deploy/package/native/directory-services-portal.service`.
- **What happens:** No deployment passes a `-XX:+Use...GC` flag. HotSpot then picks G1 only on a
  "server class" machine: at least 2 CPUs and at least about 1,792 MB of physical memory (2 GB less
  256 MB), where a container's memory limit counts as the physical memory. The default limit in Helm and
  in both compose files is 1,536 MiB, so the JVM selects SerialGC there. The native package on a host
  with more than 2 GB gets G1. The first pass's performance baseline ("G1 with a 1 GB heap: about 1,000
  young pauses in 13 minutes") was taken on a development machine and so describes a collector the
  default containers do not run.
- **Root cause:** The collector is left to ergonomics, and the default memory limit sits just under the
  threshold. The base image's own launcher (`run-java.sh`, which as far as I know adds GC options of its
  own; not checked offline) is bypassed by the Dockerfile's `ENTRYPOINT`.
- **Impact:** SerialGC collects with one thread and stops every application thread for the whole of a
  young or full collection. With `-XX:MaxRAMPercentage=75.0` the heap is 1,152 MiB; this workload puts
  large short-lived graphs on it (analysis results of tens of MB, exports of up to 100,000 audit events
  or 10,000 entries, list views that sort up to `LIST_SORT_MAX_ENTRIES` entries), so old-generation
  collections of a heap that size are single-threaded pauses during which all 200 request threads and
  the probes (5 s timeout) wait. The Helm default has no CPU limit, so the cores that G1's parallel and
  concurrent phases would use are available and unused. Raising the limit past 1,792 MiB silently
  changes the collector (and its native-memory overhead), which makes sizing advice unpredictable.
  The size of the pauses is not measured here.
- **Code excerpt:**
  ```dockerfile
  ENV DATA_DIR=/data PORT=3001 JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError"
  ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar \"$@\"", "--"]
  ```
  ```yaml
  # values.yaml
  javaOpts: "-XX:MaxRAMPercentage=75.0"
  resources:
    requests: { cpu: 250m, memory: 768Mi }
    limits:   { memory: 1536Mi }
  ```
- **Recommended fix:** Decide the collector instead of inheriting it, and make it the same in the image,
  the chart default and the unit:
  1. Add `-XX:+UseG1GC` (what was measured, and what the native package already runs) to the image's
     `JAVA_OPTS`, the chart's `api.javaOpts` default and the unit's `ExecStart`.
  2. Then check the non-heap budget rather than assume it: 25 % of 1,536 MiB is 384 MiB for metaspace,
     code cache, 200 Tomcat thread stacks, direct buffers and G1's own structures. Run the load test with
     `-XX:NativeMemoryTracking=summary` and read `jcmd <pid> VM.native_memory summary` and the container's
     peak RSS; if the margin is thin, lower `MaxRAMPercentage` or raise the default limit. A cgroup
     out-of-memory kill gives exit 137 with no `system.stopped` audit event, which is worse than the
     `ExitOnOutOfMemoryError` path.
  3. State in `values.yaml` and `env.template` that the collector is fixed and why.
- **Effort / regression risk:** S for the flag; M with the measurement. Risk: G1 uses more native memory
  than Serial, hence step 2 before shipping.
- **Regression test:** CI image job: `docker run --rm -m 1536m --entrypoint sh dsp-api:ci -c 'java $JAVA_OPTS -Xlog:gc -version'`
  must print `Using G1`.
- **Evidence:** Probe 8: default `UseG1GC = true {ergonomic}` on the host; with
  `-XX:+NeverActAsServerClassMachine` or `-XX:ActiveProcessorCount=1`, `UseSerialGC = true {ergonomic}`;
  `-XX:MaxRAM=1536m` alone keeps G1 (so the flag cannot emulate the container). The
  `NeverActAsServerClassMachine` run also switches the JIT to client mode (`CICompilerCount = 1`, 32 MB
  code cache); that part is an effect of the flag, not of a small container. **Not verified:** the
  selection inside a real 1,536 MiB cgroup (the host is cgroup v1 and creating cgroups is outside the
  scratch folder), and whether the UBI base image sets a `JAVA_TOOL_OPTIONS` default (no image offline).
  Check for the lead: `docker run --rm -m 1536m --entrypoint java <api image> -XX:MaxRAMPercentage=75.0 -Xlog:gc -version`
  (expected: `Using Serial`).

---
- **Lead verification:** Run by the lead under a real memory limit (cgroup v1, JDK 21.0.13, 4 CPUs): 1,536 MiB gives "Using Serial" with a 1,152 MiB heap; 1,792 MiB and 2,048 MiB give G1. Pause lengths under load were not measured, and the image's own JDK build was not run.

#### P2-ENT-05: Schema import: 1,000 spaces after the word "objectclass" cost 4 s, 2,000 cost 20 s; the 2,000,000-character limit allows a request that never finishes

- **Classification (lead):** severity **Low**, confidence **Confirmed (reviewer's probe)**, effort S. First-pass gap.
- **Status:** first-pass gap (code older than 5792c26).
- **Remediation:** **Fixed in Batch P2-B** (`0e47ca6`): the runs of white space in `DEFINITION_START` are possessive. 1,000 spaces: 1,759 ms before, 1 ms now; 200,000: 23 ms; the request's limit of 2,000,000 characters: 98 ms.
- **Category / Severity / Confidence:** Performance, denial of service (administrators only) / Low / Confirmed by probe (`p3`).
- **Location:** `backend/src/main/java/com/winllc/dsp/ldap/SchemaMapper.java:104-106` (`DEFINITION_START`), `129` (`parseText`); `web/AdminSchemaController.java:87` (`importText`); `web/dto/SchemaRequests.java:62`.
- **What happens:** `POST /api/admin/schema/import` (administrator, feature `SCHEMA_TRANSFER`) runs an expression with three adjacent optional white-space runs. After a keyword that is followed by white space and no parenthesis, the engine tries every split of the run: cubic time. By extrapolation 20 kB of such text takes hours, on a request thread that cannot be cancelled.
- **Root cause:** `\s*:?\s*(\{\d+\})?\s*\(` with greedy, backtracking quantifiers.
- **Impact and growth:** One core per request until the process restarts. Only an administrator (or someone with an administrator's session) can send it.
- **Code excerpt:**
  ```java
  private static final Pattern DEFINITION_START = Pattern.compile(
      "(olcAttributeTypes|attributeTypes|attributetype|olcObjectClasses|objectClasses|objectclass)\\s*:?\\s*(\\{\\d+\\})?\\s*\\(",
      Pattern.CASE_INSENSITIVE);
  ```
- **Recommended fix:** Possessive quantifiers (`\\s*+:?\\s*+(\\{\\d+\\})?\\s*+\\(`): the three runs cannot overlap in a match, so nothing else changes.
- **Effort / Regression risk:** S / Low.
- **Regression test or measurement:** `SchemaMapper.parseText("objectclass" + " ".repeat(200_000) + "x", "custom")` returns within 1 s with no definitions; the existing schema import tests still pass.
- **Evidence:** `p3/out.txt`: `N=1000: 4048 ms`, `N=2000: 20572 ms`; the run was stopped by its 100 s limit during N=4,000.
- **Lead verification:** Not re-run by the lead. Administrators only.

#### P2-ENT-08: The kept list order holds ten full lists; above 100,000 matches nothing is kept and every page sorts again

- **Classification (lead):** severity **Low**, confidence **Confirmed (reviewer's probe)**, effort S. New (Batches C and G).
- **Status:** new (Batch C added the cache, Batch G raised a list to `LIST_SORT_MAX_ENTRIES`; the per-user key and the total are recorded choices, their consequence is not).
- **Remediation:** **Fixed in Batch P2-B** (`0e47ca6`): the kept order is shared by everyone who reads the same definition, filter and sort (it holds only DNs; each page's entries are read for the person asking), so ten users paging one list keep one order, and a list as long as `LIST_SORT_MAX_ENTRIES` is kept whatever the setting (a startup warning above 100,000).
- **Category / Severity / Confidence:** Performance, scalability / Low / Confirmed by probe (`p6`).
- **Location:** `backend/src/main/java/com/winllc/dsp/service/EntryListCache.java:32`, `36`, `63`; `service/EntryService.java:101`.
- **What happens:** The cache holds 100,000 DNs in all, keyed by user. A definition with 10,000 or more matches fills a tenth of it per user and sort, so the eleventh user to open such a list evicts the first, whose next "next page" scans and sorts 10,000 entries again (and needs a scan permit, P2-ENT-03). The order does not depend on the user (access is checked before the cache is used), so the key multiplies both memory and scans by the number of users. Separately, `LIST_SORT_MAX_ENTRIES` has no upper bound, and a list longer than 100,000 is silently not kept: with the setting above that, every page of a large list is a full scan and sort.
- **Root cause:** Per-user keys with a fixed total; a size check that skips instead of clamping or warning.
- **Impact and growth:** Grows with concurrent users of large lists on directories that cannot sort (stock OpenLDAP).
- **Code excerpt:**
  ```java
    remove(key);
    if (dns.size() > MAX_DNS) return;
  ```
- **Recommended fix:** Key the kept order by definition, filter, sort and order only (drop the user); size the total from `LIST_SORT_MAX_ENTRIES` (for example 20 lists) and log once, at start, when the setting exceeds what can be kept.
- **Effort / Regression risk:** S / Low.
- **Regression test or measurement:** In `EntryListPortalSortTest` (or a unit test of `EntryListCache`): two users paging the same search share one kept order (one scan); a start with `LIST_SORT_MAX_ENTRIES=200000` warns.
- **Evidence:** `p6/.../ListCacheProbe.java`: `11 users each paged a 10,000-entry list: lists kept = 10, DNs held = 100000, user1's still kept = false`; `one list of 100001 DNs ...: kept = false`.
- **Lead verification:** Not re-run by the lead.

#### P2-FEP-10: Permissions matrix merges same-named subjects of different LDAP directories into one row, and its rendering is O(subjects × definitions × grants)

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap (PERFORMANCE_REPORT has no entry for this view).
- **Remediation:** **Fixed in Batch P2-I** (`a89f23c`): the matrix has a row per person or group and LDAP directory, and names the directory when there are several; rows and cells are worked out once per list of grants, and a cell is one look-up in a map instead of a search of all grants. Tests in `components/__tests__/permissions.test.tsx` (three fail with the fix switched off). The rendering time with thousands of grants was not measured, before or after.
- **Category / Severity / Confidence:** Functional bug (display) and measured inefficiency / **Low** / the merge: **Confirmed by code analysis**; the cost: **Confirmed by probe** (the expression timed in Node, not the React render).
- **Location:** `web/src/pages/admin/PermissionsPage.tsx:287` (`Matrix`), and the row key built from `` `${g.subjectType}:${g.subject.toLowerCase()}` `` a few lines above.
- **What happens:** (a) rows are keyed by type and name only, so `jsmith` of Corporate and `jsmith` of Partners (different people, P2-FEP-05) are one row, and each cell shows whichever grant `find` meets first; revoking from the matrix acts on that one. (b) every cell runs `grants.find(…)` with a string built per comparison; the table is not virtualised.
- **Measured (`probe-matrix.mjs`, lookup only):** 100 subjects/10 definitions/300 grants 10 ms; 500/20/1,500 284 ms; 1,000/20/3,000 1.1 s; 2,000/30/6,000 3.2 s; 5,000/30/10,000 14.7 s — per render of the matrix, i.e. again after every grant or revoke.
- **Code excerpt:** ``const g = grants.find((x) => x.definitionId === d.id && `${x.subjectType}:${x.subject.toLowerCase()}` === key);``
- **Recommended fix:** build once per `grants` change (`useMemo`) a `Map` keyed by `` `${definitionId}|${directory ?? defDirectory}|${type}:${subject.toLowerCase()}` `` and key rows with the directory included; show the directory in the row label when more than one directory is configured; page or virtualise rows above a few hundred.
- **Effort / Regression risk:** S / Low. **Regression test:** vitest with two grants for the same login in two directories expecting two rows; a render-time budget test with 1,000 subjects.
- **Evidence:** read `PermissionsPage.tsx`; ran `probe-matrix.mjs`.
- **Lead verification:** The lookup was timed by the reviewer in Node, not as a React render.

#### P2-GRP-10: "My requests" asks the console about each open governed request in turn on the request thread

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap (the mirror on view is older than `5792c26`; GRP-05 added the job and kept this).
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): `GroupService` asks for the states of all the user's open governed requests together (`GovernanceClient.states(ids, budget)`) and waits at most 1.5 s for them; a request whose state did not arrive is shown with its stored state. Measured in the test: the states of 10 requests of a console that answers each in 300 ms arrive in about 0.32 s (one after the other: 3 s). Tests: `GovernanceClientTest.theStatesOfSeveralRequestsAreAskedForTogether`, `.statesTheConsoleDoesNotGiveInTimeAreLeftOut`, `GovernedRequestsTest.myRequestsDoesNotWaitForASlowConsole`.
- **Category / Severity / Confidence:** Performance / **Low** / Confirmed by code analysis.
- **Location:** `groups/GroupService.java` `requests(user, "mine")` and `mirror(r)` (`:382-392`).
- **What happens:** up to 25 sequential `state` calls with a 10 s timeout each. A console that answers in 2 s makes the page take 50 s; the breaker only helps once five calls have failed.
- **Code excerpt:**
  ```java
  for (AccessRequests.Request r : requests.ofRequester(user.key())) out.add(view(mirror(r), reviewer.name(r.definitionId()), false));
  ```
- **Recommended fix:** show the stored state (the job refreshes it every 15 minutes), and refresh on view only requests whose state is older than about a minute, in parallel, within a budget like the list's 1.5 s.
- **Effort / Regression risk:** S / Low.
- **Regression test:** a stub with 1 s latency and 10 open governed requests; the call must return within 2 s.
- **Evidence:** code read.
- **Lead verification:** Code analysis by the reviewer; not measured.

#### P2-INF-07: The chart drops `-XX:+ExitOnOutOfMemoryError` when `api.javaOpts` merely mentions another OutOfMemoryError option

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. Fix incomplete (INF-04).
- **Status:** fix incomplete for INF-04.
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): the chart adds `-XX:+ExitOnOutOfMemoryError` unless `api.javaOpts` matches `(Exit|Crash)OnOutOfMemoryError`; a heap-dump option or `OnOutOfMemoryError=` keeps the flag. CI's "Check the availability defaults" renders four cases (heap dump, `OnOutOfMemoryError`, the flag turned off, the crash flag).
- **Category / Severity / Confidence:** Reliability / Low / Confirmed (probe 3).
- **Location:** `deploy/helm/directory-services-portal/templates/_helpers.tpl` (`dsp.javaOpts`).
- **What happens:** The helper adds the exit flag unless the operator's options contain the substring
  `OutOfMemoryError`. The remediation log leaves heap dumps to operators with
  `-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=...`; an operator who adds exactly that to
  `api.javaOpts` loses the exit flag, and the JVM again carries on after an out-of-memory error, which
  is the state INF-04 set out to end. `-XX:OnOutOfMemoryError=...` has the same effect. In the image,
  the unit and compose the flag is literal and identical (`-XX:MaxRAMPercentage=75.0
  -XX:+ExitOnOutOfMemoryError`); a `JAVA_OPTS` line in `.env` replaces the image's default wholesale,
  which `README.md` states for `docker run` but `env.template` does not.
- **Root cause:** A substring test stands in for "the operator set this flag".
- **Impact:** A pod that hit an out-of-memory error keeps running with dead threads and stays live,
  with no restart.
- **Code excerpt:**
  ```gotemplate
  {{- if not (contains "OutOfMemoryError" (toString .Values.api.javaOpts)) -}}
  {{- $opts = append $opts "-XX:+ExitOnOutOfMemoryError" -}}
  {{- end -}}
  ```
- **Recommended fix:** Test for the flag itself: add it unless `api.javaOpts` matches
  `ExitOnOutOfMemoryError` or `CrashOnOutOfMemoryError` (`regexMatch "(Exit|Crash)OnOutOfMemoryError"`).
  Document where a heap dump can go: the root filesystem is read-only, and `/tmp` is a `tmpfs` in the
  compose files, charged to the container's own memory limit, so a dump of a 1.1 GiB heap written there
  cannot fit; the data volume (or a dedicated volume) is the only workable target.
- **Effort / regression risk:** S / none.
- **Regression test:** `helm template --set api.javaOpts='-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/data/dumps'`
  must render `JAVA_OPTS` with `-XX:+ExitOnOutOfMemoryError`; with `-XX:-ExitOnOutOfMemoryError` it must not add it.
- **Evidence:** Probe 3: default render `"-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError"`; with
  the heap-dump options the rendered value has no exit flag.

---
- **Lead verification:** Seen by the lead: `_helpers.tpl:377` tests for the substring `OutOfMemoryError`. The render is the reviewer's.

#### P2-INF-08: By default the API's probes test the management port, not the port that serves users

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. New.
- **Status:** new.
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): the readiness probe asks `/readyz` on port `http` whether or not the metrics port exists; startup and liveness stay on the management port while it exists. CI renders both cases and asserts path and port.
- **Category / Severity / Confidence:** Availability / Low / Confirmed for the configuration (probe 7);
  the consequence follows Spring Boot's documented caveat and was not reproduced.
- **Location:** `deploy/helm/directory-services-portal/templates/api-deployment.yaml` (probes),
  `values.yaml` (`metrics.enabled: true`).
- **What happens:** With `metrics.enabled` (the default) the startup, liveness and readiness probes call
  `/actuator/health/...` on port 9090. That port is a second web server with its own connector and
  threads. `application.yml` already sets `management.endpoint.health.probes.add-additional-paths: true`,
  so `/livez` and `/readyz` exist on port 3001 precisely for this case, and the chart uses them only when
  metrics are off.
- **Root cause:** The probes follow the metrics port instead of the traffic port.
- **Impact:** When the main connector cannot serve (all request threads blocked on a pool or a monitor,
  the accept queue full), the pod still answers its probes: it stays Ready, the Service keeps routing to
  it, and with several replicas a share of requests hangs with no automatic recovery.
- **Code excerpt (default render):**
  ```yaml
  readinessProbe:
    httpGet:
      path: /actuator/health/readiness
      port: metrics
  ```
- **Recommended fix:** Point readiness at `/readyz` on port `http` always. Keep liveness cheap and
  tolerant (either `/livez` on `http` with the current 3 x 20 s, or leave it on the management port so
  a busy pod is taken out of rotation rather than restarted).
- **Effort / regression risk:** S / low; a saturated pod becomes NotReady instead of silently slow.
- **Regression test:** `helm template` default: the API readiness probe has `port: http` and `path: /readyz`.
- **Evidence:** Probe 7.

---
- **Lead verification:** Reviewer's render; the consequence was not reproduced.

#### P2-INF-14: Docker and Podman give the API 10 seconds to stop; its graceful shutdown allows 30

- **Classification (lead):** severity **Low**, confidence **High confidence**, effort S. Fix incomplete (INF-05).
- **Status:** fix incomplete for INF-05 (done for Helm only).
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): `stop_grace_period: 45s` for the API and `40s` for the web tier in the repository's compose files and the package's. CI checks the merged configuration of the package for both engines. **Not run here** (no container engine); the finding's `docker inspect` of a running container was not added.
- **Category / Severity / Confidence:** Reliability / Low / High confidence (compose default; not run).
- **Location:** `deploy/package/docker/docker-compose.yml`, `docker-compose.yml`, `docker-compose.demo.yml`.
- **What happens:** No service sets `stop_grace_period`. `compose down`, `restart` and the recreate in
  `upgrade.sh` send SIGTERM and kill after 10 s. Spring's graceful shutdown waits up to 30 s for requests
  in progress, then writes the `system.stopped` audit event and closes its pools. The chart was given
  45 s (`terminationGracePeriodSeconds`) for exactly this sequence.
- **Root cause:** The INF-05 change set the timing in the chart only; compose keeps the engine default.
- **Code excerpt:** none to quote: the key is absent. The chart's counterpart is
  `terminationGracePeriodSeconds: 45` with the comment "preStopDelaySeconds, then up to 30 s for requests
  in progress to finish (the API's graceful shutdown) and the rest of its shutdown".
- **Impact:** A stop during a long request (an export, a slow directory search) ends in SIGKILL: the
  request is cut and the orderly end of the shutdown, including the `system.stopped` audit event, does
  not happen.
- **Recommended fix:** `stop_grace_period: 45s` on `api` and `40s` on `web` (the chart's numbers, for the
  same reasons) in all three compose files.
- **Effort / regression risk:** S / none.
- **Regression test:** CI package job: `docker inspect -f '{{.Config.StopTimeout}}'` is 45 for the API.
- **Evidence:** `grep -n stop_grace_period` over the three compose files finds nothing.

---
- **Lead verification:** Seen by the lead: no compose file sets `stop_grace_period`. Not run (no Docker here).

#### P2-INF-15: Compression is off for requests that arrive through an HTTP/1.0 or `Via`-adding proxy

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. Fix incomplete (FE-18).
- **Status:** fix incomplete for FE-18.
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): `gzip_proxied any;` and `gzip_http_version 1.0;` in both container templates and in the native site. Measured through a local nginx with a stand-in API (§7.13 of the testing plan): the vendor script over HTTP/1.0 or with a `Via` header went from 296,138 bytes to 92,430, an API answer from 336,170 to 28,960. CI asks the built web image the same two questions with `curl`.
- **Category / Severity / Confidence:** Performance (web tier) / Low / Confirmed (probe 10).
- **Location:** `web/nginx/templates/default.conf.template`, `templates-mtls/default.conf.template`, and
  the native site generated from them.
- **What happens:** The template turns gzip on but leaves `gzip_http_version` (default 1.1) and
  `gzip_proxied` (default `off`). nginx then does not compress a response to an HTTP/1.0 request, nor to
  any request that carries a `Via` header. An nginx reverse proxy with its long-standing default
  (`proxy_http_version 1.0`; recent mainline releases may differ) speaks HTTP/1.0 to its upstream, and
  several load balancers and CDNs add `Via`.
- **Root cause:** nginx's gzip module is conservative towards proxied and HTTP/1.0 requests by default,
  and CI checks compression with a direct HTTP/1.1 request only.
- **Impact:** In the documented "TLS proxy in front of the web tier" layout the JavaScript and the API's
  JSON travel uncompressed unless the front proxy compresses itself (measured on a 599,614-byte stand-in
  asset: 599,614 bytes instead of 153,196; the first pass recorded the real bundle as 665 kB raw, 188 kB
  gzip). CI checks gzip only with a direct HTTP/1.1 request.
- **Code excerpt:**
  ```nginx
  gzip on; gzip_comp_level 5; gzip_vary on;
  gzip_types text/css application/javascript text/javascript application/json image/svg+xml;
  ```
- **Recommended fix:** Add `gzip_proxied any;` and `gzip_http_version 1.0;` (`gzip_vary on` is already
  there, which is what makes this safe for caches).
- **Effort / regression risk:** S / none.
- **Regression test:** CI: `curl --http1.0 -H 'Accept-Encoding: gzip'` and `curl -H 'Via: 1.1 lb' ...`
  on the asset must answer `Content-Encoding: gzip`.
- **Evidence:** Probe 10: HTTP/1.1 direct, `Content-Encoding: gzip`, 153,196 bytes; HTTP/1.0, no
  `Content-Encoding`, `Content-Length: 599614`; HTTP/1.1 with `Via: 1.1 lb`, not compressed; the same for
  `/api` JSON.

---
- **Lead verification:** Seen by the lead: the templates set `gzip on` and `gzip_comp_level` but neither `gzip_http_version` nor `gzip_proxied`. The responses are the reviewer's probe with a local nginx.

#### P2-INF-17: nginx's temporary files live on a `tmpfs` that counts against the web container's 256 MB (compose); the chart's scratch volumes have no size limit

- **Classification (lead):** severity **Low**, confidence **Potential**, effort S. New.
- **Status:** new.
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): `proxy_max_temp_file_size 8m;` for `/api` in the container templates and the native site, and `sizeLimit` on the chart's scratch volume (`web.tmpSizeLimit`, 1Gi). 8m and not the proposed 0: answers up to 8 MB still leave the API at once, and only the rest of a larger one is read as the client reads. Measured (§7.13): temporary files for one slow 100 MiB download fell from 96 MiB to 8 MiB, for three from 286 MiB to 24 MiB. **The cost, measured in the same run:** an answer larger than 8 MB to a slow client now keeps its API thread until the client has read it; before, nginx took the whole answer within 0.2 s. CI checks that the site rendered in the built web image holds the limit; the finding's throttled download under a memory limit was run here against a local nginx, not in CI.
- **Category / Severity / Confidence:** Reliability / Low / Potential (analysis; not run under a memory
  cgroup).
- **Location:** `web/nginx/nginx.conf` (`proxy_temp_path /tmp/nginx-proxy`,
  `client_body_temp_path /tmp/nginx-client-body`), the compose files (`tmpfs: - /tmp`,
  `mem_limit: ${WEB_MEMORY_LIMIT:-256m}`), `templates/*-deployment.yaml` (`emptyDir: {}`).
- **What happens:** nginx buffers an upstream response that the client reads more slowly than the API
  writes it into a temporary file (up to 1 GB per response by default), and request bodies above 16 kB
  likewise. In the compose deployments `/tmp` is memory. A few slow downloads of large exports (the audit
  export allows 100,000 events; entry exports 10,000 entries) put their bodies into the container's
  memory accounting.
- **Root cause:** A read-only root filesystem needs a writable temp path; `tmpfs` was the simple choice,
  and nginx's proxy buffering defaults were left as they are.
- **Impact:** The web container can be killed at its memory limit and restarted, cutting every
  connection; any user who may export can provoke it with slow parallel downloads. In Kubernetes the
  same files go to node disk through `emptyDir` volumes without `sizeLimit` or ephemeral-storage limits.
- **Code excerpt:**
  ```nginx
  proxy_temp_path /tmp/nginx-proxy;
  client_body_temp_path /tmp/nginx-client-body;
  ```
  ```yaml
  tmpfs:
    - /tmp
  mem_limit: ${WEB_MEMORY_LIMIT:-256m}
  ```
- **Recommended fix:** For `/api` set `proxy_max_temp_file_size 0;` (nginx then reads from the API only
  as fast as the client reads, and the API's streaming applies back-pressure) or `proxy_buffering off;`
  for the export routes; give the chart's `emptyDir` volumes a `sizeLimit`. Verify under a 256 MB limit
  with a throttled `curl --limit-rate` download of the largest export.
- **Effort / regression risk:** S / with buffering limited, a slow client holds an API request thread for
  the length of its download.
- **Regression test:** the throttled-download check above in the CI image job.
- **Evidence:** configuration only; **not verified** at runtime.

---
- **Lead verification:** Configuration only; not run under a memory limit.

#### P2-JOB-08: Analysis and import jobs have no time budget, and the pattern rule spends up to 50 ms per value with no limit per run

- **Classification (lead):** severity **Low**, confidence **High confidence**, effort S. First-pass gap.
- **Status:** first-pass gap. The budgets added for MET-02 (2 s of regex per chart, 10 minutes per job, two jobs per user on the pool) apply to metrics jobs only.
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): jobs on the analysis pool stop after `JOBS_ANALYSIS_TIMEOUT_MINUTES` (new, default 60) with a message that names the setting; imports are exempt (see the deviation in the implementation log). In a quality analysis, each pattern check (a pattern rule, or a form field's pattern) may spend `ANALYSIS_PATTERN_SECONDS` (new, default 10) matching in one run; after that it is skipped on the remaining entries, cancellation is checked at least every 100 ms of matching, and the result warns on how many entries it was not checked. Tests: `JobHousekeepingTest.anAnalysisPastItsTimeLimitIsStoppedAndAnImportIsNot`, `AnalysisRunsTest.aCheckWhosePatternIsSlowOnEveryValueStopsAtItsTimeAndSaysSo`.
- **Category / Severity / Confidence:** resource use by administrators (and by importers, who share the pool) / **Low** / **High confidence**: code reading, with the 50 ms per match measured; no end-to-end run of a slow analysis.
- **Location:** `jobs/JobService.java:293` (`start`: `running.future = analysis.submit(() -> execute(running, work, null));`, where the last argument is the time budget); `analysis/AnalysisService.java:745-760` (the `pattern` rule); `jobs/JobContext.java` (`entryRead`: a check every 32 entries).
- **What happens:** a quality analysis with a pattern (or a form field pattern with "form rules" on) matches every value of every entry. A value that hits the 50 ms limit is recorded as "Could not be checked" and the run goes on. In the worst case that is 50 ms × all values: 100,000 values take 83 minutes on one of the two analysis threads. Cancellation is checked between entries, so one entry with 5,000 values of the checked attribute cannot be interrupted for up to 250 s. Imports run on the same two threads and wait behind such runs.
- **Root cause:** `ValueTransform` got a cumulative budget; `AnalysisService` did not, and the analysis pool has neither a deadline nor a per-user share.
- **Impact:** administrators only for analyses. Two slow runs stop all imports until they end or are cancelled.
- **Code excerpt** (`AnalysisService.java:749-756`):
  ```java
        for (String v : vals) {
          try {
            if (!c.regex().matches(v)) bad.add(v);
          } catch (SafeRegex.LimitException limit) {
            unchecked.add(v);
            reason = limit.getMessage();
          }
        }
  ```
- **Recommended fix:** a budget per check, as charts have (for example 10 s in all): once it is used up, stop evaluating that rule and add a warning to the result. Give analysis jobs a deadline (longer than the metrics one, configurable), and check cancellation inside the value loop.
- **Effort / regression risk:** S / Low.
- **Regression test:** `AnalysisTest`: a pattern rule whose matcher is made slow (a test seam as `ValueTransform.regexBudgetNanos`), 10,000 values; the run ends within the budget with a warning naming the rule.
- **Evidence:** `ProbeRegexHand`: accepted patterns such as `(a+)+b` end with `TimeoutException` at 50 ms on a 4,096-character value. `ProbeBudget` job C: work inside one entry ran its full 4,000 ms after the cancel. The rest is arithmetic from the code.
- **Lead verification:** Not re-run by the lead.

#### P2-JOB-09: Two early exits of `JobService.start` still delete shared rows while holding the service lock

- **Classification (lead):** severity **Low**, confidence **Confirmed by code analysis**, effort S. Fix incomplete (JOB-01).
- **Status:** fix incomplete for JOB-01.
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): `JobService.start` takes its decisions (join a running job, refuse, replace a draft) under the lock and removes the replaced runs' shared copies after releasing it, on every path. Test: `SharedStoreTest.joiningARunningJobRemovesNoSharedCopyUnderTheLock` (a locked row holds the delete; `list` and a new `submit` answer within a second).
- **Category / Severity / Confidence:** concurrency (database call under a global lock) / **Low** / **Confirmed by code analysis** (the two calls are inside the `synchronized` block; not run, since it needs the shared mode and a slow database).
- **Location:** `jobs/JobService.java:245-260` (`start`), `:450-462` (`unshare` → `JobMirror.delete`).
- **What happens:** `housekeeping()` returns the ids of replaced unsaved analysis runs "for `unshare` after it", outside the lock. The normal path does that. The path that joins a running job and the path that refuses with "too many" call `unshare(unshare)` before they leave the block, so one `DELETE FROM dsp_job` per id runs under the lock that every job request and every finished metrics job needs.
- **Root cause:** two returns inside the block were given the clean-up inline.
- **Impact:** only when such ids are pending at that moment (after an unsaved analysis replaced an earlier one and before the next job-list poll cleaned up), and only as long as the database takes. With an unreachable database it is one connection timeout during which all job requests on the replica wait.
- **Code excerpt** (`JobService.java:249-259`):
  ```java
          if (!j.status().finished() && j.owner.equals(user.key()) && spec.dedupeKey().equals(j.dedupeKey) && !forceNew) {
            unshare(unshare);
            return j;
          }
        }
      }
      long active = activeHere(user.key()) + activeElsewhere;
      if (active >= maxActivePerUser) {
        unshare(unshare);
        throw tooMany(active);
      }
  ```
- **Recommended fix:** leave the block with the decision (joined job, or the refusal) in a local variable and call `unshare` after it on every path.
- **Effort / regression risk:** S / Low.
- **Regression test:** with a `JobMirror` stub whose `delete` blocks, assert that a second thread can still call `list()` while a joining `start()` is in `delete`.
- **Evidence:** reading only.
- **Lead verification:** The lead did not run it (it needs a slow database); the two calls inside the `synchronized` block were read.

#### P2-GRP-15: Request table: every add and decision runs two full scans to prune; the history and "decided" queries scan the table (measured, acceptable at today's caps)

- **Classification (lead):** severity **Informational**, confidence **Confirmed**, effort S. New (Batch O).
- **Status:** new (Batch O). **Severity:** Informational. **Confidence:** Confirmed by `EXPLAIN (ANALYZE)` in probe 4 (5,000 closed and 2,000 open rows, 5.9 MB).
- **Remediation:** **Left as it is (decided in Batch P2-H, 2026-12-23):** the measured cost is about 5 ms a change at the store's caps, and the finding rates it acceptable. Moving the prune to the 15-minute job would let the history exceed its caps between runs. To revisit if open requests reach tens of thousands: the index the finding names. (Batch P2-G changed the prune's withdrawn-request count; it is still one statement per rule.)
- **Location:** `groups/AccessRequests.java:797-801` (`prune`), `history`, `decided`, `pendingIn`, `pendingGoverned`.
- **Measured:**

  | Query | Plan | Time |
  |---|---|---|
  | `pending()` | index scan on `dsp_access_request_pending`, 2,000 rows | 1.26 ms |
  | `pendingOf(requester)` | `dsp_access_request_open` | 0.06 ms |
  | `ofRequester` | `dsp_access_request_requester` | 0.04 ms |
  | `pendingIn(def, group)` | scans all open rows, filters 1,995 of 2,000 | 0.68 ms |
  | `pendingGoverned` | scans all open rows | 0.49 ms |
  | `decided(by)` | sequential scan of the table | 2.3 ms |
  | history page | sequential scan and sort | 2.4 ms |
  | prune by age | sequential scan | 2.1 ms |
  | prune beyond 5,000 | sequential scan, sort of 5,000 | 3.2 ms |

- **Impact:** about 5 ms of pruning after each add and decision (50 times for a bulk decision). The scans grow with the number of open requests, which has no global cap. `dsp_access_request_group (group_key)` was not chosen for `pendingIn` or the history page in this data.
- **Recommended fix (optional):** prune in the 15-minute job instead of after each change; add `(definition_id, group_key) WHERE status = 'pending'` if open requests reach tens of thousands.
- **Effort / Regression risk:** S / Low.
- **Lead verification:** Reviewer's `EXPLAIN (ANALYZE)` numbers; not re-run.

#### P2-GRP-16: Group jobs run once per replica per period; expired members are removed one at a time, each with a full read of the group

- **Classification (lead):** severity **Informational**, confidence **Confirmed**, effort –. First-pass gap.
- **Status:** first-pass gap. **Severity:** Informational. **Confidence:** Confirmed by code analysis.
- **Remediation:** **Left as it is (decided in Batch P2-H, 2026-12-23):** the results are correct with any number of replicas, and the extra runs find nothing to do. Removing a group's due members in one modify would change one failure into a failure for all of them and would need the audit trail's one-event-per-member rule reworked; with P2-GRP-08 a directory that does not answer now ends the group's run at once. That memberships do not end while the license pauses scheduled work is documented behaviour (README, Group access).
- **Location:** `groups/GroupAccessJobs.java` (three `@Scheduled(fixedDelay = ...)` methods under `cluster.runLocked`); `groups/GroupService.java:1840` (`expire`), `:1887` (`refreshFrom`).
- **What happens:**
  - Each replica has its own `fixedDelay` timer, and the lock only prevents overlap. With N replicas the hourly membership run (which reads every group that has a record) and the two 15-minute runs happen N times per period. The results are correct: a second run finds nothing to do.
  - The refresh job's cursor (`refreshFrom`) is per replica, so with several replicas the same batches of 200 are read from the console more than once per cycle.
  - `expire()` calls `memberships.change` per member: one read of the whole entry, one modify and one audit event each. 500 members ending on one day in a group of 5,000 are 500 full reads.
  - While the license pauses jobs, memberships do not expire (`GroupAccessJobs.expireMemberships` returns 0). That is a product decision; I note it because it stops access being removed.
- **Recommended fix (optional):** skip a run when the lock table shows the job finished within the period; remove a group's due members in one modify, keeping one audit event per member.
- **Lead verification:** Code analysis by the reviewer.
