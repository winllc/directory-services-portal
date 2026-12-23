# Architecture Review

Audit date: 2026-12-12. Revision reviewed: `5792c26` (merge of PR #78, 2026-11-26) on branch `claude/hopeful-curie-57fx5r`.

Finding IDs (for example `ENT-01`) refer to entries in [BUG_REPORT.md](BUG_REPORT.md), [PERFORMANCE_REPORT.md](PERFORMANCE_REPORT.md), [SECURITY_REPORT.md](SECURITY_REPORT.md) and [FRONTEND_PLUGIN_AUDIT.md](FRONTEND_PLUGIN_AUDIT.md).

**Second pass (2026-12-22):** the audit was run again on revision `2d1cf59` (release `v0.0.15`), after all the batches below were merged. Its results are in the "Second pass" section of this document; several first-pass fixes were found incomplete (see REMEDIATION_PLAN.md, "First-pass items re-opened by the second pass").

## 1. What the application is

The Directory Services Portal is a web front end to one or more LDAP directories: OpenLDAP, 389-DS, Active Directory, or the embedded UnboundID in-memory server used for demos and tests.

What users can do:
- Browse, search, create, edit, rename and delete directory entries through admin-defined *definitions* (a base DN, scope, filter and form) and *forms* (field list, validation, drop-down sources).
- Manage group membership, including self-service join and access requests with owner approval, optional external governance, and membership end dates.
- Import and export entries as CSV or LDIF.
- Run metrics dashboards and data-quality or comparison analyses over directory data.
- Receive webhooks on entry changes, and use an integration REST API with bearer tokens.

What it provides around that:
- Sign-in by LDAP password, X.509 client certificate, OIDC or SAML.
- A tamper-evident audit trail (hash chain), with Syslog and Splunk forwarding and a pull API for SIEMs.
- Licensing (signed license files with a clock-rollback guard).

It runs as a single instance using files under `DATA_DIR`, or as several replicas sharing an optional PostgreSQL database.

## 2. Technology stack (resolved versions)

| Layer | Technology | Version | Evidence |
|---|---|---|---|
| Runtime | Java (OpenJDK) | 21 (21.0.13 in the audit container) | `backend/pom.xml` `java.version` |
| Framework | Spring Boot / Spring Framework / Spring Security | 4.1.1 / 7.0.9 / 7.1.1 | `mvn dependency:tree` |
| Servlet container | Embedded Tomcat | 11.0.27 (version overridden in the POM) | `backend/pom.xml` |
| JSON | Jackson 3 (`tools.jackson`) for app code; Jackson 2.21.8 only via OpenSAML | 3.1.7 / 2.21.8 | dependency tree |
| LDAP | UnboundID LDAP SDK | 7.0.5 | dependency tree |
| Shared DB (optional) | PostgreSQL JDBC, HikariCP, Flyway, Spring Session JDBC, ShedLock | 42.7.13, 7.0.2, 12.4.0, 4.1.1, 7.10.1 | dependency tree |
| SSO | OpenSAML 5.2.3, Nimbus JOSE 10.9.1, oauth2-oidc-sdk 11.38.2 | | dependency tree |
| Crypto | BouncyCastle | 1.86 | dependency tree |
| Logging | Logback | 1.5.38 | dependency tree |
| Frontend | React / React DOM | 19.3.1 | `package-lock.json` |
| Routing | react-router-dom (declarative `BrowserRouter`, client only) | 7.18.4 | `web/src/main.tsx` |
| Server state | @tanstack/react-query | 5.104.2 | `web/src/main.tsx` (staleTime 15 s, no focus refetch) |
| Icons | lucide-react | 1.57.0 | |
| Build | Vite (rolldown 1.2.14), TypeScript 7.0.2, npm workspaces (`web`, `shared`) | 8.3.4 | `web/vite.config.ts`, root `package.json` |
| Tests | JUnit 5 + Spring MockMvc + Testcontainers (PostgreSQL); Vitest 5.0.5 + Testing Library + jsdom; Playwright 1.56.1 + axe-core | | `backend/src/test`, `web/src/**/*.test.tsx`, `web/e2e` |
| Edge | nginx (UBI9 image) serving the SPA, proxying `/api`, setting CSP/HSTS and other headers | | `web/nginx/templates/*.template` |
| Packaging | Docker images (API, web, OpenLDAP demo), docker-compose files, Helm chart, native systemd unit | | `deploy/`, `docker-compose*.yml` |
| CI | GitHub Actions (`ci.yml`: backend build and test, web typecheck, test, build, `npm audit`, a11y e2e, Trivy image scan; `codeql.yml`) | | `.github/workflows/` |

**Not present:** jQuery, DataTables, Bootstrap, Select2, any charting, date-picker or CSS framework (charts are hand-written SVG), Redis, a message broker, an ORM or JPA (all SQL goes through `JdbcTemplate`).

## 3. Component inventory

Backend: 206 Java files, about 30.5k lines, under `backend/src/main/java`. Packages under `com.winllc.dsp`, with approximate line counts:

| Package | Lines | Responsibility |
|---|---|---|
| `web` | 3,104 | REST controllers (`/api/**`), error handling, DTOs, validation |
| `service` | 2,972 | `EntryService` (CRUD, list, permissions checks), `AuthService`, `SessionService`, `PermissionService`, `DataSources`, `DirectoryOptions` (drop-downs), `FormValidator`, `LoginThrottle`, `ConsentService` |
| `audit` | 4,133 | `AuditLog`, file and JDBC stores (hash chain), search, export, verify, retention, forwarders (Syslog, Splunk HEC), pull tokens, `AccessDenials` |
| `groups` | 2,460 | Group search, detail, membership, access requests, owner approvals, governance client, membership end dates |
| `config` | 1,611 | `SecurityConfig` (three filter chains), CSRF header filter, session control, observability, properties |
| `webhooks` | 1,699 | Outbox (file or JDBC), sender (HMAC-signed), SSRF guard |
| `sso` | 1,582 | OIDC and SAML flows, state store |
| `x509` | 1,273 | Client-certificate sign-in, OCSP/CRL revocation |
| `ldap` | 1,228 | `LdapDirectory` (UnboundID pool, search, paged scan, modify), `Directories`, `Dns`, `SchemaMapper`, embedded directory |
| `analysis` | 1,137 | Data-quality and compare analyses, result store, findings paging |
| `integration` | 1,105 | Integration API `/api/v1/**`, API tokens, rate limiter |
| `metrics` | 1,085 | `MetricEngine`, `Aggregator`, `ValueTransform`, dashboards |
| `jobs` | 887 | `JobService` (fixed thread pools `metrics`=4, `analysis`=2), `JobMirror` (shared DB copy) |
| `cluster` | 802 | `SharedDatabase` (Hikari, Flyway), `SharedDocuments`, `SharedJsonList`, `ClusterLeader` (advisory lock) |
| `model`, `schema`, `transfer`, `license`, `store`, `expiry`, `secrets`, `util` | 771 / 507 / 585 / 468 / 372 / 264 / 241 / 124 | Domain records, schema index, CSV/LDIF import and export, license interceptor, `ConfigStore` (portal-config JSON), sponsor expiry notifications, `SecretBox` (AES-GCM), `SafeRegex` |
| `com.enssolutions.license` | 2,103 (12 files) | Embedded licensing library (`LicenseManager`, file and JDBC license stores) |

REST controllers (23): `AuthController`, `InfoController`, `DirectoryController`, `TransferController`, `MetricsController`, `JobsController`, `LicenseController`, `AuditEventsController`, `GroupsController`, `SponsorController`, `IntegrationApi`, the `Admin*` controllers (analysis, audit, dashboards, definitions, directory, forms, LDAP directories, permissions, schema, API tokens, webhooks), and `ApiErrorHandler`.

Frontend: 89 TypeScript/TSX files in `web/src` plus `shared/src` (about 19.6k lines including tests). It has 28 page modules, 34 components, one API layer (`web/src/api/client.ts` fetch wrapper and `hooks.ts` with react-query hooks), and a shared package (`dn.ts`, `validation.ts`, `schema.ts`, `types.ts`) used by the client only.

Database: Flyway migrations `V1` (shared store: documents, sessions, audit, jobs, login failures), `V2` and `V12` (license state), `V3` (webhook deliveries), `V4` (rate limits), `V13` (group membership expiry). There is a gap from V5 to V11; git history shows those versions never existed, so it is not a missing-migration defect.

## 4. Deployment architecture

```mermaid
flowchart LR
  B[Browser SPA<br/>React 19 + react-query] -->|HTTPS| N[nginx web tier<br/>static assets + /api proxy<br/>CSP / HSTS / headers]
  N -->|HTTP /api| A1[API replica 1<br/>Spring Boot 4 / Tomcat 11]
  N -->|HTTP /api| A2[API replica N]
  A1 -->|LDAP/LDAPS pool 10 conns| L[(LDAP / AD directories)]
  A2 --> L
  A1 -->|JDBC Hikari 10 conns| P[(PostgreSQL<br/>optional shared store)]
  A2 --> P
  A1 -->|files| D[(DATA_DIR<br/>portal-config.json<br/>audit-*.jsonl)]
  A1 -->|HTTPS| G[Governance console<br/>optional]
  A1 -->|HTTPS webhooks| W[Webhook receivers]
  A1 -->|Syslog / Splunk HEC| S[SIEM]
  A1 -->|SMTP| M[Mail relay]
  IdP[OIDC / SAML IdP] <-->|redirects| B
```

- **Single instance (default):**
  - Configuration lives in `DATA_DIR/portal-config.json`.
  - Audit is kept in monthly `audit-YYYY-MM.jsonl` files with a hash chain.
  - Sessions, jobs, login lockout and rate limits are held in memory.
- **Multi-replica:**
  - Setting `DSP_DATABASE_URL` moves sessions (Spring Session JDBC), config documents, audit, jobs (`dsp_job` mirror), lockouts, rate limits, webhook outbox, group access data and license state into PostgreSQL.
  - Scheduled tasks are coordinated with ShedLock.
  - Audit forwarding and other leader-only work use a PostgreSQL session advisory lock (`ClusterLeader`).
- **Helm defaults:**
  - Probes: readiness timeout 5 s, liveness timeout 5 s; startup budget 10 + 5×36 = 190 s.
  - API resources: requests 250m CPU / 768Mi, memory limit 1536Mi.
  - `JAVA_OPTS=-XX:MaxRAMPercentage=75.0`.

## 5. Security architecture

Three `SecurityFilterChain`s (`config/SecurityConfig.java`):

| Order | Matcher | Authentication | Notes |
|---|---|---|---|
| 0 | `/api/v1/**` | `ApiTokenFilter` (bearer `dsp_` tokens, SHA-256 stored, constant-time compare), stateless | Per-token rate limiter (`ApiRateLimiter`) |
| 1 | `/api/audit/**` | `permitAll` at the chain level. The controller checks the bearer `ensat_` audit token | See SEC-18 note (6): future endpoints under this path would be public by default |
| 2 | everything else | Session (`DSP_SESSION` cookie, HttpOnly, SameSite=Strict). CSRF is enforced by requiring header `X-DSP-Request: 1` on every non-GET `/api` call (`RequestHeaderCsrfFilter`); the SAML ACS is exempt and has its own state check. `SessionControlFilter` applies idle and absolute timeouts and refreshes groups. `/api/admin/**` requires `ROLE_ADMIN` | Session id rotated on all five sign-in paths |

Authorization for directory data is enforced on the server. `PermissionService.effectiveAccess` resolves NONE, READ or WRITE per definition from user and group grants. Admins get WRITE, and read-only definitions are capped at READ. `EntryService` checks access before every list, get, write, export and import, and confines each DN to its definition's namespace. Frontend visibility is cosmetic only (verified by the security reviewer; see SECURITY_REPORT "Controls verified").

## 6. Critical execution paths (traced)

### 6.1 Sign-in (password)

```mermaid
sequenceDiagram
  participant B as Browser
  participant N as nginx
  participant C as AuthController
  participant S as AuthService
  participant T as LoginThrottle
  participant L as LDAP
  participant A as AuditLog (FileAuditStore: synchronized + DSYNC)
  B->>N: POST /api/auth/consent (if banner)
  B->>N: POST /api/auth/login {username,password} + X-DSP-Request
  N->>C: proxy
  C->>S: login()
  S->>T: recordFailure(ip|dir|username) (before username validation)
  alt count > max
    S->>A: audit auth.login denied (every attempt)
    S-->>B: 429
  else
    S->>L: search user DN (pool), then bind on a dedicated connection
    S->>A: audit auth.login success or failure (fsync)
    S-->>B: 200 + rotated DSP_SESSION
  end
```

No admission control precedes the throttle and audit write (SEC-01). Each attempt makes one fsync'd audit write under a JVM-wide lock (AUD-09).

### 6.2 Directory list page (most-used read path)

```mermaid
sequenceDiagram
  participant B as DirectoryPage (pageSize 25)
  participant E as EntryService.list
  participant L as LDAP
  B->>E: GET /api/directories/{id}/entries?page=p&sort=s&q=...
  E->>E: require(READ), build filter (substring on up to 20 attrs x 5 terms)
  E->>L: search(baseDn, scope, filter, sizeLimit=1000, list attrs)
  L-->>E: up to 1000 entries (pool: 10 conns, overflow creates and closes extra conns)
  E->>E: sanitize + sort in memory + subList(page)
  E-->>B: 25 rows, total<=1000, truncated
```

Every page click or sort change re-reads up to 1000 entries to show 25, a 40× amplification (ENT-08). Past 1000 matches, the sort covers an arbitrary server-ordered subset and later pages are unreachable. Under concurrency the LDAP pool overflows and churns connections (ENT-06, measured).

### 6.3 Entry save (form) with DN drop-downs and webhooks

```mermaid
flowchart TD
  U[PUT /api/directories/id/entry] --> V[FormValidator: per-value Pattern.compile, no time budget ENT-07]
  V --> O[DirectoryOptions.lookup: one BASE search per DN value, sequential, up to 5000 ENT-03]
  O --> R[read entry, diff, REPLACE modify without assertion control ENT-11]
  R --> AU[AuditLog.append - file: synchronized + DSYNC; JDBC: advisory lock + tx]
  AU --> WH[alongside: WebhookService.queue - O n2 member diff with DN parse, one INSERT per delivery HOOK-01]
  WH --> C[commit]
```

When an entry change carries a large member list and at least one webhook is enabled, the quadratic diff runs inside the audit transaction. In shared mode that transaction holds the cluster-wide audit lock, so every audited action on every replica waits.

### 6.4 Metrics dashboard

```mermaid
sequenceDiagram
  participant B as Browser (useBackgroundQuery)
  participant M as MetricsController
  participant J as JobService (metrics pool 4, unbounded queue)
  participant E as MetricEngine
  participant D as DataSources.scan (paged 500)
  B->>M: POST /api/metrics/evaluate {widgets}
  M->>J: runOrWait(2 s) - request thread blocked up to 2 s
  J->>E: evaluate (cache key widget+version; access checks first)
  E->>D: paged scan; per entry per widget Aggregator.add -> ValueTransform (SafeRegex 50 ms/match)
  M-->>B: 200 result or 202 {job}
  B->>M: GET /api/jobs/{id} every 1 s until done (FE-02: forever on 404)
```

Any user with READ on a definition can submit a regex transform. The pattern from MET-01 never returns and pins a metrics thread at 100% CPU (verified); four such requests stop all dashboards until restart.

### 6.5 Group search (governed mode)

From the browser's debounced keystroke (300 ms) to `GroupService.list`. For each definition it does the following, all sequentially on the request thread:
- three DN scans of up to 1000 entries each (`mine`, `requestable`, `open`);
- one display search of 100 entries;
- an end-date lookup and an access-request read;
- up to 100 governance HTTP lookups with 10 s timeouts, where failures are not cached (GRP-01).

### 6.6 Audit trail

- **Write:** `AuditLog.record`, then `FileAuditStore.write`: read lock + `synchronized`, then open, DSYNC write, close, then emit to stdout and the rolling file. In JDBC mode: `pg_advisory_xact_lock`, then head read, then insert.
- **Read:** `AdminAuditController.search`, then `AuditSearch.page`, which scans newest-first up to `ENS_AUDIT_QUERY_MAX_SCAN` = 2,000,000 events and JSON-parses each line to compute `total` (AUD-02, measured linear).
- **Retention:** a daily `AuditLifecycle` job prunes while holding the store's write lock for the whole scan and rewrite (AUD-01).

## 7. Data flow: configuration and cluster state

```mermaid
flowchart LR
  subgraph Replica
    CS[ConfigStore<br/>volatile snapshot<br/>refresh every 2 s]
    SJL[SharedJsonList<br/>synchronized list + DB version check per call]
    JS[JobService<br/>synchronized + DB calls inside]
    SCH[Spring scheduler<br/>1 thread, 11 tasks]
  end
  CS -->|version poll| PG[(dsp_document)]
  SJL -->|version poll per call| PG
  JS -->|dsp_job upserts, result_json| PG
  SCH -->|heartbeat 2 s, retention, expiry, webhooks purge| PG
```

## 8. Architectural risks

| # | Risk | Evidence | Related findings |
|---|---|---|---|
| AR-1 | **Global serialization points on hot paths.** JVM-wide monitors wrap I/O in several places: the `FileAuditStore` writer; `SharedJsonList.list()` doing a DB call per API-token check; `JobService` methods doing DB calls; `LicenseManager.current()` on every request; `AuditTokens.authenticate()`. Each caps throughput at 1/latency of the I/O inside it, and turns any slow dependency into an app-wide stall. *Remediation:* each finding listed was fixed: AUD-01 in Batch C; CLU-01, JOB-01, LIC-02, LIC-03 and SEC-15 in Batch J; AUD-09 in Batch M, where the audit file is now synced outside the writer's lock. | Code (see IDs) | AUD-01, AUD-09, CLU-01, JOB-01, LIC-02, LIC-03, SEC-15 |
| AR-2 | **Missing timeouts and budgets on dependencies.** No socket or statement timeout on PostgreSQL. Syslog TLS handshake without SO_TIMEOUT. A regex budget that a zero-width pattern bypasses. No overall job deadline. Health and info pings run sequentially with no deadline. | Code + runtime | DB-01, AUD-05, MET-01, MET-02, SEC-02, SEC-04 |
| AR-3 | **Unbounded in-memory state keyed by request data.** Login throttle keys, `AccessDenials` windows keyed by path, `DataSources.sizes`, governance lookup cache, job results (24 h × 500 jobs, any size), `JobMirror.published`. | Code | SEC-01, AUD-04, MET-10, GRP-01, JOB-02, JOB-05 |
| AR-4 | **"Read everything, then page or filter in memory"** as the default access pattern: entry list, audit search, group member pages, analyses (compare, dnExists), exports. | Code + measured | ENT-08, AUD-02, AUD-03, GRP-11, ANA-01, ANA-02, ENT-10, AUD-16 |
| AR-5 | **Sequential N+1 remote calls on request threads** (LDAP BASE lookups, governance HTTP, per-member export lookups, per-DN analysis lookups). | Code | ENT-03, GRP-01, GRP-12, ANA-03 |
| AR-6 | **A single Spring scheduler thread** runs 11 `@Scheduled` tasks, including the 2 s job heartbeat that other replicas use to decide that a job is dead. | Runtime thread dump | JOB-07 |
| AR-7 | **Whole-document JSON persistence** for growing collections (access requests, membership end dates, API tokens, webhook config) in both file and DB modes; every change rewrites the document, and older replicas drop unknown fields during rolling upgrades. *Batch K* kept the unknown fields; *Batch O* made access requests rows of a table (`dsp_access_request`) with the shared database, and end dates are indexed in a file and written in one transaction in the database. API tokens, webhooks and audit tokens remain documents. | Code | GRP-13, GRP-03, CLU-02, CLU-06 |
| AR-8 | **The audit log is fail-closed and also a sink for unauthenticated traffic.** When the audit disk fills, every sign-in and change is refused, yet anonymous requests can each add an fsync'd event. | Runtime (AUD-04) | AUD-04, SEC-01 |
| AR-9 | **Client and server use different validation engines** (JavaScript `RegExp` and DN helpers vs Java `Pattern` and UnboundID DN). *Batch M:* the engines stay different, but one fixture now runs through both, and the browser checks a pattern only when it can translate it exactly. | Measured by reviewer | FE-04, FE-12 |

## 9. Strengths observed

The following were verified during the audit; details are in the respective reports.

- **Defense:**
  - No SQL injection: every query is parameterized.
  - No LDAP injection: `Filter.createEqualityFilter`, `createSubstringFilter` and `encodeValue` are used everywhere, user-supplied extra filters are parsed and attribute-checked, and extensible match without an attribute is refused.
  - Namespace confinement on every DN-based operation, with no alias dereferencing and no referral chasing.
  - CSRF is defended by a custom header plus SameSite=Strict cookies. The session id is rotated at sign-in, and shared-session deserialization goes through an allow-list.
  - The webhook SSRF guard checks resolved address bytes and connects to the checked address, with no redirects.
  - CSV formula-injection guard, a strict CSP, and no `dangerouslySetInnerHTML` or `eval` in the frontend.
- **Integrity:**
  - The audit hash chain is deterministic.
  - The file store repairs a torn tail on reopen.
  - JDBC append is serialized correctly.
  - Disk-full fails closed.
- **Streaming and caching:**
  - Metrics and quality scans stream through paged LDAP searches and request only the attributes they need (`1.1` for counts).
  - The metrics cache cannot leak data across users, because access checks run before the cache lookup.
- **Tests and operations:**
  - A good test base: 476 backend tests (436 executed, 40 skipped in this environment), 111 frontend unit tests, and accessibility e2e tests in CI.
  - Additive-only migrations, Flyway's lock for concurrent startup, and ShedLock on retention and license checks.

## 10. Second pass (2026-12-22, revision `2d1cf59`, release `v0.0.15`)

Sections 1 to 9 describe revision `5792c26`. The technology stack is unchanged in kind (Spring Boot 4.1.1, Spring Security 7.1.1, Java 21, Jackson 3, UnboundID LDAP SDK, optional PostgreSQL 16 with Flyway and HikariCP; React 19.3.1, Vite 8.3.4, TanStack Query 5, react-router 7; nginx web tier; Docker, Helm and native packages). This section records what the remediation changed in the architecture and the architectural risks the second pass found.

### 10.1 Inventory at `2d1cf59`

| Part | First pass (`5792c26`) | Second pass (`2d1cf59`) |
|---|---|---|
| Backend main code | 206 Java files, about 30.5k lines | 222 Java files, 39,789 lines |
| Backend tests | 476 tests | 158 files, 27,596 lines, 879 tests |
| Frontend (`web/src`) | 89 TS/TSX files, 111 tests | 104 files, 23,378 lines, 219 tests |
| Shared TypeScript (`shared/src`) | | 5 files, 2,313 lines |
| Flyway migrations | V1–V4, V12, V13 | plus V14–V16 (SSO request owner, access requests, job indexes) |
| CI workflows | `ci.yml`, `codeql.yml` | plus `dependencies.yml` (Maven and npm advisory scans: on pull requests, on pushes to `main` and weekly) |

### 10.2 What the remediation changed structurally

| Area | Before | Now | Second-pass findings in the new part |
|---|---|---|---|
| Entry list | first 1,000 entries, sorted and paged in the portal | one sorted window per page from the directory where it offers sort and virtual list view; otherwise a scan of up to 10,000 sort keys kept in `EntryListCache` | P2-ENT-03, P2-ENT-08, P2-ENT-13 |
| Directory scans | unbounded concurrency on the pool | scans take one of `LDAP_POOL_SIZE − 2` permits | P2-ENT-03 |
| User-supplied patterns | `SafeRegex` time limit only | `RegexCheck` refuses shapes that loop without reading input, plus budgets per chart and per job | P2-SEC-01, P2-FEC-03 (the browser's copy has no guard) |
| Metrics aggregation | unbounded maps | 20,000 distinct values per aggregator, per-user job cap, shared job pool of 4 | P2-JOB-01, P2-JOB-02, P2-JOB-03 |
| Audit denials | one event per rejected request | windows that collapse repeats per network block (anonymous) or per path (signed in), at most 10,000 open | P2-AUD-01, P2-SEC-03 |
| Audit write path | open, append, sync per event | persistent channel, group commit, separate emitter thread for stdout and file outputs | P2-AUD-07, P2-AUD-10, P2-AUD-11 |
| Audit search | whole store per page | early stop for the unfiltered page, 20 s budget, two search slots | P2-AUD-02, P2-AUD-03, P2-AUD-04, P2-FEP-04 |
| Access requests, membership end dates | one shared JSON document | tables with indexes on the shared database, indexed maps in file mode, one-time import at start | P2-GRP-01, P2-GRP-03, P2-GRP-07 |
| Webhook outbox | sequential delivery | leases, 4 parallel senders, batched inserts | P2-CLU-01, P2-CLU-02 |
| Shared database access | no timeouts, work under global locks | socket, statement and lock timeouts; I/O moved out of locks; configuration refreshed every 2 s | P2-CLU-03, P2-CLU-04, P2-CLU-08, P2-JOB-09 |
| Frontend loading | one 674 kB bundle | entry, vendor and hooks chunks; admin and metrics pages on demand; reload when a chunk of an old release is gone | P2-FEC-17 (note only) |
| Process lifetime | ran on after `OutOfMemoryError` | exits, so the orchestrator restarts it | makes P2-JOB-01 and P2-JOB-02 an outage instead of a degraded process; P2-INF-07 |

### 10.3 Critical paths traced in this pass

**Request path and the three raw-path filters (P2-SEC-02).**

```mermaid
flowchart LR
  B[Browser or script] --> N[nginx web tier<br/>location /api/ on the decoded path]
  N --> T[Tomcat]
  T --> F1{SessionControlFilter<br/>raw URI starts with /api/ ?}
  F1 -->|yes| F2{RequestHeaderCsrfFilter<br/>raw URI starts with /api/ ?}
  F1 -.->|no: skipped| F2
  F2 -->|yes: header required| F3{SSO ConsentGate<br/>raw URI is a start path ?}
  F2 -.->|no: skipped| F3
  F3 --> A[Authorization rules<br/>decoded path: /api/admin/** role, /api/** session]
  A --> C[Controller<br/>mapped by decoded path]
```

A request for `/%61pi/…` answers "no" at all three filters and "yes" at the authorization rules and the controller mapping, because the filters compare the raw request line and the rest compares the decoded path.

**Chart request to process exit (P2-JOB-01, P2-JOB-02) and to pinned threads (P2-SEC-01).**

```mermaid
sequenceDiagram
  participant U as Signed-in user
  participant M as MetricsController.evaluate
  participant J as JobService (metrics pool, 4 threads, 2 per user)
  participant E as MetricEngine
  participant L as LdapDirectory.scan
  participant A as Aggregator / ValueTransform
  U->>M: POST /api/metrics/evaluate (up to 48 charts)
  M->>J: run, wait up to 2 s, else 202 with a job
  J->>E: evaluate charts of one definition together
  E->>L: paged scan (one scan permit)
  L-->>E: entry
  E->>A: add(entry)
  Note over A: breakdown with split: values × split values cells for this entry,<br/>no budget or cancellation check inside the entry (P2-JOB-01)
  Note over A: regex transform: the deadline is sampled only when the<br/>engine reads a character; nested lookbehinds read none (P2-SEC-01)
  A-->>J: OutOfMemoryError: the JVM exits (ExitOnOutOfMemoryError)
```

**Request counter in the navigation (P2-GRP-01).**

```mermaid
sequenceDiagram
  participant W as Layout (every signed-in user)
  participant G as GroupService.summary
  participant R as AccessRequests (table or file)
  participant D as Directory
  loop every 60 s
    W->>G: GET /api/groups/requests/summary
    G->>R: load every open request
    loop each open request of another user
      G->>D: read the group, check owner
    end
    G-->>W: counts
  end
```

### 10.4 Architectural risks found in the second pass

| # | Risk | Findings |
|---|---|---|
| A-1 | **Limits are set per structure, not per job or per process.** Each aggregator has a cap, but nothing bounds their sum, one entry's contribution, or the jobs running at once; the denial map's global cap is itself the flood rate; one webhook can fill the shared outbox. | P2-JOB-01, P2-JOB-02, P2-AUD-01, P2-CLU-02 |
| A-2 | **A fix was applied at the call sites that were reported, not at a choke point.** The same weakness then survived on a neighbouring path: denial collapsing and the sign-in limiter missed the SSO endpoints; the write deadline was added to syslog and not to the HEC forwarder; server patterns were bounded and the browser's copy and a built-in label pattern were not; the IPv6 /64 grouping missed the token limiter. *Batch P2-G: every per-client limit is one call (`SignInLimiter.admit`) that takes the recording of the refusal as an argument, and `RequestRulesTest` fails the build when another class reads the client address or the path itself, or takes a limiter permit directly. The test reads source lines, so it stops the plain mistake, not every route around it.* | P2-SEC-03, P2-AUD-05, P2-FEC-03, P2-ENT-04, P2-SEC-06 |
| A-3 | **The identity of a request is derived in more than one way.** Filters use the raw path while routing uses the decoded one; the client address comes from `X-Forwarded-For` whoever the peer is. Limits, CSRF protection and the audit's source address all rest on these. *Batch P2-G: `RequestClient` (address, limit key, private or not) and `ApiPaths` (decoded for decisions, as sent for the record) are the only readers; the web tier counts by the same /64 key.* | P2-SEC-02, P2-INF-01 |
| A-4 | **Time limits that depend on the guarded code making progress.** The regex deadline is sampled when a character is read; job cancellation is checked between entries; the HEC forwarder has read and connect timeouts but none for writing. | P2-SEC-01, P2-JOB-01, P2-JOB-08, P2-AUD-05, P2-GRP-02 |
| A-5 | **No cancellation contract between the browser and server computations.** A superseded search or chart keeps its server slot until it ends. | P2-FEC-07, P2-FEP-04 |
| A-6 | **The directory pool retries every operation type after a late answer**, including writes that are not idempotent. | P2-ENT-01 |
| A-7 | **"Not read" is reported as "not there".** A comparison beyond the scan limit, an export cut by the search budget and a history cut by its budget are presented as complete results. | P2-JOB-04, P2-AUD-03, P2-FEP-03, P2-AUD-04 |
| A-8 | **Release trust chain.** Images are published before the approval gate, signatures follow a mutable tag, a re-run replaces a released version, every build reports version 0.1.0, and the tagger is outside the repository. *Batch P2-F: the workflow now publishes after the gate, by digest, and refuses to replace a release, and a build reports its version; not yet run on a tag, and the tagger and the repository settings are unchanged.* | P2-INF-05, P2-INF-06 |
| A-9 | **High availability stops at the API.** The chart's HA values leave one web replica without a disruption budget; without the database a replica that cannot check it keeps honouring revoked tokens. *Batch P2-C fixed the token part; Batch P2-F gives the web tier replicas, a budget and a spread in the HA values (rendered, not run on a cluster).* | P2-INF-02, P2-CLU-03 |
| A-10 | **Verification can report success without having run.** PostgreSQL tests skip silently without Docker, and some regression tests cannot fail. *Batch P2-F: CI requires the PostgreSQL tests and counts them from the reports, and the three tests can fail.* | P2-TEST-01, P2-TEST-02, P2-TEST-04 |

### 10.5 Strengths confirmed

- The defensive baseline of §9 held under a second, independent reading: no injection, no authorization bypass by path, no session fixation, no open redirect, digests only for tokens.
- 154 of 205 first-pass fix verdicts were "holds", most with a probe.
- The data migrations of the fix batches (audit import, access requests, membership end dates) survived the review with one defect (P2-GRP-03).
- The process now fails fast on memory exhaustion and restarts, which is the right behaviour once the causes (A-1) are bounded.

### 10.6 State after the second-pass remediation (Stage 9, 2026-12-23, `f86ead6`)

**The risks of §10.4, as they stand.**

| # | State | What changed |
|---|---|---|
| A-1 | Closed for the findings listed | Charts: one memory budget for the charts of a scan, a cap on one entry's combinations and on a breakdown's cells (P2-A). Denials: a window per path for a user's first paths and one shared window after that (P2-A). Webhooks: the outbox limits are shared among the enabled webhooks, so one dead receiver fills only its share (P2-E) |
| A-2 | Closed, and guarded by a test | One call for every per-client limit; `RequestRulesTest` fails the build when another class reads the client address or the path itself (P2-G) |
| A-3 | Closed | `RequestClient` and `ApiPaths` are the only readers of the address and the path; forwarded headers count only from a proxy that sends the proxy secret or is listed as trusted (P2-C, P2-G) |
| A-4 | Closed for the findings listed | Pattern shapes that make no progress are refused before they run (P2-A); analysis jobs have a time limit and check for cancellation while matching (P2-D); the HEC forwarder has one deadline for the whole request (P2-D); the governance client reads the answer's body under the call's deadline (P2-E) |
| A-5 | Closed | An abandoned chart job is cancelled, a superseded audit search is ended on the server, and list and type-ahead requests carry the abort signal (P2-E) |
| A-6 | Closed | The directory pool retries only searches and compares; a write is sent once and, when no answer comes back, read back before anything else is done (P2-D) |
| A-7 | Closed | A comparison beyond the scan limit says "not checked", an export cut short is named and marked partial, and an entry's history says when its renames could not all be read (P2-B, P2-D) |
| A-8 | **Changed, not run** | The workflow publishes after the approval, by digest, and refuses to replace a release (P2-F). It has not run on a tag; the tagger and the repository settings are outside the repository |
| A-9 | Changed; the cluster part not run | Tokens are refused after five minutes without the database (P2-C); the HA values give the web tier replicas, a disruption budget and a spread (P2-F, rendered only) |
| A-10 | Closed locally; CI not run | The PostgreSQL tests are required and counted; the suite has tests for two changes and two replicas at the same moment, ended database sessions, every endpoint's access rule, a governance contract and mail (P2-F, P2-J) |

**What the second-pass batches changed structurally.**

- **Database.** Two migrations, V17 (the member's id beside a group membership's end date) and V18 (a held webhook). The membership-expiry job takes a lock per record, so two replicas whose runs overlap end a membership once (P2-J).
- **Trust boundary of the API.** Who a request comes from is decided in one place; a proxy other than the portal's web tier must send the proxy secret or be listed in `API_TRUSTED_PROXIES`.
- **Self service.** A definition that finds a person's entry by an attribute a non-administrator can write is refused unless the installation opts out (the owner's decision for P2-ENT-02).
- **Directory writes.** One path for every write, without a blind retry.
- **Background work.** Budgets for memory (charts) and time (analyses, pattern checks), and cancellation from the browser.
- **Audit.** The file store is read backwards in blocks; rename pairs are kept between requests; the output thread ends at shutdown after what is queued has been written.
- **Deployment.** The API runs with G1 and 60 % of the memory limit as its heap; with Helm, metrics are on a headless Service of their own; the web tier answers its own refusals (413, 429) in the API's error format and its image no longer carries the base image's sample pages (the image was not built here).

**Unchanged by design:** one process per replica with the embedded job pools, the file stores without a database, the shared database as the only coordination between replicas, and the entry list's sorted pages (the trade-off measured in PERFORMANCE_REPORT M-1 and M-8).

**Library versions since the first CI run of the pull request (2026-12-23).** Spring Boot 4.1.4 (4.1.1 before), with Spring Security 7.1.4, Spring Framework 7.0.12, embedded Tomcat 11.0.30 and Jackson 3.1.9 and 2.21.9 as the parent manages them: the POM pins none of them any more (P2-BUILD-02 in SECURITY_REPORT).
