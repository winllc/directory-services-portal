# Testing and Benchmark Plan

Audit date: 2026-12-12, revision `5792c26`.

All load and fault tests must run in an isolated environment on synthetic data: the embedded demo directory, a disposable OpenLDAP or AD lab, and a throwaway PostgreSQL. **Never run them against production.**

## 1. Baseline test results (this audit)

| Suite | Command | Result |
|---|---|---|
| Backend unit and integration (JUnit 5, MockMvc, embedded LDAP) | `cd backend && ./mvnw -B test` | **476 tests, 0 failures, 0 errors, 40 skipped**; BUILD SUCCESS in 2:10 min |
| ↳ skipped | — | All 40 are PostgreSQL Testcontainers suites, skipped because the container has **no Docker daemon**: SharedGroupAccessTest (4), SharedStoreTest (15), SharedSessionSerializationTest (4), SharedImportTest (1), SharedRateLimitTest (5), LicenseDatabaseTest (7), SharedWebhookOutboxTest (4). Shared-DB behaviour is therefore **untested in this audit** |
| Frontend typecheck | `npm run typecheck` | Pass |
| Frontend unit (Vitest + jsdom) | `npm test -w web` | 18 files, 111 tests pass (jsdom "navigation not implemented" messages are noise) |
| Frontend build | `npm run build -w web` | Pass; single 665.23 kB chunk warning |
| Dependency audit (CI gate) | `npm audit --omit=dev --audit-level=high` | **Fails (exit 1)**: react-router 7.18.4 (BUILD-01) |
| a11y e2e (Playwright + axe) | `npm run test:a11y -w web` | Not run as a suite. The same demo server and Playwright were used for the browser checks in PERFORMANCE_REPORT §2.5 |

No test failures existed before the audit's (proposed) changes. Any failure after a remediation batch is therefore introduced by that batch, apart from the Docker-dependent skips.

After each remediation batch (`./mvnw -B -o test`): Batch A, 495 tests; Batch B, 526 tests; Batch C, 544 tests; Batch D, 573 tests; Batch E, 598 tests; Batch F, 632 tests; Batch G, 646 tests. All had 0 failures and 0 errors. The 40 Docker-only skips of Batches A to D became 41 in Batch E, with one new PostgreSQL case, and stayed 41 in Batches F and G. After Batch G the web suite has 21 files and 127 tests, and the a11y e2e suite passes 66 of 66. Details are in the Implementation log in [REMEDIATION_PLAN.md](REMEDIATION_PLAN.md).

## 2. Regression tests to add (one per confirmed or high-confidence bug)

| Finding | Test (class or file) | What it asserts |
|---|---|---|
| MET-01 / ENT-07 | **Added (Batch B):** `SafeRegexTest` (7 cases, among them `patternsThatRunWithoutReadingAreRefused`, `backtrackingPatternsStayWithinTheBudget`, `aPatternTooDeepForTheValueFailsAsALimit`, `storedPatternsTheChecksRefuseStillWork`), `MetricsTest.aPatternThatWouldPinAMetricsThreadIsRefusedAndChartsCarryOn`, `HelpersTest.formPatternsAreCheckedWhenSavedAndStoredOnesKeepWorking` | The MET-01 pattern and the other zero-width repetitions are refused at compile time with a reason (a validation error on that widget, naming `transformArg`, while the other widgets of the same request are computed). Backtracking patterns that are accepted stop within the per-match budget. A pattern deep enough to overflow the engine's stack fails as a limit, not as a `StackOverflowError`. Accepted patterns match as `java.util.regex` would. A form pattern stored before the checks still validates, within the budget. The metrics test fails on the code before the fix (a thread is pinned) |
| MET-02 / ANA-06 | **Added (Batch B):** `JobLimitsTest` (3 cases), `ValueTransformBudgetTest` (3 cases) | One user's metrics jobs beyond half the pool wait in a queue while another user's job runs at once. A job past its time limit fails at its next checkpoint with a readable message. Cancelling is noticed within 32 entries. One chart's regex matches share a 2 s budget |
| AUD-04 | **Added (Batch A):** `AccessDenialsTest.anonymousDenialsAreCollapsedPerNetworkBlockWhateverThePath` and four more `AccessDenialsTest` cases; `AddressBlocksTest` | 500 anonymous CSRF denials on distinct paths from one /24 produce exactly 2 audit events (`count` 1, then 499), with `distinctPaths` 64 and `distinctPathsCapped` (the count is bounded to keep memory per window small). Full map: one window per reason; long paths and User-Agents cut to 512 |
| SEC-01 / SEC-03 | **Added (Batch B):** `SignInLimitTest` (6 cases), `LoginThrottleTest` (5 cases), `X509AuthTest.autoLoginOverTheSignInLimitSaysWhyInsteadOfSigningIn`; nginx checked by hand (see the Implementation log) | 100 distinct names from one address: 429 after the limit, with `Retry-After`, and one collapsed `auth.login` failure per window. Certificate sign-in and consent have their own buckets. An IPv6 client is counted by its /64. Names no user can have are not counted. NFKC spellings share one count. After a lockout, refusals are recorded once. The throttle keeps hashed keys only and stays under its cap (expired counts go first) |
| ENT-01 | **Added (Batch B):** `EntryChangesTest.binaryValuesAreWrittenAsTheBytesTheirBase64Encodes` | Update, create, LDIF import and LDIF export of `jpegPhoto` keep the exact bytes (read raw with the SDK). The same value with different line wrapping changes nothing, and invalid base64 is a 400. Fails on the code before the fix (stores the base64 text) |
| FE-01 | **Added (Batch A):** `web/src/components/__tests__/modal-focus.test.tsx` (Modal harness, MembersCard, DecisionDialog) | Type into a non-first field; the value and `document.activeElement` are unchanged after each keystroke; Escape calls the latest `onClose` and restores focus. 4 of the 5 tests fail on the code before the fix |
| ENT-04 | **Added (Batch E):** `EntryExpiryTest.everyEntryEndingSoonIsNoticedWhenTheDirectoryAnswersAtMost100AtATime`, `EntryExpiryTest.aNoticeThatFailsDoesNotStopTheOthers` | A directory that answers at most 100 entries a search or page, with 250 entries ending soon: all 250 notified over at least 3 pages, the shared sponsor read once, `/api/sponsored` lists 250 (old code: 100 notified). A mail sender that fails for one of 5 entries: the other 4 are mailed and the failure is counted (old code: the run stopped) |
| ENT-11 / GRP-15 / ENT-23 | **Added (Batch E):** `ConcurrentEditsTest` (8 cases); `web/src/components/__tests__/entries.test.tsx`, "refuses a save over a field someone else changed meanwhile, says so, and offers the current entry" | A save with an older `If-Match` gets 412 and changes nothing. A form save over a field someone else changed is refused, naming it, and a save of other fields keeps their change. Members someone else added or removed while the form was open stay as they left them. A change made between the portal's read and its write (an interceptor changes the entry first) gets 409 `CHANGED`. A value assertion the directory doesn't match although nothing changed is retried on the definition's filter alone. Two owners removing each other at once leave one owner; one at a time still works. Adding values that take an entry out of its definition through `changeValues` is a 400. 7 of the 8 backend cases and the web case fail on the code before the fix |
| GRP-06 / GRP-07 / GRP-08 / GRP-23 | **Added (Batch E):** `MembershipEndDatesTest` (6 cases); `SharedGroupAccessTest.whatFollowsAChangeInTheEditorCommitsAfterItsAuditEvent` (Docker only); `GroupsTest.ownersSetChangeAndClearEndDates` updated | A member removed elsewhere and added again has no end date. End dates follow a group and a member renamed in the editor. A group the definition's filter leaves out keeps its end dates; a deleted one loses them, audited. An approval whose answer was lost (the directory made the change) keeps its end date and stays approved; one the directory refused is open again with no end date. One damaged record doesn't stop the run. With PostgreSQL: deleting a group in the editor drops its end dates and closes its requests, read back through other connections. 5 of the 6 embedded cases fail on the code before the fix |
| GRP-04 / GRP-05 / GRP-09 / GRP-25 | **Added (Batch E):** `GovernedRequestsTest` (8 cases, a JDK `HttpServer` console stub) | A second click, and a request over the open-request limit, are refused without a console POST; the portal's id is sent as `Idempotency-Key`; a refused request leaves nothing behind. The refresh job mirrors the console's states and closes a request it completed, without anyone opening *My requests*. A 404 closes a request only when the console is confirmed (not with a stub that answers 404 for every path). A request never confirmed is cancelled after 10 minutes. An owner through their 56th group reviews and approves. A group renamed in the editor keeps its requests; one deleted there closes them (audited by the system); approving for a group deleted outside the portal closes the request with 409. 7 of the 8 cases fail on the code before the fix |
| ENT-08 | **Added (Batch C, quick win 2.3):** `EntryListPagingTest` (3 cases), `EntryListCacheTest` (2 cases). **Added (Batch G, item 2.4):** `SortedPageTest` (6 cases), `EntryListSortTest` (3), `EntryListPortalSortTest` (3), `EntryListCacheTest.theBaseCheckIsKeptUntilAChange`, `LdapPoolTest.aScanReadsAllItMayFromADirectoryThatCountsTheSizeLimitOverTheWholeSearch`; `EntryListPagingTest` rewritten for one search per page | Pages 2 and 3 cost no directory search (counted on the `ens.dsp.ldap.operation` timer); another user or another sort order searches again; a change made through the portal shows on the next page; page one always reads the directory. The cache evicts least recently used results and stays under its size bound; a change drops only its directory's lists. Two of the paging tests fail on the code before the fix. **Batch G:** with 3,000 entries, page 50 sorted by `sn` (and the first, last and past-the-end pages, both directions) is the slice of the whole sorted list, both when the directory sorts (one search per page) and when the portal sorts; past `LIST_SORT_MAX_ENTRIES` (2,500 in the test) the portal reports `truncated` and a total of 2,500; an attribute the list doesn't show sorts by the title. A refused sort falls back to the portal and isn't asked again for a while; a busy directory is left alone for a minute and its connection closed; a connection whose page came with a context ID is closed; a window past the end answered with a view error (as OpenLDAP does) is an empty page. All six list API tests fail on the code before the batch (a total of 1,000 instead of 3,000 or 2,500; sorting on a form attribute that isn't a column kept the directory's order). The scan test reads 501 of 1,000 on the code before its fix |
| ENT-06 / MET-14 | **Added (Batch C):** `LdapPoolTest` (4 cases); `ManagementPortTest` scrape (pool metrics) | 16 threads × 20 searches on a pool of 2 make 2 binds (old code: 18). A scan stopped after one page sends the paging release (page sizes `[500, 0]`; old: `[500]`). Long scans on a pool of 4 hold at most 2 connections while a `get()` stays fast (old: 4). A scan after the server dropped its idle connections still works (passes on both versions) |
| LIC-01 | `LicenseManagerClockTest` | A forward jump of 2 years and back: evaluation returns to wall time (bounded raise); the admin reset is audited |
| SEC-02 / SEC-04 | **Added (Batch A):** `DirectoryReachabilityTest`, `ObservabilityTest.aDirectoryThatNeverAnswersDoesNotHoldTheProbesOrInfo`, `MultiDirectoryTest.aSecondDirectoryThatNeverAnswersLeavesThePortalReadyWithinTheProbeTimeout` | A directory that accepts the root DSE read but never answers: readiness answers within the 2 s wait (asserted under 4 s), UP + degraded with two directories and 503 with one; `/api/info` then answers at once; one ping per directory in flight |
| ENT-02 | **Added (Batch B):** `SelfMatchTakeoverTest` (2 cases) | The scenario from SECURITY_REPORT: after changing her `mail` through a WRITE grant, the user is not matched to the other person's entry (an error in `/api/me/entries`, 403 on save). A user who cannot change the attribute keeps self-service. Fails on the code before the fix |
| GRP-02 | **Added (Batch B):** `GroupsTest.anAdministratorsGroupIsNeverJoinedOrGrantedThroughGroupAccess` | With an open filter that names `cn=directory-admins`, the group is not shown as open and `POST /join` is a 403. An owner who is not an administrator cannot approve a request for it (the request stays open), add members or owners, or set an end date. Removing members still works. An owner of `ou=groups` can neither delete it nor create it again. An administrator approves. Fails on the code before the fix |
| AUD-01 | **Added (Batch C):** `AuditPruneConcurrencyTest` (2 cases) | Pruning 120,000 of 200,000 events while one thread appends every 5 ms and another scans: measured slowest append 57 ms (old code: 908 ms, during a 1,249 ms prune; the test asserts under 500 ms to allow slow CI disks). January and February deleted whole; every later event present and in order; `verify()` intact, also after reopening. A file with an unreadable line is copied, not deleted |
| AUD-02 / AUD-06 | **Added (Batch C):** `AuditSearchTest` (5 cases); `web/src/components/__tests__/audit.test.tsx` (estimated total) | With `exactTotal=false` the count stops ten pages ahead (`total` 501, 501 events read of 5,000) and is exact when fewer match. The line check keeps every match of 116 filter combinations over 2,000 random events (special characters included). An entry's history follows renames both ways, whatever the DN spelling, and a 3,000-rename chain in under 5 s. A search out of time says so. A third concurrent search gets 429. The page shows "551+ events · page 1 of 12+" |
| AUD-10 / AUD-11 | **Added (Batch F):** `AuditRetentionTest` (6 cases) | Verify while events are appended reports the chain intact up to the head it started from (old code: "the chain ends at seq 5 but the head is seq 6"). An event stamped in 2099 is filed under next month, not a `2099` file, and is pruned with the events recorded around it (old code: prune count 1 instead of 4). Events older than the period that must stay (an output behind, or a long run of later-stamped events) record `audit.retention-blocked` once. 4 of 6 fail on the code before the fix |
| ENT-12 / CLU-07 / LIC-04 / ANA-09 / CLU-06 | **Added (Batch F):** `ConfigDurabilityTest` (5 cases), `DurableFilesTest` (5 cases), `AnalysisResultStoreTest` (1 case). CLU-06/07 and LIC-04: compiled only (PostgreSQL; fsync can't be observed) | A configuration file cut short, empty or with a typo starts from `portal-config.json.bak` with a warning, and the bad file is kept as `.unreadable`; with both unreadable, the start stops and names both. A failed write leaves the previous file and no temp file. Two saves of one analysis at once both succeed (old code: `UncheckedIOException`, they shared a temp file). `ConfigDurabilityTest` 4 of 5 and `AnalysisResultStoreTest` fail on the code before the fix |
| AUD-17 | **Added (Batch F):** `SyslogForwarderTest.anEventTooLargeForOneDatagramIsSentCutInsteadOfFailingForEver`, `aMessageThatFitsIsSentWhole` | An event of 80,000 bytes over UDP arrives cut to at most 65,507 bytes on a UTF-8 boundary, ending with ` [truncated]`, and the next event follows (old code: "Message too long" on every attempt, so the forwarder never moved past it) |
| HOOK-02 / HOOK-04 / HOOK-06 | **Added (Batch F):** `WebhookThroughputTest` (3 cases), `WebhookLimitsTest` (`theFileOutboxTakesABulkImportOneChangeAtATime`, `theFileOutboxIsCappedBySize`, `aCancelledDeliveryStaysCancelled`); `WebhookRuns.claimSkipsAndPostponeMoves` made tolerant of the database clock (HOOK-03, PostgreSQL only) | 300 waiting deliveries are all sent within 20 s (old code: 99 in 25 s). Three webhooks answering in 300 ms take one run of about 1.1 s for 9 deliveries (old: 3.3 s), never more than one request at once per webhook. An error while recording an attempt counts as a failed attempt and the run goes on (old: the run stopped). 20,000 single enqueues are all accepted (old: 10,000, in 1.7 s); a cancelled delivery stays cancelled when a late result comes in (old: back to pending). All fail on the code before the fix |
| JOB-02 / JOB-03 / ANA-01 / ANA-02 | **Added (Batch F):** `JobQueueTest` (5 cases), `AnalysisMemoryTest` (4 cases) | A cancelled job that hasn't started is done at once and its payload (8 MiB, held only by the job's work) is collected, for an analysis queued on its pool, a metrics job waiting its turn and a metrics job on the pool's queue, whose owner's place on the pool comes back. 50 analysis jobs wait at most; the next is a 429 and isn't listed. A successful draft run drops the same user's earlier finished draft runs, not other users' or other jobs; a failed one replaces nothing. Through the API: a saved run's findings come from the stored result, and are a 404 ("replaced by a later run") once the analysis runs again; a new draft run replaces the earlier one. `everyEntryReferringToAMissingEntryIsNamed` and `aComparisonSeesADifferenceBeyondTheValuesItShows` pass on both: the findings are unchanged. 7 of 9 fail on the code before the fix |
| AUD-05 / AUD-07 | **Added (Batch A):** `SyslogForwarderTest.aTlsPeerThatNeverAnswersTheHandshakeFailsWithinTheTimeout`, `SyslogForwarderTest.stopReturnsWhileASendIsStuckInTheHandshake`, `AuditForwarderTest` | A `ServerSocket` that accepts and never answers the TLS handshake: `send()` fails within the timeout and `stop()` returns within 5 s. A delivery thread that outlives `stop()` sends once more at most and cannot move the cursor back. On the code before the fix, the stop test hangs and both `AuditForwarderTest` cases fail |
| MET-07 | **Added (Batch D):** `AggregatorTest.aNumericRangePastLongMaxMakesAHistogram`, `MetricsEngineTest.aNumericRangePastLongMaxRendersAndTheOtherWidgetsToo` | Values {0, 9223372036854775807} make a 10-bin histogram; through the API the count widget beside it renders too. On the code before the fix the aggregator throws `ArrayIndexOutOfBoundsException` and the whole evaluation job fails (HTTP 500) |
| MET-03 / MET-04 / MET-08 / MET-09 | **Added (Batch D):** `AggregatorTest` (`theSplitMatrixMatchesCountingEachEntry`, `aWideSplitIsFoldedInTimeProportionalToTheCells`, `distinctValuesPastTheCapAreCountedUnderOther`, `underTheCapThereIsNoOverflow`, `theTimelineMatchesListingEveryPeriod`, `theTimestampFastPathAgreesWithTheFullParser`) | The split matrix equals a brute-force count over 20 random rounds (passes on old and new). A 20,000 × 20,000 split finishes in 109–112 ms (old code: 4,663 ms). Past 20,000 distinct values the rest is counted under "Other (N+)" with a warning. The timeline equals listing every period for 5 units × 4 limits (passes on old and new); 1601 to 9999 by day in 25–27 ms (old: 352 ms). The GeneralizedTime fast path agrees with `StaticUtils` on 2,000 random and edge strings |
| MET-05 | **Added (Batch D):** `MetricsEngineTest.concurrentRecountsOfTheSameChartShareOneScan`, `identicalWidgetsShareOneResult` | Two users recounting the same chart at once (scan slowed by 1.5 s): one scan (old code: 2). Two identical widgets on one dashboard: one result (old code: computed twice) |
| HOOK-01 | **Added (Batch C):** `WebhookMemberDiffTest` (2 cases) | 10k vs 10k members in 71 ms (asserted under 2 s for slow CI); output identical to the previous implementation on 300 random inputs |
| ENT-03 / ANA-03 / GRP-12 | **Added (Batch D):** `FindByDnTest` (3 cases), `DnBatchingTest` (2 cases), `MemberLookupTest` (3 cases) | 913 DNs (506 exist): 13 searches instead of 910, with identical results, including escaped values, multi-valued RDNs, other spellings of a DN, a sibling holding the RDN value as an attribute, and a parent that refuses the search. 702 drop-down DN values: 7 searches (old code: 700). `dnExists` over 1,000 member values: 16 searches (old code: 1,012), with the same 400 violations. 353 member logins: 4 searches instead of 353, the same people, also with a uid-or-mail sign-in filter |
| GRP-01 / GRP-14 | **Added (Batch D):** `GroupSearchTest` (2 cases), `GovernanceClientTest` (8 cases) | A console stub that holds every request for 15 s: `GET /api/groups` answers in 1,535 ms (old code: 40.06 s and 40.04 s), the next searches in 8 and 6 ms with no new lookups, and the group page in under 1 s; once the console answers again, the governed group is offered. With 600 more groups the user belongs to, a search reads 305 entries (old code: 1,312) in 8 searches. The client: the breaker opens after 5 failures and lets one probe through after 30 s; a 4xx is not a failure; a list waits its budget and keeps later answers; at most 16 lookups in flight; a lookup gives up after 4 s |
| JOB-04 / JOB-05 / JOB-06 | Still to add (PostgreSQL): `JobMirrorTest` | A quick job answered within its request writes no `dsp_job` row; cap eviction forgets mirror entries; a failed publish of a result is retried. Batch F changed the code (compiled only) |
| FE-02 / FE-06 | **Added (Batch D):** `web/src/api/__tests__/polling.test.tsx` (5 cases) | A job the server no longer knows is asked for once, then not again (old code: every second). A job whose server fails is asked again, more slowly, until it answers. When its job is gone, `useBackgroundQuery` asks for the answer again once and shows the new job's result; if it gets the same lost job it shows an error and stops. A job's result lands under the key that started it, not the one shown when it finishes. 4 of the 5 fail on the code before the fix (the slow-retry case is a guard) |
| FE-03 / FE-05 | **Added (Batch D):** `web/src/components/__tests__/form-races.test.tsx` (2 cases) | Enter right after typing "bo" picks nothing while the results for "al" are shown; once "bob" is listed, Enter picks him. While a check runs, Escape and Cancel don't close the import dialog and Check and the file input are disabled; after it, they work. Both fail on the code before the fix. FE-13 has no test |
| FE-08 | **Added (Batch D):** `exports.test.ts`, "handles an expired session and a license refusal like every other request" | A 401 download calls the session handler and rejects with an `ApiError`; a 403 `license_read_only` calls the license handler; a non-JSON 502 says "Export failed (502)". Fails on the code before the fix |
| FE-04 | `shared/src/validation.parity.test.ts` + `FormValidatorParityTest` | Same fixture, same verdicts in both engines |
| FE-12 | `shared/src/dn.test.ts` | Multi-valued RDN, `#hex`, quoted escape and escaped-space cases |
| BUILD-01 | CI | `npm audit --omit=dev --audit-level=high` exits 0 (**done in Batch A**) |
| JOB-07 | **Added (Batch A):** `SchedulingTest` | The task scheduler has 4 threads named `scheduling-*`, and a task blocked for 30 s does not stop another from running |

Scratch reproduction used for FE-01 (MembersCard) during the audit. It failed before the fix (now covered by `modal-focus.test.tsx`):

```tsx
await user.click(screen.getByRole('button', { name: /change members in bulk/i }));
const remove = screen.getByLabelText('Remove');
await user.click(remove);
await user.keyboard('abc');
expect(document.activeElement).toBe(remove);           // fails: focus moved to "Add"
expect((remove as HTMLTextAreaElement).value).toBe('abc'); // fails: "a"
```

## 3. Benchmark harness (reproducible)

### 3.1 Start the demo server with profiling

```bash
cd backend
./mvnw -B -q spring-boot:test-run -Dspring-boot.run.main-class=com.winllc.dsp.A11yDemoServer \
  "-Dspring-boot.run.jvmArguments=-Xmx1g -XX:StartFlightRecording=filename=/tmp/dsp.jfr,settings=profile,dumponexit=true -Xlog:gc*:file=/tmp/gc.log:time,uptime"
# Listens on :3001. Demo users and their password are listed in ldap/EmbeddedDirectory.java.
# NOTE: spring-boot:test-run adds -XX:TieredStopAtLevel=1 (C1 only). For steady-state numbers, package
# the jar and run `java -jar` with the production JAVA_OPTS instead.
# NOTE (INF-06): this run writes to backend/data (DATA_DIR default) - delete it afterwards.
```

### 3.2 Client and load scripts (Python 3, standard library only)

`client.py`: signs in through consent and login and keeps the session cookie.

```python
import http.client, json, os, time
H='localhost'; P=3001
class S:
    def __init__(s, user='admin', pw=os.environ['DEMO_PASSWORD']):
        s.cookie=None; s.req('POST','/api/auth/consent',{})
        st,b,_=s.req('POST','/api/auth/login',{'username':user,'password':pw}); assert st==200,(st,b)
    def req(s, method, path, body=None, ctype='application/json', raw=False):
        c=http.client.HTTPConnection(H,P,timeout=300); h={'X-DSP-Request':'1'}
        if s.cookie: h['Cookie']=s.cookie
        if body is not None:
            if ctype=='application/json' and not isinstance(body,(bytes,str)): body=json.dumps(body)
            if isinstance(body,str): body=body.encode()
            h['Content-Type']=ctype
        t=time.perf_counter(); c.request(method,path,body=body,headers=h); r=c.getresponse(); data=r.read(); dt=time.perf_counter()-t
        sc=r.getheader('Set-Cookie')
        if sc and 'DSP_SESSION=' in sc: s.cookie=sc.split(';')[0]
        c.close()
        if raw: return r.status, data, dt, r
        try: return r.status, (json.loads(data) if data else None), dt
        except Exception: return r.status, data[:300], dt
```

`populate.py N`: imports N synthetic people into `def-staff` in 5,000-row CSV batches through `POST /api/directories/def-staff/import?format=csv&mode=create`, then polls `/api/jobs/{id}`. Use only departments the demo form allows (Engineering, Sales, IT).

`load.py PATH USERS SECONDS [USER]`: closed-loop GET load, one session per virtual user.

```python
import sys, time, threading; from client import S
path=sys.argv[1]; users=int(sys.argv[2]); dur=float(sys.argv[3]); who=sys.argv[4] if len(sys.argv)>4 else 'admin'
sessions=[S(who) for _ in range(users)]; lat=[]; errs=[0]; lock=threading.Lock(); stop=time.time()+dur
def worker(s):
    while time.time()<stop:
        st,_,dt,_r=s.req('GET',path,raw=True)
        with lock:
            lat.append(dt*1000); errs[0]+= st!=200
t0=time.time(); th=[threading.Thread(target=worker,args=(s,)) for s in sessions]; [t.start() for t in th]; [t.join() for t in th]
lat.sort(); el=time.time()-t0; p=lambda q: lat[min(len(lat)-1,int(q*len(lat)))]
print(f'{path} users={users} reqs={len(lat)} rps={len(lat)/el:.1f} p50={p(.5):.0f}ms p95={p(.95):.0f}ms p99={p(.99):.0f}ms errors={errs[0]}')
```

For production-like runs, use k6 or Gatling with the same request mix. The scripts above exist because no load tool was installed in the audit container.

### 3.3 Benchmark scenarios

| ID | Scenario | Command or method | Baseline (this audit) | Acceptance criterion after the fix |
|---|---|---|---|---|
| B-1 | Directory list, 20k entries | `python3 populate.py 20000`, then `load.py '/api/directories/def-staff/entries?page=1&pageSize=50' {1,8,32} 30`. Also page 2..5 and sort by `sn`. Record the LDAP connection-id delta (server log or pool statistics) | 1 user p50 144–183 ms; 8 users 27.9 rps, p50 280 ms; 32 users 25.3 rps, p50 1,251 ms, p99 2,011 ms; ≈195 extra LDAP connections per 10 s at 32 users | No extra connections beyond the pool (2.2). Page 2+ served without a 1000-entry read (2.3). p95 at 32 users no worse than the baseline on the same hardware. **After Batch C (measured, old and new code back to back, 3 runs each):** 10 connections opened in all (the pool size). Page 1 at 32 users: 24.7–25.1 rps, p95 1.45–1.48 s, p99 2.14–2.18 s (old code: 23.5–24.2 rps, p95 1.63–1.72 s, p99 1.79–1.88 s). Page 3: 1,472 rps, p99 48 ms (old: 24.8 rps, p50 1,281 ms). Two earlier single runs of the new code gave 20.6 and 22.5 rps at 32 users, unexplained; details in REMEDIATION_PLAN, Batch C **After Batch G (old and new code back to back, 20k people; REMEDIATION_PLAN, Batch G):** the list reaches every page with the order of the whole search, or says "10,000+". Not met on throughput: on the embedded directory (it sorts every page) page 1 at 32 users fell from 22 to 7 rps and page 3 from 1,775 to 6 rps; on OpenLDAP 2.6 (it can't sort the columns, so the portal does) page 1 at 32 users fell from about 150 to 35 rps with the default cap of 10,000 and rose to about 340 rps with `LIST_SORT_MAX_ENTRIES=1000`; later pages about 950 rps (old 1,870). The old figures came from reading only 1,000 entries |
| B-2 | Audited write throughput | 16 threads of `PUT /api/directories/def-staff/entry?dn=…` toggling `title` for 60 s; sign-in latency sampled in parallel | Not measured (time) | Throughput at least the baseline after 4.2; sign-in p95 under load recorded before and after |
| B-3 | Audit search vs history size | Generate 30k, 300k and 1M events (CSV import, or a synthetic JSONL generator that respects the hash chain); `GET /api/admin/audit?page=1&pageSize=50` and `q=` | 792 ms at 12.6k; 1,708 ms at 27.7k (linear) | Newest-page p95 under 300 ms at 1M events (2.9). **After Batch C (measured at 20,184 events):** newest page 35 ms with `exactTotal=false` (as the UI asks), 1,063 ms with the exact count; a filter matching 1 event 870 ms; free text 958 ms. Not measured at 1M events |
| B-4 | Large group save | Group with 5,000 DN members, change one member, time the PUT; count searches with an operation interceptor | Not measured | At most 10 LDAP searches per 1000 DNs; latency recorded before and after. **After Batch D (in tests, embedded directory):** 702 DN values validated in 7 searches (old code: 700); 913 DNs read in 13 (old: 910). The PUT of a 5,000-member group was not timed |
| B-5 | Group search with a slow console | Governance stub (`python3 -m http.server` subclass that sleeps 15 s); `GET /api/groups?q=a` | Not measured | Under 3 s. **After Batch D (measured in `GroupSearchTest`, a JDK `HttpServer` stub holding each request 15 s):** 1,535 ms, then 8 and 6 ms (old code: 40.06 s and 40.04 s) |
| B-6 | Membership end dates (file mode) | Seed 20k end-date records; add 1,000 members with end dates | Not measured | Under 1 s, with identical stored results |
| B-7 | Webhook fan-out | One enabled webhook to a local receiver; bulk-change 2,500 adds + 2,500 removes on a 5k group; measure the audit append hold time (JFR `jdk.JavaMonitorWait` / lock events) and sign-in latency on a second session | Not measured | Diff under 200 ms; sign-in p95 unaffected. **After Batch C:** the diff alone measured in `WebhookMemberDiffTest` (71 ms for 10k vs 10k; old algorithm 3.3 s for 1k vs 1k, 48.5 s for 4k vs 4k). The end-to-end fan-out was not run |
| B-7b | Webhook drain | 10k pending deliveries to a local receiver | Not measured | Drain time recorded; no file-outbox drops. **After Batch F (file outbox, local HTTPS receiver answering at once, 4 CPUs, single runs):** 10,000 waiting deliveries all sent in 36.9 s; 300 in 5.5 s (old code: 99 in 25 s); 20,000 enqueued one change at a time all accepted (old: 10,000). Three webhooks answering in 300 ms, 9 deliveries: one run of 1.1 s (old: 3.3 s) |
| B-8 | Analysis memory | 30 consecutive quality or compare runs on 100k entries; heap after GC (`jcmd <pid> GC.heap_info`) | Not measured | Post-GC heap bounded (does not grow with run count). **After Batch F (embedded directory, 1,000 groups of 500 members per source, a temporary test that samples the heap after a full GC every 20 ms):** peak held during a 500,000-reference member check 17 MiB (old code: 58 MiB); during a comparison of 2 × 500,000 member values 15 MiB (old: 93 MiB); after 30 draft runs of 50,000 findings 34 MiB (old: 460 MiB); after 30 saved runs no measurable growth (old: 460 MiB). Not run at 100k entries |
| B-9 | Frontend load | Playwright: cold load of `/` and `/admin/audit`, network throttled to "Fast 3G" and CPU 4×; record `PerformanceNavigationTiming`, LCP (`PerformanceObserver`) and JS transfer size. Lighthouse if available: `npx lighthouse http://localhost:8080 --preset=desktop --output=json` | Single 188 kB gzip JS chunk; 10–12 API GETs per load; `/admin/audit` network idle 2.2 s | Non-admin initial JS reduced (measure); no duplicate `/api/info` or `/api/license` |
| B-10 | Metrics hostile input | Section 2 MET-01 test via API (4 hostile + 1 benign) | Benign job stays `queued` for over 15 s; 4 threads at about 90–100% CPU | Benign job completes; hostile requests refused or bounded. **After Batch B (measured):** each hostile widget refused in 7–78 ms ("Repetition counts above 1000 are not allowed"); the benign count answered in 15 ms; the server process at 0.0% CPU afterwards. `(?:(?:\z){1000}){1000}`, chained `(?:$\|$)` groups and `(a*)*b` were refused too |
| B-11 | Anonymous flood | 500 anonymous `POST /api/x<i>` without `X-DSP-Request`; count new audit lines | +500 lines (380,390 bytes) in 1.21 s | At most 2 lines |
| B-12 | Sign-in flood | 300 distinct-username logins, then 200 for one username; count audit lines and throttle map size | +300 and +201 audit lines | Limited by the token bucket; audit lines bounded per key per window. **After Batch B (measured, limit 30/min):** 300 distinct names: 30 × 401 and 270 × 429 (`Retry-After: 2`), +31 audit lines in 0.99 s. 200 for one name: 1 × 401 and 199 × 429, +1 line. When the 60 s window closed: 1 collapsed `auth.login` event with `count` 468 |

## 4. Profiling instructions

- **JFR:** start with `-XX:StartFlightRecording=settings=profile,filename=…` or `jcmd <pid> JFR.start settings=profile`; `jcmd <pid> JFR.dump filename=x.jfr`.
  - Hot methods: `jfr print --events jdk.ExecutionSample --stack-depth 64 x.jfr`, then aggregate top frames (`jfr summary` for counts). The audit used a small Python aggregator over `jfr print --json`.
  - Locks: `jdk.JavaMonitorEnter`, `jdk.JavaMonitorWait`, `jdk.ThreadPark` with a threshold of 10 ms.
  - Allocation: `jdk.ObjectAllocationSample`.
- **Thread dumps:** `jcmd <pid> Thread.print`. Look for `scheduling-1`, `jobs-metrics-*` stuck in `java.util.regex`, and threads blocked on `FileAuditStore` or `JobService` monitors.
- **Heap:** `jcmd <pid> GC.class_histogram | head -40`; `jcmd <pid> GC.heap_dump /tmp/h.hprof` (open in Eclipse MAT).
- **GC:** `-Xlog:gc*:file=gc.log:time,uptime`. Summarize pause counts and maximums.
- **LDAP:** UnboundID `LDAPConnectionPool.getConnectionPoolStatistics()` (expose as gauges per 2.2). On OpenLDAP, `olcLogLevel: stats` to count operations per request.
- **Database:** `EXPLAIN (ANALYZE, BUFFERS)` for the `dsp_job`, `dsp_audit_event`, `dsp_webhook_delivery` and `dsp_login_failure` queries listed in DB-02 and AUD-03, on a populated throwaway database; `pg_stat_statements` during B-2 and B-3.
- **Browser:** Chrome DevTools Performance and Memory panels (heap snapshots before and after 50 navigations); React Profiler for SchemaPage (FE-11) with an AD-sized schema.

## 5. Environments needed for measurements this audit could not take

| Need | Why | How |
|---|---|---|
| Docker / Testcontainers | 40 skipped PostgreSQL tests; shared-mode findings (DB-01, DB-02, CLU-*, AUD-03, AUD-08, AUD-15, JOB-01/04, LIC-03) | Run `./mvnw -B test` on a CI runner with Docker. For fault tests, use Toxiproxy (`ghcr.io/shopify/toxiproxy`) between the app and PostgreSQL |
| Real directory servers | Size limits (ENT-04), ranged retrieval (MET-12), LDAPS handshake cost (ENT-06), server-side sort and VLV on Active Directory (ENT-08; OpenLDAP 2.6 with `sssvlv` was tested locally in Batch G) | `deploy/openldap` image (in the repository; it doesn't load `sssvlv`, so the portal sorts there); an AD lab VM |
| C2 JIT, production heap flags | Realistic throughput | Run the packaged jar with the Helm `JAVA_OPTS` |
| k6 / Gatling, Lighthouse | Sustained load, p99, LCP/INP | Install in CI or on a perf host |

## 6. Before-and-after comparison methodology

1. Pin hardware, JVM flags, dataset (seeded with a fixed random seed) and the directory server. Record `git rev-parse HEAD`.
2. Warm up: 60 s of the scenario, discarded.
3. Run each scenario 3 times for at least 60 s each. Report the median of the three runs for p50, p95, p99 and throughput, with the min–max spread.
4. Collect JFR and GC logs for one run of each configuration.
5. Apply one remediation batch, rebuild, and repeat steps 2–4 on identical data. Treat changes within the observed run-to-run spread as "no change".
6. Record results in a table next to the baseline in PERFORMANCE_REPORT, with the commit hashes.
7. Functional gate: the full test suite (backend with Docker, frontend unit, a11y e2e) must be green before a benchmark result is accepted.
