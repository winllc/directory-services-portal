# Architecture Review

Audit date: 2026-12-12. Revision reviewed: `5792c26` (merge of PR #78, 2026-11-26) on branch `claude/hopeful-curie-57fx5r`.

Finding IDs (for example `ENT-01`) refer to entries in [BUG_REPORT.md](BUG_REPORT.md), [PERFORMANCE_REPORT.md](PERFORMANCE_REPORT.md), [SECURITY_REPORT.md](SECURITY_REPORT.md) and [FRONTEND_PLUGIN_AUDIT.md](FRONTEND_PLUGIN_AUDIT.md).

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
