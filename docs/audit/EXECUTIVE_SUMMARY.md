# Executive Summary

Audit date: 2026-12-12. Repository `winllc/directory-services-portal`, revision `5792c26`.

**Scope:**
- the whole repository: the Spring Boot backend (206 Java files, about 30.5k lines, plus a 12-file vendor license library), the React frontend (89 TS/TSX files), the shared TypeScript package, the Flyway migrations, the nginx, Docker, Helm and systemd deployment files, and CI.

**Method:**
- static review by component slice;
- runtime profiling and load measurements on a local demo server with synthetic data;
- browser checks;
- targeted reproductions of the most severe findings.

Coverage and limitations are in [AUDIT_COVERAGE.md](AUDIT_COVERAGE.md). No application source was modified during the audit. Batches A to S of the remediation plan were then approved and implemented: items 1.1–1.10 (all of Phase 1, including the fix for the Critical MET-01), all of Phase 2, all of Phase 3 (3.1–3.11, including all fifteen security-hardening findings and, in Batch K, rolling-upgrade safety), items 4.5–4.7 of Phase 4 in Batch L (a scan of the API's Java libraries on every pull request and weekly, a restart on out-of-memory, and the license clock guard for LIC-01), items 4.2 and 4.4 in Batch M (audit writes that share their syncs to disk and write stdout on a thread of their own, and the browser and the server judging form values alike), item 4.3 in Batch N (administration and metrics pages fetched on demand, and nginx compression and caching checked and set), and item 4.1 in Batch O (access requests as rows of a table with the shared database, and membership end dates found through an index in a file and written in one transaction in the database). Phase 4 is complete. Of Phase 5, item 5.2 was done in Batch P: fifteen correctness edge cases, among them a server language (Turkish) that broke grants and binary attributes, permissions saved under a form's short name that never applied, the per-user session limit exceeded by racing sign-ins, and sign-in timing that told which user names exist. Item 5.1 was done in Batch Q: twelve small efficiency fixes, among them indexes for the job queries every replica runs every 2 s, access checks that parse each group name once (62 ms to 0.75 ms for a user in 300 groups), a per-user job limit that holds across replicas, and failed schema reads no longer repeated by every request; one proposed change was measured slower and not made. Item 5.3 was done in Batch R: six interface fixes, among them search boxes that follow Back and links, errors no longer shown as "Group not found", a schema filter that answers faster with an Active Directory-sized schema (a keystroke's median 80–104 ms before, 32–72 ms after, with the CPU slowed 4×; the slowest keystroke varied too much to compare), and charts in the dashboard editor no longer all computed again when one is moved; the duplicate first-load requests reported by the audit were not found in the production build. Item 5.4 was done in Batch S: an imported entry's audit event names the request that imported it, an import with failed rows is a warning, a configuration change is no longer answered from the metrics cache, the analysis keeps the worst findings rather than the first ones scanned, webhook retries are spread out, an audit pull client is told when events it hadn't read were pruned, and the security limits the audit listed (among them that every configured directory's administrators administer the portal, and what owning an organizational unit allows) are documented in the README. The plan is complete. See the Implementation log in [REMEDIATION_PLAN.md](REMEDIATION_PLAN.md). The findings below describe the audited revision.

## 1. Overall health

The portal is a carefully engineered application with a strong defensive baseline:
- parameterized SQL and correctly escaped LDAP filters throughout;
- namespace confinement on every DN operation;
- a header-plus-SameSite CSRF scheme;
- a strict CSP, an allow-listed session deserializer, an address-pinned SSRF guard for webhooks, and a hash-chained audit log;
- 476 backend tests and 111 frontend tests that pass, plus no browser memory leaks over 150 navigations.

The main weaknesses are not classic injection bugs. They fall into four groups:

1. **Resource exhaustion reachable by low-privilege or anonymous users.** One regex pins the metrics pool forever. Anonymous requests fill the fail-closed audit disk. Sign-in is not rate-limited.
2. **Missing timeouts and budgets on dependencies.** The PostgreSQL socket, the syslog TLS handshake, the readiness pings and the governance HTTP calls have none.
3. **"Read everything, then page or filter in memory"** on the hottest read paths: the entry list, audit search, and group search.
4. **Global locks that wrap I/O**, which turn one slow dependency into an application-wide stall.

There are also a small number of real data-correctness defects (binary attributes, lost focus in dialogs, expiry runs, license clock).

**Rating.** The portal is production-capable for small and medium deployments behind a trusted network. It is **not** yet robust against a hostile authenticated user, or against anonymous traffic on an internet-facing deployment. It also does not scale well past about 1,000 entries per list view or a large audit history. The Phase 1 fixes are mostly small and low-risk.

**Totals:**
- 176 finding identifiers across the reports. Some are aliases kept for traceability: where reviewers found the same root cause, the findings were consolidated under one entry.
- 1 Critical.
- 25 High: 5 correctness (BUG_REPORT), 4 security (SECURITY_REPORT), and 16 performance, memory or scalability (PERFORMANCE_REPORT §3).
- About 70 Medium.
- The rest are Low or Informational.

## 2. Most significant findings

| ID | Finding | Severity | Confidence | Report |
|---|---|---|---|---|
| MET-01 | Any authenticated reader can pin all four metrics threads at 100% CPU **forever** with one 34-character regex. A zero-width nested repetition bypasses the `SafeRegex` time limit, and cancel does nothing. | **Critical** | Confirmed at runtime | SECURITY |
| AUD-04 | Anonymous requests to distinct paths each write one fsync'd audit event: 500 requests gave 500 lines (380 kB) in 1.2 s. When the disk is full, the fail-closed audit refuses **every** sign-in and change. | High | Confirmed at runtime | SECURITY |
| ENT-01 | Binary attributes (`jpegPhoto`, `userCertificate`) are written to LDAP as the base64 text instead of the bytes. This silently corrupts data. It applies only when a form exposes a binary field. | High | Confirmed at runtime | BUG |
| FE-01 | Modal dialogs move focus to the first field on every parent re-render, so typed text lands in the wrong field. Example: the "Add member" DN is truncated and "Remove" receives the first letter. | High | Confirmed (component test) | BUG |
| SEC-01 | No request-rate limit on sign-in endpoints. Each attempt writes a throttle entry and an audit event, and lockout is per (address, username). | High | High (partly reproduced) | SECURITY |
| SEC-02 | The readiness probe pings directories one by one with a 10 s timeout, against a 5 s probe timeout. One unreachable secondary directory makes **every** replica unready, which is a full outage. | High | High confidence | SECURITY |
| ENT-02 | A user with WRITE on a definition that contains their own entry can change their self-service match attribute and take over another person's entry in a different definition. Depends on configuration. | High | High confidence | SECURITY |
| ENT-08 | The entry list reads up to 1000 entries to show 25. Matches past 1000 are unreachable, and sorting covers an arbitrary subset. Throughput stops at about 25–28 req/s from 8 to 32 users. | High | Confirmed (measured) | BUG / PERF |
| ENT-04 | The entry-expiry run ignores truncated searches, and one failure aborts it, so sponsors are not notified. | High | Confirmed (code) | BUG |
| LIC-01 | One forward clock jump on any replica permanently moves license evaluation forward (EXPIRED or READ_ONLY). | High | High confidence | BUG |
| JOB-07 | One Spring scheduler thread runs 11 scheduled tasks, including the 2 s job heartbeat that other replicas use to declare jobs dead. | Medium (one-line fix) | Confirmed (thread dump) | PERF |
| BUILD-01 | The CI `npm audit --omit=dev --audit-level=high` gate currently fails on react-router 7.18.4. The advisories are not reachable in this client-only app, but CI is red. | Medium | Confirmed | SECURITY |

## 3. Primary performance bottlenecks (measured)

| Bottleneck | Measurement | Root cause |
|---|---|---|
| Entry list | p50 144–183 ms for 1 user. 25.3 req/s at 32 users, with p50 1.25 s and p99 2.0 s; throughput flat from 8 users | ENT-08: 1000-entry read + sort per page, no reuse between pages |
| LDAP pool | 195 extra connections opened and closed in 10 s at 32 users, pool size 10 | ENT-06: `createIfNecessary` default; no wait bound, health check or max age |
| Audit search | 792 ms at 12.6k events and 1,708 ms at 27.7k: linear in history | AUD-02: full scan + JSON parse per page under the store's read lock; AUD-01: the prune holds the write lock |
| Metrics | A single hostile job occupies a thread forever; benign jobs queue | MET-01, MET-02 (no job budget), MET-05 (no single-flight) |
| Large group save | 5000 members means 5000 sequential BASE lookups, then an O(n²) diff inside the audit transaction | ENT-03, HOOK-01 (code-verified) |
| Governed group search | Up to 100 sequential governance HTTP calls (10 s timeout each, failures uncached) per keystroke | GRP-01 (code-verified) |
| Frontend | One 665 kB JS chunk (188 kB gzip); 10–12 API calls per load (the duplicate `/api/info` and `/api/license` reported here were not found in the production build, Batch R); job polling continues in hidden tabs | FE-07, FE-02 |

The traced cross-layer amplification chains are in PERFORMANCE_REPORT §6. One example: a single page click reads 1000 entries to show 25. Under concurrency, each overflow request also opens a new TCP/TLS connection and bind.

## 4. Security and reliability risks

- **Denial of service by low-privilege users:** MET-01 (Critical), MET-02, ENT-07 (admin-pattern ReDoS), SEC-07 (OCSP/CRL fetch storms), SEC-05 (SSO pending store).
- **Anonymous denial of service against a fail-closed component:** AUD-04 + SEC-01. These share one architectural root, AR-8: the audit log both refuses all writes when full and accepts unauthenticated input.
- **Access control:**
  - ENT-02 (cross-definition takeover);
  - GRP-02 (admin groups not excluded from self-service, Potential);
  - ENT-05 (READ users can enumerate drop-down sources outside their definition);
  - SEC-06 (audit pull tokens never expire).
- **Availability:**
  - SEC-02 (cluster-wide unready);
  - DB-01 (no socket or statement timeout on PostgreSQL: a half-open connection hangs a request thread forever);
  - AUD-05 (syslog TLS handshake can hang forever and deadlock shutdown).
- **Data integrity:**
  - ENT-01 (binary corruption);
  - ENT-11 (lost updates, no optimistic concurrency);
  - ENT-12 (config written without fsync);
  - CLU-02 (older replicas drop newer fields during rolling upgrades);
  - GRP-06/07/08 (membership end dates lost or wrong).

No SQL injection, LDAP injection, XSS, unsafe deserialization, open redirect or path traversal was found. The controls verified are listed in SECURITY_REPORT.

## 5. Scalability limits

- **Single-lock throughput caps:** several JVM-wide monitors wrap I/O (AR-1). Examples: the audit writer, the API-token list with one DB call per check, `JobService`, `LicenseManager.current()`. The throughput of each path is capped at 1 ÷ the latency of the I/O inside its lock.
- **Memory grows with data, not with load:**
  - job results are kept 24 h (up to 500 jobs of any size);
  - analysis results hold every finding;
  - metrics aggregators hold every distinct value.

  Bounded heap needs Phase 3.3.
- **Whole-document JSON persistence** for growing collections (access requests, end dates, tokens): every change rewrites the whole document, which also causes the rolling-upgrade field loss (AR-7). *Batch O:* access requests are rows of a table with the shared database, and end dates are rows (as before) written in one transaction; in a file, end dates are found through an index. API tokens and webhooks are still documents: they are small and change rarely.
- **Multi-replica behaviour** (leader election, shared jobs, PostgreSQL audit, ShedLock) was reviewed in code but **could not be run**, because no Docker was available.

## 6. Highest-value remediation opportunities

Ranked by value ÷ risk. Details, dependencies and acceptance criteria are in [REMEDIATION_PLAN.md](REMEDIATION_PLAN.md).

1. **1.1 Bounded regex and job budget** (MET-01, MET-02): removes the Critical. Medium effort, no new dependency.
2. **1.2 + 1.3 Collapse anonymous audit denials and add sign-in rate limiting** (AUD-04, SEC-01, SEC-03).
3. **2.1 Scheduler pool size 4** (JOB-07): configuration only.
4. **1.5 Parallel, deadline-bounded readiness pings** (SEC-02, SEC-04): small change; prevents a full outage.
5. **1.7 Modal focus fix** (FE-01): about a 10-line fix; stops wrong membership changes.
6. **1.4 Binary attribute round-trip** (ENT-01).
7. **1.9 Lockfile patch bump** (BUILD-01): makes CI green again.
8. **2.2 LDAP pool hygiene** (ENT-06) and **2.3 entry-list sorted-DN cache** (ENT-08): the largest measured latency win on the most-used page.
9. **3.1 Database timeouts** (DB-01): configuration-level.
10. **2.9 / 2.10 Audit keyset paging and prune lock restructuring** (AUD-01, AUD-02): makes audit cost independent of history size.

## 7. Requires further investigation

- **Shared-database behaviour:** needs PostgreSQL. Covers CLU-*, DB-*, AUD-03/08/15, JOB-01/04 and LIC-03. Since Batch H the PostgreSQL tests also run against a local server (`DSP_TEST_DATABASE_URL`), and all pass here (65 after Batch M); that run found and fixed a Batch F defect in the shared webhook back-off. Batch J added fault tests for a database that stops answering and a held audit lock, and measured lock release after a host vanished with `iptables`. Batch K tested older and newer releases' documents side by side and measured startup with a 2,000,000-event audit import, but not a real Kubernetes rolling upgrade. Multi-replica load, a real database failover, and the items above that have no PostgreSQL test are still unverified.
- **Real AD and OpenLDAP:** ENT-04 and MET-12 (size limits and ranged retrieval), ENT-06 (LDAPS handshake cost of churn), and server-side sort on Active Directory for 2.4. (Batch G tested 2.4 against a local OpenLDAP 2.6 with its sort overlay: see the Implementation log.)
- **Configuration-dependent access issues:** ENT-02 and GRP-02 need the production definitions to tell whether they are exposed today.
- **Heap at 100k-entry scale:** MET-04, ANA-01/02, JOB-02.
- **Core Web Vitals:** INP, and LCP on real devices. Batch N measured first and largest paint in a throttled Chromium through a real nginx (B-9); the web image's own nginx is checked by a new CI step, not here (FE-18).

The reproducible commands are in [TESTING_AND_BENCHMARK_PLAN.md](TESTING_AND_BENCHMARK_PLAN.md).

## 8. Deliverables

| Document | Contents |
|---|---|
| [ARCHITECTURE_REVIEW.md](ARCHITECTURE_REVIEW.md) | Stack, component inventory, deployment and security architecture, traced critical paths (Mermaid), architectural risks |
| [BUG_REPORT.md](BUG_REPORT.md) | Functional correctness findings with reproduction steps, root causes, fixes and regression tests |
| [PERFORMANCE_REPORT.md](PERFORMANCE_REPORT.md) | Measured baseline, profiling, performance, memory and concurrency findings, cross-layer chains, hypotheses |
| [SECURITY_REPORT.md](SECURITY_REPORT.md) | Confirmed and potential vulnerabilities, verified controls, dependency status |
| [FRONTEND_PLUGIN_AUDIT.md](FRONTEND_PLUGIN_AUDIT.md) | Library inventory, lifecycle checks, bundle analysis, frontend findings |
| [REMEDIATION_PLAN.md](REMEDIATION_PLAN.md) | Phases 1–5 with dependencies, effort, benefit, risk and acceptance criteria; suggested batches |
| [TESTING_AND_BENCHMARK_PLAN.md](TESTING_AND_BENCHMARK_PLAN.md) | Regression tests per finding, benchmarks B-1..B-12 with baselines, profiling instructions, method |
| [AUDIT_COVERAGE.md](AUDIT_COVERAGE.md) | Files and modules reviewed, tests and tools run, limitations, items needing validation |
