# Performance, Scalability, Memory and Concurrency Report

Audit date: 2026-12-12, revision `5792c26`. Paths are relative to `backend/src/main/java/com/winllc/dsp/` unless they start with `web/`, `deploy/` or `backend/src/main/resources/`. Conventions are as in [BUG_REPORT.md](BUG_REPORT.md).

**Remediation status:** the findings below describe revision `5792c26`. Batch A fixed AUD-05 and JOB-07. Batch B fixed MET-02 and ANA-06, and the MET-01 hang that MET-02 builds on. Batch C fixed ENT-06, MET-14, HOOK-01, AUD-01, AUD-06 and AUD-15, and addressed AUD-02 (newest pages no longer read the whole history), AUD-03 (early stop, no index), ENT-08 (performance side, for pages after the first) and AUD-16 (single integrity check only). Batch D fixed GRP-01, GRP-14, ENT-03, GRP-12, ANA-03 (the lookups; ANA-02's memory side remains), MET-03, MET-05, MET-08 and MET-09, and capped MET-04 at 20,000 distinct values per chart. Batch F fixed HOOK-02, HOOK-06, JOB-04, ANA-01 and ANA-02 (the memory side), and addressed JOB-02 (a saved run's job keeps its summary, and each user one finished draft result; no byte budget). Batch G (item 2.4) completed ENT-08: each list page is one directory search for its own entries, sorted by the directory where it can, otherwise by the portal up to 10,000 matches; this costs throughput against the old 1,000-entry read (B-1 after Batch G), and the cap is the setting that trades it back. It also fixed paged scans stopping at about half their limit on OpenLDAP. Batch J fixed DB-01 (statement, idle-transaction and socket timeouts, 30 s / 60 s / 45 s by default), CLU-03 (keepalives free a vanished instance's locks in about a minute; measured 60 s against more than 181 s), JOB-01, CLU-01, LIC-02, LIC-03 and AUD-08 (waiting audit writers share one connection; a held lock fails an append in 5 s). Batch K fixed AUD-13 (the audit conversion and import run after the server is live, commit every 10,000 events and carry on after a stop; with 2,000,000 events the server was live after 7.6 s instead of 40.2 s, and the conversion holds one month at a time), AUD-14 (`{host}` in the audit file path; the chart refuses a shared file without it when two API pods can run at once) and INF-05 (a 5 s `preStop` sleep in both deployments with longer grace periods, and nginx stopped with `SIGQUIT` so that requests in flight finish). Batch L fixed INF-04: `-XX:+ExitOnOutOfMemoryError` in the API image, the Helm chart (unless `api.javaOpts` says otherwise) and the systemd unit, which also caps the whole service at `MemoryMax=90%` of the host; no heap dump by default. Batch M fixed AUD-09 and AUD-21. In file mode, concurrent audit writers now share one sync on the open month file. At 16 threads on this disk that gave 22,000 events/s against 7,200 before; with a modelled 2 ms sync, 3,300 against 387 (B-2, on the store). The free-space check asks the audit directory's own file system. Batch N fixed FE-07 and FE-18. The administration and metrics pages are fetched when first opened, so the JavaScript a user's first page loads went from 191.6 kB to 148.1 kB gzip. Through nginx, in a throttled Chromium, it went from 230.0 kB to 149.4 kB on the network, and the home page was ready in 4.10 s instead of 4.53 s (B-9). An administration page opened first is ready about 0.26 s later, because its own chunk is one more round trip. Compression was already on for scripts with upstream nginx's MIME table; it now runs at level 5, and hashed files are sent with `immutable`. Batch O fixed GRP-03, GRP-24 and GRP-13/CLU-05. With 20,000 end dates in a file, adding 1,000 took 150–191 ms instead of 37.2 s, and clearing 5,000 members took 60–72 ms instead of 156.5 s (B-6). With the shared database, access requests are rows of a table: an add took about 5 ms instead of 97 ms with 5,050 requests kept, a decision about 3–4 ms instead of 77 ms. Reading the open requests became a query, 0.4–0.8 ms against 0.25 ms from memory. Batch Q (item 5.1) fixed DB-02, DB-03, JOB-08, GRP-11, GRP-22, MET-10/ENT-19, MET-16, ANA-05, ANA-07, ENT-13, ENT-17 and AUD-19. With 20,006 jobs in a local PostgreSQL, the job queries every replica runs every 2 s took 0.007–0.19 ms instead of 7.7–17.5 ms; access checks for a list of 30 directories, for a user in 300 groups, 0.75 ms instead of 62 ms; one member change in a 5,000-member group 42–51 ms instead of 63–67 ms. AUD-19 was partly wrong: Splunk batches already shared one connection, except with `insecure`, which made a new TLS context per batch. ANA-08 was not changed: the proposed search without lower-case copies was measured slower. Batch R (item 5.3) fixed FE-11 and FE-14. With the schema at 1,500 attribute types and 280 object classes and the CPU slowed 4×, a keystroke in the schema filter took a median of 32–72 ms over 9 runs, against 80–104 ms over 6 before, and long tasks while typing fell from 509–698 ms to 0–280 ms; the slowest keystroke varied too much between runs to compare (B-13). Moving a chart in the dashboard editor no longer asks for every chart again. The duplicate first-load requests were not reproduced (correction under API GETs per full page load). Batch S (item 5.4) added random spacing to webhook retries (HOOK-07), so deliveries that failed together are no longer all retried in the same second. Each fix has regression tests; see the Implementation log in [REMEDIATION_PLAN.md](REMEDIATION_PLAN.md). The measurements in this report were taken before those fixes. B-1 and B-3 were repeated after Batch C, B-4 and B-5 were measured in tests after Batch D, B-7b and B-8 after Batch F, B-1 again after Batch G (also against a local OpenLDAP 2.6), B-9 before and after Batch N, B-6 and the request store before and after Batch O, B-4's member change before and after Batch Q, and B-13 (new) before and after Batch R; the results are in that log and in TESTING_AND_BENCHMARK_PLAN §3.3.

**Important:** every number in this report was measured in this audit's environment, which is described in §1, or is marked as an estimate or hypothesis. No number is extrapolated into a promised improvement.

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
