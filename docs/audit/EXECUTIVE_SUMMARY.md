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

## Second pass (2026-12-22, revision `2d1cf59`, release `v0.0.15`)

The audit was run a second time on the code as it now stands: every batch of the first plan merged (pull requests #82 and #83) and released as `v0.0.15`. This section is the current assessment. Sections 1 to 8 below describe the first pass (revision `5792c26`) and are kept as history.

**Why a second pass.** The first plan's fixes came to about 40 commits that only their author had reviewed. The second pass put ten independent reviewers on the code as merged, each reading one slice in full, and had the lead reproduce or re-measure the most severe claims. No application source was changed in this pass.

**Result in one paragraph.** Most first-pass fixes hold: of 205 fix verdicts the reviewers recorded, 154 were "holds", 28 "incomplete", 1 a regression, 4 "never fixed", and the rest could not be checked. But the portal is **still not robust against a hostile signed-in user**. Two Critical findings remain, both reachable by any signed-in user who can read one directory, and both are first-pass fixes that turned out to be incomplete. Six High findings follow: four are incomplete first-pass fixes, one is a regression a fix introduced, and one is in older code the first pass missed. The first pass's statement that Phase 1 closed the Critical finding (MET-01) was therefore incomplete, and REMEDIATION_PLAN.md now lists it among the re-opened items.

**Totals (second pass):** 140 findings: 2 Critical, 6 High, 39 Medium, 76 Low, 17 Informational. 139 came from the reviewers and 1 from the lead's dependency scan. Against the first audit: 36 are first-pass fixes left incomplete, 4 are regressions, 4 are side effects of a fix, and 1 was a first-pass finding no batch took up; 31 are defects in code the fix batches added; 58 are in older code the first pass did not find, much of it in areas it covered thinly (release pipeline, test suite, chart defaults, the browser's copy of the validation); the rest are notes.

**Remediation status (2026-12-22, Batch P2-A, code commit `fe8d667`):** both Critical findings (P2-JOB-01, P2-SEC-01), four of the six High findings (P2-SEC-02, P2-AUD-01, P2-SEC-03, P2-JOB-02) and the Medium startup blocker (P2-GRP-03) are fixed, each with regression tests that fail on the code before. The table and the next steps below describe the code as audited. Still open: the High findings P2-GRP-01 and P2-AUD-02 (batch P2-B) and the other 131 findings. The portal withstands the two attacks a signed-in user could end or stall it with; the remaining Medium security findings (among them the forwarded-address trust of P2-INF-01) are not yet fixed. Details, deviations and what was not verified are in REMEDIATION_PLAN.md, "Batch P2-A"; each fixed finding carries a "Remediation" line.

**Batch P2-B (2026-12-23, code commit `0e47ca6`):** the two remaining High findings (P2-GRP-01, the request counter; P2-AUD-02, the audit files read backwards) and seven Medium and Low hot spots are fixed, so no Critical or High finding of the second pass is open. Measured before and after on this machine: the request counter reads the directory once (61 searches per call before); a rare-match audit search over 100,000 events takes 0.35–0.67 s (3.3–3.6 s before) and an entry's History 0.6 s (6.7 s before); a search that stops at its limit can be continued further back. The owner's three decisions for the later batches are recorded in REMEDIATION_PLAN.

**Batch P2-C (2026-12-23, code commits `94442fd` and `11fbba6`):** the six Medium security findings that needed an owner's decision or change behaviour for some installations are fixed (P2-INF-01, P2-ENT-02, P2-GRP-06, P2-GRP-05, P2-CLU-03, P2-FEC-06), which completes Phase 1 of the second-pass plan. What operators have to check on upgrade is in the README's newest "Upgrade notes" section: a proxy of their own in front of the API, a Prometheus scrape configuration that named the API Service's metrics port, self service that matches by an attribute a help desk can change, and integrations that should retry on 503. Not verified here: a cluster, a real identity of entries on OpenLDAP, 389 Directory Server and Active Directory, and a real database outage. An independent review of the first commit found 14 points, two of them defects in the new end-date handling; all that could be fixed are fixed in the second commit. One is left as an **open decision for the owner**: self service that matches by the user's DN is not refused when people with a write grant elsewhere can name themselves in such an entry; the form editor and the startup log now say so.

**Batch P2-D (2026-12-23, code commit `82b3e05`):** the reliability items of Phase 3 are done (R2-3.1 to R2-3.4, 18 findings: 5 Medium, 13 Low). A directory write that gets no answer is no longer sent a second time and reported by the second's refusal; the entry is read to see what happened. Results that are incomplete say so: an audit export cut short is marked partial (owner's decision), and a comparison counts keys it could not check instead of calling them missing. Audit delivery holds up under the failure cases the earlier fixes left: a Splunk collector that stops reading, retention running during an integrity check, an interrupted thread, a failed cut after a failed sync, dropped output lines. One user's quick chart requests can no longer push other users' finished results out of the list; analyses have a time limit, and a deleted analysis no longer leaves a stored result behind. Backend 1056 tests and web 266 tests pass. Not verified here: a real Splunk collector, a real directory losing answers, network storage failing a sync, a rolling upgrade with mixed releases.

**Batch P2-E (2026-12-23, code commits `7cdfada`, `6dfe9d8` and `3d871d8`):** the rest of Phase 2 and the frontend state fixes of Phase 3 are done (R2-2.5, R2-2.6, R2-2.7, R2-3.5: 14 findings, 13 Medium and 1 Low). A webhook receiver that is down is held as a whole instead of its backlog being rewritten at every attempt, deliveries expire, and one dead receiver no longer fills the file outbox for the others. The governance client has a deadline over the whole answer, a group list asks about every group within its budget, and "My requests" no longer waits for the console request by request. A search or chart computation the page has moved on from is ended on the server. Seven frontend defects are fixed, among them the two editors that saved one item's settings over another. With the two High findings fixed in Batch P2-B, every Critical, High and Medium finding of Phases 1 and 2 of the second-pass plan is now fixed; Batch P2-F (deployment defaults, the test suite, the release pipeline, packaging) and the later batch remain.

**Batch P2-F (2026-12-23, code commit `bf5dcdc` and `1925291`):** the deployment defaults, the test suite, the release pipeline and the packages (R2-3.6, R2-3.7, R2-4.1, R2-4.2, R2-4.4: 25 findings, 8 Medium and 17 Low, and one found on the way, P2-INF-21). The high-availability setup no longer leaves the web tier as one pod; container logs are bounded; the API runs G1 with a smaller heap after a measurement showed pauses of up to 0.4 s under the default limit; CI fails when the PostgreSQL tests do not run, and the tests that could not fail can; a release is tagged and signed only after approval, by digest, and is not replaced; the chart refuses misspelt settings; the native installer and the package's backup and upgrade keep a way back. **This is the batch with the least verification behind it**: there is no container engine, cluster or release tag here, so the image builds, the Docker and Podman settings and the whole release job have not run. A version tag follows each merge to `main` within about a minute, so the first release after a merge is the release job's first run; a dry run on a pre-release tag by someone who may push one is the open acceptance step. With this batch every Critical, High and Medium finding of the second pass has a fix in the repository; the later batch (a refactor and the Low and Informational items of Phase 5) remains.

**Batch P2-G (2026-12-23, code commits `b79a20a` and `67678ed`):** the remaining security hardening (R2-5.1: eight findings, seven Low and one Informational) and the refactor the first batches pointed to (R2-4.3: architecture risks A-2 and A-3). Sign-in now answers every refusal alike and says nothing of the directory; a directory that fails is a 503 and locks nobody out; invalid API tokens and the web tier's limits count an IPv6 client by its /64; a revocation check keeps to its deadline through the whole exchange; exported CSV is guarded at the cell boundaries other spreadsheets use; a stored filter may not test a password attribute; withdrawn requests cannot push decisions out of the history. An independent review of the first commit reported eleven findings, four of them faults the batch had introduced; ten are fixed and one is left as it is with its reason (REMEDIATION_PLAN, implementation log). Backend suite: 1,173 tests, 0 failures. No database migration and no new setting.

**Batch P2-H (2026-12-23, code commit `0b7c0e0`):** the remaining backend correctness findings (R2-5.2: 22 findings, 12 Low and 10 Informational). Seventeen are fixed, two collections of notes in part, and three Informational ones are left as they are with their reasons. The ones with the most weight: a governed request the console did not answer for is kept and sent again as the same request instead of being dropped; the instance that runs the single-instance work notices when its database session no longer holds the lock (a pooler in transaction mode) and steps down; schema migrations no longer wait without limit; an attribute Active Directory returns in parts is never replaced by the part read; an import says what it dropped and how far it got. One new setting, `GOVERNANCE_REQUEST_OPEN_DAYS`. Backend suite: 1,157 tests, 0 failures. The fixes that concern Active Directory, OpenLDAP, a pooler and the governance console are tested against stand-ins only.

**Batch P2-I (2026-12-23, code commits `aa145b8` to `84553d8`):** the remaining frontend findings (R2-5.3: 22 findings, 18 Low and 4 Informational). Eighteen are fixed, three in part, and one had nothing to fix and was measured. Dialogs cannot be closed while their change is being saved and keep the keyboard inside; failed requests are shown as failures instead of "nothing here", "not found" or "not licensed"; editors ask before unsaved changes are left; actions that could be started twice wait for the first. Left open: a conflict check when two administrators save the same configuration object (server work, the second half of P2-FEP-17). Web: 413 tests (312 before), the accessibility suite 66 of 66, and ten checks in a browser, the first of this pass.

**Batch P2-J (2026-12-23, code commits `003bd83` to `f86ead6`):** the last batch (R2-5.4 and R2-5.5: eight test-suite findings, five coverage gaps, 18 deployment notes). The test suite no longer exhausts the database server's connections or leaves databases and files behind, its machine-dependent tests are fixed, and it gained what the second pass had found missing: two changes at the same moment, two replicas at the same moment, database sessions ended under a running server, an inventory of all 144 endpoints by who may call them, a written contract for the governance console, mail switched on, and an accessibility run that waits for content and checks a 320 pixel width. Two of the new tests found defects, both Low and both fixed: one membership's end recorded twice when two replicas' runs overlap (P2-GRP-18), and six pages that scrolled sideways on narrow screens (P2-FEP-19). The backend suite passed 20 runs in a row here (1,208 tests each, 311 to 401 s a run), and the web suite 20. **With this batch every item of the second-pass plan has been worked on.** Not verified: CI and everything that needs a container engine, a cluster or a release tag; the governance exchanges are hand-written, not recorded.

**Final status (Stage 9, 2026-12-23).** Both audits and both remediation plans are complete on the branch `claude/hopeful-curie-57fx5r`; the second pass's work is **not merged, not released and has never been run by CI**. Of the second pass's 143 findings, 129 are fixed, 9 fixed in part, 3 left as they are by a recorded decision, 1 needed no change, and the 18 deployment notes of one finding were taken one by one. Both Critical and all six High findings are fixed; the two Critical ones and two of the High ones were re-run on the final code and on the released code side by side (TESTING_AND_BENCHMARK_PLAN §7.18). On the final code the backend suite (1,208 tests) and the web suite (413 tests) each passed 20 runs in a row, the accessibility suite passes 141 of 141, the jar and the client rebuild, and nothing that ships has a known advisory. Against the release, measured side by side: the entry list costs the same, audit searches over the whole store are five to fourteen times faster, common requests and start-up are unchanged, and the client grew by 2.7 % (PERFORMANCE_REPORT M-8). **What remains is mostly what this machine could not do:** the rewritten CI and release workflow, the image builds, the chart on a cluster and the systemd units have not run, and no real directory, database failover, identity provider, governance console or mail server was available. A version tag is pushed about a minute after each merge to `main`, so the first run of the rewritten release job after a merge would be a real release: let a pull request's CI pass and rehearse on a pre-release tag first. The decisions left to the owner and the full list of open points are in REMEDIATION_PLAN, "Final verification and remaining risks".

**After the first CI run (2026-12-23).** Pull request #84 was opened, and CI ran on the second pass's work for the first time. The tests, the image builds and the deployment checks passed on their first run. Three checks failed, all security scans: two advisories rated Critical in libraries that `main` uses too (the portal uses neither affected feature; fixed by moving to Spring Boot 4.1.4), and five code-scan alerts on changed code, one of which pointed at a real defect in the pattern check added by Batch P2-A (Low, reachable only through a pattern an administrator stored; fixed). That makes 145 findings in the second pass, 131 of them fixed. Until the library update is merged, a release from `main` as it stands would stop at its own image scan. The second run, on the fixes, passed every job, including the steps the failed scan had skipped (the release-tagging rehearsal and the release bundle). The release job itself, which runs only for a version tag, is the one part of the pipeline still not run. Details: REMEDIATION_PLAN, "After the first CI run of pull request #84".

### Critical and High findings

| ID | What happens | Severity | Lead verification | Report |
|---|---|---|---|---|
| P2-JOB-01 | One chart request (a breakdown of a many-valued attribute split by a many-valued attribute) allocates values × values cells for a single entry. With a group of 5,000 members, one request from a non-administrator ends the server process. | **Critical** | Reproduced end to end: process gone 7.6 s after the request, at the packaged heap size | SECURITY_REPORT |
| P2-SEC-01 | A pattern of nested lookbehinds runs for minutes without reading a character, so the time limit added for MET-01 never fires. One account holds half the chart threads, two hold all of them, until a restart. | **Critical** | Reproduced over HTTP: four threads at full CPU 98 s after four requests, a third user's chart still queued after 48 s | SECURITY_REPORT |
| P2-SEC-02 | A percent-encoded path (`/%61pi/…`) reaches the API but skips the request-header CSRF check, the session time limits and the SSO consent gate. | High | Reproduced: a cross-site style sign-out, a license upload and an import all passed without the header | SECURITY_REPORT |
| P2-AUD-01 | The fix for audit flooding (AUD-04) still lets one signed-in user, or one anonymous IPv6 client, write 10,000 synced audit events a minute per server. | High | Reproduced for the signed-in route: 1,000 requests, 1,000 events in 1.9 s | SECURITY_REPORT |
| P2-SEC-03 | With single sign-on configured, anonymous callbacks and consent-refused starts each write one synced audit event, with no limit. | High | Code confirmed by the lead; counts are the reviewer's | SECURITY_REPORT |
| P2-GRP-01 | The navigation's request counter reads one group from the directory per open request, for every signed-in user, every minute. | High | Measured: 60.0 directory searches per call with 60 open requests; an administrator's call makes none | PERFORMANCE_REPORT |
| P2-AUD-02 | The file audit store reads backwards one synchronized byte at a time. Deep searches, entry History and exports run out of their 20 s at roughly half a million events. | High | Measured: 24 µs a line backwards against about 1 µs forwards | PERFORMANCE_REPORT |
| P2-JOB-02 | One request of 48 split breakdowns holds about 390 MB; four chart threads exceed the default heap, so two users can end the process. | High | Not re-run; accepted on the reviewer's end-to-end run | PERFORMANCE_REPORT |

### What the second pass confirmed as sound

- **First-pass fixes re-measured by the lead:** the original MET-01 patterns are refused in 6–17 ms; 500 anonymous rejected requests from one address add 1 audit event (AUD-04); the unfiltered audit page takes 26.5 ms against 895 ms on the first-audit code with about 20,200 events (AUD-02).
- **Baseline:** the backend suite (879 tests, including the PostgreSQL tests against a local server), the web typecheck, 219 web tests and the production build all pass on `2d1cf59`.
- **Looked for and not found:** SQL or LDAP injection, authorization by path that an encoded path defeats (the role rules use the decoded path; only the three filters of P2-SEC-02 do not), session fixation, open redirects, secrets in logs (one exception, P2-AUD-08), and runtime dependencies with known High advisories.

### Measured performance against the first-audit code

Both revisions ran side by side on one machine against the embedded demo directory with 20,008 people (details in PERFORMANCE_REPORT, second pass).

- **Entry list:** the current code is 2.1 to 3.4 times slower per page (for example 8 users on page 1: 16–20 requests/s against 46–51). This is the trade-off Batch G recorded: every page is now sorted across all matches and shows the true total (20,008), where the first-audit code showed the first 1,000. The cost on a real directory server was not measured.
- **Audit page without a filter:** about 34 times faster. **With a filter that matches rarely:** unchanged, about 1 s per 20,000 events on both revisions (P2-AUD-02 is the cause).

### Highest-value next steps

The new plan is in REMEDIATION_PLAN.md, "Second-pass plan". Its first batch (P2-A) holds the two Critical findings, four of the High findings and one Medium finding that can stop an upgraded release from starting. All are small to medium changes in code that already has tests to extend:

1. P2-JOB-01 and P2-JOB-02: a cell budget per breakdown and per job, checked inside an entry.
2. P2-SEC-01: refuse a lookbehind inside a lookaround and lookbehinds without a fixed width.
3. P2-SEC-02: decide "is this an API request" with the same matcher the authorization rules use.
4. P2-AUD-01 and P2-SEC-03: collapse denials per user and per wider IPv6 block, and put the SSO refusals behind the limiter.
5. P2-GRP-03: a stored access request that holds a NUL character must not stop the application from starting on the shared database.

The second batch (P2-B) takes the two High performance findings (P2-GRP-01, P2-AUD-02).

### Needs further investigation

- Everything that needs a real environment, as in the first pass: Active Directory and OpenLDAP, a Kubernetes rolling upgrade, several servers behind a load balancer, a real identity provider, a real SIEM collector.
- P2-INF-05 (release pipeline): who or what pushes the version tags could not be read from the repository; the approval rules of the `release` environment could not be read through the API available to the audit. *(Still open after Batch P2-F, which changed the workflow but could not read or change these settings.)*
- P2-INF-04: the pause lengths of the serial collector under the default memory limit were not measured. *(Measured in Batch P2-F: up to 435 ms; see PERFORMANCE_REPORT M-6.)*
- Findings marked Potential or "reviewer's run" in the reports were not re-run by the lead; each says so.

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
