# Testing and Benchmark Plan

Audit date: 2026-12-12, revision `5792c26`.

All load and fault tests must run in an isolated environment on synthetic data: the embedded demo directory, a disposable OpenLDAP or AD lab, and a throwaway PostgreSQL. **Never run them against production.**

**Second pass (2026-12-22):** the audit was run again on revision `2d1cf59` (release `v0.0.15`), after all the batches below were merged. Its results are in the "Second pass" section of this document; several first-pass fixes were found incomplete (see REMEDIATION_PLAN.md, "First-pass items re-opened by the second pass").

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

After each remediation batch (`./mvnw -B -o test`): Batch A, 495 tests; Batch B, 526 tests; Batch C, 544 tests; Batch D, 573 tests; Batch E, 598 tests; Batch F, 632 tests; Batch G, 646 tests; Batch H, 662 tests; Batch I, 685 tests; Batch J, 715 tests; Batch K, 735 tests; Batch L, 751 tests; Batch M, 766 tests (Batch N changed no backend code); Batch O, 827 tests, 1 skipped on purpose (a hand-damaged file record has no table equivalent); Batch P, 851 tests, the same 1 skipped; Batch Q, 866 tests, the same 1 skipped (Batch R changed no backend code); Batch S, 876 tests, the same 1 skipped. All had 0 failures and 0 errors. The 40 Docker-only skips of Batches A to D became 41 in Batch E, with one new PostgreSQL case, and stayed 41 in Batches F and G. In Batch H the PostgreSQL tests ran against a local server (`DSP_TEST_DATABASE_URL`, section 5): 43 of them, none skipped. On the code before Batch H, one of the 41 failed there (`SharedStoreTest.aDeadReceiverIsBackedOffAsAWholeWithTheSharedOutbox`, a Batch F defect fixed in Batch H). In Batch I they ran the same way: 43, none skipped, none failed; in Batch J, 55 (12 new), none skipped, none failed; in Batch K, 60 (5 new), none skipped, none failed; in Batch L, 64 (4 new), none skipped, none failed; in Batch M, 65 (1 new), none skipped, none failed; in Batch O, 120 (55 new, 41 of them existing HTTP test classes run again on the shared database), one skipped as above, none failed; in Batch P, 123 (3 new), one skipped as above, none failed; in Batch Q, 128 (5 new, one of them the new `GroupsTest` case in its shared-database copy), one skipped as above, none failed. After Batch K the web suite still had 21 files and 129 tests (no web code changed since Batch D); after Batch L it has 21 files and 131 tests (2 new for the license clock warning); after Batch M, 24 files and 199 tests (68 new: the parity fixture, the DN parser and the DN browser); after Batch N, 25 files and 205 tests, unchanged in Batches O, P and Q; after Batch R, 30 files and 215 tests (10 new), unchanged in Batch S. The a11y e2e suite passes 66 of 66. Details are in the Implementation log in [REMEDIATION_PLAN.md](REMEDIATION_PLAN.md).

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
| LIC-01 | **Added (Batch L):** `ClockBoundLicenseStoreTest` (5 cases), `LicenseClockTest` (5), `SharedLicenseClockTest` (4, PostgreSQL), `LicenseClockApiTest` (2); `ManagementPortTest` scrape (`ens_license_clock_behind`); `web/src/components/__tests__/license.test.tsx`, "recorded clock time ahead of the clock" (2) | A clock two years ahead and back, a license ending in 200 days. The unchanged library keeps the license EXPIRED after the clock is put right (file mode), and one replica's jump makes another's EXPIRED (shared mode); held to the database's clock the other replica stays VALID and the stored time is within an hour of now. The administrator's reset makes the license VALID again, is audited, is followed by the other replica, answers 409 when there is nothing to reset and works while read-only. The license page shows the warning and the reset, and nothing when the clock is right |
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
| FE-04 | **Added (Batch M):** `shared/fixtures/validation-parity.json`, run by `ValidationParityTest` (3 cases, JUnit through `FormValidator`) and `web/src/__tests__/validation-parity.test.ts` (56 cases, Vitest) | 47 patterns with 109 values and 241 e-mail, phone, number, URL, DN and date values. Every value the browser checks gets the server's verdict; the 16 patterns the browser can't translate exactly are left to the server. The old browser checks, run over the same fixture, blocked 15 format values and 29 of the 57 pattern values that the server accepts, and let through 69 that it refuses |
| FE-12 | **Added (Batch M):** `web/src/__tests__/dn.test.ts` (8 cases), `web/src/components/__tests__/dn-browser.test.tsx` (4 cases); the DN values of the parity fixture | Multi-valued RDNs in either order, `#hex` values, quoted values and escapes, escaped trailing spaces and `;` separators. The DN browser's *Up* stops at the base when the base is written differently. Old code: 6 of 8 and 4 of 4 failed |
| ENT-22 | **Added (Batch M):** `DatesTest` (5 cases); the date values of the parity fixture | `20261231230000-0500` is 1 January 2027; `20261231garbage`, `+05:00` and other scripts' digits are refused; a renewal writes a generalized time when the schema gives the attribute that syntax (also through `SUP`), even without a current value |
| AUD-09 / AUD-20 / AUD-21 | **Added (Batch M):** `AuditGroupCommitTest` (6 cases), `SharedAuditAppendTest.anEventInACallersTransactionGoesToTheOutputsOnlyOnceItCommits` (PostgreSQL); `ApiTestSupport.auditOutput()` for the tests that read the audit file | 16 threads × 50 appends share fewer than 400 syncs and reach the outputs in seq order; only synced events are seen; a failed sync removes what it covered and the chain goes on; a file removed behind the store's back is opened again; a blocked output holds no append up (60 appends, 9 lines dropped and counted, 51 written in order). In a caller's transaction the outputs get the event only once it commits (old code: before) |
| FE-07 / FE-18 | **Added (Batch N):** `web/src/components/__tests__/lazy-pages.test.tsx` (6 cases); a CI step in the web image job | A page fetched on demand shows a spinner, then the page; when its file is gone the tab reloads once, not again within a minute, and not while offline, and otherwise shows the message with *Reload*; a page that throws shows the message, cleared by going to another page. CI: the image's main script is gzipped and sent with `Cache-Control: public, max-age=31536000, immutable` |
| GRP-03 | **Added (Batch O):** `groups/MembershipExpiriesIndexTest` (6 cases) | A membership written in another DN spelling replaces its record; of two records for one membership in one change the last counts; a record is removed only with the end date it was read with; a failed removal is noted and survives a restart; clearing members without an end date leaves the file byte for byte. 3,000 random changes in random DN spellings are checked against a model of the plain scan: every lookup, then every group's, member's and member-anywhere's records, and the file a restart reads |
| GRP-24 | **Added (Batch O):** `SharedGroupAccessTest.endDatesAreWrittenTogetherOrNotAtAll`, `theTableHoldsTheEndDatesAFileWouldAfterTheSameChanges` (PostgreSQL) | A change whose last record can't be stored stores none of them. 400 random changes made to the table and to a file leave the same records, found alike in other DN spellings |
| GRP-13 / CLU-05 | **Added (Batch O):** `SharedAccessRequestsTest` (12 cases, PostgreSQL); `SharedGroupsTest`, `SharedGovernedRequestsTest` and `SharedMembershipEndDatesTest`, which run `GroupsTest` (27), `GovernedRequestsTest` (8) and `MembershipEndDatesTest` (6, one skipped: a hand-damaged file record has no table equivalent) on the shared database. `ApiTestSupport`'s client carries Spring Session's cookie so that whole HTTP test classes can run there | The older release's document is imported in its order, with a governed and a submitting request, a damaged one left out, and is deleted; a request an older replica writes through its own shared list is imported at the next read, and a copy of one already here doesn't replace it; a data-directory file is imported once and renamed. Eight simultaneous requests for one group on two replicas: one is recorded, seven get 409; ten for different groups with a limit of 3: three are recorded (with the requester lock removed, 8 were). Two replicas deciding one request at once: one decision, one 409; 404 for an unknown id. A group's history pages, the 5,000 and one-year limits on closed requests, a renamed group, reopening, and attaching or forgetting a governed request behave alike in the table and the file, and 300 random adds and decisions leave both stores listing the same requests in the same order |
| ENT-15 | **Added (Batch P):** `util/LocaleIndependenceTest` (2 cases), `ldap/EntryLocaleTest`; the whole suite run with `-DargLine="-Duser.language=tr -Duser.country=TR"` | Access levels read and write alike under a Turkish default locale; no portal source calls `toLowerCase()`, `toUpperCase()`, `String.format("...")` or `DateTimeFormatter.ofPattern("...")` without a locale; under Turkish, `objectGUID` keeps its key and binary value and `displayName` its `İnci` |
| ENT-16 | **Added (Batch P):** `ApiIntegrationTest.Permissions.aGrantGivenWithTheSlugIsStoredUnderTheIdAndApplies` | A grant stored under a form's slug does nothing; given again through the slug it is stored under the id, the slug grant is gone, and the user can then write |
| ENT-18 | **Added (Batch P):** `DirectoryOptionsTest.valuesManyEntriesShareAreStillFoundByLookup` | With 30 entries in Sales and 1 in Legal, looking up `legal`, `Sales` and `Nowhere` finds the first two, in the order asked |
| ENT-20 | **Added (Batch P):** `HelpersTest.ldifFoldedInsideAWordIsJoinedWithoutASpace` | An `olcAttributeTypes` value folded inside a name reads back whole |
| ENT-21 | **Added (Batch P):** `transfer/ImportEdgeCasesTest` (4 cases), `TransferTest.theNamingValueOfAMultiValuedRdnIsItsOwn` | A quote inside an unquoted cell is kept; a lone carriage return ends a row; a trailing comma is no error; `cn;lang-fr` is skipped and listed, `cn` kept; an LDIF update of an entry named `acmeDeviceSerial=...+cn=LT-7101` changes only the attribute it names |
| GRP-16 | **Added (Batch P):** `MembershipEndDatesTest.approvingARequestOfSomeoneAddedSinceLeavesTheirMembershipAsItIs` | A request approved after an owner added the requester with a 20-day end date keeps that end date; one approved after a permanent addition adds none; the expiry run 6 days later removes no one |
| GRP-17 | **Changed (Batch P):** `GroupsTest.ownersManageTheirGroupsMembers` | Pages 2, 85,899,347 and 2,147,483,647 of a 3-member group answer 200 with no items and a total of 3 |
| GRP-19 | **Added (Batch P):** `groups/GovernancePropertiesTest.aSystemServingSeveralDirectoriesIsNamed` | A system two directories reach (one of them through the `*` default) is named with both; systems each reached by one directory are not, nor any with a single directory |
| MET-12 / MET-13 | **Added (Batch P):** `MetricsTest.valuesGivenInRangesAreCountedInFull`, `aScanTheDirectoryCutShortSaysHowManyEntriesWereRead` | With the embedded directory answering `member` in ranges, a group's members are all counted; a scan the directory stops after 4 entries reports 4, truncated, and says "Only the first 4 entries were analysed" |
| SEC-08 | **Added (Batch P):** `ErrorStatusTest` (2 cases) | A `text/plain` POST to a JSON endpoint answers 415; `?page=abc` answers 400 |
| SEC-11 | **Added (Batch P):** `SessionControlsTest.aSignInWhileTheLastSessionEndsStillCountsAgainstTheLimit`, `SharedStoreTest.simultaneousSignInsStayWithinTheSessionLimit` and `aUsersSessionsReadBackWithAllTheirAttributes` (PostgreSQL) | 3,000 rounds of a sign-in racing the end of the user's last session leave it counted; with the shared database and a limit of 1, four simultaneous sign-ins of one user, ten times, leave one session that works; four sessions of one user whose attributes were written in turns each read back with all of them |
| SEC-12 | **Added (Batch P):** `HelpersTest.filterPlaceholdersAreFilledInOnce` | A user name `{{dn}}` stays `{{dn}}` in the filter; values are escaped; a placeholder without a value stays |
| SEC-13 | **Added (Batch P):** `sso/SsoStateStoreTest.signInRequestsReadBackButOtherClassesDoNot` | An OpenID Connect request with PKCE reads back; a `PriorityQueue`, a `TreeMap`, a `SimpleGrantedAuthority` and a request holding a `TreeMap` read as absent |
| SEC-17 | **Added (Batch P):** `SessionControlsTest.anUnknownNameCostsTheDirectoryWorkOfAWrongPassword` | An unknown name and a wrong password each make one bind and get the same 401 body |
| BUILD-01 | CI | `npm audit --omit=dev --audit-level=high` exits 0 (**done in Batch A**) |
| JOB-07 | **Added (Batch A):** `SchedulingTest` | The task scheduler has 4 threads named `scheduling-*`, and a task blocked for 30 s does not stop another from running |
| SEC-05 | **Added (Batch H):** `SsoStateStoreTest` (5 cases), `SharedSsoStateStoreTest` (2, PostgreSQL) | 5,000 starts from one address on a store of 100 leave two other clients' requests (an IPv4 address and an IPv6 /64) in place, keep the flood's newest, and two new clients still get in; behind one shared address the oldest goes; expired requests go first; a request is taken once. With the shared database and two replicas, a flood of 400 on a cap of 50 leaves 50 rows and the other clients' requests, each taken once from either replica; a row written by a replica not yet upgraded (no owner) counts as one client and stays while another holds more. The old store refused every start once full (`FullException`, asserted by the old `SsoStateStoreTest`) |
| SEC-06 | **Added (Batch H):** `AuditTokensTest` (2 cases), `AuditLogTest.anAuditTokenExpiresAndStopsWhenItsCreatorIsNoLongerAnAdministrator`, `SsoOidcTest.providerGroupsGrantAdministratorOnlyThroughTheMapping` (extended); `web/src/components/__tests__/audit.test.tsx` | An expired token is refused; a token from before expiries gets 90 days, kept across a restart; 0 and 100,000 days are a 400; a pull works while the creator is an administrator and is a 401 with an `access.denied` event (`audit_token_owner_not_admin`) once they are removed from the administrators' group; an IdP-only administrator can't create one (403; old code: 201). The audit page shows the expiry and an Expired badge without Revoke |
| SEC-09 | **Added (Batch H):** `SsoOidcTest.aSignInInTheSameBrowserStartsACleanSession` | Alice signs on as an IdP administrator, Bob then signs in with a password in the same browser: a new session object, the old one invalidated, no IdP-administrator mark or other attribute left, the admin API refused, and `auth.session-expired` with `replaced-by-sign-in` (old code: the same session object) |
| SEC-10 | **Added (Batch H):** `X509AuthTest.anotherSitesPageCannotSignInWithTheCertificate` | `Sec-Fetch-Site: cross-site` or no header: no user, no session; `X-DSP-Request` or `Sec-Fetch-Site: same-origin`: signed in (old code: signed in cross-site) |
| SEC-16 | **Added (Batch H):** `ApiTokenAuditTest` (2 cases) | No token is made while the audit trail is read-only; a token whose audit event fails is revoked by `system` before the error is returned (old code: active) |
| ENT-05 / ENT-14 | **Added (Batch H):** `DirectoryOptionsTest.onlyThoseWhoCanSetAFieldListOrSearchItsDirectoryOptions`, `passwordAttributesCantBeListedOrSearched`; `ApiIntegrationTest.selfServiceUsersSeeOnlyTheOptionsOfTheirOwnEntry` (changed); `web/src/components/__tests__/fields.test.tsx` (2 cases) | A reader's list or search of a directory drop-down is a 403, his labels by value still answer, a static list still answers, a writer lists and searches. The linter reports `userPassword;x`, an OID in a template and `userPassword` as value attribute; a stored search on `userPassword` matches nothing; a definition with `userPassword` among its search attributes is a 400. The form asks only for labels of a field the user can't change (old form: the whole list too) |
| MET-15 | **Added (Batch H):** `JobsTest.aResultIsShownOnlyWhileItsDirectoriesCanStillBeRead`, `anAnalysisResultIsForAdministratorsOnly` | After Bob's grant is withdrawn, his finished job's result is a 403 and asking again computes the chart as refused instead of reusing it; an analysis job's result is a 403 to a non-administrator |
| GRP-18 | **Added (Batch H):** `GroupsTest.governedRequestsGoToTheGovernanceConsole` (extended) | A local user `governance` lists no decided requests after the console approved one (old code: 1) |
| SEC-07 | **Added (Batch I):** `X509RevocationTest.signInsWithOneCertificateShareOneCheck`, `aCrlIsDownloadedOnceForManyCertificates`, `anUndeterminedStatusAndAFailedResponderAreRemembered`; `RevocationFetcherTest.givesUpAtTheDeadline` | 8 concurrent checks of one certificate against a responder that takes 500 ms make 1 OCSP request (old code: 8); 6 certificates with one distribution point make 1 CRL download (old code: 6); a responder answering 500 is asked once for two checks of one certificate and one of another (old code: 2 requests for the two checks of one certificate, where the test stopped), and again once caching is off; a fetch past its deadline gives up within 3 s |
| SEC-14 | **Added (Batch I):** `RevocationFetcherTest.connectsToTheAddressItCheckedNotASecondLookups`, `loopbackOnlyWhereAllowed`, `followsRedirectsOnlyOnTheSameHost`, `readsChunkedAnswersWithinTheLimit`; `X509RevocationTest.certificatesResponderOnLoopbackOnlyWhenAllowed` | A name that rebinds to the metadata address after its first lookup is looked up once and the request reaches the address checked, with the host asked for in `Host`; a certificate's responder on loopback is not asked (401, failing closed) unless its host is listed, while the configured responder is; a redirect to another host is refused (old code: followed) |
| HOOK-05 | **Added (Batch I):** `WebhooksTest.everyCloudMetadataAndCredentialAddressIsRefusedEvenWhenAllowListed`, `savingAWebhookDoesNotWaitForeverOnANameServer` | 11 metadata addresses, IPv4-mapped and NAT64 forms included, are refused even for an allow-listed host; saving a webhook whose name server hangs answers 400 within 15 s |
| GRP-20 | **Added (Batch I):** `GovernanceClientTest` (5 cases), `GovernancePropertiesTest` (3 cases) | An answer over 256 KB (chunked or declared) fails the call unread; the console's error text and network errors never reach the message shown; an accepted request without a usable id is a 502, not a crash; state and detail are cut; the token isn't sent over http to a host other than loopback; start-up is refused for an http console unless allowed; a token file is read again only when it changes |
| GRP-21 | **Added (Batch I):** `GroupsTest.ownersAddOnlyPeopleAndSeeOnlyPeoplesNames`, `MemberLookupTest.onlyPeopleAreReadByDn` | An owner's add of a group, a non-person entry, a container, the base or a missing DN is refused (400) and nothing is added; a member that isn't a person is listed and exported by its RDN, without its display name or mail |
| LIC-05 | **Added (Batch I):** `LicenseUploadLimitTest` (2 cases); `LicenseModesTest` (extended) | A declared 10 GiB upload is refused (413) without reading the body; an endless body is read 64 KB + 1 bytes, then refused; a 100 KB text or file upload is refused with `license_refused` |
| HOOK-03 (Batch F follow-up) | Existing `SharedStoreTest.aDeadReceiverIsBackedOffAsAWholeWithTheSharedOutbox` (PostgreSQL); `WebhookRuns.claimSkipsAndPostponeMoves` updated | With the shared outbox, a dead receiver's waiting deliveries come due with the one tried, so its back-off grows (failed on `be37486`) |
| DB-01 | **Added (Batch J):** `DatabaseTimeoutsTest` (9 cases, PostgreSQL), with `BlackHoleProxy` | Every pooled connection has `statement_timeout` 30 s, `idle_in_transaction_session_timeout` 1 min, keepalives 30/10/3, `tcp_user_timeout` 60 s, a 45 s network timeout and a 60 s leak threshold; settings in the URL win; `0` turns them off; a statement past the timeout is cancelled and the connection reused; an idle transaction is ended; a connection that stops answering fails its statement in 14–30 s (1 s statement timeout) |
| CLU-03 | **Added (Batch J):** `DatabaseTimeoutsTest.theLeaderUsesItsOwnConnectionWithTheSameSettings`, `stoppingTheLeaderDoesNotWaitForADatabaseThatStoppedAnswering`; lock release measured with `iptables` (REMEDIATION_PLAN, Batch J) | The leader's lock is on an unpooled connection with the keepalives and is gone after `stop()`; `stop()` returns within 5 s while the database doesn't answer |
| DB-04 | **Added (Batch J):** `DatabaseTimeoutsTest.aWarningWhenTheServerIsNotVerified` | A remote host without `sslmode=verify-full` gets the startup warning; local hosts and `verify-full` don't |
| JOB-01 | **Added (Batch J):** `SharedStoreTest.aSlowWriteOfTheSharedJobsTableHoldsUpNoStatusRead` (PostgreSQL); `jobsShowAndCancelFromAnotherReplica` extended | While the write of an ending job waits for its row (locked by another session), the job list, its status, the target list and a new job each answer within 1 s; a status read on another replica carries no result, the result read does |
| CLU-01 | **Added (Batch J):** `SharedReadsTest` (9 cases), with `GatedDocuments` | A shared list and the configuration are read within 1 s while another reader's check or a change is stalled; 1,000 reads within the refresh interval make no database check; a check that answers late doesn't undo a change made meanwhile; a document removed and created again is read again |
| LIC-02 / LIC-03 | **Added (Batch J):** `LicensingRecheckTest` (5 cases) | 1,000 requests within the interval ask the license library once; a stale check runs once in the background while 200 requests get the last answer within 1 s each; a failed check is not repeated within the interval; an upload is in force at once; `0s` checks on every request |
| SEC-15 / AUD-18 | **Added (Batch J):** `AuditTokensConcurrencyTest` (4 cases) | A pull answers within 1 s while a token is being made or another request's check is stalled; 500 wrong tokens and 500 pulls make no database check and one last-use write; a revocation on another replica takes effect within the refresh interval; tokens removed and created again are read again |
| AUD-08 | **Added (Batch J):** `SharedAuditAppendTest` (2 cases, PostgreSQL) | With the chain's lock held by another session, 10 concurrent appends hold 1 pool connection and all succeed once it is released, the chain intact; a lock held too long fails the append with a lock timeout in 4–15 s |
| CLU-02 | **Added (Batch K):** `UnknownFieldsTest` (8 cases), `MixedVersionWritesTest` (4 cases), `AuditTokensConcurrencyTest.aRevocationOnAnOlderReplicaKeepsTheNewerReleasesFields` | An older release's edit of the shared configuration, a shared list and the audit tokens keeps the fields it doesn't read, at any depth and with list elements matched by key; a field it reads under another name is not copied back; a configuration in a newer format is read but a change is refused with 409 `configuration_newer` (shared and file mode). On the code before Batch K, 5 of these failed |
| AUD-13 | **Added (Batch K):** `SharedImportResumeTest` (5 cases, PostgreSQL), `AuditPreparationTest` | An import stopped after 12,345 of 25,000 events carries on after them; no replica stores an event while an import is under way; a partial copy of other files is not carried on; the audit log is ready only after its files are imported; original-format files are converted by the startup task, a month at a time, and nothing is stored before. Startup measured with 2,000,000 events (REMEDIATION_PLAN, Batch K) |
| AUD-14 | **Added (Batch K):** `AuditOutputsTest.eachPodWritesAnAuditFileOfItsOwn`; Helm render | `{host}` becomes the host name, with unsafe characters replaced; the chart refuses a shared audit file without `{host}` when two API pods can run at once |
| INF-05 | **Checked (Batch K):** Helm render and lint; a local nginx stopped with `SIGTERM` and `SIGQUIT` during a slow request | `preStop` `sleep 5` and grace periods of 45 s and 40 s by default; a grace period at or below the sleep is refused. With `SIGQUIT` the request in flight gets its answer (`SIGTERM` closes it) |
| INF-04 | **Checked (Batch L):** a small JVM program run with and without the flag; Helm render and lint; `systemd-analyze verify` on the unit | A worker thread that fills a 32 MB heap: without `-XX:+ExitOnOutOfMemoryError` the thread dies and the JVM goes on (exit 0); with it the JVM stops at once (exit 3). The chart adds the flag unless `api.javaOpts` mentions `OutOfMemoryError`; the unit has it and `MemoryMax=90%` |
| Java dependencies (item 4.5) | **Checked (Batch L):** the new workflow's commands run here with the pinned Trivy 0.75.0; `actionlint` 1.7.7 with shellcheck on all workflows | The jar's 145 Java packages are found and the scan passes (no known vulnerability); a stand-in jar declaring `jackson-databind` 2.9.8 fails it (exit 1, 53 HIGH and CRITICAL). All three workflows lint clean |
| DB-02 | **Added (Batch Q):** `SharedStoreTest.theJobQueriesEveryReplicaRunsEveryTwoSecondsUseAnIndex` (PostgreSQL) | With sequential scans turned off for the session, `EXPLAIN` of the heartbeat, cancel-request, stale-job and retention queries shows an index scan; without `V16` it shows a sequential scan |
| DB-03 | **Added (Batch Q):** `integration/SharedRateLimitTest.aRefusedKeyIsRefusedWithoutTheDatabaseUntilItHasATokenAgain` (PostgreSQL) | The first refusal runs one statement and the next 1,000 none; another replica learns of the refusal from the database once; a changed limit is asked again; once the bucket has a token, the request is asked and allowed |
| JOB-08 | **Added (Batch Q):** `SharedStoreTest.aUsersJobLimitHoldsAcrossReplicas` (PostgreSQL) | With 2 foreground jobs on one replica and 3 background jobs on another, a 6th is refused with 429; of 10 simultaneous starts, 5 on each replica, between 1 and 5 are admitted, the rest refused, and the active rows are exactly the admitted jobs |
| GRP-22 | **Added (Batch Q):** `GroupsTest.decidingManyRequestsAtOnceReadsTheOwnersOnce` | Deciding 10 requests at once reads the group's owners once (10 times before) |
| MET-10 / ENT-19 | **Added (Batch Q):** `MetricsEngineTest.theSizesKeptForProgressAreBounded` | After 1,051 different filters, 1,000 sizes are kept (1,051 before) |
| MET-16 | **Added (Batch Q):** `MetricsEngineTest.aScanStopsOnceEveryWidgetHasFailed` | With 1,500 entries and a pattern that fails on each, at most 1,000 entries reach the charts (1,508 before; 500 after) |
| ANA-05 | **Added (Batch Q):** `analysis/SharedAnalysisResultStoreTest` (PostgreSQL) | Two saves read no content (2 before); the first load reads it once, five more none; a save on another replica makes the next load read it once; a delete there makes it null |
| ENT-13 | **Added (Batch Q):** `SchemaReadRetryTest` | A schema read that fails is not tried again by 20 more requests (21 reads before); it is tried after 61 s and at once on an administrator's refresh; readable again, it is used |
| ENT-17 | **Added (Batch Q):** `service/PermissionServiceTest` (3 cases), `SelfMatchTakeoverTest.theOverviewReadsTheUsersOwnEntryOnce` | Normalized DNs compare as `Dns.equal` does on 14 × 14 awkward DNs; group and user grants match as before, a subject that isn't a DN matches nothing; the kept DNs stay at or under 20,000. The overview reads the user's entry once for three definitions matched by attributes (3 times before) |
| AUD-19 | **Added (Batch Q):** `audit/AuditOutputsTest.hecBatchesShareOneConnection`, `insecureTlsBatchesShareOneConnectionToo` | 5 plain batches arrive on one connection (already so before); 3 batches over TLS with `insecure` arrive on one connection (3 before) |
| FE-10 | **Added (Batch R):** `web/src/components/__tests__/url-search.test.tsx` (2 cases) | The directory list's search box shows the URL's search after Back, empties after the sidebar's link to the same directory, and typing then searches for what was typed alone; the audit log's actor and target follow a link, and typing another filter doesn't bring the old actor back. A sidebar link to the audit log clears all its filters |
| FE-09 | **Added (Batch R):** `web/src/components/__tests__/create-navigation.test.tsx` | Saving a new directory definition opens its editor with the name filled in, never "Definition not found", while the list is being read again (that read held until the test releases it) |
| FE-15 / FE-17 | **Added (Batch R):** `web/src/components/__tests__/error-states.test.tsx` (5 cases) | A 503 reading a group shows the server's message and *Try again*, not "Group not found"; trying again on a 404 shows "Group not found". Page 5 of 30 entries says "Nothing on this page" and goes to page 2; page 3 of none goes to page 1 and the ordinary empty state. Copying a DN: copied, refused and without a clipboard each give a message; a refused copy of the installation id too |
| FE-11 | **Added (Batch R):** `web/src/components/__tests__/schema-filter.test.tsx` (passes before and after: it checks behaviour, not speed; speed is B-13) | Lists sorted by name; the filter matches names in any case, OIDs and descriptions, applies to the open tab and carries over to the other; "No matches."; the source filter; choosing a row shows it |
| FE-14 | **Added (Batch R):** `web/src/components/__tests__/dashboard-preview.test.tsx` | Two moves in the dashboard editor change the order and keep the results with no new evaluation request (one before); duplicating a chart sends exactly one, for 4 charts |
| INF-06 | **Added (Batch S):** `A11yDemoServerTest` | The demo server's data folder is a fresh temporary folder, not `backend/data`, when no `DATA_DIR` is set; a `--portal.data-dir` given is kept |
| INF-07 / INF-08 | **Added (Batch S):** `TransferTest.importedEntriesNameTheRequestAndFailedRowsAreAWarning` | A CSV import run as a job: the imported entry's `entry.create` has the request's user agent, address, request id and session, the same as `data.imported`; one bad row of two makes `data.imported` a warning, "1 of 2 rows failed", outcome success; a clean import is not a warning |
| MET-17 | **Added (Batch S):** `MetricsEngineTest.aConfigurationChangeIsNotAnsweredFromTheCache`, `aFirstSchemaReadIsNotAConfigurationChange` | A directory change is still answered from the cache (0); after an attribute type is added to the schema, the same chart counts 1. A schema read into an empty cache leaves the configuration's change count as it was; reading it again on request adds one (`JobsTest`'s reuse of a finished chart job depends on it) |
| ANA-10 | **Added (Batch S):** `TopFindingsTest`, `analysis/TopIssuesTest` | With room for 2 findings, the error found last (carol) is kept over warnings found first; the same findings are kept in any order |
| HOOK-07 | **Added (Batch S):** `webhooks/WebhookRetryTest`, `WebhookThroughputTest.retriesOfDeliveriesThatFailedTogetherAreSpreadOut` | A retry is never before its step and at most a fifth after it; 12 deliveries that failed together are due again over more than 1 s |
| AUD-22 | **Added (Batch S):** `AuditPullPrunedTest` (its own context) | A pull whose cursor is before the pruned point gets `X-Audit-Pruned-Through`, also in JSON from the start; one after it, or at the head, gets none |
| SEC-18 (4, 6) | **Changed (Batch S):** `AuditLogTest.pullApiServesEventsAfterACursorToValidTokensOnly`, `service/LoginThrottleTest`, `SharedStoreTest` | Any other path or method under `/api/audit/` with a token is 403, `HEAD /api/audit/events` is 200; the throttle tests use `recordFailure`'s count instead of the removed `locked` |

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
| B-2 | Audited write throughput | 16 threads of `PUT /api/directories/def-staff/entry?dn=…` toggling `title` for 60 s; sign-in latency sampled in parallel | Not measured (time) | Throughput at least the baseline after 4.2; sign-in p95 under load recorded before and after. **After Batch M (measured on the store, not over HTTP):** a small program in package `com.winllc.dsp.audit`, compiled with `javac` against `target/classes` of the old and the new code, appends `auth.login` events to a new `FileAuditStore` from 1, 4 and 16 threads for 5 s each. On this container's ext4 disk, 16 threads: old 7,212 events/s with p99 92.68 ms, new 21,962 and 22,656 events/s with p99 1.77 and 1.60 ms (1 thread: 7,034 → 8,415 / 8,278). With each sync replaced by a 2 ms sleep, as a model of network storage (the old code's `writeLine`, the new code's `sync`): 16 threads, old 387 events/s with p99 1,652 ms, new 3,375 and 3,297 events/s with p99 6.36 and 8.43 ms. The integrity check passed after every run. The HTTP scenario and sign-in latency under it were not run |
| B-3 | Audit search vs history size | Generate 30k, 300k and 1M events (CSV import, or a synthetic JSONL generator that respects the hash chain); `GET /api/admin/audit?page=1&pageSize=50` and `q=` | 792 ms at 12.6k; 1,708 ms at 27.7k (linear) | Newest-page p95 under 300 ms at 1M events (2.9). **After Batch C (measured at 20,184 events):** newest page 35 ms with `exactTotal=false` (as the UI asks), 1,063 ms with the exact count; a filter matching 1 event 870 ms; free text 958 ms. Not measured at 1M events |
| B-4 | Large group save | Group with 5,000 DN members, change one member, time the PUT; count searches with an operation interceptor | Not measured | At most 10 LDAP searches per 1000 DNs; latency recorded before and after. **After Batch D (in tests, embedded directory):** 702 DN values validated in 7 searches (old code: 700); 913 DNs read in 13 (old: 910). The PUT of a 5,000-member group was not timed. **Before and after Batch Q (a temporary test, embedded directory, 5,000 DN members, medians of 20 after 3 warm-ups, two runs each):** adding one member and removing one took 66.7 and 63.4 ms before, 42.1 and 50.5 ms after; a members page took 3.6–6.5 ms either way; deciding 50 requests at once took 151 and 143 ms (reject, 50 owner searches) and 1,340 and 1,033 ms (approve, 200 searches) before, 108 and 124 ms (1 search) and 786 and 723 ms (151 searches) after |
| B-5 | Group search with a slow console | Governance stub (`python3 -m http.server` subclass that sleeps 15 s); `GET /api/groups?q=a` | Not measured | Under 3 s. **After Batch D (measured in `GroupSearchTest`, a JDK `HttpServer` stub holding each request 15 s):** 1,535 ms, then 8 and 6 ms (old code: 40.06 s and 40.04 s) |
| B-6 | Membership end dates (file mode) | Seed 20k end-date records; add 1,000 members with end dates | Not measured | Under 1 s, with identical stored results. **Before and after Batch O (met; a temporary test calling the store, local disk and a local PostgreSQL 16; 20,000 records in 16 groups; one run before, three after):** file, adding 1,000 records 37,185 ms before, 150–191 ms after; clearing 1,000 members of a 1,000-member group 45,962 ms before, 54–65 ms after; clearing 5,000 members of a 5,000-member group 156,500 ms before, 60–72 ms after, with 15,000 records left both times; finding one record 22 ms before, 25–28 ms after (the first lookup after a change rebuilds the index's maps), and a group's 1,000 records 21 ms before, 0.2–0.5 ms after. Database: adding 1,000 129 ms before, 30–41 ms after; clearing 1,000 113 ms before, 12–18 ms after; clearing 5,000 601 ms before, 42–53 ms after. Access requests with the database, 5,050 kept (5,000 closed, 2.37 MB as a document): 20 adds 1,948 ms before, 84–101 ms after; 20 decisions 1,530 ms before, 63–78 ms after; 100 reads of the 50 open requests 25 ms before (from memory), 39–76 ms after (a query each); the first start 34 ms before, 166–173 ms after, as it imports the document once |
| B-7 | Webhook fan-out | One enabled webhook to a local receiver; bulk-change 2,500 adds + 2,500 removes on a 5k group; measure the audit append hold time (JFR `jdk.JavaMonitorWait` / lock events) and sign-in latency on a second session | Not measured | Diff under 200 ms; sign-in p95 unaffected. **After Batch C:** the diff alone measured in `WebhookMemberDiffTest` (71 ms for 10k vs 10k; old algorithm 3.3 s for 1k vs 1k, 48.5 s for 4k vs 4k). The end-to-end fan-out was not run |
| B-7b | Webhook drain | 10k pending deliveries to a local receiver | Not measured | Drain time recorded; no file-outbox drops. **After Batch F (file outbox, local HTTPS receiver answering at once, 4 CPUs, single runs):** 10,000 waiting deliveries all sent in 36.9 s; 300 in 5.5 s (old code: 99 in 25 s); 20,000 enqueued one change at a time all accepted (old: 10,000). Three webhooks answering in 300 ms, 9 deliveries: one run of 1.1 s (old: 3.3 s) |
| B-8 | Analysis memory | 30 consecutive quality or compare runs on 100k entries; heap after GC (`jcmd <pid> GC.heap_info`) | Not measured | Post-GC heap bounded (does not grow with run count). **After Batch F (embedded directory, 1,000 groups of 500 members per source, a temporary test that samples the heap after a full GC every 20 ms):** peak held during a 500,000-reference member check 17 MiB (old code: 58 MiB); during a comparison of 2 × 500,000 member values 15 MiB (old: 93 MiB); after 30 draft runs of 50,000 findings 34 MiB (old: 460 MiB); after 30 saved runs no measurable growth (old: 460 MiB). Not run at 100k entries |
| B-9 | Frontend load | Playwright: cold load of `/` and `/admin/audit`, network throttled to "Fast 3G" and CPU 4×; record `PerformanceNavigationTiming`, LCP (`PerformanceObserver`) and JS transfer size. Lighthouse if available: `npx lighthouse http://localhost:8080 --preset=desktop --output=json` | Single 188 kB gzip JS chunk; 10–12 API GETs per load; `/admin/audit` network idle 2.2 s | Non-admin initial JS reduced (measure); no duplicate `/api/info` or `/api/license`. **Before and after Batch N (measured):** Chromium through a real nginx 1.24 with the container's template, cold and signed in, with Lighthouse's mobile throttling through DevTools (562.5 ms round trip, 1.47 Mbit/s down, CPU 4×; not "Fast 3G"), medians of 5 runs. Home page as a user: JS 230.0 → 149.4 kB on the network, first paint 3,944 → 3,524 ms, ready 4,528 → 4,102 ms. A directory: JS the same, largest paint 4,576 → 4,160 ms, ready 5,122 → 4,709 ms. `/admin/audit` as an administrator: JS 230.0 → 156.1 kB, first paint 4,024 → 3,552 ms, largest paint 4,024 → 4,236 ms, ready 4,612 → 4,869 ms (its chunk is one more round trip). 8, 10 and 10 API calls, unchanged; `/api/info` and `/api/license` once each on the home page. After a release, a returning browser fetched only `index.html` and the 39.4 kB main script. Script: §3.4 |
| B-10 | Metrics hostile input | Section 2 MET-01 test via API (4 hostile + 1 benign) | Benign job stays `queued` for over 15 s; 4 threads at about 90–100% CPU | Benign job completes; hostile requests refused or bounded. **After Batch B (measured):** each hostile widget refused in 7–78 ms ("Repetition counts above 1000 are not allowed"); the benign count answered in 15 ms; the server process at 0.0% CPU afterwards. `(?:(?:\z){1000}){1000}`, chained `(?:$\|$)` groups and `(a*)*b` were refused too |
| B-11 | Anonymous flood | 500 anonymous `POST /api/x<i>` without `X-DSP-Request`; count new audit lines | +500 lines (380,390 bytes) in 1.21 s | At most 2 lines |
| B-12 | Sign-in flood | 300 distinct-username logins, then 200 for one username; count audit lines and throttle map size | +300 and +201 audit lines | Limited by the token bucket; audit lines bounded per key per window. **After Batch B (measured, limit 30/min):** 300 distinct names: 30 × 401 and 270 × 429 (`Retry-After: 2`), +31 audit lines in 0.99 s. 200 for one name: 1 × 401 and 199 × 429, +1 line. When the 60 s window closed: 1 collapsed `auth.login` event with `count` 468 |
| B-13 | Schema filter typing (FE-11) | Section 3.5: Playwright, production build, the demo directory's schema copied up to 1,500 attribute types and 280 object classes, CPU 4×, 8 keys typed at 120 ms each on the *Attribute types* tab; Event Timing per interaction | Not measured in the audit. **Before Batch R (6 runs):** keystroke median 96, 104, 96, then 96, 104, 80 ms; slowest 232, 208, 216, then 144, 224, 312 ms; long tasks 592, 557, 562, then 509, 698, 574 ms; list final 37–83 ms after the last key | A keystroke's median under 50 ms and the slowest under 150 ms, with the final list no later than before. **After Batch R (partly met, 9 runs):** median 32, 40, 40; 56, 56, 40; 48, 72, 32 ms (under 50 in 6 of 9); slowest 120, 112, 96; 136, 200, 88; 88, 160, 112 ms (under 150 in 7 of 9); long tasks 0–280 ms; list final 42–72 ms after the last key. The second set alternated old and new builds; the third used the script in section 3.5 as written. Run-to-run spread is large: compare sets measured together |

### 3.4 B-9 first-load script (Batch N)

Serve the built client (`npm run build -w web`) with the web tier's nginx template, either the web image or a local nginx with `web/nginx/templates/default.conf.template` rendered by `web/nginx/entrypoint.sh` (`API_URL` pointing at the demo server, `WEB_SIGN_IN_LIMIT_PER_MINUTE=0` so repeated sign-ins aren't limited). Then run `node b9.cjs <label> 5 http://localhost:8080` with `DSP_DEMO_PASSWORD` set to the demo users' password (see `ldap/EmbeddedDirectory.java`). Each run is a new browser context, so every load is cold.

```js
// b9.cjs: cold, signed-in first load with Lighthouse's mobile throttling, medians of N runs.
const { chromium } = require('playwright');
const [label, runs = 5, base = 'http://localhost:8080'] = process.argv.slice(2);
const scenarios = [['user /', 'alice', '/'], ['user /d/staff', 'alice', '/d/staff'], ['admin /admin/audit', 'admin', '/admin/audit']];
const median = (xs) => { const s = [...xs].sort((a, b) => a - b), m = s.length >> 1; return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2; };
(async () => {
  const browser = await chromium.launch();
  for (const [name, user, path] of scenarios) {
    const rows = [];
    for (let i = 0; i < Number(runs); i++) {
      const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
      const login = await context.request.post(base + '/api/auth/login', { headers: { 'X-DSP-Request': '1' }, data: { username: user, password: process.env.DSP_DEMO_PASSWORD } });
      if (!login.ok()) throw new Error('login ' + login.status());
      const page = await context.newPage();
      const cdp = await context.newCDPSession(page);
      await cdp.send('Network.enable');
      await cdp.send('Network.emulateNetworkConditions', { offline: false, latency: 562.5, downloadThroughput: (1474.56 * 1024) / 8, uploadThroughput: (675 * 1024) / 8 });
      await cdp.send('Emulation.setCPUThrottlingRate', { rate: 4 });
      let transferred = 0;
      cdp.on('Network.loadingFinished', (e) => { transferred += e.encodedDataLength; });
      await page.goto(base + path, { timeout: 120_000 });
      await page.locator('main h1').first().waitFor({ timeout: 120_000 });   // the page's heading is shown
      await page.waitForFunction(() => !document.querySelector('.loading-block'), null, { timeout: 120_000 });
      const ready = await page.evaluate(() => performance.now());
      await page.waitForLoadState('networkidle', { timeout: 120_000 });
      const m = await page.evaluate(() => new Promise((resolve) => {
        const res = performance.getEntriesByType('resource'), js = res.filter((r) => r.name.endsWith('.js'));
        new PerformanceObserver((list) => { const e = list.getEntries(); resolve({
          lcp: e[e.length - 1].startTime, fcp: performance.getEntriesByName('first-contentful-paint')[0].startTime,
          jsFiles: js.length, jsBytes: js.reduce((a, r) => a + r.transferSize, 0), api: res.filter((r) => r.name.includes('/api/')).length,
        }); }).observe({ type: 'largest-contentful-paint', buffered: true });
      }));
      rows.push({ ...m, ready, transferred });
      await context.close();
    }
    const pick = (k) => median(rows.map((r) => r[k]));
    console.log(JSON.stringify({ label, name, jsFiles: pick('jsFiles'), jsKB: pick('jsBytes') / 1000, totalKB: pick('transferred') / 1000,
      apiCalls: pick('api'), fcpMs: Math.round(pick('fcp')), lcpMs: Math.round(pick('lcp')), readyMs: Math.round(pick('ready')) }));
  }
  await browser.close();
})();
```

For the release scenarios of Batch N, build the client twice with a visible string changed in between, serve the first build, open a page, replace the served files with the second build, then click a link to an administration page (the tab should reload once at that address) or load the page again in the same context (only the changed files should be fetched; check nginx's access log).

### 3.5 B-13 schema filter script (Batch R)

Build the client (`npm run build -w web`), serve it with `npx vite preview --port 8080` (it forwards `/api` to the demo server on 3001), and run `node schema-typing.cjs http://localhost:8080 <label>` with `DSP_DEMO_PASSWORD` set as for B-9. To compare two versions, build each with `--outDir` to its own folder and serve them side by side with `vite preview --outDir <folder> --port <port>`.

```js
// schema-typing.cjs: typing in the schema filter with an Active Directory-sized schema, CPU 4x.
const { chromium } = require('playwright');
const [base, label] = process.argv.slice(2);
function inflate(body) { // copies of the demo schema's entries under new names, up to the target sizes
  const grow = (list, target, prefix) => {
    const seed = list.slice();
    for (let i = 0; list.length < target; i++) {
      const src = seed[i % seed.length];
      list.push({ ...src, oid: `${src.oid}.9${i}`, names: [`${prefix}${i}${src.names[0]}`], source: 'server' });
    }
  };
  grow(body.merged.attributeTypes, 1500, 'msExch');
  grow(body.merged.objectClasses, 280, 'msDS');
  return body;
}
(async () => {
  const browser = await chromium.launch();
  const page = await browser.newPage({ viewport: { width: 1400, height: 900 } });
  await page.route('**/api/admin/schema', async (route) => {
    const res = await route.fetch();
    await route.fulfill({ response: res, json: inflate(await res.json()) });
  });
  await page.goto(`${base}/login`);
  await page.getByLabel('Username').fill('admin');
  await page.getByLabel('Password').fill(process.env.DSP_DEMO_PASSWORD);
  await page.getByRole('button', { name: 'Sign in', exact: true }).click();
  await page.getByRole('navigation').first().waitFor();
  await page.goto(`${base}/admin/schema`);
  await page.getByRole('tab', { name: /Attribute types/ }).click();
  await page.getByRole('region', { name: 'Attribute types' }).locator('tbody tr').nth(1000).waitFor({ state: 'attached' });
  const cdp = await page.context().newCDPSession(page);
  await cdp.send('Emulation.setCPUThrottlingRate', { rate: 4 });
  await page.evaluate(() => {
    window.__events = []; window.__long = 0;
    new PerformanceObserver((l) => { for (const e of l.getEntries()) if (e.interactionId) window.__events.push([e.interactionId, e.duration]); })
      .observe({ type: 'event', durationThreshold: 16 });
    new PerformanceObserver((l) => { for (const e of l.getEntries()) window.__long += e.duration; }).observe({ type: 'longtask' });
  });
  await page.getByLabel('Filter schema').click();
  const text = 'msexch12';
  await page.keyboard.type(text, { delay: 120 });
  const typed = Date.now();
  await page.waitForFunction((f) => {
    const names = [...document.querySelectorAll('[aria-label="Attribute types"] tbody tr td:first-child strong')].map((n) => n.textContent.toLowerCase());
    return names.length > 0 && names.every((n) => n.includes(f));
  }, text, { polling: 16, timeout: 60000 });
  const settled = Date.now() - typed;
  await page.waitForTimeout(500);
  const { events, long } = await page.evaluate(() => ({ events: window.__events, long: window.__long }));
  const byId = new Map();
  for (const [id, d] of events) byId.set(id, Math.max(byId.get(id) || 0, d));
  const d = [...byId.values()].sort((a, b) => a - b);
  console.log(JSON.stringify({ label, medianMs: d[d.length >> 1], maxMs: d.at(-1), longTaskMs: Math.round(long), settleAfterLastKeyMs: settled }));
  await browser.close();
})();
```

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
| PostgreSQL (Docker / Testcontainers, or a server of your own) | The PostgreSQL tests (65 after Batch M); shared-mode findings (DB-01, DB-02, CLU-*, AUD-03, AUD-08, AUD-15, JOB-01/04, LIC-03) | Run `./mvnw -B test` on a CI runner with Docker, or, without Docker, point the tests at a PostgreSQL server they may create databases on: `DSP_TEST_DATABASE_URL=jdbc:postgresql://127.0.0.1:5432/postgres DSP_TEST_DATABASE_USERNAME=… DSP_TEST_DATABASE_PASSWORD=… ./mvnw -B test` (Batch H ran them this way against a throwaway local cluster). For fault tests, use Toxiproxy (`ghcr.io/shopify/toxiproxy`) between the app and PostgreSQL; Batch J's `DatabaseTimeoutsTest` uses a small in-test proxy (`BlackHoleProxy`) for a database that stops answering, and `iptables` for a host that vanishes |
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

## 7. Second pass (2026-12-22, revision `2d1cf59`, release `v0.0.15`)

Sections 1 to 6 describe the first pass and the tests its batches added. This section covers the second audit pass: the baseline on the merged code, what a dedicated reviewer found in the test suite itself, the regression tests the new findings need, the harness, and runnable reproductions for the Critical and High findings.

### 7.1 Baseline on `2d1cf59`

| Check | Command | Result |
|---|---|---|
| Backend tests, including the PostgreSQL tests | `DSP_TEST_DATABASE_URL=jdbc:postgresql://127.0.0.1:55432/postgres DSP_TEST_DATABASE_USERNAME=… DSP_TEST_DATABASE_PASSWORD=… ./mvnw -B -o test` (local PostgreSQL 16, no Docker) | 879 run, 0 failures, 0 errors, 1 skipped by design |
| Web typecheck | `npm run typecheck -w web` | pass |
| Web unit tests | `npm test -w web` | 219 pass |
| Production build | `npm run build -w web` | pass; entry 141.71 kB (39.37 kB gzip), vendor 297.70 kB (92.98 kB gzip), hooks 49.35 kB (15.88 kB gzip), CSS 48.99 kB (10.41 kB gzip) |
| Runtime dependency advisories | `npm audit --omit=dev --audit-level=high` | 0 |
| All npm advisories | `npm audit` | 3, development-only (P2-BUILD-01) |
| Accessibility suite, Helm lint | not repeated by the lead; the deployment reviewer ran `helm lint` and `helm template` with the default values and all 11 CI value files (exit 0) | |

No test failed before this pass and none was changed by it. The reviewer's finding P2-TEST-06 predicts an intermittent failure (an exact count that depends on a thread race, about 1 run in 5 on a memory-backed file system); it did not occur in the lead's run.

### 7.2 Findings about the test suite

A reviewer read the test infrastructure in full, about half of the tests added since the first audit, and searched all 158 backend test files and the web tests by pattern. The older large test classes were not read (listed in AUDIT_COVERAGE, second pass).

| ID | Finding | Severity | Confidence | Against the first audit | Effort |
|---|---|---|---|---|---|
| P2-TEST-01 | The PostgreSQL and multi-replica tests skip silently when Docker cannot be used, and CI does not notice | Medium | Confirmed | First-pass gap | S |
| P2-TEST-02 | `theTokenIsNotSentOverHttpToAnotherHost` passes whether or not the guard exists | Medium | Confirmed | Fix incomplete (GRP-20) | S |
| P2-TEST-03 | Audit-output checks share one JVM-wide logger and one file across every test context; the CI patch works around it, and positive checks can be satisfied by an earlier test | Medium | High confidence | New (commit `a7fd2e9`) | S |
| P2-TEST-13 | Coverage gaps that matter (searched for, not found) | Medium | High confidence | First-pass gap | M |
| P2-TEST-04 | The AUD-01 regression test can pass with the old blocking code, and its two guards do not measure what they say | Low | High confidence | Fix incomplete (AUD-01, test adequacy) | S |
| P2-TEST-05 | Shared-database test contexts are never closed: about 88 server connections held to the end of the run, against a limit of 100 in CI; the two PostgreSQL paths differ; databases and temp files are never removed | Low | Confirmed | New | S |
| P2-TEST-06 | `aBlockedOutputHoldsNothingUp` asserts an exact count that depends on a thread race (fails about one run in five where the temp directory is tmpfs) | Low | Confirmed | New (test for AUD-09) | S |
| P2-TEST-07 | `aPatternTooDeepForTheValueFailsAsALimit` depends on the thread stack size and on JIT state | Low | Confirmed | New (test for MET-01) | S |
| P2-TEST-08 | Assertions that sit inside a loop or an `if` and are skipped when the collection is empty or the condition is false | Low | High confidence | First-pass gap | S |
| P2-TEST-09 | Wall-clock bounds with little margin, and waits used as synchronization | Low | High confidence | New and first-pass gap | S |
| P2-TEST-10 | Singletons of the shared Spring context are left modified after a test | Low | High confidence | New | S |
| P2-TEST-11 | The hand-written stand-ins have no recorded contract to be checked against | Low | High confidence | First-pass gap | S–M |
| P2-TEST-12 | The accessibility run can scan a page whose data failed to load, and leaves 8 routes unscanned | Low | High confidence | First-pass gap | M |
| P2-TEST-14 | No test timeout, one JVM, never-stopped helper threads | Informational | High confidence | First-pass gap | S |

The two that matter most: with Docker unusable in CI, the PostgreSQL and multi-replica tests skip and the build stays green (P2-TEST-01), and one security regression test cannot fail (P2-TEST-02). Both mean a fix can be recorded as verified when it was not.

### 7.3 Regression tests for the second-pass findings

Every finding in the reports ends with its own regression test or measurement. The Critical and High ones, in the order the plan fixes them:

| Finding | Regression test (fails on `2d1cf59`) | Where |
|---|---|---|
| P2-JOB-01 | An entry with 3,000 values of an attribute, charted as a breakdown of that attribute split by itself with the heap capped at 256 MB: the chart finishes with a warning or is refused with 400, the aggregator holds at most its cell budget, and the test JVM does not run out of memory | `metrics/AggregatorBudgetTest` (new) |
| P2-JOB-02 | 48 widgets that differ only in `limit`, `sort` or `includeMissing` share one aggregator; a job that exceeds its cell budget fails those charts with a message and the others finish | `MetricsEngineTest` |
| P2-SEC-01 | The corpus of `SafeRegexTest` gains: a lookbehind inside a lookbehind, inside a lookahead, and a lookbehind without a fixed width, each refused at compile time; 29 un-nested bounded lookbehinds in a row stay within the 50 ms budget on 4,096 characters or are refused; a fixed-width lookbehind such as `(?<=\d{3})-` is still accepted | `util/SafeRegexTest`, `metrics/ValueTransformBudgetTest` |
| P2-SEC-02 | For each of `/%61pi/auth/logout`, `/a%70i/admin/license`, `/%61pi/auth/x509`: a POST without `X-DSP-Request` answers 403; a session past its absolute limit is refused on an encoded path; the SSO consent gate applies to an encoded start path | `config/EncodedPathTest` (new) |
| P2-AUD-01 | One signed-in user, 12,000 distinct paths under `/api/admin/`: at most a small fixed number of events per reason; 12,000 /64 blocks of one /48: likewise; with the window map full, a denial from a new network appears in the overflow event's sample | `audit/AccessDenialsTest` |
| P2-SEC-03 | 300 anonymous callbacks with an unknown `state`: at most 2 `auth.login` events at once and one collapsed event when the window closes; the same for 300 starts without consent; a valid sign-in from another address during the flood succeeds and is audited on its own | `SsoOidcTest`, `SsoSamlTest` |
| P2-GRP-01 | With 60 open requests on 60 groups, one call of the summary by an ordinary user performs at most 2 directory searches (counted on the test directory), and returns the same numbers as today | `GroupsTest` or a new `RequestSummaryTest` |
| P2-AUD-02 | The new reader returns the same lines in the same order as `Files.readAllLines` reversed, for: no final newline, CRLF, empty lines, a line longer than a block, multi-byte characters across a block edge | `audit/ReverseLinesTest` (new) |

Benchmarks to repeat after the fixes, with targets (B-13, B-14 and B-15 were repeated after Batch P2-A: §7.8):

| ID | Scenario | Measured on `2d1cf59` | Target |
|---|---|---|---|
| B-13 | P2-JOB-01 reproduction (§7.5) at the packaged heap | process exits in about 8 s | chart answers; process stays up; heap growth for the request under the cell budget × 64 bytes |
| B-14 | P2-SEC-01 reproduction (§7.5) | 4 chart threads busy for as long as the server runs | every request refused at validation in under 50 ms; no thread busy 5 s later |
| B-15 | 1,000 distinct `/api/admin/…` paths by one non-administrator | +1,000 audit events in 1.9 s | at most 25 events |
| B-16 | Request summary with 60 open requests on 60 groups, ordinary user | 60.0 directory searches per call | at most 2 |
| B-17 | `ReverseLines` over 100,000 lines of 885 bytes | 2,375–2,487 ms | under 300 ms; then B-5's rare-match rows re-measured |
| B-1 | Entry list, both revisions side by side (PERFORMANCE_REPORT, second pass, M-1) | current code 2.1–3.4× slower | no target set: a recorded trade-off; re-measure on a real directory before changing defaults |


### 7.4 Harness for the back-to-back runs (Python 3, standard library only)

The first audit's absolute numbers came from another machine, so the second pass compares two revisions side by side on one machine instead: the first-audit revision `5792c26` from a git worktree, and the revision under review.

```bash
# Two demo servers, one per revision. Ports 3101 (current) and 3102 (first audit).
cd backend && ./mvnw -B -q -o test-compile dependency:build-classpath -Dmdep.outputFile=/tmp/dsp-cp.txt
java -Xmx1g -Dserver.port=3101 -cp target/test-classes:target/classes:$(cat /tmp/dsp-cp.txt) com.winllc.dsp.A11yDemoServer &
git worktree add /tmp/dsp-first 5792c26 && (cd /tmp/dsp-first/backend && ./mvnw -B -q -o test-compile \
  && java -Xmx1g -Dserver.port=3102 -cp target/test-classes:target/classes:$(cat /tmp/dsp-cp.txt) com.winllc.dsp.A11yDemoServer &)
# A third server with the metrics port, to count directory operations per request:
java -Xmx768m -Dserver.port=3103 -Dmanagement.server.port=3193 -cp ... com.winllc.dsp.A11yDemoServer &
export DEMO_PASSWORD=...   # the demo users' password, see ldap/EmbeddedDirectory.java
# The first-audit revision writes to backend/data in its worktree (INF-06, fixed since): delete the worktree afterwards.
```

`client.py`: signs in through consent and sign-in and keeps the session cookie.

```python
import http.client, json, os, time
H='127.0.0.1'
class S:
    def __init__(s, port, user='admin', pw=None):
        s.port=port; s.cookie=None; s.req('POST','/api/auth/consent',{})
        st,b,_=s.req('POST','/api/auth/login',{'username':user,'password':pw or os.environ['DEMO_PASSWORD']}); assert st==200,(st,b)
    def req(s, method, path, body=None, ctype='application/json', raw=False, headers=None):
        c=http.client.HTTPConnection(H,s.port,timeout=300); h={'X-DSP-Request':'1'}
        if headers: h.update(headers)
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

`populate.py PORT N`: imports N synthetic people into the demo staff directory in batches of 5,000 (fixed random seed, so both servers hold the same data).

```python
import sys, time, random, json
from client import S
port=int(sys.argv[1]); n=int(sys.argv[2]); s=S(port); rnd=random.Random(20261222)
sn=['Smith','Jones','Garcia','Nguyen','Okafor','Ivanov','Tanaka','Muller','Rossi','Silva','Khan','Larsen','Novak','Dubois','Kim','Haddad','Brown','Wilson','Taylor','Clark']
gn=['Ana','Ben','Cy','Dee','Eli','Fay','Gus','Hal','Ida','Jon','Kay','Lou','Mia','Ned','Ola','Pia','Quin','Rae','Sol','Tia']
dep=['Engineering','Sales','IT']
for start in range(0,n,5000):
    rows=['uid,cn,sn,givenName,mail,title,departmentNumber,telephoneNumber']
    for i in range(start,min(n,start+5000)):
        g=rnd.choice(gn); l=rnd.choice(sn)+str(rnd.randrange(1000)); u='p%06d'%i
        rows.append(f'{u},{g} {l},{l},{g},{u}@example.com,Analyst {i%97},{dep[i%3]},+1 555 {i%10000:04d}')
    st,b,_=s.req('POST','/api/directories/def-staff/import?format=csv&mode=create','\n'.join(rows)+'\n',ctype='text/csv')
    assert st in (200,202),(st,b); print(port,'batch',start,st,flush=True)
# A large import runs as a background job: wait until GET /api/directories/def-staff/entries reports the full total before measuring.
```

`load.py PORT PATH USERS SECONDS [USER]`: closed-loop load from USERS sessions; prints throughput and percentiles.

```python
import sys, time, threading; from client import S
port=int(sys.argv[1]); path=sys.argv[2]; users=int(sys.argv[3]); dur=float(sys.argv[4]); who=sys.argv[5] if len(sys.argv)>5 else 'admin'
sessions=[S(port,who) for _ in range(users)]; lat=[]; errs=[0]; lock=threading.Lock(); stop=time.time()+dur
def worker(s):
    while time.time()<stop:
        st,_,dt,_r=s.req('GET',path,raw=True)
        with lock:
            lat.append(dt*1000); errs[0]+= st!=200
t0=time.time(); th=[threading.Thread(target=worker,args=(s,)) for s in sessions]; [t.start() for t in th]; [t.join() for t in th]
lat.sort(); el=time.time()-t0; p=lambda q: lat[min(len(lat)-1,int(q*len(lat)))]
print(f'port={port} {path} users={users} reqs={len(lat)} rps={len(lat)/el:.1f} p50={p(.5):.0f}ms p95={p(.95):.0f}ms p99={p(.99):.0f}ms errors={errs[0]}',flush=True)
```

Directory operations per request (used for P2-GRP-01): read `ens_dsp_ldap_operation_seconds_count` from `http://127.0.0.1:3193/actuator/prometheus` before and after N calls and divide the difference by N.

```python
import re, urllib.request
def ldap_ops(mport=3193):
    t=urllib.request.urlopen(f'http://127.0.0.1:{mport}/actuator/prometheus').read().decode()
    return sum(float(l.rsplit(' ',1)[1]) for l in t.splitlines() if l.startswith('ens_dsp_ldap_operation_seconds_count'))
```

Collector selection under a container's memory limit (used for P2-INF-04), without Docker, as root on a cgroup v1 host:

```bash
d=/sys/fs/cgroup/memory/$(grep memory /proc/self/cgroup | cut -d: -f3)/gc-probe; mkdir "$d"
echo $((1536*1024*1024)) > "$d/memory.limit_in_bytes"
sh -c "echo \$\$ > $d/cgroup.procs; exec java -XX:MaxRAMPercentage=75.0 -Xlog:gc -version" | grep Using   # "Using Serial"
rmdir "$d"
# With Docker: docker run --rm -m 1536m --entrypoint java <api image> -XX:MaxRAMPercentage=75.0 -Xlog:gc -version
```

### 7.5 Reproductions for the Critical and High findings

All of these run against a local demo server with synthetic data (`A11yDemoServer`; see §7.4). `client.py` is the helper from §7.4; `ADMIN` is a demo administrator and `NONADMIN`, `OTHER_NONADMIN` are demo users without administrator rights who can read the directory used. Do not run them against a deployed portal: three of them stop or degrade the server they are sent to.

**P2-JOB-01 (process exit).** Start the server as the image does (`-Xmx1152m -XX:+ExitOnOutOfMemoryError`). Import 5,000 people (`populate.py`), wait until the list shows them, then import one group with those 5,000 members through `POST /api/directories/def-groups/import?format=ldif&mode=create` and wait for that job. Then:

```python
from client import S
s=S(3104, NONADMIN)
print(s.req('POST','/api/metrics/evaluate',{'widgets':[{'id':'w','title':'t','definitionId':'def-groups',
  'kind':'distribution','attribute':'member','splitBy':'member','chart':'bar','limit':10}]})[0])   # 202
# Observed: resident memory 1.55 GB after 6.6 s, process gone after 7.6 s,
# log: "Terminating due to java.lang.OutOfMemoryError: Java heap space".
```

**P2-SEC-01 (threads pinned).** The pattern is 30 nested negative lookbehinds whose innermost and final literal is a character that does not occur in the attribute's values (if it occurs early, the match ends at the 2 s budget):

```python
from client import S
def pat(ch):
    p='(?<!\\z%s{0,30})'%ch
    for _ in range(29): p='(?<!'+p+'\\z%s{0,30})'%ch
    return p+ch                      # 421 characters
def chart(ch): return {'widgets':[{'id':'w','title':'t','definitionId':'def-staff','kind':'distribution',
  'attribute':'mail','transform':'regex','transformArg':pat(ch),'chart':'bar','limit':10}]}
a=S(3104, NONADMIN); b=S(3104, OTHER_NONADMIN)
for s,chars in ((a,'~#'),(b,'!%')):
    for ch in chars: print(s.req('POST','/api/metrics/evaluate',chart(ch))[0])   # 202 four times
# Observed 98 s later: 3.95 of 4 cores busy; jstack shows jobs-metrics-1..4 inside Pattern$NotBehind.match;
# another user's ordinary chart answers 202 "queued" and stays queued. Stop the server to end it.
```

**P2-SEC-02 (encoded path).** With `C` holding a signed-in session cookie and no `X-DSP-Request` header:

```bash
curl -s -o /dev/null -w '%{http_code}\n' -b "$C" -X POST -H 'Origin: https://other.example' -H 'Content-Type: text/plain' -d x http://127.0.0.1:3103/api/auth/logout     # 403
curl -s -o /dev/null -w '%{http_code}\n' -b "$C" -X POST -H 'Origin: https://other.example' -H 'Content-Type: text/plain' -d x http://127.0.0.1:3103/%61pi/auth/logout   # 200, session ended
# As an administrator: POST /%61pi/admin/license reaches the controller (400 from the license check; 403 on /api/...),
# and POST '/a%70i/directories/def-staff/import?format=csv&mode=create&dryRun=true' with text/plain answers 200 with the import result.
```

**P2-AUD-01 (audit flood, signed-in route).**

```python
from client import S
adm=S(3103, ADMIN); u=S(3103, NONADMIN)
total=lambda: adm.req('GET','/api/admin/audit?page=1&pageSize=1')[1]['total']
t=total()
for i in range(1000): u.req('GET',f'/api/admin/x{i}')      # 403 each
print(total()-t)                                            # observed: 1000 (in 1.9 s); one repeated path: 1
```

**P2-SEC-03 (SSO audit flood).** Needs OIDC or SAML configured and the consent banner on. Send 300 `GET /api/auth/sso/callback/oidc?code=x&state=y<i>` without a session, then 300 `GET /api/auth/sso/authorize/oidc` without the consent acknowledgement, and count `auth.login` events: the reviewer observed 301 and 301, against 32 for 300 anonymous posts to `/api/auth/login`.

**P2-GRP-01 (directory reads per call).** Create 60 groups and one open access request on each (as an administrator and a second user), start the server with a management port, then call `GET /api/groups/requests/summary` 20 times as an ordinary user and divide the change of `ens_dsp_ldap_operation_seconds_count` by 20 (helper in §7.4). Observed: 60.0 per call; 0 for an administrator.

**P2-AUD-02 (backward reader).** A class in package `com.winllc.dsp.audit` compiled against `backend/target/classes`: write 100,000 JSON lines of about 885 bytes, time `new FileAuditStore.ReverseLines(file)` read to the start with `previous()`, and time a forward `BufferedReader` over the same file. Observed: 2,375–2,487 ms against 98–159 ms.

**P2-JOB-02 (heap by sum).** On a server with the packaged heap and 25,000 people, two non-administrators each send two requests of 48 `distribution` widgets of `uid` split by `mail`, the 48 differing only in `limit` and `sort`. The reviewer observed the process exit after 44 s; the lead did not repeat it.

### 7.6 Before-and-after method for the second-pass plan

As in §6, with one change: absolute numbers are not compared across machines. Build the revision before a fix in a git worktree, run both servers side by side with the same seeded data (§7.4), alternate between them, take at least two rounds, and report both rounds. For the resource-exhaustion findings the measurement is binary (the process survives, the thread is free) plus the bound the fix introduces.

### 7.7 Test-suite findings (full format)

The line "Classification (lead)" is the audit's rating. Probe names in evidence lines refer to throwaway programs that were not committed.

#### P2-TEST-01: The PostgreSQL and multi-replica tests skip silently when Docker cannot be used, and CI does not notice

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. First-pass gap.
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): `SharedDatabaseTest.Condition` fails the class instead of skipping it when `DSP_TEST_DATABASE_REQUIRED=true` and neither Docker nor `DSP_TEST_DATABASE_URL` gives a server (`SharedDatabaseConditionTest` covers the four cases). CI sets it, and its new step "Check that the PostgreSQL tests ran" reads the reports: every class with `@SharedDatabaseTest` must have run at least one test, and no test may be skipped beyond the one known. Run here on the reports of the full suite: 1096 tests, 163 PostgreSQL tests in 19 classes, 1 skipped.
- Status: first-pass gap (the first audit itself ran with these skipped: "476 tests / 40 skipped" in `docs/audit/TESTING_AND_BENCHMARK_PLAN.md`)
- Category: CI / tests silently not run. Severity: **Medium**. Confidence: **Confirmed** by code analysis (the condition and the workflow); the Docker-unavailable run was not repeated here.
- Location: `backend/src/test/java/com/winllc/dsp/SharedDatabaseTest.java:21-28` (`Condition.evaluateExecutionCondition`); `.github/workflows/ci.yml`, job `api-test`, step "Test the API" (`run: ./mvnw -B test`).
- What happens: 17 classes carry `@SharedDatabaseTest`. In the lead's run they hold 128 of the 879 tests. When no `DSP_TEST_DATABASE_URL` is set and `DockerClientFactory.instance().isDockerAvailable()` is false, the condition returns *disabled*: JUnit reports the classes as skipped and Maven exits 0. `isDockerAvailable()` is false not only without Docker but whenever the Testcontainers client cannot talk to the daemon, for example after a runner-image update whose Docker Engine no longer accepts the client's API version, or on a self-hosted runner. `api-test` runs on the unpinned `ubuntu-latest`, has no check on the number of skipped tests, and the `image` job only needs `api-test` to succeed.
- Root cause: "skip when the dependency is missing" is right for a laptop and wrong for the release gate; there is no switch that turns the skip into a failure.
- Impact: everything that exists only in shared mode loses its tests without a red build: the session limit and lockout across replicas, single decision of an access request, the webhook outbox transaction, the job queue across replicas, database timeouts, rate limits across replicas, the imports, session serialization. A regression there would ship.
- Code excerpt:
  ```java
  if (SharedDatabaseSupport.externalUrl() != null) return ConditionEvaluationResult.enabled("PostgreSQL from DSP_TEST_DATABASE_URL");
  return DockerClientFactory.instance().isDockerAvailable()
      ? ConditionEvaluationResult.enabled("PostgreSQL in Docker")
      : ConditionEvaluationResult.disabled("Needs Docker or DSP_TEST_DATABASE_URL");
  ```
- Recommended fix: add a required mode. In the condition: `if (Boolean.parseBoolean(System.getenv("DSP_TEST_DATABASE_REQUIRED")) && !available) throw new IllegalStateException("PostgreSQL tests are required here, and Docker is not available")` (an exception from an `ExecutionCondition` fails the class). Set `DSP_TEST_DATABASE_REQUIRED: "true"` on the `api-test` job. As a second guard, a workflow step that reads `backend/target/surefire-reports/*.xml` and fails when `skipped` is more than 1.
- Effort: S. Regression risk: none for the product.
- Regression test or measurement: run `DOCKER_HOST=tcp://127.0.0.1:1 DSP_TEST_DATABASE_REQUIRED=true ./mvnw -B test -Dtest='SharedStoreTest'` and see it fail; without the variable, see it skip.
- Evidence: the condition class; `ci.yml`; `grep -rl "@SharedDatabaseTest"` (17 classes); test counts from the surefire XML of the latest run.
- **Lead verification:** Read by the lead: the condition in `SharedDatabaseTest` and the `api-test` step (`./mvnw -B test`, no check on skipped tests).

#### P2-TEST-02: `theTokenIsNotSentOverHttpToAnotherHost` passes whether or not the guard exists

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. Fix incomplete (GRP-20).
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): `GovernanceClient` takes its HTTP client from a package-private constructor; the test routes every request to the console stub whatever host the address names and asserts that no call and no `Authorization` header arrives. With the guard removed the test fails (the token arrives).
- Status: fix incomplete for GRP-20 (the product guard is in place; its regression test proves nothing)
- Category: test that cannot fail (security). Severity: **Medium**. Confidence: **Confirmed** by probe (`probe4`).
- Location: `backend/src/test/java/com/winllc/dsp/groups/GovernanceClientTest.java:335-341`; the guard under test is in `GovernanceClient.request()` (`if (!props.secureTransport()) throw new ApiException(BAD_GATEWAY, UNREACHABLE)`).
- What happens: the test points the client at `http://governance.invalid:<port>`. `.invalid` never resolves, so with the guard removed the HTTP client fails with an `IOException`, which `GovernanceClient` turns into the same `ApiException` with the same message `UNREACHABLE`; the stub at 127.0.0.1 is never reached either way, so `calls` is 0 either way. The probe ran both variants and got identical results for all three assertions.
- Root cause: the test host cannot be reached, so "refused before sending" and "tried to send and failed" look the same.
- Impact: a change that drops or weakens the client-side check (for example while reworking `request()`) would send the bearer token of the governance console in clear text to a non-loopback host, and this test would stay green. The property is still tested one level up (`GovernancePropertiesTest` for `secureTransport()`, and the startup check through `StartupChecksAccess`), so only the client's own use of it is unverified.
- Code excerpt:
  ```java
  props.setUrl("http://governance.invalid:" + console.getAddress().getPort());
  assertThat(failure(dn(1)).getMessage()).isEqualTo(GovernanceClient.UNREACHABLE);
  assertThatThrownBy(() -> client.submit("alice", "e-1", "why")).isInstanceOf(ApiException.class);
  assertThat(calls.get()).isZero();
  ```
- Recommended fix: use an address that is not loopback by the product's rule but does reach the stub, so that a missing guard shows as `calls == 1`. Bind the stub to the wildcard address and use the machine's own non-loopback address (`InetAddress.getLocalHost()` when it is not loopback, else skip with a message), or give `GovernanceClient` a package-private constructor taking the `HttpClient` and pass one that records the request instead of sending it.
- Effort: S. Regression risk: none.
- Regression test or measurement: comment out the guard line in `GovernanceClient.request()`; the corrected test must fail, the current one does not.
- Evidence: `probe4/…/TokenGuardProbe.java` output (guard on and guard bypassed: 502 / `UNREACHABLE` / `ApiException` / 0 calls in both).
- **Lead verification:** Read by the lead: the test's host is `governance.invalid`, which never resolves; the guard is at `GovernanceClient.java:168`. The identical result with the guard bypassed is the reviewer's probe.

#### P2-TEST-03: Audit-output checks share one JVM-wide logger and one file across every test context; the CI patch works around it, and positive checks can be satisfied by an earlier test

- **Classification (lead):** severity **Medium**, confidence **High confidence**, effort S. New (commit `a7fd2e9`).
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): `ApiTestSupport.auditOutputOfThisTest()` returns only what was written after the test began, and positive checks use it; sign-in failures counted by earlier tests are cleared before each test; `surefire.runOrder` is `alphabetical`, and `.github/workflows/test-order.yml` runs the suite weekly in a random order and prints the seed. The fixed order showed a real dependence (`ConcurrentEditsTest` failed after `AuditLogTest`, which locks a user out), now fixed. Three random orders here (seeds 101, 2027, 77777): 1096 tests, 0 failures each.
- Status: new (the patch is commit `a7fd2e9`)
- Category: order dependence, shared global state. Severity: **Medium**. Confidence: **High confidence** (code reading of `AuditOutputs`, `AuditEmitter`, `ApiTestSupport` and the patch; the Logback reset on a later application start was not probed).
- Location: `backend/src/test/java/com/winllc/dsp/ApiTestSupport.java:48` (`AUDIT_FILE`), `:56-59` (`auditOutput()`), `:69-76` (`auditOutputsOfThisContext()`), `:93` (`ens.audit.file`); product side `backend/src/main/java/com/winllc/dsp/audit/AuditOutputs.java` (constructor).
- Is the patch hiding a product defect? **No product defect was found.** `AuditOutputs` detaches every `ENS_AUDIT_*` appender from the JVM-wide `ens.audit` logger and attaches its own, so the last application context started in a JVM owns the outputs. A deployed portal has one application context per JVM (the management-port child context does not create `AuditOutputs`), so nothing is stolen there. In the test JVM about 25 contexts live side by side until the JVM ends, and `A11yDemoServerTest` starts and closes one more full application in the same JVM, so the logger's appenders change under the cached contexts (each new context replaces them; a closed application leaves Spring Boot's logging marked for a fresh set-up at the next start). That is what failed in CI.
- What is still wrong with the tests:
  1. *One file for all contexts, read whole.* Every context derived from `ApiTestSupport` writes to the same `AUDIT_FILE`, and `auditOutput()` returns everything written since the JVM started. A positive check can therefore be satisfied by an earlier test or another context: `EntryExpiryTest` (`assertThat(auditOutput()).contains("\"action\":\"entry.expiring\"")` and `.contains("\"via\":\"sponsor-renewal\"")`) and `LicenseClockApiTest` (`contains("\"action\":\"license.clock-reset\"")`). The first of these is written by other tests of the same class too. If the file output stopped receiving that event, these tests would still pass after any earlier test that produced one.
  2. *The patch only helps subclasses of `ApiTestSupport`,* and only checks that a file appender with the right path is attached. A context with different audit settings that started later keeps its own stdout and file settings in force for the tests of earlier contexts.
  3. *Order decides.* There is no surefire configuration in `backend/pom.xml`: one forked JVM for all classes, `runOrder` left at the default (file-system order, which differs between machines), no per-test timeout. A failure of this kind shows on one machine and not on another, which is how it reached CI.
- Root cause: process-wide state (a logger's appenders, one audit file, `TestLicensing`'s one license file, system properties) with many application contexts in one JVM, and no fixed order.
- Impact: (a) a regression in what reaches the audit file or stdout output for these events can go unnoticed; (b) intermittent, order-dependent failures; (c) each new test class with its own properties adds another context that changes the logger. The negative checks (`doesNotContain(<secret>)` in `WebhooksTest`, `IntegrationApiTest`, `AuditLogTest`, `EntryChangesTest`) are not weakened by the sharing: more content can only make them stricter.
- Code excerpt:
  ```java
  static final java.nio.file.Path AUDIT_FILE = java.nio.file.Path.of(tempDir(), "ens", "audit.jsonl");
  ...
  String auditOutput() throws java.io.IOException {
    org.assertj.core.api.Assertions.assertThat(auditForOutput.flushOutputs(java.time.Duration.ofSeconds(10))).as("audit outputs written").isTrue();
    return java.nio.file.Files.readString(AUDIT_FILE);
  }
  ```
- Recommended fix: (1) make positive checks look only at what the test wrote: record `Files.size(AUDIT_FILE)` in `@BeforeEach` (after the outputs are in place) and have `auditOutput()` return the text after that offset. (2) Fix the order so failures reproduce: in `backend/pom.xml`, `<plugin><artifactId>maven-surefire-plugin</artifactId><configuration><runOrder>alphabetical</runOrder></configuration></plugin>`, and add a CI job (weekly is enough) with `-Dsurefire.runOrder=random` that prints the seed. (3) Keep the patch, and say in its comment that it is needed after any application start or stop in the JVM, not only `ManagementPortTest`.
- Effort: S. Regression risk: low (tests only).
- Regression test or measurement: after (1), delete the `ENS_AUDIT_FILE` appender inside `EntryExpiryTest.sponsorsAreToldAndExtendTheirEntriesWithinTheLimit` before `expiry.run()`: the test must fail; today it passes when any earlier test logged `entry.expiring`. For (2), three runs with different random seeds must be green.
- Evidence: `git show a7fd2e9`; `AuditOutputs` constructor; context survey (`grep` for `@DynamicPropertySource`, `@TestPropertySource`, `SpringApplication`); `backend/pom.xml` has no `maven-surefire-plugin` entry and there is no `junit-platform.properties`.
- **Lead verification:** Consistent with the CI failure the lead fixed in `a7fd2e9`; the Logback reset was not probed.

#### P2-TEST-13: Coverage gaps that matter (searched for, not found)

- **Classification (lead):** severity **Medium**, confidence **High confidence**, effort M. First-pass gap.
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): gap 1 only. `UpgradedDatabaseTest` migrates an empty database to the previous release's last version (V16), inserts rows as that release wrote them (a pending sign-on, access requests, an end date, a job, webhook deliveries), migrates to the head and reads them through the stores. **Gaps 2 to 6: closed in Batch P2-J** (`003bd83`, `0219667`). (2) `ConcurrentEditsTest.twoSavesFromTheSameReadSentAtTheSameMomentAreSavedOnceAndRefusedOnce` sends two saves from two threads released together: one is saved, one is refused as a conflict. (3) `SharedGroupAccessTest.aMembershipEndsOnceWhenBothReplicasRunTheJobAtTheSameMoment` releases two replicas together; it failed, which is finding P2-GRP-18 (BUG_REPORT), fixed in the same batch. (4) `SharedDatabaseOutageTest` ends every database session under a running context (`pg_terminate_backend`, the leader's among them) and asks until 20 requests in a row are answered: the signed-in user stays signed in, a second user signs in, leadership is taken again within 40 s, and no session from before is left. In three runs with the count printed, none of the first 20 requests failed. **It ends sessions; it does not restart or fail over the server.** (5) `EndpointInventoryTest` lists all 144 handler methods, gives each a class (65 administrator, 11 public, 10 token, 58 signed-in) and fails for one that has none; without a session only the public ones answer, a user who is no administrator is refused on every administrator endpoint, and a browser session does not open the token endpoints. With one endpoint taken off its list and the administrator rule narrowed, two of its tests fail. Not covered by it: Spring Security's own single sign-on routes, the actuator endpoints, and the grants checked inside an endpoint. (6) The four statements are constants of `JobMirror`, and `JobMirrorPlansTest` asserts for each an `Index Cond` on its index and no sequential scan, and that they find their rows; with a statement's condition wrapped in `lower()` it fails.
- Status: first-pass gap
- Category: coverage. Severity: **Low** each, except the first, which is **Medium** because it concerns stored data. Confidence: **High confidence** that the tests do not exist (searched by keyword and by reading the method lists); none of the uncovered behaviours was shown to be broken.
- Gaps:
  1. **Upgrading a database that holds data (Medium).** With one exception, every PostgreSQL test starts from an empty database and applies V1 to V16 in one go. The exception is `license/LicenseDatabaseTest.anUpgradedDatabaseWithNothingToImportRefusesANewId`, which migrates to V1, then to the head, for the license tables. No test does the same for the tables the later migrations touch with data in them (V14 adds a `NOT NULL` column to `dsp_sso_request`, V13 and V15 add tables that take over from files and documents, V16 adds indexes to `dsp_job`): migrate to the previous release's version, insert rows as that release wrote them, migrate, read them through the stores. A migration that fails or loses data on a populated table would pass every test. The document-level upgrades are covered (`SharedStoreTest.theSharedConfigurationOfAnEarlierVersionIsUpgradedOnce`, `store/ConfigMigrationTest`, the file imports).
  2. **Two real concurrent saves of one entry.** `ConcurrentEditsTest` interleaves two saves deterministically through an LDAP interceptor, which tests the conflict rule well; no test sends two HTTP saves from two threads, so locking inside the request path is not exercised.
  3. **Concurrent end of a membership on two replicas.** `SharedGroupAccessTest.aMembershipEndsOnceWhicheverReplicaRunsTheJob` (line 179) runs the two replicas one after the other: `assertThat(other.expireMemberships(due) + groups.expireMemberships(due)).isEqualTo(1);`. Its twin for requests uses two threads. A double removal or double audit event when both run at once would not be seen.
  4. **Database failover or restart in mid-request.** `DatabaseTimeoutsTest` covers a server that stops answering (through `BlackHoleProxy`) and `SharedRateLimitTest.anUnreachableDatabaseCountsInMemoryMeanwhile` one fallback; no test restarts PostgreSQL or kills the sessions under a running Spring context and checks that requests recover.
  5. **An endpoint inventory for authorization.** Authentication and the administrator rule are central (`/api/admin/**` needs the role, `/api/**` needs a session), and are tested by example. No test lists all handler methods (141 mapping annotations in `src/main/java`) and checks an anonymous and an unprivileged caller against each, so a new administrator-only endpoint placed outside `/api/admin` (`JobsController`, `LicenseController`, `MetricsController` and `InfoController` already decide by `isAdmin()` inside a method) depends on its author writing the check and the test.
  6. **The plans the job queries get.** `SharedStoreTest.theJobQueriesEveryReplicaRunsEveryTwoSecondsUseAnIndex` (line 547) runs `EXPLAIN` on SQL strings copied into the test, with `enable_seqscan = off`, and accepts any index scan on two named indexes. If `JobMirror`'s SQL changes, the test still explains the old text; and a full scan of the index with a filter satisfies the pattern.
- Recommended fix: (1) a test that migrates to the previous release's last version with Flyway's `target`, loads a small fixture of rows, migrates to the head and reads them through the stores; (2) and (3) two threads released by a `CyclicBarrier`, as `SharedStoreTest` does for sign-ins; (4) with Testcontainers, `pg_terminate_backend` on the pool's sessions between two requests; (5) a test that walks `RequestMappingHandlerMapping.getHandlerMethods()` and asserts 401 without a session for all, and 403 for a plain user on a maintained list of administrator endpoints; (6) expose the statements as constants of `JobMirror` and assert `Index Cond` in the plan.
- Effort: M in total. Regression risk: none.
- Evidence: the coverage table below.
- **Lead verification:** That the tests do not exist was searched for; none of the uncovered behaviours was shown to be broken. Item 1 (no upgrade of a database that holds data) is the Medium part.

#### P2-TEST-04: The AUD-01 regression test can pass with the old blocking code, and its two guards do not measure what they say

- **Classification (lead):** severity **Low**, confidence **High confidence**, effort S. Fix incomplete (AUD-01, test adequacy).
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): the test holds the prune in the middle of its scan until three appends have begun and ended meanwhile, which the blocking code cannot satisfy on any machine; the comparison of the slowest append with the prune applies only when the prune took 200 ms or more. With appends made to wait for the prune the test fails.
- Status: fix incomplete for AUD-01 (test adequacy; the product change was not re-examined in this slice)
- Category: timing-dependent test. Severity: **Low**. Confidence: **High confidence** (code reading; the lead's run printed "AUD-01 prune 1354 ms; 183 appends, slowest 57 ms").
- Location: `backend/src/test/java/com/winllc/dsp/audit/AuditPruneConcurrencyTest.java:65` (`Thread.sleep(100)`), `:82` (`isGreaterThan(5)`), `:83` (`isLessThan(500)`), method `appendsAndSearchesGoOnWhileOldEventsArePruned`.
- What happens: the appender thread starts 100 ms before the prune and sleeps 5 ms between appends, so it can reach more than 5 appends before the prune begins: `appended > 5` does not show that anything was written *during* the prune. The only real check is "slowest append under 500 ms". With the old code an append waited for the whole prune, so the check catches a regression only where the prune of 200,000 events takes longer than 500 ms. The first audit measured 908 ms and 1,249 ms, this machine 1,354 ms; a runner twice as fast leaves almost no margin, and a faster one lets the old behaviour pass. In the other direction, an append that waits more than 500 ms for the disk while the prune rewrites its files on the same disk fails the test with correct code.
- Root cause: a fixed wall-clock bound stands in for "did not wait for the prune".
- Impact: AUD-01 (sign-ins and changes stall during the nightly retention run) can come back unnoticed on fast hardware; occasional false failures on slow disks.
- Code excerpt:
  ```java
  assertThat(appended.get()).as("events were written while pruning").isGreaterThan(5);
  assertThat(slowestMillis).as("no append waited for the prune (it took " + pruneMillis + " ms)").isLessThan(500);
  ```
- Recommended fix: make it independent of speed. Count appends that both started and finished between the prune's start and end, and assert that count is positive; compare the slowest append with the prune itself (`slowestMillis < pruneMillis / 2`) and skip that comparison when `pruneMillis < 200`. Better still, a test seam that parks the prune in its rewrite phase on a latch while one append must complete.
- Effort: S. Regression risk: none.
- Regression test or measurement: run the test against a build where `prune` holds the store's write lock throughout (the code before the fix): it must fail on any machine, including with 20,000 events instead of 200,000.
- Evidence: the test source; surefire output of the latest run; timings recorded in `docs/audit/TESTING_AND_BENCHMARK_PLAN.md`.
- **Lead verification:** Code analysis by the reviewer.

#### P2-TEST-05: Shared-database test contexts are never closed: about 88 server connections held to the end of the run, against a limit of 100 in CI; the two PostgreSQL paths differ; databases and temp files are never removed

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. New.
- **Remediation:** **Fixed in part in Batch P2-J** (`003bd83`): everything but the image tag. Every shared-database context has the product's smallest pool (`portal.database.pool-size` 4), and the container is started with `max_connections=300`. The databases a run creates on an external server are dropped when its JVM ends (`DSP_TEST_DATABASE_KEEP=true` leaves them, to look into one after a failure). One temporary directory per test JVM, removed at its end (`TestDirs`), takes the place of the directories each test left in the system's temp folder. The lock-wait queries of `SharedStoreTest` count only their own database. Measured here on one full run, before and after: most connections at once 96 → 45; test databases left behind 54 → 0; entries left in the temp folder 81 → 3. **Not done:** the image is still named `postgres:16-alpine`, not a patch release or digest. **Not run here:** the container path (no container engine); CI runs it.
- Status: new
- Category: test infrastructure, resource leaks, CI versus local differences. Severity: **Low**. Confidence: pool size **Confirmed** by probe (`probe3`); the total against the CI container is **Potential** (not measured end to end; needs `SELECT count(*) FROM pg_stat_activity` at the end of a CI run).
- Location: `backend/src/test/java/com/winllc/dsp/SharedDatabaseSupport.java:37-40` (`new PostgreSQLContainer("postgres:16-alpine")`), `:67` (`CREATE DATABASE`), class comment ("The test databases are left there"); `backend/src/main/java/com/winllc/dsp/cluster/SharedDatabase.java` (`setMaximumPoolSize(Math.max(4, props.getPoolSize()))`, no `minimumIdle`); `ApiTestSupport.java:89` (`registry.add("portal.data-dir", () -> tempDir())`).
- What happens:
  1. Eight test classes start their own Spring context on PostgreSQL (`SharedStoreTest`, `SharedAccessRequestsTest`, `SharedGroupAccessTest`, `SharedGroupsTest`, `SharedGovernedRequestsTest`, `SharedMembershipEndDatesTest`, `SharedSessionSerializationTest`, `SharedWebhookOutboxTest`). Spring's context cache keeps all of them open until the JVM ends. Each pool holds 10 connections even when idle (HikariCP's `minimumIdle` defaults to the maximum; measured), and each context's leader election holds one more: about 88. The Testcontainers image runs with PostgreSQL's default `max_connections=100`; the classes that open pools of their own (`DatabaseTimeoutsTest` and seven others) come on top while they run. One more `Shared…Test` class with its own `@DynamicPropertySource` would exceed the limit in CI ("too many clients already") while passing on a developer's server (the one here allows 300).
  2. The two paths are not the same server: CI is `postgres:16-alpine` (musl, tag not pinned to a digest or minor version, superuser role `test`, fresh every run, a JDBC URL with `?loggerLevel=OFF`); the external path here is PostgreSQL 16.15 on glibc with a non-superuser role and 45 leftover databases. Differences that matter to a test: what `pg_stat_activity` shows of other sessions, collation order of text, `max_connections`, URL parsing (`DatabaseTimeoutsTest.withParameters` exists because "CI's Testcontainers URL already has a query string").
  3. `SharedStoreTest.aSlowWriteOfTheSharedJobsTableHoldsUpNoStatusRead` (lines 478-483) counts lock waits over the whole server and expects exactly 1: `SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%INSERT INTO dsp_job%'`. On a test server shared by two runs (two developers, or two CI jobs pointed at one `DSP_TEST_DATABASE_URL`) another run's waiting insert makes it 2. `DatabaseTimeoutsTest` was already narrowed to `current_database()` for the same reason; this one was not.
  4. Nothing is removed: every run leaves its `dsp_<hex>` databases on an external server, and in `java.io.tmpdir` a new directory for every evaluation of the `portal.data-dir` supplier (it creates a directory each time it is read, so the data directory and `management.health.diskspace.path: ${portal.data-dir}` are two different directories), plus license, replica and migration directories.
- Root cause: contexts are cached and never closed; the suite was sized against a roomy local server; cleanup was left to the operator.
- Impact: a CI-only failure that will appear when the next shared-mode test class is added; slow growth of a kept test server and of `/tmp` on build agents (737 MB here); cross-run interference on a shared server.
- Recommended fix: in `SharedDatabaseSupport.register` add `registry.add("portal.database.pool-size", () -> "4")` (the product's minimum) so a context holds 5 connections; start the container with `.withCommand("postgres", "-c", "max_connections=300")`; pin the image (`postgres:16.6-alpine` or a digest); add `AND datname = current_database()` to the two queries in `SharedStoreTest`; register a JVM shutdown hook in `SharedDatabaseSupport` that drops the databases it created when the server is external (`DROP DATABASE … WITH (FORCE)`), and create one base temp directory per JVM in `ApiTestSupport` that a shutdown hook deletes (`registry.add("portal.data-dir", dir::toString)` with a value computed once per context).
- Effort: S. Regression risk: low; the pool-size change means tests no longer run with the production default of 10, which no test depends on (searched for `poolSize`, `pool-size` in the tests: none).
- Regression test or measurement: at the end of a run, `SELECT count(*) FROM pg_stat_activity WHERE usename = current_user` before and after (expected: about 88, then about 40); `SELECT count(*) FROM pg_database WHERE datname LIKE 'dsp\_%'` must not grow between runs.
- Evidence: `probe3` (`minimumIdle=10 maximumPoolSize=10`, 10 idle sessions); `psql` on the local server (45 databases, 385 MB, `max_connections=300`, role not superuser); `ls /tmp | grep -c dsp-test` (1,690).
- **Lead verification:** Pool size by the reviewer's probe; the total in CI was not measured.

#### P2-TEST-06: `aBlockedOutputHoldsNothingUp` asserts an exact count that depends on a thread race (fails about one run in five where the temp directory is tmpfs)

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. New (test for AUD-09).
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): the test waits until the blocked output has taken the first line before it sends the other 59, so the counts are exact however fast the appends are.
- Status: new (test added for AUD-09)
- Category: timing-dependent test. Severity: **Low**. Confidence: **Confirmed** by probe (`probe2`), for tmpfs; on ext4 the probe saw no failure in 300 runs.
- Location: `backend/src/test/java/com/winllc/dsp/audit/AuditGroupCommitTest.java:174-199` (`aBlockedOutputHoldsNothingUp`), assertions at `:194`, `:195`, `:199`.
- What happens: the test queues 60 lines to an `AuditEmitter` whose output is blocked and whose queue holds 50, and expects exactly 9 dropped and 51 written ("one line is with the blocked output, 50 are queued"). That holds only if the emitter's thread (started in the constructor) has taken line 1 off the queue before line 51 arrives. Each append includes a forced write to disk, which on ext4 gives the thread time. On tmpfs a forced write costs nothing, the 60 appends finish in well under a millisecond each, and in 64 of 300 runs (79 of 300 under CPU load) the thread had not started yet: 10 dropped, 50 written.
- Root cause: an assumption about scheduling order.
- Impact: none on the product (dropping 9 or 10 is equally correct). False failures on build agents or developer machines whose `java.io.tmpdir` is tmpfs (common for containers started with `--tmpfs /tmp` and for several Linux distributions' defaults). GitHub-hosted runners use a disk for `/tmp`, so the release gate is not affected today.
- Code excerpt:
  ```java
  // One line is with the blocked output, 50 are queued: the rest are counted, not waited for.
  assertThat(dropped.get()).isEqualTo(9);
  assertThat(outputs.dropped()).isEqualTo(9);
  ...
  assertThat(written).hasSize(51);
  ```
- Recommended fix: wait until the output has the first line before sending the rest (a second latch counted down at the top of the blocked writer, awaited after the first `append`), then the count is exact by construction. Or assert `dropped` is 9 or 10 and `written.size() + dropped == 60`.
- Effort: S. Regression risk: none.
- Regression test or measurement: `probe2` adapted to the corrected body: 0 of 300 on `/dev/shm`.
- Evidence: `probe2/com/winllc/dsp/audit/EmitterRaceProbe.java`, run with `-Djava.io.tmpdir` on ext4 and on `/dev/shm`.
- **Lead verification:** Reviewer's probe: fails 64 of 300 runs on tmpfs, 0 of 300 on ext4.

#### P2-TEST-07: `aPatternTooDeepForTheValueFailsAsALimit` depends on the thread stack size and on JIT state

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. New (test for MET-01).
- **Remediation:** **Fixed in Batch P2-J** (`003bd83`): the value is matched on a thread whose stack the test chose (256 kB), small enough to overflow whatever `-Xss` the JVM has, and the limit is asserted there; on the test's own thread only "answered or refused as a limit, never an error" is asserted. Run here with `-Xss512k` and `-Xss4m`: passes with both; the test as it was fails with `-Xss4m` ("Expecting code to raise a throwable").
- Status: new (test added for MET-01)
- Category: environment-dependent test. Severity: **Low**. Confidence: **Confirmed** by probe (`probe1`) for the stack sizes tried; the default stack size on aarch64 was not checked on such a machine.
- Location: `backend/src/test/java/com/winllc/dsp/util/SafeRegexTest.java:120-127`.
- What happens: the test expects `(a|a)*b` on 4,096 characters to overflow the stack inside `java.util.regex` so that `SafeRegex` reports `TooComplexException`. With a 1 MB stack (x86_64 Linux default) it does. With `-Xss4m`, or on an 8 MB thread, the match finishes without overflow and returns `null`: the test fails with "expecting code to raise a throwable". With a 2 MB stack the result depends on whether the regex code has been compiled yet (exception when cold, `null` after warm-up), so on a platform with 2 MB default stacks the outcome depends on which tests ran before.
- Root cause: the test asserts the JVM's stack depth, not the product's behaviour ("a stack overflow in the regex engine becomes a limit error").
- Impact: none on the product: when the stack is deep enough the match simply succeeds within the 50 ms budget. False failures for anyone running the suite with a larger `-Xss` (for example through `MAVEN_OPTS`/`JAVA_TOOL_OPTIONS`) or on another architecture.
- Code excerpt:
  ```java
  SafeRegex re = SafeRegex.compile("(a|a)*b", false, false);
  assertThatThrownBy(() -> re.extract("a".repeat(SafeRegex.MAX_INPUT_LENGTH))).isInstanceOf(SafeRegex.TooComplexException.class)
  ```
- Recommended fix: run the extraction on a thread created with a small, explicit stack (`new Thread(null, body, "small-stack", 256 * 1024)`) and assert there; additionally assert, on the test's own thread, only "returns null or throws `LimitException`, within a second".
- Effort: S. Regression risk: none.
- Regression test or measurement: `java -Xss4m` and `-Xss512k` runs of the corrected test both pass.
- Evidence: `probe1/StackProbe.java` output.
- **Lead verification:** Reviewer's probe.

#### P2-TEST-08: Assertions that sit inside a loop or an `if` and are skipped when the collection is empty or the condition is false

- **Classification (lead):** severity **Low**, confidence **High confidence**, effort S. First-pass gap.
- **Remediation:** **Fixed in Batch P2-J** (`003bd83`): the five assertions that could be skipped now check something. `IntegrationApiTest` asserts that the revoked token is listed, as revoked. `MetricsTest`, `GroupsTest` and `LicenseModesTest` assert that their list is not empty before they assert about its members. `A11yDemoServerTest` compares the listing of the working copy's data directory before and after, also where one exists. `EntryListPortalSortTest` was sound, as the finding says, and is unchanged. As in the finding, the list is complete only for the two patterns searched for.
- Status: first-pass gap (older tests) and new (`A11yDemoServerTest`)
- Category: tests that assert less than their name says. Severity: **Low**. Confidence: **High confidence** (code reading; found by pattern search over all backend tests, so the list is complete only for these two patterns).
- Location and what could slip through:
  - `IntegrationApiTest.revokedTokensStopWorking` (the `listed.forEach(v -> { if (v.get("id").asString().equals(t.id())) assertThat(v.get("status").asString()).isEqualTo("revoked"); })` block): passes when the revoked token is missing from the list altogether. A regression that drops revoked tokens from the administrator's list would not be seen.
  - `MetricsTest`, `bobs.forEach(o -> assertThat(o.get("forbidden").asBoolean()).isTrue());` at line 215: passes when the result list for the user without access is empty; the number of results is checked for Alice (line 211) but not for Bob.
  - `GroupsTest`, line 929: `body(none).get("results").forEach(x -> assertThat(x.get("code").asInt()).isEqualTo(404));` passes on an empty `results` (the `decided == 0` check before it holds the main point).
  - `LicenseModesTest`, line 58: `status.get("features").forEach(f -> assertThat(f.get("enabled").asBoolean()).isFalse());` passes when an unlicensed status lists no features at all.
  - `EntryListPortalSortTest`, line 108: the "Changed" title is checked only if the changed entry is on the page; here the following `assertThat(dns).isEqualTo(expected)` does prove it is, so this one is sound.
  - `A11yDemoServerTest`, line 30: `if (!existedBefore) assertThat(workingCopyData).doesNotExist();` is skipped whenever `backend/data` already exists, which is the case on any machine where the API was once started from the working copy. The property "the demo server writes nothing into the working copy" is then not checked; in CI (fresh checkout) it is.
- Root cause: iteration used as the assertion.
- Recommended fix: assert the size or use AssertJ's collection forms, for example `assertThat(bobs).isNotEmpty().allSatisfy(o -> assertThat(o.get("forbidden").asBoolean()).isTrue())`; for the token, `assertThat(listed).anySatisfy(v -> { id equals; status "revoked" })`; for `A11yDemoServerTest`, compare the directory listing of `backend/data` before and after instead of its existence.
- Effort: S. Regression risk: none.
- Evidence: `grep -rnE "\.forEach\(\w+ -> (assertThat|assertEquals)"` and `grep -rnE "^\s*if \(.*\) (assertThat|…)\("` over `backend/src/test/java`, then the surrounding lines.
- **Lead verification:** Pattern search by the reviewer.

#### P2-TEST-09: Wall-clock bounds with little margin, and waits used as synchronization

- **Classification (lead):** severity **Low**, confidence **High confidence**, effort S. New and first-pass gap.
- **Remediation:** **Fixed in Batch P2-J** (`003bd83`), row by row. `DirectoryReachabilityTest`: the 20 calls are timed together (under 3 s; callers that each waited would take 6 s), not each under 150 ms. `WebhookThroughputTest`: the duration is printed and no longer asserted; requests seen at the same moment prove the sending at once. `AggregatorTest`: the cost of the result is asserted as memory allocated by the thread (under 16 MB), which does not depend on how busy the machine is; with `Aggregator` altered to build more than it shows, the test fails on that bound. `SharedAuditAppendTest`: the fixed 1.5 s sleep is replaced by waiting until one writer waits for the lock in the database and the other nine are parked. `JobQueueTest`: skipped, with the reason, in a JVM started with `-XX:+DisableExplicitGC`. `GroupSearchTest`: the wait is 6 s for a 4 s timeout (was 4.5 s). The two vitest bounds are 1,000 ms. `AuditPruneConcurrencyTest` was dealt with under P2-TEST-04. **One more of the kind was found by the baseline run of this batch** and fixed: `DatabaseTimeoutsTest.theLeaderUsesItsOwnConnectionWithTheSameSettings` asked once, at once, whether the leader's advisory lock was gone after its connection closed; the server ends the session a moment later, and the test failed in one full run. It now asks until the lock is gone, for at most 10 s.
- Status: new for the tests added since the first audit; first-pass gap for the older ones
- Category: timing-dependent tests. Severity: **Low**. Confidence: **High confidence** (code reading; none of these failed in the lead's run; no failure rate was measured).
- The appendix lists every wall-clock bound found. Most are wide (a 50 ms budget checked against 1 s, a 1 s statement timeout against 5 s) and separate "bounded" from "unbounded" reliably. These are the ones worth changing:

  | Test (file:line) | Bound | Why it is fragile | Passes when broken? |
  |---|---|---|---|
  | `ldap/DirectoryReachabilityTest.java:102` (`aDirectoryThatNeverAnswersIsReportedWithinTheWaitAndAskedOnlyOnce`) | each of 20 calls under 150 ms | One GC pause or a descheduled runner thread over 150 ms fails it; the same loop already proves the point with `gate.pings == 1` (line 104) | No: with the old code each call waits 300 ms |
  | `WebhookThroughputTest.java:159` (`differentWebhooksAreSentToAtOnceButEachOneRequestAtATime`) | one run under 2,200 ms | Ideal 900 ms plus 9 TLS handshakes on a cold JVM; sequential sending is 2,700 ms, so the margin on the slow side is 1.3 s and on the broken side 0.5 s. `mostAtOnceAll > 1` (line 157) already proves the parallelism | Unlikely |
  | `metrics/AggregatorTest.java:167` (`aTimelineFromYear1601ByDayListsOnlyWhatItShows`) | `finish` under 500 ms | A first-call JIT or GC pause; the row count assertion (`MAX_TIMELINE_BUCKETS`) is the real check | No: 3 million buckets take seconds |
  | `audit/AuditPruneConcurrencyTest.java:83` | slowest append under 500 ms | See P2-TEST-04 | Yes, on fast hardware |
  | `audit/SharedAuditAppendTest.java:94-97` (`writersWaitingForTheLockHoldOneConnectionBetweenThem`) | `Thread.sleep(1500)` then `getActiveConnections() == 1` | A fixed sleep stands in for "ten writers have reached the lock"; on a stalled runner fewer have arrived (still 1, so no false failure), but a writer that borrows a second connection late is missed | Possible |
  | `jobs/JobQueueTest.java:82-88` (`released`) | 50 × `System.gc()` + 20 ms | Depends on the collector honouring `System.gc()`; fails under `-XX:+DisableExplicitGC` | No |
  | `GroupSearchTest.java:94` | `Thread.sleep(4_500)` for a 4 s timeout, then a call under 1 s | 0.5 s margin for the timed-out lookups to be recorded as failed | No |
  | `web/src/__tests__/validation-parity.test.ts:81` and `:153` | under 250 ms | Linear work is a few ms, quadratic is seconds, so the bound separates them well; 250 ms is short for a vitest worker sharing 2 cores with other workers | No |
- Impact: occasional red builds that are not product defects, which trains people to re-run.
- Recommended fix: drop the time assertion where a count already proves the behaviour (first three rows); replace sleeps by a condition (`awaitStalled`-style latches as `GatedDocuments` already does, or polling `pg_stat_activity` for the waiting writer as `SharedStoreTest` does); raise the two vitest bounds to 1,000 ms (still far below the quadratic cost).
- Effort: S. Regression risk: none.
- Evidence: the source lines quoted; `grep -rn "Thread.sleep("` (47 hits) and the bound search listed in Coverage.
- **Lead verification:** Code analysis by the reviewer; no failure rate measured.

#### P2-TEST-10: Singletons of the shared Spring context are left modified after a test

- **Classification (lead):** severity **Low**, confidence **High confidence**, effort S. New.
- **Remediation:** **Fixed in Batch P2-J** (`003bd83`): `WebhookService.useConfigured()` puts back the guard and the sender the settings made, and the webhook test classes call it after each test (`WebhooksTest`, `WebhookThroughputTest`, `SharedWebhookOutboxTest`; `SharedStoreTest` uses it in place of its own copy). New `WebhookConfiguredSendingTest` checks, over the API, that the configured guard refuses this machine and private addresses, and that a test's own sending is replaced by the configured one. The lockout rows of `SharedStoreTest` are deleted in a `finally`, so a failed assertion there no longer fails the sign-ins of the tests after it.
- Status: new
- Category: order dependence. Severity: **Low**. Confidence: **High confidence** (code reading; no failing order was produced).
- Location: `WebhooksTest.java:69-94` (`startReceiver`, `service.use(guard, new WebhookSender(clientTls, …))`) and `:96-104` (`stopReceiver`, which removes the webhooks and resets two properties but does not put the production guard and sender back); `WebhookRuns.java:163-167` (`sendLocally`, used by `WebhookThroughputTest` and the four `WebhooksTest` run-limit tests); `SharedStoreTest.java:251` (`jdbc.update("DELETE FROM dsp_login_failure")` as the last statement of `theLockoutHoldsOnEveryReplica`, after its assertions, not in `finally`).
- What happens: `WebhookService` is one bean in the default test context, which the 36 classes that extend `ApiTestSupport` without property sources of their own share. After the first webhook test, every later class in that JVM runs with a guard that allows `localhost` and a sender that trusts the test CA and uses test timeouts. `SharedStoreTest` restores them (`restoreWebhookSending()`); the others do not. In `SharedStoreTest`, a failed assertion in the lockout test leaves lockout rows behind, and the following sign-in tests in the class then fail too, hiding which test broke.
- Impact: today no test outside the webhook classes sends a webhook, so nothing fails. A future test that relies on the production guard through the bean (for example an end-to-end "a webhook to 127.0.0.1 is refused") would pass or fail depending on class order. The production wiring of guard and sender from properties is never exercised end to end by a test, because every test replaces it first.
- Recommended fix: have `service.use(...)` return the previous pair and restore it in `@AfterEach` (as `service.use(Deliveries)` already returns the previous store); move table cleanups to `@AfterEach` or `finally`.
- Effort: S. Regression risk: none.
- Evidence: `grep -rn "service.use("` over the tests; `WebhookService.use(UrlGuard, WebhookSender)`.
- **Lead verification:** Code analysis by the reviewer.

#### P2-TEST-11: The hand-written stand-ins have no recorded contract to be checked against

- **Classification (lead):** severity **Low**, confidence **High confidence**, effort S–M. First-pass gap.
- **Remediation:** **Fixed in part in Batch P2-J** (`fea628e`): there is a written contract now, with one limit that matters: **the exchanges are written by hand from the client's code, not recorded from a real console.** Ten exchanges (three lookups, three submissions, four request states) are files under `backend/src/test/resources/governance/exchanges/`, each with the request the client sends and the answer it gets; a README beside them says how to replace one with a captured exchange, and each file's `recorded` field is empty until that is done. `GovernanceContractTest` (12 tests) runs the real `GovernanceClient` against a local server that compares each request with its file, and fails for a call of the client that has no file. The stand-ins of `GovernanceClientTest`, `GovernedRequestsTest` and `GroupSearchTest` answer from the same files, so they cannot drift from them. With the client made to send `nativeId` for `native_id`, and one file's answer field renamed, four tests fail. Mail: `MailerTest` (8 tests) runs `Mailer` with mail switched on against a sender that records or fails (the message as built; a send or sign-in failure; refused addresses, with line breaks among them; line breaks in a subject; mail off without a host or sender; the default sender; the kept list; an exception that is no mail failure), and `EntryExpiryTest.aMailServerThatFailsForOneNoticeLeavesThatOneUnmailed` runs the expiry job with one notice failing. With `Mailer` made to catch only one kind of mail failure, two tests fail. **Checked and not a defect:** a subject with line breaks adds no header (Jakarta Mail folds it into continuation lines), and an address with control characters is refused before anything is sent. **Not covered:** a real console, and a real mail server (the tests stop short of the connection).
- Status: first-pass gap
- Category: mocks that can drift. Severity: **Low**. Confidence: **High confidence** that no contract exists in the repository (searched); whether the stubs differ from the real systems is **not verified** (no access to them).
- Location: the governance console stub in `groups/GovernanceClientTest`, `GovernedRequestsTest`, `GroupSearchTest` (paths `/api/v1/governance/entitlements/lookup`, `/requests`, `/requests/{id}/state`, and the fields `known`, `requestable`, `managed_by`, `state`, `detail`); `EntryExpiryTest.aNoticeThatFailsDoesNotStopTheOthers` (lines 193-212); `ldap/LdapPoolTest` (the interceptor that counts the size limit over the whole search).
- What was found:
  - Governance console: client and stub were written together. The only description of the console's API in the repository is the client itself and one README paragraph; there is no captured response, schema or version. If the console's field names or status codes differ, every test still passes. What the lead can check: compare the stub's answers with one real exchange per call.
  - Mail: the mock `Mailer` throws `IllegalStateException("Connection reset")` from `send`. The real `Mailer.send` never does that for a mail-server failure: it catches `MailException` and returns `false`. The test therefore covers "an unexpected exception from the mailer", not "the mail server drops the connection" as its comment says. No test runs `Mailer.send` with mail switched on (sender present, `SimpleMailMessage` built, `MailException` caught): all tests run with mail off, where `send` only records the message.
  - LDAP: the interceptors are close to real behaviour and say where they depart from it (`LdapPoolTest` documents the OpenLDAP size-limit rule it imitates and the measurement against OpenLDAP 2.6). No drift found in the ones read.
- Impact: integration defects with the console or the mail server are found only in deployment.
- Recommended fix: keep two or three recorded console exchanges under `backend/src/test/resources/governance/` and have the stub serve those files; add one `Mailer` test with a `JavaMailSender` that records and one that throws `MailSendException`.
- Effort: S to M. Regression risk: none.
- Evidence: `git grep -n "api/v1/governance"` outside the tests (client and README only); `service/Mailer.java`.
- **Lead verification:** Whether the stand-ins differ from the real systems is not verified.

#### P2-TEST-12: The accessibility run can scan a page whose data failed to load, and leaves 8 routes unscanned

- **Classification (lead):** severity **Low**, confidence **High confidence**, effort M. First-pass gap.
- **Remediation:** **Fixed in part in Batch P2-J** (`94cadae`, written by a separate agent and reviewed by the lead; `f86ead6`): points 1 and 2 in full, 3 in part, 4 by a comment. (1) Every page in the list has a locator for something that arrives with its data, awaited before the scan, and a visible error message fails the check unless the test names the text it expects. The implementing agent reports, from copies of both specs, that a list request answered with 500 passes the old one and fails the new one on four pages; the lead did not repeat that. (2) Added: sponsored entries (empty and with an entry), the explorer, a directory's overview, a dashboard and its editor with two dialogs, both analyses with results, the results of an unsaved run, the "is ready" message, the background tasks panel, the question before deleting an entry, the open menu, and three states drawn from replaced API answers (the consent notice, sign-in after a session timed out, the page shown without a license). (3) A third run at 320 × 640 pixels checks every page; all three runs fail a page that scrolls sideways. That run found P2-FEP-19 (six pages, fixed) and, through axe, three tables that scrolled in a box the keyboard could not reach (fixed: focusable, named regions). Still only serious and critical violations fail, in one browser, with no check at 200 % text zoom. (4) Reusing a developer's own servers locally is unchanged and now said in the configuration. The suite has 47 tests a run, 141 in all, and takes about 4 minutes here (33 tests a run in two runs, and about 1.5 minutes, before). **Not scanned:** "page not found", the administration pages without a license, error messages and the "Extend" message, the other tabs of the audit and integrations pages, the "new" forms of the editors, widths between 320 px and the desktop.
- Status: first-pass gap
- Category: accessibility suite. Severity: **Low**. Confidence: **High confidence** (code reading of the spec and of the pages' error states; the suite was not run).
- Location: `web/e2e/a11y.spec.ts:16-42` (`check`), `:93-100` (the page loop), `:64-91` (the list).
- What it does well: 26 pages, 9 dialogs and both colour schemes, as an administrator, an owner and a plain user; a page that fails as a whole does fail the test, because the missing directory, missing entry, "not licensed", "administrators only" and "page not found" states render no `main h1` and the test waits for one; a failed sign-in fails `signIn`. Playwright (1.56.1) and axe (4.13.0) are pinned exactly, the job is pinned to `ubuntu-24.04` with the reason stated, and CI never reuses a running server.
- What it misses:
  1. Pages that draw their heading before their data (`DirectoryPage`, `AuditPage`, `MetricsHomePage` and others built on `PageHeader`) pass `check` when the list request fails: the spinner goes away, an error alert is scanned instead of the table, and the test is green. Only the keyboard test and the group-access tests assert specific content of the page they scan.
  2. Not scanned: `/sponsored`, `/metrics/explore`, `/metrics/directories/:slug`, `/metrics/dashboards/:id` and its editor, `/admin/analysis/:id`, `/admin/analysis/results/:jobId`, `/unlicensed`, the consent notice, the session-expired state, confirmation dialogs for deleting an entry, toasts.
  3. Only violations rated serious or critical fail (stated in the file); one browser, one desktop viewport: no check at 320 px width or 200 % zoom (WCAG 1.4.10).
  4. Locally (`reuseExistingServer: !ci`) a developer's own server on port 3001 or 8080 is used, with whatever data it has.
- Impact: an accessibility regression in a table, chart or one of the unscanned pages ships with a green job.
- Recommended fix: give each entry of `pages` one locator that proves the content is there (a row, a chart, a field) and wait for it before `check`; in `check`, fail when `main [role="alert"]` is visible unless the test expects it; add the missing routes (the demo data has what they need); add a third project with a 320 px viewport.
- Effort: M. Regression risk: none.
- Evidence: the spec; `web/src/App.tsx` routes; `EmptyState` renders `h3`, `RequireAdmin` renders `h2`, `EntryPage` and `DirectoryNotFound` error branches render no header.
- **Lead verification:** The suite was not run by the reviewer; the lead's earlier runs passed 66 of 66.

#### P2-TEST-14: No test timeout, one JVM, never-stopped helper threads

- **Classification (lead):** severity **Informational**, confidence **High confidence**, effort S. First-pass gap.
- **Remediation:** **Fixed in part in Batch P2-J** (`003bd83`): everything but the single JVM. A test has five minutes by default (`junit-platform.properties`; two, as proposed, is too close to the slowest test, which waits out a minute of webhook deliveries), is ended with a dump of every thread, and is not timed while a debugger is attached. Tried with a test that hangs and a 3 s limit: ended after 3 s, named, with the dump. `AuditEmitter.close` ends the output thread at shutdown after what is queued has been written, called by `AuditLog.close` (`AuditGroupCommitTest.closingEndsTheThreadAfterWhatIsQueuedAndLaterLinesAreStillWritten`). The suite still runs in one JVM.
- Status: first-pass gap
- Category: test infrastructure. Severity: **Informational**. Confidence: **High confidence** (code reading).
- `backend/pom.xml` configures nothing for surefire and there is no `junit-platform.properties`: no default per-test timeout, so a hung test holds the job until the workflow's 30 minutes pass and reports nothing about which test hung. `AuditEmitter` starts a daemon thread (`ens-audit-output`) per instance that nothing stops, so the test JVM ends with one per context and per directly constructed emitter. `WebhooksTest.savingAWebhookDoesNotWaitForeverOnANameServer` leaves a resolver thread sleeping up to 60 s.
- Recommended fix: `junit.jupiter.execution.timeout.default = 2 m` in `backend/src/test/resources/junit-platform.properties`; give `AuditEmitter` a `close()` called from a `@PreDestroy`.
- Effort: S.
- **Lead verification:** Code analysis by the reviewer.

### 7.8 Results after Batch P2-A (2026-12-22)

**Regression tests added** (all fail on revision `4119553`, the code before the batch, unless noted).

| Finding | Test | What it checks |
|---|---|---|
| P2-JOB-01 | `metrics/AggregatorBudgetTest`, `MetricsMemoryTest` | One entry with 5,000 × 5,000 combinations is counted under "Other" with a warning, in time linear in its values and without a cell per combination; a breakdown stops keeping cells apart at 200,000; a chart past the scan's budget fails with the message and gives its memory back, and the request's other charts answer |
| P2-JOB-02 | `MetricsMemoryTest`, `MetricsTest` | Charts that differ only in how the result is cut are read once and answer what separate aggregators answered (this case passes on the old code too: it guards the sharing, not the bug); the budget covers all charts of a scan together |
| P2-SEC-01 | `util/SafeRegexTest`, `HelpersTest`, `config/StoredPatternNoticesTest` | The reproduction's pattern and its variants are refused at compile time; a short fixed-width lookbehind is still accepted and matches as before; a stored pattern of a refused shape is not run, the form validator skips it, and the startup notice names it |
| P2-SEC-02 | `EncodedPathTest`, `SsoOidcTest.theBannerComesFirst` | Encoded variants of state-changing routes answer 403 without the request header; a session past its absolute lifetime ends on an encoded path; a demoted administrator loses encoded admin paths; an encoded sign-on start meets the consent gate |
| P2-AUD-01 | `audit/AccessDenialsTest`, `util/AddressBlocksTest` | 12,000 paths by one user open 9 windows; 12,000 /64 blocks of one /48 open 17; the sites of one /32 share a window after 64; with the map full the shared window names a sample of networks; the bounds hold under concurrent denials |
| P2-SEC-03 | `SsoOidcTest`, `SsoSamlTest` | Made-up callbacks and SAML responses, and starts before the banner, are recorded once per network block with a count; the limiter answers before the banner check and limits returns from the provider |
| P2-GRP-03 | `SharedAccessRequestsTest` (PostgreSQL), `GroupsTest`, `GovernedRequestsTest` | A stored request with U+0000 is imported without it; a request the table refuses is left out and kept while the others are imported; an import that fails as a whole does not stop the start and is tried again; control characters in a reason or note answer 400 (a vertical tab or form feed becomes a line break); the console's detail loses them |

**Reproductions** (§7.5), on local demo servers started as the image starts the API (`-Xmx1152m -XX:+ExitOnOutOfMemoryError`), the revision before the batch (`4119553`, from a git worktree) and the batch's code, on one machine (4 vCPUs).

| ID | Scenario | Before (`4119553`) | After (`fe8d667`) | Target met |
|---|---|---|---|---|
| B-13 | P2-JOB-01: 5,008 people, one group of 5,000 members, `member` split by `member`, as a non-administrator | The process ends with `OutOfMemoryError: Java heap space` (repeated here; the audit measured about 8 s) | HTTP 200 in 92 ms; the group's split is under "Other (5000)" with the warning; resident memory 630 MB before and 632 MB at the peak; the process stays up | Yes |
| B-14 | P2-SEC-01: four requests with the nested-lookbehind pattern from two non-administrators | Four chart threads busy for as long as the server runs (the audit's measurement; not repeated here) | Each request answered in 4–9 ms with the chart's error "A lookbehind inside another lookaround is not accepted"; no chart thread inside a regex 5 s later; another user's chart on 5,008 people done 221 ms after it was asked | Yes |
| B-15 | P2-AUD-01: 1,000 distinct `/api/admin/…` paths by one non-administrator | +1,000 audit events in 1.9 s (the audit's measurement); a probe on the old class opened 10,001 windows for 12,000 paths | 1,000 answers of 403 in 1.4 s; +9 audit events (8 path windows and the shared one); 200 more requests to one path add none until the window closes | Yes (target: at most 25) |
| | P2-SEC-02: `POST` without the request header to `/api/auth/logout`, `/%61pi/auth/logout`, `/a%70i/auth/logout`, `/api/%61uth/logout`; as an administrator to `/%61pi/admin/license` | 403 for the plain path, 200 and the session ended for the encoded ones (the audit's measurement) | 403 for each; the session is still signed in afterwards | |
| | P2-JOB-02: 25,008 people; two non-administrators each send two requests of 48 breakdowns of `uid` split by `mail` that differ in `limit` and `sort`; two rounds | 21.7 s and 20.8 s for the four requests; resident memory 946 MB at the start, peaks of 1,565 MB and 1,654 MB; the process stayed up. **The reviewer's process exit (after 44 s) was not reproduced here** with this variant of the run | 9.4 s and 9.8 s; resident memory 925–930 MB with no growth; all 192 charts answer, with the warning that values past 20,000 distinct ones are under "Other" | |

Notes on these runs:
- **Resident memory** was read from `/proc/<pid>/status` every 0.2–0.5 s; it includes the embedded demo directory, which holds the synthetic people in the same process.
- **B-16 and B-17** belong to batch P2-B and were not repeated.
- **P2-SEC-03** needs single sign-on configured; it was checked by the tests above with a stand-in provider, not on a demo server.
- **Web tier limit** (new with R2-1.4): a local nginx 1.24.0 with the rendered site and `WEB_SSO_LIMIT_PER_MINUTE=5`, a stand-in API behind it: 8 single-sign-on starts gave 6 passed on and 2 answers of 302 to `/login?sso_error=busy`; an encoded return and a SAML post right after were limited by the same zone; `/api/info`, `/api/auth/me`, `/api/auth/login` and the page were not.

To repeat: start the two servers as in §7.4 with the heap options above, run `populate.py PORT 5000`, import the group as §7.5 describes, wait for the import job, send the P2-JOB-01 request and read the process's state; for the two-user run load 25,008 people and send the four requests at once from two sessions each.

### 7.9 Results after Batch P2-B (2026-12-23)

**Regression tests added** (all fail on revision `1853f58`, the code before the batch, unless noted).

| Finding | Test | What it checks |
|---|---|---|
| P2-GRP-01 | `GroupsTest.theRequestCounterReadsTheDirectoryOnceForEveryone` (also run on PostgreSQL by `SharedGroupsTest`) | 63 open requests on 60 groups, one for a group that no longer exists and one governed: the first count makes at most 2 directory searches and the following ones none; the numbers are those of the review list; an administrator counts all; a rejection shows at once; a new group costs one search; an owner changed outside the portal is followed; a request for a group no longer owned cannot be decided |
| P2-AUD-02 | `audit/ReverseLinesTest` | The new reader returns what a copy of the earlier reader returns on random files (empty lines, CRLF, no final newline, lines longer than a block, multi-byte characters on block edges); 100,000 lines are read backwards in under a second; a scan can start below any seq, in any file (no old-code run for the equivalence test: it holds the old reader itself) |
| P2-AUD-02 | `audit/AuditSearchTest.aCutSearchIsContinuedFromWhereItStopped`, `theCheapTimeCheckNeverDropsAMatch`; `audit/SharedAuditAppendTest.aScanCanStartBelowAnySeq` (PostgreSQL); web `audit.test.tsx` | A search cut by its limit says where to continue and, continued, reaches every match once; the textual time check keeps exactly what the full check keeps, also for impossible dates and times; the table store scans below a seq; the page offers "Search further back" and sends `beforeSeq` |
| P2-AUD-04 | `audit/AuditSearchTest.theRenamesAreReadOnceAndThenOnlyWhatIsNew`, `renamesThatCouldNotAllBeReadAreReportedAndReadOnTheNextRequest` | A second History request reads only events newer than the first read; after pruning the names are read again; an unfinished read is reported and finished by the next request |
| P2-ENT-03 | `ldap/LdapPoolTest.aScanSomeoneWaitsForIsNotQueuedBehindLongReads`, `withASmallPoolAPromptScanStillFailsFast`; `EntryExpiryTest` | With every background permit held, a prompt scan answers; with a pool too small for a permit of its own it fails after the LDAP timeout, not the scan's limit; the sponsored-entries query makes no scan |
| P2-ENT-08 | `EntryListPortalSortTest.usersPagingTheSameListShareOneOrder`, `service/EntryListCacheTest` | A second user's pages reuse the first user's order (no further scan); a list as long as the setting is kept |
| P2-ENT-04, P2-ENT-05 | `service/LabelTemplateTest` | A label from a value with 100,000 spaces in under 100 ms; 200,000 random labels equal the earlier clean-up's; the cut at 500 characters never splits a character; schema text with 200,000 spaces after a keyword in under a second, and the forms it reads are read as before |
| P2-FEC-02 | web `validation-parity.test.ts` | 50,000 values de-duplicated in under 100 ms, in the same order |
| P2-FEC-03 | web `validation-parity.test.ts`; `ValidationParityTest.refusedPatternsAreRefused`; the shared fixture (17 new pattern cases, 10 refused patterns) | Six patterns that backtrack without bound are left to the server and a value they refuse returns in under 50 ms; ten patterns with several open counts (11 s to over a minute on 400 to 4,096 characters before) are run only up to their limit and answer within a second in all; ordinary patterns keep the 4,096-character limit; values over the limit are not matched; the form lint says where a pattern is checked; the server judges every new case as listed and refuses the refused ones |

**Measured before and after** (this machine, 4 vCPUs; before = revision `1853f58` in a worktree, after = the batch; the same probe classes run in both, removed afterwards).

| Measurement | Before | After | Target |
|---|---|---|---|
| B-16: directory searches per request-counter call, ordinary user, 63 open requests on 60 groups | 61 (61.0 over 20 calls) | 1 on the first call, 0 on the following | at most 2 |
| Directory searches for the review list, same data | 63 | 1 | (none set) |
| B-17: `ReverseLines` over 100,000 lines of 885 bytes, five runs | 2,336–2,386 ms | 72–118 ms | under 300 ms |
| The same file read forwards (`BufferedReader`), five runs | 100–139 ms | 91–152 ms | (reference) |
| Audit search in file mode, 100,000 events of about 900 bytes, an actor seen once at the oldest event | 3,448–3,601 ms | 514–666 ms | (re-measure) |
| …free text seen nowhere | 3,286–3,293 ms | 349–368 ms | |
| …one entry's History | 6,720–6,781 ms | 583–607 ms (1,054 ms for the first request) | |
| …no filter, first page | 17–19 ms | 2–3 ms | |
| History over 400,000 events | not run (at the rate above it passes the 20 s limit) | 2,377–2,586 ms (3,804 ms for the first request) | completes |
| Rare-match search over 400,000 events (actor / text) | not run | 2,028–2,211 ms / 1,429–1,489 ms | |
| Label from a value with 16,000 spaces | 1,695 ms | 0.7 ms | milliseconds |
| Label from a value with 100,000 / 1,000,000 spaces | not run | 0.4 ms / 0.6 ms | |
| Schema text: keyword and 1,000 spaces | 1,759 ms | 1 ms | |
| Schema text: 200,000 / 1,999,980 spaces | not run | 23 ms / 98 ms | |
| `normalizeValues`, 1,000 / 5,000 / 20,000 values (Node, the web test runtime) | 11.7 / 238 / 3,173 ms | 0.4 / 1.5 / 11.5 ms | no long task |
| `([A-Za-z]+ ?)+` on a value it refuses, 23 / 25 / 27 characters | 187 / 124 / 495 ms (the first includes warm-up) | not run by the browser (under 2 ms) | |
| Patterns without nested counts, on a value they refuse (timed in the review of the batch, before the step bound): `^(.*),(.*),(.*),(.*);$` on 400 commas; `\d*\d*\d*\d*\d*\d*x` on 120 digits; `^\w+\s*\w+\s*\w+\s*\w+$` on 400 letters; `^[A-Za-z]+,? ?[A-Za-z]* ?[A-Za-z]*$` on 4,000 letters | 11 s; 46 s; 27 s; 57 s | run on at most 32, 0, 0 and 55 characters: 0.6 ms, not run, not run, 0.8 ms | |
| The worst value each of 37 patterns is still run on (at its `browserPatternLimit`), Node | | 64 ms at most (`(?:a|aa){1,20}c` on 40 characters); 27 ms for `(a+){3}b` on 170; under 15 ms for the others | within a second on a slow device |

**How to repeat the pattern timings.** Copy `shared/src/*.ts` to a scratch folder, make the relative imports end in `.ts`, and run a script with `node --experimental-strip-types` that calls `browserPatternLimit(p)` and times `browserPattern(p).test(v)` on the worst value of that length.

**How to repeat.** B-16: the counter test prints nothing; add a print of `searches()` around `GET /api/groups/requests/summary`, or use the §7.5 method against a running server. B-17 and the searches: a JUnit class in package `com.winllc.dsp.audit` that writes the file (or appends 100,000 events with `AuditSearchTest.event` through `FileAuditStore.appendAll`) and times `new FileAuditStore.ReverseLines(file)` to the start, or `AuditSearch.page(query, 1, 50, false)` four times. Labels and schema text: time `DirectoryOptions.applyTemplate("{cn} ({mail})", entry)` and `SchemaMapper.parseText("objectclass" + spaces + "x", "custom")`. Browser checks: a vitest file that imports `shared/src/validation` from both revisions and times `normalizeValues` and `validateFieldValues`.

**Suites.** Backend with PostgreSQL: 943 tests, 0 failures, 0 errors, 1 skipped by design. Web: 256 tests, typecheck and build pass.

### 7.10 Results after Batch P2-C (2026-12-23)

**Regression tests added.** Each was run with its fix switched off in place (restored afterwards); the last column says what failed then.

| Finding | Test | What it checks | With the fix off |
|---|---|---|---|
| P2-INF-01 | `ForwardedHeadersTest` (4 cases, the whole application) | Exactly one filter decides about forwarded headers; `X-Forwarded-For` and `X-Forwarded-Proto` sent straight to the API without the secret are not believed (the sign-in limit and the audit event use the peer); with the secret the client's address is kept | 3 of 4 fail |
| P2-INF-01 | `config/TrustedForwardedHeaderFilterTest` (5 cases) | The secret, a listed proxy (address and CIDR), nothing configured (as before), and a secret file that cannot be read (nobody is trusted) | new class |
| P2-INF-01 | CI job `helm`, step "Check who the API believes" | The rendered chart gives both tiers the same secret, lists `api.trustedProxies`, and has no metrics port on the API Service | fails on the previous chart |
| P2-ENT-02 | `SelfMatchTakeoverTest` (7 cases; 2 new for this finding), `schema/SelfMatchCheckTest` (5) | A user with a write grant sets a colleague's `mail` on an account of hers, or hers on a colleague's entry: neither entry becomes hers, and the page says why; matching by an attribute no writer can change stays on; the form editor and the startup notices name the definition; with `SELF_MATCH_TRUST_WRITERS` a user who cannot change the attribute keeps self service | 2 fail |
| P2-GRP-06 | `GroupsTest.aGroupNestedInAnAdministratorsGroupIsGuardedToo` | An owner who is not an administrator cannot add a member or an owner to a group that is a member of the administrators' group, approve a request for it or join it; an administrator can; a group that is not nested is unaffected | fails |
| P2-GRP-05 | `MembershipEndDatesTest` (5 new cases) | A member moved to another unit outside the portal keeps the end date under the new DN and is expired there when due; a member who left the group another way leaves an audited drop; the old half of a portal rename goes without a drop on record; end dates and open requests follow a group below a renamed unit; approving a request of someone renamed since adds them under the new DN | 4 fail |
| P2-GRP-05 | `groups/MembershipExpiriesIndexTest.theMembersStableIdIsKeptWithTheRecord`, `SharedGroupAccessTest.theMembersStableIdIsKeptInTheTable` (PostgreSQL, migration V17), `ldap/DnsRebaseTest` (3) | The id survives a later write without one, in the file store and the table; `Dns.rebase` moves the entry and what is below it and nothing else, with escaped commas | new |
| P2-CLU-03 | `integration/ApiTokenOutageTest` (6 cases) | Past the limit a valid token is refused as unavailable, not as invalid; the filter answers 503 `store_unavailable` with `Retry-After`; the token works again when the database answers; limit 0 keeps the copy in use; the last use is not written while the database is away; a standalone installation is unaffected | 4 of 6 fail |
| P2-CLU-03 | `audit/AuditTokensConcurrencyTest.aTokenIsNotAcceptedFromACopyThatCouldNotBeCheckedForTooLong` | The same for audit pull tokens | fails |
| P2-FEC-06 | web `sso.test.tsx`, "a sign-out that fails" (3 cases) | A 503 and a request that never reaches the server leave the user in the application with the notice, and no unhandled rejection; *Try again* signs out once the API answers; *Stay signed in* puts the notice away; a 401 counts as signed out | 2 of 3 fail (the 401 case passed before) |

**Regression tests added by the review follow-up (`11fbba6`).** The table above describes the first commit (`94442fd`); these were added with the fixes of the independent review, and each was run against the first commit's code (the changed source file put back, then restored).

| Review point | Test | What it checks | On the first commit |
|---|---|---|---|
| 1 | `MembershipEndDatesTest.anEndDateClearedAfterARenameInThePortalStaysCleared` | Two members are renamed in the portal; an owner clears one end date and re-adds the other member without one: no end date is left, and the hourly run ends neither membership | fails |
| 2 | `MembershipEndDatesTest.anEndDateIsKeptWhileTheDirectoryCannotSayWhereTheMemberWent` | While the directory refuses the search by stable id, the end date is kept and nothing is audited; when it answers, the end date follows the member and the membership ends when due | fails |
| 3, 9, 13 | `schema/SelfMatchCheckTest` (3 new cases, 8 in all) | Matching by the user's DN gives a note, not a refusal; `mail;lang-en` counts as `mail`; the form editor warns on the matching definition's own form | all 3 fail with the two rules switched back |
| 4, 12 | web `sso.test.tsx`, "a sign-out that fails" (2 new cases, 5 in all) | After a failed sign-out and the end of the session, the next sign-in shows no notice; a 200 that is not the API's answer leaves the user signed in with the notice, and the API's own answer then signs out | both fail |
| 5, 8 | `config/TrustedForwardedHeaderFilterTest` (2 new cases, 7 in all) | An empty or blank secret file trusts nobody, and a filled one the web tier; an IPv6 range does not match an IPv4 peer with the same leading bytes, nor the reverse | both fail |
| 6 | CI job `helm`: the chart rendered with a 53-character release name | Every Service name is at most 63 characters | fails (71 characters) |
| 7 | `GroupsTest.aGroupTwoLevelsBelowAnAdministratorsGroupIsGuardedAndAMemberChangeInThePortalAsksAgain` | A group two levels below the administrators' group is guarded, and a member change in the portal makes the guard ask again instead of using the answer kept | fails |
| 11 | `integration/ApiTokenOutageTest` (2 new cases, 8 in all), `audit/AuditTokensConcurrencyTest` (2 new cases) | A limit under one minute is raised, zero stays off; a check that took longer than the limit does not make the copy fresh (API tokens and audit pull tokens); a pull is not held up by another pull's record of use | 3 fail; the floor case tests a method the first commit does not have |

**Measurements.** None were planned for this batch (no finding of it is a performance finding). Two costs it adds, stated from the code and not timed: a write of a time-limited membership makes one more batched directory search (the members' stable ids), and the administrators' group guard makes at most two directory reads per group a minute.

**How to repeat by hand.** P2-INF-01: with a proxy secret configured, `curl -H 'X-Forwarded-For: 203.0.113.9' http://<api>:8080/api/auth/login -d …` straight at the API port, then read `source.ip` of the `auth.login` event: it is the caller's address, not 203.0.113.9; the same request through the web tier keeps the client's. P2-CLU-03: with two replicas, stop PostgreSQL, wait past `DSP_TOKEN_OUTAGE_LIMIT`, call `/api/v1/…` with a valid token: 503 `store_unavailable`; start PostgreSQL: 200 within `DSP_CONFIG_REFRESH`. P2-GRP-05: give a member an end date, move the entry with `ldapmodrdn`/`ldapmodify` (`newsuperior`), run the hourly job (or wait): the end date is listed under the new DN and an event `group.membership-end-date` by `system` names the previous DN.

**Suites.** Backend with PostgreSQL: 1000 tests, 0 failures, 0 errors, 1 skipped by design. Web: 261 tests, typecheck and build pass.

### 7.11 Results after Batch P2-D (2026-12-23)

Code commit `82b3e05`. Backend: `1056` tests, 0 failures, 1 skipped (as before), with the PostgreSQL tests against a local PostgreSQL 16. Web: `266` tests, typecheck and production build pass.

**Regression tests added, and what each does on the code before the batch.** "Before" means the committed versions of the batch's changed production files put back in place, with the new tests; the run is `-Dtest=<classes>` as in §7.3.

| Finding | Test | On the code before |
|---|---|---|
| P2-ENT-01 | `ldap/LostAnswerTest` (9, one from the review), `LostAnswerApiTest` (2, one from the review) | 1 failure and 5 errors of 8 (the change is sent twice; the second's refusal is the answer); the API test gets 503 for a change that was made |
| P2-AUD-03, P2-FEP-03 | `AuditLogTest.anExportThatWasCutShortSaysSo`; two cases in `web/.../audit.test.tsx` | no header, no `-partial` name, no `truncated` detail; the page shows a success notice |
| P2-JOB-04, P2-JOB-06 | `ScanLimitTest` (5); `web/.../compare-results.test.tsx` (2) | 4 failures and 1 error of 5 (keys of a cut source are "missing"; a source of exactly the limit is marked cut); 1 of 2 web cases fails |
| P2-AUD-05, P2-AUD-08 | `audit/SplunkStallTest` (8) | 4 failures and 2 errors of 8: the two stalled sends run into the test's 30 s limit, stopping does not end a send, an endless answer is read on, the token's line break reaches the error text |
| P2-AUD-06 | `audit/SharedAuditVerifyTest` (3, PostgreSQL) | cannot be compiled against the code before (it drives the paged walk); the finding's probe reproduced the false "broken at seq" |
| P2-AUD-09 | `AuditChainTest.aForgedLineWithoutAPrevHashIsReportedAsBroken` | `StringIndexOutOfBoundsException` inside the check |
| P2-AUD-07 | `FileAuditStoreFailureTest`, two cases (a third from the review, below) | `ClosedByInterruptException`, then `ClosedChannelException` for every later event |
| P2-AUD-10 | `FileAuditStoreFailureTest.whenTheCutAfterAFailedSyncFailsTooNothingIsAppendedUntilItWorks` | cannot be compiled (it overrides the cut); the finding's probe shows sequence number 4 written twice |
| P2-AUD-11 | `AuditGroupCommitTest.anErrorFromAnOutputDoesNotStopTheLinesAfterIt`; `.theOutputQueueSaysWhatWaitsAndWhatWasDropped`; `config/AuditHealthTest`; assertions in `AuditLogTest` | the first fails (the thread ends at the failing line); the status assertion fails (`dropped` missing); the others use new members |
| P2-JOB-03 | `jobs/JobRetentionTest` (5); `jobs/JobHousekeepingTest.aJobAnsweredWithinItsRequestIsDroppedOnceNothingCanReuseIt` | all 5 fail: another user's result is gone ("Job not found") after 150 quick requests at a cap of 50 and after 520 at the default cap of 500; the user who fills the list evicts the other's two results; the key is the request text; an administrator's result is reused |
| P2-JOB-05 | `JobsTest.aResultIsRecheckedWhenItsChartNamedTheDirectoryBySlug`; `.aMetricsResultComputedAsAnAdministratorIsForAdministratorsOnly` | `reads` is missing and the result is served after the grant is removed; 200 instead of 403 |
| P2-JOB-07, P2-CLU-07 | `AnalysisRunsTest` (two cases); `SharedStoreTest.aTargetsRunsAreCancelledOnTheReplicaThatRunsThem`; one new case each in `AnalysisResultStoreTest` and `SharedAnalysisResultStoreTest` | both `AnalysisRunsTest` cases fail (the run succeeds and its result is stored under the deleted id); the others use new members |
| P2-JOB-08 | `AnalysisRunsTest.aCheckWhosePatternIsSlowOnEveryValueStopsAtItsTimeAndSaysSo`; `JobHousekeepingTest.anAnalysisPastItsTimeLimitIsStoppedAndAnImportIsNot` | no warning after 2.2 s of matching (every value tried, 50 ms each); the second uses a new member |
| P2-JOB-09 | `SharedStoreTest.joiningARunningJobRemovesNoSharedCopyUnderTheLock` (PostgreSQL) | `list` does not answer within 1 s while the delete waits for a locked row |

**Tests for what the review of the batch found** (each fails with its fix switched off in place, and passes with it):

| Review finding | Test | With the fix off |
|---|---|---|
| Interrupt during a write while another writer's event waits for its sync | `FileAuditStoreFailureTest.anInterruptDuringAWriteLeavesNoOtherWritersUnstoredEventInTheFile` | the other writer's line stays in the file although its append failed |
| Missing required value not reported once the pattern's time is used up | `AnalysisRunsTest.aRequiredFieldIsStillReportedMissingOnceItsPatternUsedUpItsTime` | none of the five entries without a value is reported |
| Time limit set so high that it overflows | `JobHousekeepingTest.aTimeLimitSetAbsurdlyHighStillLetsJobsRunAndEnd` | the limit is not capped; the job never ends |
| Rename to another spelling reported as made without being sent | `LostAnswerTest.aRenameToAnotherSpellingThatWasNeverSentIsSentNotReportedAsMade` | the rename returns the new name with nothing sent again |
| A send ended by stopping the output recorded as a failed delivery | `SplunkStallTest`, assertions in both stop cases | `failingSince` and `lastError` are set after the stop |
| Unanswered rename after other changes reported as "not renamed" | `LostAnswerApiTest.aRenameWithoutAnAnswerAfterOtherChangesWereSavedIsReportedAsNotKnown` | the message says "was not renamed" and the event has no `outcome` |
| Start-up sweep with no analysis defined | `AnalysisResultStoreTest`, new assertions | the stored result is removed |

**Reproduce.**

```
cd backend
DSP_TEST_DATABASE_URL='jdbc:postgresql://127.0.0.1:55432/postgres' DSP_TEST_DATABASE_USERNAME=dsp DSP_TEST_DATABASE_PASSWORD=x \
  ./mvnw -B -o test -Dtest='LostAnswerTest,LostAnswerApiTest,ScanLimitTest,SplunkStallTest,SharedAuditVerifyTest,AuditChainTest,FileAuditStoreFailureTest,AuditGroupCommitTest,AuditHealthTest,AuditLogTest,JobRetentionTest,JobHousekeepingTest,JobsTest,AnalysisRunsTest,AnalysisResultStoreTest,SharedAnalysisResultStoreTest,SharedStoreTest'
npm test -w web -- --run src/components/__tests__/audit.test.tsx src/components/__tests__/compare-results.test.tsx
```

**Acceptance criteria of the plan rows.** R2-3.1: each write reaches the directory once, and the response and the audit event match the directory (`LostAnswerTest`, `LostAnswerApiTest`). R2-3.2: the regression tests of the findings (above). R2-3.3: the probes of each finding as tests (above; P2-AUD-06 and P2-AUD-10 could not be run against the code before). R2-3.4: 520 quick requests leave another user's unsaved result readable (`JobRetentionTest.fiveHundredAndTwentyQuickRequestsAtTheDefaultCapLeaveAnotherUsersResult`), and the tests of the findings.

**No benchmark was repeated:** the batch changes failure paths and housekeeping, not the measured paths of §7.2. The one added cost on a normal path is none; on an unanswered write it is one read of the entry.

**Not measured or verified here:** how long a real directory takes to answer the read-back after a lost answer; the Splunk deadline against a real collector; the startup sweep on a store with many results (it lists the stored results once and reads no result).

### 7.12 Results after Batch P2-E (2026-12-23)

Code commits `7cdfada`, `6dfe9d8` and `3d871d8`. Backend: `1085` tests, 0 failures, 1 skipped (as before), with the PostgreSQL tests against a local PostgreSQL 16. Web: `312` tests, typecheck and production build pass.

**M-5 repeated (webhook backlog with the shared database).** Same data as the second-pass measurement: 200,000 deliveries waiting for one webhook whose receiver is down, 200 due deliveries for 20 healthy webhooks, PostgreSQL 16 on this machine (4 vCPUs, `fsync` off), statements timed with `EXPLAIN (ANALYZE, WAL)`.

| Step | Before the batch | After |
|---|---|---|
| Claim the due deliveries | 146 ms; 200,000 rows read and removed by the filter | 5.9 ms; the held webhook is skipped through the index |
| One failed attempt at the dead receiver | 3,037 ms; 1,215,152 WAL records, 478 MB of WAL (every waiting delivery rewritten) | hold 0.36 ms (3 WAL records, 551 bytes) + the delivery in place 0.16 ms (6 WAL records, 26.8 kB) |

The "before" figures were measured again on this data and differ from the second-pass report's (2,753 ms and 222 MB for the reschedule, 584 ms for the claim): the table was rebuilt for this run, and the rewrite then logs whole pages. The comparison in the table is between two runs on the same data.

**Printed by the tests (this machine, not a benchmark).**

| What | Result |
|---|---|
| A send run with 50,000 deliveries waiting for a dead receiver, shared outbox | 1.03 s, of which 1 s is the send's own deadline; file outbox with 20,000: about 1.1 s |
| Largest plan node of the claim with that backlog | 2 rows |
| Cancelling 50,000 waiting deliveries: time until the request is answered | 51 ms (file outbox, 20,000: 11 ms) |
| 12 webhooks failing at once: their holds end spread over | 4.3 s |
| 100 lookups of a governance console that answers each in 20 ms | all 100 answered in about 0.43 s (before: 16 on the first view) |
| The states of 10 requests of a console that answers each in 300 ms | about 0.32 s (one after the other: 3 s) |

**Regression tests added, and what each does without its fix.** For this batch "without the fix" means the fix switched off in place (the one statement that carries it reverted) with the new tests; the file is restored afterwards and compared with the commit.

| Finding | Test | Without the fix |
|---|---|---|
| P2-CLU-01 | `SharedStoreTest.theDeliveryTableSkipsWebhooksWhenClaimingAndHoldsAWebhookAsAWhole`, `.aLargeBacklogForADeadReceiverIsLeftAloneWithTheSharedOutbox`, `.deliveriesThatWaitedTooLongAreFailedAndAuditedWithTheSharedOutbox` (PostgreSQL) | with the hold moving the backlog again, the backlog test fails (the waiting rows changed); with expiry off, the expiry test fails |
| P2-CLU-02 | `WebhookLimitsTest.theFileOutboxSharesItsRoomAmongWebhooks`, `.writingTheFileDoesNotHoldUpQueueing`, `.theFileOutboxSkipsWebhooksWhenClaimingAndHoldsAWebhookAsAWhole`; `WebhooksTest.oneWebhooksBacklogLeavesRoomForAnothers`, `.theDeliveryLogShowsTheHoldAndATestEventEndsIt`, `.deliveriesThatWaitedTooLongAreFailedAndAudited`, `.aLargeBacklogForADeadReceiverIsLeftAlone` | no sharing: the second webhook's event is refused; write under the lock: queueing waits for the write; hold moving the backlog: the backlog test fails |
| P2-GRP-02 | `GovernanceClientTest.anAnswerThatStallsHalfWayFailsLikeAnyOther`, `.stalledLookupsOfAListGiveTheirPermitsBack`, `.aProbeWhoseAnswerStallsDoesNotKeepTheBreakerShut` | with the body deadline and the backstop off, the three run into the test's limit |
| P2-GRP-04 | `GovernanceClientTest.aListOfAHundredGroupsAsksAboutThemAllWithinItsBudget`, `.aListWaitingForItsTurnStillEndsWithinItsBudget` | without waiting for a permit, 16 of 100 are answered |
| P2-GRP-10 | `GovernanceClientTest.theStatesOfSeveralRequestsAreAskedForTogether`, `.statesTheConsoleDoesNotGiveInTimeAreLeftOut`; `GovernedRequestsTest.myRequestsDoesNotWaitForASlowConsole` | with a 30 s budget, "My requests" waits for the console |
| P2-FEP-04 (server) | `AuditSearchTest.aNewerSearchOfTheSamePageReplacesTheOlderOne`; header assertions in `AuditLogTest` | with the replace check off, the third search gets 429 instead of replacing the first |
| P2-FEC-07, P2-FEP-04 (web) | `web/src/api/__tests__/request-cancel.test.tsx` (11 at the first commit; 14 with the review's); `audit.test.tsx` "says when the search places are taken and offers to try again" | no signal passed to the request: 2 fail; no job cancel: 4; always cancel on leaving: 1; no retry of a busy answer: 3; no check that the chart is still shown: 1; finished jobs cancelled too: 1; no scope header: 1 |
| P2-FEP-01 | `web/src/components/__tests__/editor-per-item.test.tsx` (3) | one analysis editor for every address: 2 fail (B's page shows A's name; Save would send it to B); creation not reported to the loader: 1; one dashboard editor: 1 |
| P2-FEP-02 | `LicenseModesTest.namesTheDirectoriesForThePermissionsPageWithoutTheFormBuilder`; `permissions.test.tsx` "names the directories without the form builder", "says that the directories could not be read, not that there are none" | the page reading the form builder's list: all 6 page tests fail; the old empty state: "No directory definitions" is shown for a list that failed |
| P2-FEP-05 | `permissions.test.tsx` "offers only people found in the directory now chosen", "does not search before it knows which directories there are" | previous list kept: the other directory's person is still offered; no wait: a search without a directory is sent |
| P2-FEP-06 | `web/src/components/__tests__/form-editor.test.tsx`: "shows what the server warned about when the form was saved", "shows a new form's save warnings on the page it then opens", "says nothing more when the server has no warnings" | warnings dropped: the first fails; not handed to the new page: the second fails |
| P2-FEC-01 | `form-editor.test.tsx`: "keeps the form when a directory search loses its search base or stored value", "reports a directory search without a search base or stored value instead of failing" | key removed when emptied: the saved form lacks the setting; `lintForm` not tolerant: `TypeError` |
| P2-FEC-04 | eight patterns in `shared/fixtures/validation-parity.json`, run by `ValidationParityTest` (server) and `validation-parity.test.ts` (browser, 102 cases) | on the translator before: the server passes all eight, the browser fails all eight |
| P2-FEC-05 | `web/src/components/__tests__/widget-editor.test.tsx` (3) | filter trimmed while typing: "(title=SoftwareEngineer)"; numbers brought into range per keystroke: "15" reads 25, and an emptied box snaps back to its default |

**Tests for what the review found (follow-up commit), and what each does with its fix switched off.**

| Review finding | Test | Without the fix |
|---|---|---|
| Cancelled backlog waits for the delivery thread | `WebhooksTest.aCancelledBacklogDoesNotWaitForTheDeliveryThread`, `SharedStoreTest.aCancelledBacklogDoesNotWaitForTheDeliveryThreadWithTheSharedOutbox` | both fail: the backlog is still waiting while the other receiver's deliveries go out |
| Hold shortened by the attempt | `WebhooksTest.theHoldCountsFromTheEndOfTheAttempt`, `SharedStoreTest.theHoldCountsFromTheEndOfTheAttemptWithTheSharedOutbox` | both fail: the hold ends 2 s early (the test's send deadline) |
| Expiry of a delivery being sent | `SharedStoreTest.expiryPassesOverADeliveryAnotherReplicaIsSending` | fails: the leased delivery is expired and its 204 is not recorded |
| Claim waits for another replica's claim | `SharedStoreTest.aDeliveryBeingClaimedIsPassedOverByAnotherReplicaAtOnce` | without `SKIP LOCKED` the second claim waits for the first transaction |
| Secret or URL change keeps the hold | `WebhooksTest.changingTheAddressOrTheSecretEndsTheHold` | fails for each of the two when switched off separately |
| Scope key without the person | `AuditSearchScopeTest.thePagesIdIsScopedToThePerson` | fails |
| Every search waits in steps | `AuditSearchTest.searchesWithoutAScopeAreServedInTheOrderTheyCame` | fails in 3 of 3 runs (served out of order); passes in 3 of 3 with the fix |
| Carried warnings shown again | `form-editor.test.tsx` "shows carried warnings only for the form as that save left it" | fails |
| Second tab's chart cancelled | `request-cancel.test.tsx` "is left running: the server gave both tabs the same job", "is cancelled when no other tab says it wants it", "this tab says so for the job it shows, and for no other" | cancelling without asking: the first fails; a tab that does not answer: the third fails |
| Notice gone during a retry | `audit.test.tsx` "keeps the notice and the pressed button while trying again" | fails |
| Number box drops -5, 3.5, 1e3, 12.0 | `widget-editor.test.tsx` "brings … into range when the box is left" (5 cases) | 4 fail (the fifth, 0, was handled before) |
| Created analysis remembered | `editor-per-item.test.tsx` "goes on in the same editor when a new analysis is saved" (extended) | fails: the draft's name is shown under the created analysis's address |
| Assertion that could not fail | `permissions.test.tsx` "keeps the people found while the next search of the same directory runs" | fails with the placeholder rule removed |

**V18 index build, measured.** A scratch database with the delivery table of migration V3 filled with 2,000,000 finished and 20,000 waiting deliveries (600-character payloads; table 1,579 MB), PostgreSQL 16 on this machine (4 vCPUs, local NVMe, `fsync` off, 64 MB maintenance memory, 2 parallel workers): the migration's `CREATE INDEX` took 1,220 ms after a server restart with the operating system's cache dropped, and 312 ms with the table in memory. How long a concurrent writer waits was not timed (the build takes PostgreSQL's SHARE lock, so it waits for the build to end).

**Reproduce.**

```
cd backend
DSP_TEST_DATABASE_URL='jdbc:postgresql://127.0.0.1:55432/postgres' DSP_TEST_DATABASE_USERNAME=dsp DSP_TEST_DATABASE_PASSWORD=x \
  ./mvnw -B -o test -Dtest='SharedStoreTest,SharedWebhookOutboxTest,WebhookThroughputTest,WebhooksTest,WebhookLimitsTest,GovernanceClientTest,GovernedRequestsTest,AuditSearchTest,AuditLogTest,ValidationParityTest,LicenseModesTest$Features'
cd .. && npm test -w web -- --run src/api/__tests__/request-cancel.test.tsx src/components/__tests__/audit.test.tsx src/components/__tests__/editor-per-item.test.tsx src/components/__tests__/permissions.test.tsx src/components/__tests__/form-editor.test.tsx src/components/__tests__/widget-editor.test.tsx src/__tests__/validation-parity.test.ts
```

M-5, in a scratch database that holds the tables of migrations V3 and V18 (never a database in use):

```sql
INSERT INTO dsp_webhook_delivery (id, webhook_id, event_id, event_type, payload, status, attempts, next_attempt_at, created_at)
SELECT gen_random_uuid()::text, 'dead0000-0000-0000-0000-000000000000', 'e' || g, 'entry.updated', repeat('x', 600), 'pending', 3,
       now() - interval '1 minute', now() - g * interval '1 second'
FROM generate_series(1, 200000) g;
INSERT INTO dsp_webhook_delivery (id, webhook_id, event_id, event_type, payload, status, attempts, next_attempt_at, created_at)
SELECT gen_random_uuid()::text, lpad((g % 20)::text, 8, '0') || '-0000-0000-0000-000000000000', 'h' || g, 'entry.updated', repeat('x', 600), 'pending', 0,
       now() - interval '1 second', now() - interval '1 second'
FROM generate_series(1, 200) g;
ANALYZE dsp_webhook_delivery;
```

Then run, each under `EXPLAIN (ANALYZE, BUFFERS, WAL)` and inside a transaction that is rolled back: for "before", the previous release's claim (`UPDATE … WHERE id IN (SELECT id … WHERE status = 'pending' AND next_attempt_at <= now() AND webhook_id NOT IN (<the dead one>) ORDER BY next_attempt_at, created_at, id LIMIT 200 FOR UPDATE SKIP LOCKED)`) and its reschedule (`UPDATE dsp_webhook_delivery SET next_attempt_at = now() + interval '30 seconds' WHERE webhook_id = <the dead one> AND status = 'pending' AND next_attempt_at < now() + interval '30 seconds'`); for "after", the three statements of `JdbcDeliveries` (`hold`, `recordInPlace`, `claim`) with the same values.

**Acceptance criteria of the plan rows.** R2-2.5: M-5's reschedule is constant in the backlog (met: 0.5 ms and 27 kB at 200,000 waiting, and the tests assert that the waiting rows are unchanged) and the claim does not read the backlog (met: 2 rows in its largest plan node). R2-2.6: a stalled body ends at the deadline and a list of 100 groups is answered whole within its budget (met, tests above). R2-2.7: five quick changes leave one computation running, and a replaced audit search frees its place (met, tests above). R2-3.5: the regression tests of the findings (above).

**Not measured or verified here:** the V18 index build on a production database (the figure above is from local storage with the table in one piece); a backlog of millions on real storage; a receiver down for days in production; a real governance console; the audit search's replacement behind several replicas (it works per replica); browsers other than the test DOM for the editor fixes.

### 7.13 Results after Batch P2-F (2026-12-23)

Code commit `bf5dcdc`, follow-up `1925291` after the independent review. Backend: `1096` tests, 0 failures, 1 skipped (as before), with the PostgreSQL tests required and run against a local PostgreSQL 16 (163 tests in 19 classes). Web: `312` tests, typecheck and production build pass. **Nothing in this section ran in a container, on a cluster or on GitHub**; what needs those is listed in AUDIT_COVERAGE §10.14.

**M-6 completed: the collector under the default memory limit (P2-INF-04).** The demo server in a memory cgroup of 1,536 MiB on this machine (4 vCPUs, JDK 21.0.13), 20,008 people imported, 40 s of warm-up, then 180 s of load: six sessions paging a sorted list, two exporting the directory as CSV, one exporting the audit trail, and a probe asking `/api/info` every 50 ms. Pauses are read from the GC log from the start of the measured load; the probe shows what a client sees.

| JVM options | Pauses (count, total) | Longest pause | Full collections | Probe p99 / max | List pages a second | Exports a second | Peak memory of the cgroup |
|---|---|---|---|---|---|---|---|
| as before: the JVM's choice (serial), heap 75% | 2,157, 47.8 s | 435 ms | 36, up to 435 ms | 354 ms / 460 ms | 7.7 | 0.5 | 1,106 MiB |
| `-XX:+UseG1GC`, heap 75% | 921, 8.4 s | 21.5 ms | none | 35.5 ms / 56.5 ms | 8.2 | 0.3 | 1,487 MiB |
| **`-XX:+UseG1GC`, heap 60% (chosen)** | 1,002, 8.9 s | 21.9 ms | none | 35.9 ms / 53.4 ms | 7.6 | 0.3 | 1,311 MiB |
| `-XX:+UseParallelGC`, heap 75% | 1,653, 19.3 s | 328 ms | 25, up to 328 ms | 33.7 ms / 293 ms | 12.1 | 0.6 | 1,536 MiB (the limit) |

No request failed and no `OutOfMemoryError` was logged in any run. Reading: the serial collector stops every request for up to 0.4 s, 36 times in three minutes; G1 removes those stalls. G1 with the old 75% heap left 49 MiB under the limit, which a cgroup kill would turn into an exit without a `system.stopped` audit event, so the heap share went to 60%. The cost of the choice is visible in the table: exports run at 0.3 a second instead of 0.5, and the memory a chart job may use falls with the heap (58 MB instead of 72 MB a job at this limit). The parallel collector had the best throughput and was not chosen: it stalls like the serial one and ran at the memory limit. One load, one machine: an installation with other proportions can set its own `JAVA_OPTS`.

Reproduce: start `com.winllc.dsp.A11yDemoServer` in a memory cgroup with the limit, the options and `-Xlog:gc*,safepoint:file=gc.log:uptime,level,tags`; import 20,000 people through `/api/directories/{id}/import`; run the load above; read the lines `Pause …ms` after the warm-up from `gc.log`, and `memory.max_usage_in_bytes` of the cgroup.

**Web tier: compression through a proxy, and temporary files (P2-INF-15, P2-INF-17).** nginx 1.24.0 on this machine with the rendered site of the commit before the batch and of the batch, in front of a stand-in API; `Accept-Encoding: gzip` on every request. Run twice with the same result.

| Request | Before | After |
|---|---|---|
| Vendor script, HTTP/1.1 direct | gzip, 92,430 bytes | gzip, 92,430 bytes |
| Vendor script, HTTP/1.0 | not compressed, 296,138 bytes | gzip, 92,430 bytes |
| Vendor script, HTTP/1.1 with `Via: 1.1 lb` | not compressed, 296,138 bytes | gzip, 92,430 bytes |
| API answer (JSON), HTTP/1.0 or with `Via` | not compressed, 336,170 bytes | gzip, 28,960 bytes |
| One 100 MiB download read at 500 kB/s: peak of nginx's temporary files | 96.0 MiB | 8.0 MiB |
| Three such downloads at once | 286.2 MiB | 24.0 MiB |
| The same downloads: when the API has finished writing | after 0.1 to 0.2 s | not within the 20 s watched: the API writes as the client reads |
| One 4 MiB download read at 500 kB/s | no temporary file; API done at once | the same |

The last-but-one row is the cost of the limit: an answer larger than 8 MB to a slow client keeps its API thread for the length of the download. Before, the web container's memory paid instead (in the containers `/tmp` is memory inside its 256 MB limit).

**Delivery scripts against their previous versions.**

| Check | New | Previous |
|---|---|---|
| `scripts/test-native-install.sh` (ten scenarios: new install, settings reach the site, a refused site with and without a previous one, upgrade with and without `--start`, a backup that cannot be written, the same version again, an unknown option, a refused setting after the stop) | 49 passed, 0 failed | 17 passed, 32 failed |
| `scripts/test-package-backup.sh` (eleven cases: live and stopped backup, a file that changes while it is read, a failing tar, archive modes, the license archive, restore with and without it, upgrade order, an upgrade that ends early) | 34 passed, 0 failed | 15 passed, 19 failed |
| A 16 KB cookie through the native site | 200 | 400 |
| A 6 MB upload with `MAX_BODY_SIZE=20m` in `portal.env` | passed on to the API | 413 (the setting was ignored) |

**After the independent review (follow-up `1925291`).** Both scripts gained a case for each defect the review found, and each new case fails on the scripts of `bf5dcdc`:

| Check | With the follow-up | Scripts of `bf5dcdc` |
|---|---|---|
| `scripts/test-native-install.sh` (14 scenarios; new: a refused setting on an upgrade with `--start` stops nothing; Windows line ends and `ENS_CSP_REPORT_ONLY=TRUE`; a site changed by hand is kept past two runs; a changed listening address restarts nginx; the archive holds a linked data directory's target and `AUDIT_DIR`) | 70 passed, 0 failed | 55 passed, 15 failed |
| `scripts/test-package-backup.sh` (16 cases; new: a piped yes leaves the license volume alone and `--with-license` replaces it; images that cannot be fetched stop the upgrade before the API; images are fetched before the stop; a start that fails before and after the new API exists; the whole help) | 54 passed, 0 failed | 41 passed, 13 failed |
| The chart as a dependency with `condition: directory-services-portal.enabled` | renders | *Additional property enabled is not allowed* |
| The rehearsal's sequence of `scripts/release-images.sh` (real `buildx imagetools`, local registry stand-in): `latest` and `<major>.<minor>` follow a release, a pre-release moves neither | passes, no annotation | fails: `latest` is not the build |

Run them: `scripts/package.sh --target native --skip-build --version 9.9.9 --output <dir> --keep`, then as root on a machine **without** a portal installed `scripts/test-native-install.sh <dir>/directory-services-portal-9.9.9-native` (it installs into `/opt`, `/etc` and `/var`, removes what it installed, and refuses to start where a portal is installed); `scripts/package.sh --no-images --skip-build --registry ghcr.io/winllc --version 9.9.9 --output <dir> --keep`, then `scripts/test-package-backup.sh <dir>/directory-services-portal-9.9.9-docker` (a stand-in engine; needs no root).

**Changed tests fail without their guard (R2-3.7).**

| Test | Switched off | Result |
|---|---|---|
| `GovernanceClientTest.theTokenIsNotSentOverHttpToAnotherHost` | the client's refusal to call the console over a transport that is not secure | fails: the stub answers the lookup |
| `AuditPruneConcurrencyTest.appendsAndSearchesGoOnWhileOldEventsArePruned` | the prune made to hold the lock that appends take | fails after its 20 s wait: no append ends while the prune is held |
| `BuildVersionTest.theInfoEndpointAndTheAuditEventsReportTheBuildsVersion` | a constant put back in `InfoController` | fails |
| `UpgradedDatabaseTest` | the column V17 adds made `NOT NULL` without a default | fails at start: "column … contains null values" |
| The classes with `@SharedDatabaseTest`, run with `DSP_TEST_DATABASE_REQUIRED=true` and neither Docker nor a server | – | the class fails with "The PostgreSQL tests are required here"; without the variable it is skipped |
| CI's "Check that the PostgreSQL tests ran", on the reports of a run that held no PostgreSQL test | – | fails and names the 19 classes |
| `ConcurrentEditsTest` after `AuditLogTest` (alphabetical order) | – | failed in the first fixed-order run, before earlier sign-in failures were cleared between tests |

The first three were run again on 2026-12-23 against the committed code, each with its guard switched off in place and restored afterwards.

**Random order.** `./mvnw -B test -Dsurefire.runOrder=random -Dsurefire.runOrder.random.seed=<seed>` with seeds 101, 2027 and 77777: 1096 tests, 0 failures, 0 errors, 1 skipped, each. The weekly workflow `test-order.yml` does the same with a new seed and prints it.

**Release tagging, rehearsed on this machine (R2-4.1).** `scripts/release-images.sh` against a local registry stand-in: a free version is tagged and read back; the same build again is accepted; another build under the same version is refused; `ALLOW_REPLACE` naming another version is refused and naming this one replaces; a pre-release gets no `major.minor` tag; a candidate whose digest differs from the one handed over is refused; a registry that does not answer stops the script instead of reading as "free". The release job's settings check and already-released check were run as shell with a stand-in `aws` for: the present settings (no GPG key, long-lived keys: warnings, release goes on), `RELEASE_REQUIRE_GPG` without a key (refused), no AWS access at all (refused), the bucket holding the same checksums (goes on), other checksums (refused), other checksums with the version named in `RELEASE_ALLOW_REPLACE` (goes on with a warning). **None of this is the job running on GitHub.**

**Acceptance for a dry run on a pre-release tag** (to be done by someone who may push tags, before the next release): push `v<next>-rc1`; in the run, the `image` job's log shows pushes of `candidate-…` tags only; the `release` job waits for approval; after approval `docker buildx imagetools inspect ghcr.io/winllc/directory-services-portal-api:<version>` gives the digest the `image` job printed; the `cosign verify` command of the README passes; `/api/info` of the image reports `<version>`; re-running the whole workflow for the same tag is refused at "Check that this version is not released already" (a re-run of the `release` job alone, with the same images, goes through). After the follow-up, also: the rc tag leaves `latest` and `<major>.<minor>` where they were; on the release that follows, both resolve to the released digest, `cosign verify` passes for it, and `docker inspect` of the released image shows the release's version in `org.opencontainers.image.version`.

**Proposed acceptance criteria, still open after this batch.** R2-4.1 as above. R2-3.6: the first CI run on a pull request shows the collector, compression, log and stop-time steps green on real engines.

### 7.14 Results after Batch P2-G (2026-12-23)

Code commit `b79a20a`, follow-up `67678ed` after the independent review. Backend: 1,126 tests at the code commit and 1,173 after the follow-up (the second number includes the tests of Batch P2-H, committed in between), 0 failures, 1 skipped (as before), with the PostgreSQL tests required and run against a local PostgreSQL 16. The web client was not changed. Nothing here ran in a container or on GitHub.

**Each new test fails without its fix.** "Old code" is the commit before the batch in a separate working copy; "fix off" is the fix disabled in place and restored afterwards.

| Finding | Test | Without the fix |
|---|---|---|
| R2-4.3 | `RequestRulesTest` (3) | Passes only because every call site was moved; a direct `getRemoteAddr()`, `getRequestURI()` or `acquireShared(` in another class fails it, naming file and line |
| P2-SEC-04 | `SignInDirectoryErrorsTest` (2) | Old code: a bind refused with result 53 is answered 502 with the directory's text, not 401, and is not counted |
| P2-SEC-05 | `RevocationFetcherTest.aTlsHandshakeThatTricklesIsCutOffAtTheDeadline` | Old code: the fetch ran 19 s against a 2 s deadline |
| P2-SEC-05 | `RevocationFailureMemoTest` (2) | Old code: the next check of the same responder fails with "it did not answer a moment ago" |
| P2-SEC-06 | `IntegrationApiTest.invalidTokensFromOneIpv6NetworkShareOneLimitAndTheRefusalsAreAudited` | Old code: "expected: 10 but was: 100" (every address of the /64 had its own limit) |
| P2-SEC-07 | `scripts/test-nginx-client-network.sh` | Previous templates: "the template has no $dsp_client_network map". One rule removed: 1,446 of 20,034 addresses keyed wrongly |
| P2-SEC-08 | `SafeRegexTest.aLookbehindBehindWhiteSpaceAndCommentsIsFoundAsJavaReadsIt`, `aLongStoredPatternIsReadForALookbehindInLinearTime` | Old code: `(?xd)(?<#c\u2028\n=a)b` is overlooked; the long patterns run into the 5 s limit (133 s for one of them alone) |
| P2-BUILD-02 | CI's `api-libraries` scan and the image scan | First CI run of the pull request: both fail on CVE-2026-59414 and CVE-2026-118028 |
| P2-ENT-06 | `CsvGuardTest` (4) | Fix off: 3 of 4 fail (`x;=1+1;` unguarded; `a;'=b` does not come back; a random value) |
| P2-ENT-09 | `DirectoryOptionsTest.passwordAttributesCantBeTestedByAStoredFilter` | Fix off: the first filter, `(userPassword=x)`, is accepted |
| P2-GRP-11 | `SharedAccessRequestsTest.withdrawnRequestsDoNotPushDecisionsOutOfTheKeptHistory` | Fix off, either store: the approved request is no longer in the history |
| P2-GRP-12 | `GovernedRequestsTest.aUserNamedSystemDoesNotSeeTheRequestsThePortalClosed`, `SharedAccessRequestsTest.whatThePortalClosedIsNoUsersDecisionInEitherStore` | Fix off: the portal's rows are returned to the user `system` |

**After the independent review (follow-up commit).** The same two ways of showing a failure.

| Review finding | Test | Without the fix |
|---|---|---|
| 1 Limit buckets | `ApiRateLimiterTest` (5) | First commit's limiter: 3 of 5 fail (a new client's sign-in is refused once the map is full of one-request buckets) |
| 2 Directory faults at sign-in | `SignInDirectoryErrorsTest.aBindThatFailsForTheDirectorysOwnReasonsIsNotAWrongPassword`, `BindFaultTest` (2) | Not run against the first commit: the helper the unit test calls is new. The first commit answers these codes 401 and counts them (read in the code and reported by the review with a reproduction) |
| 3 The `dn` column | `TransferTest.anExportedDnThatNeededAGuardIsFoundAgainOnImport` | Fix off: the import reports one failed row (entry not found) |
| 4 Withdrawn total | `SharedAccessRequestsTest.oneRequestersManyWithdrawalsDoNotRemoveTheOthers` | The first commit's count: the other requesters' withdrawn requests are gone from the table |
| 6 Quote before a formula | `CsvGuardTest.aQuoteBeforeTheFormulaDoesNotHideIt` | Fix off: `x;"=1+1` is written without a guard |
| 7 IPv4-mapped addresses | `RequestClientTest` (2) | Not run against the first commit; the first commit's key for `::ffff:192.0.2.10` is the /64 of the mapped form, as the review showed |
| 8, 9a Stored filters | `DirectoryOptionsTest.passwordAttributesCantBeTestedByAStoredFilter` | Name reading off: `(userPassword =a*)` is accepted. Group-filter check off: `groups.requestFilter` is accepted |
| 9b Startup notice | `StoredPatternNoticesTest.storedDirectoryFiltersThatTestPasswordsAreNamed` | New behaviour; no "before" |
| 11 Name lookups | `RevocationFetcherTest.aNameThatDoesNotResolveDoesNotHoldUpTheLookupOfAnother` | First commit's fetcher: the healthy name's lookup times out behind four lookups of the dead one |
| nit, nginx zones | `scripts/test-nginx-client-network.sh` | One of the entrypoint's zones keyed by `$binary_remote_addr`: "2 limit zone(s), 1 of them counted by $dsp_client_network", exit 1 |

**A spreadsheet reading the export (P2-ENT-06).** LibreOffice Calc 24.2.7 headless read a seven-line CSV written the way the portal writes one (comma-separated, values quoted) with `;` as its only separator, and wrote the cells back out. The line `a,"x;=1+1;y"` gives three cells, the middle one computed (2). The guarded line `a,"x;'=1+1;y"` gives the text `'=1+1`. The line with a quote before the formula, `a,"x;""=1+1;y"`, gives the text `"=1+1;y` (not computed, with or without a guard). Reproduce: `soffice --headless --convert-to 'csv:Text - txt - csv (StarCalc):124,39,76,1' --infilter='Text - txt - csv (StarCalc):59,34,76,1' --outdir out in/semi.csv`, then read `out/semi.csv`. Excel was not available; the semicolon is its list separator in many locales, which is the case the guard is for.

**Known limit of `RequestRulesTest`.** It reads the sources line by line for direct calls; a method reference (`HttpServletRequest::getRemoteAddr`) or a call through a constant would pass it. It guards against the plain mistake only.

**The web tier's limit key, checked against a real nginx (P2-SEC-07).** Reproduce with `scripts/test-nginx-client-network.sh` (needs `nginx`, `python3` and `curl`; it starts nginx on a free local port and stops it). For each template it sends 34 chosen addresses and 20,000 random ones (seeded; many with runs of zero groups, where nginx shortens the address) as the client address through `X-Forwarded-For` from a trusted peer, reads back the key, and compares it with the network computed independently. Result here with nginx 1.24.0: `templates: 20034 addresses, 10826 keys: every IPv6 address counts as its /64, every other as itself`, and the same for `templates-mtls`; a limit of 2 requests is shared by two addresses of one /64 and not by a neighbour. About 6 s.

**Acceptance criteria met.** R2-4.3: the tests of R2-1.3 (`EncodedPathTest`), R2-1.4 (`AccessDenialsTest`, `SsoOidcTest`, `SsoSamlTest`) and R2-1.6 (`ForwardedHeadersTest`, `TrustedForwardedHeaderFilterTest`) pass unchanged; `LoginThrottleTest` changed only in the class it calls and gained the bracketed cases. R2-5.1: one regression test per finding, above.

### 7.15 Results after Batch P2-H (2026-12-23)

Code commit `0b7c0e0`. Backend: 1,157 tests, 0 failures, 1 skipped (as before), with the PostgreSQL tests required and run against a local PostgreSQL 16. The web client was not changed.

**Each new test without its fix.** "Earlier code" is the commit before the batch (`b79a20a`) in a separate working copy with the new tests copied in; "fix off" is the fix disabled in place and restored afterwards.

| Finding | Test | Without the fix |
|---|---|---|
| P2-GRP-07 | `SharedAccessRequestsTest.aReplicaWithoutTheFileDoesNotKeepTheReplicaWithItFromImporting`, `.aFileSetAsideBecauseOfAnEmptyImportIsImportedAfterAll` | Earlier code: both fail (the file is never imported) |
| P2-GRP-08 | `MembershipEndDatesTest.aRemovalTheDirectoryDidNotAnswerIsTriedAgainAtTheNextRun` | Earlier code: fails (the next run leaves the member in) |
| P2-ENT-07 | `TransferTest.anLdifRecordWithTwoValuesForASingleValuedFieldIsRefused`, `.anImportThatIsCancelledIsStillOnRecord`, `.anImportGivesUpOnADirectoryThatDoesNotAnswer` | Earlier code: all three fail |
| P2-ENT-10 | `EntryExpiryTest.ofTwoRenewalsAtOnceTheSecondIsRefused` | Earlier code: fails (both renewals are accepted) |
| P2-ENT-11 | `TransferTest.anyAttributeReadInRangesIsNeverReplacedByTheForm` | Earlier code: fails (the save is accepted) |
| P2-ENT-12 | `EntryChangesTest.aCertificateIsFoundAndWrittenUnderTheNameTheDirectoryUses` | Fix off: fails |
| P2-ENT-13 | `SortedPageTest.aRefusalThatSaysNothingOfWhyLeavesTheSortToThePortal` | Earlier code: fails (the page fails) |
| P2-ENT-14 | `FindByDnTest.aDnThatNamesItsAttributeByOidIsFoundAsASingleReadFindsIt` | Earlier code: fails (reported missing) |
| P2-CLU-04 | `DatabaseTimeoutsTest.aLeaderWhoseSessionLostTheLockStepsDown` | Fix off: fails (the replica goes on leading) |
| P2-CLU-05 | `WebhooksTest.aWebhookWhoseHostNoLongerResolvesCanStillBeSwitchedOff` | Earlier code: fails (400) |
| P2-CLU-06 | `LicenseModesTest`, `theFailureIsAnsweredAndAudited` | Earlier code: fails (no audit event) |
| P2-CLU-09 | `SharedDocumentsTest.aFirstImportWaitsForAFirstChangeOfTheSameDocument` | Without the lock: fails |
| P2-JOB-10 | `SharedStoreTest.jobsShowAndCancelFromAnotherReplica` | Earlier code: fails |
| P2-JOB-11 | `AnalysisTest` (page 2147483647) | Earlier code: fails (the first page is returned) |
| P2-AUD-12 | `AccessDenialsTest.theSummaryOfEarlierDenialsDoesNotCarryTheRequestThatWroteIt`, `AuditGroupCommitTest.onlySyncedEventsAreSeen` | The first without its fix, the second on the earlier code: both fail |
| P2-GRP-09, P2-GRP-13, P2-GRP-14, P2-CLU-08 | `GovernedRequestsTest` (5 new), `GovernancePropertiesTest.anUnreadableTokenFileIsNotTheSameAsNoToken`, `DatabaseTimeoutsTest.aMigrationThatCantGetItsLockFailsTheStartInsteadOfWaiting` | **Not shown.** They use hooks of the stand-in console and of the database set-up that this batch adds, and do not compile against the earlier code |

**Reproduce.** `cd backend && DSP_TEST_DATABASE_URL=jdbc:postgresql://127.0.0.1:<port>/postgres DSP_TEST_DATABASE_USERNAME=<role> DSP_TEST_DATABASE_PASSWORD=<password> DSP_TEST_DATABASE_REQUIRED=true ./mvnw -B test`; for one finding, `-Dtest='<Class>#<method>'`.

**Acceptance criterion of R2-5.2** ("the regression test in each finding; the three that need Active Directory or OpenLDAP verified there"): the tests exist and pass; the verification on Active Directory and OpenLDAP is **open** (P2-ENT-11, P2-ENT-12, P2-ENT-13, and P2-ENT-14 as a fourth).

### 7.16 Results after Batch P2-I (2026-12-23)

Code commits `aa145b8` to `84553d8`. Only the web client and the shared validation package changed.

| Check | Result |
|---|---|
| `npm run typecheck -w web` | Pass |
| `npm test -w web`, two runs | 413 tests in 44 files, 0 failures, both runs (before the batch: 312 in 35) |
| `npm run build -w web` | Pass; 714,283 bytes of JavaScript in `web/dist/assets` (commit before the batch, built here: 705,090) |
| Accessibility suite (`npm run test:a11y -w web`, light and dark) | 66 of 66 |
| Backend `ValidationParityTest` with the changed fixture | 4 tests, 0 failures |

**Tests without their fix.** The production file of the fix was put back as it was before the fix's commit, the finding's test file was run, and the file was restored.

| Finding | Test file | With the fix off |
|---|---|---|
| P2-FEC-11 | `components/__tests__/line-chart.test.tsx` | 2 of 2 fail |
| P2-FEC-13 | `components/__tests__/session.test.tsx` | 1 of 3 fails |
| P2-FEC-15 | `__tests__/validation-parity.test.ts` | 1 of 103 fails |
| P2-FEP-07 | `components/__tests__/url-search.test.tsx` | 2 of 4 fail |
| P2-FEP-10 | `components/__tests__/permissions.test.tsx` | 3 of 11 fail |
| P2-FEP-11 | `components/__tests__/explorer-url.test.tsx` | 1 of 2 fails |
| P2-FEP-15 | `components/__tests__/directories.test.tsx` | 3 of 11 fail |

The other fourteen fixes were not switched off by the lead; their author reports that each test fails without its fix.

**In a browser.** Chromium (Playwright), the built client served by `vite preview`, the API's demo server (`A11yDemoServer`), signed in as the demo administrator. Failures were injected by answering chosen requests in the browser.

| Check | Result |
|---|---|
| Sign-in while the directory is unavailable (503, `directory_unavailable`) | The server's message is shown, the page stays, the button can be used again |
| P2-FEC-10: 30 Tab and Shift+Tab presses in the import dialog | None left the dialog |
| P2-FEP-12: a click on a link in a list row; a click elsewhere in the row | The list stays; the entry opens |
| P2-FEP-18: search on "Find groups", open a group, Back | The search is in the address and in the box again |
| P2-FEP-17: form editor untouched, then changed, then a menu link | Untouched: leaves at once. Changed: asks; Cancel keeps the text; "Leave without saving" goes on |
| P2-FEC-14: a list answered with an HTML page and status 200 | "Unexpected answer from the server" after the client's two further attempts (about 3 s); no page error |
| P2-FEP-13: the license status answered 500 | 3 requests until the notice, none in the next 8 s; "Try again" reads the status |
| P2-FEC-13: every request of a page answered 401 | One notice on the sign-in page |
| Console and page errors not caused by the injected failures | None |

**P2-FEC-17, measured on this build.**

| Measurement | Result |
|---|---|
| Entry chunks, raw (gzip) | `index` 148,278 (41,176) bytes; `vendor` 296,146 (91,486); `hooks` 57,595 (18,756) |
| Recorded at the second pass | `index` 140.89 kB, `vendor` 297.70 kB, `hooks` 48.41 kB |
| `index.html` | `modulepreload` for `vendor` and `hooks` (and the 599-byte runtime) |
| Router's cookie parsing in `vendor` | The string `set-cookie` does not occur in it |
| Script run by the sign-in page (Chromium coverage) | 117,330 of 502,468 characters loaded (23.4 %): `vendor` 29 %, `index` 16 %, `hooks` 14 % |
| Splitting `api/hooks.ts` | Not tried |

**To repeat.** With the demo API on port 3001 and `npx vite preview --port 8080 --strictPort` in `web`: the accessibility suite as CI runs it; the browser checks are a Playwright script of the steps in the table above (sign in, then one `page.route` per injected failure).

### 7.17 Results after Batch P2-J (2026-12-23)

Code commits `003bd83`, `508773f`, `0219667`, `fea628e`, `94cadae` and `f86ead6`. The acceptance criterion of R2-5.4 is "the suite passes 20 runs in a row locally and on CI". **The local half was done; CI was not run** (the branch has no pull request, and a branch push starts no workflow).

**Twenty backend runs in a row** (`./mvnw -B -o test`, PostgreSQL tests required, local PostgreSQL 16, 4 vCPUs):

| | Result |
|---|---|
| Runs | 20 of 20 passed: 1,208 tests, 0 failures, 0 errors, 1 skipped by design, in every run |
| Time for a run | 311 s to 401 s (median 370 s) |
| Most database connections at once | 45 to 50 |
| Test databases left on the server | 0 over the 20 runs |
| Entries left in the system's temp folder | 3 to 3 a run |

**20 runs of the web suite in a row** (`npm test -w web`): 20 of 20 passed, 413 tests in 44 files each time.

**The suite before and after the batch**, one full backend run each on this machine:

| | Before (`ab83b76`) | After part 1 (`003bd83`) | After (`fea628e`) |
|---|---|---|---|
| Tests | 1,173, **1 failure** | 1,179, 0 failures | 1,208, 0 failures |
| Time | 5:58 min | 6:15 min | 6:48 min |
| Most database connections at once | 96 | 43 | 45 |
| Test databases left on the server | 54 | 0 | 0 |
| Entries left in the system's temp folder | 81 | 3 | 3 |

The failure before the batch was `DatabaseTimeoutsTest.theLeaderUsesItsOwnConnectionWithTheSameSettings` (it asked once, at once, whether a lock was gone that the server frees a moment after the connection closes). It is recorded as a failure of the existing suite, not one the batch introduced, and is fixed under P2-TEST-09.

**Other checks.**

| Check | Result |
|---|---|
| `npm run typecheck -w web` | Pass |
| `npm test -w web` | 413 tests in 44 files, 0 failures |
| `npm run build -w web` | Pass |
| Accessibility suite, three runs (light, dark, 320 px wide) | 141 of 141 (47 a run), twice; about 4 minutes |
| The same, 320 px run only, with the stylesheet from before `f86ead6` | 38 of 47; 9 fail with "the page scrolls sideways" (P2-FEP-19) |
| `scripts/test-nginx-refusals.sh` (real nginx 1.24, both templates) | Pass as root and as another user; fails on the templates from before `508773f` |
| `scripts/test-nginx-client-network.sh` | Pass |
| Native package built, and its installer test | 70 checks, 0 failed |
| `helm lint --strict` and `helm template` for the 12 example values files | Pass; the new note is rendered for exactly the four files with an ingress or route and no trusted proxies |
| shellcheck, as CI runs it | Clean |
| `.github/workflows/ci.yml` | Parses; **not run** |

**Tests without their fix, or with the code changed against them.** Each change was made in place, the test was run, and the file was restored.

| What was changed | Test | Result |
|---|---|---|
| The code before the per-record lock (P2-GRP-18) | `SharedGroupAccessTest.aMembershipEndsOnceWhenBothReplicasRunTheJobAtTheSameMoment` | Fails: 2 removals counted for 1 |
| `-Xss4m`, the test as it was (P2-TEST-07) | `SafeRegexTest.aPatternTooDeepForTheValueFailsAsALimit` | Fails ("Expecting code to raise a throwable"); the new test passes with `-Xss512k` and `-Xss4m` |
| `Aggregator` altered to build more than it shows (P2-TEST-09) | `AggregatorTest.aTimelineFromYear1601ByDayListsOnlyWhatItShows` | Fails on the memory bound |
| A test that hangs, with a 3 s limit (P2-TEST-14) | a scratch test, not kept | Ended after 3 s, named, with a dump of every thread |
| A job statement's condition wrapped in `lower()` (gap 6) | `JobMirrorPlansTest.eachStatementIsAnsweredByAConditionOnItsIndex` | Fails |
| One endpoint taken off its list, and the administrator rule narrowed to one sub-path (gap 5) | `EndpointInventoryTest` | 2 of 6 fail |
| The client sends `nativeId` for `native_id`; one file's answer field renamed (P2-TEST-11) | `GovernanceContractTest` | 4 of 12 fail |
| `Mailer` catches only one kind of mail failure (P2-TEST-11) | `MailerTest` | 2 of 8 fail |
| The stylesheet from before the fix (P2-FEP-19) | the 320 px accessibility run | 9 of 47 fail |

**Database sessions ended under a running context (gap 4).** `SharedDatabaseOutageTest`, three runs with the count printed: after every session of the test's database was ended (the leader's too), 0 of the next 20 requests failed each time; the pool replaced the dead connections before they were used. The test allows as many failures as the pool has connections.

**Endpoints (gap 5).** 144 handler methods: 65 under `/api/admin/`, 11 public, 10 for API tokens, 58 for any signed-in user. An anonymous caller got 401 on all but the public ones, and a user without administration 403 on all 65 administrator endpoints.

**To repeat.** The twenty runs: a loop around the backend command of §7.1 that keeps each run's totals; the connections are `select count(*) from pg_stat_activity` for the test role, sampled every 5 s. The accessibility suite: `npm run test:a11y -w web` (it starts the demo API and the built client itself; build the client first). The nginx checks: `scripts/test-nginx-refusals.sh` with nginx and curl installed.

### 7.18 Final verification (Stage 9, 2026-12-23)

The final code is `f86ead6`; the commits after it change documents only. Everything below ran on the audit machine (4 vCPUs, 15 GB, Java 21, Node 22, PostgreSQL 16 and nginx 1.24 installed locally; no container engine, cluster or systemd). What could not be run is listed in AUDIT_COVERAGE §10.19.

**Rebuild and checks on the final code.**

| Check | Result |
|---|---|
| Backend jar from a clean target (`./mvnw -B -o -DskipTests clean package`) | Built, 71.5 MB |
| Backend suite, PostgreSQL tests required | 1,208 tests, 0 failures, 0 errors, 1 skipped by design, in each of 20 runs in a row (§7.17) |
| Web typecheck and production build | Pass |
| Web suite | 413 tests in 44 files, in each of 20 runs in a row (§7.17) |
| Accessibility suite against the rebuilt client and API | 141 of 141 (47 each: light, dark, 320 px wide), 3.2 minutes |
| `scripts/test-nginx-refusals.sh` and `scripts/test-nginx-client-network.sh`, real nginx | Pass, both templates |
| `helm lint --strict` and `helm template`, default values and the 12 example files | Pass |
| shellcheck, the two commands of CI's lint step | Clean |
| The four workflow files | Parse as YAML. **Not run** |
| `npm audit --omit=dev --audit-level=high` | 0 advisories in what ships |
| `npm audit` (development packages too) | 2 high, in `parse5` and, through it, `jsdom`, which only the web tests use (3 at the start of the second pass). `jsdom` 31 was tried in Batch P2-F and not taken (P2-BUILD-01) |
| Native package and its installer test | Not repeated: no file of the packages, the scripts or the nginx templates changed after `508773f`, where the test passed 70 checks (§7.17) |

**The suites, from the first audit to now.**

| | First audit (`5792c26`) | Released `v0.0.15` (`2d1cf59`) | Final (`f86ead6`) |
|---|---|---|---|
| Backend tests | 476, of which 40 skipped (the PostgreSQL tests) | 879, 1 skipped by design | 1,208, 1 skipped by design |
| Web tests | 111 | 219 | 413 |
| Accessibility checks a run | not counted then | 66 | 141 |

**Size of the client.**

| | First audit | Released `v0.0.15` (§7.1) | Final |
|---|---|---|---|
| Scripts every visit loads | one file, 665.23 kB | entry 141.71 kB + vendor 297.70 kB + hooks 49.35 kB = 488.76 kB (148.23 kB gzip) | entry 148.27 kB + vendor 296.14 kB + hooks 57.59 kB = 502.00 kB (153.01 kB gzip) |
| Style sheet | | 48.99 kB (10.41 kB gzip) | 49.23 kB (10.46 kB gzip) |

The second pass's frontend changes added 13.24 kB (2.7 %) to what every visit loads, 4.78 kB after gzip. The other 28 script files, among them every administration and metrics page, still load on demand (the largest is 25.09 kB).

**Speed against both baselines.** Three servers side by side, built from the first audit's code, the released code and the final code, with the same 20,008 people and the same Java options; tables and reading in PERFORMANCE_REPORT M-8. In short: the entry list costs the same as in the release (and still two to three and a half times the first audit's capped list, the recorded trade-off); audit searches that read the whole store take 48 to 130 ms where both earlier versions took about 550 to 720 ms; fourteen common requests are unchanged; start-up is unchanged at about 4 s.

**The Critical and High findings, re-run on the final code and, for contrast, on the released code.**

| Finding | Request | Released `v0.0.15` | Final |
|---|---|---|---|
| P2-JOB-01 (Critical) | A user without administration charts `member` split by `member` over groups that include one with 5,000 members; heap limit 1,152 MB | The process ended while the chart was being computed: `java.lang.OutOfMemoryError: Java heap space` (a freshly started server with 5,008 people) | Answered in 133 to 173 ms (three calls), 11 rows, with the warning that one entry's split is counted under "Other"; resident memory 1,218 MB before and 1,226 MB at its peak; the process stayed up |
| P2-SEC-01 (Critical) | Two users each send two charts whose pattern is 30 nested lookbehinds | About four minutes after the run began all four chart threads were still inside the pattern, at 390 % CPU; six ordinary charts asked then did not finish within 100 s, when the run was ended | Each refused in 3 to 9 ms ("A lookbehind inside another lookaround is not accepted"); no chart thread inside a pattern 5 s later; another user's ordinary chart over 20,008 people was done 2.3 s after it was asked |
| P2-AUD-01 (High) | One user without administration asks 1,000 different administration addresses, then one address 200 times | 1,000 audit events, then 1 | 9 events, then none: further denials are counted in an open window. A second 1,000 shortly afterwards added none within two seconds; one more event for that user followed about a minute later |
| P2-SEC-02 (High) | A cross-site `POST` without the request header, to an address with an encoded letter (`/%61pi/…`, `/a%70i/…`) | Passed the check: 200 for the two encoded sign-out addresses, and 400, not 403, for the encoded license address | 403 for every form of the address |

The other High findings were not re-run by hand: each has its regression test in the suite above (P2-JOB-02, P2-SEC-03, P2-GRP-01, P2-AUD-02), and the audit search's speed is in M-8.

**To repeat.** Build each revision in a worktree of its own (`git worktree add --detach <dir> <revision>`, then `./mvnw -B -o test-compile dependency:build-classpath -Dmdep.outputFile=<file>` in its `backend`). Start each as `DATA_DIR=<empty dir> java -Xmx1152m -XX:+ExitOnOutOfMemoryError -Dserver.port=<port> -cp target/test-classes:target/classes:<classpath> com.winllc.dsp.A11yDemoServer` (the first audit's code writes into `backend/data` of its worktree unless `DATA_DIR` is set). Import the same people into each through `POST /api/directories/def-staff/import?format=csv&mode=create`, 5,000 a request. Load: threads that sign in once and repeat one `GET` for 12 s, one server after the other for each request, the whole list twice. The reproductions: §7.8 (P2-JOB-01, P2-SEC-01, P2-AUD-01, P2-SEC-02), with `"refresh": true` in the chart request so that a stored result is not returned.

### 7.19 After the first CI run of the pull request (2026-12-23)

On the three commits `f98b9c0`, `3dd902d` and `73de367` (Spring Boot 4.1.4, the lookbehind test of P2-SEC-08, four small changes for the code scan).

| Check | Result |
|---|---|
| Backend suite, local PostgreSQL 16 (a new throwaway cluster, 100 connections) | 1,210 tests, 0 failures, 0 errors, 1 skipped by design; no test database left behind |
| The Splunk output's tests after its change (`AuditOutputsTest`, 8, with the insecure setting; `SplunkStallTest`, 8) | Pass |
| Web typecheck and tests | Pass; 413 tests in 44 files |
| Libraries resolved | `tomcat-embed-core` 11.0.30, `spring-boot-security` 4.1.4, `spring-security-web` 7.1.4, `spring-webmvc` 7.0.12, `jackson-databind` 3.1.9 and 2.21.9 |

*The lookbehind test, before and after (Java 21, one call, after a warm-up round for the new code).*

| Stored pattern | Regular expression (before) | Linear scan (after) |
|---|---|---|
| `?<` and 100,000 `#` | 133,439 ms | 0.41 ms |
| `?<#` 20,000 times (60,000 characters) | 24,832 ms | 0.29 ms |
| `?<` and 2,000 times `#` and a line feed | `StackOverflowError` after 2 ms | 0.03 ms |
| `?<`, 500,000 times `#` and a line feed, then `=` (a million characters) | not measured | 1.99 ms |
| `?<` and up to 26 `#`, or 22 times `# ` | 0 ms (no exponential growth on Java 21) | not measured |

**To repeat:** `./mvnw -B -o test -Dtest=SafeRegexTest` for the two tests; the timings come from a small probe that calls the old expression and `SafeRegex.hasLookbehind` on the patterns in the first column.

**Not run here:** Trivy and CodeQL.

**In CI, the pull request's second run (on `8789c85`):** every job passes. The library scan and the image scan report nothing (API image: packages and jar; web image: packages). The code scan reports no new alerts in the changed code. The release-tagging rehearsal, the chart package and the release bundle ran for the first time and passed. The release job did not run (a version tag only).
