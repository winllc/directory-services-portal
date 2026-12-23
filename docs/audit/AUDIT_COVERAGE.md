# Audit Coverage

Audit date: 2026-12-12. Repository: `winllc/directory-services-portal`, revision `5792c26` (merge of PR #78), branch `claude/hopeful-curie-57fx5r`. The working tree was clean at the start and no pre-existing uncommitted changes existed. The only repository change made by the audit is this `docs/audit/` directory.

**Second pass (2026-12-22):** the audit was run again on revision `2d1cf59` (release `v0.0.15`), after all the batches below were merged. Its results are in the "Second pass" section of this document; several first-pass fixes were found incomplete (see REMEDIATION_PLAN.md, "First-pass items re-opened by the second pass").

## 1. Method

1. **Discovery and baseline (lead auditor):**
   - Read the build files, configuration, deployment artifacts, CI workflows, README and package structure.
   - Built and tested the backend and frontend, and ran the dependency tree and `npm audit`.
2. **Static review in seven parallel slices.** Each slice was read in full by a dedicated reviewer, who also read the callers and callees involved:
   1. security and authentication;
   2. LDAP and entries;
   3. groups;
   4. audit and licensing;
   5. webhooks, jobs, cluster and database;
   6. metrics and analysis;
   7. frontend.
3. **Runtime analysis (lead):**
   - Demo server with JFR and GC logging; synthetic data (about 27.5k people).
   - Latency and throughput runs, thread dumps, LDAP pool observation.
   - Playwright browser session.
4. **Verification (lead):**
   - Every Critical and High finding was re-checked against the code by the lead. Where practical it was also reproduced at runtime (see §5).
   - Findings that could not be verified keep the reviewer's confidence label and are listed in §8.
5. **Reporting:** the nine deliverables in this directory.

## 2. Progress checklist

| Stage | Status |
|---|---|
| 1 Discovery: inventory, architecture, critical paths | Done (ARCHITECTURE_REVIEW) |
| 2 Baseline: build, tests, dependency audit, initial measurements | Done (§4) |
| 3 Static analysis: backend, frontend, DB, config, dependencies, security | Done (all packages; §3) |
| 4 Runtime analysis: profiling, load, browser, functional reproductions | Done within environmental limits (§6) |
| 5 Cross-layer analysis | Done (PERFORMANCE_REPORT §6; ARCHITECTURE_REVIEW §6) |
| 6 Reporting | Done (this directory) |
| 7 Remediation approval | Batch A (items 1.2, 1.5, 1.7, 1.9, 1.10, 2.1), Batch B (items 1.1, 1.3, 1.4, 1.6, 1.8) Batch C (items 2.2, 2.3, 2.7, 2.9, 2.10) Batch D (items 2.5, 2.6, 2.8, 3.10), Batch E (items 3.4, 3.5, 3.9), Batch F (items 3.3, 3.6, 3.7), Batch G (item 2.4) Batch H (nine findings of item 3.11: SEC-05, SEC-06, SEC-09, SEC-10, SEC-16, ENT-05, ENT-14, MET-15, GRP-18) and Batch I (the other six of item 3.11: SEC-07, SEC-14, HOOK-05, GRP-20, GRP-21, LIC-05) approved on 2026-12-12; Batch J (items 3.1 and 3.2: DB-01, CLU-03, DB-04, JOB-01, CLU-01, LIC-02, LIC-03, SEC-15/AUD-18, AUD-08) approved on 2026-12-13; Batch K (item 3.8: CLU-02, AUD-13, AUD-14, INF-05) approved on 2026-12-13; Batch L (items 4.5, 4.6 and 4.7: Java dependency scanning, INF-04, LIC-01) approved on 2026-12-13; Batch M (items 4.2 and 4.4: AUD-09, AUD-20, AUD-21, FE-04, FE-12, ENT-22) approved on 2026-12-13; Batch N (item 4.3: FE-07, FE-18) approved on 2026-12-13; Batch O (item 4.1: GRP-13/CLU-05, GRP-03, GRP-24) approved on 2026-12-13; Batch P (item 5.2: ENT-15, ENT-16, ENT-18, ENT-20, ENT-21, GRP-16, GRP-17, GRP-19, MET-12, MET-13, SEC-08, SEC-11, SEC-12, SEC-13, SEC-17) approved on 2026-12-13; Batch Q (item 5.1: ENT-13, ENT-17, MET-10/ENT-19, MET-16, ANA-05, ANA-07, ANA-08, GRP-11, GRP-22, DB-02, DB-03, AUD-19, JOB-08) approved on 2026-12-13; Batch R (item 5.3: FE-09, FE-10, FE-11, FE-14, FE-15, FE-17, duplicate first-load requests) approved on 2026-12-13; Batch S (item 5.4: INF-06, INF-07, INF-08, MET-17, MET-18, ANA-10, HOOK-07, AUD-22, SEC-18 items, GRP-26, INF-09, INF-10) approved on 2026-12-13. The plan is complete |
| 8 Implementation | Batches A to S done: all five phases of the first plan (REMEDIATION_PLAN, Implementation log) |
| 9 Final verification | Done for each of Batches A to S (REMEDIATION_PLAN, Implementation log, Verification). The second pass (§10) then re-checked the fixes independently and found some incomplete |

## 3. Modules and files reviewed

### Backend (`backend/src/main/java`, 206 Java files)

| Package (file count) | Slice | Depth |
|---|---|---|
| `config` (10) | Security | All files read in full |
| `service` (15) | Security (AuthService, SessionService, LoginThrottle, PermissionService, ConsentService); LDAP/entries (EntryService, DirectoryOptions, FormValidator, DataSources, EntryValues, Dates) | All files read in full |
| `web` (27 incl. `dto`, `validation`) | Split by controller: Auth, Info, ApiErrorHandler, AuditEvents and AdminAudit (security/audit); Directory, Transfer and AdminPermissions (entries); Metrics, AdminAnalysis, AdminDashboards and Jobs (metrics); License (audit); remaining Admin* controllers (entries/security) | All controllers read in full |
| `ldap` (7) | LDAP/entries | All files read in full; `LdapDirectory` also by the metrics and security slices |
| `schema` (4), `transfer` (2), `store` (3), `expiry` (2), `model` (23) | LDAP/entries | All files read in full (`model` records skimmed) |
| `groups` (7) | Groups | All files read in full |
| `audit` (21) | Audit | All 21 files read in full |
| `license` (9) and `com.enssolutions.license` (12) | Audit | All files read in full; license schemas for H2, MySQL and PostgreSQL |
| `webhooks` (8), `jobs` (5), `cluster` (7) | Webhooks/jobs/cluster | All files read in full |
| `metrics` (7), `analysis` (5), `util` (2) | Metrics/analysis | All files read in full |
| `sso` (8), `x509` (9), `integration` (10), `secrets` (2) | Security | All files read in full |
| `PortalApplication` | Lead | Read |

### Database

Flyway migrations `V1`, `V2`, `V3`, `V4`, `V12` and `V13` were read in full. The V5–V11 gap was checked against git history: those versions never existed.

### Frontend (`web/src`, `shared/src`)

- **Read in full:**
  - app shell, API layer and `lib/`: `main.tsx`, `App.tsx`, `api/client.ts`, `api/hooks.ts`, `lib/*`;
  - components: `ui`, `Layout`, `MembersCard`, `ImportDialog`, `FieldInput`, `DirectorySearchSelect`, `EntryForm`, `EntryDetails`, `DnBrowser`, `SiteBanners`, `ConsentNotice`, `TagSelect`, `groups/GroupParts`;
  - component folders: `jobs/*`, `charts` (format, frame, Bar, Line, index), `metrics/*`;
  - top-level pages: Directory, Entry, Groups, Group, Sponsored, Login, Home, MyProfile, NotLicensed, NewGroup;
  - metrics pages: MetricsHome, Overview, Dashboard, DashboardEditor, Explorer;
  - admin pages: Audit, Schema, FormEditor, DefinitionEditor, Integrations, AnalysisResults, AnalysisList, LdapDirectories;
  - shared: `shared/src/dn.ts`, `validation.ts`, `index.ts`, and the lint and index code in `schema.ts`.
- **Skimmed:** WidgetEditor; StackedBar, Donut and Column charts; QualityResults, CompareResults, `analysis/common`, DirectorySearchConfig; admin AnalysisEditor, Permissions, License, Forms and Definitions; `shared/src/types.ts`; `app.css` (grep).
- **Build and serving:** `vite.config.ts`, `package.json` files, `package-lock.json`, `web/nginx/templates/*`, `web/nginx/entrypoint.sh`, `web/Dockerfile`.

### Deployment and CI

- **Read:**
  - `backend/Dockerfile`, `web/Dockerfile`;
  - `docker-compose.yml`, `docker-compose.demo.yml`, `docker-compose.mtls.yml`;
  - Helm chart: `values.yaml` (probes, resources, cookies, trustedProxies, audit persistence), `_helpers.tpl` and the configmap;
  - the native systemd unit;
  - `.github/workflows/ci.yml` and `codeql.yml`, `.trivyignore`;
  - `backend/src/main/resources/application.yml`.
- **Skimmed:** `deploy/package/docker/*` (install and upgrade scripts), `scripts/package.sh`.

### Tests

The test suites were executed (§4). Test sources were read only to find coverage gaps around specific findings. No test-quality review was done for every test.

## 4. Tests and tools executed

| Tool | Command | Result |
|---|---|---|
| Maven tests | `./mvnw -B test` | 476 run, 0 failures, 0 errors, 40 skipped (Testcontainers, no Docker) |
| Maven dependency tree | `./mvnw -B dependency:tree` | Inventory in ARCHITECTURE_REVIEW §2 |
| TypeScript | `npm run typecheck` | Pass |
| Vitest | `npm test -w web` | 18 files, 111 tests pass |
| Vite build | `npm run build -w web` and a module-size analysis build | One 665.23 kB chunk (188.16 kB gzip) |
| npm audit | `npm audit --json`; `npm audit --omit=dev --audit-level=high` | 3 high (2 react-router, 1 ws dev); the CI gate fails (BUILD-01) |
| Demo server + JFR + GC log | `spring-boot:test-run` with `A11yDemoServer` | Profiles and GC summary in PERFORMANCE_REPORT §2 |
| `jfr print` / summary | Hot-method aggregation, `--stack-depth 64` | CPU attribution |
| `jcmd Thread.print` | Thread inventory; stack of the stuck metrics threads | JOB-07, MET-01 evidence |
| Python load scripts | `load.py`, `populate.py`, `flood.py`, `met01*.py`, `ent01b.py` (TESTING plan §3) | Measurements and reproductions |
| UnboundID paged-search probe | Standalone Java (`Probe.java`) | Identified the embedded-server paging artifact |
| SafeRegex probe | Standalone Java against `target/classes` | MET-01 standalone confirmation |
| Playwright Chromium | Scripted navigation (150 SPA navigations), request logging, heap sampling | No leaks or console errors; request counts |
| Vitest scratch tests | Real components with user-event | FE-01 confirmation |
| `javap` (reviewers) | JDK `Pattern$GroupCurly`, UnboundID pool defaults, Spring Boot scheduler default | Supporting evidence for MET-01, ENT-06, JOB-07 |

Added for remediation (Batch F): the same `git worktree` comparison against the previous commit, with new methods the tests call stubbed out; multi-threaded local HTTPS webhook receivers that count requests at once per path; `WeakReference` checks that a cancelled job's payload is collected; a heap benchmark in a temporary test class (not committed) that samples the heap after a full GC every 20 ms while an analysis runs, and after 30 runs.

Added for remediation (Batch G): OpenLDAP 2.6.10 (`slapd`, `ldap-utils`) installed in the container from the distribution's package mirror and run on the loopback interface only, with the `sssvlv` overlay at its defaults and 20,028 synthetic entries, then stopped; small Java probes against it with the LDAP SDK (sorted windows on one and on many connections, what frees a sorted list, answers past the end, scan counts, 4/8/32-thread sorted pages); the B-1 driver against it and against the embedded directory, for the code before the batch (a temporary `git worktree` of `dec8d85`) and after.

Added for remediation (Batch H): a throwaway PostgreSQL 16.15 cluster (the server already in the container image; a new data directory, loopback only, `fsync=off`), reached by the PostgreSQL tests through the new `DSP_TEST_DATABASE_URL` switch instead of Testcontainers; it was stopped and its data directory deleted afterwards. The same `git worktree` comparison against the previous commit, for the API-level and web tests.

Added for remediation (Batch E): the same `git worktree` comparison against the previous commit, with calls to methods the old code lacks stubbed out; UnboundID operation interceptors that cap search and page sizes, lose a modify's answer after the directory made the change, or refuse a modify; a Mockito mail sender that fails for one entry; a governance console stub that can answer 404 for one request or for every path; the old web form files swapped in for one run and restored (checked with `cmp`).

Added for remediation (Batch D): a `git worktree` of the previous commit again, running the new backend tests against the old code; a JDK `HttpServer` stub of the governance console; UnboundID operation interceptors counting searches and entries read; for the web tests, the previous file swapped in for one run and restored (checked with `cmp`).

Added for remediation (Batch C): a `git worktree` of the previous commit to measure old and new code back to back on the same machine (B-1), the new pool metrics on the management port, `jstack` on the old rename search, and a standalone UnboundID probe (`Probe2.java`) timing the paging release on the embedded server.

Added for remediation (Batch B): `nginx` 1.24 and `gettext-base` (apt) to render and check the web templates; `shellcheck`; Helm 3.16.4 (in the scratch folder) for `helm lint` and `helm template`; the demo server again for B-10 and B-12.

Added for remediation (Batch L): Trivy 0.75.0 (the version CI pins, checksum checked) with its public vulnerability databases, on the API jar and on a stand-in jar; `actionlint` 1.7.7 (checksum checked) with `shellcheck` on the workflows; `systemd-analyze verify` on the unit; a small JVM program for the out-of-memory exit.

Added for remediation (Batch M): `jshell` probes of Java 21's `Pattern`, `java.net.URI` and UnboundID's DN parser and `decodeGeneralizedTime`, set side by side with Node, to settle each case in the parity fixture; a small store benchmark (B-2) compiled with `javac` against the old and the new `target/classes`; the new DN tests and the new shared-store test run against the previous files to show that they fail there.

Added for remediation (Batch N): the local nginx 1.24 (Ubuntu) serving the built client with the container's template, before and after; Playwright with the preinstalled Chromium for B-9, with Lighthouse's mobile throttling applied through the DevTools protocol (Lighthouse itself is not installed), and for two release scenarios; `curl` for the headers; `shellcheck` and `nginx -t` on the native package's generated site. nginx 1.24.0's and 1.26.0's `conf/mime.types` were read from nginx's public repository.

Added for remediation (Batch O): a temporary test calling the request and end-date stores (B-6), run on the code before and after against a local PostgreSQL 16 cluster with `fsync` on; one deliberate change to the new code (the lock on the requester removed) run against the concurrency tests, then put back.

Added for remediation (Batch P): the whole backend suite run a second time with a Turkish default locale (`-DargLine="-Duser.language=tr -Duser.country=TR"`), on the code before and after; a `git worktree` of the previous commit running the new tests against the old code (removed afterwards); two temporary probes in `SsoStateStore` (not committed) that printed the classes inside the stored sign-on requests of the OpenID Connect and SAML tests, and then read each back through the new filter; the local PostgreSQL 16 cluster for the PostgreSQL tests, with its statement log switched on for two test runs (reset afterwards) and temporary prints in `SessionService` and `SharedStoreTest` (not committed), to find why the simultaneous sign-in test failed now and then; the source of Spring Session JDBC 4.1.1, downloaded from Maven Central, to read its session queries.

Added for remediation (Batch Q): `EXPLAIN (ANALYZE, BUFFERS)` on a throwaway database of the local PostgreSQL 16 cluster filled with synthetic jobs, webhook deliveries and failed sign-ins (DB-02); temporary benchmark tests, never committed (a 5,000-member group, the access check, the analysis normalization, the findings search); JFR on the group benchmark; the changed classes swapped for their previous versions one at a time to run the new tests against the old code, then put back.

Added for remediation (Batch R): a Playwright probe counting API requests on sign-in and on full reloads, against the production build of the current client and of the audited revision `5792c26` (built from a temporary `git worktree`, removed afterwards); the B-13 typing benchmark (Event Timing and long tasks in Chromium with the CPU slowed 4×), on two builds served side by side by `vite preview`; the web tests run against the previous version of each changed file.

Added for remediation (Batch S): `mvn dependency:tree` (which Jackson 2 artifacts come in, and through what, INF-09); the public UBI 9 BaseOS repository's metadata (`repomd.xml` and the package list) read over HTTPS to see which `krb5-libs` it offers (INF-10; nothing about the project sent); each new test run on the code before the batch.

Not available: OWASP Dependency-Check, k6/JMeter/Gatling, Lighthouse, async-profiler, Docker. (Trivy was not available during the audit itself; it was run in Batch L.)

## 5. Findings verified by the lead auditor

| Finding | How verified |
|---|---|
| MET-01 | Runtime: standalone probe (> 10 s against a 50 ms budget); API as the non-admin `alice` (4 threads pinned, cancel ineffective, benign job queued); stack captured |
| ENT-01 | Runtime: LDIF import of `jpegPhoto` stored ASCII base64 instead of bytes |
| AUD-04 | Runtime: 500 distinct-path anonymous POSTs gave +500 audit lines; same path gave +1 |
| SEC-01 | Runtime (partial): +300 audit lines for 300 distinct-name logins; +201 for 200 same-name attempts (192 were 429). The consent-audit claim was **not** reproduced |
| FE-01 | Component tests with the real components (both dialogs fail as described) |
| ENT-06 | Runtime: connection ids 78 → 273 in 10 s at 32 users with pool size 10 |
| ENT-08 | Runtime: `total=1000`, `truncated=true`, empty pages past 20; latency series |
| AUD-02 | Runtime: linear latency growth with history size |
| JOB-07 | Runtime thread dump: one `scheduling-1` thread for 11 `@Scheduled` methods |
| BUILD-01 | The exact CI command exits 1 |
| SEC-02, SEC-04, AUD-01, AUD-03, AUD-05, LIC-01, CLU-01, DB-01, JOB-01, JOB-05, HOOK-01, MET-03, MET-07, MET-08, ENT-02, ENT-03, ENT-04, GRP-01 | Code re-read by the lead (excerpts in the reports) |

Every other finding carries the confidence assigned by its reviewer, who traced it in the code. None of them was dropped as false, but one reviewer claim was corrected:

- "Each consent call writes an audit record" (SEC-01) was not reproduced, and the report says so.

## 6. Environmental limitations

1. **No Docker daemon.** During the audit and Batches A to G the PostgreSQL Testcontainers tests (40, then 41) were skipped, and no shared-database (multi-replica) runtime behaviour was exercised. CLU, DB, AUD-03/08/15, JOB-01/04 and LIC-03 are code-based only. From Batch H the PostgreSQL tests (43, 55 after Batch J) run against a local PostgreSQL 16 instead (`DSP_TEST_DATABASE_URL`), all passing; they cover two replicas in one JVM against one database, not separate processes under load. Batch J added a database that stops answering (an in-test TCP proxy) and a held audit lock, and measured lock release after a vanished host with `iptables`; a real failover was not tested.
2. **Embedded directory in the same JVM.** Absolute latencies include directory CPU (64.8% of samples), and the in-memory server's paged-results implementation is pathologically slow (13.6 s for 27.5k entries at page size 500), which distorts metrics recount times. No real OpenLDAP or AD was available, so server size limits, ranged retrieval and the LDAPS handshake cost are unmeasured.
3. **C1-only JIT** (`spring-boot:test-run` adds `-XX:TieredStopAtLevel=1`) and a 4-vCPU container: throughput numbers are lower bounds.
4. **No k6, JMeter, Gatling, Lighthouse or async-profiler.** Python closed-loop scripts and JFR were used instead. Core Web Vitals (LCP, INP) were not measured.
5. **No offline vulnerability databases for Java dependencies.** Only npm advisories were checked during the audit. CI's Trivy image scan is the existing control, and it does read the libraries in the API image's jar. In Batch L the pinned Trivy was run here, with its public databases, on the jar: no known vulnerability.
6. **No clock manipulation.** LIC-01 was verified by code only during the audit. Batch L tested it with a shifted `Clock` in tests, not by changing a server's time.
7. **No real IdP, governance console, SMTP or SIEM endpoints.** SSO, governance, mail and forwarding paths were verified by code only.

## 7. Components not reviewed or only partly reviewed

| Component | Status | Reason |
|---|---|---|
| `deploy/openldap/*` (demo OpenLDAP image, schema, LDIF) | Skimmed | Demo and test asset, not part of the product runtime |
| `docs/accessibility` and the README prose | Not reviewed for correctness | Documentation, except where cited |
| `scripts/generate-dev-certs.sh`, `scripts/release-bundle.sh` | Not reviewed | Developer and release tooling |
| `backend/src/test` | Executed; read only around findings | Out of scope for code-quality review |
| `web/e2e` (Playwright a11y specs) | Not executed as a suite | Same tooling exercised manually; CI runs it |
| Accessibility audit (axe) | Not repeated | Covered by the existing CI job |

## 8. Findings requiring further validation

| Finding | What is needed |
|---|---|
| ENT-02 | A multi-definition test configuration (People with WRITE plus HR matched by mail) to demonstrate the takeover end to end |
| GRP-02 | Depends on configuration: check whether any production group-access definition's open or request filter matches a configured admin group |
| LIC-01 | Batch L tested two-year jumps with a shifted `Clock` (file mode, and two license managers on one local PostgreSQL). Still to see: a real server's clock changed, an NTP fault or a virtual machine restored from a snapshot |
| INF-04 (Batch L) | A container reaching its memory limit (no Docker here; the exit and restart were shown on a plain JVM), and whether the JVM reads the systemd unit's `MemoryMax` on a cgroup v2 host (this one has v1) |
| Item 4.5 (Batch L) | The new `dependencies.yml` workflow running in GitHub Actions: linted and its commands run here, not yet run there |
| AUD-09 (Batch M) | Audit throughput on real network storage (NFS, EFS); Batch M measured this disk and a sync modelled as a 2 ms sleep, on the store rather than over HTTP |
| AUD-20 (Batch M) | A container's stdout pipe filling up under Docker or Kubernetes; the test blocks the output sink inside the JVM |
| FE-04 (Batch M) | Patterns unlike those in the fixture, and browsers other than Chromium and Node: the translation was settled case by case against Java 21 |
| FE-07 (Batch N) | First load on real phones and slow networks, and in browsers other than Chromium; B-9 used Chromium's emulated throttling. Interaction to Next Paint was not measured |
| GRP-13 (Batch O) | A real rolling upgrade and rollback with two releases serving at once: the older release was represented by its own shared-list code writing the document, not by a running older build. The import of a production-size document on a remote database, and the table under hundreds of users' 60 s summary polls |
| GRP-03 (Batch O) | End-date files larger than 21,000 records; the index costs memory in proportion (four maps of keys) and was not measured |
| MET-12, SEC-17 (Batch P) | Active Directory: ranged attribute values were tested with the embedded directory answering in ranges, and the decoy bind on the embedded directory; neither against Active Directory or a directory with a slow password hash |
| GRP-19 (Batch P) | The governance console's API for naming a user's directory: not available, so requests still name the user by login alone and the API only warns |
| SEC-11 (Batch P) | Several replicas behind a load balancer: simultaneous sign-ins were tested through one application on one PostgreSQL server |
| DB-02 (Batch Q) | Index build time and plan choice on a production-size `dsp_job` table and other PostgreSQL versions; measured on 20,006 synthetic rows on PostgreSQL 16 |
| JOB-08, DB-03 (Batch Q) | Several replicas behind a load balancer: two replicas were represented by two services on one PostgreSQL server in one JVM. Other replicas' foreground jobs are still not counted |
| GRP-11, ENT-17 (Batch Q) | Large groups and many group memberships on Active Directory or OpenLDAP: measured on the embedded directory and in a microbenchmark |
| AUD-19 (Batch Q) | A real Splunk HEC endpoint and its keep-alive timeout: the connections were counted at a local stub |
| FE-09, FE-10, FE-14, FE-15, FE-17 (Batch R) | Browsers other than Chromium, and real phones: the tests run in jsdom, and the accessibility suite in Chromium |
| FE-11 (Batch R) | A real Active Directory schema (B-13 used the demo directory's schema copied up to that size) and slow machines without CPU throttling |
| Duplicate first-load requests (Batch R) | The development server (`npm run dev`), where the audit's count was probably taken: not counted. The production build asked for each endpoint once |
| INF-10 (Batch S) | The image scan with the krb5 exceptions removed (no Docker here): CI's scan of the next API image build decides; the web image depends on its base image digest |
| INF-08, AUD-22 (Batch S) | A real SIEM reading the import warning and the `X-Audit-Pruned-Through` header |
| MET-17 (Batch S) | Several replicas: a configuration change on one reaches another's chart cache when that replica reads the configuration (`DSP_CONFIG_REFRESH`); not tested across processes |
| SEC-02 | A black-holed second directory against a real Kubernetes probe |
| DB-01, CLU-03 (Batch J) | A real primary-to-standby failover, PgBouncer (in transaction mode the per-session settings don't stay with the connection) and a cloud load balancer that drops idle connections. Batch J tested a database that stops answering through an in-test proxy and a vanished host with `iptables` |
| DB-01 (Batch J) | Whether any legitimate statement (an audit export or verification on a large history, a prune chunk) takes more than the 30 s statement timeout on a loaded production database |
| JOB-01, CLU-01, LIC-02, SEC-15, AUD-08 (Batch J) | Several API instances behind a load balancer under load; Batch J tested the locks with threads in one JVM and a second service on the same database |
| CLU-02 (Batch K) | Two real releases serving traffic against one database during a rolling upgrade; Batch K tested documents written as a newer release would write them |
| AUD-13 (Batch K) | The audit import's speed against a remote database with `fsync` on (Batch K measured a local PostgreSQL with `fsync` off: about 33 s for 2,000,000 events) |
| INF-05 (Batch K) | A real Kubernetes rolling update: the `preStop` sleep and the order in which a pod leaves the Service, and the web image built with `STOPSIGNAL SIGQUIT` (no Docker here; checked with a local nginx) |
| AUD-03, AUD-15, DB-02 | `EXPLAIN ANALYZE` on a populated PostgreSQL before adding indexes. The Batch C changes for AUD-03 (early stop) and AUD-15 (chunked prune), and the batched delivery insert of HOOK-01, ran only as far as the existing PostgreSQL tests reach them (Batch H, local server); they have no test of their own |
| GRP-01, GRP-14 | Group search against a real governance console under load (Batch D measured a loopback stub) |
| ENT-03, GRP-12, ANA-03 | Batched one-level reads (OR of up to 100 RDNs) against real OpenLDAP and AD size and filter limits; the time to save a 5,000-member group (B-4) |
| ENT-06 | The pool limit, the paging release and silently dropped connections against a real OpenLDAP or AD (Batch C changed the pool; the "503 after idle" failure was not reproduced with the in-memory server) |
| ENT-04, MET-12 | Real AD and OpenLDAP size limits and ranged retrieval (Batch E pages the expiry scan; tested against the embedded server with a 100-entry cap) |
| ENT-11, GRP-15 | Which production directories list the assertion control (`1.3.6.1.1.12`) and the permissive-modify control, and how each compares asserted values; without the assertion control the gap between read and write stays open |
| GRP-07, GRP-25 (shared database) | The `EntryChanged` follow-ups that run after the audit event's transaction with PostgreSQL: `SharedGroupAccessTest.whatFollowsAChangeInTheEditorCommitsAfterItsAuditEvent` (added in Batch E; first run in Batch H against a local PostgreSQL, passes) |
| GRP-04, GRP-05 | A real governance console: whether it honours `Idempotency-Key`, and what it answers for a request it no longer has |
| MET-04, ANA-01, ANA-02, JOB-02 | Heap measurement at 100k-entry scale. Batch F measured B-8 at 1,000 entries of 500 values per source on the embedded server (REMEDIATION_PLAN, Batch F) |
| CLU-06, CLU-07, HOOK-03, JOB-04, JOB-05, JOB-06 | Batch F changes. Batch H ran the existing PostgreSQL tests against a local server: the webhook cases of `SharedStoreTest` (HOOK-03; one failed on the Batch F code and was fixed), `SharedImportTest` (the first import, CLU-07) and the job cases of `SharedStoreTest` (the job mirror) pass. Still without a test of their own: CLU-06 (the delete lock), the import cut short (CLU-07), and JOB-04/05/06 (`JobMirrorTest`, TESTING_AND_BENCHMARK_PLAN §2) |
| ENT-08 (Batch G) | Server-side sort and VLV on Active Directory and 389 Directory Server (count accuracy, refusals for large searches, whether a context ID is returned, and so the cost of a reconnect per directory-sorted page); OpenLDAP 2.6 with `sssvlv` was tested locally, a tuned OpenLDAP with ordering rules added to its schema was not |
| SEC-07, SEC-14 (Batch I) | Real CAs' OCSP responders and CRL distribution points from inside the deployment's network, through its proxy if it has one (Batch I used a loopback test responder, public CA CRLs through this environment's proxy and a local https server); a production-size CRL (tens of MB) under concurrent first sign-ins, for heap |
| GRP-20 (Batch I) | A real governance console over https, its error answers and its token file rotation (Batch I used a loopback stub and a temporary file) |
| GRP-21 (Batch I) | Production group definitions where owners nest groups: they lose that ability (only editors may add non-people) |
| FE-18 | The UBI9 `nginx-126` web image's own MIME table and headers (no Docker here). Batch N checked a local nginx 1.24 with upstream's table and added a CI step that fetches the main script from the built image and fails unless it is gzipped and sent with `immutable` |
| FE-11 | React Profiler with an AD-sized schema |
| SEC-12, GRP-19 | Marked Potential; need specific inputs or configurations |
| All "High confidence" items | Regression tests in TESTING_AND_BENCHMARK_PLAN §2 will confirm or refute them during implementation |

## 9. Side effects of the audit

- **Reproductions on the local demo server:** the demo server ran locally with synthetic data, and some reproductions changed its (throwaway) state:
  - a `jpegPhoto` field was added to the demo `form-partner`;
  - one entry `uid=binprobe` was imported;
  - 27.5k synthetic people were imported.
- **Cleanup:** the demo server was stopped, and its data directory (`backend/data`, created by the run because of INF-06) was deleted. `vite preview` was also stopped.
- **Batch S:** one local PostgreSQL cluster for the PostgreSQL tests (as in Batch H; stopped and deleted afterwards); scratch copies of the changed files for the runs on the old code (deleted); the downloaded repository metadata (deleted); one demo-server session for the accessibility suite (stopped; its data went to a temporary folder, and no `backend/data` was created).
- **Batch R:** three demo-server sessions (the first-load counts, the first B-13 set and the accessibility suite; the reload count on `/d/staff`, the first probe having used a path that isn't a route; the B-13 script run as documented and the alternating set) with `backend/data` deleted after each; `vite preview` instances on loopback ports serving builds from the scratch directory (stopped afterwards); one temporary `git worktree` of `5792c26` (removed). Nothing was fetched or sent.
- **Batch Q:** one local PostgreSQL cluster for the PostgreSQL tests and the `EXPLAIN` measurements (as in Batch H; a throwaway database of synthetic data; stopped and deleted afterwards); temporary benchmark and probe test classes, never committed and deleted afterwards; one demo-server session for the accessibility suite (`backend/data` deleted afterwards). Nothing was fetched or sent.
- **Batch P:** one local PostgreSQL cluster for the PostgreSQL tests (as in Batch H; stopped and deleted afterwards), one temporary `git worktree` of the previous commit (removed), two temporary probes in the SSO state store and temporary prints in the session code and its test, never committed, and one download of a library's source from Maven Central (nothing about the project was sent). The demo server ran for the accessibility suite and was stopped; `backend/data` was deleted.
- **Batch O:** one local PostgreSQL cluster for the PostgreSQL tests and the B-6 measurements (as in Batch H; stopped and deleted afterwards); a temporary benchmark test class, never committed and deleted afterwards; one demo-server session for the accessibility suite (`backend/data` deleted afterwards).
- **Batch N:** one demo-server session for B-9, the release scenarios and the accessibility suite (`backend/data` deleted afterwards); local nginx instances on loopback ports serving copies of the built client from the scratch directory (stopped afterwards); a second client build with two changed sentences, made for the release scenario (the source put back with `git checkout`, and the client rebuilt); a native package built into the scratch directory. The scratch files were deleted afterwards. Two files were fetched (nginx's MIME tables); nothing was sent.
- **Batch M:** one local PostgreSQL cluster for the PostgreSQL tests (as in Batch H; stopped and deleted afterwards); one demo-server session for the accessibility suite (`backend/data` deleted afterwards; a demo server left running from earlier in the session was stopped first); benchmark audit stores under `backend/target` and the benchmark's classes in the scratch directory (deleted afterwards). Nothing was fetched or sent.
- **Batch L:** one local PostgreSQL cluster for the PostgreSQL tests (as in Batch H; stopped and deleted afterwards), one demo-server session for the accessibility suite (`backend/data` deleted afterwards), and in the scratch directory the Trivy and actionlint downloads, Trivy's databases, a stand-in jar and a small out-of-memory program (deleted afterwards). Trivy downloaded its public databases and the jar build fetched Maven's jar plugin libraries from Maven Central; nothing from the repository was sent anywhere.
- **Batch K:** one local PostgreSQL cluster for the PostgreSQL tests and the startup measurements (as in Batch H; two extra throwaway databases for the measurements; stopped and deleted afterwards), 2,000,000 synthetic audit events (1.3 GB of files in the scratch directory, deleted afterwards) generated by a temporary test class that was deleted and never committed, one temporary `git worktree` of the previous commit (removed), a local nginx with a stand-in upstream for the stop-signal check (stopped and deleted), and demo-server sessions for the startup measurements and the accessibility suite (`backend/data` deleted afterwards). No external system was contacted.
- **Batch J:** one local PostgreSQL cluster for the PostgreSQL tests (as in Batch H; stopped and deleted afterwards), `iptables` rules dropping the packets of two `psql` sessions for the lock-release measurement (removed afterwards; none left), one temporary `git worktree` of the previous commit (removed), and one demo-server session for the accessibility suite (`backend/data` deleted afterwards). On the old code, three tests hung on purpose-blocked connections; they were released by ending their sessions on the local test server (`pg_terminate_backend`).
- **Batch I:** one local PostgreSQL cluster for the PostgreSQL tests (as in Batch H; stopped and deleted afterwards), one temporary `git worktree` of the previous commit (removed), and one demo-server session for the accessibility suite (`backend/data` deleted afterwards). To check the new revocation fetcher's TLS and proxy paths, a throwaway program fetched four public resources through this environment's proxy (the Maven Central index page, `wrong.host.badssl.com` to see host-name verification refuse it, and two CA root CRLs from GlobalSign and DigiCert) and one from a local https server with a temporary self-signed certificate; nothing was sent but the requests themselves, and the program and its key stores were deleted.
- **Batch H:** one local PostgreSQL cluster for the PostgreSQL tests (synthetic data; stopped and deleted afterwards; the container image's own cluster untouched), one temporary `git worktree` of the previous commit (removed), and one demo-server session for the accessibility suite (`backend/data` deleted afterwards). No external system was contacted.
- **Batch G measurements:** five demo-server sessions (two against the local OpenLDAP, three against the embedded directory with 20,000 synthetic people; one from a temporary `git worktree` of the previous commit), and one more for the accessibility suite. The OpenLDAP server, its data and the worktree were removed afterwards, and `backend/data` deleted.
- **Batch F measurements:** all in tests against the embedded directory and local receivers, and one temporary heap benchmark class run on both versions and then deleted; one demo-server session for the accessibility suite. The temporary worktree was removed and `backend/data` deleted afterwards.
- **Batch E measurements:** all in tests against the embedded directory and a loopback console stub; one demo-server session for the accessibility suite. The temporary worktree was removed and `backend/data` deleted afterwards.
- **Batch D measurements:** all in tests against the embedded directory and a loopback console stub; one demo-server session for the accessibility suite. The temporary worktree was removed and `backend/data` deleted afterwards.
- **Batch C measurements:** four demo-server sessions with 20,000 synthetic people each, and one more for the accessibility suite (one from a temporary `git worktree` of the previous commit, removed afterwards). For one session a temporary flag in `LdapDirectory` turned the paging release off; it was removed, and the committed code never had it. `backend/data` was deleted again afterwards.
- **External systems:** no external system was contacted except npm advisories through `npm audit`, and, in Batch G, the distribution's package mirror to install OpenLDAP (no application data was sent).
- **Repository and secrets:**
  - no repository source, configuration or test file was modified;
  - no secrets were read, printed or included in these reports;
  - demo credentials are referenced by file location only.

## 10. Second pass (2026-12-22, revision `2d1cf59`, release `v0.0.15`)

Sections 1 to 9 record the first pass and its remediation batches. This section records the second audit pass, run on the merged code after pull requests #82 and #83. The working tree was clean at the start; the branch was restarted from `origin/main` at `2d1cf59`. **The only repository change made by this pass is to the nine documents in `docs/audit/`.** No application source, test, configuration or deployment file was modified.

### 10.1 Method

1. **Discovery and baseline (lead).** Re-read the build files, workflows and the nine reports; counted the code; built and ran the backend suite (with the PostgreSQL tests against a local PostgreSQL 16), the web typecheck, tests and build, and the dependency scans.
2. **Static review in ten slices by independent reviewers.** Each reviewer read one slice in full at `2d1cf59` with the callers and callees involved, was told which first-pass findings and fix batches touched the slice, and was asked for three things: defects in the fix code, first-pass fixes that do not hold, and defects the first pass missed. Each wrote small probe programs against the compiled classes (reviewers did not run the build or the test suite, to keep the machine free for measurements).
3. **Runtime analysis (lead).** Two demo servers side by side, one built from the first-audit revision in a git worktree and one from `2d1cf59`, with the same seeded synthetic data; a third with the metrics port for counting directory operations; a fourth with the packaged heap for the resource-exhaustion reproductions; a scratch PostgreSQL database; a memory cgroup for the collector check.
4. **Verification (lead).** Every Critical and High claim was reproduced over HTTP, re-measured with the lead's own harness, or re-run from the reviewer's probe, with one exception (P2-JOB-02, accepted on the reviewer's end-to-end run and stated as such). Medium findings were read in full and their code checked; Low and Informational findings were read and placed. Each finding carries a "Lead verification" line that says what was done.
5. **Reporting.** A second-pass section in each of the nine documents. First-pass text is kept as history.

### 10.2 Progress checklist (second pass)

| Stage | Status |
|---|---|
| 1 Discovery | Done (ARCHITECTURE_REVIEW §10) |
| 2 Baseline | Done (TESTING_AND_BENCHMARK_PLAN §7.1) |
| 3 Static analysis | Done: ten slices, every main source file in a reviewer's reading list (§10.3); the test suite only in part (§10.6) |
| 4 Runtime analysis | Done within the limits of §10.5 |
| 5 Cross-layer analysis | Done (PERFORMANCE_REPORT P2.4, ARCHITECTURE_REVIEW §10.3 and §10.4) |
| 6 Reporting | Done (this commit) |
| 7 Remediation approval | Batch P2-A approved 2026-12-22; all remaining batches approved the same day ("complete all batches"), with three owner decisions recorded in REMEDIATION_PLAN |
| 8 Implementation | Batches P2-A (§10.9), P2-B (§10.10), P2-C (§10.11), P2-D (§10.12), P2-E (§10.13), P2-F (§10.14), P2-G (§10.15), P2-H (§10.16), P2-I (§10.17) and P2-J (§10.18) done: every item of the plan has been worked on. Of P2-F and P2-J the parts that need a container engine, a cluster, a release tag or CI are written and not run |
| 9 Final verification | Done after every batch (§10.9 to §10.18) and over everything on the final code (§10.19). CI, the images, the chart on a cluster and the release job were not run |

### 10.3 Slices, files and findings

| Slice | Scope | Critical | High | Medium | Low | Info | Total |
|---|---|---|---|---|---|---|---|
| SEC | Security and authentication: `config`, `sso`, `x509`, `integration`, `secrets`, sign-in services, `SafeRegex` | 1 | 2 | 0 | 3 | 1 | 7 |
| ENT | Entries and LDAP: `ldap`, `schema`, `transfer`, `store`, `expiry`, `model`, `EntryService`, entry and admin controllers |  |  | 4 | 7 | 3 | 14 |
| GRP | Groups, access requests, governance client, membership end dates |  | 1 | 5 | 8 | 3 | 17 |
| AUD | Audit: stores, search, forwarders, denials, tokens, migration |  | 2 | 3 | 6 | 1 | 12 |
| CLU | Cluster and shared database, webhooks, licensing and the license library, migrations |  |  | 3 | 5 | 1 | 9 |
| JOB | Jobs, metrics, analysis | 1 | 1 | 2 | 5 | 2 | 11 |
| FEP | Frontend pages (all 28) with hooks, client and shell |  |  | 6 | 11 | 1 | 18 |
| FEC | Frontend components, API client, hooks, charts, the shared validation package |  |  | 7 | 7 | 3 | 17 |
| INF | Deployment, build and CI: Dockerfiles, compose, nginx, Helm chart, packages, scripts, workflows, `pom.xml` |  |  | 5 | 14 | 1 | 20 |
| TEST | The test suite: infrastructure in full, about half of the tests added since the first audit, pattern searches over the rest |  |  | 4 | 9 | 1 | 14 |
| Lead | Dependency scan (P2-BUILD-01) | | | | 1 | | 1 |
| **All** | | **2** | **6** | **39** | **76** | **17** | **140** |

Three more findings were made during remediation and are not in this table, all Low, all fixed in the batch that found them, all in BUG_REPORT: P2-INF-21 (Batch P2-F), P2-GRP-18 and P2-FEP-19 (Batch P2-J).

Files: all 222 Java files under `backend/src/main/java` except the bootstrap class `PortalApplication` appear in a reviewer's list of files read in full or in the stated part; likewise all 73 non-test files under `web/src`, the 5 files of `shared/src`, all 9 migrations, `application.yml` and `application-mtls.yml`, both Dockerfiles, the three compose files, the nginx configuration, the whole Helm chart with its 11 CI value files, the Docker and native packages, the packaging scripts and the three workflows.

Critical execution paths traced end to end in this pass: chart request → job → scan → aggregator; request path through nginx, the servlet filters, authorization and controller mapping; navigation badge → request summary → directory; audit search, History and export from the page to the store reader; sign-in and SSO refusals to the audit store; webhook enqueue → outbox → sender with the shared database; tag push → image build → publish → approval → signing (by reading the workflow).

### 10.4 Tests and tools executed

| Tool or run | By | Result |
|---|---|---|
| Backend test suite with the PostgreSQL tests (`./mvnw -B -o test`, local PostgreSQL 16) | lead | 879 run, 0 failures, 0 errors, 1 skipped by design |
| Web typecheck, unit tests, production build | lead | pass; 219 tests; sizes in TESTING_AND_BENCHMARK_PLAN §7.1 |
| `npm audit --omit=dev --audit-level=high`; full `npm audit` | lead | 0; 3 development-only advisories (P2-BUILD-01) |
| Demo servers of both revisions, load script (entry list, audit search) | lead | PERFORMANCE_REPORT P2.2, M-1 and M-2 |
| Directory-operation counter on the metrics port | lead | M-4 (P2-GRP-01) |
| Reproductions over HTTP: P2-JOB-01, P2-SEC-01, P2-SEC-02, P2-AUD-01; B-10 and B-11 re-checks | lead | TESTING_AND_BENCHMARK_PLAN §7.5 |
| Harness on `FileAuditStore.ReverseLines` | lead | M-3 (P2-AUD-02) |
| `psql` with `EXPLAIN (ANALYZE, BUFFERS)` on a scratch database of 200,000 synthetic deliveries | lead | M-5 (P2-CLU-01) |
| Memory cgroup with `java -Xlog:gc -version` | lead | M-6 (P2-INF-04) |
| `jstack`, `ps` on the lead's own servers | lead | thread states for P2-SEC-01 |
| Re-run of reviewers' probes: late-answer writes, scan permits, governance stall, NUL import | lead | P2-ENT-01, P2-ENT-03, P2-GRP-02, P2-GRP-03 |
| GitHub REST API (read only): tags, workflow runs for the release question | lead | P2-INF-05; the environments API was refused by the session's proxy |
| About 90 probe programs (Java against `backend/target/classes`, Node against the real frontend modules, `helm lint` and `helm template` with Helm 3.16.4, regex fuzzing of about 213,000 patterns, a 1.5-million-case validation parity run) | reviewers | cited in the findings |
| Not used in this pass: Java Flight Recorder, GC logs, heap dumps, a browser (Playwright, Lighthouse, DevTools), JMeter/Gatling/k6, Trivy, CodeQL (CI ran the last two on `v0.0.15`) | | |

### 10.5 Environmental limitations

- One VM with 4 vCPUs and 15 GB, no Docker, no Kubernetes; load generator and servers share it.
- The directory is the embedded in-memory one. No OpenLDAP, 389 Directory Server or Active Directory in this pass.
- PostgreSQL is local, on loopback, with `fsync` off: no network latency, no failover, no pooler.
- No identity provider, certificate authority, governance console, Splunk or syslog collector: SAML, X.509 and the forwarders were reviewed by reading and with local stand-ins only.
- No browser run: frontend claims rest on code reading and Node probes of the real modules.
- The reviewers worked while the lead measured; the measurements that matter were repeated on an idle machine (M-1) or are ratios taken under the same conditions (M-2).
- The `release` environment's protection rules and the identity that pushes version tags could not be read.

### 10.6 Not reviewed, or only partly

- **Tests.** The test infrastructure was read in full and about half of the tests added since the first audit. Not read: most of the older large classes (`GroupsTest`, most of `ApiIntegrationTest`, `StartupChecksTest`, `DirectoriesConfigTest`, the license library's tests), the rest of the changed backend tests, and 23 of the 30 frontend test files. Statements about "all tests" in P2-TEST findings come from pattern searches and say so.
- **Shared-database behaviour across replicas** of the sign-in limits, the per-user session limit, the job mirror and the per-user job limit: code analysis only.
- **SAML and X.509 sign-in at runtime; the SAML request round trip of the session serializer.**
- **Per-object authorization** was reviewed inside each slice (entries, groups, metrics, jobs, audit); no reviewer swept all controllers for it as one question.
- **The unused SQL dialect files of the license library** (`schema/h2.sql`, `schema/mysql.sql`), the demo OpenLDAP schema and demo data, `web/e2e` and the Playwright configuration, `docs/accessibility`.
- **Benchmarks B-2 to B-4, B-6 to B-9 and B-12** were not repeated.

### 10.7 Findings requiring further validation

| Finding | What is missing |
|---|---|
| P2-JOB-02 | The lead did not repeat the two-user run |
| P2-SEC-03 | Counts are the reviewer's; needs OIDC or SAML configured. The SAML assertion consumer path is code analysis only |
| P2-AUD-01, anonymous IPv6 route | Class-level probe only; not sent over HTTP from rotating /64 blocks |
| P2-ENT-02, P2-GRP-06, P2-ENT-09 | Depend on configuration or directory behaviour; not run (P2-ENT-09: the save is refused whatever the directory does since Batch P2-G, §10.15) |
| P2-ENT-11, P2-ENT-12, P2-ENT-13 | Need Active Directory or OpenLDAP |
| P2-GRP-09, P2-GRP-13 | Depend on the governance console's contract, which is not in the repository |
| P2-INF-01 to P2-INF-03, P2-INF-08, P2-INF-14 | Read from the chart and compose files; no cluster or container run |
| P2-INF-04 | Collector choice confirmed; pause lengths not measured (measured in Batch P2-F, §10.14) |
| P2-INF-05 | Workflow mechanics read; the tagger and the approval rules could not be inspected |
| P2-AUD-05 | Shown against a local peer that stops reading; no real collector or load balancer |
| P2-CLU-01 to P2-CLU-04 | Statement costs measured locally; two real replicas and a pooler not available |
| All frontend findings marked "needs a browser" | Steps are in the findings |
| M-1 | The cost of sorted pages on a real directory server |
| P2-GRP-18 (Batch P2-J) | A real run of the membership-expiry job longer than its 30-minute lock; a directory write longer than the idle-transaction limit, after which the per-record lock is gone |
| P2-FEP-19 (Batch P2-J) | Browsers other than Chromium, phones, text zoom; the pages and states the accessibility suite does not visit |
| P2-TEST-11 (Batch P2-J) | The governance exchange files are written by hand from the client; a console has to confirm them |

### 10.8 Side effects of the second pass

- **Local processes, all started and stopped by the audit:** four demo servers on loopback ports (one from a temporary git worktree of `5792c26`; that revision writes `backend/data` inside its worktree, which was removed with it); the reviewers' short-lived stub servers; a throwaway PostgreSQL 16 cluster on a loopback port with scratch databases of synthetic data (stopped and deleted).
- **Deliberate failures on throwaway servers:** one server was ended by the P2-JOB-01 reproduction, and two had their chart threads pinned by the P2-SEC-01 reproduction and were then stopped. One demo user's session was signed out by the P2-SEC-02 reproduction.
- **Synthetic data only:** 20,008 seeded people per benchmark server, 5,000 people and one 5,000-member group for the memory reproduction, 60 groups with 60 open requests, about 20,200 audit events, 200,000 synthetic webhook rows, a 100,000-line synthetic audit file.
- **Two memory cgroups** were created for the collector check and removed.
- **External systems:** npm's advisory service through `npm audit`, and read-only GitHub REST calls on this repository (tags and workflow runs). No application data, credential or personal detail was sent anywhere.
- **Not kept:** the probe programs, their outputs and the reviewers' working notes stayed in the session's scratch directory and are not in the repository. Each finding states its inputs; TESTING_AND_BENCHMARK_PLAN §7.4 and §7.5 hold the harness and the reproductions for the Critical and High findings.
- **Repository and secrets:** no secret was read, printed or included in these reports; demo credentials are referenced by file location only.

### 10.9 Batch P2-A (2026-12-22)

**Files changed** (code commit `fe8d667`): `metrics/Aggregator`, `MetricEngine`, `MetricWidget` and the new `MemoryBudget`; `util/RegexCheck`, `SafeRegex`, `AddressBlocks`; `service/FormValidator`; the new `config/ApiPaths` and `config/StoredPatternNotices`; `config/SessionControlFilter`, `RequestHeaderCsrfFilter`, `PortalProperties`; `audit/AccessDenials`; `sso/SsoSecurity`, `SsoSignIn`, `SsoProperties`; `groups/AccessRequests`, `GroupService`; `integration/ApiRateLimiter` (a comment); `application.yml`; the web tier's entrypoint and both nginx templates; `scripts/package.sh`; the Docker package's compose file and env template; the Helm chart (values, schema, web deployment, README); the README and `.env.example`; and the tests named in REMEDIATION_PLAN "Batch P2-A".

**Tests and tools executed.**

| What | Result |
|---|---|
| Backend suite, `./mvnw -B -o test`, PostgreSQL tests against a throwaway local PostgreSQL 16 | 919 tests, 0 failures, 0 errors, 1 skipped by design; run twice (after the last change too) |
| The new tests on revision `4119553` (git worktree) | Fail as expected, except one sharing test that passes on both by design (REMEDIATION_PLAN "Batch P2-A") |
| Old-against-new comparison of 18,900 chart results | Byte-identical |
| Reproductions B-13, B-14, B-15, the P2-SEC-02 requests and the P2-JOB-02 run, demo servers with the packaged heap, old and new revision | TESTING_AND_BENCHMARK_PLAN §7.8 |
| Both nginx templates and the native package's site rendered; `nginx -t`; a local nginx 1.24.0 in front of a stand-in API | Pass; limit, redirect, off switch and validation behave as documented |
| `helm lint` (default values and the ten CI value files), `helm template` with the new value | Pass |
| Web typecheck, 219 web tests, production build | Pass (no web source changed) |

**Not run:** the accessibility suite (no page changed), the web image build and CI's checks inside it (no Docker), the dependency scans (no dependency changed).

**Limits of what this batch verified** are listed in REMEDIATION_PLAN "Batch P2-A" under "Not verified here": the web image, a real identity provider, a SIEM's rules on the changed events, an upgrade of a real older database, several replicas, and charts on a production-size directory.

**Side effects.** Three demo servers on loopback ports (two of the new revision's build, one of `4119553` from a temporary worktree, which the B-13 reproduction ended once as intended), one local nginx with a stand-in upstream, and one throwaway PostgreSQL cluster were started; all were stopped and the cluster and worktree deleted. Synthetic data only (25,008 seeded people, one 5,000-member group). No external system was contacted.

### 10.10 Batch P2-B (2026-12-23)

**Files changed** (code commit `0e47ca6`): `audit/FileAuditStore`, `AuditStore`, `JdbcAuditStore`, `AuditSearch` and the new `AuditRenames`; `web/AdminAuditController`; `groups/AccessRequests`, `GroupService`; `service/EntryService`, `EntryListCache`, `DirectoryOptions`; `expiry/EntryExpiryService`; `ldap/LdapDirectory`, `SchemaMapper`; `shared/src/validation.ts`, `types.ts` and the pattern fixture; `web/src/pages/admin/AuditPage.tsx`, `components/EntryForm.tsx`, `api/hooks.ts`; `README.md`; the tests listed in TESTING_AND_BENCHMARK_PLAN §7.9.

**Tests and tools executed.**

| What | Result |
|---|---|
| Backend suite, `./mvnw -B -o test`, PostgreSQL tests against a throwaway local PostgreSQL 16 | 943 tests, 0 failures, 0 errors, 1 skipped by design |
| Web: typecheck, vitest, production build | pass; 256 tests |
| The new tests on revision `1853f58` (git worktree, removed afterwards) | fail as listed in REMEDIATION_PLAN "Batch P2-B" |
| Before-and-after probes (JUnit and vitest classes written for the measurement, removed afterwards) | TESTING_AND_BENCHMARK_PLAN §7.9 |
| Independent review of the batch's diff by a second reviewer, read-only | findings and what was done about them in REMEDIATION_PLAN "Batch P2-B" |

**Not run:** the accessibility suite, the Helm lint and the nginx checks (nothing they cover changed); a demo server (every measurement was taken at the class or the test's HTTP level).

**Side effects:** a throwaway PostgreSQL cluster and a worktree of the previous revision were created under the scratch and PostgreSQL directories and removed; nothing outside the repository and the scratch directory was changed, and no outbound request was made.

### 10.11 Batch P2-C (2026-12-23)

**Files changed** (code commits `94442fd` and `11fbba6`): `config/TrustedForwardedHeaderFilter`, `ForwardedHeaders` and `SelfMatchNotices` (new), `config/PortalProperties`, `StartupChecks`; `schema/SelfMatchCheck`; `service/SelfMatchWriters` (new), `EntryService`; `web/AdminFormsController`, `AuditEventsController`; `groups/GroupService`, `MembershipExpiries`, `AccessRequests`; `ldap/Dns`; `cluster/SharedJsonList`, `SharedDocuments`, `SharedDatabase`, `DatabaseProperties`; `integration/ApiTokens`, `ApiTokenFilter`; `audit/AuditTokens`; `application.yml`; migration `V17__group_membership_member_id.sql`; the Helm chart (`_helpers.tpl`, `secret.yaml`, both deployments, `configmap.yaml`, `services.yaml`, `servicemonitor.yaml`, `values.yaml`, `NOTES.txt`); `.github/workflows/ci.yml` (one chart check); `deploy/package/docker/env.template`, `deploy/package/native/install.sh` and its README; `web/src/lib/auth.tsx`, `web/src/components/Layout.tsx`; `README.md`; and the tests listed in TESTING_AND_BENCHMARK_PLAN §7.10.

**Changed again by the follow-up (`11fbba6`):** `groups/GroupService`; `schema/SelfMatchCheck`, `config/SelfMatchNotices`; `config/TrustedForwardedHeaderFilter`, `PortalProperties`; `cluster/SharedJsonList`, `DatabaseProperties`, `SharedDatabase`; `audit/AuditTokens`; `web/src/lib/auth.tsx`; the Helm chart's `_helpers.tpl`, `services.yaml` and `NOTES.txt`; `.github/workflows/ci.yml`; `README.md`; and the tests named in TESTING_AND_BENCHMARK_PLAN §7.10.

**Tests and tools executed.**

| What | Result |
|---|---|
| Backend suite, `./mvnw -B -o test`, PostgreSQL tests against a throwaway local PostgreSQL 16 | 1000 tests, 0 failures, 0 errors, 1 skipped by design |
| Web: typecheck, vitest, production build | pass; 261 tests |
| Each new test with its fix switched off in place | fails as listed in TESTING_AND_BENCHMARK_PLAN §7.10 |
| `helm lint --strict` (default values and the 11 CI value files), the chart steps of CI's `helm` job run locally, `bash -n` on the native installer | pass |
| Independent review of the first code commit by a second reviewer, read-only | 14 points: 11 fixed in the follow-up commit, 2 documented limits, 1 open decision for the owner; REMEDIATION_PLAN "Batch P2-C" |
| The follow-up's 12 new backend tests and 2 new web tests against the first commit's code | fail as listed in TESTING_AND_BENCHMARK_PLAN §7.10 |
| The chart rendered with a 53-character release name | every Service name at most 63 characters (71 before the follow-up) |

**Not run:** a cluster install or upgrade, kubeconform (not installed here), the accessibility suite, a demo server.

**Side effects:** the throwaway PostgreSQL cluster of Batch P2-B was reused for the suite (migration V17 was applied to it by the tests); nothing outside the repository and the scratch directory was changed, and no outbound request was made.

### 10.12 Batch P2-D (2026-12-23)

**Scope.** R2-3.1, R2-3.2, R2-3.3 and R2-3.4 of the second-pass plan: 18 findings (P2-ENT-01; P2-AUD-03, P2-FEP-03, P2-JOB-04, P2-JOB-06; P2-AUD-05 to P2-AUD-11; P2-JOB-03, P2-JOB-05, P2-JOB-07, P2-JOB-08, P2-JOB-09, P2-CLU-07). Code commit `82b3e05`.

**Files changed (production).** `ldap/LdapDirectory`, `ldap/DirectoryException`, `ldap/EmbeddedDirectory`, `service/EntryService`, `service/DataSources`; `audit/SplunkHecForwarder` (rewritten), `audit/AuditStore`, `audit/JdbcAuditStore`, `audit/FileAuditStore`, `audit/AuditEmitter`, `audit/AuditLog`, `audit/AuditDelivery`; `jobs/JobService`, `jobs/Job`, `jobs/JobMirror`; `analysis/AnalysisService`, `analysis/AnalysisResult`, `analysis/AnalysisFindings`, `analysis/AnalysisResultStore`, `analysis/AnalysisResultCleanup` (new); `cluster/SharedDocuments`; `config/PortalProperties`, `config/Observability`, `application.yml`; `web/AdminAuditController`, `web/AdminAnalysisController`, `web/JobsController`, `web/MetricsController`, `web/TransferController`; `shared/src/types.ts`, `web/src/api/hooks.ts`, `web/src/pages/admin/AuditPage.tsx`, `web/src/components/analysis/CompareResults.tsx`; `README.md` (upgrade notes and the affected sections).

**Tests added.** `LostAnswerTest`, `LostAnswerApiTest`, `ScanLimitTest`, `SplunkStallTest`, `SharedAuditVerifyTest`, `FileAuditStoreFailureTest`, `AuditHealthTest`, `JobRetentionTest`, `JobHousekeepingTest`, `AnalysisRunsTest`, `compare-results.test.tsx` (new files); new cases in `AuditLogTest`, `AuditChainTest`, `AuditGroupCommitTest`, `JobsTest`, `SharedStoreTest`, `AnalysisResultStoreTest`, `SharedAnalysisResultStoreTest`, `audit.test.tsx`.

**Tests and tools executed.** Full backend suite with a local PostgreSQL 16 (1056 tests, 0 failures, 1 skipped as before); web typecheck, 266 tests, production build; the new tests against the code before the batch (results in `TESTING_AND_BENCHMARK_PLAN.md` §7.11); an independent read of the batch's diff by a second reviewer, whose findings are in the implementation log.

**Not reviewed or verified, and why.**
- A real Splunk collector, or a load balancer that holds connections open in front of one: none here; the tests use local sockets that stop reading or never finish answering, plain and TLS.
- A real directory losing an answer or failing over during a write: the tests use the embedded directory with an interceptor that drops the connection before or after the change is applied.
- Network storage that fails a sync and then a cut: simulated by overriding those two calls.
- Retention on one replica during an integrity check on another, on real hardware: tested with two stores on one database.
- A container whose stdout is blocked: the output is replaced by one that blocks.
- A rolling upgrade with both releases running: not run. By reading the code, a replica on the earlier release ignores the job view's new field (and drops it from a job it marks as seen or expired, so that result is not refused later, for the rest of its retention), does not cancel a deleted analysis's run and may store its result, which the upgraded replicas remove at their next start.
- What the second reviewer could not determine without running against real systems: how the JDK HTTP client releases a connection the collector closes at the moment of a send; which result a real directory client gets for a write on a connection that is black-holed (not reset), and whether a bind or StartTLS time-out while a pooled connection is being made would be reported as "unconfirmed" for a write that was never sent; whether healthy patterns can use up the 10 s budget on scans far above the default limit; how promptly the phases of an analysis after the scan reach a check of the time limit.
- The controller's audited failure of an integrity check that could not finish: no test.

**Findings requiring further validation.** None new. The items above are the open validations.

### 10.13 Batch P2-E (2026-12-23)

**Scope.** R2-2.5, R2-2.6, R2-2.7 and R2-3.5 of the second-pass plan: 14 findings (P2-CLU-01, P2-CLU-02; P2-GRP-02, P2-GRP-04, P2-GRP-10; P2-FEC-07, P2-FEP-04; P2-FEP-01, P2-FEP-02, P2-FEP-05, P2-FEP-06, P2-FEC-01, P2-FEC-04, P2-FEC-05). Code commits `7cdfada`, `6dfe9d8` and `3d871d8`.

**Files changed (production).** Backend: `webhooks/Deliveries`, `webhooks/JdbcDeliveries`, `webhooks/FileDeliveries`, `webhooks/WebhookService`, `web/AdminWebhooksController`, `integration/IntegrationProperties`, `db/migration/V18__webhook_hold.sql`, `application.yml`; `groups/GovernanceClient`, `groups/GroupService`; `audit/AuditSearch`, `web/AdminAuditController`; `web/AdminPermissionsController`. Web and shared: `web/src/api/client.ts`, `web/src/api/hooks.ts`, `pages/admin/AuditPage`, `pages/admin/AnalysisEditorPage`, `AnalysisListPage`, `AnalysisResultsPage`, `pages/metrics/DashboardEditorPage`, `pages/admin/PermissionsPage`, `pages/admin/FormEditorPage`, `pages/admin/DefinitionEditorPage`, `lib/jobWatch.ts`, `components/DirectorySearchConfig`, `DirectorySearchSelect`, `FieldInput`, `components/metrics/WidgetEditor`, `components/metrics/widgets.ts`, `components/analysis/CompareResults`, `QualityResults`; `shared/src/validation.ts`, `shared/src/schema.ts`, `shared/src/types.ts`. Deployment: the environment template and the Helm chart (`integrations.webhooks.maxAge`). README: the Webhooks, governance, Audit, Jobs and licensing sections and an upgrade-notes section.

**Tests added.** New files: `backend/src/test/java/com/winllc/dsp/web/AuditSearchScopeTest.java`, `web/src/api/__tests__/request-cancel.test.tsx`, `web/src/components/__tests__/editor-per-item.test.tsx`, `form-editor.test.tsx`, `widget-editor.test.tsx`. New cases in `SharedStoreTest`, `WebhookThroughputTest`, `WebhooksTest`, `WebhookLimitsTest`, `GovernanceClientTest`, `GovernedRequestsTest`, `AuditSearchTest`, `AuditLogTest`, `LicenseModesTest`, `audit.test.tsx`, `permissions.test.tsx`, and eight patterns in the shared validation fixture. The test helpers `WebhookRuns` and `ForwardingDeliveries` were extended.

**Tests and tools executed.** Full backend suite with a local PostgreSQL 16 (1085 tests, 0 failures, 1 skipped as before); web typecheck, 312 tests, production build; `helm lint` and a template render; the new tests with each fix switched off in place (results in `TESTING_AND_BENCHMARK_PLAN.md` §7.12); measurement M-5 on a scratch database; an independent read of the batch's diff by two reviewers, one for the backend and one for the web code, whose findings are in the implementation log.

**Not reviewed or verified, and why.**
- A receiver that is down for days with a backlog of production size on real storage: measured with 200,000 waiting rows on a local database with `fsync` off. The V18 index build was timed on 2,020,000 rows locally (1.2 s from disk); a production database's storage and load were not available.
- Two real browser tabs for the question one tab asks the others before it cancels a job: the tests use an in-memory channel between two ends in one test DOM.
- A rolling upgrade with both releases sending webhooks from one database: not run; the behaviour described in the implementation log is from reading both versions of the claim.
- A real governance console (its time to first byte, a stall mid-answer behind a proxy): the tests use a local socket that stalls.
- The audit search's replacement with several replicas behind a load balancer: it works per replica, so a newer search that lands on another replica does not end the older one, which then runs to its own limit as before.
- A dropped browser connection as such: the servlet container does not report it to a running request, so nothing was built on it.
- Browsers other than the test DOM for the editor, permissions and chart-editor fixes; no browser run was made for this batch.
- Whether licenses without `form-builder` are issued in practice (as noted in the finding): the server tests build one.

**Findings requiring further validation.** None new. The items above are the open validations.

### 10.14 Batch P2-F (2026-12-23)

**Scope.** R2-3.6, R2-3.7, R2-4.1, R2-4.2 and R2-4.4 of the second-pass plan: 25 findings (P2-INF-02, P2-INF-03, P2-INF-04, P2-INF-07, P2-INF-08, P2-INF-14, P2-INF-15, P2-INF-17; P2-TEST-01, P2-TEST-02, P2-TEST-03, P2-TEST-04, P2-TEST-06, P2-TEST-13; P2-INF-05, P2-INF-06, P2-INF-18, P2-INF-19; P2-BUILD-01; P2-INF-09 to P2-INF-13, P2-INF-16), and one finding added while verifying (P2-INF-21). Code commit `bf5dcdc`, follow-up `1925291` after the independent review.

**Files changed (production and delivery).** Workflows: `.github/workflows/ci.yml`, `dependencies.yml`, new `test-order.yml`. Scripts: `scripts/package.sh`, new `scripts/release-images.sh`, `scripts/test-native-install.sh`, `scripts/test-package-backup.sh`. Compose files in the repository and `deploy/package/docker/` (`docker-compose.yml`, new `docker-compose.logging.yml` and `docker-compose.logging.podman.yml`, `engine.sh`, `portal.sh`, `upgrade.sh`, `env.template`, `README.md`). Native package: `deploy/package/native/install.sh`, `README.md`, the unit. Helm chart: `templates/_helpers.tpl`, `api-deployment.yaml`, `web-deployment.yaml`, `pdb.yaml`, `NOTES.txt`, `values.yaml`, `values.schema.json`, `ci/ha-values.yaml`, new `ci/failover-list-values.yaml`. Web tier: both nginx templates. Images: `backend/Dockerfile`, `deploy/openldap/Dockerfile`. Build: `backend/pom.xml`, `backend/.mvn/` (wrapper checksum, `maven.config`, the repository filter), `web/package.json`, `package-lock.json`. Backend source: `web/InfoController`, `groups/GovernanceClient` (a constructor for tests). `README.md` (upgrade notes, Releases, supply chain).

**Tests added.** Backend: new `BuildVersionTest`, `UpgradedDatabaseTest`, `SharedDatabaseConditionTest`; changed `ApiTestSupport`, `SharedDatabaseTest` (the condition), `GovernanceClientTest`, `AuditPruneConcurrencyTest`, `AuditGroupCommitTest`. Delivery: `scripts/test-native-install.sh` (49 checks) and `scripts/test-package-backup.sh` (34 checks), both run by CI's bundle job; new CI steps for the availability defaults, the PostgreSQL test count, the misspelt chart setting, the restart annotations, the collector in the image, compression and the temporary-file limit in the web image, the merged compose configuration of the package for both engines, the release tagging rehearsal on pull requests, and the new `demo-directory` job.

**Tests and tools executed here.**

| What | Result |
|---|---|
| Full backend suite, fixed order, PostgreSQL tests required (local PostgreSQL 16) | 1096 tests, 0 failures, 1 skipped as before; 163 PostgreSQL tests in 19 classes |
| The same suite in three random class orders (seeds 101, 2027, 77777) | 1096 tests, 0 failures, 1 skipped, each |
| Web: typecheck, tests, production build | Pass; 312 tests; bundle 755,089 bytes (before: 755,055) |
| `npm audit`; `npm audit --omit=dev --audit-level=high` | 2 development-only advisories (before: 3); 0 |
| `jsdom` 31 on a copy of the lock file | 4 of 312 web tests fail; not taken |
| `helm lint --strict` and `helm template`, defaults and the 12 CI value files | Pass |
| The two new chart checks, and each with its fix switched off | Pass; fail without the fix |
| Schema coverage: documented keys and value paths read by the templates | 181 and 281, all in the schema |
| `scripts/test-native-install.sh` as root, real nginx 1.24.0, stand-in `systemctl` | 49 passed on the new package; 17 passed and 32 failed on the previous installer |
| `scripts/test-package-backup.sh`, stand-in engine | 34 passed on the new scripts; 15 passed and 19 failed on the previous ones |
| The native site through a local nginx | 16 KB cookie: 400 before, 200 now; 6 MB upload with `MAX_BODY_SIZE=20m`: 413 before, passed on now |
| `scripts/release-images.sh` against a registry stand-in on this machine | All cases as designed (free; same build again; another build refused; replacement allowed only for the named version; no minor tag for a pre-release; digest mismatch; registry not answering) |
| The release job's settings check and already-released check, with a stand-in `aws` | Pass for the repository's present settings (no GPG key, long-lived keys) and for each refusal |
| Maven wrapper with the right and a wrong checksum | Installs; refuses |
| Repository filter: Maven's log, and a build with one group taken out of the filter | Rule loaded; build refused with "NOT allowed from shibboleth-releases" |
| Build-info with the previous POM: Maven 3.10.0 and 3.9.11 | `1980-02-01T00:00:00Z`; the time of the run (P2-INF-21) |
| Collector comparison under a 1,536 MiB memory cgroup (four configurations, 180 s of load each) | PERFORMANCE_REPORT M-6 |
| nginx compression and temporary files, previous and new template | TESTING_AND_BENCHMARK_PLAN §7.13 |
| `shellcheck`, `bash -n`, `docker compose config` (with each rotation overlay), YAML parse of the workflows | Clean |
| After the review follow-up (`1925291`): `scripts/test-native-install.sh` (14 scenarios) | 70 passed; with the installer of `bf5dcdc` 55 passed and 15 failed (the new cases) |
| After the follow-up: `scripts/test-package-backup.sh` (16 cases) | 54 passed; with the scripts of `bf5dcdc` 41 passed and 13 failed |
| After the follow-up: the pull request rehearsal's sequence of `scripts/release-images.sh`, real `buildx imagetools` 0.39.0 against a local registry stand-in | Passes, no annotation printed; the script of `bf5dcdc` fails at the `latest` tag. With a warning written to the client's error output next to a good answer: the old script stops with "Unexpected answer", the new one goes on |
| After the follow-up: the chart as a dependency of a parent chart (condition on, off) | Renders 10 objects, 0 objects; with the schema of `bf5dcdc`: *Additional property enabled is not allowed* |
| After the follow-up: the Maven wrapper with no `unzip` on the path | Stops before any download and says `unzip` is needed |
| The builder image's configuration, read from Red Hat's registry for the pinned digest | `MAVEN_VERSION=3.9` |
| A reload of nginx 1.24 after `listen 18099` became `listen 127.0.0.1:18099` | `nginx -t` passes, the reload reports success, the log says the new address could not be bound, and the old one keeps serving |

**Not run, and why.** This is the largest list of any batch; none of it could be run on this machine.
- **The release job** (`release` in `ci.yml`): it runs only on a version tag, in an environment with an approval, with the registry and the bucket. Its shell steps were run with stand-ins; its GitHub mechanics (job outputs, permissions, the environment, artifact names) were read, not run. **The first real release after this change is its first run.**
- **Everything that needs a container engine** (none here): both image builds, including `COPY .mvn` and the build argument for the version; the demo directory image and its job; the log options and stop times on Docker and Podman; the collector check in the image; compression and the temporary-file limit in the web image; the release rehearsal against a registry on the runner; `portal.sh` and `upgrade.sh` with the image's own `tar`; the Podman backup step.
- **A Kubernetes cluster:** the spread, the budgets and the probes are rendered, not scheduled; the generated secrets on an upgrade (where the chart looks the stored value up) were read, not run.
- **systemd:** the native installer was tested with a stand-in `systemctl`; the unit's new JVM options were not started under systemd.
- **The new workflows on GitHub:** `test-order.yml` and the weekly `web-development` job have not run; the native-installer step uses `sudo`, nginx and Java on a runner, which was not tried.
- **A real engine's log driver other than the two file drivers** (journald, a remote one): the scripts leave it alone by reading the engine's answer, which a stand-in gave here.

**Findings requiring further validation.**
- R2-4.1: a dry run on a pre-release tag, by someone who may push one (the plan's acceptance, not met here).
- P2-INF-21: the build time inside a released image. The builder image's Maven is a 3.9 release, with which the time was real here, so a 1980 date in a release is unlikely; reading one image settles it.
- The follow-up's two release changes (`latest` on a release; the version label) have not run on GitHub: the first pull request run shows the label check and the rehearsal, a pre-release tag does not move `latest`, and only a real release shows the tag move.
- P2-INF-04: the collector decision rests on one synthetic load (20,000 people, list, export and audit export) on 4 vCPUs; an installation with a larger limit or another load may want another heap share, which the settings allow.
- P2-INF-17: the 8 MB limit trades disk for API threads on large downloads to slow clients; how many such downloads an installation sees was not measured.
- P2-TEST-13: gaps 2 to 6 are open (moved to R2-5.4).

**Side effects on this machine.** A system user and directories created by the installer test were removed by the test; a license state directory that existed before was given back its owner and mode. Local nginx processes, demo servers, a registry stand-in and temporary worktrees were stopped and removed. The throwaway PostgreSQL cluster is still in use for the next batch. One run of a CI chart step without its temporary-directory variable left a directory `/parent-chart` (a copy of the chart) in the session's container; a safety check refused its removal, and it goes with the container.

### 10.15 Batch P2-G (2026-12-23)

**Scope.** R2-4.3 and R2-5.1 of the second-pass plan: architecture risks A-2 and A-3, and eight findings (P2-SEC-04, P2-SEC-05, P2-SEC-06, P2-SEC-07, P2-ENT-06, P2-ENT-09, P2-GRP-11, P2-GRP-12). Code commit `b79a20a`, follow-up `67678ed` after the independent review.

**Files changed (production and delivery).** Backend: new `config/RequestClient.java` and `ldap/Filters.java`; `config/ApiPaths.java`, `config/SecurityConfig.java`, `service/SignInLimiter.java`, `service/AuthService.java`, `service/EntryService.java`, `service/DataSources.java`, `integration/ApiTokenFilter.java`, `integration/ApiRateLimiter.java`, `sso/SsoSecurity.java`, `sso/SsoRequests.java`, `web/AuthController.java`, `web/TransferController.java`, `web/ApiErrorHandler.java`, `web/AdminDefinitionsController.java`, `web/AdminDirectoryController.java`, `audit/AuditLog.java`, `audit/AccessDenials.java`, `schema/FormLinter.java`, `transfer/Csv.java`, `groups/AccessRequests.java`, `groups/GroupService.java`, `x509/RevocationFetcher.java`, `x509/RevocationChecker.java`, `ldap/EmbeddedDirectory.java` (the embedded test directory's hook now sees binds). Web tier: `web/nginx/templates/default.conf.template`, `web/nginx/templates-mtls/default.conf.template`, `web/nginx/entrypoint.sh`. Packages: `scripts/package.sh`, `deploy/package/native/install.sh`. CI: `.github/workflows/ci.yml` (one step, one lint target). `README.md`. Follow-up: `integration/ApiRateLimiter.java`, `integration/ApiTokenFilter.java`, `ldap/LdapDirectory.java`, `ldap/Filters.java`, `transfer/Csv.java`, `transfer/EntryTransfer.java`, `groups/AccessRequests.java`, `config/RequestClient.java`, `config/StoredPatternNotices.java`, `x509/RevocationFetcher.java`, `scripts/test-nginx-client-network.sh`, `README.md`.

**Tests added.** New classes: `config/RequestRulesTest` (3), `service/SignInLimiterTest` (5), `integration/ApiRateLimiterTest` (3), `SignInDirectoryErrorsTest` (2), `web/ApiErrorHandlerTest` (2), `x509/RevocationFailureMemoTest` (2), `transfer/CsvGuardTest` (4). New tests in `IntegrationApiTest` (1), `x509/RevocationFetcherTest` (3), `DirectoryOptionsTest` (1), `GovernedRequestsTest` (1), `SharedAccessRequestsTest` (2); `service/LoginThrottleTest` extended (bracketed IPv6). New script `scripts/test-nginx-client-network.sh`. With the follow-up: new `ldap/BindFaultTest` (2), `groups/AccessRequestRetentionTest` (4), `config/RequestClientTest` (2); more tests in `integration/ApiRateLimiterTest` (now 5), `SignInDirectoryErrorsTest` (+1), `transfer/CsvGuardTest` (+1), `TransferTest` (+1), `SharedAccessRequestsTest` (+1), `config/StoredPatternNoticesTest` (+1), `x509/RevocationFetcherTest` (+1); `DirectoryOptionsTest` and `IntegrationApiTest` extended.

**Tests and tools executed here.** The full backend suite with the PostgreSQL tests required (1,126 tests at the code commit and 1,173 after the follow-up (the second number includes the tests of Batch P2-H, committed in between); 0 failures, 1 skipped). Each new test against the code without its fix. `scripts/test-nginx-client-network.sh` with nginx 1.24 (both templates; with a rule removed; on the previous templates). The entrypoint's rendering with `nginx -t` (four settings). `scripts/package.sh` for both package kinds, `scripts/test-native-install.sh` (70 checks), `scripts/test-package-backup.sh` (54 checks). `shellcheck`. An independent review of the code commit (REMEDIATION_PLAN, implementation log), and after its fixes the full suite again, the nginx script (passes; fails with one of the entrypoint's zones reverted) and LibreOffice Calc 24.2 headless on three small CSV files.

**Not run, and why.**

| What | Why | Where it would be verified |
|---|---|---|
| The web image with the new map; CI's new step | No container engine here; branch pushes do not run CI | CI's bundle and image jobs on a pull request |
| Result codes of a refused bind on Active Directory and OpenLDAP (locked, inactivated, must-change) | No such directory here; the embedded test directory was made to answer with result 53 | A sign-in with such an account on a test directory: the answer is 401 and the `auth.login` event carries the directory's answer |
| The exported CSV in Excel with `;` as list separator | Excel is not available here. LibreOffice Calc 24.2 was used after the review: the unguarded `x;=1+1;y` is computed, the exported (guarded) form is text | Open an export containing `x;=1+1;` in Excel: no cell is evaluated |
| The request history at its real limits | The tests lower the limits to 30, 3 and 8 | Not needed unless the limits are changed |
| A revocation responder behind a real HTTP proxy | None here; the tests use local sockets | A sign-in with a certificate whose responder is reached through the configured proxy |

**Findings requiring further validation, updated.** P2-ENT-09 was listed as depending on configuration: the save is now refused whatever the directory does, so nothing remains to validate except stored definitions that already have such a filter (they keep working until saved).

### 10.16 Batch P2-H (2026-12-23)

**Scope.** R2-5.2 of the second-pass plan: 22 findings (P2-ENT-07, P2-ENT-10 to P2-ENT-14, P2-GRP-07 to P2-GRP-09, P2-GRP-13 to P2-GRP-17, P2-CLU-04 to P2-CLU-06, P2-CLU-08, P2-CLU-09, P2-JOB-10, P2-JOB-11, P2-AUD-12). Code commit `0b7c0e0`.

**Files changed (production).** `groups/GroupService.java`, `groups/AccessRequests.java`, `groups/GovernanceClient.java`, `groups/GovernanceProperties.java`, `transfer/EntryTransfer.java`, `service/EntryService.java`, `model/DirectoryEntry.java`, `expiry/EntryExpiryService.java`, `ldap/LdapDirectory.java`, `cluster/ClusterLeader.java`, `cluster/SharedDatabase.java`, `cluster/SharedDocuments.java`, `util/DurableFiles.java`, `jobs/Job.java`, `jobs/JobService.java`, `analysis/AnalysisFindings.java`, `audit/AccessDenials.java`, `audit/AuditLog.java`, `audit/FileAuditStore.java`, `web/LicenseController.java`, `webhooks/AdminWebhooksController.java`, the header of the vendored `com/enssolutions/license/FileLicenseStore.java`, `application.yml` (one setting), `README.md`.

**Tests added.** New class `cluster/SharedDocumentsTest` (1). New tests in `GovernedRequestsTest` (5), `TransferTest` (4), `SharedAccessRequestsTest` (2), `MembershipEndDatesTest` (2), `cluster/DatabaseTimeoutsTest` (2), `EntryChangesTest` (1), `EntryExpiryTest` (1), `LicenseModesTest` (1), `WebhooksTest` (1), `audit/AccessDenialsTest` (1), `groups/GovernancePropertiesTest` (1), `ldap/FindByDnTest` (1), `ldap/SortedPageTest` (1); `AnalysisTest`, `SharedStoreTest` and `audit/AuditGroupCommitTest` extended.

**Tests and tools executed here.** The full backend suite with the PostgreSQL tests required (1,157 tests, 0 failures, 1 skipped). The new tests against the commit before the batch in a separate working copy, and three with the fix switched off in place.

**Not run, and why.**

| What | Why | Where it would be verified |
|---|---|---|
| Ranged attributes, `;binary` names, the result code of a sort that cannot be served, attribute aliases in DNs | No Active Directory or OpenLDAP here; the embedded test directory is made to answer that way | A test directory of each kind: the regression tests' steps by hand |
| The leader's check behind a pooler | No pooler here; the test takes the lock away on the database side | PgBouncer in transaction mode in front of a test database: the log shows the step-down with its reason |
| Governed requests against the real console | None here; a stand-in answers | A test console: a submission that times out, then the same request sent again |
| A directory sync that fails | The file systems here do not fail it | Not planned |
| The tests of P2-GRP-09, P2-GRP-13, P2-GRP-14 and P2-CLU-08 against the earlier code | They need hooks this batch adds to the stand-ins | Not possible; the earlier behaviour is described in each finding |

**Findings requiring further validation, updated.** P2-ENT-11 to P2-ENT-14 and P2-CLU-04 are fixed against stand-ins and stay on the list for a real directory and a real pooler.

### 10.17 Batch P2-I (2026-12-23)

**Scope.** R2-5.3 of the second-pass plan: 22 frontend findings (P2-FEC-08 to P2-FEC-17, P2-FEP-07 to P2-FEP-18). Code commits `aa145b8` to `84553d8` (21, one per finding; none for P2-FEC-17).

**How it was done.** A separate agent wrote the fixes and their tests in a working copy of its own. The lead read the whole production diff (39 files), merged the commits, and ran the checks below on the merged branch.

**Files changed (production).** `shared/src/validation.ts`; in `web/src`: `App.tsx`, `api/client.ts`, `api/hooks.ts`, `lib/auth.tsx`, `lib/csv.ts`, `lib/license.tsx`; components `UnsavedGuard.tsx` (new), `PageFrame.tsx`, `ui.tsx`, `DirectorySearchSelect.tsx`, `DnBrowser.tsx`, `EntryDetails.tsx`, `EntryForm.tsx`, `FieldInput.tsx`, `MembersCard.tsx`, `groups/GroupParts.tsx`, `analysis/useAnalysisRun.ts`, `charts/LineChart.tsx`, `metrics/widgets.ts`; pages `DirectoryPage`, `EntryPage`, `GroupPage`, `GroupsPage`, `HomePage`, `MyProfilePage`, `admin/AnalysisEditorPage`, `admin/AnalysisResultsPage`, `admin/AuditPage`, `admin/DefinitionEditorPage`, `admin/FormEditorPage`, `admin/IntegrationsPage`, `admin/LicensePage`, `admin/PermissionsPage`, `admin/SchemaPage`, `metrics/DashboardEditorPage`, `metrics/DashboardPage`, `metrics/ExplorerPage`, `metrics/OverviewPage`.

**Tests added.** Nine new test files (`api/__tests__/analysis-save.test.tsx`; `components/__tests__/double-submit`, `explorer-url`, `failed-requests`, `line-chart`, `metrics-overview`, `option-labels`, `shell-errors`, `unsaved-guard`), new tests in 19 existing ones, and new lines in the shared fixture `shared/fixtures/validation-parity.json`, which the backend's `ValidationParityTest` reads too. 101 tests more than before (312 → 413).

**Tests and tools executed here.** Web typecheck; the web suite twice (413 tests, 44 files); the production build, also of the commit before the batch for the size comparison; the accessibility suite (66 of 66) against the demo API; `ValidationParityTest`; seven fixes switched off in place and restored, with their tests; a browser script of ten checks (Chromium through Playwright, with injected failures); script coverage of the sign-in page; `Dates.parse` called directly for the rare dates of P2-FEC-15.

**Not run, and why.**

| What | Why | Where it would be verified |
|---|---|---|
| The full backend suite | No backend code changed; only the shared fixture, whose backend test was run | Stage 9 runs it |
| Browsers other than Chromium; phones | Only Chromium is installed here | Manual, or a Playwright matrix in CI |
| The browser's own question on close or reload | A headless browser shows no such dialog; the unit test checks that the page asks for it | Manual, in any desktop browser |
| A burst of 401 answers with certificate sign-in | No client certificate set-up here | A deployment with mutual TLS |
| The permissions matrix with thousands of grants, timed | Not set up; the change removes a search of all grants per cell | A browser profile on a large installation |
| Each new test without its fix, beyond the seven sampled | Sampled by the lead; the implementing agent reports the rest | TESTING_AND_BENCHMARK_PLAN §7.16 names the seven |

**Open after this batch.** P2-FEP-17 part (b): a conflict check when two administrators save the same form, definition, dashboard or analysis (server work). The six small observations listed in the batch's log.

### 10.18 Batch P2-J (2026-12-23)

**Scope.** R2-5.4 and R2-5.5 of the second-pass plan, the last two: eight test-suite findings (P2-TEST-05, -07, -08, -09, -10, -11, -12, -14), gaps 2 to 6 of P2-TEST-13, and the 18 informational deployment notes of P2-INF-20. Code commits `003bd83`, `508773f`, `0219667`, `fea628e`, `94cadae`, `f86ead6`. Two findings were made on the way and fixed: P2-GRP-18 and P2-FEP-19 (BUG_REPORT).

**How it was done.** The lead wrote the backend tests, the deployment changes and the style fixes. The accessibility suite (P2-TEST-12) was rewritten by a separate agent in a working copy of its own; the lead read its diff, took its commit as it was, ran the suite, and then fixed the ten sideways-scrolling checks the agent had listed as known instead of leaving the list in the suite. The agent first started from an old revision of `main`; it moved its work onto this branch without conflicts and ran everything again before handing it over.

**Files changed (production).** `cluster/Cluster.java` (`runExclusively`), `groups/MembershipExpiries.java`, `groups/GroupService.java` (the per-record lock, P2-GRP-18); `audit/AuditEmitter.java`, `audit/AuditLog.java` (the output thread ends at shutdown); `webhooks/WebhookService.java` (`useConfigured`, for tests); `jobs/JobMirror.java` (four statements as named constants, text unchanged). Web: `styles/app.css`, `components/analysis/CompareResults.tsx`, `components/analysis/QualityResults.tsx`, `pages/admin/LdapDirectoriesPage.tsx`. Deployment: both nginx templates, `web/Dockerfile`, `.github/workflows/ci.yml`, the chart's `NOTES.txt`, `values.yaml` and README, `deploy/package/docker` (`env.template`, `install.sh`, README), `deploy/openldap/entrypoint.sh`, `.trivyignore` (comment only), `README.md`, the two documents under `docs/accessibility`.

**Tests added.** Backend, 35 more tests than before the batch (1,173 → 1,208): `WebhookConfiguredSendingTest` (2), `SharedDatabaseOutageTest` (1), `EndpointInventoryTest` (6), `jobs/JobMirrorPlansTest` (2, replacing one in `SharedStoreTest`), `groups/GovernanceContractTest` (12, with ten exchange files), `service/MailerTest` (8), and single tests in `ConcurrentEditsTest`, `SharedGroupAccessTest` (2), `AuditGroupCommitTest` and `EntryExpiryTest`. Test support: `TestDirs`, `RecordingMailSender`, `GovernanceContract`, `junit-platform.properties`. Accessibility suite: 33 → 47 tests a run, and a third run at 320 px. Scripts: `scripts/test-nginx-refusals.sh`, also a step of CI's bundle job.

**Tests and tools executed here.** The backend suite with the PostgreSQL tests required: once before the batch, once after each part, and twenty times in a row at the end. Web typecheck, unit tests and build. The accessibility suite in its three runs, twice, and its 320 px run against the old stylesheet. The two nginx scripts against a real nginx. The native package and its installer test. `helm lint --strict` and `helm template` for every example values file. shellcheck. Nine changes made against the new tests and restored (TESTING_AND_BENCHMARK_PLAN §7.17). A probe of all 144 endpoints as an anonymous caller and as a user without administration. Screenshots of four pages at 320 px, and of the profile card at four widths.

**Checked and found sound.** A subject with line breaks does not add a mail header, and an address with control characters is refused before anything is sent (asked because `Mailer` takes a subject built from directory data). No endpoint outside the public list answered an anonymous caller, and none of the 65 administrator endpoints answered a user without administration.

**Not run, and why.**

| What | Why | Where it would be verified |
|---|---|---|
| CI: the workflow with its changed steps (concurrency, `pipefail` in the chart step, the new nginx step in the bundle job, the accessibility job with its third run) | A branch push starts no workflow; nothing was dispatched by hand | The first pull request from this branch |
| "20 runs in a row on CI" | As above | Repeated runs of the workflow |
| The web image built without the base image's sample pages | No container engine | CI's image job; then `curl` for `/poweredby.png` |
| The PostgreSQL container with `fsync=off` and `max_connections=300` | No container engine; the tests ran against a local server | CI's `api-test` job |
| The governance contract against a real console | No console here; the exchange files are written by hand from the client | Replace the files with captured exchanges (the README beside them says how) |
| Mail through a real server | The tests stop at the sender | A deployment with `SMTP_HOST` |
| A database restart or failover under load | Sessions were ended, the server kept running | A PostgreSQL service with a standby |
| A run of the membership-expiry job longer than its 30-minute lock | The test releases two runs together instead | A directory slow enough, or a lock time shortened for the purpose |
| The narrow layouts in other browsers, on phones, with text zoom | Only Chromium is installed | Manual |
| CI's fonts for the width checks | The suite ran with this machine's fonts, and the implementing agent repeated it with two other sets | The accessibility job |

**Open after this batch.** Nothing of the plan. Carried forward as known limits: the image tag of the test database is not pinned (P2-TEST-05); the suite runs in one JVM (P2-TEST-14); the four accepted notes of P2-INF-20; the pages and states the accessibility suite does not visit (P2-TEST-12); and what the earlier batches left open (§10.14 to §10.17).

### 10.19 Final verification (Stage 9, 2026-12-23)

**Scope.** The final code `f86ead6` (documents only after it): rebuild, every check that runs on this machine, a comparison of speed against the first audit's code and the released code, the Critical and High reproductions, and the list of what remains. Results: TESTING_AND_BENCHMARK_PLAN §7.18, PERFORMANCE_REPORT M-8; remaining risks: REMEDIATION_PLAN, "Final verification and remaining risks".

**Tools executed.**

| Tool | What for | Result |
|---|---|---|
| Maven (offline), JDK 21 | Jar from a clean target; the backend suite 20 times in a row against a local PostgreSQL 16 | Built; 1,208 tests, 0 failures each time |
| npm, TypeScript, Vite, vitest | Typecheck, build, the web suite 20 times in a row | Pass; 413 tests each time |
| Playwright with axe, Chromium | Accessibility suite | 141 of 141 |
| nginx 1.24, curl | The two nginx check scripts | Pass |
| Helm 3, shellcheck | Chart lint and render with 13 sets of values; CI's two shellcheck commands | Pass, clean |
| `npm audit` | Advisories | 0 in what ships; 2 in development packages |
| Three demo servers built from `5792c26`, `2d1cf59` and `f86ead6`, Python load scripts, `jstat`, `jstack` | Entry list, audit search, common requests, start-up, memory; four reproductions | PERFORMANCE_REPORT M-8, TESTING_AND_BENCHMARK_PLAN §7.18 |

**Outcome of the second pass's findings.** 143 findings (140 from the review, 3 made during remediation): 129 fixed, 9 fixed in part, 3 left as they are by decision, 1 with nothing to change, 1 (P2-INF-20) acted on note by note. Counted from the remediation line of every finding in these reports.

**Not run, and where it would be.**

| What | Why not here | Where |
|---|---|---|
| The CI workflow as changed by Batches P2-F, P2-G and P2-J, with its container, package and chart steps | A branch push starts no workflow; no container engine | A pull request's CI run |
| The release job (publish by digest after approval, the already-released check, signing, the bundle upload) | No tag may be pushed from here; the settings are the repository's | A pre-release tag, after the pull request's run |
| Image builds and the image scan | No container engine | CI |
| The chart on a cluster; the systemd units of the native package | No cluster, no systemd | A test cluster; a test host |
| Entry list, sign-in, writes and paging against Active Directory and OpenLDAP | Only the embedded directory | A test directory of each kind |
| Several replicas under load, a database failover, a pooler in transaction mode | One machine, one local database | A staging environment |
| Governance console, mail server, identity provider, Splunk and syslog collectors, a SIEM reading the changed events | None available | Each integration's test system |
| Browsers other than Chromium, phones, text zoom, Interaction to Next Paint | Only Chromium | Manual, or a browser matrix in CI |
| JFR, async-profiler, a load tool such as k6 or Gatling, Lighthouse | The first pass's JFR and browser measurements stand; the load here came from small scripts, described in TESTING_AND_BENCHMARK_PLAN §7.18 | TESTING_AND_BENCHMARK_PLAN §3 and §4 |

**Left on the audit machine.** Everything the audit started was stopped and removed (test servers, the local database and its data, worktrees, the tests' temporary files), except one small directory in the machine's root (`/parent-chart`, a copy of the chart left by a chart step of Batch P2-F), which the environment does not allow to be removed (REMEDIATION_PLAN, Batch P2-F). Nothing of it is in the repository.

### 10.20 First CI run of the pull request (2026-12-23)

Run on commit `a65d81f` (pull request #84). Recorded here because Stage 9 could not run CI.

| Workflow and job | Result | Steps run for the first time |
|---|---|---|
| CI, `api-test` | Passed | The suite with the PostgreSQL tests required ("Check that the PostgreSQL tests ran") |
| CI, `web-test` | Passed | Audit of the runtime dependencies, typecheck, tests |
| CI, `accessibility` | Passed | The third, 320-pixel project |
| CI, `demo-directory` | Passed | The image and its data check |
| CI, `bundle` | Passed | Compose files validated with Docker and Podman; log bounds and stop times; backup, restore and upgrade order; the native installer's way back; the web tier's IPv6 limits and its refusals in the API's format |
| CI, `helm` | Passed | Lint, the rendered manifests checked with kubeconform, and nine checks of what the chart's values produce or refuse |
| CI, `image` | **Failed at the scan** | Passed before it: both builds, the version label, the heap check, the start through the web tier, the deployment package with Podman. Skipped after it: the release-tagging rehearsal, the chart package, the release bundle |
| CI, `release` | Skipped | Runs for a version tag only |
| Dependencies, `api-libraries` | **Failed** | The same two advisories as the image scan (P2-BUILD-02) |
| CodeQL | Analysis passed; the check on new alerts **failed** | Five alerts on changed code (P2-SEC-08 and four others; REMEDIATION_PLAN) |

Tools run for the fixes: the backend suite (1,210 tests, with a new throwaway PostgreSQL 16 cluster on this machine), the web typecheck and tests, a timing probe of the old and new lookbehind test, Maven's dependency resolution for Spring Boot 4.1.4, and the two advisories' published descriptions. Not available here: Trivy and CodeQL themselves, so whether the scans pass on the fixes is shown by the pull request's next run, not by this machine.

**Second run, on `8789c85` (the fixes and their documents).** All jobs passed: `api-test`, `web-test`, `accessibility`, `demo-directory`, `bundle`, `helm`, `image`, `api-libraries` and both code analyses. The image scan reports nothing for either image, the library scan nothing for the jar, and the code-scanning check reads "No new alerts in code changed by this pull request". In the `image` job the three steps skipped in the first run ran for the first time and passed: the release-tagging rehearsal, the chart package and the release bundle (kept as a workflow artifact). Skipped, as on every pull request: the two publishing steps of the `image` job and the `release` job.

Still not run anywhere: the release job and the image job's publishing steps (a version tag, or a push, only), and everything Stage 9 lists under real systems (§10.19).
